#!/bin/bash
# Test for soak-verdict.sh and soak-report.sh (#4057): a criterion passes only on observed data.
# Prometheus and the management API are stubbed with a fake `curl` on PATH; the k6 CSV is generated.
#
# Pins:
#   - empty/absent data for EACH of the 6 criteria -> that criterion is UNKNOWN, never PASS, overall FAIL
#   - positive control: injected latency (hour-4 P99 > 1.1x hour-1) -> P99 criterion FAIL
#   - flat latency and healthy data -> every criterion PASS, overall PASS
# Usage: ./test-soak-verdict.sh        (LIB_DIR=<dir> runs it against another copy of the scripts)
# Requires: bash, jq, bc, awk
set -uo pipefail

HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
LIB_DIR="${LIB_DIR:-$HERE}"
WORK="$(mktemp -d)"
trap 'rm -rf "$WORK"' EXIT

PASSED=0
FAILED=0

# ── Fake curl: answers Prometheus instant queries and the management API from files in $STUB_DIR ──
mkdir -p "$WORK/bin"
cat > "$WORK/bin/curl" <<'STUB'
#!/bin/bash
[ -n "${STUB_DOWN:-}" ] && exit 7
query=""
url=""
key=""
prev=""
for arg in "$@"; do
    case "$arg" in
        query=*) query="${arg#query=}" ;;
        http*) url="$arg" ;;
    esac
    [ "$prev" = "-H" ] && key="${arg#X-API-Key: }"
    prev="$arg"
done
reply() { # reply <file-key>: the canned JSON, or an empty vector when the scenario has no such file
    if [ -f "$STUB_DIR/$1" ]; then cat "$STUB_DIR/$1"; else echo '{"status":"success","data":{"resultType":"vector","result":[]}}'; fi
}
case "$url" in
    */api/v1/cluster/membership)
        # a node enforcing a key refuses a request without it (curl -f -> exit 22), as the real fail-closed node does
        [ -n "${STUB_KEY:-}" ] && [ "$key" != "$STUB_KEY" ] && exit 22
        [ -f "$STUB_DIR/status" ] && { cat "$STUB_DIR/status"; exit 0; }
        exit 22 ;;
esac
case "$query" in
    *min_over_time*aether_cluster_nodes*) reply minnodes ;;
    *aether_cluster_nodes*) reply nodes ;;
    *jvm_memory_used_bytes*offset*) reply heap1 ;;
    *jvm_memory_used_bytes*) reply heap4 ;;
    *jvm_gc_pause*) reply gc ;;
    *'status=~'*) reply err ;;
    *aether_http_requests_total*) reply req ;;
    *'== 0)'*) reply down ;;
    *'== 1)'*) reply up1 ;;
    'count(up{job=~"aether.*"})') reply total ;;
    *) reply none ;;
esac
STUB
chmod +x "$WORK/bin/curl"

vec() { # vec <value>
    echo "{\"status\":\"success\",\"data\":{\"resultType\":\"vector\",\"result\":[{\"metric\":{},\"value\":[1700000000,\"$1\"]}]}}"
}

# Healthy scenario in $1: every criterion has data and passes.
make_healthy() {
    local d="$1"
    mkdir -p "$d"
    vec 1000000000 > "$d/heap1"
    vec 1050000000 > "$d/heap4"
    vec 0.05 > "$d/gc"
    vec 100 > "$d/req"
    vec 0 > "$d/err"
    vec 0 > "$d/down"
    vec 12 > "$d/total"
    vec 12 > "$d/up1"
    vec 12 > "$d/nodes"
    vec 5 > "$d/minnodes"
    echo '{"nodeId":"node-1","members":[{"nodeId":"node-1","state":"Member"},{"nodeId":"node-2","state":"Member"}]}' > "$d/status"
}

# k6 CSV: one http_req_duration sample per minute for 4 hours, <hour4 base> ms in hour 4, 100 ms otherwise.
make_csv() { # make_csv <file> <hour4-base-ms>
    awk -v h4="$2" 'BEGIN {
        print "metric_name,timestamp,metric_value,check,error,error_code,expected_response,group,method,name,proto,scenario,service,status,subproto,tag,extra_tags,metadata"
        for (i = 0; i < 240; i++) {
            base = (i >= 180) ? h4 : 100
            printf "http_reqs,%d,1,,,,true,,GET,http://x/y,HTTP/1.1,default,,200,,,,\n", 1700000000 + i * 60
            printf "http_req_duration,%d,%d,,,,true,,GET,http://x/y,HTTP/1.1,default,,200,,,,\n", 1700000000 + i * 60, base + (i % 10)
        }
    }' > "$1"
}

run_verdict() { # run_verdict <scenario-dir> <csv>  -> OUT, RC
    OUT=$(PATH="$WORK/bin:$PATH" STUB_DIR="$1" PROM_URL=http://stub MGMT_URL=http://stub SOAK_CSV="$2" "$LIB_DIR/soak-verdict.sh" 2>&1)
    RC=$?
}

run_report() { # run_report <scenario-dir> <csv>  -> OUT (report text), RC
    local f="$WORK/report.md"
    rm -f "$f"
    PATH="$WORK/bin:$PATH" STUB_DIR="$1" PROM_URL=http://stub MGMT_URL=http://stub SOAK_CSV="$2" "$LIB_DIR/soak-report.sh" "$f" > /dev/null 2>&1
    RC=$?
    OUT=$(cat "$f" 2>/dev/null || true)
}

check() { # check <name> <expect: 0|1 exit code of the grep> <regex>... uses $OUT
    local name="$1" regex="$2"
    if echo "$OUT" | grep -Eq -- "$regex"; then
        PASSED=$((PASSED + 1))
    else
        FAILED=$((FAILED + 1))
        echo "FAIL: $name  (expected /$regex/)"
        echo "$OUT" | sed 's/^/    | /' | head -14
    fi
}

check_rc() { # check_rc <name> <expected-rc>
    if [ "$RC" = "$2" ]; then
        PASSED=$((PASSED + 1))
    else
        FAILED=$((FAILED + 1))
        echo "FAIL: $1  (exit $RC, expected $2)"
    fi
}

CRITERIA=("Heap growth" "GC max pause" "P99 latency drift" "Error rate" "SWIM FAULTY" "Node count")

# ── verdict: healthy, flat latency -> everything passes ─────────────────────────
make_healthy "$WORK/healthy"
make_csv "$WORK/flat.csv" 100
run_verdict "$WORK/healthy" "$WORK/flat.csv"
check_rc "healthy exit" 0
for c in "${CRITERIA[@]}"; do check "healthy: $c PASS" "^$c.*\| PASS"; done
check "healthy overall" "^OVERALL: PASS"

# ── verdict: positive control, injected latency -> P99 FAIL ──────────────────────
make_csv "$WORK/spike.csv" 150
run_verdict "$WORK/healthy" "$WORK/spike.csv"
check_rc "injected latency exit" 1
check "injected latency: P99 FAIL" "^P99 latency drift.*\| FAIL"
check "injected latency: heap still PASS" "^Heap growth.*\| PASS"

# ── verdict: each criterion fed empty data on its own -> UNKNOWN, overall FAIL ───
# scenario: files to delete from the healthy set  |  csv to use
scenarios=(
    "Heap growth|heap1 heap4|flat"
    "GC max pause|gc|flat"
    "P99 latency drift||missing"
    "Error rate|req err|flat"
    "SWIM FAULTY|status|flat"
    "Node count|nodes up1|flat"
)
for entry in "${scenarios[@]}"; do
    IFS='|' read -r crit drop csvkind <<< "$entry"
    d="$WORK/only-$(echo "$crit" | tr ' ' '-')"
    rm -rf "$d"
    cp -R "$WORK/healthy" "$d"
    for f in $drop; do rm -f "$d/$f"; done
    csv="$WORK/flat.csv"
    [ "$csvkind" = "missing" ] && csv="$WORK/does-not-exist.csv"
    run_verdict "$d" "$csv"
    check_rc "empty $crit: exit" 1
    check "empty $crit: UNKNOWN" "^$crit.*\| UNKNOWN"
    check "empty $crit: not PASS" "^OVERALL: FAIL"
done

# an empty CSV (header only) and a CSV without http_req_duration rows are absent too
echo "metric_name,timestamp,metric_value" > "$WORK/header-only.csv"
run_verdict "$WORK/healthy" "$WORK/header-only.csv"
check "header-only CSV: P99 UNKNOWN" "^P99 latency drift.*\| UNKNOWN"
: > "$WORK/zero-bytes.csv"
run_verdict "$WORK/healthy" "$WORK/zero-bytes.csv"
check "zero-byte CSV: P99 UNKNOWN" "^P99 latency drift.*\| UNKNOWN"

# zero requests served is not a 0% error rate
d="$WORK/no-requests"
cp -R "$WORK/healthy" "$d"
vec 0 > "$d/req"
run_verdict "$d" "$WORK/flat.csv"
check "zero requests: Error rate UNKNOWN" "^Error rate.*\| UNKNOWN"

# a member that is not in state Member fails the SWIM criterion
d="$WORK/dead-member"
cp -R "$WORK/healthy" "$d"
echo '{"members":[{"nodeId":"node-1","state":"Member"},{"nodeId":"node-2","state":"Dead"}]}' > "$d/status"
run_verdict "$d" "$WORK/flat.csv"
check "dead member: SWIM FAIL" "^SWIM FAULTY.*\| FAIL"

# a node that enforces an API key: without AETHER_API_KEY the criterion is UNKNOWN, with it PASS
STUB_KEY=k1 run_verdict "$WORK/healthy" "$WORK/flat.csv"
check "keyed node, no key: SWIM UNKNOWN" "^SWIM FAULTY.*\| UNKNOWN"
STUB_KEY=k1 AETHER_API_KEY=k1 run_verdict "$WORK/healthy" "$WORK/flat.csv"
check "keyed node, key sent: SWIM PASS" "^SWIM FAULTY.*\| PASS"

# ── verdict: all data empty -> all six UNKNOWN; Prometheus and mgmt API unreachable -> the five that read them ─────────
mkdir -p "$WORK/empty"
run_verdict "$WORK/empty" "$WORK/does-not-exist.csv"
check_rc "all empty: exit" 1
for c in "${CRITERIA[@]}"; do check "all empty: $c UNKNOWN" "^$c.*\| UNKNOWN"; done
check "all empty: no PASS row" "^OVERALL: FAIL \(0 criteria failed, 6 unknown"
OUT=$(echo "$OUT" | grep -E "\| PASS" || true)
if [ -z "$OUT" ]; then PASSED=$((PASSED + 1)); else FAILED=$((FAILED + 1)); echo "FAIL: all empty: a criterion passed on no data"; echo "$OUT"; fi

STUB_DOWN=1 run_verdict "$WORK/healthy" "$WORK/flat.csv"
check_rc "everything unreachable: exit" 1
for c in "${CRITERIA[@]}"; do
    [ "$c" = "P99 latency drift" ] && continue # reads the k6 CSV, not Prometheus
    check "unreachable: $c UNKNOWN" "^$c.*\| UNKNOWN"
done
check "unreachable: P99 (k6 CSV) still PASS" "^P99 latency drift.*\| PASS"

# ── report: same invariant, n/a instead of 0 ───────────────────────────────────
run_report "$WORK/healthy" "$WORK/flat.csv"
check "report healthy: overall" "Overall: PASS"
check "report healthy: P99 PASS" "P99 latency drift.*\| PASS"

run_report "$WORK/healthy" "$WORK/spike.csv"
check "report injected latency: P99 FAIL" "P99 latency drift.*\| FAIL"

run_report "$WORK/empty" "$WORK/does-not-exist.csv"
for c in "Heap growth" "GC max pause" "P99 latency drift" "Error rate" "SWIM FAULTY" "Node count"; do
    check "report empty: $c UNKNOWN" "\| $c.*\| UNKNOWN"
done
check "report empty: overall FAIL" "Overall: FAIL"
check "report empty: n/a printed" "n/a"
OUT=$(echo "$OUT" | grep -E "\| PASS|\| 0\.0ms|: 0\.0ms|: 0MB" || true)
if [ -z "$OUT" ]; then PASSED=$((PASSED + 1)); else FAILED=$((FAILED + 1)); echo "FAIL: report empty: a PASS or a zero appears for missing data"; echo "$OUT"; fi

echo ""
echo "test-soak-verdict: ${PASSED} passed, ${FAILED} failed"
[ "$FAILED" -eq 0 ]
