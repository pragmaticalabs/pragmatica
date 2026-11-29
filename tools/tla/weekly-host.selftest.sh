#!/bin/bash
# Selftest of weekly-host.sh (#3659) against a fake ssh: the schedule picks the least-loaded free host, skips a host that runs TLC or is
# unreachable, refuses a second run while one is pending, reports a forced red row as RED with its name, a zero-row run as NOT-GREEN,
# a green run as GREEN, a stalled run as NOT-GREEN, and a week with no usable host as NOT-GREEN. The hosts come from a registry file (BB_TEMPER_HOSTS,
# #3887): unreachable hosts => no-free-host, a missing/empty registry => no-host-config, a registry host is reached with its own address, key, jump and
# known_hosts. Fixtures are keyed by the registry ADDRESS (cloudbb-N = 192.0.2.N), so a built-in name list finds nothing. Usage: tools/tla/weekly-host.selftest.sh
set -uo pipefail
here=$(cd "$(dirname "$0")" && pwd)
t=$(mktemp -d); trap 'rm -rf "$t"' EXIT
fix=$t/fix; mkdir -p "$fix" "$t/bin"
cat > "$t/bin/ssh" <<'SH'
#!/bin/bash
# fake ssh: args are `-i key -o k=v ... <user@addr> <command>`; every answer comes from $FIX/<addr>.* (addr without the user@)
opts=
while [[ $1 == -o || $1 == -i ]]; do opts="$opts $1 $2"; shift 2; done
h=${1#*@}; c=$2
echo "$opts $1 :: $c" >> "$FIX/argv.log"
[[ $opts == *ProxyCommand* || ! -f $FIX/$h.nodirect ]] || exit 255   # a host only reachable through its jump
case $c in
  true) [[ -f $FIX/$h.probe ]] || exit 255 ;;
  *loadavg*) [[ -f $FIX/$h.probe ]] && cat "$FIX/$h.probe" || exit 255 ;;
  *bb-checkout*) [[ -f $FIX/$h.probe ]] || exit 255; echo "$c" > "$FIX/launched.$h"; echo "$opts" > "$FIX/launched.opts.$h" ;;
  *weekly.done*) [[ -f $FIX/$h.done ]] && cat "$FIX/$h.done" || exit 1 ;;
  *weekly.log*) cat "$FIX/$h.log" ;;
  *weekly-results.tsv*) cat "$FIX/$h.results" ;;
  *rm\ -rf*) echo "$c" > "$FIX/removed.$h" ;;
  *) echo "fake ssh: unexpected command: $c" >&2; exit 99 ;;
esac
SH
chmod +x "$t/bin/ssh"
export BB_TEMPER_HOSTS=$t/hosts FIX=$fix TLA_WEEKLY_SSH=$t/bin/ssh TLA_WEEKLY_DIR=$t/state TLA_WEEKLY_SHA=0123456789abcdef0123456789abcdef01234567 TLA_WEEKLY_NOW=1800000000
fail=0
check() { if [[ $2 == "$3" ]]; then echo "ok   $1"; else echo "FAIL $1: expected '$3' got '$2'"; fail=1; fi; }
last() { tail -1 "$t/state/verdict.tsv" | cut -f"$1"; }
ip() { echo "192.0.2.${1##*-}"; }   # cloudbb-N -> its registry address
probe() { printf '%s\n16\n%s\n' "$2" "$3" > "$fix/$(ip "$1").probe"; }
# registry <name>...: a registry of auto hosts cloudbb-N (address aether@192.0.2.N, direct), plus the key line
registry() { { echo "key $t/key"; for n in "$@"; do echo "host $n aether@$(ip "$n") - - auto"; done; } > "$t/hosts"; }
registry cloudbb-5 cloudbb-6 cloudbb-7 cloudbb-8
HDR=$'commit\tdirty\tdate\tprofile\tmodule\tvariant\texpect\tactual\tviolated\tdistinct\ttlc\tverdict\tconstants'
res() { printf '%s\n' "$HDR"; while (( $# )); do printf 'c\tclean\td\tfull\t%s\t%s\tpass\tpass\t\t1\tt\t%s\tK=1\n' "$1" "$2" "$3"; shift 3; done; }
reset() { rm -rf "$t/state" "$fix"/*; }

# 1 the schedule fires: cloudbb-7 is the lowest load but already runs TLC, cloudbb-8 is unreachable (no probe file): cloudbb-6 wins
reset; probe cloudbb-5 3.2 free; probe cloudbb-6 0.8 free; probe cloudbb-7 0.0 busy
printf '0.0\n16\nfree\n' > "$fix/192.0.2.99.probe"; echo 'host labonly aether@192.0.2.99 - - explicit' >> "$t/hosts"   # a free, idle explicit host: never auto-picked
bash "$here/weekly-host.sh" start >/dev/null
check "start picks the least-loaded FREE host" "$(sed -n 's/^host=//p' "$t/state/run.json")" cloudbb-6
check "start launched run-host.sh full detached on it" "$(grep -c 'run-host.sh full' "$fix/launched.192.0.2.6")" 1
check "start detaches the run: setsid -f" "$(grep -c 'setsid -f bash -c' "$fix/launched.192.0.2.6")" 1
check "start detaches the run: stdin from /dev/null" "$(grep -c '</dev/null' "$fix/launched.192.0.2.6")" 1
check "start never touched the busy host" "$([[ -e $fix/launched.192.0.2.7 ]] && echo touched || echo untouched)" untouched
check "start never touched the explicit host" "$([[ -e $fix/launched.192.0.2.99 ]] && echo touched || echo untouched)" untouched
check "start never touched the unreachable host" "$([[ -e $fix/launched.192.0.2.8 ]] && echo touched || echo untouched)" untouched
bash "$here/weekly-host.sh" start | grep -q 'pending' ; check "a second start while one is pending is refused" "$?" 0
check "pending run writes no verdict" "$([[ -e $t/state/verdict.tsv ]] && echo some || echo none)" none
bash "$here/weekly-host.sh" collect >/dev/null
check "collect before the done marker writes no verdict" "$([[ -e $t/state/verdict.tsv ]] && echo some || echo none)" none

# 2 a forced red row is RED and named
printf '1\n' > "$fix/192.0.2.6.done"
printf 'run-host: profile=full rows=2 green=1 red=1 not-started=0 wall=9s RED\n' > "$fix/192.0.2.6.log"
res Fsm2Leader code_goals OK RabiaAdopt rjT_resync_savefail RED > "$fix/192.0.2.6.results"
bash "$here/weekly-host.sh" collect >/dev/null
check "forced red row: status" "$(last 5)" RED
check "forced red row: named" "$(last 7)" RabiaAdopt/rjT_resync_savefail
check "collect removed the remote checkout" "$([[ -e $fix/removed.192.0.2.6 ]] && echo removed || echo kept)" removed
check "collect cleared the pending run" "$([[ -e $t/state/run.json ]] && echo pending || echo clear)" clear

# 3 a zero-row run (run-host exits 0, "nothing to run") is NOT-GREEN
reset; probe cloudbb-5 0.5 free; bash "$here/weekly-host.sh" start >/dev/null
printf '0\n' > "$fix/192.0.2.5.done"; printf "run-host: profile=full: no row over the hosted limit matches '.*' / '.*'; nothing to run\n" > "$fix/192.0.2.5.log"; : > "$fix/192.0.2.5.results"
bash "$here/weekly-host.sh" collect >/dev/null
check "zero rows: status" "$(last 5)" NOT-GREEN
check "zero rows: reason" "$(last 8)" zero-rows

# 4 a green run is GREEN
reset; probe cloudbb-5 0.5 free; bash "$here/weekly-host.sh" start >/dev/null
printf '0\n' > "$fix/192.0.2.5.done"; printf 'run-host: profile=full rows=1 green=1 red=0 not-started=0 wall=9s GREEN\n' > "$fix/192.0.2.5.log"
res Fsm2Leader code_goals OK > "$fix/192.0.2.5.results"; bash "$here/weekly-host.sh" collect >/dev/null
check "green run: status" "$(last 5)" GREEN
check "green run: rows" "$(last 6)" 1

# 5 a run that never finishes is NOT-GREEN stalled
reset; probe cloudbb-5 0.5 free; bash "$here/weekly-host.sh" start >/dev/null
TLA_WEEKLY_NOW=1800200000 bash "$here/weekly-host.sh" collect >/dev/null
check "stalled run: status/reason" "$(last 5)/$(last 8)" NOT-GREEN/stalled
check "stalled run clears the pending marker" "$([[ -e $t/state/run.json ]] && echo pending || echo clear)" clear

# 6 no usable host: NOT-GREEN, not silence
reset; probe cloudbb-5 0.5 busy; bash "$here/weekly-host.sh" start >/dev/null
check "no free host: status/reason" "$(last 5)/$(last 8)" NOT-GREEN/no-free-host
check "no free host: no pending run" "$([[ -e $t/state/run.json ]] && echo pending || echo clear)" clear

# 6b (a) a registry of unreachable hosts only: NOT-GREEN no-free-host (the enforcer of #3887: the failure is the registry's hosts, not a missing list)
reset; registry cloudbb-9 cloudbb-10; bash "$here/weekly-host.sh" start >/dev/null
check "registry of unreachable hosts: status/reason" "$(last 5)/$(last 8)" NOT-GREEN/no-free-host
check "registry of unreachable hosts: no pending run" "$([[ -e $t/state/run.json ]] && echo pending || echo clear)" clear

# 6c (b) a missing registry: NOT-GREEN no-host-config, never a fallback list. Fixtures exist under BOTH the old built-in names and the
# addresses, so a restored built-in list would find a free host and start a run (the mutation of this row).
reset; registry cloudbb-5 cloudbb-6; for n in cloudbb-5 cloudbb-6 cloudbb-7 cloudbb-8; do probe "$n" 0.5 free; printf '0.5\n16\nfree\n' > "$fix/$n.probe"; done
BB_TEMPER_HOSTS=$t/no-such-registry bash "$here/weekly-host.sh" start >/dev/null 2>&1
check "missing registry: status/reason" "$(last 5)/$(last 8)" NOT-GREEN/no-host-config
check "missing registry: no run started" "$([[ -e $t/state/run.json ]] && echo pending || echo clear)" clear
# an empty, a key-only and a malformed registry are the same verdict
bn=0
for body in '' '# nothing' "key $t/key" "key $t/key
host a aether@192.0.2.5 - - explicit" "key $t/key
host a aether@192.0.2.5 -"; do
  bn=$((bn + 1)); rm -rf "$t/state"; printf '%s\n' "$body" > "$t/bad"
  BB_TEMPER_HOSTS=$t/bad bash "$here/weekly-host.sh" start >/dev/null 2>&1
  check "unusable registry #$bn (empty|comment|key only|no auto host|malformed line): status/reason/pending" "$(last 5)/$(last 8)/$([[ -e $t/state/run.json ]] && echo pending || echo clear)" NOT-GREEN/no-host-config/clear
done

# 6d (c) one free fake host: the run starts there, reached with its registry address and key
reset; printf 'key %s\nhost solo aether@192.0.2.77 - - auto\n' "$t/key" > "$t/hosts"; printf '0.2\n16\nfree\n' > "$fix/192.0.2.77.probe"
bash "$here/weekly-host.sh" start >/dev/null
check "one free registry host: picked by registry name" "$(sed -n 's/^host=//p' "$t/state/run.json")" solo
check "one free registry host: launched at its registry address" "$(grep -c 'aether@192.0.2.77 :: .*run-host.sh full' "$fix/argv.log")" 1
check "one free registry host: reached with the registry key" "$(grep -c -- "-i $t/key " "$fix/argv.log")" "$(wc -l < "$fix/argv.log" | tr -d ' ')"

# 6e a jumped host (only reachable through its jump): its known_hosts is pinned and the ProxyCommand names the jump host
reset; printf 'key %s\nhost jumped aether@192.0.2.88 aether@192.0.2.1 %s auto\n' "$t/key" "$t/kh" > "$t/hosts"
printf '0.2\n16\nfree\n' > "$fix/192.0.2.88.probe"; : > "$fix/192.0.2.88.nodirect"
bash "$here/weekly-host.sh" start >/dev/null
check "jumped host: run started" "$(sed -n 's/^host=//p' "$t/state/run.json")" jumped
launch_opts=$(cat "$fix/launched.opts.192.0.2.88" 2>/dev/null)
check "jumped host: launch goes through the jump" "$([[ $launch_opts == *'-W %h:%p aether@192.0.2.1'* ]] && echo proxy || echo direct)" proxy
check "jumped host: known_hosts pinned and strict" "$([[ $launch_opts == *"UserKnownHostsFile=\"$t/kh\""* && $launch_opts == *StrictHostKeyChecking=yes* ]] && echo pinned || echo loose)" pinned

# 6f TLA_WEEKLY_HOSTS restricts and orders the registry hosts; a name the registry lacks is no host
reset; registry cloudbb-5 cloudbb-6; probe cloudbb-5 3.2 free; probe cloudbb-6 0.8 free
TLA_WEEKLY_HOSTS="cloudbb-5" bash "$here/weekly-host.sh" start >/dev/null
check "override restricts to the named registry host" "$(sed -n 's/^host=//p' "$t/state/run.json")" cloudbb-5
reset; registry cloudbb-5; probe cloudbb-5 0.5 free; printf '0.1\n16\nfree\n' > "$fix/not-in-registry.probe"
TLA_WEEKLY_HOSTS="not-in-registry" bash "$here/weekly-host.sh" start >/dev/null
check "override names no registry host: status/reason" "$(last 5)/$(last 8)" NOT-GREEN/no-host-config

# 7 install / uninstall into a scratch LaunchAgents dir with a fake launchctl (install-weekly.sh)
cat > "$t/bin/launchctl" <<'SH'
#!/bin/bash
echo "$*" >> "$FIX/launchctl.log"
SH
chmod +x "$t/bin/launchctl"; reset
inst() { LAUNCHCTL=$t/bin/launchctl LAUNCH_DIR=$t/la TLA_WEEKLY_DIR=$t/wstate bash "$here/install-weekly.sh" "$@"; }
inst >/dev/null
check "install writes both plists" "$(ls "$t/la" | wc -l | tr -d ' ')" 2
check "install bootstraps both agents" "$(grep -c '^bootstrap' "$fix/launchctl.log")" 2
inst >/dev/null; : > "$fix/launchctl.log"; inst --uninstall --dry-run >/dev/null
check "uninstall --dry-run removes nothing" "$(ls "$t/la" | wc -l | tr -d ' ')" 2
check "uninstall --dry-run boots nothing out" "$(grep -c "^bootout" "$fix/launchctl.log")" 0
: > "$fix/launchctl.log"; inst --uninstall >/dev/null
check "uninstall removes both plists" "$(ls "$t/la" | wc -l | tr -d ' ')" 0
check "uninstall boots both agents out" "$(grep -c '^bootout' "$fix/launchctl.log")" 2
check "uninstall keeps the state dir" "$([[ -f $t/wstate/installed ]] && echo kept || echo lost)" kept
inst --uninstall >/dev/null; check "uninstall is idempotent" "$?" 0
exit $fail
