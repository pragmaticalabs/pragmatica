#!/usr/bin/env bash
# #4526: a background process signalled right after the fork must not run the caller's EXIT cleanup.
# The window is a few microseconds wide, so E1 signals many processes after a varying short spin.
set -u
HERE=$(cd "$(dirname "$0")" && pwd)
WORK=$(mktemp -d); trap 'rm -rf "$WORK"' EXIT
PASS=0; FAIL=0
unset AETHER_SSH_USER HCLOUD_TOKEN; export TARGET_HOST=localhost
ok() { echo "  PASS  $1"; PASS=$((PASS + 1)); }
fail() { echo "  FAIL  $1"; FAIL=$((FAIL + 1)); }

# run_case <name> <script> [status]: a fresh shell with the library; "foreign" gets a line per cleanup run by another process.
run_case() {
    : > "$WORK/foreign"; : > "$WORK/own"
    WORK="$WORK" LIB="$HERE/../lib/common.sh" bash -c '
        source "$LIB" > /dev/null 2>&1; set +e +u
        cleanup() { local rc=$?; if [ "$BASHPID" = "$$" ]; then echo "$rc" >> "$WORK/own"; else echo x >> "$WORK/foreign"; fi; }
        pred() { command sleep 0.05; }  # sleep-ok: fixture: keeps the signalled process alive
        # elsewhere: run the installed EXIT trap in another process, as a child caught in the window does.
        elsewhere() { eval "set -- $(trap -p EXIT)"; ( eval "$3" ); }
        hit() { local i j; for i in $(seq 1500); do proc_start pred > /dev/null 2>&1
                for ((j = 0; j < i % 200; j++)); do :; done
                kill -TERM "$PROC_LAST" 2> /dev/null || true; wait "$PROC_LAST" 2> /dev/null || true; proc_untrack "$PROC_LAST"; done; }
        '"$2"
    rc=$?
    local foreign own want="${3:-7}"
    foreign=$(wc -l < "$WORK/foreign" | tr -d ' '); own=$(tr '\n' ' ' < "$WORK/own")
    if [ "$foreign" -eq 0 ] && [ "$own" = "$want " ] && [ "$rc" -eq "$want" ]; then ok "$1"
    else fail "$1: cleanup ran $foreign times in a background process; own runs (status) '$own', rc=$rc"; fi
}

run_case "E1 trap set before the first process: only the owner runs it, once, with the exit status" 'trap cleanup EXIT; hit; exit 7'
run_case "E2 a trap set after the registry's own is wrapped at the next fork" 'proc_start true; wait; trap cleanup EXIT; proc_start true; wait; elsewhere; exit 7'
run_case "E3 under errexit the cleanup still sees the failing status" 'set -e; trap cleanup EXIT; proc_start true; wait; elsewhere; false' 1

# The first call under a zero deadline gets a full second, also when it starts just before SECONDS ticks.
WORK="$WORK" LIB="$HERE/../lib/common.sh" bash -c '
    source "$LIB" > /dev/null 2>&1; set +e +u
    slow() { command sleep 0.6; }  # sleep-ok: fixture: the call that must outlast the next tick of SECONDS
    t=$SECONDS; while [ "$SECONDS" = "$t" ]; do :; done
    command sleep 0.8  # sleep-ok: places the call 0.2 s before the next tick of SECONDS
    TIMEOUT_SCALE=0 poll_until 5 slow'
rc=$?
if [ "$rc" -eq 0 ]; then ok "E4 a 0.6 s first call under a zero deadline is not cut"; else fail "E4 rc=$rc"; fi

echo "  passed: $PASS"; echo "  failed: $FAIL"
[ "$FAIL" -eq 0 ]
