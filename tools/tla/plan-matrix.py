#!/usr/bin/env python3
"""Plan the shards of a TLA+ models run: one job per (model, profile), so the wall time of a run is the slowest model's.

Usage: plan-matrix.py --event EVENT --profile PROFILE --modules REGEX [--models models.tsv]
Prints the GitHub matrix as one JSON line: {"include": [{"module", "root", "profile", "job_minutes", "tlc_timeout",
"skipped_host"}]}. tlc_timeout is the per-config cap of the small and sim profiles; for full and heavy it is "" because every row
runs under its own budget from budgets.tsv (run.sh reads it; an empty TLC_TIMEOUT is no override). skipped_host lists, by name,
the rows of a full or heavy shard whose budget does not fit a GitHub-hosted runner (budgets.tsv `@hosted`): run.sh does not run
them there and records SKIPPED-HOST, and tools/tla/run-host.sh runs them on a build host. They are also printed to stderr, one
line each, so the plan step's log names every one; they are never passes.

What runs, by event (the profile argument is the workflow_dispatch input; push and schedule carry none):
  push                 profile small, every model matching the regex.
  schedule             profile small for every model, plus profile heavy for every model that has a row marked `heavy` in
                       models.tsv (the rows the small profile skips by name; they run here and on demand only).
  workflow_dispatch    the chosen profile for every model matching the regex; heavy only for models with a heavy row.
Exit 2: an unusable invocation, an unknown event or profile, or no shard to run (a regex that matches no model is an error,
never an empty green run).
"""
import argparse
import json
import os
import re
import sys

PROFILES = ('small', 'full', 'sim', 'heavy')
# per job (minutes) and per config (TLC_TIMEOUT, seconds). Small is bounded by the slowest model's rows in sequence:
# measured on cloudbb-5, Fsm2Leader 94 min without its heavy row.
BUDGET = {'small': (150, 1200), 'sim': (60, 300), 'full': (350, 18000), 'heavy': (350, 18000)}


def read_models(path):
    models = {}   # module -> [root, has_heavy]
    with open(path) as f:
        for line in f:
            if not line.strip() or line.lstrip().startswith('#'):
                continue
            c = line.rstrip('\n').split('\t')
            if len(c) < 7:
                raise ValueError(f'{path}: row with {len(c)} columns: {line.strip()[:60]}')
            m = models.setdefault(c[0], [c[1], False])
            if m[0] != c[1]:
                raise ValueError(f'{path}: module {c[0]} has two source roots')
            m[1] = m[1] or c[5] == 'heavy'
    return models


def read_rows(path):
    """[(module, variant, small)] of models.tsv, in file order."""
    rows = []
    with open(path) as f:
        for line in f:
            if line.strip() and not line.lstrip().startswith('#'):
                c = line.rstrip('\n').split('\t')
                rows.append((c[0], c[2], c[5]))
    return rows


def read_full_tier(path):
    """[(module, variant, constants)] of full-tier.tsv (module, variant, constants, why); a missing file is an empty list."""
    out = []
    if not os.path.exists(path):
        return out
    with open(path) as f:
        for line in f:
            if line.strip() and not line.lstrip().startswith('#'):
                c = line.rstrip('\n').split('\t')
                if len(c) < 4 or not c[3].strip():
                    raise ValueError(f'{path}: row needs module, variant, constants and a why: {line.strip()[:60]}')
                out.append((c[0], c[1], c[2]))
    return out


SMALL_CELL = re.compile(r'-|heavy|full|dropped:\S.*|[A-Za-z][A-Za-z0-9_]*=[^,\s]+(,[A-Za-z][A-Za-z0-9_]*=[^,\s]+)*')


def check_tiers(rows, full_tier):
    """Every models.tsv row runs in some profile, or says why not. A row is in the small profile (constants or `-`), in the
    heavy profile (`heavy`), in the full tier (small column `full`, which needs its full-tier.tsv row), or dropped (small column
    `dropped:<reason>`). Anything else is a row in NEITHER profile: a silent loss of coverage. A full-tier.tsv row must name a models.tsv row,
    once. Raises ValueError naming every offender."""
    known = {(m, v): small for m, v, small in rows}
    listed, bad = set(), []
    constants = {(m, v): c for m, v, c in full_tier}
    for m, v, _ in full_tier:
        if (m, v) not in known:
            bad.append(f'full-tier.tsv names {m}/{v}: no such models.tsv row')
        elif (m, v) in listed:
            bad.append(f'full-tier.tsv names {m}/{v} twice')
        listed.add((m, v))
    for m, v, small in rows:
        if not SMALL_CELL.fullmatch(small):
            bad.append(f'{m}/{v}: small column {small!r} is neither constants, `-`, `heavy`, `full` nor `dropped:<reason>`: in no profile')
        elif small != 'full' and (m, v) in constants and constants[(m, v)] != '-':
            bad.append(f'{m}/{v}: full-tier.tsv gives constants to a row small runs: the full run would no longer be as written (add a `full` twin row instead)')
        elif small == 'full' and (m, v) not in listed:
            bad.append(f'{m}/{v}: small column `full` but no full-tier.tsv row: in neither profile (list it there, or write `dropped:<reason>`)')
    if bad:
        raise ValueError('; '.join(bad))


def read_expects(path):
    """{(module, variant): expect} of models.tsv."""
    out = {}
    with open(path) as f:
        for line in f:
            if line.strip() and not line.lstrip().startswith('#'):
                c = line.rstrip('\n').split('\t')
                out[(c[0], c[2])] = c[3]
    return out


def read_times(path):
    """[(module, variant, seconds, shard)] of small-times.tsv (module, variant, seconds, shard, why); a missing file is empty.
    shard is `-` (the model's one job) or a label: the rows with one label run in one matrix job."""
    out = []
    if not os.path.exists(path):
        return out
    with open(path) as f:
        for line in f:
            if line.strip() and not line.lstrip().startswith('#'):
                c = line.rstrip('\n').split('\t')
                if len(c) < 4 or not re.fullmatch(r'[0-9]+', c[2]) or not re.fullmatch(r'-|[a-z0-9]+', c[3]):
                    raise ValueError(f'{path}: row needs module, variant, whole seconds and shard (- or a-z0-9 label): {line.strip()[:60]}')
                out.append((c[0], c[1], int(c[2]), c[3]))
    return out


def read_heavy_shards(path):
    """[(module, variant, shard)] of heavy-shards.tsv (module, variant, shard, why); a missing file is empty. The rows with one
    label run in one heavy matrix job (#4215): a model's heavy rows run one after another in a job the runner caps at the
    BUDGET minutes, so the summed budgets of one job must fit it."""
    out = []
    if not os.path.exists(path):
        return out
    with open(path) as f:
        for line in f:
            if line.strip() and not line.lstrip().startswith('#'):
                c = line.rstrip('\n').split('\t')
                if len(c) < 4 or not re.fullmatch(r'[a-z0-9]+', c[2]) or not c[3].strip():
                    raise ValueError(f'{path}: row needs module, variant, shard (a-z0-9 label) and a why: {line.strip()[:60]}')
                out.append((c[0], c[1], c[2]))
    return out


def check_heavy_shards(rows, hshards, budgets=None):
    """A model named in heavy-shards.tsv lists EVERY heavy row of models.tsv exactly once, and only heavy rows: an unlisted
    heavy row would run in no job (silent loss of coverage). Where a budget table is given, the summed budgets of one shard
    must fit the heavy job cap, so a job can no longer be cancelled by the runner before its last row. Raises ValueError."""
    heavy = {(m, v) for m, v, small in rows if small == 'heavy'}
    bad, seen, sums = [], set(), {}
    for m, v, sh in hshards:
        if (m, v) not in heavy:
            bad.append(f'heavy-shards.tsv names {m}/{v}: not a heavy row of models.tsv')
        if (m, v) in seen:
            bad.append(f'heavy-shards.tsv names {m}/{v} twice')
        seen.add((m, v))
    for m in {m for m, _, _ in hshards}:
        for mm, v in sorted(heavy):
            if mm == m and (mm, v) not in seen:
                bad.append(f'{m}/{v}: a heavy row of a sharded model missing from heavy-shards.tsv (it would run in no job)')
    if budgets:
        default, _, table = budgets
        cap = BUDGET['heavy'][0] * 60 - HEAVY_SETUP_SECONDS
        for m, v, sh in hshards:
            sums[(m, sh)] = sums.get((m, sh), 0) + table.get((m, v), default)[0]
        for (m, sh), total in sorted(sums.items()):
            if total > cap and sum(1 for x in hshards if x[0] == m and x[2] == sh) > 1:
                bad.append(f'{m} heavy shard {sh}: summed budgets {total} s are over the {cap} s the job can hold (split the rows)')
    if bad:
        raise ValueError('; '.join(dict.fromkeys(bad)))


HEAVY_SETUP_SECONDS = 1200   # checkout, SANY, self-tests and artifact upload around the rows of a heavy job [guess: ~5 min seen]
JOB_BUDGET_SECONDS = 1500   # C-TLA-1: 25 min of summed measured row time per small job, so the job stays under 30 min with its setup


def small_runs(small):
    """True when the small profile runs a row with this small cell."""
    return small not in ('full', 'heavy') and not small.startswith('dropped:')


def check_small_jobs(rows, expects, times, full_tier=(), budget=JOB_BUDGET_SECONDS):
    """C-TLA-1 (amended), for EVERY model of models.tsv: at least one pass row in the small profile, every fail row in it (a fail
    row in the full tier is allowed only as a twin: its full-tier.tsv row carries constants and the fail row it twins stays in
    small), a time in small-times.tsv for every row small runs and none for another, and no matrix job (module, shard) over
    `budget` seconds of summed row time. Raises ValueError naming every offender."""
    bad = []
    mods = {}
    for m, v, small in rows:
        mods.setdefault(m, [])
        if small_runs(small):
            mods[m].append(v)
    twins = {(m, v) for m, v, c in full_tier if c != '-'}
    for m, v, small in rows:
        if expects[(m, v)] == 'fail' and small == 'full' and (m, v) not in twins:
            bad.append(f'{m}/{v}: a fail row moved out of the small profile (only a twin with its own constants may be)')
    for m, vs in mods.items():
        if not vs:
            bad.append(f'{m}: no row in the small profile (its small job would run nothing)')
        elif not any(expects[(m, v)] == 'pass' for v in vs):
            bad.append(f'{m}: no pass row in the small profile (a spec edit that breaks the correct configuration would pass small)')
    timed = {}
    for m, v, sec, shard in times:
        if (m, v) in timed:
            bad.append(f'small-times.tsv names {m}/{v} twice')
        timed[(m, v)] = (sec, shard)
    for m, vs in mods.items():
        named = {v for mm, v in timed if mm == m}
        for v in sorted(set(vs) - named):
            bad.append(f'{m}/{v}: runs in small but has no row in small-times.tsv')
        for v in sorted(named - set(vs)):
            bad.append(f'{m}/{v}: small-times.tsv names a row the small profile does not run')
        jobs = {}
        for (mm, v), (sec, shard) in timed.items():
            if mm == m:
                jobs[shard] = jobs.get(shard, 0) + sec
        if len(jobs) > 1 and '-' in jobs:
            bad.append(f'{m}: small-times.tsv mixes shard `-` with labelled shards')
        for shard, total in sorted(jobs.items()):
            if total > budget:
                bad.append(f'{m} job {"" if shard == "-" else shard}: summed row time {total} s is over the {budget} s budget (split the rows across more shards)')
    for m, _ in timed:
        if m not in mods:
            bad.append(f'small-times.tsv names model {m}, which models.tsv does not have')
    if bad:
        raise ValueError('; '.join(dict.fromkeys(bad)))


def read_budgets(path, rows):
    """(default, hosted, {(module, variant): (timeout_s, heap_g)}) of budgets.tsv; heap_g is 0 for the JVM default.
    The table is validated like run.sh validates it: five columns, a positive timeout, heap <N>g or -, no repeated row, no row
    models.tsv lacks, a `*` default row and an @hosted row."""
    known = {(m, v) for m, v, _ in rows}
    table, default, hosted = {}, None, None
    with open(path) as f:
        for line in f:
            if not line.strip() or line.lstrip().startswith('#'):
                continue
            c = line.rstrip('\n').split('\t')
            if len(c) != 5:
                raise ValueError(f'{path}: row with {len(c)} columns: {line.strip()[:50]}')
            if not re.fullmatch(r'[0-9]+', c[2]) or int(c[2]) == 0:
                raise ValueError(f'{path}: {c[0]}/{c[1]}: timeout_s must be a positive whole number')
            if not re.fullmatch(r'([0-9]+g|-)', c[3]):
                raise ValueError(f'{path}: {c[0]}/{c[1]}: heap must be <N>g or -')
            value = (int(c[2]), 0 if c[3] == '-' else int(c[3][:-1]))
            if c[0] == '*':
                if c[1] != '*' or default is not None:
                    raise ValueError(f'{path}: malformed or second default row')
                default = value
            elif c[0] == '@hosted':
                if c[1] != 'limit' or c[3] == '-' or hosted is not None:
                    raise ValueError(f'{path}: malformed or second @hosted row')
                hosted = value
            else:
                if (c[0], c[1]) not in known:
                    raise ValueError(f'{path}: {c[0]}/{c[1]}: no such row in models.tsv')
                if (c[0], c[1]) in table:
                    raise ValueError(f'{path}: second row {c[0]}/{c[1]}')
                table[(c[0], c[1])] = value
    if default is None or hosted is None:
        raise ValueError(f'{path}: needs a `*` default row and an @hosted row')
    return default, hosted, table


def over_hosted(budget, hosted):
    """THE over-limit rule (#3636), the only implementation: run.sh asks it through `--over-limit` (its list, host and default
    modes), plan() asks it directly. Inputs are the budget table's numbers alone; TLC_TIMEOUT never reaches it."""
    return budget[0] > hosted[0] or budget[1] > hosted[1]


def parse_heap(text):
    """'8g' -> 8, '-' (the JVM default) -> 0, as read_budgets stores it."""
    return 0 if text == '-' else int(text.rstrip('g'))


def skipped_host_rows(rows, budgets, module, profile):
    """The rows of (module, profile) a hosted runner cannot take, as 'Module/variant budget <s>s/<heap>'. Only full and heavy
    have per-row budgets; heavy covers the rows marked heavy only, as run.sh does."""
    if profile not in ('full', 'heavy'):
        return []
    default, hosted, table = budgets
    out = []
    for m, v, small in rows:
        if m != module or (profile == 'heavy' and small != 'heavy'):
            continue
        b = table.get((m, v), default)
        if over_hosted(b, hosted):
            out.append(f'{m}/{v} budget {b[0]}s/{b[1]}g')
    return out


def plan(models, event, profile, regex, rows=(), budgets=None, times=(), full_tier=(), hshards=()):
    chosen = {k: v for k, v in models.items() if re.fullmatch(regex, k)}
    shards = []
    if event == 'push':
        want = [(k, 'small') for k in chosen]
    elif event == 'schedule':
        want = [(k, 'small') for k in chosen] + [(k, 'heavy') for k, v in chosen.items() if v[1]]
    elif event == 'workflow_dispatch':
        want = [(k, profile) for k, v in chosen.items() if profile != 'heavy' or v[1]]
    else:
        raise ValueError(f'unknown event {event!r}')
    for module, prof in want:
        minutes, tlc = BUDGET[prof]
        # full and heavy: every row has its own cap (budgets.tsv); the matrix carries none, an empty TLC_TIMEOUT overrides nothing
        skipped = skipped_host_rows(rows, budgets, module, prof) if budgets else []
        labels = sorted({sh for m, _, _, sh in times if m == module and sh != '-'}) if prof == 'small' else []
        if prof == 'heavy':
            labels = sorted({sh for m, _, sh in hshards if m == module})
        for i, label in enumerate(labels or ['']):
            variants = '.*'
            if label and prof == 'heavy':
                variants = '|'.join(re.escape(v) for m, v, sh in hshards if m == module and sh == label)
            elif label:   # the rows of this shard; the first one also names the rows the small profile skips, as an unsharded job does
                names = [v for m, v, _, sh in times if m == module and sh == label]
                if i == 0:
                    names += [v for m, v, small in rows if m == module and not small_runs(small)]
                variants = '|'.join(re.escape(v) for v in names)
            mine = skipped
            if label and prof == 'heavy':   # a shard names only the over-limit rows it holds
                held = {v for m, v, sh in hshards if m == module and sh == label}
                mine = [n for n in skipped if n.split(' ')[0].split('/', 1)[1] in held]
            shards.append({'module': module, 'root': chosen[module][0], 'profile': prof, 'job_minutes': minutes,
                           'tlc_timeout': '' if prof in ('full', 'heavy') else tlc, 'skipped_host': ', '.join(mine),
                           'variants': variants, 'shard': label})
    return shards


def main():
    if len(sys.argv) == 6 and sys.argv[1] == '--over-limit':   # --over-limit <timeout_s> <heap> <hosted_timeout_s> <hosted_heap>
        _, _, t, h, lt, lh = sys.argv
        try:
            sys.exit(0 if over_hosted((int(t), parse_heap(h)), (int(lt), parse_heap(lh))) else 1)
        except ValueError as e:
            print(f'plan-matrix: ERROR --over-limit: {e}', file=sys.stderr)
            sys.exit(2)
    ap = argparse.ArgumentParser()
    ap.add_argument('--event', required=True)
    ap.add_argument('--profile', default='small')
    ap.add_argument('--modules', default='.*')
    ap.add_argument('--models', default=os.path.join(os.path.dirname(os.path.abspath(__file__)), 'models.tsv'))
    ap.add_argument('--full-tier', default=None)
    ap.add_argument('--times', default=None)
    ap.add_argument('--heavy-shards', default=None)
    ap.add_argument('--budgets', default=os.path.join(os.path.dirname(os.path.abspath(__file__)), 'budgets.tsv'))
    a = ap.parse_args()
    if a.profile not in PROFILES:
        print(f'plan-matrix: ERROR profile must be one of {", ".join(PROFILES)}, got {a.profile!r}', file=sys.stderr)
        sys.exit(2)
    try:
        models = read_models(a.models)   # first: it refuses a short row, which read_rows would not
        rows = read_rows(a.models)
        check_tiers(rows, read_full_tier(a.full_tier or os.path.join(os.path.dirname(os.path.abspath(a.models)), 'full-tier.tsv')))
        here = os.path.dirname(os.path.abspath(a.models))
        times = read_times(a.times or os.path.join(here, 'small-times.tsv'))
        check_small_jobs(rows, read_expects(a.models), times, read_full_tier(a.full_tier or os.path.join(here, 'full-tier.tsv')))
        budgets = read_budgets(a.budgets, rows)
        hshards = read_heavy_shards(a.heavy_shards or os.path.join(here, 'heavy-shards.tsv'))
        check_heavy_shards(rows, hshards, budgets)
        shards = plan(models, a.event, a.profile, a.modules, rows, budgets, times, hshards=hshards)
    except (ValueError, OSError, re.error) as e:
        print(f'plan-matrix: ERROR {e}', file=sys.stderr)
        sys.exit(2)
    if not shards:
        print(f'plan-matrix: ERROR no shard to run: event {a.event}, profile {a.profile}, modules {a.modules!r}', file=sys.stderr)
        sys.exit(2)
    for s in shards:
        for named in filter(None, s['skipped_host'].split(', ')):
            print(f'plan-matrix: SKIPPED-HOST {named} (profile {s["profile"]}): over the hosted runner; not run there, not a pass; tools/tla/run-host.sh {s["profile"]}', file=sys.stderr)
    print(json.dumps({'include': shards}, separators=(',', ':')))


if __name__ == '__main__':
    main()
