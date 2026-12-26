#!/bin/bash
# common.sh — Shared functions for Aether integration tests

LIB_DIR_COMMON="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
source "${LIB_DIR_COMMON}/json.sh"
source "${LIB_DIR_COMMON}/capture.sh"

# Colors
RED='\033[0;31m'; GREEN='\033[0;32m'; YELLOW='\033[1;33m'; BLUE='\033[0;34m'; NC='\033[0m'

# Environment
: "${TARGET_HOST:?TARGET_HOST must be set}"

# MGMT_PORT = base of the per-node direct mgmt port range (set by run-tests.sh:
# 5151 for cluster A, 5161 for cluster B). MGMT_PORT+i resolves to node-{i+1}'s
# direct host-mapped mgmt port (gateway-bypass; used by per-node probes such as
# wait_for_cluster_ready and rotate_mgmt_entry_point on cloud env).
MGMT_PORT="${MGMT_PORT:-5151}"
APP_PORT="${APP_PORT:-8070}"
LB_PORT="${LB_PORT:-9090}"
LB_MGMT_PORT="${LB_MGMT_PORT:-9091}"
# MGMT_ENTRY_POINT is the cluster's stable management endpoint. On docker/remote
# this resolves to the nginx mgmt-gateway sidecar (aether-{a,b}-mgmt-gateway,
# host ports 5150 / 5160). The gateway round-robins /api/* across all 5 cores
# and skips dead upstreams via proxy_next_upstream, so the endpoint survives
# killing any single core including the leader. On cloud (no gateway yet) it
# resolves to a specific VM and rotate_mgmt_entry_point() handles failover.
MGMT_ENTRY_POINT="${MGMT_ENTRY_POINT:-http://${TARGET_HOST}:5150}"
# App traffic → LB public port; management API → MGMT_ENTRY_POINT (witness or LB).
CLUSTER_ENDPOINT="${CLUSTER_ENDPOINT:-${MGMT_ENTRY_POINT}}"
# One identity per run for per-run scratch state (see _live_endpoint_sticky_file). Minted and
# exported here when run-tests.sh sources this file; each suite it spawns inherits the exported
# value and keeps it on its own `source`. A standalone suite or tool run mints its own. Exporting
# AETHER_RUN_ID by hand shares that state across runs — the stale-endpoint hazard it exists to stop.
export AETHER_RUN_ID="${AETHER_RUN_ID:-$$-$(date +%s)}"
case "${CLOUD_PIN_RETRY_S:-30}" in
    ''|*[!0-9]*) echo "[WARN]  CLOUD_PIN_RETRY_S='${CLOUD_PIN_RETRY_S}' is not whole seconds; using 30" >&2
                 export CLOUD_PIN_RETRY_S=30 ;;
esac
APP_ENDPOINT="${APP_ENDPOINT:-http://${TARGET_HOST}:${LB_PORT}}"
LB_ENDPOINT="${LB_ENDPOINT:-http://${TARGET_HOST}:${LB_PORT}}"
# Direct node access (legitimate per-node queries — e.g., "is METRICS ACTIVE on node-2?").
# NOT a client-side failover mechanism. Management calls go through MGMT_ENTRY_POINT.
DIRECT_ENDPOINT="http://${TARGET_HOST}:${MGMT_PORT}"
API_KEY="${AETHER_API_KEY:-aether-integration-test-key}"
ADMIN_API_KEY="${AETHER_ADMIN_API_KEY:-${API_KEY}}"
VIEWER_API_KEY="${AETHER_VIEWER_API_KEY:-}"
OPERATOR_API_KEY="${AETHER_OPERATOR_API_KEY:-${API_KEY}}"
export AETHER_API_KEY="${API_KEY}"

# ---------------------------------------------------------------------------
# Aether CLI
# ---------------------------------------------------------------------------
AETHER_CLI="aether -c ${TARGET_HOST}:${LB_PORT}"
NODE_COUNT="${NODE_COUNT:-5}"

# Run an Aether CLI command against MGMT_ENTRY_POINT (the pinned operator node).
# The cluster's HttpForwardRequest mechanism routes the command to the appropriate
# node internally.
#
# Resilience: during destructive suites the pinned node may be temporarily dead
# (killed by a chaos test). If MGMT_ENTRY_POINT does not respond to /health/live
# within 2s, rotate once to any live core node and use that for this call only —
# the per-call override keeps the pinned-endpoint contract for the next invocation,
# so forwarding bugs still surface on the happy path.
aether_failover() {
    local timeout="${AETHER_CLI_TIMEOUT:-30}"
    local host_port="${MGMT_ENTRY_POINT#*://}"
    if ! curl -sfk -m 2 -H "X-API-Key: ${API_KEY}" "${MGMT_ENTRY_POINT}/health/live" >/dev/null 2>&1; then
        # Pinned endpoint is dead (e.g. a chaos test killed it). Delegate the live-node
        # scan to the SINGLE resolver rather than re-implementing it here. _resolve_live_endpoint
        # is the one place cloud (per-VM <publicIp>:CLOUD_MGMT_PORT), docker seed-port, and
        # label-discovery resolution lives, so the CLOUD_MGMT_PORT and #33 fixes apply
        # automatically. This removes the latent bug where the old inline cloud scan used
        # MGMT_PORT (the docker host-mapped range, always wrong on cloud) instead of
        # CLOUD_MGMT_PORT. Per-call override only: MGMT_ENTRY_POINT stays pinned for the
        # next invocation, so forwarding bugs still surface on the happy path.
        local live
        if live=$(_resolve_live_endpoint); then
            host_port="${live#*://}"
        fi
    fi
    local cli_tls_flag=""
    if [ "${MGMT_SCHEME}" = "https" ]; then
        cli_tls_flag="--tls-skip-verify"
    fi
    # Hard outer bound (#441 read-fragility class): --request-timeout caps the HTTP request
    # once it is in flight, but the CLI (a JVM) can still hang in connect/DNS/TLS phases
    # against a dead-but-routable endpoint — the 2026-07-15 cloud-jvm run hung 3.5h inside
    # a fully-silenced `cluster_leader → aether_failover → aether` chain after the whole
    # cluster-B fleet died. coreutils `timeout` closes that class for EVERY CLI call site;
    # when it is not installed the invocation runs unbounded exactly as before.
    if command -v timeout >/dev/null 2>&1; then
        AETHER_API_KEY="${API_KEY}" timeout "$((timeout + 30))s" aether -c "${MGMT_SCHEME}://${host_port}" "--request-timeout=${timeout}" ${cli_tls_flag} "$@"
    else
        AETHER_API_KEY="${API_KEY}" aether -c "${MGMT_SCHEME}://${host_port}" "--request-timeout=${timeout}" ${cli_tls_flag} "$@"
    fi
}

# Query a CLI command and extract a single field (--format value --field)
# Usage: aether_field <command> <field>
# Example: aether_field status cluster.nodeCount
aether_field() {
    local command="$1" field="$2"
    # Split $command on spaces so multi-word subcommands like "cluster topology" pass as
    # separate args to picocli — quoting them as one string makes picocli see a literal
    # "cluster topology" token that matches no subcommand.
    # shellcheck disable=SC2086
    aether_failover $command --format value --field "$field"
}

# Query a CLI command and return full JSON output
# Usage: aether_json <command> [extra-args...]
# Example: aether_json status
aether_json() {
    local command="$1"; shift
    # Split $command on spaces (see aether_field for rationale).
    # shellcheck disable=SC2086
    aether_failover $command --format json "$@"
}

# ---------------------------------------------------------------------------
# Logging
# ---------------------------------------------------------------------------
# Prefix log lines with `[SUITE/TEST]` when SUITE_TAG (and optionally TEST_TAG) is set
# by `run_suite`/`run_test`. Without this, parallel cluster A suites interleave their
# output and attribution becomes impossible — e.g. session 2026-05-10c misattributed a
# 4256s "deploy" duration to the wrong suite because the stdout of two parallel suites
# arrived in undefined order. Empty when no SUITE_TAG (e.g. lib code that runs outside
# a suite context).
_log_prefix() {
    if [ -n "${SUITE_TAG:-}" ]; then
        printf '[%s%s] ' "$SUITE_TAG" "${TEST_TAG:+/$TEST_TAG}"
    fi
}

# deadline_in <seconds>: the absolute `$SECONDS` value a poll loop compares against, reached NO SOONER than <seconds> of wall time from now.
# `$((SECONDS + N))` is not that: `$SECONDS` counts whole seconds from integer boundaries of the shell's own clock, so it expires after
# anywhere in (N-1, N] seconds, and a short budget (an 8s node-removal wait, a 5s partition hold) can lose most of a second, or all of
# it for N=1 (#1887: a 1s stub deadline expired after one slow call). This one is in [N, N+1). A budget of 0 stays "already expired".
deadline_in() {
    if [ "${1:-0}" -gt 0 ] 2>/dev/null; then
        echo $((SECONDS + $1 + 1))
    else
        echo "$SECONDS"
    fi
}

log_info()  { echo -e "${GREEN}[INFO]${NC}  $(_log_prefix)$1"; }
log_warn()  { echo -e "${YELLOW}[WARN]${NC}  $(_log_prefix)$1"; }
log_error() { echo -e "${RED}[ERROR]${NC} $1"; }
log_pass()  { echo -e "${GREEN}[PASS]${NC}  $(_log_prefix)$1"; }
# log_fail: cosmetic-only used to lie about results. Now increments a per-test
# latch (TEST_FAIL_COUNT) that run_test consults — so any test that emits a
# [FAIL] line is recorded as failing even if the test function happened to
# `return 0` afterwards (a real bug pattern: helpers report failure via log_fail
# without latching, the caller's last command was an unrelated `true`, and
# the test was counted as PASS).
#
# #1511: the latch is a shell variable, so a [FAIL] from a subshell or a background worker (`( ... ) &`,
# `$( ... )`) never reached it, and a [FAIL] outside any run_test (cleanup) was not counted at all: the
# suite reported PASS over its own logged failure. Every [FAIL] is therefore also appended to a
# per-run file, which subshells share with the process that sourced this library; run_test counts
# the lines its test added, and print_summary counts the rest against the suite.
if [ "${HARNESS_FAIL_FILE_OWNER:-}" != "$$" ] || [ ! -f "${HARNESS_FAIL_FILE:-}" ]; then
    HARNESS_FAIL_FILE=$(mktemp "${TMPDIR:-/tmp}/harness-fail.XXXXXX")
    HARNESS_FAIL_FILE_OWNER=$$
    HARNESS_FAIL_CONSUMED=0
fi
_harness_fail_lines() {
    if [ -f "${HARNESS_FAIL_FILE:-}" ]; then
        wc -l < "$HARNESS_FAIL_FILE" | tr -d ' '
    else
        echo 0
    fi
}
log_fail()  {
    echo -e "${RED}[FAIL]${NC}  $(_log_prefix)$1"
    TEST_FAIL_COUNT=$(( ${TEST_FAIL_COUNT:-0} + 1 ))
    printf '%s: %s\n' "${TEST_TAG:-outside-a-test}" "$1" >> "${HARNESS_FAIL_FILE:-/dev/null}" 2>/dev/null || true
    # Evidence at the instant of the first [FAIL] of a test (lib/capture.sh); inert outside run-tests.sh.
    _failcap_on_fail || true
}
log_step()  { echo -e "${BLUE}[STEP]${NC}  $(_log_prefix)$1"; }

# ---------------------------------------------------------------------------
# HTTP helpers — management API
# Retained for tests that need raw HTTP access (status codes, custom headers)
# ---------------------------------------------------------------------------
# Discover a live cluster management endpoint via the Docker daemon label index,
# bypassing the fixed seed host-port range (MGMT_PORT..MGMT_PORT+N-1).
#
# WHY this exists: destructive suites (02-chaos, 03-scaling) kill compose-seed
# nodes; CTM auto-heals by provisioning KSUID-named replacement containers
# (aether-<cluster>-node-<ksuid>, label aether.provisioned-by=ctm). Over a suite
# ALL five original seeds can be replaced. Replacements publish their in-container
# management port (8080) to an *ephemeral* host port chosen by Docker
# (DockerComputeProvider.buildRunCommand `-p 8080`), NOT to the deterministic
# 5161..5165 seed slots. So once every seed is gone, the seed-range port scan in
# _resolve_live_endpoint / aether_failover / rotate_mgmt_entry_point finds nothing
# and every management call returns '' (http_code 000) — the `got ''` cascade.
#
# This helper asks the remote Docker daemon for any RUNNING container labeled
# `aether.cluster=${CLUSTER_ID}`, resolves its host-published 8080/tcp port via
# `docker port`, and prints `http://${TARGET_HOST}:<host-port>` for the first one
# that answers /health/live. Every node (seed OR replacement) runs management on
# in-container port 8080 (Dockerfile EXPOSE 8080 + MANAGEMENT_PORT=8080), so this
# survives arbitrary seed replacement.
#
# Docker/remote only: cloud nodes have per-VM public IPs (rotate_mgmt_entry_point
# handles cloud failover via cloud_public_ip). Returns the URL on stdout / rc 0 on
# success; rc 1 (no output) when no live labeled container is reachable.
#
# Result is cached for DISCOVER_TTL seconds (default 5) so the common case — every
# api_get calling _resolve_live_endpoint — doesn't pay an SSH round-trip per call.
# The cache is invalidated implicitly because the cached URL is re-probed with a
# cheap local curl before reuse.
_LABEL_DISCOVERED_ENDPOINT=""
_LABEL_DISCOVERED_AT=0
_discover_endpoint_by_label() {
    [ "${ENV_TYPE:-docker}" = "cloud" ] && return 1
    local cluster="${CLUSTER_ID:-}"
    [ -z "$cluster" ] && return 1

    # Cache hit: reuse a previously discovered endpoint if it still answers and the
    # entry is fresh. The local curl probe is ~50ms vs a ~300ms+ SSH round-trip.
    local now ttl="${DISCOVER_TTL:-5}"
    now=$(date +%s)
    if [ -n "$_LABEL_DISCOVERED_ENDPOINT" ] && [ $((now - _LABEL_DISCOVERED_AT)) -lt "$ttl" ]; then
        if curl -sfk -m 2 -H "X-API-Key: ${API_KEY}" "${_LABEL_DISCOVERED_ENDPOINT}/health/live" >/dev/null 2>&1; then
            echo "$_LABEL_DISCOVERED_ENDPOINT"
            return 0
        fi
    fi

    # Single SSH round-trip: list running containers for this cluster and, for each,
    # emit the host port that maps to in-container 8080/tcp. `docker port <name> 8080/tcp`
    # prints lines like `0.0.0.0:33191` / `[::]:33191` / `127.0.0.1:33191`; the trailing
    # port is identical across the address families, so we take the port from the FIRST
    # line regardless of bind address (`sed 's/.*://'`). The previous parser grepped
    # specifically for `0.0.0.0:` and silently dropped containers whose 8080 was published
    # only on `[::]:` (IPv6-only mapping) or `127.0.0.1:` — which left every fixed-seed-dead
    # cluster running on CTM replacements unreachable (rc=7 wedge, #33). If `docker port`
    # emits nothing (rare daemon states), fall back to the inspect-based HostPort lookup so
    # any RUNNING labeled container with a published 8080 is still discoverable.
    # Compose seeds map 8080 to their fixed slot (e.g. node-1 -> 5161); CTM replacements map
    # to a Docker-chosen ephemeral host port. Either way the host port is reachable from the
    # test runner via ${TARGET_HOST}:<port>.
    local listing
    listing=$(remote_exec "docker ps --filter 'label=aether.cluster=${cluster}' --format '{{.Names}}' | while read -r n; do hp=\$(docker port \"\$n\" 8080/tcp 2>/dev/null | sed -n '1s/.*:\\([0-9][0-9]*\\)\$/\\1/p'); [ -z \"\$hp\" ] && hp=\$(docker inspect -f '{{range \$p := index .NetworkSettings.Ports \"8080/tcp\"}}{{\$p.HostPort}} {{end}}' \"\$n\" 2>/dev/null | tr ' ' '\\n' | grep -m1 '[0-9]'); [ -n \"\$hp\" ] && echo \"\$hp\"; done" 2>/dev/null) || return 1
    [ -z "$listing" ] && return 1

    local hp endpoint
    while IFS= read -r hp; do
        [ -z "$hp" ] && continue
        endpoint="http://${TARGET_HOST}:${hp}"
        if curl -sfk -m 2 -H "X-API-Key: ${API_KEY}" "${endpoint}/health/live" >/dev/null 2>&1; then
            _LABEL_DISCOVERED_ENDPOINT="$endpoint"
            _LABEL_DISCOVERED_AT="$now"
            echo "$endpoint"
            return 0
        fi
    done <<< "$listing"
    return 1
}

# Run a command with a hard wall-clock bound (#441 item 1). macOS ships no
# `timeout` by default (only via `brew install coreutils`, as `gtimeout`);
# Linux/remote hosts have GNU `timeout`. Falls back to a background-process +
# polled-wait + kill construct when neither exists, so callers always get a
# bounded wait regardless of platform. lib/suite.sh:106 calls bare `timeout`
# with no such fallback — safe there only because it's wrapped in
# `if timeout ...; then` (a missing binary just evaluates false); this helper
# is for callers like _cloud_running_vm_ips that must also cap wall-clock time
# on macOS dev boxes and turn "took too long" into an honest non-zero rc.
# Like _run_with_timeout, but escalates to SIGKILL <grace> seconds after the TERM (TIMEOUT_KILL_GRACE_S, default 5), so a
# command that ignores SIGTERM still ends. For background callers nobody reaps. The fallback (no timeout binary) already
# uses kill -9.
_run_with_timeout_kill() {
    local secs="$1"
    shift
    if command -v timeout >/dev/null 2>&1; then
        timeout -k "${TIMEOUT_KILL_GRACE_S:-5}" "$secs" "$@"
        return $?
    fi
    if command -v gtimeout >/dev/null 2>&1; then
        gtimeout -k "${TIMEOUT_KILL_GRACE_S:-5}" "$secs" "$@"
        return $?
    fi
    _run_with_timeout "$secs" "$@"
}

# ---------------------------------------------------------------------------
# Process registry (#3424, #3427): ONE invariant for every process the harness starts (load loops, poll_until predicates and
# everything they fork). A process is registered at start (proc_track) and ended by ONE function (proc_reap), on every exit
# path: a normal return, a failure, a timeout, and a signal (the registry owns the INT/TERM/HUP/EXIT trap it installs on the
# first proc_track). No other site sends STOP, CONT, TERM or KILL to a process it started (test-proc-registry.sh counts them).
#
# proc_reap ends each registered process AND everything below it:
#   1. freeze: STOP the process, list its children, recurse. A frozen process cannot fork a replacement between the listing
#      and the kill, so the list is complete (#1886).
#   2. CONT every frozen process, then TERM it. CONT comes first and is idempotent: a process is never left stopped, and the
#      TERM is delivered rather than left pending on a stopped process. A signal that lands inside the freeze window is run by
#      the trap only after the current command returns, and the trap reaps again from the top, so no exit path leaves a
#      process in state T.
#   3. wait up to PROC_REAP_TERM_WAIT_S (default 2 s) for them to end.
#   4. KILL what is left, by freezing its tree again first (a TERM-ignoring parent may have forked in step 3).
# Not covered: SIGKILL of the harness itself runs no trap, so a registered process may outlive it; a process group would not
# help either (bash without job control keeps children in the caller's group), which is why the tree is walked by parent pid.
# Registry entries carry the owner (BASHPID, else $$ on bash 3.2), so a subshell reaps only what it started itself.
# ---------------------------------------------------------------------------
PROC_REG=()
PROC_TRAP_OWNER=""
PROC_FROZEN=()

# proc_track <pid>: register a background process of this shell, and own the exit-path trap.
proc_track() {
    [ -n "${1:-}" ] || return 0
    PROC_REG+=("${BASHPID:-$$}:$1")
    _proc_install_trap
}

# proc_untrack <pid>: forget a process that ended on its own (its result was collected with wait).
proc_untrack() {
    local e keep=() me="${BASHPID:-$$}"
    for e in ${PROC_REG[@]+"${PROC_REG[@]}"}; do
        [ "$e" = "${me}:${1:-}" ] || keep+=("$e")
    done
    PROC_REG=(${keep[@]+"${keep[@]}"})
}

# proc_start <cmd> [args...]: run in the background, registered. The pid is left in PROC_LAST.
proc_start() {
    _proc_install_trap
    "$@" &
    PROC_LAST=$!
    proc_track "$PROC_LAST"
}

_proc_rc() { return "$1"; }

# Signals reap, then leave with the conventional status; the EXIT trap (ours, or the caller's if one was already set) follows.
# An EXIT trap that was already set is kept and runs first, then the reap.
# Call it BEFORE a fork: a child signalled before bash has reset the traps it took over runs its parent's EXIT trap (#4526),
# so that trap does nothing in any process but the one that installed it. BASHPID is unset on bash 3.2, hence the sh.
_proc_install_trap() {
    local me="${BASHPID:-$$}" prev="" pid body=""
    # A trap the caller set since is wrapped again; only the top shell can tell (a subshell's `trap -p` may be its parent's).
    if [ "$PROC_TRAP_OWNER" = "$me" ]; then
        [ "$me" = "$$" ] || return 0
        case "$(trap -p EXIT)" in *_proc_rc*) return 0 ;; esac
    fi
    PROC_TRAP_OWNER="$me"
    pid="${BASHPID:-$(exec sh -c 'echo $PPID')}"
    # bash 5 reports the PARENT's traps in a subshell until the subshell's first `trap` command, which forgets them (ignored
    # signals stay, being inherited). Make one first, so that only the subshell's own traps count below.
    [ "$me" = "$$" ] || trap - EXIT
    # A signal trap the caller already set is theirs and stays (the EXIT reap still covers a normal exit).
    [ -n "$(trap -p TERM)" ] || trap 'proc_reap_all; exit 143' TERM
    [ -n "$(trap -p INT)" ] || trap 'proc_reap_all; exit 130' INT
    [ -n "$(trap -p HUP)" ] || trap 'proc_reap_all; exit 129' HUP
    # Chain a caller's EXIT trap only in the top shell: a subshell that took over the parent's would repeat its cleanup.
    [ "$me" = "$$" ] && prev=$(trap -p EXIT)
    if [ -n "$prev" ]; then
        eval "set -- ${prev}"
        body=$3
    fi
    # `_proc_rc ... && :` hands the caller's trap the exit status without tripping errexit.
    trap "_proc_status=\$?
if [ \"\${BASHPID:-$pid}\" = $pid ]; then
_proc_rc \"\$_proc_status\" && :
$body
proc_reap_all
fi" EXIT
}

_proc_alive() {
    local st
    st=$(ps -o stat= -p "$1" 2>/dev/null) || return 1
    case "$st" in '' | Z*) return 1 ;; esac
    return 0
}

# _proc_freeze <pid>: STOP it and everything below it, appending every frozen pid to PROC_FROZEN.
_proc_freeze() {
    local c
    kill -STOP "$1" 2>/dev/null || return 0
    PROC_FROZEN+=("$1")
    for c in $(pgrep -P "$1" 2>/dev/null); do
        _proc_freeze "$c"
    done
}

_proc_any_alive() {
    local p
    for p in "$@"; do
        ! _proc_alive "$p" || return 0
    done
    return 1
}

# proc_reap [pid...]: end the given registered processes and their trees (default: all this shell registered). Never fails,
# and is immune to the caller's `set -e`: it also runs from an EXIT trap entered because errexit fired, where a `wait` on a
# killed child (rc 143) would otherwise abort the reap half-way and leave the rest alive.
proc_reap() {
    local errexit=0
    case $- in *e*) errexit=1; set +e ;; esac
    _proc_reap_body "$@"
    [ "$errexit" = 1 ] && set -e
    return 0
}

_proc_reap_body() {
    local me="${BASHPID:-$$}" e p roots=() all=() live=() ticks=0
    if [ $# -gt 0 ]; then
        roots=("$@")
    else
        for e in ${PROC_REG[@]+"${PROC_REG[@]}"}; do
            [ "${e%%:*}" = "$me" ] && roots+=("${e#*:}")
        done
    fi
    [ ${#roots[@]} -gt 0 ] || return 0
    PROC_FROZEN=()
    for p in "${roots[@]}"; do _proc_freeze "$p"; done
    all=(${PROC_FROZEN[@]+"${PROC_FROZEN[@]}"})
    for p in ${all[@]+"${all[@]}"}; do kill -CONT "$p" 2>/dev/null; done
    for p in ${all[@]+"${all[@]}"}; do kill -TERM "$p" 2>/dev/null; done
    while [ "$ticks" -lt $(( ${PROC_REAP_TERM_WAIT_S:-2} * 10 )) ] && _proc_any_alive ${all[@]+"${all[@]}"}; do
        sleep 0.1  # sleep-ok: tick of a bounded wait for TERMed processes to exit
        ticks=$((ticks + 1))
    done
    for p in ${all[@]+"${all[@]}"}; do _proc_alive "$p" && live+=("$p"); done
    if [ ${#live[@]} -gt 0 ]; then
        PROC_FROZEN=()
        for p in "${live[@]}"; do _proc_freeze "$p"; done
        for p in ${PROC_FROZEN[@]+"${PROC_FROZEN[@]}"}; do kill -KILL "$p" 2>/dev/null; done
    fi
    ticks=0
    while [ "$ticks" -lt 20 ] && _proc_any_alive "${roots[@]}"; do
        sleep 0.1  # sleep-ok: tick of a bounded wait for KILLed processes to exit
        ticks=$((ticks + 1))
    done
    for p in "${roots[@]}"; do
        _proc_alive "$p" || { wait "$p"; } 2>/dev/null
        proc_untrack "$p"
    done
    return 0
}

proc_reap_all() { proc_reap; }

# Reap a background job: wait up to <seconds> for it to end on its own, then reap it and its whole process tree.
# Never fails.
# Usage: reap_bg_job <pid> [seconds]
reap_bg_job() {
    local pid="${1:-}" bound="${2:-10}" waited=0
    [ -n "$pid" ] || return 0
    while kill -0 "$pid" 2>/dev/null && [ "$waited" -lt "$bound" ]; do
        sleep 1  # sleep-ok: poll interval of a loop with a deadline, waiting for a background job to exit
        waited=$((waited + 1))
    done
    proc_reap "$pid"
    return 0
}

# A run-level warning: logged, AND recorded in RUN_WARNINGS_FILE (exported by run-tests.sh) so print_summary, the end-of-run
# report and test-results.json carry it. A warning visible only inline in a long suite log is invisible to whoever reads
# the summary. One line per warning: suite|test|text.
log_run_warning() {
    log_warn "$1"
    [ -n "${RUN_WARNINGS_FILE:-}" ] && printf '%s|%s|%s\n' "${SUITE_TAG:-no-suite}" "${TEST_TAG:-outside-a-test}" "$(printf '%s' "$1" | tr '\n|' '  ')" >> "$RUN_WARNINGS_FILE" 2>/dev/null
    return 0
}
_run_warning_lines() {
    if [ -f "${RUN_WARNINGS_FILE:-}" ]; then wc -l < "$RUN_WARNINGS_FILE" | tr -d ' '; else echo 0; fi
}
# JSON fragment for one suite: "warnings":N,"warning_texts":["...",...]
run_warnings_json() {
    local suite="$1" n=0 texts="" line text
    if [ -f "${RUN_WARNINGS_FILE:-}" ]; then
        while IFS= read -r line; do
            [ "${line%%|*}" = "$suite" ] || continue
            text="${line#*|}"; text="${text#*|}"
            text=$(printf '%s' "$text" | tr -d '\000-\037' | sed 's/\\/\\\\/g; s/"/\\"/g')
            texts="${texts}${texts:+,}\"${text}\""
            n=$((n + 1))
        done < "$RUN_WARNINGS_FILE"
    fi
    printf '"warnings":%s,"warning_texts":[%s]' "$n" "$texts"
}
_RUN_WARN_BASE=$(_run_warning_lines)

_run_with_timeout() {
    local secs="$1"
    shift
    if command -v timeout >/dev/null 2>&1; then
        timeout "$secs" "$@"
        return $?
    fi
    if command -v gtimeout >/dev/null 2>&1; then
        gtimeout "$secs" "$@"
        return $?
    fi
    local outfile errfile rc pid waited=0
    outfile=$(mktemp)
    errfile=$(mktemp)
    _proc_install_trap
    "$@" >"$outfile" 2>"$errfile" &
    pid=$!
    proc_track "$pid"
    while kill -0 "$pid" 2>/dev/null; do
        if [ "$waited" -ge "$secs" ]; then
            proc_reap "$pid"
            cat "$outfile"
            cat "$errfile" >&2
            rm -f "$outfile" "$errfile"
            return 124
        fi
        sleep 1  # sleep-ok: poll interval of a loop with a deadline, waiting for the child command to exit
        waited=$((waited + 1))
    done
    # `wait` returns the child's status, and callers of this function run under `set -e`
    # (every suite sets `set -euo pipefail`). A bare `wait "$pid"` followed by `rc=$?`
    # therefore ABORTS the shell on any non-zero child instead of capturing it — the exact
    # status this function exists to return. Capture it in the condition instead.
    rc=0
    wait "$pid" || rc=$?
    proc_untrack "$pid"
    cat "$outfile"
    cat "$errfile" >&2
    rm -f "$outfile" "$errfile"
    return "$rc"
}

# #1226: bound a SHELL FUNCTION call to $secs wall-clock seconds without losing this
# interpreter's sourced functions/variables. _run_with_timeout above cannot be reused
# for this: its primary path execs coreutils `timeout "$@"`, which only works when
# "$@" is a real binary on $PATH — every existing call site passes one (hcloud, ssh).
# A shell function is not on $PATH, and `bash -c "$@"` would run it in a FRESH
# interpreter that never sourced lib/common.sh/lib/cluster.sh, so the function
# wouldn't exist there either. Backgrounding "$@" with `&` instead forks THIS
# process, which keeps every sourced function and every variable visible at the
# fork point (bash's dynamic scoping means a called function also sees its caller's
# locals across the fork) — the only thing a fork cannot hand back is the child's
# OWN variable/export changes, so a caller needing one back (e.g.
# _refresh_mgmt_entry_point_bounded's MGMT_ENTRY_POINT export) must relay it via
# stdout/a file and apply it in the parent, never inside "$@" itself.
# stdout/stderr of "$@" are whatever the caller redirected before invoking this.
_fork_bounded() {
    local secs="$1"
    shift
    [ "$secs" -lt 1 ] 2>/dev/null && secs=1
    # `( "$@" ) &`, not bare `"$@" &`: this box runs bash 3.2.57 (macOS's frozen
    # system bash), which has a fork-avoidance optimization for command
    # substitution that misfires specifically when a function containing NESTED
    # command substitutions (value_cmd -> api_get -> the real network/stub call)
    # is itself backgrounded directly by name. Confirmed by isolation: a 3-level
    # nested function chain (each level assigning `x=$(next_level)`), with the
    # innermost doing a real blocking `command sleep N`, loses its own
    # continuation the instant the sleep's child exits when backgrounded as
    # `funcname &` — the sleep genuinely runs to completion (verified via `ps`
    # showing it as a live process), but the subshell that was waiting on it
    # never executes the lines AFTER the sleep, so a value the reader was about
    # to print is silently dropped and the poll comes back as "read failed"
    # instead of "value=N" even though nothing actually errored. Wrapping the
    # backgrounded call in an explicit `( ... )` subshell forces bash to take
    # the real fork path instead of the buggy optimization; verified this
    # resolves it while leaving elapsed time and return value unchanged. This
    # is what made B8 fail: a legitimately slow (not hung) value read via
    # _wait_for_poll_once, backgrounded here, came back empty at the exact
    # moment its own read finished, well inside its time budget.
    # #1226 (CI runaway, post-fix regression): `( "$@" ) &` and the watchdog below are
    # each a REAL two-level fork (subshell wrapping a real command, e.g. `command sleep`
    # inside the watchdog, or a nested command substitution chain inside "$@" — see the
    # bash-3.2 comment above, which established this is a genuine fork, not a collapse).
    # Killing by bare PID only reaches the wrapper subshell's OWN pid, not any child it
    # forked — that child is reparented to PID 1 and runs to completion regardless.
    # Confirmed by direct `ps` measurement: after `kill "$wpid"` alone, the watchdog's
    # nested `command sleep "$secs"` survived as an orphan, up to the full $secs bound.
    # The chaos harness calls _fork_bounded on every fast poll; each leaked sleep lives
    # out its bound before exiting, so live orphans accumulate faster than they drain,
    # blowing a 300-process ceiling that this same harness held at ~10 before this
    # function existed (issue: watchdog processes outliving the command they guard).
    #
    # Fix: bash job control (`set -m`) makes each backgrounded `( ... ) &` the leader of
    # its OWN new process group, and any further child it forks inherits that same
    # pgid — so `kill -- -"$pid"` (negative PID = signal the whole group) reaches the
    # wrapper AND its nested child together. Confirmed by direct `ps` measurement this
    # leaves zero residual processes in both the fast-success and killed-by-bound cases,
    # including when _fork_bounded is invoked inside command substitution (the shape
    # WAIT_FOR_VALUE callers use). `set -m` is saved/restored rather than left on: it is
    # off by default in a non-interactive script, and other code in this process must
    # not inherit job-control side effects (e.g. job-done notifications on stderr) it
    # didn't ask for.
    local had_monitor=0
    case "$-" in *m*) had_monitor=1 ;; esac
    [ "$had_monitor" -eq 0 ] && set -m
    _proc_install_trap
    ( "$@" ) &
    local cpid=$!
    # `command sleep`, not bare `sleep`: this subshell is a fork of the caller's own
    # interpreter, so a caller-defined shell function named `sleep` (e.g. the chaos
    # harness's virtual-clock stub, which bumps $SECONDS with zero real delay) would
    # otherwise be inherited here too, making the watchdog fire in the same instant
    # it forks regardless of $secs and killing "$@" on effectively every call.
    # `command` bypasses shell-function lookup and always reaches the real binary.
    # Both the watched child and the watchdog are registered (proc_track) and ended by proc_reap,
    # which walks the whole tree, so the nested `command sleep` cannot outlive its owner.
    proc_track "$cpid"
    ( command sleep "$secs"; proc_reap "$cpid" ) &  # sleep-ok: watchdog: the duration is the timeout being enforced
    local wpid=$!
    proc_track "$wpid"
    local rc
    wait "$cpid" 2>/dev/null && rc=0 || rc=$?
    # Under `set -m`, `wait` also returns 147 (128+SIGSTOP) while the child is merely STOPPED, and the watchdog's proc_reap
    # freezes the tree before it ends it: keep waiting until the child is really gone, or the reap is cut off half-way.
    while [ "$rc" -eq 147 ] && _proc_alive "$cpid"; do
        command sleep 0.05  # sleep-ok: poll interval of a loop with a deadline, waiting for the reaped child to be gone
        wait "$cpid" 2>/dev/null && rc=0 || rc=$?
    done
    proc_untrack "$cpid"
    # Reap the watchdog now rather than let it sleep out its own budget: this runs
    # once per wait_for poll, so a leaked sleep per iteration adds up over a long
    # cloud run (see probe-runner-leaks-exhaust-process-cap in memory). The registry
    # reaper walks its tree, so the watchdog's own `command sleep` is ended with it.
    proc_reap "$wpid"
    [ "$had_monitor" -eq 0 ] && set +m
    return "$rc"
}

# Per-run scratch state (`AETHER_RUN_ID`, minted once near the top of this file; run-tests.sh sources
# it first, so every suite inherits one id) so nothing an earlier run left behind is read as this run's: an endpoint it
# recorded may since have been recycled to another cluster, which would answer /health/live with the
# same API key — a successful read from the wrong subject.
_live_endpoint_sticky_file() {
    printf '%s/aether-live-endpoint-%s-%s' "${TMPDIR:-/tmp}" "${CLUSTER_ID:-default}" "${AETHER_RUN_ID:-norun}"
}
_pin_dead_file() {
    printf '%s/aether-pin-dead-%s-%s' "${TMPDIR:-/tmp}" "${CLUSTER_ID:-default}" "${AETHER_RUN_ID:-norun}"
}

# Resolve an endpoint that actually responds to /health/live. Preserves the pinned
# CLUSTER_ENDPOINT when it's up; rotates once to any live core node when the pinned
# endpoint is dead (e.g., during chaos-suite recovery where the pinned node was killed).
#
# Resolution order:
#   1. pinned CLUSTER_ENDPOINT (happy path — preserves forwarding-bug detection)
#   2a. cloud: per-VM public-IP scan (each node is <publicIp>:CLOUD_MGMT_PORT,
#       resolved via cloud_public_ip; there is NO local docker to inspect and no
#       fixed host-port range on TARGET_HOST — see the cloud branch below)
#   2b. docker/remote: fixed seed host-port range MGMT_PORT..MGMT_PORT+N-1
#       (surviving compose seeds)
#   3. docker/remote: label discovery (CTM KSUID replacements with ephemeral host
#      ports) — the only path that survives full seed replacement; see
#      _discover_endpoint_by_label.
#
# Dead-pin memory (cloud): once the pinned probe fails, it is skipped for
# CLOUD_PIN_RETRY_S (default 30s) — the pin is still preferred, just not re-probed on every call.
# Chaos suites kill the pinned node routinely; before this, every later call paid the 2s timeout
# first, which one cloud endpoint enumeration multiplied into ~14s (2026-09-24 review of #1486).
_resolve_live_endpoint() {
    local pin_dead_file skip_pin=false now since pinned_then retry_s
    pin_dead_file=$(_pin_dead_file)
    if [ "${ENV_TYPE:-docker}" = "cloud" ] && [ -f "$pin_dead_file" ]; then
        # "<epoch> <endpoint>": skip only for the SAME pin, and only inside the window.
        read -r since pinned_then < "$pin_dead_file" 2>/dev/null || true
        # Both numbers are validated BEFORE the arithmetic: a non-numeric operand is an expansion
        # error no redirect can contain — it kills the caller's `$(...)` before any probe and the
        # record is never rewritten, so every later call fails. Not an epoch → treated as expired.
        case "${since:-}" in ''|*[!0-9]*) since=0 ;; esac
        retry_s="${CLOUD_PIN_RETRY_S:-30}"
        case "$retry_s" in ''|*[!0-9]*) retry_s=30 ;; esac
        now=$(date +%s)
        if [ "${pinned_then:-}" = "${CLUSTER_ENDPOINT}" ] \
            && [ $(( now - since )) -lt "$retry_s" ]; then
            skip_pin=true
        fi
    fi
    if [ "$skip_pin" = false ]; then
        if curl -sfk -m 2 -H "X-API-Key: ${API_KEY}" "${CLUSTER_ENDPOINT}/health/live" >/dev/null 2>&1; then
            rm -f "$pin_dead_file" 2>/dev/null || true
            echo "${CLUSTER_ENDPOINT}"
            return 0
        fi
        [ "${ENV_TYPE:-docker}" = "cloud" ] \
            && printf '%s %s\n' "$(date +%s)" "${CLUSTER_ENDPOINT}" > "$pin_dead_file" 2>/dev/null || true
    fi
    # Cloud: the pinned endpoint is dead. Each node lives on its OWN VM public IP at
    # the uniform CLOUD_MGMT_PORT (8080) — there is no shared TARGET_HOST port range
    # and no local/remote docker daemon to label-discover against. Resolve a live
    # node by walking the provisioned VM IPs (cloud_public_ip reads bootstrap-state.json).
    # Without this branch the resolver falls through to the docker-only TARGET_HOST
    # port scan (which on cloud probes the cluster-B docker ports 5161..5165 — all
    # dead) and then _discover_endpoint_by_label (which returns 1 immediately on
    # cloud), so every read after the pinned node dies returns '' and the whole
    # suite cascades into false failures.
    if [ "${ENV_TYPE:-docker}" = "cloud" ] && command -v cloud_public_ip >/dev/null 2>&1; then
        # Cloud per-node mgmt port is uniform 8080 (operations.ports.management in
        # cloud-hetzner*.toml; bootstrap emits mgmt=<publicIp>:8080). Do NOT fall back
        # to MGMT_PORT — it is ALWAYS set to the docker host-mapped range (5151/5161)
        # even on cloud (run-tests.sh exports it), so `${CLOUD_MGMT_PORT:-${MGMT_PORT:-8080}}`
        # never reached the 8080 default and scanned the dead docker port → false
        # "cluster appears down" after a chaos kill. run-tests.sh now exports
        # CLOUD_MGMT_PORT=8080 in the cloud env case; this `:-8080` is the safety net.
        local mgmt_port="${CLOUD_MGMT_PORT:-8080}"
        # Sticky re-pin (#441 item 2): this whole function runs inside `$(...)`
        # at every call site (api_get et al.), so any `export CLUSTER_ENDPOINT=`
        # made here is scoped to that subshell and discarded the instant this
        # function returns — the NEXT call starts back at the (dead) pinned
        # CLUSTER_ENDPOINT and re-pays the full seed-scan + anchor-free hcloud
        # scan below. Worse, `run-tests.sh` runs each suites/**/test-*.sh as its
        # OWN `bash test_file` subprocess (run_suite's `for test_file in ...; do
        # bash "$test_file"; done`), so even a plain (non-subshelled) export
        # wouldn't survive from one test file to the next. Only a FILE-based
        # cache — the same idiom test-self-drain-quorum-loss.sh uses for its
        # SURVIVOR_IPS_FILE — persists across both boundaries. Scoped by
        # CLUSTER_ID so concurrent cluster-A/B runs never share an endpoint.
        # Re-probed with the same cheap `-m 2` curl before trust (mirrors the
        # _LABEL_DISCOVERED_ENDPOINT TTL+reprobe idiom below), so a stale/dead
        # cached IP degrades to the normal scan rather than being trusted blindly.
        local sticky_file
        sticky_file=$(_live_endpoint_sticky_file)
        if [ -f "$sticky_file" ]; then
            local sticky_ep
            sticky_ep=$(cat "$sticky_file" 2>/dev/null || true)
            if [ -n "$sticky_ep" ] && curl -sfk -m 2 -H "X-API-Key: ${API_KEY}" "${sticky_ep}/health/live" >/dev/null 2>&1; then
                echo "${sticky_ep}"
                return 0
            fi
            # Dead: forget it. Only the scan below re-writes this file, so a kept dead entry taxed
            # every call by 2s, and its IP stayed first in line if it was ever recycled.
            rm -f "$sticky_file" 2>/dev/null || true
        fi
        local n node_id node_ip endpoint
        for n in $(seq 0 $((NODE_COUNT - 1))); do
            node_id=$(to_node_id "node-$((n + 1))" 2>/dev/null || true)
            [ -z "$node_id" ] && continue
            node_ip=$(cloud_public_ip "$node_id" 2>/dev/null || true)
            [ -z "$node_ip" ] && continue
            endpoint="${MGMT_SCHEME:-http}://${node_ip}:${mgmt_port}"
            # The pin is often node-1's own address; it was just probed dead or is known dead.
            [ "$endpoint" = "${CLUSTER_ENDPOINT}" ] && continue
            if curl -sfk -m 2 -H "X-API-Key: ${API_KEY}" "${endpoint}/health/live" >/dev/null 2>&1; then
                printf '%s' "${endpoint}" > "$sticky_file" 2>/dev/null || true
                echo "${endpoint}"
                return 0
            fi
        done
        # Seed IPs (bootstrap-state.json) are all dead/replaced. Enumerate the CURRENT
        # cluster VMs straight from the cloud provider — CTM auto-heal REPLACEMENT VMs
        # are NOT recorded in bootstrap-state.json, so the fixed seed loop above can
        # never find them. This is the anchor-free discovery that makes resolution
        # survive full owner replacement under chaos.
        # #441 Defect B follow-up: this used to run its own
        # `hcloud server list --selector "aether-cluster=${BOOTSTRAP_CLUSTER_NAME}"`
        # query directly — the SAME selector fixed in lib/cluster.sh's
        # _cloud_running_vm_ips, and broken for the same reason: provisioned VMs
        # (seed AND CTM replacement alike) are only ever reliably stamped
        # `aether-node-id`, not `aether-cluster` (product-side gap, #442 v2b).
        # Here that meant this anchor-free discovery step silently enumerated
        # ZERO candidate IPs even against a live cluster — masked because this
        # is only a PROBE loop (not a drain/reap decision): an empty/exhausted
        # result already fell through correctly to the loud dead-endpoint
        # log_error a few lines below. The defect was "misses real candidates,
        # degrades resolution quality" here rather than cluster.sh's false-reap,
        # but the root cause and fix are identical — reuse the canonical,
        # cluster-unambiguous enumeration instead of re-deriving the (broken)
        # selector a second time.
        #
        # `command -v` guard, not a hard dependency: lib/cluster.sh is sourced
        # alongside lib/common.sh by every real test entry point (run-tests.sh
        # and every suites/**/*.sh), but two common.sh-only scripts exist
        # (scripts/cleanup.sh, test/test-cloud-helpers.sh) that never reach this
        # cloud fallback branch in practice — keep that true structurally
        # instead of assuming it holds.
        if [ -n "${BOOTSTRAP_CLUSTER_NAME:-}" ] && command -v _cloud_running_vm_ips >/dev/null 2>&1; then
            local cur_ip cur_ips
            # `|| true`: _cloud_running_vm_ips returns 1 when hcloud itself is
            # missing/fails — this bare assignment must not abort the whole
            # script under `set -e` (run-tests.sh and every suite file that
            # reaches here run with `set -euo pipefail`); an empty result
            # degrades gracefully into the loud dead-endpoint fallback below,
            # exactly like a genuinely empty enumeration would.
            cur_ips=$(_cloud_running_vm_ips "${BOOTSTRAP_CLUSTER_NAME}" || true)
            for cur_ip in $cur_ips; do
                [ -z "$cur_ip" ] && continue
                endpoint="${MGMT_SCHEME:-http}://${cur_ip}:${mgmt_port}"
                if curl -sfk -m 2 -H "X-API-Key: ${API_KEY}" "${endpoint}/health/live" >/dev/null 2>&1; then
                    printf '%s' "${endpoint}" > "$sticky_file" 2>/dev/null || true
                    echo "${endpoint}"
                    return 0
                fi
            done
        fi
        # Everything else is dead; a pin skipped as known-dead may have revived inside the window.
        if [ "$skip_pin" = true ] \
            && curl -sfk -m 2 -H "X-API-Key: ${API_KEY}" "${CLUSTER_ENDPOINT}/health/live" >/dev/null 2>&1; then
            rm -f "$pin_dead_file" 2>/dev/null || true
            echo "${CLUSTER_ENDPOINT}"
            return 0
        fi
        # No surviving VM responded; fall back so the caller surfaces a curl failure.
        # #426 item 4: this was a silent fallback (comment-only) — a dead pinned
        # endpoint returned here reads downstream as an ordinary empty/absent API
        # response, indistinguishable from a genuine 404. Log it loud so a reader
        # of the run's output can tell "no VM answered" from "the API said so".
        log_error "_resolve_live_endpoint: no surviving cloud VM answered /health/live (seed IPs + live hcloud enumeration both exhausted) — falling back to the dead pinned endpoint ${CLUSTER_ENDPOINT}; callers will see a transport failure" >&2
        echo "${CLUSTER_ENDPOINT}"
        return 1
    fi
    # Fast-path: a previously label-discovered replacement endpoint that is still
    # fresh and still answers. Skips the fixed-seed port scan (which costs ~2s/dead
    # port = up to ~10s/call once every seed is replaced) on the common steady-state
    # where the cluster has fully migrated to CTM replacements. _discover_endpoint_by_label
    # re-probes the cached URL with a cheap local curl before reuse, so a stale entry
    # falls through to a fresh discovery rather than returning a dead endpoint.
    local now ttl="${DISCOVER_TTL:-5}"
    now=$(date +%s)
    if [ -n "$_LABEL_DISCOVERED_ENDPOINT" ] && [ $((now - _LABEL_DISCOVERED_AT)) -lt "$ttl" ]; then
        local cached
        if cached=$(_discover_endpoint_by_label); then
            echo "$cached"
            return 0
        fi
    fi
    local base_port="${MGMT_PORT}"
    for i in $(seq 0 $((NODE_COUNT - 1))); do
        local port=$((base_port + i))
        local endpoint="http://${TARGET_HOST}:${port}"
        if curl -sfk -m 2 -H "X-API-Key: ${API_KEY}" "${endpoint}/health/live" >/dev/null 2>&1; then
            echo "${endpoint}"
            return 0
        fi
    done
    # Seed range exhausted — fall back to Docker label discovery so a cluster whose
    # seeds were all replaced by CTM (KSUID containers on ephemeral host ports) is
    # still reachable for management. This is the robust last resort: it returns a
    # usable host:port whenever ANY live aether-${CLUSTER_ID} container exists (seed
    # OR replacement), even when every fixed seed port is dead (#33).
    #
    # Retry (#426 item 4): a single SSH round-trip (remote_exec inside
    # _discover_endpoint_by_label) has no bound on remote COMMAND execution time —
    # ssh's ConnectTimeout=10 only guards connection setup, not a hung `docker ps`/
    # `docker port` on a contended daemon. On a fully-ULID cluster (every seed
    # replaced) that single call is the ONLY discovery path, so one transient
    # SSH/Docker hiccup used to cause total resolution failure for the whole call —
    # cascading into every downstream api_get reading a false "0"/"empty" state.
    # Retry a few times with a short pause before declaring the cluster unreachable.
    local discover_attempts="${ENDPOINT_DISCOVERY_ATTEMPTS:-3}"
    local discovered attempt=1
    while [ "$attempt" -le "$discover_attempts" ]; do
        if discovered=$(_discover_endpoint_by_label); then
            echo "$discovered"
            return 0
        fi
        [ "$attempt" -lt "$discover_attempts" ] && sleep 1  # sleep-ok: retry pause, endpoint discovery; attempts are bounded
        attempt=$((attempt + 1))
    done
    # #426 item 4: was a silent fallback (comment-only, no logged diagnostic) — a
    # dead pinned endpoint returned here reads downstream as an ordinary
    # empty/absent API response, indistinguishable from a genuine 404.
    log_error "_resolve_live_endpoint: pinned endpoint dead, seed port range ${MGMT_PORT}-$((MGMT_PORT + NODE_COUNT - 1)) exhausted, and label discovery failed after ${discover_attempts} attempt(s) — falling back to the dead pinned endpoint ${CLUSTER_ENDPOINT}; callers will see a transport failure" >&2
    echo "${CLUSTER_ENDPOINT}"  # fall back; caller will see curl failure
    return 1
}

# Refresh the *exported* MGMT_ENTRY_POINT / CLUSTER_ENDPOINT to a live core node.
# Differs from _resolve_live_endpoint: callers don't use $(...) command substitution,
# so the export survives into subsequent helpers in the same shell. Used by
# wait_for_cluster_ready's fast-fail probe and any caller that needs the env vars
# themselves to be live (not just the return string).
#
# Returns 0 if a live endpoint was found (and exported); 1 if every probed port is
# dead. Leaves env vars unchanged on failure so callers can still log the original
# pinned endpoint in the error message.
_refresh_mgmt_entry_point() {
    local live
    if live=$(_resolve_live_endpoint); then
        export MGMT_ENTRY_POINT="${live}"
        export CLUSTER_ENDPOINT="${live}"
        return 0
    fi
    return 1
}

# #1226: bounded variant for wait_for, whose OWN wall-clock budget must not be
# spent inside a hung resolve — measured on cloud, a failing poll's refresh alone
# stretched a 180s wait to 1083s. Cannot just wrap the call in `timeout`
# (_resolve_live_endpoint is a shell function, not on $PATH) or run it via
# `_fork_bounded` the way _refresh_mgmt_entry_point itself is called (its whole
# point is the `export` — made inside a fork, that export dies with the fork and
# never reaches the caller). So only the part that can hang — the VM-scan/SSH
# probes inside _resolve_live_endpoint — runs forked and bounded; the export that
# makes rotation stick happens back here, in the same shell wait_for runs in.
# Same success/failure contract as _refresh_mgmt_entry_point: exports and returns
# 0 on a live endpoint found within $secs, otherwise leaves env vars unchanged and
# returns 1 (a timeout is indistinguishable here from "no live endpoint" — both
# are "could not refresh in time", which is all a caller needs to know).
_refresh_mgmt_entry_point_bounded() {
    local secs="$1"
    local outfile rc live=""
    outfile=$(mktemp)
    _fork_bounded "$secs" _resolve_live_endpoint >"$outfile" 2>/dev/null && rc=0 || rc=$?
    [ "$rc" -eq 0 ] && live=$(cat "$outfile" 2>/dev/null)
    rm -f "$outfile"
    if [ -n "$live" ]; then
        export MGMT_ENTRY_POINT="${live}"
        export CLUSTER_ENDPOINT="${live}"
        return 0
    fi
    return 1
}

api_get() {
    local path="$1"
    local endpoint
    endpoint=$(_resolve_live_endpoint)
    _api_call GET "${endpoint}${path}"
}

# Like api_get, but the LAST line of stdout is a `__API_HTTP_STATUS:NNN__`
# marker carrying the raw HTTP status ("000" when curl never got a response —
# a transport failure, not a server-issued status). Callers that must
# distinguish a genuine 4xx/5xx response from an unreachable endpoint (rather
# than collapsing both to "empty body") should parse this instead of using
# api_get — see kv_lifecycle_state in lib/topology.sh (#426 item 2).
api_get_with_status() {
    local path="$1"
    local endpoint
    endpoint=$(_resolve_live_endpoint)
    _api_call GET "${endpoint}${path}" "" "1"
}

api_post() {
    local path="$1"
    local body="${2:-"{}"}"
    local endpoint
    endpoint=$(_resolve_live_endpoint)
    _api_call POST "${endpoint}${path}" "$body"
}

api_put() {
    local path="$1"
    local body="${2:-"{}"}"
    _api_call PUT "${CLUSTER_ENDPOINT}${path}" "$body"
}

# Wraps `curl -sf` semantics (empty stdout + non-zero exit on HTTP error) with stderr
# diagnostic logging. The original `curl -sf` was silently dropping HTTP error bodies,
# which made cloud failures (e.g. "NotLeader", "TaskGroupInactive") invisible.
_api_call() {
    local method="$1" url="$2" body="${3:-}" want_status="${4:-}"
    local response status body_only
    # Cloud poll-loop hygiene: a just-killed node's pinned endpoint is a DEAD
    # public IP. With the default `-m 30` (no connect cap), each call to a dead
    # host stalls the full 30s before failing, so a single wedged subtest's
    # poll loop (wait_for / wait_for_node_count) burns ~30s/iteration and starves
    # the rest of cluster-B. On cloud, fast-fail the connect so a dead endpoint
    # surfaces as a curl failure in ~3s and the caller can rotate to a live node
    # on the next poll (it re-refreshes MGMT_ENTRY_POINT).
    #
    # docker/local/remote keep `-m 30` but gain a connect cap too (2026-08-24): a
    # killed container's published port usually refuses instantly, but a mid-restart
    # or fire-walled port can SYN-hang, and the 02w per-node sweeps multiply any such
    # stall by nodes × passes × keys. The cap bounds only connection ESTABLISHMENT;
    # a slow-but-connected server keeps the full 30s.
    local conn_opts=()
    if [ "${CLOUD_MODE:-false}" = "true" ]; then
        conn_opts=(--connect-timeout "${CLOUD_API_CONNECT_TIMEOUT:-3}" -m "${CLOUD_API_MAX_TIME:-15}")
    else
        conn_opts=(--connect-timeout "${API_CONNECT_TIMEOUT:-5}" -m 30)
    fi
    if [ -n "$body" ]; then
        response=$(curl -sk "${conn_opts[@]}" -X "$method" -H "X-API-Key: ${API_KEY}" -H "Content-Type: application/json" \
            -d "$body" -w "\n__API_HTTP_STATUS:%{http_code}__" "$url" 2>&1)
    else
        response=$(curl -sk "${conn_opts[@]}" -X "$method" -H "X-API-Key: ${API_KEY}" \
            -w "\n__API_HTTP_STATUS:%{http_code}__" "$url" 2>&1)
    fi
    status=$(printf '%s' "$response" | grep -oE '__API_HTTP_STATUS:[0-9]+__' | sed 's/__API_HTTP_STATUS://;s/__//')
    body_only=$(printf '%s' "$response" | sed '$d')
    if [ -n "$status" ] && [ "$status" -ge 200 ] && [ "$status" -lt 400 ] 2>/dev/null; then
        printf '%s' "$body_only"
        # want_status: append the raw HTTP status as a trailing marker line so a
        # single command-substitution capture can recover it (printf -v inside a
        # $(...) caller would set the variable in the subshell, not the caller —
        # see api_get_with_status). "000" means curl never got a response at all.
        [ -n "$want_status" ] && printf '\n__API_HTTP_STATUS:%s__' "${status:-000}"
        return 0
    fi
    log_warn "api ${method} ${url#http://*/} status=${status:-000}: $(printf '%s' "$body_only" | head -c 300)" >&2
    [ -n "$want_status" ] && printf '%s\n__API_HTTP_STATUS:%s__' "$body_only" "${status:-000}"
    return 1
}

api_delete() {
    local path="$1"
    _api_call DELETE "${CLUSTER_ENDPOINT}${path}"
}

# ---------------------------------------------------------------------------
# Connectivity preflight (C7) — diagnose CLI-vs-curl reachability
# ---------------------------------------------------------------------------
# Probe the SAME management endpoint two independent ways — raw HTTP (curl, the
# api_get transport) and the `aether` CLI (which execs `java`) — and emit a
# diagnostic verdict BEFORE any suite runs. This converts the multi-hour
# misdiagnosis observed 2026-06-15 (macOS Local Network Privacy / TCC silently
# blocked the Homebrew java binary from the 192.168.x LAN cluster, so the CLI
# failed with `java.net.ConnectException: No route to host` while curl and the
# cluster were completely healthy — 00-smoke then failed and the aborted-all gate
# misattributed it to a dead cluster) into a one-line preflight verdict. See
# aether/docs/specs/harness-resilience-spec.md §6 C7.
#
# The four outcomes (curl × CLI):
#   curl OK  + CLI OK   → both transports reach the cluster → proceed (rc 0).
#   curl FAIL+ CLI FAIL → cluster genuinely unreachable both ways → let the
#                         existing flow surface the real failure; do NOT mask it
#                         (rc 0 — proceed so 00-smoke/the gate reports it normally).
#   curl OK  + CLI FAIL → THIS operator machine's CLI cannot reach the cluster
#                         while raw HTTP can (macOS Local Network Privacy for a LAN
#                         cluster, an HTTP proxy honoured only by curl, or IPv6
#                         preference in the JVM). Emit an actionable message and
#                         STOP (rc 1) so the suites are not run and the cascade is
#                         not misattributed.
#   curl FAIL+ CLI OK   → unusual (curl-only proxy/cert quirk, or a transient curl
#                         failure). Surface for investigation but do NOT stop
#                         (rc 0) — the CLI proves the cluster is reachable.
#
# Args: $1 = management endpoint (http[s]://host:port). $2 = human label (e.g. "Cluster A").
# Robustness: every probe is fully guarded so neither a curl failure nor a CLI
# failure (nor a missing `aether` binary) can abort this function under
# `set -euo pipefail` and hide its own verdict. Returns 1 ONLY for the
# curl-OK/CLI-fail operator-machine case; 0 otherwise.
connectivity_preflight() {
    local endpoint="${1:-${CLUSTER_ENDPOINT}}"
    local label="${2:-cluster}"
    local timeout="${PREFLIGHT_TIMEOUT:-10}"

    # --- Probe 1: raw HTTP via curl (the api_get transport). ---
    # `/api/v1/nodes/status` is a genuine management read (same endpoint cluster_leader_http
    # uses), not a bare /health/live that a half-booted node answers — so a curl OK here
    # means the management API is genuinely serving over plain HTTP from this machine.
    local curl_ok=false
    if curl -sfk -m "$timeout" -H "X-API-Key: ${API_KEY}" "${endpoint}/api/v1/nodes/status" >/dev/null 2>&1; then
        curl_ok=true
    fi

    # --- Probe 2: the `aether` CLI against the SAME endpoint. ---
    # Mirrors aether_failover's invocation (scheme, AETHER_API_KEY, --request-timeout,
    # optional --tls-skip-verify) so the comparison is apples-to-apples. The CLI execs
    # `java`; if Local Network Privacy / a proxy / IPv6 blocks java from the cluster LAN,
    # this fails while curl above succeeds — exactly the signal we want to surface.
    local cli_ok=false
    if command -v aether >/dev/null 2>&1; then
        # Strip any scheme the caller passed, then re-attach MGMT_SCHEME so the CLI form
        # matches the rest of the harness (aether -c <scheme>://host:port).
        local host_port="${endpoint#http://}"
        host_port="${host_port#https://}"
        local cli_tls_flag=""
        if [ "${MGMT_SCHEME}" = "https" ]; then
            cli_tls_flag="--tls-skip-verify"
        fi
        # shellcheck disable=SC2086
        if AETHER_API_KEY="${API_KEY}" aether -c "${MGMT_SCHEME}://${host_port}" \
                "--request-timeout=${timeout}" ${cli_tls_flag} status >/dev/null 2>&1; then
            cli_ok=true
        fi
    else
        # No CLI on PATH — cannot make the CLI-vs-curl distinction. Treat as a
        # non-blocking note rather than a verdict; the suites that need the CLI
        # will fail loudly on their own.
        log_warn "preflight [${label}]: 'aether' CLI not found on PATH — skipping CLI reachability probe"
        return 0
    fi

    # --- Verdict ---
    if [ "$curl_ok" = true ] && [ "$cli_ok" = true ]; then
        log_info "preflight [${label}]: OK — curl and CLI both reach ${endpoint}"
        return 0
    fi

    if [ "$curl_ok" = false ] && [ "$cli_ok" = false ]; then
        # Both transports failed → genuinely unreachable. Do NOT mask: let the
        # existing readiness/gate flow report it (00-smoke / the aborted-all gate).
        log_warn "preflight [${label}]: curl AND CLI both fail to reach ${endpoint} — cluster appears genuinely unreachable; deferring to the normal failure path"
        return 0
    fi

    if [ "$curl_ok" = true ] && [ "$cli_ok" = false ]; then
        # The actionable case: raw HTTP reaches the cluster but the CLI (java) cannot.
        log_error "preflight [${label}]: raw HTTP (curl) reaches ${endpoint} but the 'aether' CLI cannot."
        log_error "  This is THIS machine's CLI, not the cluster: curl/api_get and the cluster are healthy,"
        log_error "  but the java binary the CLI execs is being blocked from the cluster network."
        log_error "  Common causes and fixes:"
        log_error "    - macOS Local Network Privacy (TCC) blocking java on a LAN (192.168.x/10.x) cluster:"
        log_error "      grant Local Network access to your terminal app (System Settings > Privacy & Security >"
        log_error "      Local Network) and to the java binary the CLI runs."
        log_error "    - run the CLI from inside the cluster network (e.g. on the docker/remote host itself)."
        log_error "    - use public-IP / loopback-tunnelled endpoints the JVM is allowed to reach."
        log_error "  Stopping before suites run so this is NOT misattributed to a dead cluster."
        return 1
    fi

    # Remaining case: curl FAIL + CLI OK — unusual. The CLI proves the cluster is
    # reachable, so do not stop; surface it for investigation.
    log_warn "preflight [${label}]: the 'aether' CLI reaches ${endpoint} but raw HTTP (curl) does not — unusual (curl-only proxy/cert quirk or transient curl failure); proceeding, but investigate if suites that use api_get/curl fail"
    return 0
}

# Per-node HTTP helpers — for legitimate per-node state queries.
# Example: "is METRICS task group ACTIVE on node-2 specifically?"
# NOT a client-side failover mechanism. Management calls go through api_get/api_post → MGMT_ENTRY_POINT.
#
# Caller supplies the 0-based offset of the target core node (0 → first node, 1 → second, ...).

# Resolve the management base URL for the core node at 0-based $offset.
# docker/remote: nodes are collocated on TARGET_HOST with a host-mapped per-node
#   port range, so node K is TARGET_HOST:(MGMT_PORT + K).
# cloud: each node is its own VM with mgmt on the uniform CLOUD_MGMT_PORT; resolve
#   the VM's public IP via to_node_id (offset → node-(K+1) → runtime id) → cloud_public_ip.
# Prints the base URL (e.g. http://1.2.3.4:8080) on stdout; rc 1 if the cloud IP
# lookup fails. Scheme honours MGMT_SCHEME (https on cloud-B with TLS auto-gen).
node_base_url() {
    local offset="$1"
    if [ "${ENV_TYPE:-docker}" = "cloud" ] && command -v cloud_public_ip >/dev/null 2>&1; then
        # Uniform cloud mgmt port 8080; never fall back to MGMT_PORT (always the
        # docker host-mapped range even on cloud — see _resolve_live_endpoint).
        local mgmt_port="${CLOUD_MGMT_PORT:-8080}"
        local node_id node_ip
        node_id=$(to_node_id "node-$((offset + 1))" 2>/dev/null || true)
        [ -z "$node_id" ] && return 1
        node_ip=$(cloud_public_ip "$node_id" 2>/dev/null || true)
        [ -z "$node_ip" ] && return 1
        printf '%s://%s:%s\n' "${MGMT_SCHEME:-http}" "$node_ip" "$mgmt_port"
        return 0
    fi
    printf 'http://%s:%s\n' "${TARGET_HOST}" "$((MGMT_PORT + offset))"
}

node_api_get() {
    local offset="$1" path="$2"
    local base
    base=$(node_base_url "$offset") || return 1
    _api_call GET "${base}${path}"
}

node_api_post() {
    local offset="$1" path="$2" body="${3:-"{}"}"
    local base
    base=$(node_base_url "$offset") || return 1
    _api_call POST "${base}${path}" "$body"
}

# Back-compat shims — forward to the MGMT_ENTRY_POINT, no client-side failover.
# Existing callers using direct_api_get/direct_api_post as a "bypass LB" mechanism
# were really just hitting the cluster's management API; witness handles that via forwarding.
direct_api_get() {
    api_get "$1"
}

direct_api_post() {
    api_post "$1" "${2:-"{}"}"
}

# HTTP helpers — app HTTP (port 8070).
# Routes through _api_call so HTTP error bodies surface as warn diagnostics rather
# than being silently dropped by `curl -sf` (the trap `_api_call` was built to fix).
app_get() {
    local path="$1"
    _api_call GET "${APP_ENDPOINT}${path}"
}

app_post() {
    local path="$1"
    local body="${2:-"{}"}"
    _api_call POST "${APP_ENDPOINT}${path}" "$body"
}

# Raw curl (no -f) — returns status code
http_status() {
    local url="$1"; shift
    curl -sk -o /dev/null -w "%{http_code}" "$@" "$url"
}

# Like http_status but captures the response body on non-2xx and surfaces it as
# a log_warn. Same stdout contract as http_status (status code only) so callers
# can drop-in replace when they need diagnostic visibility on failure. Body is
# truncated to the first 500 bytes (newlines stripped) — enough to surface a
# problem+json `detail` / exception summary without flooding the log.
http_status_with_body() {
    local url="$1"; shift
    local body_file status
    body_file=$(mktemp)
    status=$(curl -sk -o "$body_file" -w "%{http_code}" "$@" "$url")
    case "$status" in
        2*) ;; # success — no diagnostic dump
        *)
            local body
            body=$(head -c 500 "$body_file" 2>/dev/null | tr -d '\n')
            # Diagnostic WARN must go to stderr: this helper's contract is "stdout = status
            # code only" (callers do status=$(http_status_with_body ...)). Echoing the WARN to
            # stdout pollutes the captured status with the warn text, so a correct non-2xx
            # (e.g. an expected 409) false-fails numeric comparisons. Keep it visible in the
            # run log (which captures stderr) without leaking into the command substitution.
            log_warn "http ${status} ${url} :: body=${body:-<empty>}" >&2
            ;;
    esac
    rm -f "$body_file"
    printf '%s' "$status"
}

# #1226: the actual value_cmd+check_cmd poll body, run from inside wait_for's own
# fork (via _fork_bounded so a hung predicate cannot outlive the iteration's
# budget). Reads wait_for's locals (check_cmd, value_cmd, errfile, valuefile,
# valuercfile) via bash's dynamic scoping — a called function sees its caller's
# locals, and this is only ever called from wait_for's own frame, never
# standalone. Everything this writes to a shell variable dies with the fork, so
# the value_cmd result crosses back to the parent the only way a fork allows:
# written to a file, read back by wait_for itself after `wait` returns.
_wait_for_poll_once() {
    if [ -n "$value_cmd" ]; then
        local v vrc
        v=$(eval "$value_cmd" 2>/dev/null) && vrc=0 || vrc=$?
        printf '%s' "$vrc" > "$valuercfile"
        if [ "$vrc" -eq 0 ] && [ -n "$v" ]; then
            printf '%s' "$v" > "$valuefile"
            export WAIT_FOR_VALUE="$v"
            eval "$check_cmd" > /dev/null 2>"$errfile"
            return $?
        fi
        return 1
    fi
    eval "$check_cmd" > /dev/null 2>"$errfile"
}

# ---------------------------------------------------------------------------
# poll_until <timeout_s> <cmd> [args...] — wait on the EVENT an assertion reads, never a fixed sleep (#3421, #3424).
# Runs <cmd> every 0.5s until it exits 0 (rc 0) or the deadline passes (rc 1; the caller's assertion then fails loudly).
# TIMEOUT_SCALE applies, as in wait_for. POLL_UNTIL_FIRST = rc of the first poll (0 = the wait was vacuous),
# POLL_UNTIL_ELAPSED = seconds until it returned: record both when a sleep is replaced, so a vacuous wait is visible.
# ---------------------------------------------------------------------------
poll_until() {
    local timeout=$(( ${1:?poll_until: timeout} * ${TIMEOUT_SCALE:-1} )); shift
    local deadline=$((SECONDS + timeout)) limit pid rc attempts=0
    POLL_UNTIL_FIRST=""
    while :; do
        # Each call runs in the background so a hanging predicate is cut at the deadline instead of overrunning it (#3424).
        # A predicate therefore cannot set variables in the caller's shell; it is judged by its exit code only.
        # It is registered, so proc_reap ends it and everything it forked (nested subshells included) on a timeout or a signal.
        # The predicate runs at least once before the deadline is judged: a 0 deadline (TIMEOUT_SCALE=0) gives the first call a full second.
        _proc_install_trap
        "$@" > /dev/null 2>&1 < /dev/null &
        pid=$!
        proc_track "$pid"
        attempts=$((attempts + 1))
        limit=$deadline
        [ "$attempts" -eq 1 ] && [ "$timeout" -lt 1 ] && limit=$((SECONDS + 2))  # SECONDS is whole: +1 could be milliseconds
        while kill -0 "$pid" 2>/dev/null; do
            if [ "$SECONDS" -ge "$limit" ]; then
                proc_reap "$pid"
                [ -z "$POLL_UNTIL_FIRST" ] && POLL_UNTIL_FIRST=1
                POLL_UNTIL_ELAPSED=$timeout; return 1
            fi
            sleep 0.1  # sleep-ok: tick of poll_until while its predicate runs, cut at the deadline
        done
        { wait "$pid" && rc=0 || rc=$?; } 2>/dev/null
        proc_untrack "$pid"
        if [ "$rc" -eq 0 ]; then
            [ -z "$POLL_UNTIL_FIRST" ] && POLL_UNTIL_FIRST=0
            POLL_UNTIL_ELAPSED=$((SECONDS - deadline + timeout)); return 0
        fi
        [ -z "$POLL_UNTIL_FIRST" ] && POLL_UNTIL_FIRST=1
        if [ "$SECONDS" -ge "$deadline" ]; then POLL_UNTIL_ELAPSED=$timeout; return 1; fi
        sleep 0.5  # sleep-ok: retry interval of poll_until itself
    done
}

# ---------------------------------------------------------------------------
# Wait for condition with timeout
# ---------------------------------------------------------------------------
wait_for() {
    local description="$1" check_cmd="$2" timeout="${3:-60}" interval="${4:-2}" value_cmd="${5:-}"
    # value_cmd (optional, #1051): a reader whose stdout is the value check_cmd tests,
    # e.g. _cluster_active_core_count_checked. wait_for runs it ONCE per poll and
    # exports its stdout as WAIT_FOR_VALUE for check_cmd to test
    # (`[ "$WAIT_FOR_VALUE" -eq 5 ]`), so the predicate and the value the timeout
    # message reports come from the same read. A reader that exits non-zero or prints
    # nothing is a FAILED READ: check_cmd is not evaluated for that poll, the poll does
    # not satisfy the wait, and no number is invented for it.
    local last_value="" value value_rc read_failures=0 polls=0
    # Scale timeouts on slower environments (cloud VMs have higher inter-node latency than
    # docker-localhost). TIMEOUT_SCALE=3 default for cloud, 1 elsewhere — set in run-tests.sh.
    timeout=$((timeout * ${TIMEOUT_SCALE:-1}))
    local rc errfile valuefile valuercfile
    errfile=$(mktemp)
    # #1226: value_cmd's result crosses the _fork_bounded boundary via these two
    # files instead of a variable — see _wait_for_poll_once. Only ever touched
    # when value_cmd is set, but cheap enough to always allocate.
    valuefile=$(mktemp)
    valuercfile=$(mktemp)
    log_info "Waiting for: ${description} (timeout: ${timeout}s)"
    # Cloud poll-loop hygiene: predicates round-trip through _resolve_live_endpoint
    # → _api_call against the PINNED CLUSTER_ENDPOINT. When that endpoint is a
    # just-killed VM (a dead public IP), every poll re-scans/re-curls it; combined
    # with connect stalls this stretched a nominal 720s budget to 40+ min wall-clock
    # and starved the rest of cluster-B. On cloud we (1) resolve+export a live mgmt
    # endpoint ONCE up front so the per-poll _resolve_live_endpoint hits its
    # fast happy-path probe (CLUSTER_ENDPOINT live → one `-m 2` curl, no VM scan),
    # and (2) re-refresh ONLY when a poll's predicate fails — so a dead endpoint is
    # rotated to a live node on the next iteration rather than retried at full
    # timeout every poll. The overall scaled deadline is unchanged. _api_call's
    # cloud connect-timeout (see CLOUD_API_CONNECT_TIMEOUT) bounds the single
    # straggling call between a refresh and the next predicate. docker/local/remote
    # take neither branch — byte-identical behaviour there.
    #
    # #441 run 7 (2026-07-12): the mitigation above assumes a refresh is cheap
    # ("happy path" -m 2 probe) except right after a kill. That assumption breaks
    # when the WHOLE cluster is down (self-drain): every refresh takes the full
    # slow VM-scan/enumerate path, so a single iteration can cost far more than
    # `interval`. The previous deadline check compared a NOMINAL counter
    # (`elapsed += interval`, once per iteration) against `timeout`, silently
    # assuming each iteration costs exactly `interval` seconds — so a configured
    # 360s budget took a real wall-clock 1h50m to actually expire against a fully
    # dead cluster. Track the deadline against bash's `$SECONDS` (real elapsed
    # time regardless of how long a single predicate/refresh call takes) instead —
    # matching the wall-clock-ceiling pattern already used by
    # wait_for_node_removed/wait_for_container_exit elsewhere in this codebase.
    local start_seconds=$SECONDS
    local deadline=$((start_seconds + timeout))
    local cloud_poll="false"
    if [ "${CLOUD_MODE:-false}" = "true" ]; then
        cloud_poll="true"
        _refresh_mgmt_entry_point_bounded "$timeout" >/dev/null 2>&1 || true
    fi
    while [ "$SECONDS" -lt "$deadline" ]; do
        # #628: the deadline used to be checked only BETWEEN iterations, so a
        # predicate that hung overran arbitrarily (4596s observed against a 480s
        # budget; a whole suite once ran 19057s against cloud). Export the
        # remaining budget for transport-touching predicates that cooperate via
        # remote_exec_bounded, AND enforce it unconditionally via _fork_bounded
        # below — an iteration now cannot outlive the budget it belongs to
        # whether or not the predicate itself cooperates.
        export WAIT_FOR_REMAINING=$((deadline - SECONDS))
        polls=$((polls + 1))
        if [ -n "$value_cmd" ]; then
            : > "$valuefile"
            : > "$valuercfile"
        fi
        # _wait_for_poll_once runs value_cmd+check_cmd inside a fork bounded to the
        # remaining budget (_fork_bounded forks THIS interpreter rather than
        # `bash -c`, so check_cmd/value_cmd still see every function sourced from
        # lib/common.sh/lib/cluster.sh — a fresh interpreter would not). A poll
        # killed for hitting the wall returns a signal exit (128+N: e.g. 143 for
        # SIGTERM), which falls through the same `case` default below as an
        # ordinary "predicate said no" — correct, since either way the iteration
        # simply didn't succeed and the wait should keep polling, not treat a
        # self-inflicted kill as the "buggy predicate" 2|127 case.
        #
        # #1226/B8: _fork_bounded's job here is to catch a predicate that HANGS
        # (the original defect: unbounded, 4596s/19057s observed), not to
        # truncate a poll that is merely slower than the sliver of budget left
        # once the deadline is close. A poll already in flight whose value_cmd
        # takes a real 8s against a 6s remaining budget must still be allowed
        # to finish — the caller's own post-hoc elapsed-vs-budget check is what
        # reports that overrun (S20 in test-self-drain-quorum-loss.sh), not a
        # kill from inside wait_for.
        #
        # DESIGN (owner ruling): the wall-clock DEADLINE governs whether a NEW
        # poll may START — that is the `while` loop condition above, unchanged.
        # It never governs whether an IN-FLIGHT poll may FINISH. Killing a poll
        # mid-flight collapses "recovered, slowly" into "never recovered" and
        # destroys a real operator diagnostic (B8: a late "5 cores" read must
        # still register as a read, so the CALLER can report the slow-recovery
        # message instead of a generic timeout).
        #
        # So the per-poll bound is a FIXED CAP, independent of WAIT_FOR_REMAINING
        # — it no longer shrinks as the deadline approaches. This is what
        # actually closes #1226's 5h17m runaway: that overrun came from MANY
        # iterations each doing degraded-provider work, not from one long poll,
        # and a fixed per-iteration cap bounds every single one of them,
        # including ones nowhere near the deadline (the old WAIT_FOR_REMAINING
        # bound only clamped iterations near the END of the budget). The cap is
        # the largest single provider-call ceiling already legitimate in this
        # file — non-cloud _api_call's `-m 30`, itself more generous than
        # cloud's `${CLOUD_API_MAX_TIME:-15}` — so any predicate/value_cmd built
        # from this file's own primitives finishes well inside it; anything
        # that doesn't is a genuine hang and gets killed.
        #
        # GUARANTEE, stated precisely because it is weaker than "bounded by
        # timeout": worst case is BUDGET + ONE POLL CAP, not BUDGET alone — the
        # last poll can start a moment before the deadline and still run up to
        # the full cap. That trade is deliberate: the stronger guarantee is
        # only buyable by killing an in-flight poll, which is the diagnostic
        # loss above. A killed poll is still classified as a failed READ (the
        # existing branch below), never as a buggy predicate.
        local poll_bound=${WAIT_FOR_POLL_CAP_S:-30}
        _fork_bounded "$poll_bound" _wait_for_poll_once && rc=0 || rc=$?
        if [ -n "$value_cmd" ]; then
            value_rc=$(cat "$valuercfile" 2>/dev/null)
            if [ -z "$value_rc" ]; then
                # Killed by the wall clock before the fork even finished the
                # value_cmd read — still a failed read, just say why.
                read_failures=$((read_failures + 1))
                last_value="<read failed: ${value_cmd} killed at ${poll_bound}s bound, no value>"
                unset WAIT_FOR_VALUE
            elif [ "$value_rc" -eq 0 ] && [ -s "$valuefile" ]; then
                value=$(cat "$valuefile" 2>/dev/null)
                last_value="$value"
                export WAIT_FOR_VALUE="$value"
            else
                # Either value_rc != 0, or the reader exited 0 but printed
                # nothing (valuefile still empty from this iteration's
                # truncation) — _wait_for_poll_once treats that as no value
                # obtained and never evaluates check_cmd, so wait_for must
                # count it as a failed read rather than a successful empty one.
                read_failures=$((read_failures + 1))
                last_value="<read failed: ${value_cmd} rc=${value_rc}, no value>"
                unset WAIT_FOR_VALUE
            fi
        fi
        case "$rc" in
            0)
                log_pass "${description} ($((SECONDS - start_seconds))s)"
                rm -f "$errfile" "$valuefile" "$valuercfile"
                # A read belongs to this wait only: a later wait without a reader must
                # never see it (#1051 round 3).
                unset WAIT_FOR_VALUE
                return 0
                ;;
            2|127)
                # Bash parse error / command not found — predicate is buggy, not just false.
                # Surface it so a test author can fix the typo instead of waiting for timeout.
                # A count helper's failed read no longer lands here when it is passed as
                # value_cmd: that poll never evaluates check_cmd.
                log_warn "wait_for predicate emitted shell error (rc=${rc}): $(head -c 300 < "$errfile")"
                ;;
        esac
        # On cloud, a non-zero predicate may mean the pinned endpoint just died
        # (the node it pointed at was killed). Rotate to a live node BEFORE the
        # next poll so the dead endpoint isn't re-probed at full cost every
        # iteration. Cheap: succeeds via the `-m 2` happy-path probe when the
        # current endpoint is still live, scans VMs only when it genuinely died.
        # #1226: bounded to whatever budget is left — this call sits inside the
        # SAME iteration as the poll above, so it must not be the thing that
        # blows the deadline (this was the specific call the bug report names as
        # the actual source of the worst overruns).
        if [ "$cloud_poll" = "true" ]; then
            local refresh_remaining=$((deadline - SECONDS))
            _refresh_mgmt_entry_point_bounded "$refresh_remaining" >/dev/null 2>&1 || true
        fi
        # Skip the final sleep once the deadline has already passed — avoids
        # overshooting the wall-clock ceiling by an extra `interval` for no reason.
        [ "$SECONDS" -lt "$deadline" ] && sleep "$interval"  # sleep-ok: poll interval of a loop with a deadline, waiting for the wait_for condition
    done
    local read_note=""
    if [ -n "$value_cmd" ]; then
        read_note=" — last observed value: ${last_value:-<none: no poll ran>} (${read_failures} of ${polls} read(s) failed)"
    fi
    unset WAIT_FOR_VALUE
    log_fail "${description} (timed out after $((SECONDS - start_seconds))s, budget ${timeout}s)${read_note}"
    rm -f "$errfile" "$valuefile" "$valuercfile"
    return 1
}

# ---------------------------------------------------------------------------
# Assertions
# ---------------------------------------------------------------------------
assert_eq() {
    local actual="$1" expected="$2" desc="$3"
    if [ "$actual" = "$expected" ]; then
        log_pass "$desc"
        return 0
    fi
    log_fail "${desc}: expected '${expected}', got '${actual}'"
    return 1
}

assert_ne() {
    local actual="$1" unexpected="$2" desc="$3"
    if [ "$actual" != "$unexpected" ]; then
        log_pass "$desc"
        return 0
    fi
    log_fail "${desc}: expected NOT '${unexpected}', got '${actual}'"
    return 1
}

assert_gt() {
    local actual="$1" threshold="$2" desc="$3"
    if [ "$actual" -gt "$threshold" ] 2>/dev/null; then
        log_pass "$desc"
        return 0
    fi
    log_fail "${desc}: expected > ${threshold}, got '${actual}'"
    return 1
}

assert_ge() {
    local actual="$1" threshold="$2" desc="$3"
    if [ "$actual" -ge "$threshold" ] 2>/dev/null; then
        log_pass "$desc"
        return 0
    fi
    log_fail "${desc}: expected >= ${threshold}, got '${actual}'"
    return 1
}

assert_contains() {
    local haystack="$1" needle="$2" desc="$3"
    if echo "$haystack" | grep -q "$needle"; then
        log_pass "$desc"
        return 0
    fi
    log_fail "${desc}: output does not contain '${needle}'"
    return 1
}

assert_http_status() {
    local url="$1" expected="$2" desc="$3"; shift 3
    local status
    status=$(curl -sk -o /dev/null -w "%{http_code}" "$@" "$url")
    assert_eq "$status" "$expected" "$desc"
}

assert_json_field() {
    local json="$1" field="$2" expected="$3" desc="$4"
    local actual
    actual=$(json_value "$json" "$field")
    assert_eq "$actual" "$expected" "$desc"
}

# ---------------------------------------------------------------------------
# JSON helpers (shell-based, see lib/json.sh)
# ---------------------------------------------------------------------------
json_field() {
    local json="$1" field="$2"
    json_value "$json" "$field"
}

json_len() {
    local json="$1"
    json_array_length "$json"
}

# ---------------------------------------------------------------------------
# SSH / SCP helpers
# ---------------------------------------------------------------------------
# Single source of truth for SSH options. Used by remote_exec, remote_scp, and
# cloud_ssh so a future change (timeout, ProxyJump, ControlMaster) lands in one
# place. ServerAliveInterval+ServerAliveCountMax detect stalled TCP within ~60s
# and abort — without them, ssh/scp block indefinitely on half-closed sockets
# (observed: 90+ min stall on a stale connection).
SSH_OPTS=(-o StrictHostKeyChecking=no
          -o ConnectTimeout=10
          -o ServerAliveInterval=15
          -o ServerAliveCountMax=4)

remote_exec() {
    : "${AETHER_SSH_USER:?AETHER_SSH_USER must be set for remote_exec}"
    : "${AETHER_SSH_KEY:?AETHER_SSH_KEY must be set for remote_exec}"
    # `-n` (stdin from /dev/null) is LOAD-BEARING, not hygiene. Without it ssh SLURPS STDIN, so any
    # remote_exec reached from inside a `while read ... done < file` loop eats the rest of that file
    # and the loop silently runs a couple of iterations instead of all of them.
    #
    # This was already known and fixed ONE LEVEL DOWN — `node_app_endpoints` closes stdin around
    # `host_port_for_container` with a comment describing this exact failure (measured 2026-08-14: a
    # healthy 5-node cluster reported "1 per-node app endpoint resolved"). But the guard was applied at
    # the call site, so every other path stayed exposed. On 2026-08-23 it bit again, further out:
    # 02w's durability assertion iterates its ACKED-key file on stdin and calls read_amount per key;
    # that reaches refresh_app_endpoints -> node_app_endpoints -> remote_exec "docker ps ...", which is
    # NOT guarded. The loop checked 2 of 40 acked entities and reported "1/2 lost" — a durability
    # verdict rendered over 5% of its population, in the one assertion the suite exists to make.
    #
    # Guarding the TOOL rather than each caller is the fix: 59 call sites, none of which feeds stdin
    # deliberately (verified — no heredoc, no pipe, no redirect into remote_exec anywhere in the tree).
    ssh -n -i "$AETHER_SSH_KEY" "${SSH_OPTS[@]}" \
        "${AETHER_SSH_USER}@${TARGET_HOST}" "$@"
}

# #628: bounded remote execution for POLL PREDICATES and probes. The REMOTE `timeout`
# binary bounds the command itself (a hung `docker ps` on a contended daemon), which
# SSH's ConnectTimeout cannot — that guards connection SETUP only, and the 2026-08-22
# 02-chaos run overran its budgets exactly this way. Runs `timeout` on the Linux
# docker host, so macOS runners need no coreutils. rc 124 = the command hit the bound;
# every other rc passes through ssh's contract unchanged. Callers MUST check rc —
# distinguishing empty-from-unreachable is the point.
# Usage: remote_exec_bounded <seconds> "<command>"
remote_exec_bounded() {
    local secs="$1"
    shift
    remote_exec "timeout ${secs} $*"
}

# Copy a local file to a remote path on TARGET_HOST.
# Usage: remote_scp <local-src> <remote-dst>
# Fails loudly if AETHER_SSH_USER / AETHER_SSH_KEY are unset — no silent
# fallback to root, which previously masked auth failures as TCP timeouts.
remote_scp() {
    : "${AETHER_SSH_USER:?AETHER_SSH_USER must be set for remote_scp}"
    : "${AETHER_SSH_KEY:?AETHER_SSH_KEY must be set for remote_scp}"
    local src="$1" dst="$2"
    scp -q -i "$AETHER_SSH_KEY" "${SSH_OPTS[@]}" \
        "$src" "${AETHER_SSH_USER}@${TARGET_HOST}:${dst}"
}

# ---------------------------------------------------------------------------
# Environment type and cloud access
# ---------------------------------------------------------------------------
ENV_TYPE="${ENV_TYPE:-docker}"
export ENV_TYPE
CLOUD_MODE="${CLOUD_MODE:-false}"   # backward compat: true maps to ENV_TYPE=cloud
if [ "$CLOUD_MODE" = "true" ]; then ENV_TYPE="cloud"; fi
# Sync the reverse direction: kill_node, restart_all_nodes, etc. still branch on CLOUD_MODE.
if [ "$ENV_TYPE" = "cloud" ]; then CLOUD_MODE="true"; fi
export CLOUD_MODE
# BASTION_IP is retained for backward-compat env templates but ignored under
# Option A (direct public-IP addressing). Bastion-via-private-network is Option B.
BASTION_IP="${BASTION_IP:-}"
if [ -n "$BASTION_IP" ] && [ "$ENV_TYPE" = "cloud" ]; then
    echo "[WARN]  BASTION_IP=${BASTION_IP} is set but cloud_ssh now uses direct public-IP addressing (Option A) — value ignored." >&2
fi
CLOUD_TIMEOUT_MULTIPLIER="${CLOUD_TIMEOUT_MULTIPLIER:-1}"
# Source name for cloud-provisioned nodes — matches `[source.<name>]` in cloud TOML.
# Bootstrap-state stores nodeIds in the form `<source>-<role>-<index>` (e.g.,
# `hetzner-eu-core-0`); the test harness uses friendly `node-N` IDs and translates
# to the bootstrap form via this prefix when looking up public IPs.
CLOUD_SOURCE_NAME="${CLOUD_SOURCE_NAME:-hetzner-eu}"

# Cloud provider seam. Selects the compute/firewall backend the chaos primitives
# (cloud_kill_vm / cloud_partition_node / cloud_server_id, lib/cluster.sh) dispatch
# on. Only `hetzner` (via the `hcloud` CLI + Hetzner API) is implemented today;
# a future `aws` / `gcloud` branch slots into the same `case "$CLOUD_PROVIDER"`
# without touching call sites. Inferred from CLOUD_SOURCE_NAME when unset
# (`hetzner-*` → hetzner) so existing cloud configs keep working unchanged.
case "${CLOUD_PROVIDER:-}" in
    "" )
        case "$CLOUD_SOURCE_NAME" in
            hetzner-*|hetzner) CLOUD_PROVIDER="hetzner" ;;
            aws-*|aws)         CLOUD_PROVIDER="aws" ;;
            gcp-*|gcloud-*|gcp|gcloud) CLOUD_PROVIDER="gcp" ;;
            *)                 CLOUD_PROVIDER="hetzner" ;;
        esac
        ;;
esac
export CLOUD_PROVIDER

# Hetzner Cloud REST API base. Overridable for testing. No longer consumed by the
# cloud resolver helpers (cloud_server_id maps IP->id via the `hcloud` CLI, which
# talks to the API itself); retained as a single knob for any future raw-API probe.
HCLOUD_API="${HCLOUD_API:-https://api.hetzner.cloud/v1}"

# Management API URL scheme. Defaults to http; switched to https by run-tests.sh
# when the cluster's bootstrap config has [operations.tls] auto_generate = true
# (cluster B in cloud mode).
MGMT_SCHEME="${MGMT_SCHEME:-http}"

# Translate a friendly Docker-style node id (node-N, 1-based) into the actual
# node id used at the runtime.
#
# - Docker: NodeId == container_name; compose names containers `aether-<CLUSTER_ID>-node-<N>`
#   (CLUSTER_ID is "a" or "b"). `node-1` → `aether-${CLUSTER_ID}-node-1`. If
#   the caller already passes the full form, it's returned unchanged. If
#   CLUSTER_ID is unset (legacy single-cluster scripts), the input passes
#   through verbatim.
# - Cloud: runtime ids carry the bootstrap source prefix: `node-1` →
#   `${CLOUD_SOURCE_NAME}-core-0`, etc.
#
# Use this whenever a test calls a management endpoint that takes a node-id path
# parameter (e.g. /api/v1/nodes/drain/<id>, /api/node/lifecycle/<id>). Test helpers
# that go through SSH (cloud_ssh / kill_node) already translate internally; use
# this only when the node id reaches the runtime as-is.
to_node_id() {
    local node_id="$1"
    if [ "${CLOUD_MODE:-false}" = "true" ]; then
        if [[ "$node_id" =~ ^node-([0-9]+)$ ]]; then
            local idx=$((${BASH_REMATCH[1]} - 1))
            echo "${CLOUD_SOURCE_NAME}-core-${idx}"
            return 0
        fi
        echo "$node_id"
        return 0
    fi
    # Docker path: pre-prefixed full forms pass through unchanged.
    case "$node_id" in
        aether-*) echo "$node_id"; return 0 ;;
    esac
    if [[ "$node_id" =~ ^node-([0-9]+)$ ]] && [ -n "${CLUSTER_ID:-}" ]; then
        local ordinal="${BASH_REMATCH[1]}"
        if [ "$CLUSTER_ID" = "b" ]; then
            ordinal=$(b_seed_number "$(b_current_generation)" "$ordinal")
        fi
        echo "aether-${CLUSTER_ID}-node-${ordinal}"
        return 0
    fi
    echo "$node_id"
}

# ---------------------------------------------------------------------------
# Cluster B core-node generations (#1968, #1543)
# ---------------------------------------------------------------------------
# A node id never returns: restart_all_nodes restarts the whole cluster onto FRESH core ids and restores the KV from the
# backup. Core ids are `aether-b-node-<number>`. Generation 0 (the first start) is 1..5; generation G >= 1 is G*100+i, so
# every id still ends in digits and the ordinal (i) is recoverable as (number-1)%100+1 wherever an id is mapped to a
# host port or a position. The current generation is kept on the Docker host (one cluster B per host), read when needed.
BACKUP_REMOTE_VOLUME="aether-b-backup-remote"
BACKUP_GENERATION_FILE='~/.aether-b-generation'

# The core number of seed ordinal <i> (1-based) at generation <G>.
b_seed_number() {
    local gen="$1" ordinal="$2"
    if [ "${gen:-0}" -gt 0 ] 2>/dev/null; then
        echo $((gen * 100 + ordinal))
    else
        echo "$ordinal"
    fi
}

# The 0-based position of core number <N> (any generation) in the fixed per-seed port ranges.
b_seed_offset() {
    echo $((($1 - 1) % 100))
}

# The current generation of cluster B, 0 when none was ever started by restart_all_nodes. Cached per process in a NON-exported
# variable that restart_all_nodes refreshes, so a suite subshell started after a restart reads the file once.
b_current_generation() {
    if [ -z "${_AETHER_B_GEN:-}" ]; then
        _AETHER_B_GEN=$(remote_exec "cat ${BACKUP_GENERATION_FILE} 2>/dev/null || echo 0" 2>/dev/null | tail -n1 | tr -dc '0-9')
        _AETHER_B_GEN="${_AETHER_B_GEN:-0}"
    fi
    echo "$_AETHER_B_GEN"
}

# Shell run on the Docker host to (re)create the backup remote of a cluster B start: a fresh external volume holding an
# initialised bare repository owned by the in-container user (uid 1000), and generation 0. The remote is what a restart restores
# from, so it must exist before the nodes boot and must not be removed by `compose down -v` (it is external).
backup_remote_init_script() {
    cat <<SCRIPT
docker volume rm -f ${BACKUP_REMOTE_VOLUME} >/dev/null 2>&1; rm -f ${BACKUP_GENERATION_FILE}; docker volume create ${BACKUP_REMOTE_VOLUME} >/dev/null && docker run --rm --user root --entrypoint sh -v ${BACKUP_REMOTE_VOLUME}:/r aether-node:local -c 'git init -q --bare /r/kv.git && chown -R 1000:1000 /r'
SCRIPT
}

# Map a node's runtime id (as reported by the management API, e.g. in
# scheduled-tasks `registeredBy` or a SliceNotLocal retry hint) to the 0-based core
# offset that node_api_get/node_api_post / node_base_url expect.
#
#   docker/remote: `aether-{a|b}-node-N` or bare `node-N` (N is 1-based) → offset N-1
#   cloud:         `<source>-core-K`     (K is already 0-based)          → offset K
#
# Prints the offset on stdout, rc 0 on success; rc 1 if the id matches no known form.
_registered_by_to_offset() {
    local id="$1"
    if [[ "$id" =~ ^(aether-[ab]-)?node-([0-9]+)$ ]]; then
        b_seed_offset "${BASH_REMATCH[2]}"
        return 0
    fi
    if [[ "$id" =~ ^[A-Za-z0-9-]+-core-([0-9]+)$ ]]; then
        echo "${BASH_REMATCH[1]}"
        return 0
    fi
    return 1
}


# Return the Hetzner server ID (numeric) for a cluster node id — seed OR CTM
# replacement. IP-based and cluster-correct: resolve the node to its routable
# public IP via cloud_public_ip (cluster-scoped — bootstrap-state for seeds,
# this cluster's mgmt API for replacements), then map that IP to a server id with
# the `hcloud` CLI. Needed by the provider chaos primitives (poweroff / firewall
# apply) which address servers by id, not IP. Prints the id on stdout + rc 0;
# logs and returns non-zero on failure.
#
# Robustness: NEVER parse Hetzner's multi-line pretty-printed JSON with line-based
# grep (the old _hcloud_resolve_server bug — `"ipv4"`/`"ip"` land on separate
# lines so the regex never matched, the ip came back empty, and resolution bailed
# even for bootstrap seeds). `hcloud server list -o columns=id,ipv4 -o noheader`
# emits one `id<WS>ipv4` row per server with the JSON parsed internally; awk does
# an exact field match. Cluster disambiguation comes from cloud_public_ip (the IP
# is unique per VM), not from a global `aether-node-id` label scan (which matched
# the same seed id across BOTH clusters' VMs — the A/B ambiguity bug).
#
# Provider-agnostic shell: dispatches on CLOUD_PROVIDER so an aws/gcp branch slots
# in later. Hetzner is the only implemented backend today.
#
# A NOT-FOUND outcome is a PROBE MISS, not a failure: nothing on stdout, a log_warn on stderr, rc 1.
# log_fail prints on the stdout that callers capture with $(...) while still counting through the fail
# file, so a miss became a counted [FAIL] with no visible line (12-network S05, cloud run 4). A caller
# for which a miss is fatal logs its own log_fail on rc!=0. Argument/provider errors (rc 2) stay loud.
#
# THREE distinct non-success outcomes, and callers must not conflate them:
#   rc 1  the node's address is KNOWN and no server holds it: the VM is gone (the only "departed" evidence);
#   rc 3  UNKNOWN: the address could not be resolved, or hcloud could not list servers. Says NOTHING about the
#         VM, which may be running. An existence probe treats rc 3 as "cannot tell", never as "gone".
#   rc 2  harness/argument/provider error.
cloud_server_id() {
    local node_id="${1:-}"
    if [ -z "$node_id" ]; then
        log_fail "cloud_server_id: node id argument is required"
        return 2
    fi
    case "${CLOUD_PROVIDER:-hetzner}" in
        hetzner)
            if ! command -v hcloud >/dev/null 2>&1; then
                log_fail "cloud_server_id: hcloud CLI not found (required for provider 'hetzner')"
                return 2
            fi
            local ip
            ip=$(cloud_public_ip "$node_id") || {
                log_warn "cloud_server_id: could not resolve a public IP for '${node_id}' (cluster-scoped lookup failed); the VM's existence is UNKNOWN" >&2
                return 3
            }
            # Map IP -> numeric server id. `hcloud -o columns -o noheader` prints
            # `id<WS>ipv4` per server; awk exact-matches column 2 and prints the id.
            # No manual JSON parsing — hcloud handles the (multi-line) API body.
            local sid servers
            servers=$(hcloud server list -o columns=id,ipv4 -o noheader 2>/dev/null) || {
                log_warn "cloud_server_id: hcloud server list failed; the existence of '${node_id}' (${ip}) is UNKNOWN" >&2
                return 3
            }
            sid=$(printf '%s\n' "$servers" | awk -v ip="$ip" '$2==ip{print $1; exit}')
            if [ -z "$sid" ]; then
                log_warn "cloud_server_id: no Hetzner server has public IP '${ip}' (node '${node_id}')" >&2
                return 1
            fi
            printf '%s\n' "$sid"
            return 0
            ;;
        *)
            log_fail "cloud_server_id: provider '${CLOUD_PROVIDER}' not implemented (only 'hetzner')"
            return 2
            ;;
    esac
}

# bootstrap-state.json that `aether cluster bootstrap` writes under
# ~/.aether/clusters/<BOOTSTRAP_CLUSTER_NAME>/.
#
# <node-id> accepts two forms:
#   - "node-N"            (1-based fixture form used by tests)            →  translated to <CLOUD_SOURCE_NAME>-core-<N-1>
#   - "<source>-<role>-K" (raw bootstrap nodeId, e.g. hetzner-eu-core-2)  →  used as-is
#
# Cluster name resolution: $BOOTSTRAP_CLUSTER_NAME (set by run-tests.sh per cluster);
# falls back to CLOUD_BOOTSTRAP_CLUSTER for ad-hoc invocations.
#
# Returns the IP on stdout. A NOT-FOUND outcome (state file missing, arrays missing, no entry for the
# node) is a PROBE MISS: nothing on stdout, a log_warn on stderr, rc 1 — never log_fail. log_fail prints
# on the stdout a caller captures with $(...) while still counting through the fail file (#1511), so a
# miss became a counted [FAIL] with no visible line (02-chaos S19 x2, 12-network S05; cloud run 4). The
# caller decides whether a miss is fatal and logs its own log_fail then. Argument errors (rc 2) are
# harness bugs and stay loud.
cloud_public_ip() {
    local node_id="${1:-}"
    if [ -z "$node_id" ]; then
        log_fail "cloud_public_ip: node id argument is required"
        return 2
    fi
    local cluster="${BOOTSTRAP_CLUSTER_NAME:-${CLOUD_BOOTSTRAP_CLUSTER:-}}"
    if [ -z "$cluster" ]; then
        log_fail "cloud_public_ip: BOOTSTRAP_CLUSTER_NAME unset (run-tests.sh sets this per cluster)"
        return 2
    fi
    local state_file="${HOME}/.aether/clusters/${cluster}/bootstrap-state.json"
    if [ ! -f "$state_file" ]; then
        log_warn "cloud_public_ip: bootstrap-state.json not found at ${state_file}" >&2
        return 1
    fi
    # Translate friendly node-N → bootstrap nodeId form.
    local target="$node_id"
    if [[ "$node_id" =~ ^node-([0-9]+)$ ]]; then
        local idx=$((${BASH_REMATCH[1]} - 1))
        target="${CLOUD_SOURCE_NAME}-core-${idx}"
    fi
    # Parse parallel arrays. The persisted JSON (BootstrapStateJson.appendStringList)
    # writes them as: "provisionedNodeIds": ["a", "b", ...]  / "collectedAddresses": ["1.2.3.4", ...]
    # — both flat string arrays in matching order.
    local ids_raw addrs_raw
    ids_raw=$(awk -v RS='' '{
        match($0, /"provisionedNodeIds"[[:space:]]*:[[:space:]]*\[[^]]*\]/);
        if (RSTART > 0) print substr($0, RSTART, RLENGTH);
    }' "$state_file")
    addrs_raw=$(awk -v RS='' '{
        match($0, /"collectedAddresses"[[:space:]]*:[[:space:]]*\[[^]]*\]/);
        if (RSTART > 0) print substr($0, RSTART, RLENGTH);
    }' "$state_file")
    if [ -z "$ids_raw" ] || [ -z "$addrs_raw" ]; then
        log_warn "cloud_public_ip: provisionedNodeIds or collectedAddresses missing from ${state_file}" >&2
        return 1
    fi
    # Strip key + brackets, split into one quoted token per line, drop quotes.
    local ids addrs
    ids=$(printf '%s' "$ids_raw" | sed 's/.*\[//; s/\].*//' | tr ',' '\n' | sed 's/^[[:space:]]*"//; s/"[[:space:]]*$//')
    addrs=$(printf '%s' "$addrs_raw" | sed 's/.*\[//; s/\].*//' | tr ',' '\n' | sed 's/^[[:space:]]*"//; s/"[[:space:]]*$//')
    # Find the index of $target in $ids and return the parallel entry from $addrs.
    local pos=0 ip=""
    local id
    while IFS= read -r id; do
        pos=$((pos + 1))
        if [ "$id" = "$target" ]; then
            ip=$(printf '%s\n' "$addrs" | sed -n "${pos}p")
            break
        fi
    done <<< "$ids"
    if [ -z "$ip" ]; then
        # bootstrap-state.json only records the nodes provisioned at bootstrap. A
        # CTM-provisioned REPLACEMENT VM (cloud auto-heal) is NOT in that file — its
        # node-id reaches us from /api/v1/nodes/status, not from bootstrap. Ask THIS
        # cluster's own management API for the node's advertised transport address.
        #
        # `GET /api/v1/nodes/endpoint/<id>` (harness-resilience spec A1) returns
        # {"nodeId":..,"address":"host:port","reachable":bool} where `address` is the
        # node's own view of its cluster-transport endpoint. The advertise-host fix
        # makes `host` a routable public IP on cloud, so we take the host portion.
        #
        # CLUSTER-SCOPED + UNAMBIGUOUS: api_get resolves via _resolve_live_endpoint,
        # which addresses THIS cluster's live mgmt endpoint — so an A-vs-B
        # node-id collision (the seed `aether-node-id` label ambiguity) cannot occur:
        # the answer comes from the cluster that actually owns the node-id. This
        # replaces the old raw-curl + grep-the-label provider fallback, which (a)
        # could not parse Hetzner's multi-line pretty-printed JSON and (b) matched a
        # bare `aether-node-id=<seed-id>` label across BOTH clusters' VMs.
        #
        # Resolve by the ORIGINAL node_id (CTM ids do not carry `<source>-core-N`).
        local ep_body ep_addr
        ep_body=$(api_get "/api/v1/nodes/endpoint/${node_id}" 2>/dev/null || true)
        if [ -n "$ep_body" ]; then
            ep_addr=$(json_value "$ep_body" "address")
            ip="${ep_addr%%:*}"   # strip ":port"; leave a bare host/IP
        fi
        if [ -n "$ip" ]; then
            printf '%s\n' "$ip"
            return 0
        fi
        log_warn "cloud_public_ip: no entry for '${target}' (input='${node_id}') in ${state_file} and this cluster's /api/v1/nodes/endpoint/${node_id} returned no address" >&2
        return 1
    fi
    printf '%s\n' "$ip"
}

# Map a node id to its public IP — Option A (direct public-IP addressing).
# Backward-compat shim retained so existing call sites keep working unchanged.
cloud_node_ip() {
    cloud_public_ip "$1"
}

# SSH directly to a cloud node's public IP (Option A — no bastion / ProxyJump).
# Resolves the IP from bootstrap-state.json via cloud_public_ip; fails fast if the
# state file is absent so callers see the real cause instead of a misleading
# "ssh: name resolution" or "Connection refused".
#
# **User defaults to `root`** (configurable via CLOUD_SSH_USER) because cloud
# bootstrap installs Docker after creating the unprivileged `aether` user, so
# `aether` is not in the docker group and `docker ps` fails with permission
# denied. cloud-init runs as root and has full docker access. This matches the
# bootstrap-side default (handover 2026-04-12 §163: "Cloud sources now default
# to root for the SSH-back commands").
cloud_ssh() {
    local node_id="$1"; shift
    local target_ip
    target_ip=$(cloud_public_ip "$node_id") || return $?
    cloud_ssh_ip "$target_ip" "$@"
}

# SSH to an already-resolved address. For callers that resolve through a cache (S19's pre-kill
# survivor IPs) and must not re-resolve mid-quorum-loss; cloud_ssh is this plus the live lookup.
cloud_ssh_ip() {
    local target_ip="$1"; shift
    ssh "${SSH_OPTS[@]}" \
        -i "${AETHER_SSH_KEY}" \
        "${CLOUD_SSH_USER:-root}@${target_ip}" "$@"
}

# ---------------------------------------------------------------------------
# JVM-runtime systemd unit inspection (H1/H2, 2026-09-13 cloud-JVM harness
# fixes: docker inspect over SSH is a hard failure on --runtime jvm, since a
# JVM cloud VM has no docker daemon at all — the node runs as systemd unit
# `aether-node`, Restart=no by deliberate product design. Shared here (rather
# than duplicated per suite) so it is unit-testable via
# test/test-cloud-helpers.sh by stubbing cloud_ssh/ssh, and so every caller
# reads the halt reason the same way.
# ---------------------------------------------------------------------------

# Read one or more `systemctl show aether-node` properties on a node's own VM
# over SSH. Prints raw "KEY=value\n..." lines on stdout in whatever order
# systemd returns them (callers extract by field name via jvm_unit_field, so
# order never matters). Returns the ssh/remote-command rc — a non-zero rc
# means either the SSH transport failed or the remote systemctl invocation
# itself failed; the caller must not treat rc!=0 output as a valid reading.
jvm_unit_show() {
    local node_id="$1" properties="$2"
    cloud_ssh "$node_id" "systemctl show aether-node --property=${properties} 2>&1"
}

# Extract one KEY=value field's value from jvm_unit_show's raw output. Prints
# nothing if the field is absent (e.g. rc!=0 output, or a field name typo) —
# callers must treat an empty result as "not read", never coerce it into a
# passing or failing comparison value.
jvm_unit_field() {
    local show="$1" field="$2"
    printf '%s\n' "$show" | sed -n "s/^${field}=//p" | head -1 | tr -d '\r'
}

# The designed drain-halt signature of the aether-node unit: the node's drain ends in
# the Runtime.getRuntime().halt(2) that AetherNode.aetherNode(...) wires as
# DrainProcedure's jvmExit, and Restart=no leaves the unit at ActiveState=failed with
# ExecMainStatus=2. The ONE predicate both readers of the S19 halt REASON use (S19
# tier 2 and the exit-code step in test-self-drain-quorum-loss.sh), so they cannot
# disagree. The reap gate asks a different question — may this VM be reaped — and
# accepts a broader positive-evidence class (_cloud_vm_node_state, lib/cluster.sh).
jvm_unit_is_drain_halt() {
    local active_state="$1" exec_status="$2"
    [ "$active_state" = "failed" ] && [ "$exec_status" = "2" ]
}

# H2 (#1051): assert the drain-halt signature on a JVM-runtime node, read over SSH via
# systemctl show — the JVM-runtime analog of `docker inspect .State.ExitCode`. An
# SSH/systemctl read failure is a hard log_fail, never a silent pass. Unit-tested via
# test/test-cloud-helpers.sh and test/test-chaos-harness.sh with a stubbed ssh.
#
# With a THIRD argument (even empty) the read goes to that ADDRESS (cloud_ssh_ip) instead of resolving <node id> live, and
# proves WHICH VM answered: the same ssh command first prints the VM's own AETHER_NODE_ID (/etc/aether/node.env, written by
# the node's user-data), and a mismatch or missing id is a FAIL. After a quorum-loss drain a CTM survivor no longer resolves
# live (it is not in bootstrap-state.json and the cluster API is down), so callers pass the pre-kill cached address; and a
# cached address may have been RECYCLED onto another VM, which would answer with its own unit state (a successful read from
# the wrong subject). An empty address is an honest FAIL ("SSH not attempted"), never a guess.
jvm_unit_assert_drain_halt() {
    local node_id="$1" label="${2:-$1}"
    local show rc active_state exec_status
    if [ "$#" -ge 3 ]; then
        local ip="$3" expected="$1" observed
        if [ -z "$ip" ]; then
            log_fail "${label} systemd unit unread: IP unresolvable (no pre-kill cache entry, live lookup failed) — SSH not attempted"
            return 1
        fi
        [[ "$expected" =~ ^node-([0-9]+)$ ]] && expected="${CLOUD_SOURCE_NAME}-core-$(( ${BASH_REMATCH[1]} - 1 ))"
        show=$(cloud_ssh_ip "$ip" "grep -m1 '^AETHER_NODE_ID=' /etc/aether/node.env 2>&1; systemctl show aether-node --property=ActiveState,ExecMainStatus 2>&1")
        rc=$?
        if [ "$rc" -ne 0 ]; then
            log_fail "${label} systemd unit unreadable: SSH/systemctl failed (rc=${rc}) at ${ip}: $(printf '%s' "$show" | head -c 300)"
            return 1
        fi
        observed=$(jvm_unit_field "$show" "AETHER_NODE_ID" | tr -d '"')
        if [ -z "$observed" ]; then
            log_fail "${label} identity indeterminate: ${ip} returned no AETHER_NODE_ID, so it cannot be shown WHICH VM answered — the read is void, not a pass"
            return 1
        fi
        if [ "$observed" != "$expected" ]; then
            log_fail "${label} identity violation: read ${ip} expecting node '${expected}' but node '${observed}' answered — the cached survivor IP has been recycled onto another VM; its unit state says nothing about ${expected}"
            return 1
        fi
    else
        show=$(jvm_unit_show "$node_id" "ActiveState,ExecMainStatus")
        rc=$?
        if [ "$rc" -ne 0 ]; then
            log_fail "${label} systemd unit unreadable: SSH/systemctl failed (rc=${rc}): $(printf '%s' "$show" | head -c 300)"
            return 1
        fi
    fi
    active_state=$(jvm_unit_field "$show" "ActiveState")
    exec_status=$(jvm_unit_field "$show" "ExecMainStatus")
    if jvm_unit_is_drain_halt "$active_state" "$exec_status"; then
        log_pass "${label} systemd unit ActiveState=failed ExecMainStatus=2 (Runtime.halt(2), read via systemctl show)"
        return 0
    fi
    log_fail "${label} systemd unit is not in the drain-halt state: expected ActiveState=failed ExecMainStatus=2, got ActiveState='${active_state}' ExecMainStatus='${exec_status}'"
    return 1
}

# ---------------------------------------------------------------------------
# Node metrics collection (opt-in via COLLECT_METRICS=true)
# ---------------------------------------------------------------------------
METRICS_DIR="${METRICS_DIR:-/tmp/aether-test-metrics}"

# Collect thread count, RSS, heap info from all running nodes
collect_node_metrics() {
    local label="$1"
    local timestamp
    timestamp=$(date +%Y%m%d_%H%M%S)
    local outfile="${METRICS_DIR}/${timestamp}_${label}.txt"

    mkdir -p "$METRICS_DIR"

    echo "=== Node Metrics: ${label} (${timestamp}) ===" > "$outfile"

    for i in $(seq 1 "$NODE_COUNT"); do
        local container="aether-node-$i"
        echo "" >> "$outfile"
        echo "--- ${container} ---" >> "$outfile"

        # Thread count + RSS + VmSize
        remote_exec "docker exec ${container} sh -c 'cat /proc/1/status 2>/dev/null | grep -E \"Threads|VmRSS|VmSize|VmPeak\"'" >> "$outfile" 2>/dev/null || true

        # Java heap info (ZGC)
        remote_exec "docker exec ${container} jcmd 1 GC.heap_info" >> "$outfile" 2>/dev/null || true

        echo "" >> "$outfile"
    done

    log_info "Metrics saved: $outfile"
}

# Wrapper: collect before test
collect_metrics_before() {
    local test_name="$1"
    collect_node_metrics "before-${test_name}"
}

# Wrapper: collect after test
collect_metrics_after() {
    local test_name="$1"
    collect_node_metrics "after-${test_name}"
}

# Print summary of metrics diff (before vs after)
print_metrics_summary() {
    local test_name="$1"
    local before_file after_file
    before_file=$(ls -t "${METRICS_DIR}"/*_before-"${test_name}".txt 2>/dev/null | head -1)
    after_file=$(ls -t "${METRICS_DIR}"/*_after-"${test_name}".txt 2>/dev/null | head -1)

    if [[ -f "$before_file" && -f "$after_file" ]]; then
        echo -e "${BLUE}=== Metrics Delta: ${test_name} ===${NC}"
        echo "Before: $before_file"
        echo "After:  $after_file"
        # Show side-by-side thread counts
        paste <(grep "Threads:" "$before_file") <(grep "Threads:" "$after_file") | \
            awk '{printf "  Threads: %s -> %s\n", $2, $4}'
        paste <(grep "VmRSS:" "$before_file") <(grep "VmRSS:" "$after_file") | \
            awk '{printf "  RSS: %s kB -> %s kB\n", $2, $4}'
    fi
}

# ---------------------------------------------------------------------------
# Test runner
# ---------------------------------------------------------------------------
TESTS_PASSED=0
TESTS_FAILED=0
TESTS_SKIPPED=0

run_test() {
    local name="$1" fn="$2"
    local sanitized_name
    sanitized_name=$(echo "$name" | tr ' /' '_' | tr -cd '[:alnum:]_-')
    # Stamp TEST_TAG so log_* lines emitted by the test function are attributable
    # to the correct (suite, test) pair under cluster A's parallel execution.
    # Cleared at function exit so logs emitted by surrounding scaffolding don't
    # leak the last test's name.
    export TEST_TAG="$sanitized_name"
    # Cloud: remember the VMs the provider lists NOW (nodes join and leave mid-suite); the capture tries every
    # remembered VM, not only those still listed when a failure is finally captured (lib/capture.sh).
    [ -n "${SUITE_FAILCAP_DIR:-}" ] && capture_remember_vms "${CLUSTER_ID:-a}" "${SUITE_TAG:-no-suite}" >/dev/null 2>&1 || true
    echo ""
    log_step "=== TEST: ${name} ==="

    if [[ "${COLLECT_METRICS:-false}" == "true" ]]; then
        collect_metrics_before "$sanitized_name"
    fi

    # H2 latch: log_fail increments TEST_FAIL_COUNT. Reset to 0 here so each test
    # starts clean (any harness-scope log_fail calls before run_test are not
    # attributed to this test). After the test function runs, treat the test as
    # PASS only if BOTH the function returned 0 AND no [FAIL] lines were emitted.
    # Without this, helpers that emit `log_fail "..."` without propagating a
    # non-zero return (e.g. early in a long test, before later success-coded
    # commands) caused the suite to record PASS while the logs screamed FAIL.
    TEST_FAIL_COUNT=0
    local t_start t_elapsed fn_rc fails_before fails_logged
    fails_before=$(_harness_fail_lines)
    t_start=$(date +%s)
    # set -e abort guard: when the test script runs under `set -euo pipefail`, a
    # failing command inside "$fn" (including an unhandled non-zero return from a
    # helper like cluster_leader) propagates abort up through the function up
    # through this caller up through the whole script — skipping cleanup() and
    # leaving the cluster degraded for every subsequent test-*.sh in the suite.
    # The `if/else` form makes "$fn" a condition: set -e is masked, we capture
    # the return code, and the script keeps running so EXIT traps + explicit
    # cleanup() at the end of the test file can still execute.
    if "$fn"; then
        fn_rc=0
    else
        fn_rc=$?
    fi
    fails_logged=$(( $(_harness_fail_lines) - fails_before ))
    # A [FAIL] raised inside a $(...) capture counts through the fail file but its text went into the
    # caller's variable, so the log may show no line for it. When more were counted than the in-process
    # latch saw, print the test's whole fail-file record (every line from fails_before+1, exactly as counted;
    # which of them were already visible is not knowable here), so a counted [FAIL] never appears only as a number.
    if [ "$fails_logged" -gt "${TEST_FAIL_COUNT:-0}" ] && [ -f "${HARNESS_FAIL_FILE:-}" ]; then
        log_info "run_test: '${name}' counted [FAIL] record for this test (${fails_logged} counted, ${TEST_FAIL_COUNT:-0} printed above):"
        sed -n "$((fails_before + 1)),\$p" "$HARNESS_FAIL_FILE" | sed 's/^/    | /'
    fi
    [ "${TEST_FAIL_COUNT:-0}" -gt "$fails_logged" ] && fails_logged=${TEST_FAIL_COUNT:-0}
    HARNESS_FAIL_CONSUMED=$(_harness_fail_lines)
    if [ "$fn_rc" -eq 0 ] && [ "$fails_logged" -eq 0 ]; then
        TESTS_PASSED=$((TESTS_PASSED + 1))
    else
        if [ "$fn_rc" -eq 0 ]; then
            log_warn "run_test: '${name}' function returned 0 but emitted ${fails_logged} [FAIL] line(s) — recording as FAIL"
        fi
        TESTS_FAILED=$((TESTS_FAILED + 1))
    fi
    t_elapsed=$(( $(date +%s) - t_start ))
    log_info "duration: ${sanitized_name}=${t_elapsed}s"
    # Emit per-test duration to the timings aggregator (issue #174).
    if [ -n "${QUIESCED_TIMINGS_FILE:-}" ]; then
        printf 'test_%s=%s\n' "$sanitized_name" "$t_elapsed" >> "$QUIESCED_TIMINGS_FILE"
    fi

    if [[ "${COLLECT_METRICS:-false}" == "true" ]]; then
        collect_metrics_after "$sanitized_name"
        print_metrics_summary "$sanitized_name"
    fi
    unset TEST_TAG
    # Clear the latch so any scaffolding between tests doesn't carry stale state
    # into the next run_test invocation (defence in depth — run_test resets at top too).
    TEST_FAIL_COUNT=0
}

skip_test() {
    local name="$1" reason="$2"
    echo ""
    log_warn "=== SKIP: ${name} — ${reason} ==="
    TESTS_SKIPPED=$((TESTS_SKIPPED + 1))
}

print_summary() {
    # #1511: [FAIL] lines logged outside any run_test (cleanup, background work that outlived its test)
    # count against the suite, so the verdict never disagrees with the log.
    local outside=$(( $(_harness_fail_lines) - ${HARNESS_FAIL_CONSUMED:-0} ))
    if [ "$outside" -gt 0 ]; then
        log_warn "print_summary: ${outside} [FAIL] line(s) were logged outside any test — counted as failed:"
        tail -n "$outside" "$HARNESS_FAIL_FILE" | sed 's/^/    /'
        TESTS_FAILED=$((TESTS_FAILED + outside))
        HARNESS_FAIL_CONSUMED=$(_harness_fail_lines)
    fi
    echo ""
    echo "========================================"
    echo "  PASSED:  ${TESTS_PASSED}"
    echo "  FAILED:  ${TESTS_FAILED}"
    echo "  SKIPPED: ${TESTS_SKIPPED}"
    local warned=$(( $(_run_warning_lines) - ${_RUN_WARN_BASE:-0} ))
    if [ "$warned" -gt 0 ]; then
        echo "  WARNINGS: ${warned}"
        tail -n "$warned" "$RUN_WARNINGS_FILE" | sed 's/^/    warning: /'
    fi
    echo "========================================"

    if [[ "${COLLECT_METRICS:-false}" == "true" ]]; then
        echo "  METRICS: ${METRICS_DIR}"
    fi

    [ "$TESTS_FAILED" -eq 0 ]
}

# ---------------------------------------------------------------------------
# Timestamps
# ---------------------------------------------------------------------------
now_epoch() { date +%s; }
elapsed_since() { echo $(( $(now_epoch) - $1 )); }
