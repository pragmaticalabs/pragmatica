#!/bin/bash
# Soak Test Verdict — queries Prometheus after the soak run and evaluates pass/fail criteria.
# Exit code: 0 = PASS, 1 = FAIL (any criterion FAIL, or UNKNOWN because its data was absent)
#
# A criterion passes only on observed data (#4057): missing data is UNKNOWN, and UNKNOWN fails the verdict.
#
# Requires: curl, jq, bc, awk
# Assumes: Prometheus running on localhost:9090, Aether management API on localhost:8080,
#          SOAK_CSV pointing at the k6 CSV written by run.sh (source of the P99 latency criterion)
set -euo pipefail

PROM_URL="${PROM_URL:-http://localhost:9090}"
MGMT_URL="${MGMT_URL:-https://localhost:8080}"
SOAK_CSV="${SOAK_CSV:-}"

# shellcheck source=soak-common.sh
source "$(dirname "${BASH_SOURCE[0]}")/soak-common.sh"

# ── Helpers ────────────────────────────────────────────────────────────────────

FAILURES=0
UNKNOWNS=0
RESULTS=""

record_result() {
    local name="$1" result="$2" details="$3"
    RESULTS="${RESULTS}$(printf '%-30s| %-8s| %s' "$name" "$result" "$details")\n"
    case "$result" in
        FAIL) FAILURES=$((FAILURES + 1)) ;;
        UNKNOWN) UNKNOWNS=$((UNKNOWNS + 1)) ;;
    esac
}

record_unknown() {
    record_result "$1" "UNKNOWN" "no data: $2"
}

# ── Criterion 1: Heap Growth Trend ────────────────────────────────────────────
# Compare max heap at hour 1 vs hour 4

heap_hour1=$(prom_query_all 'max_over_time(jvm_memory_used_bytes{area="heap"}[30m] offset 3h)')
heap_hour4=$(prom_query_all 'max_over_time(jvm_memory_used_bytes{area="heap"}[30m])')

if all_present "$heap_hour1" "$heap_hour4"; then
    heap_hour1_mb=$(fmt_bytes_to_mb "$heap_hour1")
    heap_hour4_mb=$(fmt_bytes_to_mb "$heap_hour4")
    heap_change=$(fmt_pct_change "$heap_hour1" "$heap_hour4")

    # Pass: hour 4 max < hour 1 max * 1.1 (10% tolerance)
    if [ "$(echo "$heap_hour4 <= $heap_hour1 * 1.1" | bc)" = "1" ]; then
        record_result "Heap growth (< 10%)" "PASS" "Hour 1: ${heap_hour1_mb}MB, Hour 4: ${heap_hour4_mb}MB (${heap_change}%)"
    else
        record_result "Heap growth (< 10%)" "FAIL" "Hour 1: ${heap_hour1_mb}MB, Hour 4: ${heap_hour4_mb}MB (${heap_change}%)"
    fi
else
    record_unknown "Heap growth (< 10%)" "jvm_memory_used_bytes (hour 1: ${heap_hour1}, hour 4: ${heap_hour4})"
fi

# ── Criterion 2: GC Pause Time ────────────────────────────────────────────────
# Max GC pause in last hour across all nodes

gc_max_seconds=$(prom_query 'max(max_over_time(jvm_gc_pause_seconds_max[1h]))')

if all_present "$gc_max_seconds"; then
    gc_max_ms=$(echo "scale=1; $gc_max_seconds * 1000" | bc)

    # Pass: < 500ms
    if [ "$(echo "$gc_max_ms < 500" | bc)" = "1" ]; then
        record_result "GC max pause (< 500ms)" "PASS" "Max: ${gc_max_ms}ms"
    else
        record_result "GC max pause (< 500ms)" "FAIL" "Max: ${gc_max_ms}ms"
    fi
else
    record_unknown "GC max pause (< 500ms)" "jvm_gc_pause_seconds_max"
fi

# ── Criterion 3: P99 Latency Drift ───────────────────────────────────────────
# Compare k6's own http_req_duration P99 at hour 1 vs hour 4 (from the k6 CSV; the node emits no
# request-latency histogram, so Prometheus has nothing to read here).

k6_load_samples "$SOAK_CSV"
p99_hour1_ms=$(k6_p99_ms 1)
p99_hour4_ms=$(k6_p99_ms 4)

if all_present "$p99_hour1_ms" "$p99_hour4_ms"; then
    p99_change=$(fmt_pct_change "$p99_hour1_ms" "$p99_hour4_ms")

    # Pass: hour 4 within 10% of hour 1
    if [ "$(echo "$p99_hour4_ms <= $p99_hour1_ms * 1.1" | bc)" = "1" ]; then
        record_result "P99 latency drift (< 10%)" "PASS" "Hour 1: ${p99_hour1_ms}ms, Hour 4: ${p99_hour4_ms}ms (${p99_change}%)"
    else
        record_result "P99 latency drift (< 10%)" "FAIL" "Hour 1: ${p99_hour1_ms}ms, Hour 4: ${p99_hour4_ms}ms (${p99_change}%)"
    fi
else
    record_unknown "P99 latency drift (< 10%)" "k6 http_req_duration in '${SOAK_CSV:-SOAK_CSV unset}' (hour 1: ${p99_hour1_ms}, hour 4: ${p99_hour4_ms})"
fi

# ── Criterion 4: Error Rate ──────────────────────────────────────────────────
# Overall 5xx error rate across all nodes. No 5xx series at all is a real zero (`or vector(0)`), but only
# next to a request total that was observed and is above zero.

request_total=$(prom_query 'sum(rate(aether_http_requests_total[4h]))')
error_total=$(prom_query 'sum(rate(aether_http_requests_total{status=~"5.."}[4h])) or vector(0)')

if all_present "$request_total" "$error_total" && [ "$(echo "$request_total > 0" | bc)" = "1" ]; then
    error_pct=$(echo "scale=4; $error_total * 100 / $request_total" | bc)

    # Pass: < 1%
    if [ "$(echo "$error_pct < 1" | bc)" = "1" ]; then
        record_result "Error rate (< 1%)" "PASS" "${error_pct}%"
    else
        record_result "Error rate (< 1%)" "FAIL" "${error_pct}%"
    fi
else
    record_unknown "Error rate (< 1%)" "aether_http_requests_total (requests: ${request_total}, errors: ${error_total})"
fi

# ── Criterion 5: SWIM FAULTY Events ─────────────────────────────────────────
# Query management API for cluster status — check all nodes are ALIVE
# GET /api/v1/cluster/membership lists the members and their state. "FAULTY" is SWIM-internal and not exposed, so
# every member not in state "Member" (Suspect, Departing, Dead, ...) counts. AETHER_API_KEY is sent as X-API-Key.

non_members=$(non_member_count)

# Also check Prometheus for any target that went down during the recovery hour. Targets must exist at all.
total_targets=$(prom_query 'count(up{job=~"aether.*"})')
down_targets=$(prom_query 'count(up{job=~"aether.*"} == 0) or vector(0)')

if all_present "$non_members" "$total_targets" "$down_targets" && [ "$(echo "$total_targets > 0" | bc)" = "1" ]; then
    # Pass: every member in state Member currently and all targets up
    if [ "$non_members" = "0" ] && [ "$(echo "$down_targets == 0" | bc)" = "1" ]; then
        record_result "SWIM FAULTY (0 after warmup)" "PASS" "0 non-Member nodes, 0 targets down"
    else
        record_result "SWIM FAULTY (0 after warmup)" "FAIL" "non-Member nodes: ${non_members}, targets down: ${down_targets}"
    fi
else
    record_unknown "SWIM FAULTY (0 after warmup)" "management API /api/v1/cluster/membership or up{} (non-Member nodes: ${non_members}, targets: ${total_targets})"
fi

# ── Criterion 6: Node Count Stability ────────────────────────────────────────
# All 12 nodes must be present during hour 4

node_count=$(prom_query 'max(aether_cluster_nodes) or count(up{job=~"aether.*"} == 1)')

if all_present "$node_count"; then
    # Pass: all 12 nodes present
    if [ "$(echo "$node_count >= 12" | bc)" = "1" ]; then
        record_result "Node count (12 in hour 4)" "PASS" "${node_count}/12"
    else
        record_result "Node count (12 in hour 4)" "FAIL" "${node_count}/12"
    fi
else
    record_unknown "Node count (12 in hour 4)" "aether_cluster_nodes / up{}"
fi

# ── Output ────────────────────────────────────────────────────────────────────

echo ""
echo "=== SOAK TEST VERDICT ==="
echo ""
printf "%-30s| %-8s| %s\n" "Criterion" "Result" "Details"
printf "%-30s|---------|------------------\n" "------------------------------"
printf '%b' "$RESULTS"
echo ""

if [ "$FAILURES" -eq 0 ] && [ "$UNKNOWNS" -eq 0 ]; then
    echo "OVERALL: PASS"
    exit 0
else
    echo "OVERALL: FAIL (${FAILURES} criteria failed, ${UNKNOWNS} unknown for want of data)"
    exit 1
fi
