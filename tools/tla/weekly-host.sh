#!/bin/bash
# The weekly host-only TLC run (#3659): starts `run-host.sh full` on a build host and turns what it leaves into a verdict line.
# Usage: tools/tla/weekly-host.sh start|collect      (from anywhere; run by launchd on the Mac, see install-weekly.sh)
# Why the Mac: the build hosts cannot ssh each other (no name resolution, no keys), so only the Mac can pick the least-loaded one.
#   start    Sunday 02:00 CET. Refuses while a run is pending. Probes the registry's auto hosts (one ssh each: load, cores, a live TLC run), skips
#            a host that is unreachable or already runs TLC (`pgrep -u aether -f tla2tools`: one TLC run per host, never beside a
#            lane's), picks the lowest load per core, checks out the rc6 head on it (bb-checkout) and launches run-host.sh full
#            detached there. Writes run.json. No usable host => a NOT-GREEN verdict row (reason no-free-host), never silence.
#            HOSTS: the one host registry bb-co and bb-temper read (BB_TEMPER_HOSTS, default ~/.config/bb-temper/hosts; format ops/bb/hosts.example:
#            `key <path>`, `host <name> <user@addr> <jump|-> <known_hosts|-> <auto|explicit>`). Candidates are the `auto` hosts, in file order; each is
#            reached with the registry's key, address, jump host and pinned known_hosts (a jumped host: direct first, then through the jump, as bb-co).
#            A missing, unreadable, malformed or empty registry (or no auto host) is a NOT-GREEN row, reason no-host-config: there is no built-in list (#3887).
#   collect  every 10 min; a no-op unless a run is pending. When the run's weekly.done marker exists it pulls log + results,
#            derives the verdict with weekly-verdict.py (zero rows is never GREEN), appends ONE row to verdict.tsv and removes
#            the remote checkout. A run without a marker after TLA_WEEKLY_STALL_SECS (default 172800 = 48 h: the five rows' caps sum to 129600 s, plus up to 3600 s of memory wait each: 147600 s) becomes NOT-GREEN reason=stalled.
# This script writes no tracker, no event: the router reads verdict.tsv (sweep-state/tlc_weekly.py): TLC-RED / TLC-NOT-GREEN, and
# TLC-MISSING when no verdict row is newer than 8 days. The scheduler is not the thing that notices it did not run.
# State dir (TLA_WEEKLY_DIR, default ~/IdeaProjects/oss/internal/sweep-state/tlc-weekly): run.json, verdict.tsv, runs/<id>/{log,results}.
# verdict.tsv columns: date  epoch  sha  host  status  rows  red-rows  reason     (status GREEN | RED | NOT-GREEN)
# Test knobs: TLA_WEEKLY_SSH (the ssh command; the selftest puts a fake), TLA_WEEKLY_HOSTS (names: restricts and orders the registry hosts to
# probe, an override over the registry, never a host list of its own; a name the registry lacks is skipped), TLA_WEEKLY_SHA (skip git ls-remote),
# TLA_WEEKLY_NOW (epoch). The remote protocol is ssh commands only (no scp), so one fake answers all of it.
set -uo pipefail
here=$(cd "$(dirname "$0")" && pwd)
dir=${TLA_WEEKLY_DIR:-$HOME/IdeaProjects/oss/internal/sweep-state/tlc-weekly}
ssh_cmd=${TLA_WEEKLY_SSH:-ssh}
only=${TLA_WEEKLY_HOSTS:-}
hosts_file=${BB_TEMPER_HOSTS:-$HOME/.config/bb-temper/hosts}
stall=${TLA_WEEKLY_STALL_SECS:-172800}
repo_url=${TLA_WEEKLY_REPO:-https://github.com/pragmaticalabs/pragmatica.git}
now() { echo "${TLA_WEEKLY_NOW:-$(date +%s)}"; }
iso() { date -u -r "$1" +%FT%TZ 2>/dev/null || date -u -d "@$1" +%FT%TZ; }
runjson=$dir/run.json
get() { sed -n "s/^$1=//p" "$runjson" | head -1; }

# ---- the host registry (same file and format as bb-co / bb-temper; their load_hosts is the model) -------------------------------------------
# load_registry sets KEY and the parallel arrays H_NAME H_ADDR H_JUMP H_KNOWN H_PATH (auto hosts only, file order). Returns 1 with a reason on
# stderr for a missing/unreadable file, a malformed line, no key, or no auto host. bash 3.2 compatible (no empty-array expansion, no assoc arrays).
home_path() { case $1 in '~/'*) printf '%s\n' "$HOME/${1#'~/'}" ;; *) printf '%s\n' "$1" ;; esac; }
reg_loaded=
load_registry() {
  [[ -n $reg_loaded ]] && return 0
  local n=0 line f re='^[a-z_][a-z0-9_-]{0,31}@[A-Za-z0-9.:-]+$'
  KEY=; H_NAME=(); H_ADDR=(); H_JUMP=(); H_KNOWN=(); H_PATH=()
  [[ -r $hosts_file ]] || { echo "weekly-host: no host config at $hosts_file" >&2; return 1; }
  while IFS= read -r line || [[ -n $line ]]; do
    n=$((n + 1)); line=${line%$'\r'}; line=${line%%#*}
    read -r -a f <<< "$line"
    [[ ${#f[@]} -gt 0 ]] || continue
    case ${f[0]}:${#f[@]} in
      key:2) KEY=$(home_path "${f[1]}") ;;
      host:6)
        [[ ${f[2]} =~ $re ]] && { [[ ${f[3]} == - ]] || [[ ${f[3]} =~ $re ]]; } || { echo "weekly-host: $hosts_file line $n: bad address or jump" >&2; return 1; }
        case ${f[5]} in
          auto) H_NAME+=("${f[1]}"); H_ADDR+=("${f[2]}"); H_JUMP+=("${f[3]}"); H_KNOWN+=("$(home_path "${f[4]}")"); H_PATH+=("") ;;
          explicit) ;;
          *) echo "weekly-host: $hosts_file line $n: pick must be auto or explicit" >&2; return 1 ;;
        esac ;;
      *) echo "weekly-host: $hosts_file line $n: expected a key or host line" >&2; return 1 ;;
    esac
  done < "$hosts_file"
  [[ -n $KEY ]] || { echo "weekly-host: $hosts_file has no 'key <path>' line" >&2; return 1; }
  [[ ${#H_NAME[@]} -gt 0 ]] || { echo "weekly-host: $hosts_file has no host with pick auto" >&2; return 1; }
  reg_loaded=1
}
host_index() { local i=0; while [[ $i -lt ${#H_NAME[@]} ]]; do [[ ${H_NAME[i]} == "$1" ]] && { echo "$i"; return 0; }; i=$((i + 1)); done; return 1; }
# path_opts <i> direct|jump: SSHO for registry host i, as bb-co's apply_path (pinned known_hosts + strict checking on a jumped host)
path_opts() {
  SSHO=(-i "$KEY" -o BatchMode=yes -o ConnectTimeout=10)
  [[ ${H_JUMP[$1]} != - ]] || return 0
  SSHO+=(-o "UserKnownHostsFile=\"${H_KNOWN[$1]}\"" -o StrictHostKeyChecking=yes)
  [[ $2 != jump ]] || SSHO+=(-o "ProxyCommand=ssh -i \"$KEY\" -o BatchMode=yes -o ControlMaster=no -o ControlPath=none -o ConnectTimeout=15 -W %h:%p ${H_JUMP[$1]}")
}
# resolve_host <name>: sets SSHO and TARGET for a registry host; a jumped host's path is chosen once per process by a no-op `true`
# (direct 5 s, then the jump), like bb-co. Returns 1 for a name the registry lacks (or no registry), 2 when a jumped host answers on neither path.
resolve_host() {
  local i p
  load_registry 2>/dev/null || return 1
  i=$(host_index "$1") || return 1
  TARGET=${H_ADDR[i]}
  if [[ ${H_JUMP[i]} == - ]]; then path_opts "$i" direct; return 0; fi
  if [[ -z ${H_PATH[i]} ]]; then
    for p in direct jump; do
      path_opts "$i" "$p"
      if "$ssh_cmd" "${SSHO[@]}" -o ConnectTimeout=5 "$TARGET" true >/dev/null 2>&1; then H_PATH[i]=$p; break; fi
    done
    [[ -n ${H_PATH[i]} ]] || return 2
  fi
  path_opts "$i" "${H_PATH[i]}"
}
# rssh <host name> <remote command>: 255 (ssh's own unreachable) when the host cannot be resolved or reached
rssh() { local h=$1; shift; resolve_host "$h" || return 255; "$ssh_cmd" "${SSHO[@]}" "$TARGET" "$@"; }
# verdict_row <sha> <host> <status> <rows> <red-rows> <reason>
verdict_row() { local t; t=$(now); printf '%s\t%s\t%s\t%s\t%s\t%s\t%s\t%s\n' "$(iso "$t")" "$t" "$1" "$2" "$3" "$4" "$5" "$6" >> "$dir/verdict.tsv"; }
mkdir -p "$dir/runs"

# probe <host>: prints "<load per core> <free|busy>" or nothing when unreachable
probe() {
  local out load cores busy
  out=$(rssh "$1" 'cut -d" " -f1 /proc/loadavg; nproc; if pgrep -u aether -f "[t]la2tools" >/dev/null; then echo busy; else echo free; fi') || return 0
  load=$(sed -n 1p <<<"$out"); cores=$(sed -n 2p <<<"$out"); busy=$(sed -n 3p <<<"$out")
  [[ $load =~ ^[0-9.]+$ && $cores =~ ^[0-9]+$ && $busy =~ ^(free|busy)$ ]] || return 0
  awk -v l="$load" -v c="$cores" -v b="$busy" 'BEGIN { printf "%.4f %s\n", l / c, b }'
}

start() {
  [[ -f $runjson ]] && { echo "weekly-host: a run is pending ($(get host) $(get id)); not starting a second one"; return 0; }
  local sha=${TLA_WEEKLY_SHA:-} best= bestload= h p
  [[ -n $sha ]] || sha=$(git ls-remote "$repo_url" refs/heads/release-1.0.0-rc6 | cut -f1)
  [[ $sha =~ ^[0-9a-f]{40}$ ]] || { verdict_row "-" "-" NOT-GREEN 0 "" no-sha; echo "weekly-host: cannot resolve the rc6 head"; return 1; }
  load_registry || { verdict_row "$sha" "-" NOT-GREEN 0 "" no-host-config; echo "weekly-host: no usable host registry; NOT-GREEN row written"; return 1; }
  local cands=
  if [[ -z $only ]]; then cands=${H_NAME[*]}; else
    for h in $only; do
      if host_index "$h" >/dev/null; then cands="$cands $h"; else echo "weekly-host: $h is not an auto host in $hosts_file, skipped"; fi
    done
  fi
  [[ -n $cands ]] || { verdict_row "$sha" "-" NOT-GREEN 0 "" no-host-config; echo "weekly-host: no candidate host in $hosts_file; NOT-GREEN row written"; return 1; }
  for h in $cands; do
    resolve_host "$h" || { echo "weekly-host: $h unreachable, skipped"; continue; }   # in this shell, so a jumped host's path is chosen once
    p=$(probe "$h")
    [[ -n $p ]] || { echo "weekly-host: $h unreachable, skipped"; continue; }
    [[ ${p#* } == free ]] || { echo "weekly-host: $h runs TLC already, skipped"; continue; }
    if [[ -z $best ]] || awk -v a="${p% *}" -v b="$bestload" 'BEGIN { exit !(a < b) }'; then best=$h; bestload=${p% *}; fi
  done
  [[ -n $best ]] || { verdict_row "$sha" "-" NOT-GREEN 0 "" no-free-host; echo "weekly-host: no free host; NOT-GREEN row written"; return 1; }
  local id co; id=tlcw-$(date -u +%Y%m%d%H%M); co=work/co/$id
  if ! rssh "$best" "BB_OWNER=tlcw ~/tools/bb-checkout $id $sha >/dev/null 2>&1 && cd ~/$co && setsid -f bash -c 'TLA_JAR=\$HOME/tools/tla/tla2tools.jar TLA_RESULTS=\$PWD/weekly-results.tsv TLA_OUT=\$PWD/target/tla bash tools/tla/run-host.sh full > weekly.log 2>&1; echo \$? > weekly.done' </dev/null >/dev/null 2>&1"; then
    verdict_row "$sha" "$best" NOT-GREEN 0 "" launch-failed; echo "weekly-host: launching on $best failed; NOT-GREEN row written"; return 1
  fi
  printf 'id=%s\nhost=%s\nsha=%s\nco=%s\nstarted=%s\n' "$id" "$best" "$sha" "$co" "$(now)" > "$runjson"
  echo "weekly-host: started $id on $best (load/core $bestload) at ${sha:0:10}"
}

collect() {
  [[ -f $runjson ]] || return 0
  local id host sha co started rc out
  id=$(get id); host=$(get host); sha=$(get sha); co=$(get co); started=$(get started)
  if rc=$(rssh "$host" "cat ~/$co/weekly.done" 2>/dev/null) && [[ $rc =~ ^[0-9]+$ ]]; then
    mkdir -p "$dir/runs/$id"
    rssh "$host" "cat ~/$co/weekly.log" > "$dir/runs/$id/log" 2>/dev/null
    rssh "$host" "cat ~/$co/weekly-results.tsv" > "$dir/runs/$id/results" 2>/dev/null
    out=$(python3 "$here/weekly-verdict.py" "$dir/runs/$id/log" "$dir/runs/$id/results")
    status=$(cut -f1 <<<"$out"); rows=$(cut -f2 <<<"$out"); red=$(cut -f3 <<<"$out"); why=$(cut -f4 <<<"$out")   # cut, not read: read collapses the empty red field
    verdict_row "$sha" "$host" "$status" "${rows:-0}" "$red" "$why"
    rssh "$host" "rm -rf ~/$co" >/dev/null 2>&1 || true
    rm -f "$runjson"; echo "weekly-host: $id on $host: $status rows=$rows $red"
  elif (( $(now) - started > stall )); then
    verdict_row "$sha" "$host" NOT-GREEN 0 "" stalled; rm -f "$runjson"; echo "weekly-host: $id on $host: no result after ${stall}s; NOT-GREEN stalled (checkout left on the host)"
  fi
}

case "${1:-}" in
  start) start ;;
  collect) collect ;;
  *) sed -n '2,3p' "$0" >&2; exit 2 ;;
esac
