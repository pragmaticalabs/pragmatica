#!/bin/bash
# Shared helpers for soak-verdict.sh and soak-report.sh (sourced, not executed).
#
# Invariant (#4057): a soak criterion passes only on observed data. A query that returns nothing,
# a Prometheus or management API that cannot be reached, a missing k6 CSV: none of these is a number.
# Every reader below returns the literal ABSENT for them, and every criterion maps ABSENT to UNKNOWN,
# which fails the overall verdict. Nothing in this file turns missing data into 0.

ABSENT="ABSENT"

# "n/a" is the displayed form of ABSENT; both count as absent.
is_absent() {
    [ "$1" = "$ABSENT" ] || [ "$1" = "n/a" ]
}

# Plain decimal numbers only: NaN, +Inf, empty and exponent forms (bc cannot read them) are ABSENT.
normalize_number() {
    if [[ "$1" =~ ^-?[0-9]+(\.[0-9]+)?$ ]]; then
        echo "$1"
    else
        echo "$ABSENT"
    fi
}

# First series of an instant query; ABSENT on empty result, curl failure or a non-numeric value.
prom_query() {
    local raw value
    raw=$(curl -sf "${PROM_URL}/api/v1/query" --data-urlencode "query=$1" 2>/dev/null) || { echo "$ABSENT"; return; }
    value=$(echo "$raw" | jq -r '.data.result[0].value[1] // empty' 2>/dev/null) || value=""
    normalize_number "$value"
}

# Sum over all series of an instant query; ABSENT when there is no series at all.
prom_query_all() {
    local raw value
    raw=$(curl -sf "${PROM_URL}/api/v1/query" --data-urlencode "query=$1" 2>/dev/null) || { echo "$ABSENT"; return; }
    value=$(echo "$raw" | jq -r 'if (.data.result | type) == "array" and (.data.result | length) > 0
                                 then [.data.result[].value[1] | tonumber] | add else empty end' 2>/dev/null) || value=""
    normalize_number "$value"
}

# k6 writes ~18 CSV rows per request, so a 4-hour soak CSV is tens of GB (a 3-minute 10-VU run was 5.2 GB, one awk pass
# over it 127 s): read it ONCE. k6_load_samples extracts the http_req_duration rows (timestamp,value) into a temp file
# with one grep pass; k6_p99_ms then works on that small file. Call k6_load_samples in the main shell (not in $(...)),
# once per script. K6_SAMPLES stays empty when there is no CSV or it has no http_req_duration rows.
K6_SAMPLES=""
K6_TMP=""

k6_load_samples() {
    local csv="$1"
    K6_SAMPLES=""
    [ -n "$csv" ] && [ -s "$csv" ] || return 0
    K6_TMP=$(mktemp -d)
    trap 'rm -rf "$K6_TMP"' EXIT
    grep -a '^http_req_duration,' "$csv" | cut -d, -f2,3 > "$K6_TMP/samples" || true
    [ -s "$K6_TMP/samples" ] && K6_SAMPLES="$K6_TMP/samples"
    return 0
}

# P99 (ms, nearest rank) of the k6 http_req_duration samples in hour N (1-based) of the run, counted from the first
# sample. ABSENT when there are no samples at all or hour N has none.
k6_p99_ms() {
    local hour="$1" t0 count idx sorted
    [ -n "$K6_SAMPLES" ] || { echo "$ABSENT"; return; }
    t0=$(awk -F, '$1 ~ /^[0-9]+$/ { if (m == "" || $1 + 0 < m + 0) m = $1 } END { print m }' "$K6_SAMPLES")
    [ -n "$t0" ] || { echo "$ABSENT"; return; }
    sorted=$(awk -F, -v t0="$t0" -v h="$hour" \
        '$1 ~ /^[0-9]+$/ && $2 ~ /^[0-9]+(\.[0-9]+)?$/ && int(($1 - t0) / 3600) + 1 == h { print $2 }' "$K6_SAMPLES" | sort -g)
    [ -n "$sorted" ] || { echo "$ABSENT"; return; }
    count=$(echo "$sorted" | wc -l | tr -d ' ')
    idx=$(( (count * 99 + 99) / 100 ))
    normalize_number "$(echo "$sorted" | sed -n "${idx}p")"
}

# Number of cluster members NOT in state "Member" (Suspect, Departing, Dead, ...), from the node's versioned
# management API (TLS, self-signed: -k). Set AETHER_API_KEY when the node enforces a key (the default is fail-closed: 401 without one).
# ABSENT when the API is unreachable, refuses, or returns no member list.
non_member_count() {
    local raw value
    local auth=()
    [ -n "${AETHER_API_KEY:-}" ] && auth=(-H "X-API-Key: ${AETHER_API_KEY}")
    raw=$(curl -sfk ${auth[@]+"${auth[@]}"} "${MGMT_URL}/api/v1/cluster/membership" 2>/dev/null) || { echo "$ABSENT"; return; }
    value=$(echo "$raw" | jq -r 'if (.members | type) == "array"
                                 then [.members[] | select(.state != "Member")] | length else empty end' 2>/dev/null) || value=""
    normalize_number "$value"
}

# Formatters: ABSENT in, "n/a" out (never 0).
fmt_bytes_to_mb() {
    if is_absent "$1"; then echo "n/a"; else echo "scale=${2:-1}; $1 / 1048576" | bc; fi
}

fmt_pct_change() {
    if is_absent "$1" || is_absent "$2"; then echo "n/a"; return; fi
    if [ "$(echo "$1 == 0" | bc)" = "1" ]; then echo "n/a"; return; fi
    echo "scale=1; ($2 - $1) * 100 / $1" | bc
}

fmt_ms() {
    if is_absent "$1"; then echo "n/a"; else echo "$1"; fi
}

# True when every argument is a number (none ABSENT).
all_present() {
    local v
    for v in "$@"; do
        is_absent "$v" && return 1
    done
    return 0
}
