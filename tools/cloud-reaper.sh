#!/usr/bin/env bash
# cloud-reaper.sh — Hetzner safety-net cleaner for Aether-labeled cloud resources.
#
# Lists the Hetzner Cloud servers, floating IPs, networks, firewalls and SSH keys (those five kinds only)
# carrying an `aether-cluster` OR `aether-node-id` label and — with --destroy — deletes them in dependency
# order. It reports CLEAN only after every listing succeeded and returned no selected resource (#4604).
#
# `--cluster X` selects only what is labelled for X. A resource with `aether-node-id` and no
# cluster label ("unlabelled": created by an old build, or relabelled by hand) may belong to any
# cluster, so `--cluster X` only counts those; `--include-unlabelled` adds them (#4604).
#
# `aether-chaos-cluster` is the third key: the integration harness's partition-chaos firewalls
# carry it INSTEAD of `aether-cluster` (#1500), because the Hetzner provider treats any firewall
# labelled `aether-cluster=<name>` as a missed ingress firewall and refuses CTM replacements while
# one exists. Every mode selects it — `--cluster X` as the exact
# `aether-chaos-cluster=X`, the catch-all as the bare key — so a leaked chaos firewall is still
# listed and reaped.
#
# This is a SAFETY NET. It does NOT consult ~/.aether/clusters/<name>/bootstrap-state.json
# or any local state. It is 100% Hetzner-API-driven (label-match-only) so it
# works even when:
#   - bootstrap state is missing or corrupted
#   - teardown was interrupted mid-flight
#   - test process crashed leaving orphans
#   - manual debugging left ad-hoc resources

set -euo pipefail

# ---------------------------------------------------------------------------
# Colors / logging
# ---------------------------------------------------------------------------
if [ -t 1 ]; then
    RED=$'\033[0;31m'
    GREEN=$'\033[0;32m'
    YELLOW=$'\033[1;33m'
    BLUE=$'\033[0;34m'
    BOLD=$'\033[1m'
    NC=$'\033[0m'
else
    RED='' GREEN='' YELLOW='' BLUE='' BOLD='' NC=''
fi

log_info() { printf '%b[INFO]%b  %s\n'  "$GREEN"  "$NC" "$1"; }
log_warn() { printf '%b[WARN]%b  %s\n'  "$YELLOW" "$NC" "$1"; }
log_err()  { printf '%b[ERROR]%b %s\n'  "$RED"    "$NC" "$1" >&2; }
log_step() { printf '%b[STEP]%b  %s\n'  "$BLUE"   "$NC" "$1"; }
log_ok()   { printf '%b[ OK ]%b  %s\n'  "$GREEN"  "$NC" "$1"; }

# ---------------------------------------------------------------------------
# Usage
# ---------------------------------------------------------------------------
usage() {
    cat <<'EOF'
cloud-reaper.sh — Hetzner safety-net cleaner for Aether-labeled cloud resources.

USAGE
    cloud-reaper.sh [--cluster <name> [--include-unlabelled]] [--destroy] [--force] [--help]

FLAGS
    --cluster <name>   Filter to resources labeled aether-cluster=<name> or
                       aether-chaos-cluster=<name> (the harness's partition-chaos firewalls),
                       and nothing else. Unlabelled resources are counted, not selected.
                       Default: any aether-cluster, aether-chaos-cluster OR aether-node-id
                       label.
    --include-unlabelled
                       Used with --cluster <name>: also select unlabelled resources
                       (aether-node-id but no cluster label): created by an old build or
                       relabelled by hand. Nothing says which cluster owns them.
                       With --destroy they are listed and you are asked, unless --force.
    --exclude-cluster <name>
                       Never delete resources labeled aether-cluster=<name>, nor chaos
                       firewalls labeled aether-chaos-cluster=<name>. Repeatable.
                       Adds to the built-in protected set (see below).
    --allow-protected  Disable protected-cluster filtering. Required to delete the standing
                       shared infrastructure listed below. Use deliberately.
    --destroy          Actually delete resources (default is dry-run).
    --force            Skip the confirmation: the 5-second countdown, or the question
                       --include-unlabelled asks (CI use).
    --help, -h         Print this help and exit.

PROTECTED BY DEFAULT (both label keys: aether-cluster and aether-chaos-cluster)
    test-pg            The standing PostgreSQL VM the cloud suites connect to. It is
                       aether-labeled but owned by NO integration run, so every catch-all
                       selector matches it. It was deleted this way on 2026-08-03 by a run
                       that failed before provisioning anything. Protection is enforced here
                       rather than at call sites because the call sites are what failed.

ENVIRONMENT
    HCLOUD_TOKEN       Required. Hetzner Cloud API token.
    AETHER_REAPER_SETTLE_S
                       Deletions are asynchronous: for this many seconds after them the reaper lists
                       again while anything selected is still there (default 60; 0 lists once).
    AETHER_REAPER_POLL_S
                       Seconds between those listings (default 5).

EXAMPLES
    cloud-reaper.sh                          # dry-run, list aether-* resources of every cluster
    cloud-reaper.sh --cluster aether-it      # dry-run, scope to one cluster
    cloud-reaper.sh --cluster aether-it --destroy
    cloud-reaper.sh --cluster aether-it --include-unlabelled   # plus unlabelled resources
    cloud-reaper.sh --destroy --force        # CI: nuke all aether resources

EXIT CODES
    0  — --destroy: the last listing taken after the deletions (the first one if nothing was selected)
         shows no selected resource; with --cluster <name>, nothing of the five kinds labelled for it
         is left. A deletion that failed earlier does not change this. Unlabelled resources left alone
         are counted in the last line and do not change the code.
         Dry run: the listings succeeded; resources may exist.
    1  — usage / setup error, --cluster naming a protected or excluded cluster, unlabelled deletion
         not confirmed, or a listing failed before any deletion (nothing deleted)
    2  — resources are still listed when AETHER_REAPER_SETTLE_S ends, or a listing failed after the
         deletions (resources may remain)

An API call succeeds only if curl exits 0 and the status is 2xx; a listing also has to contain its array
and meta.pagination.
EOF
}

# ---------------------------------------------------------------------------
# Argument parsing
# ---------------------------------------------------------------------------
CLUSTER=""
DESTROY=false
FORCE=false
INCLUDE_UNLABELLED=false
# Long-lived SHARED infrastructure that this reaper must never delete by default.
#
# `test-pg` is the standing PostgreSQL VM the cloud suites connect to. It is aether-labeled
# (`aether-cluster=test-pg`) but is NOT owned by any integration run, so every catch-all
# selector matches it. On 2026-08-03 a cloud run that failed during bootstrap — before
# provisioning anything — reached run-tests.sh's bare safety-net reap and deleted both the PG
# VM and its firewall. Nothing in the tool prevented it; the only protection was the caller
# remembering to pass --cluster, which the safety-net deliberately does not.
#
# Protection lives HERE rather than at each call site because the call sites are exactly what
# cannot be relied on: the failure above happened in a code path whose own comment asserted
# "the integration run owns every aether-labeled resource in the account" — a premise that was
# simply false. Escape hatch: --allow-protected.
PROTECTED_CLUSTERS=("test-pg")
ALLOW_PROTECTED=false

# require_cluster_name <option> <name> — refuses anything that is not a label value. An empty name (an
# unset variable in a caller) would otherwise read as "no --cluster" and select the whole account; a
# comma would add a second term to the selector; a newline breaks the list of excluded names handed to
# awk. A label value starts and ends alphanumeric, so an option taken as the name
# (`--cluster --destroy`) is refused too.
require_cluster_name() {
    case "$2" in
        ''|*[!A-Za-z0-9._-]*|[!A-Za-z0-9]*|*[!A-Za-z0-9]) log_err "$1: not a cluster name: '$2'"; exit 1 ;;
    esac
}

set_cluster() {
    [ -z "$CLUSTER" ] || { log_err "--cluster given more than once"; exit 1; }
    require_cluster_name --cluster "$1"
    CLUSTER="$1"
}

while [ $# -gt 0 ]; do
    case "$1" in
        --cluster)
            [ $# -ge 2 ] || { log_err "--cluster requires a value"; exit 1; }
            set_cluster "$2"
            shift 2
            ;;
        --cluster=*)
            set_cluster "${1#*=}"
            shift
            ;;
        --include-unlabelled) INCLUDE_UNLABELLED=true; shift ;;
        --exclude-cluster)
            [ $# -ge 2 ] || { log_err "--exclude-cluster requires a value"; exit 1; }
            require_cluster_name --exclude-cluster "$2"
            PROTECTED_CLUSTERS+=("$2")
            shift 2
            ;;
        --allow-protected) ALLOW_PROTECTED=true; shift ;;
        --destroy) DESTROY=true; shift ;;
        --force)   FORCE=true;   shift ;;
        --help|-h) usage; exit 0 ;;
        *)
            log_err "unknown argument: $1"
            usage >&2
            exit 1
            ;;
    esac
done

if [ "$INCLUDE_UNLABELLED" = true ] && [ -z "$CLUSTER" ]; then
    log_err "--include-unlabelled needs --cluster <name>; without --cluster they are selected already"
    exit 1
fi

# A protected or excluded cluster is never selected, so a reap of it would find nothing and report CLEAN.
if [ -n "$CLUSTER" ] && [ "$ALLOW_PROTECTED" != true ]; then
    for protected in "${PROTECTED_CLUSTERS[@]}"; do
        if [ "$protected" = "$CLUSTER" ]; then
            log_err "cluster '${CLUSTER}' is protected or excluded: nothing deleted or checked (--allow-protected lifts this)"
            exit 1
        fi
    done
fi

# ---------------------------------------------------------------------------
# Preflight
# ---------------------------------------------------------------------------
for dep in curl jq; do
    if ! command -v "$dep" >/dev/null 2>&1; then
        log_err "missing dependency: $dep"
        exit 1
    fi
done

SETTLE_S="${AETHER_REAPER_SETTLE_S:-60}"
POLL_S="${AETHER_REAPER_POLL_S:-5}"
case "$SETTLE_S" in *[!0-9]*) log_err "AETHER_REAPER_SETTLE_S: not a number of seconds: '${SETTLE_S}'"; exit 1 ;; esac
case "$POLL_S" in *[!0-9]*) log_err "AETHER_REAPER_POLL_S: not a number of seconds: '${POLL_S}'"; exit 1 ;; esac

if [ -z "${HCLOUD_TOKEN:-}" ]; then
    log_err "HCLOUD_TOKEN is not set."
    log_err "Export your Hetzner Cloud API token before running this script:"
    log_err "    export HCLOUD_TOKEN=<your-token>"
    exit 1
fi

API="https://api.hetzner.cloud/v1"

# Build the list of label selectors to query. We always perform the union client-side
# (Hetzner label selectors are AND-only; OR is implemented by multiple queries + dedupe).
#
# Selection matrix:
#   --cluster X                       ->  exactly aether-cluster=X and aether-chaos-cluster=X
#   --cluster X --include-unlabelled  ->  those, plus rows with no cluster label
#   (no flag)                         ->  ["aether-cluster", "aether-chaos-cluster", "aether-node-id"]
# With --cluster, `aether-node-id` is queried in both cases to find the unlabelled rows;
# the post-filter in list_resource decides what is selected.
if [ -n "$CLUSTER" ]; then
    SELECTORS=("aether-cluster=${CLUSTER}" "aether-chaos-cluster=${CLUSTER}" "aether-node-id")
    SELECTOR_DESC="aether-cluster=${CLUSTER},aether-chaos-cluster=${CLUSTER}"
    if [ "$INCLUDE_UNLABELLED" = true ]; then
        SELECTOR_DESC="${SELECTOR_DESC},aether-node-id without a cluster label"
    fi
else
    SELECTORS=("aether-cluster" "aether-chaos-cluster" "aether-node-id")
    SELECTOR_DESC=$(IFS=','; printf '%s' "${SELECTORS[*]}")
fi

# With --cluster: one "kind<TAB>id<TAB>name" line per unlabelled resource seen by the last inventory.
UNLABELLED_FILE=$(mktemp)
trap 'rm -f "$UNLABELLED_FILE"' EXIT

# ---------------------------------------------------------------------------
# HTTP wrappers
# ---------------------------------------------------------------------------
# hcloud_call <method> <path> [json-body]   — the only place that talks to the API. A call succeeds, and
# its body is printed, only if curl exits 0 AND the status is 2xx. Everything else is a failure: a
# transport error or a cut-off answer is not an empty account (#4604). Callers check the result
# explicitly, because errexit is off wherever a function runs under `||` or `if`.
hcloud_call() {
    local method="$1" path="$2" payload="${3:-}"
    local tmp http status=0
    local -a args=(-sS -w '%{http_code}' -X "$method" -H "Authorization: Bearer ${HCLOUD_TOKEN}")
    if [ -n "$payload" ]; then
        args+=(-H "Content-Type: application/json" -d "$payload")
    fi
    tmp=$(mktemp)
    http=$(curl "${args[@]}" -o "$tmp" "${API}${path}") || status=$?
    if [ "$status" -ne 0 ] || [[ "$http" != 2[0-9][0-9] ]]; then
        log_err "${method} ${path} failed (HTTP ${http:-none}, curl exit ${status}):"
        cat "$tmp" >&2
        rm -f "$tmp"
        return 1
    fi
    cat "$tmp"
    rm -f "$tmp"
}

hcloud_get()    { hcloud_call GET "$1"; }
hcloud_delete() { hcloud_call DELETE "$1" >/dev/null; }
# hcloud_post <path> [json-body]   — action endpoint; the body defaults to {}.
hcloud_post()   { local empty='{}'; hcloud_call POST "$1" "${2:-$empty}" >/dev/null; }

# ---------------------------------------------------------------------------
# Listing — returns "id<TAB>name<TAB>cluster_label" lines, one per resource.
# ---------------------------------------------------------------------------
# list_resource <plural-endpoint> <json-array-key>
#
# Queries Hetzner for every page of every selector in $SELECTORS, unions the results
# client-side (deduped by id), and with `--cluster X` keeps only rows owned by X —
# plus, with --include-unlabelled, rows owned by no cluster.
list_resource() {
    local endpoint="$1" key="$2"
    local body sel enc_selector page rows raw="" filtered
    for sel in "${SELECTORS[@]}"; do
        enc_selector=$(printf '%s' "$sel" | sed 's/=/%3D/g') || return 1
        page=1
        while [ -n "$page" ]; do
            if ! body=$(hcloud_get "/${endpoint}?label_selector=${enc_selector}&per_page=50&page=${page}"); then
                return 1
            fi
            # A 2xx answer without the listing is a failed listing, not an empty one, and one without
            # `meta.pagination` does not say whether it is the last page. `-s` also rejects an empty body,
            # which jq 1.6 would otherwise pass.
            if ! printf '%s' "$body" | jq -es --arg key "$key" \
                    'length == 1 and (.[0][$key] | type == "array") and (.[0].meta.pagination | type == "object")' \
                    >/dev/null 2>&1; then
                log_err "GET /${endpoint}: the answer is not one '${key}' array with meta.pagination"
                return 1
            fi
            # Column 3 is the OWNING cluster: `aether-cluster`, or — for a partition-chaos firewall,
            # which deliberately carries no `aether-cluster` (#1500) — `aether-chaos-cluster`. Every
            # filter below (orphan scope, protected clusters) reads it, so a chaos firewall is scoped
            # and protected exactly like the cluster it belongs to.
            rows=$(printf '%s\n' "$body" | jq -r --arg key "$key" '
                .[$key][]
                | [ (.id | tostring),
                    (.name // ""),
                    (if ((.labels["aether-cluster"] // "") != "") then .labels["aether-cluster"]
                     else (.labels["aether-chaos-cluster"] // "") end),
                    (.labels["aether-node-id"] // "") ]
                | @tsv') || return 1
            raw+="${rows}"$'\n'
            page=$(printf '%s\n' "$body" | jq -r '.meta.pagination.next_page // empty') || return 1
        done
    done

    # Ownership post-filter for --cluster X. `$3 "" == c ""` compares as text: awk would
    # otherwise take cluster "1.0" for cluster "1".
    if [ -n "$CLUSTER" ]; then
        printf '%s' "$raw" | awk -F'\t' -v kind="$endpoint" '
            $1 != "" && $3 == "" && !seen[$1]++ { printf "%s\t%s\t%s\n", kind, $1, $2 }' \
            >> "$UNLABELLED_FILE" || return 1
        filtered=$(printf '%s' "$raw" | awk -F'\t' -v c="$CLUSTER" -v unlabelled="$INCLUDE_UNLABELLED" '
            $1 != "" && ($3 "" == c "" || ($3 == "" && unlabelled == "true"))') || return 1
    else
        filtered="$raw"
    fi

    # Protected-cluster drop. Applied AFTER every selector mode converges here, so no mode —
    # including the catch-all no-flag one the run-tests.sh safety net uses — can bypass it.
    # `--allow-protected` is the deliberate escape hatch.
    if [ "$ALLOW_PROTECTED" != true ] && [ ${#PROTECTED_CLUSTERS[@]} -gt 0 ]; then
        protected_csv=$(IFS='|'; printf '%s' "${PROTECTED_CLUSTERS[*]}")
        filtered=$(printf '%s' "$filtered" | awk -F'\t' -v prot="$protected_csv" '
            BEGIN { n = split(prot, p, "|") }
            {
                for (i = 1; i <= n; i++) {
                    if ($3 "" == p[i] "") { next }
                }
                print
            }') || return 1
    fi

    # Dedupe by id (col 1), strip trailing tab columns we no longer need.
    printf '%s' "$filtered" | awk -F'\t' '
        $1 != "" && !seen[$1]++ {
            printf "%s\t%s\t%s\n", $1, $2, $3
        }'
}

# ---------------------------------------------------------------------------
# Per-resource handlers
# ---------------------------------------------------------------------------
process_servers() {
    local lines
    lines=$(list_resource "servers" "servers") || return 1
    SERVER_LINES="$lines"
    [ -z "$lines" ] && { SERVER_COUNT=0; return 0; }
    SERVER_COUNT=$(printf '%s\n' "$lines" | wc -l | tr -d ' ')
}

process_floating_ips() {
    local lines
    lines=$(list_resource "floating_ips" "floating_ips") || return 1
    FIP_LINES="$lines"
    [ -z "$lines" ] && { FIP_COUNT=0; return 0; }
    FIP_COUNT=$(printf '%s\n' "$lines" | wc -l | tr -d ' ')
}

process_firewalls() {
    local lines
    lines=$(list_resource "firewalls" "firewalls") || return 1
    FW_LINES="$lines"
    [ -z "$lines" ] && { FW_COUNT=0; return 0; }
    FW_COUNT=$(printf '%s\n' "$lines" | wc -l | tr -d ' ')
}

process_networks() {
    local lines
    lines=$(list_resource "networks" "networks") || return 1
    NET_LINES="$lines"
    [ -z "$lines" ] && { NET_COUNT=0; return 0; }
    NET_COUNT=$(printf '%s\n' "$lines" | wc -l | tr -d ' ')
}

process_ssh_keys() {
    local lines
    lines=$(list_resource "ssh_keys" "ssh_keys") || return 1
    KEY_LINES="$lines"
    [ -z "$lines" ] && { KEY_COUNT=0; return 0; }
    KEY_COUNT=$(printf '%s\n' "$lines" | wc -l | tr -d ' ')
}

# ---------------------------------------------------------------------------
# Pretty printing
# ---------------------------------------------------------------------------
print_section() {
    local title="$1" lines="$2" count="$3"
    printf '%b%s%b (%d)\n' "$BOLD" "$title" "$NC" "$count"
    if [ "$count" -eq 0 ]; then
        printf '    (none)\n'
        return
    fi
    printf '    %-12s %-40s %s\n' "ID" "NAME" "CLUSTER"
    printf '    %-12s %-40s %s\n' "------------" "----------------------------------------" "-------"
    while IFS=$'\t' read -r id name cluster; do
        [ -z "$id" ] && continue
        printf '    %-12s %-40s %s\n' "$id" "$name" "${cluster:-(unlabelled)}"
    done <<< "$lines"
}

print_inventory() {
    local label="$1"
    echo
    printf '%b===== Hetzner Aether resources — %s =====%b\n' "$BOLD" "$label" "$NC"
    print_section "Servers"      "$SERVER_LINES" "$SERVER_COUNT"
    print_section "Floating IPs" "$FIP_LINES"    "$FIP_COUNT"
    print_section "Firewalls"    "$FW_LINES"     "$FW_COUNT"
    print_section "Networks"     "$NET_LINES"    "$NET_COUNT"
    print_section "SSH Keys"     "$KEY_LINES"    "$KEY_COUNT"
    echo
    printf '  TOTAL: servers=%d  floating_ips=%d  firewalls=%d  networks=%d  ssh_keys=%d\n' \
        "$SERVER_COUNT" "$FIP_COUNT" "$FW_COUNT" "$NET_COUNT" "$KEY_COUNT"
}

# ---------------------------------------------------------------------------
# Inventory all resources
# ---------------------------------------------------------------------------
SERVER_LINES="" FIP_LINES="" FW_LINES="" NET_LINES="" KEY_LINES=""
SERVER_COUNT=0 FIP_COUNT=0 FW_COUNT=0 NET_COUNT=0 KEY_COUNT=0

inventory() {
    SERVER_LINES="" FIP_LINES="" FW_LINES="" NET_LINES="" KEY_LINES=""
    SERVER_COUNT=0 FIP_COUNT=0 FW_COUNT=0 NET_COUNT=0 KEY_COUNT=0
    : > "$UNLABELLED_FILE"
    process_servers &&
        process_floating_ips &&
        process_firewalls &&
        process_networks &&
        process_ssh_keys
}

unlabelled_count() {
    wc -l < "$UNLABELLED_FILE" | tr -d ' '
}

# Printed last on every path, so a caller that keeps only the tail of the output still sees it.
report_left_alone() {
    local n
    n=$(unlabelled_count)
    if [ "$INCLUDE_UNLABELLED" = false ] && [ "$n" -gt 0 ]; then
        log_warn "${n} unlabelled resource(s) (aether-node-id, no cluster label) left alone, possibly another cluster's; --include-unlabelled lists them"
    fi
}

# ---------------------------------------------------------------------------
# Destroy paths
# ---------------------------------------------------------------------------
FAILURES=0
# " <kind>:<id> " per resource whose deletion failed in the latest attempt on it.
FAILED=" "

note_failure() {  # <kind> <id>
    FAILURES=$((FAILURES + 1))
    FAILED="${FAILED}$1:$2 "
}

destroy_server() {
    local id="$1" name="$2"
    log_step "delete server ${id} (${name})"
    if hcloud_delete "/servers/${id}"; then
        log_ok "server ${id} deleted"
    else
        log_err "server ${id} delete failed"
        note_failure server "$id"
    fi
}

# Floating IPs require unassigning before deletion if attached to a server.
destroy_floating_ip() {
    local id="$1" name="$2"
    local body server_id
    if body=$(hcloud_get "/floating_ips/${id}"); then
        server_id=$(printf '%s\n' "$body" | jq -r '.floating_ip.server // empty') || server_id=""
    else
        server_id=""
    fi

    if [ -n "$server_id" ]; then
        log_step "unassign floating_ip ${id} (${name}) from server ${server_id}"
        if ! hcloud_post "/floating_ips/${id}/actions/unassign"; then
            log_err "floating_ip ${id} unassign failed"
            note_failure floating_ip "$id"
            return
        fi
    fi

    log_step "delete floating_ip ${id} (${name})"
    if hcloud_delete "/floating_ips/${id}"; then
        log_ok "floating_ip ${id} deleted"
    else
        log_err "floating_ip ${id} delete failed"
        note_failure floating_ip "$id"
    fi
}

# Firewalls must be detached from all resources before deletion.
destroy_firewall() {
    local id="$1" name="$2"
    local body applied
    if body=$(hcloud_get "/firewalls/${id}"); then
        applied=$(printf '%s\n' "$body" \
            | jq -c '[ .firewall.applied_to[]? | {type, server: (.server.id // null), label_selector: (.label_selector.selector // null)} ]') \
            || applied="[]"
    else
        applied="[]"
    fi

    if [ -n "$applied" ] && [ "$applied" != "[]" ]; then
        log_step "detach firewall ${id} (${name}) from $(printf '%s' "$applied" | jq 'length') resource(s)"
        # Build a remove_from_resources payload mirroring the applied_to array.
        local payload
        payload=$(printf '%s' "$applied" | jq '{remove_from: [
            .[] | if .type == "server"
                  then {type:"server", server:{id: .server}}
                  else {type:"label_selector", label_selector:{selector: .label_selector}}
                  end
        ]}')
        if ! hcloud_post "/firewalls/${id}/actions/remove_from_resources" "$payload"; then
            log_err "firewall ${id} detach failed"
            note_failure firewall "$id"
            return
        fi
    fi

    log_step "delete firewall ${id} (${name})"
    if hcloud_delete "/firewalls/${id}"; then
        log_ok "firewall ${id} deleted"
    else
        log_err "firewall ${id} delete failed"
        note_failure firewall "$id"
    fi
}

destroy_network() {
    local id="$1" name="$2"
    log_step "delete network ${id} (${name})"
    if hcloud_delete "/networks/${id}"; then
        log_ok "network ${id} deleted"
    else
        log_err "network ${id} delete failed"
        note_failure network "$id"
    fi
}

destroy_ssh_key() {
    local id="$1" name="$2"
    log_step "delete ssh_key ${id} (${name})"
    if hcloud_delete "/ssh_keys/${id}"; then
        log_ok "ssh_key ${id} deleted"
    else
        log_err "ssh_key ${id} delete failed"
        note_failure ssh_key "$id"
    fi
}

iterate_lines() {
    local lines="$1" handler="$2"
    [ -z "$lines" ] && return 0
    while IFS=$'\t' read -r id name _cluster; do
        [ -z "$id" ] && continue
        "$handler" "$id" "$name"
    done <<< "$lines"
}

# repeat_in <retry-set> <kind> <lines> <handler> — handler for each listed resource in the set.
repeat_in() {
    local retry="$1" kind="$2" lines="$3" handler="$4"
    [ -z "$lines" ] && return 0
    while IFS=$'\t' read -r id name _cluster; do
        case "$retry" in *" ${kind}:${id} "*) "$handler" "$id" "$name" ;; esac
    done <<< "$lines"
}

# Repeats the deletions that failed, for what the latest listing still shows. A DELETE that was accepted
# is not sent again: its resource only has to disappear.
repeat_failed() {
    local retry="$FAILED"
    FAILED=" "
    repeat_in "$retry" server      "$SERVER_LINES" destroy_server
    repeat_in "$retry" floating_ip "$FIP_LINES"    destroy_floating_ip
    repeat_in "$retry" firewall    "$FW_LINES"     destroy_firewall
    repeat_in "$retry" network     "$NET_LINES"    destroy_network
    repeat_in "$retry" ssh_key     "$KEY_LINES"    destroy_ssh_key
}

# ---------------------------------------------------------------------------
# Main flow
# ---------------------------------------------------------------------------
log_info "selectors: ${SELECTOR_DESC}"
if [ "$ALLOW_PROTECTED" = true ]; then
    log_warn "protected-cluster filtering DISABLED (--allow-protected) — shared infrastructure IS deletable"
else
    log_info "protected (never deleted): $(IFS=','; printf '%s' "${PROTECTED_CLUSTERS[*]}")"
fi
log_info "endpoint: ${API}"
[ "$DESTROY" = true ] && log_warn "MODE: DESTROY (resources WILL be deleted)" \
                      || log_info "MODE: dry-run (no deletions)"

if ! inventory; then
    log_err "listing failed — nothing deleted, and what exists is unknown"
    exit 1
fi
print_inventory "current state"

SCOPE="account"
[ -n "$CLUSTER" ] && SCOPE="cluster '${CLUSTER}'"

TOTAL=$((SERVER_COUNT + FIP_COUNT + FW_COUNT + NET_COUNT + KEY_COUNT))

if [ "$DESTROY" = false ]; then
    echo
    if [ "$TOTAL" -eq 0 ]; then
        log_ok "no aether-labeled resources found — ${SCOPE} is CLEAN"
    else
        log_info "dry-run complete — pass --destroy to actually delete the ${TOTAL} resource(s) above"
    fi
    report_left_alone
    exit 0
fi

if [ "$TOTAL" -eq 0 ]; then
    echo
    log_ok "nothing to destroy — already clean"
    report_left_alone
    exit 0
fi

# ---------- destruction confirmation ----------
echo
log_warn "About to DELETE ${TOTAL} Hetzner resource(s) listed above."
log_warn "Selectors: ${SELECTOR_DESC}"
if [ "$INCLUDE_UNLABELLED" = true ] && [ "$(unlabelled_count)" -gt 0 ]; then
    log_warn "$(unlabelled_count) of them carry NO cluster label and may belong to another cluster:"
    while IFS=$'\t' read -r kind id name; do
        printf '    %-14s %-12s %s\n' "$kind" "$id" "$name"
    done < "$UNLABELLED_FILE"
    if [ "$FORCE" = false ]; then
        printf 'Delete all %d resource(s), including these unlabelled ones? [y/N] ' "$TOTAL"
        answer=""
        read -r answer || true
        case "$answer" in
            y|Y|yes) ;;
            *) echo; log_err "not confirmed — nothing deleted"; exit 1 ;;
        esac
    fi
elif [ "$FORCE" = false ]; then
    log_warn "Press Ctrl-C within 5 seconds to abort..."
    for i in 5 4 3 2 1; do
        printf '%b  %ds...%b\n' "$YELLOW" "$i" "$NC"
        sleep 1
    done
fi

echo
log_step "destruction phase"

# Order matters: servers → floating IPs → firewalls → networks → SSH keys.
# (Servers may pin floating IPs, firewalls, and networks. SSH keys are leaves.)
iterate_lines "$SERVER_LINES" destroy_server
iterate_lines "$FIP_LINES"    destroy_floating_ip
iterate_lines "$FW_LINES"     destroy_firewall
iterate_lines "$NET_LINES"    destroy_network
iterate_lines "$KEY_LINES"    destroy_ssh_key

# ---------- post-destruction verification ----------
# Deletions are asynchronous at the cloud, so one listing is not enough (#4604): list until nothing
# selected is left or SETTLE_S has passed. The last listing decides.
echo
log_step "post-destruction verification"
DEADLINE=$((SECONDS + 10#$SETTLE_S))
while :; do
    if ! inventory; then
        log_err "incomplete cleanup: listing failed after the deletions (${FAILURES} delete failure(s)); resources may remain"
        exit 2
    fi
    REMAINING=$((SERVER_COUNT + FIP_COUNT + FW_COUNT + NET_COUNT + KEY_COUNT))
    [ "$REMAINING" -eq 0 ] && break
    [ "$SECONDS" -ge "$DEADLINE" ] && break
    log_info "${REMAINING} resource(s) still listed; listing again in ${POLL_S}s"
    sleep "$POLL_S"
    repeat_failed
done
print_inventory "after destroy"

echo
if [ "$REMAINING" -gt 0 ]; then
    log_err "incomplete cleanup: ${REMAINING} resource(s) still present after ${SETTLE_S}s, ${FAILURES} delete failure(s)"
    report_left_alone
    exit 2
fi

log_ok "all selected resources destroyed (${TOTAL} total) — ${SCOPE} is CLEAN"
report_left_alone
exit 0
