#!/usr/bin/env bash
# test-cloud-reaper.sh — what tools/cloud-reaper.sh selects and deletes (#4604).
#
# A stub `curl` serves a small Hetzner account from a JSON file: it applies label selectors the way the API
# does (`k=v` exact, bare `k` presence), pages its answers (K_PAGE rows, `meta.pagination.next_page`), records
# every call and removes a resource on DELETE. Nothing here reaches the real API.
#
# Account "two clusters and leftovers":
#   server  1  aether-cluster=a, aether-node-id     server 2  aether-cluster=b, aether-node-id
#   server  3  aether-node-id only (unlabelled)     ssh_key 4 aether-cluster=a
#   ssh_key 5  aether-node-id only (unlabelled)
set -u

INTEG_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
REAPER="$(cd "${INTEG_DIR}/../../.." && pwd)/tools/cloud-reaper.sh"
WORK=$(mktemp -d "${TMPDIR:-/tmp}/reaper-stub.XXXXXX")
trap 'rm -rf "$WORK"' EXIT
unset HCLOUD_TOKEN

PASS=0 FAIL=0
ok()   { PASS=$((PASS + 1)); printf '  ok    %s\n' "$1"; }
fail() { FAIL=$((FAIL + 1)); printf '  FAIL  %s\n' "$1"; }

mkdir -p "${WORK}/bin"
cat > "${WORK}/bin/curl" <<'STUB'
#!/bin/bash
out="" method=GET url=""
while [ $# -gt 0 ]; do
    case "$1" in
        -o) out="$2"; shift 2 ;;
        -X) method="$2"; shift 2 ;;
        -w|-H|-d) shift 2 ;;
        -*) shift ;;
        *) url="$1"; shift ;;
    esac
done
path="${url#*/v1/}"
echo "${method} ${path}" >> "$K_LOG"
res="${path%%\?*}"; res="${res%%/*}"
case "${method} ${path}" in
    "GET "*"label_selector="*)
        sel=$(printf '%s' "$path" | sed -E 's/.*label_selector=([^&]*).*/\1/; s/%3D/=/g')
        page=$(printf '%s' "$path" | sed -nE 's/.*[?&]page=([0-9]+).*/\1/p')
        k="${sel%%=*}"; v=""; has=0
        [ "$k" != "$sel" ] && { v="${sel#*=}"; has=1; }
        jq --arg r "$res" --arg k "$k" --arg v "$v" --arg has "$has" --argjson p "${page:-1}" --argjson n "${K_PAGE:-50}" \
           '[ (.[$r] // [])[] | select(if $has == "1" then .labels[$k] == $v else (.labels | has($k)) end) ] as $all
            | {($r): $all[($p - 1) * $n : $p * $n],
               meta: {pagination: {next_page: (if ($all | length) > $p * $n then $p + 1 else null end)}}}' \
           "$K_WORLD" > "$out" ;;
    "GET firewalls/"*) printf '{"firewall":{"applied_to":[]}}' > "$out" ;;
    "GET floating_ips/"*) printf '{"floating_ip":{"server":null}}' > "$out" ;;
    "DELETE "*)
        id="${path##*/}"
        jq --arg r "$res" --argjson id "$id" '.[$r] = [ (.[$r] // [])[] | select(.id != $id) ]' "$K_WORLD" > "$K_WORLD.n" \
            && mv "$K_WORLD.n" "$K_WORLD"
        : > "$out"; printf 204; exit 0 ;;
    *) printf '{}' > "$out" ;;
esac
printf 200
STUB
chmod +x "${WORK}/bin/curl"

TWO_CLUSTERS='{
 "servers":[
   {"id":1,"name":"a-node","labels":{"aether-cluster":"a","aether-node-id":"n1"}},
   {"id":2,"name":"b-node","labels":{"aether-cluster":"b","aether-node-id":"n2"}},
   {"id":3,"name":"stray-node","labels":{"aether-node-id":"n3"}}],
 "ssh_keys":[
   {"id":4,"name":"a-key","labels":{"aether-cluster":"a"}},
   {"id":5,"name":"stray-key","labels":{"aether-node-id":"n5"}}]}'

# reap <world-json> <stdin> <reaper args...> -> sets RC and DELETED; output lands in $WORK/out
reap() {
    local world="$1" input="$2"
    shift 2
    printf '%s' "$world" > "${WORK}/world.json"
    : > "${WORK}/calls"
    printf '%s' "$input" | ( export PATH="${WORK}/bin:$PATH" K_LOG="${WORK}/calls" K_WORLD="${WORK}/world.json" \
        HCLOUD_TOKEN=stub-not-a-token; /bin/bash "$REAPER" "$@" > "${WORK}/out" 2>&1 )
    RC=$?
    DELETED=$(sed -n 's/^DELETE [a-z_]*\/\([0-9]*\)$/\1/p' "${WORK}/calls" | sort -n | tr '\n' ',')
}
listed() { grep -qE "^[[:space:]]+$1[[:space:]]" "${WORK}/out"; }
said()   { grep -qF -- "$1" "${WORK}/out"; }
shown()  { tail -5 "${WORK}/out" | tr '\n' '|'; }
is()     { [ "$RC" = "$1" ] && [ "$DELETED" = "$2" ]; }  # is <rc> <deleted ids,>
NOTICE='2 unlabelled resource(s)'

[ -x "$REAPER" ] || fail "R0 tools/cloud-reaper.sh not found at ${REAPER} (examined NOTHING)"

reap "$TWO_CLUSTERS" "" --cluster a --destroy --force
if is 0 "1,4,"; then ok "R1 --cluster a --destroy deletes only what is labelled for a"
else fail "R1 rc=${RC} deleted=${DELETED}; $(shown)"; fi
# The harness prints only the reaper's last 3 lines, so the notice has to be among them.
if tail -3 "${WORK}/out" | grep -F "$NOTICE" | grep -qF -- '--include-unlabelled'; then
    ok "R2 the run ends by counting the unlabelled resources it left and naming the option"
else fail "R2 $(shown)"; fi

reap "$TWO_CLUSTERS" "" --cluster a
if is 0 "" && listed 1 && listed 4 && ! listed 2 && ! listed 3 && ! listed 5 && said "$NOTICE"; then
    ok "R3 dry-run --cluster a lists only a's resources and counts the unlabelled ones"
else fail "R3 rc=${RC} deleted=${DELETED}; $(shown)"; fi

reap "$TWO_CLUSTERS" "" --cluster a --include-unlabelled
if is 0 "" && listed 1 && listed 3 && listed 5 && ! listed 2; then
    ok "R4 dry-run --include-unlabelled adds the unlabelled resources, never another cluster's"
else fail "R4 rc=${RC} deleted=${DELETED}; $(shown)"; fi

reap "$TWO_CLUSTERS" $'n\n' --cluster a --include-unlabelled --destroy
if is 1 "" && said "stray-node" && said "stray-key" && said "[y/N]"; then
    ok "R5 --include-unlabelled --destroy lists them and asks; 'n' deletes nothing"
else fail "R5 rc=${RC} deleted=${DELETED}; $(shown)"; fi

reap "$TWO_CLUSTERS" "" --cluster a --include-unlabelled --destroy
if is 1 ""; then ok "R6 no answer (closed stdin) deletes nothing"
else fail "R6 rc=${RC} deleted=${DELETED}; $(shown)"; fi

reap "$TWO_CLUSTERS" $'y\n' --cluster a --include-unlabelled --destroy
if is 0 "1,3,4,5,"; then ok "R7 'y' deletes a's and the unlabelled resources, not b's"
else fail "R7 rc=${RC} deleted=${DELETED}; $(shown)"; fi

reap "$TWO_CLUSTERS" "" --cluster a --include-unlabelled --destroy --force
if is 0 "1,3,4,5," && ! said "[y/N]"; then ok "R8 --force does not ask"
else fail "R8 rc=${RC} deleted=${DELETED}; $(shown)"; fi

reap "$TWO_CLUSTERS" "" --include-unlabelled --destroy --force
if is 1 "" && [ ! -s "${WORK}/calls" ]; then ok "R9 --include-unlabelled without --cluster is a usage error before any API call"
else fail "R9 rc=${RC} deleted=${DELETED}; $(shown)"; fi

reap "$TWO_CLUSTERS" "" --cluster a --strict-cluster --destroy --force
if is 1 "" && [ ! -s "${WORK}/calls" ] && said "unknown argument: --strict-cluster"; then
    ok "R10 the removed --strict-cluster is refused before any API call"
else fail "R10 rc=${RC} deleted=${DELETED}; $(shown)"; fi

# An unset variable in a caller (`--cluster "$NAME"`) must not widen to the whole account.
for bad in "--cluster=" "--cluster=a,aether-node-id"; do
    reap "$TWO_CLUSTERS" "" "$bad" --destroy --force
    if is 1 "" && [ ! -s "${WORK}/calls" ]; then ok "R11 '${bad}' is refused before any API call"
    else fail "R11 '${bad}': rc=${RC} deleted=${DELETED}; $(shown)"; fi
done
reap "$TWO_CLUSTERS" "" --cluster "" --destroy --force
if is 1 "" && [ ! -s "${WORK}/calls" ]; then ok "R12 an empty --cluster value is refused before any API call"
else fail "R12 rc=${RC} deleted=${DELETED}; $(shown)"; fi

reap "$TWO_CLUSTERS" "" --destroy --force
if is 0 "1,2,3,4,5,"; then ok "R13 without --cluster every aether resource is still selected"
else fail "R13 rc=${RC} deleted=${DELETED}; $(shown)"; fi

# awk compares "1.0" and "1" as numbers unless told otherwise.
reap '{"servers":[{"id":6,"name":"other","labels":{"aether-cluster":"1.0","aether-node-id":"n6"}},
                  {"id":7,"name":"mine","labels":{"aether-cluster":"1","aether-node-id":"n7"}}]}' \
     "" --cluster 1 --destroy --force
if is 0 "7,"; then ok "R14 cluster names are compared as text: --cluster 1 leaves cluster 1.0 alone"
else fail "R14 rc=${RC} deleted=${DELETED}; $(shown)"; fi

export K_PAGE=1
reap '{"servers":[
   {"id":1,"name":"a-1","labels":{"aether-cluster":"a","aether-node-id":"n1"}},
   {"id":2,"name":"a-2","labels":{"aether-cluster":"a","aether-node-id":"n2"}},
   {"id":3,"name":"stray-1","labels":{"aether-node-id":"n3"}},
   {"id":4,"name":"stray-2","labels":{"aether-node-id":"n4"}}]}' \
     "" --cluster a --destroy --force
unset K_PAGE
if is 0 "1,2," && said "$NOTICE"; then ok "R15 every page of a listing is read: nothing is missed past the first"
else fail "R15 rc=${RC} deleted=${DELETED}; $(shown)"; fi

echo ""
echo "  ----"
echo "  passed: ${PASS}"
echo "  failed: ${FAIL}"
[ "$FAIL" -eq 0 ]
