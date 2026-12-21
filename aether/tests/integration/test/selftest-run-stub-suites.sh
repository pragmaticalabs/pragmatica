#!/bin/bash
# selftest-run-stub-suites.sh — pins the leftover rule of run-stub-suites.sh (#4240). Deliberately NOT named test-*.sh: the runner
# would run it as a suite. The runner is pointed at fixture suites through STUB_SUITE_DIR.
#   S1 a suite that exits 0 with a LIVE `sleep` left in its group FAILS, and the output names that process (pid, ppid, state, args)
#   S2 a suite whose only remaining group member is an exited, unreaped child (a zombie) PASSES
# S2 is deterministic: the zombie's parent is a perl process outside the suite's group that does not reap, and the suite waits
# (bounded) until ps shows the child in state Z before it exits; no assertion depends on a race.
set -uo pipefail
SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
PASS=0; FAIL=0
ok()   { echo "  PASS  $1"; PASS=$((PASS + 1)); }
fail() { echo "  FAIL  $1"; FAIL=$((FAIL + 1)); }
WORK=$(mktemp -d)
cleanup() { for p in $(cat "$WORK"/*.holder 2> /dev/null); do kill -KILL "$p" 2> /dev/null; done; rm -rf "$WORK"; }
trap cleanup EXIT
mkdir -p "$WORK/s1" "$WORK/s2"

# S1 fixture: the sleep stays in the suite's group (no job control in a non-interactive shell) and outlives the suite shell.
cat > "$WORK/s1/test-leaves-live-sleep.sh" << 'FIXTURE'
#!/bin/bash
( exec -a "aether-selftest-leftover" sleep 71 ) &  # sleep-ok: fixture process that must outlive the suite
echo "  passed: 1"; echo "  failed: 0"
FIXTURE

# S2 fixture: perl P (own group, so outside the suite's) forks C; C joins the suite's group and exits; P never reaps it.
cat > "$WORK/s2/test-leaves-zombie-only.sh" << 'FIXTURE'
#!/bin/bash
W="$1"
perl -e '
    my ($suite_pgid, $cfile) = @ARGV;
    setpgrp(0, 0);
    my $c = fork();
    if ($c == 0) { setpgrp(0, $suite_pgid); exit 0; }
    open(my $f, ">", $cfile); print $f "$c\n"; close $f;
    sleep 120; exit 0;' "$$" "$W/c.pid" &
echo $! > "$W/p.holder"
for i in $(seq 1 100); do
    c=$(cat "$W/c.pid" 2> /dev/null)
    [ -n "$c" ] && case "$(ps -o stat= -p "$c" 2> /dev/null)" in Z*) break ;; esac
    sleep 0.1  # sleep-ok: bounded wait for the zombie to exist before the suite exits
done
case "$(ps -o stat= -p "${c:-0}" 2> /dev/null)" in Z*) ;; *) echo "fixture: child never became a zombie" >&2; exit 3 ;; esac
echo "  passed: 1"; echo "  failed: 0"
FIXTURE
# the fixture gets its work dir by substitution (the runner passes no arguments)
sed -i.bak "s|^W=\"\$1\"|W=\"$WORK\"|" "$WORK/s2/test-leaves-zombie-only.sh"; rm -f "$WORK/s2/"*.bak

run() { STUB_SUITE_DIR="$1" STUB_SUITE_SETTLE_SECONDS=1 bash "$SCRIPT_DIR/run-stub-suites.sh" 2>&1; }

out=$(run "$WORK/s1"); rc=$?
if [ "$rc" -ne 0 ] && printf '%s\n' "$out" | grep -qE 'pid=[0-9]+ ppid=[0-9]+ state=[^ ]+ args=aether-selftest-leftover 71' \
    && printf '%s\n' "$out" | grep -q 'left live processes'; then
    ok "S1 a live sleep left in the group fails the suite and the output names it (pid, ppid, state, args)"
else fail "S1 rc=$rc out=[$(printf '%s' "$out" | tail -8 | tr '\n' '|' | cut -c1-400)]"; fi

out=$(run "$WORK/s2"); rc=$?
if [ "$rc" -eq 0 ] && printf '%s\n' "$out" | grep -qE 'test-leaves-zombie-only.sh +exit=0 passed=1 failed=0 .* ok$'; then
    ok "S2 a group whose only remaining member is an unreaped zombie passes"
else fail "S2 rc=$rc out=[$(printf '%s' "$out" | tail -8 | tr '\n' '|' | cut -c1-400)]"; fi

echo "  passed: $PASS"; echo "  failed: $FAIL"
[ "$FAIL" -eq 0 ]
