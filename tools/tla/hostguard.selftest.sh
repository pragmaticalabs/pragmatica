#!/usr/bin/env bash
# Host guard of check.sh: TLC launches only with GITHUB_ACTIONS=true or the root-owned marker /etc/pragmatica-tla-host.
# Never launches TLC: java is a stub that records its launch (a launch is a failure) and every case that passes the guard
# is stopped by a missing module in extract.py or ends at the stub. Usage: tools/tla/hostguard.selftest.sh
set -uo pipefail
here=$(cd "$(dirname "$0")" && pwd)
work=$(mktemp -d); trap 'rm -rf "$work"' EXIT
fail=0
want() { if [[ $2 == "$3" ]]; then echo "PASS $1 ($3)"; else echo "FAIL $1: want '$2', got '$3'"; fail=1; fi; }
mkdir -p "$work/stub" "$work/src"
printf '#!/usr/bin/env bash\necho launched >> "$STUB_LAUNCHES"\nexit 0\n' > "$work/stub/java"; chmod +x "$work/stub/java"
# guard <script> <name> <expected rc> <env assignments...>; sets $out
guard() { local script=$1 name=$2 rcwant=$3; shift 3; rm -f "$work/launches"
  out=$(cd "$work" && env -u GITHUB_ACTIONS -u TLA_HOST PATH="$work/stub:$PATH" STUB_LAUNCHES="$work/launches" TLA_OUT="$work/o" "$@" bash "$script" Fix ok src 2>&1); rc=$?
  [[ $rcwant == - ]] || want "$name-exit" "$rcwant" "$rc"; }
launches() { [[ -e $work/launches ]] && echo yes || echo no; }
marker=/etc/pragmatica-tla-host
if [[ -e $marker ]]; then echo "NOTE: $marker exists on this host: refusal cases cannot be exercised here (use a host without it)"; fi
if [[ ! -e $marker ]]; then
  guard "$here/check.sh" guard-no-env-refused 2
  want guard-no-env-says-refused 1 "$(grep -c '^check: REFUSED to launch TLC on host .* TLC runs only on the TLA host' <<<"$out")"
  want guard-no-env-names-host 1 "$(grep -c "host $(uname -n):" <<<"$out")"
  guard "$here/check.sh" guard-actions-false-refused 2 GITHUB_ACTIONS=false
  guard "$here/check.sh" guard-actions-empty-refused 2 GITHUB_ACTIONS=
  guard "$here/check.sh" guard-actions-1-refused 2 GITHUB_ACTIONS=1
  guard "$here/check.sh" guard-tla-host-1-refused 2 TLA_HOST=1
  guard "$here/check.sh" guard-tla-host-list-refused 2 TLA_HOST=list
  guard "$here/check.sh" guard-invented-marker-env-refused 2 TLA_HOST_MARKER=/tmp TLA_MARKER=/tmp
  want guard-refusals-never-launched no "$(launches)"
fi
# positive controls: the guard lets the run through (it then stops in extract.py: the fixture has no module), no REFUSED line
guard "$here/check.sh" guard-actions-true-passes-the-guard - GITHUB_ACTIONS=true
want guard-actions-true-not-refused 0 "$(grep -c REFUSED <<<"$out")"
# marker branch: a copy of check.sh whose marker path is a file we own
touch "$work/marker"; sed -e "s|^tla_marker=.*|tla_marker=$work/marker|" -e "s|^here=.*|here=$here|" "$here/check.sh" > "$work/check-marker.sh"
want marker-copy-differs-only-in-the-marker-and-here-lines 2 "$(diff "$here/check.sh" "$work/check-marker.sh" | grep -c '^>')"
guard "$work/check-marker.sh" guard-marker-present-passes-the-guard -
want guard-marker-present-not-refused 0 "$(grep -c REFUSED <<<"$out")"
rm "$work/marker"
guard "$work/check-marker.sh" guard-marker-absent-refused 2
want guard-marker-absent-says-refused 1 "$(grep -c REFUSED <<<"$out")"
want guard-no-java-ever-launched no "$(launches)"
[[ $fail == 0 ]] && echo "hostguard self-test: all PASS" || { echo "hostguard self-test: FAIL"; exit 1; }
