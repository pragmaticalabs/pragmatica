#!/usr/bin/env bash
# test-cloud-reaper.sh — what tools/cloud-reaper.sh selects and deletes (#4604).
#
# A stub `curl` serves a small Hetzner account from a JSON file: it applies label selectors the way the API
# does (`k=v` exact, bare `k` presence), pages its answers (K_PAGE rows, `meta.pagination.next_page`), records
# every call and removes a resource on DELETE. Nothing here reaches the real API.
#
# Fault mode: K_FAULT names how the calls whose "METHOD path" matches K_FAULT_ON fail (every call by default);
# with K_FAULT_AFTER_DELETE=1 only calls made once a DELETE has been sent. `refused` is curl exit 7 with status
# 000; `html`, `nokey` and `empty` are a 200 without the listing; `nopage` is an empty listing without
# `meta.pagination`, `twodocs` two listings in one body, `badrow` a row that is no object; `redirect` is the
# normal answer with status 302; `aborted` is the normal answer and status with curl exit 18.
#
# Asynchronous deletions (C-4604-SETTLE), each counted in listings taken after the first DELETE:
#   K_GONE_AT=N     a DELETE is accepted, and the resource stays listed until the Nth listing
#   K_REFUSE_ONCE   the first call matching this is refused and has no effect
#   K_FAULT_FROM=N  K_FAULT applies from the Nth listing on
# A listing is counted on the GET of the first selector (`aether-cluster=`) for servers, the first kind read.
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
fault=""
listing=0
[ -f "${K_LOG}.listing" ] && listing=$(cat "${K_LOG}.listing")
if [[ "${method} ${path}" == "GET servers?label_selector=aether-cluster%3D"* ]] && grep -q '^DELETE ' "$K_LOG"; then
    listing=$((listing + 1))
    echo "$listing" > "${K_LOG}.listing"
fi
if [ -n "${K_GONE_AT:-}" ] && [ "$listing" -ge "$K_GONE_AT" ] && [ -f "${K_LOG}.pending" ]; then
    while read -r r i; do
        jq --arg r "$r" --argjson id "$i" '.[$r] = [ (.[$r] // [])[] | select(.id != $id) ]' "$K_WORLD" > "$K_WORLD.n" \
            && mv "$K_WORLD.n" "$K_WORLD"
    done < "${K_LOG}.pending"
    rm -f "${K_LOG}.pending"
fi
if [ -n "${K_FAULT:-}" ] && [[ "${method} ${path}" =~ ${K_FAULT_ON:-.} ]] && [ "$listing" -ge "${K_FAULT_FROM:-0}" ]; then
    if [ -z "${K_FAULT_AFTER_DELETE:-}" ] || grep -q '^DELETE ' "$K_LOG"; then fault="$K_FAULT"; fi
fi
if [ -n "${K_REFUSE_ONCE:-}" ] && [[ "${method} ${path}" =~ $K_REFUSE_ONCE ]] && [ ! -e "${K_LOG}.refused" ]; then
    : > "${K_LOG}.refused"
    fault=refused
fi
case "$fault" in
    refused) : > "$out"; printf 000; exit 7 ;;
    html)    printf '<html>maintenance</html>' > "$out"; printf 200; exit 0 ;;
    nokey)   printf '{"error":{"code":"unavailable"}}' > "$out"; printf 200; exit 0 ;;
    empty)   : > "$out"; printf 200; exit 0 ;;
    nopage)  printf '{"%s":[]}' "$res" > "$out"; printf 200; exit 0 ;;
    twodocs) for _ in 1 2; do printf '{"%s":[],"meta":{"pagination":{"next_page":null}}}' "$res"; done > "$out"
             printf 200; exit 0 ;;
    badrow)  printf '{"%s":[5],"meta":{"pagination":{"next_page":null}}}' "$res" > "$out"; printf 200; exit 0 ;;
esac
# answer <status> — the status and curl exit of a served request, as the fault mode alters them.
answer() {
    case "$fault" in
        redirect) printf 302; exit 0 ;;
        aborted)  printf '%s' "$1"; exit 18 ;;
        *)        printf '%s' "$1"; exit 0 ;;
    esac
}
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
    "GET firewalls/"*)
        jq --argjson id "${path##*/}" '{firewall: {applied_to: ([ .firewalls[]? | select(.id == $id) | .applied_to[]? ])}}' \
           "$K_WORLD" > "$out" ;;
    "GET floating_ips/"*)
        jq --argjson id "${path##*/}" '{floating_ip: {server: ([ .floating_ips[]? | select(.id == $id) | .server ][0])}}' \
           "$K_WORLD" > "$out" ;;
    "DELETE "*)
        id="${path##*/}"
        if [ -n "${K_GONE_AT:-}" ]; then
            echo "$res $id" >> "${K_LOG}.pending"
        else
            jq --arg r "$res" --argjson id "$id" '.[$r] = [ (.[$r] // [])[] | select(.id != $id) ]' "$K_WORLD" > "$K_WORLD.n" \
                && mv "$K_WORLD.n" "$K_WORLD"
        fi
        : > "$out"; answer 204 ;;
    *) printf '{}' > "$out" ;;
esac
answer 200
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
    rm -f "${WORK}/calls.listing" "${WORK}/calls.pending" "${WORK}/calls.refused"
    printf '%s' "$input" | ( export PATH="${WORK}/bin:$PATH" K_LOG="${WORK}/calls" K_WORLD="${WORK}/world.json" \
        AETHER_REAPER_SETTLE_S="${SETTLE_S:-0}" AETHER_REAPER_POLL_S=0 \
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

# A call that failed must never read as "there is nothing there" (#4604).
# fault <mode> [on] [after-delete] — applies to the next reap only, then `clear_fault`.
fault()       { export K_FAULT="$1" K_FAULT_ON="${2:-.}" K_FAULT_AFTER_DELETE="${3:-}"; }
clear_fault() { unset K_FAULT K_FAULT_ON K_FAULT_AFTER_DELETE; }
claimed_clean() { grep -qE 'is CLEAN|already clean' "${WORK}/out"; }
LIST='^GET [a-z_]+\?'

for mode in refused html nokey empty nopage twodocs badrow redirect aborted; do
    fault "$mode" "$LIST"
    reap "$TWO_CLUSTERS" "" --cluster a --destroy --force
    clear_fault
    if is 1 "" && ! claimed_clean; then ok "F1 listing '${mode}': exit 1, nothing deleted, never clean"
    else fail "F1 listing '${mode}': rc=${RC} deleted=${DELETED}; $(shown)"; fi
done

fault refused "$LIST"
reap "$TWO_CLUSTERS" "" --cluster a
clear_fault
if is 1 "" && ! claimed_clean; then ok "F2 a dry run whose listing fails is not clean either"
else fail "F2 rc=${RC} deleted=${DELETED}; $(shown)"; fi

export K_PAGE=1
fault refused 'page=2'
reap "$TWO_CLUSTERS" "" --destroy --force
clear_fault
unset K_PAGE
if is 1 "" && ! claimed_clean; then ok "F3 a failing second page fails the listing"
else fail "F3 rc=${RC} deleted=${DELETED}; $(shown)"; fi

for mode in refused html aborted; do
    fault "$mode" "$LIST" 1
    reap "$TWO_CLUSTERS" "" --cluster a --destroy --force
    clear_fault
    if is 2 "1,4," && ! claimed_clean; then ok "F4 listing '${mode}' after the deletions: exit 2, never clean"
    else fail "F4 '${mode}': rc=${RC} deleted=${DELETED}; $(shown)"; fi
done

# `refused` never reaches the account; `aborted` and `redirect` delete and then answer badly.
for mode in refused aborted redirect; do
    fault "$mode" '^DELETE servers/'
    reap "$TWO_CLUSTERS" "" --cluster a --destroy --force
    clear_fault
    want=0; [ "$mode" = refused ] && want=2
    if [ "$RC" = "$want" ] && said "server 1 delete failed" && ! said "server 1 deleted"; then
        ok "F5 DELETE '${mode}' is a failed deletion; the listing decides: exit ${want}"
    else fail "F5 '${mode}': rc=${RC} deleted=${DELETED}; $(shown)"; fi
done

ATTACHED='{
 "floating_ips":[{"id":8,"name":"a-ip","server":1,"labels":{"aether-cluster":"a"}}],
 "firewalls":[{"id":9,"name":"a-fw","applied_to":[{"type":"server","server":{"id":1}}],"labels":{"aether-cluster":"a"}}]}'

reap "$ATTACHED" "" --cluster a --destroy --force
if is 0 "8,9," && grep -q '^POST floating_ips/8/actions/unassign$' "${WORK}/calls" \
        && grep -q '^POST firewalls/9/actions/remove_from_resources$' "${WORK}/calls"; then
    ok "F6 an attached floating IP and firewall are released, then deleted"
else fail "F6 rc=${RC} deleted=${DELETED}; $(shown)"; fi

for mode in refused aborted redirect; do
    fault "$mode" '^POST floating_ips/'
    reap "$ATTACHED" "" --cluster a --destroy --force
    clear_fault
    if is 2 "9," && said "floating_ip 8 unassign failed"; then ok "F7 unassign '${mode}' is a failure"
    else fail "F7 '${mode}': rc=${RC} deleted=${DELETED}; $(shown)"; fi

    fault "$mode" '^POST firewalls/'
    reap "$ATTACHED" "" --cluster a --destroy --force
    clear_fault
    if is 2 "8," && said "firewall 9 detach failed"; then ok "F8 detach '${mode}' is a failure"
    else fail "F8 '${mode}': rc=${RC} deleted=${DELETED}; $(shown)"; fi
done

# The single-resource reads only decide what to release first; the DELETE and the re-listing judge the result.
fault html '^GET (floating_ips|firewalls)/'
reap "$ATTACHED" "" --cluster a --destroy --force
clear_fault
if is 0 "8,9,"; then ok "F9 an unreadable single-resource read does not abort the run halfway"
else fail "F9 rc=${RC} deleted=${DELETED}; $(shown)"; fi

for bad in "--destroy" "." "a-" "_a"; do
    reap "$TWO_CLUSTERS" "" --cluster "$bad" --destroy --force
    if is 1 "" && [ ! -s "${WORK}/calls" ]; then ok "R16 --cluster '${bad}' is refused before any API call"
    else fail "R16 '${bad}': rc=${RC} deleted=${DELETED}; $(shown)"; fi
done

reap "$TWO_CLUSTERS" "" --cluster a --cluster b --destroy --force
if is 1 "" && [ ! -s "${WORK}/calls" ] && said "given more than once"; then
    ok "R17 a second --cluster is refused, not silently preferred"
else fail "R17 rc=${RC} deleted=${DELETED}; $(shown)"; fi

reap "$TWO_CLUSTERS" "" --destroy --force --exclude-cluster
if is 1 "" && [ ! -s "${WORK}/calls" ] && said "--exclude-cluster requires a value"; then
    ok "R18 --exclude-cluster without a value is a usage error"
else fail "R18 rc=${RC} deleted=${DELETED}; $(shown)"; fi

# An excluded name obeys the --cluster rule: an option taken as the name, or a newline in it, is refused.
for bad in "--destroy" $'x\ny' "" "a,b"; do
    reap "$TWO_CLUSTERS" "" --cluster a --exclude-cluster "$bad" --destroy --force
    if is 1 "" && [ ! -s "${WORK}/calls" ] && said "--exclude-cluster: not a cluster name"; then
        ok "R19 --exclude-cluster '${bad//$'\n'/ }' is refused before any API call"
    else fail "R19 '${bad//$'\n'/ }': rc=${RC} deleted=${DELETED}; $(shown)"; fi
done

# awk compares "1.0" and "1" as numbers here too: excluding one must not protect the other.
reap '{"servers":[{"id":6,"name":"other","labels":{"aether-cluster":"1.0","aether-node-id":"n6"}}]}' \
     "" --cluster 1.0 --exclude-cluster 1 --destroy --force
if is 0 "6,"; then ok "R20 excluded names are compared as text: excluding 1 does not protect cluster 1.0"
else fail "R20 rc=${RC} deleted=${DELETED}; $(shown)"; fi

# Deletions are asynchronous: the reaper lists again until nothing selected is left or the bound ends
# (C-4604-SETTLE). `deletes <path>` counts the DELETE calls sent for it.
deletes()  { grep -c "^DELETE $1\$" "${WORK}/calls"; }
listings() { cat "${WORK}/calls.listing" 2>/dev/null || echo 0; }

export K_GONE_AT=3
SETTLE_S=30 reap "$TWO_CLUSTERS" "" --cluster a --destroy --force
unset K_GONE_AT
if is 0 "1,4," && [ "$(listings)" = 3 ] && [ "$(deletes servers/1)" = 1 ]; then
    ok "S1 gone at the third listing: exit 0, and an accepted DELETE is not repeated"
else fail "S1 rc=${RC} deleted=${DELETED} listings=$(listings); $(shown)"; fi

export K_REFUSE_ONCE='^DELETE firewalls/9$'
SETTLE_S=30 reap "$ATTACHED" "" --cluster a --destroy --force
unset K_REFUSE_ONCE
if [ "$RC" = 0 ] && [ "$(deletes firewalls/9)" = 2 ] && [ "$(deletes floating_ips/8)" = 1 ] && claimed_clean; then
    ok "S2 a firewall delete refused once is repeated, then deleted: exit 0"
else fail "S2 rc=${RC} deleted=${DELETED}; $(shown)"; fi

export K_GONE_AT=1000000
SETTLE_S=4 reap "$TWO_CLUSTERS" "" --cluster a --destroy --force
unset K_GONE_AT
if is 2 "1,4," && [ "$(listings)" -gt 1 ] && said "still present" && ! claimed_clean; then
    ok "S3 still listed when the bound ends: exit 2, never clean"
else fail "S3 rc=${RC} deleted=${DELETED} listings=$(listings); $(shown)"; fi

export K_GONE_AT=3 K_FAULT_FROM=2
fault refused "$LIST" 1
SETTLE_S=30 reap "$TWO_CLUSTERS" "" --cluster a --destroy --force
clear_fault
unset K_GONE_AT K_FAULT_FROM
if is 2 "1,4," && [ "$(listings)" = 2 ] && ! claimed_clean; then
    ok "S4 a listing that fails while listing again: exit 2 at once, never clean"
else fail "S4 rc=${RC} deleted=${DELETED} listings=$(listings); $(shown)"; fi

for bad in AETHER_REAPER_SETTLE_S AETHER_REAPER_POLL_S; do
    : > "${WORK}/calls"
    ( export PATH="${WORK}/bin:$PATH" K_LOG="${WORK}/calls" K_WORLD="${WORK}/world.json" HCLOUD_TOKEN=stub-not-a-token \
          "${bad}=1m"; /bin/bash "$REAPER" --cluster a --destroy --force > "${WORK}/out" 2>&1 )
    RC=$?
    if [ "$RC" = 1 ] && [ ! -s "${WORK}/calls" ] && said "$bad"; then
        ok "S5 ${bad} that is not a number of seconds is refused before any API call"
    else fail "S5 ${bad}: rc=${RC}; $(shown)"; fi
done

# A filter that fails leaves an empty listing behind, which must not read as an empty account.
# break_tool <tool> <text> — until mend_tool, calls of <tool> with <text> among the arguments exit 2.
break_tool() {
    export K_BROKEN="$2"
    printf '#!/bin/bash\n[[ "$*" == *"$K_BROKEN"* ]] && exit 2\nexec %q "$@"\n' "$(command -v "$1")" > "${WORK}/bin/$1"
    chmod +x "${WORK}/bin/$1"
}
mend_tool() { rm -f "${WORK}/bin/$1"; unset K_BROKEN; }

while IFS='|' read -r tool text step; do
    break_tool "$tool" "$text"
    reap "$TWO_CLUSTERS" "" --cluster a --destroy --force
    mend_tool "$tool"
    if is 1 "" && ! claimed_clean; then ok "F10 a failing ${step}: exit 1, nothing deleted, never clean"
    else fail "F10 ${step}: rc=${RC} deleted=${DELETED}; $(shown)"; fi
done <<'STEPS'
sed|s/=/%3D/g|selector encoding
jq|@tsv|row extraction
jq|next_page // empty|next-page read
awk|kind=|unlabelled count
awk|unlabelled=|ownership filter
awk|prot=|protected filter
awk|$2, $3|dedupe
STEPS

# Exit 0 says everything labelled for the cluster is gone; unlabelled leftovers do not change it.
reap '{"servers":[{"id":3,"name":"stray-node","labels":{"aether-node-id":"n3"}}],
       "ssh_keys":[{"id":5,"name":"stray-key","labels":{"aether-node-id":"n5"}}]}' \
     "" --cluster a --destroy --force
if is 0 "" && tail -3 "${WORK}/out" | grep -qF "$NOTICE"; then
    ok "R21 only unlabelled resources left: exit 0, and their number is printed"
else fail "R21 rc=${RC} deleted=${DELETED}; $(shown)"; fi

# A protected or excluded cluster's resources are never selected, so "nothing selected" must not read as gone.
for args in "--cluster test-pg" "--cluster a --exclude-cluster a"; do
    # shellcheck disable=SC2086
    reap '{"servers":[{"id":1,"name":"a-node","labels":{"aether-cluster":"a"}},
                      {"id":2,"name":"pg","labels":{"aether-cluster":"test-pg"}}]}' "" $args --destroy --force
    if is 1 "" && ! claimed_clean; then ok "R22 '${args}' (protected): refused, never reported clean"
    else fail "R22 '${args}': rc=${RC} deleted=${DELETED}; $(shown)"; fi
done
reap '{"servers":[{"id":2,"name":"pg","labels":{"aether-cluster":"test-pg"}}]}' \
     "" --cluster test-pg --allow-protected --destroy --force
if is 0 "2,"; then ok "R23 --allow-protected still destroys the named protected cluster"
else fail "R23 rc=${RC} deleted=${DELETED}; $(shown)"; fi

echo ""
echo "  ----"
echo "  passed: ${PASS}"
echo "  failed: ${FAIL}"
[ "$FAIL" -eq 0 ]
