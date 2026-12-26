"""Tests of plan-matrix.py: the shards of a models run, one job per (model, profile)."""
import json
import os
import subprocess
import sys
import tempfile
import unittest

HERE = os.path.dirname(os.path.abspath(__file__))
SCRIPT = os.path.join(HERE, 'plan-matrix.py')

ROWS = (
    '# comment\n'
    'Alpha\trootA\tcode\tpass\t-\t-\tw\n'
    'Alpha\trootA\tbad\tfail\tP\t-\tw\n'
    'Beta\trootB\tcode\tpass\t-\tK=2\tw\n'
    'Beta\trootB\tbig\tpass\t-\theavy\tw\n'
    'Gamma\trootC\tbig\tpass\t-\theavy\tw\n'
    'Gamma\trootC\tcode\tpass\t-\t-\tw\n'
)


BUDGETS = (
    '*\t*\t18000\t-\tdefault\n'
    '@hosted\tlimit\t18000\t12g\tlimit\n'
)


def derived_times(models_text):
    """One second for every row the small profile runs: the check wants a time for each; these tests are not about times."""
    out = []
    for line in models_text.split('\n'):
        c = line.split('\t')
        if len(c) >= 7 and not line.startswith('#') and c[5] not in ('full', 'heavy') and not c[5].startswith('dropped:'):
            out.append(f'{c[0]}\t{c[2]}\t1\t-\tt\n')
    return ''.join(out)


def plan(models_text, *args, budgets=BUDGETS):
    made = []
    try:
        for text in (models_text, budgets, derived_times(models_text)):
            with tempfile.NamedTemporaryFile('w', suffix='.tsv', delete=False) as f:
                f.write(text)
            made.append(f.name)
        p = subprocess.run([sys.executable, SCRIPT, '--models', made[0], '--budgets', made[1], '--times', made[2]] + list(args), capture_output=True, text=True)
    finally:
        for name in made:
            os.unlink(name)
    return p.returncode, p.stdout, p.stderr


def shards(models_text, *args, budgets=BUDGETS):
    rc, out, err = plan(models_text, *args, budgets=budgets)
    assert rc == 0, err
    return [(s['module'], s['profile']) for s in json.loads(out)['include']]


class PlanMatrix(unittest.TestCase):
    def test_push_is_small_for_every_model_and_never_heavy(self):
        self.assertEqual(shards(ROWS, '--event', 'push'), [('Alpha', 'small'), ('Beta', 'small'), ('Gamma', 'small')])

    def test_schedule_adds_a_heavy_shard_only_for_models_with_a_heavy_row(self):
        self.assertEqual(shards(ROWS, '--event', 'schedule'),
                         [('Alpha', 'small'), ('Beta', 'small'), ('Gamma', 'small'), ('Beta', 'heavy'), ('Gamma', 'heavy')])

    def test_dispatch_heavy_runs_only_models_with_a_heavy_row(self):
        self.assertEqual(shards(ROWS, '--event', 'workflow_dispatch', '--profile', 'heavy'), [('Beta', 'heavy'), ('Gamma', 'heavy')])

    def test_dispatch_full_and_sim_cover_every_matching_model(self):
        self.assertEqual(shards(ROWS, '--event', 'workflow_dispatch', '--profile', 'full', '--modules', 'Alpha|Beta'),
                         [('Alpha', 'full'), ('Beta', 'full')])
        self.assertEqual(shards(ROWS, '--event', 'workflow_dispatch', '--profile', 'sim', '--modules', 'Gamma'), [('Gamma', 'sim')])

    def test_the_regex_is_anchored_like_run_sh(self):
        self.assertEqual(shards(ROWS, '--event', 'push', '--modules', 'Alpha'), [('Alpha', 'small')])
        rc, _, err = plan(ROWS, '--event', 'push', '--modules', 'Alph')
        self.assertEqual(rc, 2, err)

    def test_a_shard_carries_its_root_and_budgets(self):
        rc, out, _ = plan(ROWS, '--event', 'schedule')
        by = {(s['module'], s['profile']): s for s in json.loads(out)['include']}
        self.assertEqual(by[('Beta', 'small')], {'module': 'Beta', 'root': 'rootB', 'profile': 'small', 'job_minutes': 150,
                                                 'tlc_timeout': 1200, 'skipped_host': '', 'variants': '.*', 'shard': ''})
        # full and heavy: each row runs under its own budget (budgets.tsv), so the matrix carries no per-config cap
        self.assertEqual(by[('Beta', 'heavy')]['tlc_timeout'], '')
        self.assertEqual(by[('Beta', 'heavy')]['job_minutes'], 350)

    # --- per-row budgets (#3636): a row over the hosted limit is named SKIPPED-HOST in the plan, never a pass, never dropped ---
    OVER = BUDGETS + 'Beta\tbig\t21600\t8g\tover the time limit\n' + 'Alpha\tbad\t600\t20g\tover the heap limit\n'

    def skipped(self, *args, budgets=OVER):
        rc, out, err = plan(ROWS, *args, budgets=budgets)
        self.assertEqual(rc, 0, err)
        return {(s['module'], s['profile']): s['skipped_host'] for s in json.loads(out)['include']}, err

    def test_a_row_over_the_hosted_time_or_heap_limit_is_named_in_its_full_shard_and_on_stderr(self):
        by, err = self.skipped('--event', 'workflow_dispatch', '--profile', 'full')
        self.assertEqual(by[('Alpha', 'full')], 'Alpha/bad budget 600s/20g')   # heap alone is enough
        self.assertEqual(by[('Beta', 'full')], 'Beta/big budget 21600s/8g')   # time alone is enough
        self.assertEqual(by[('Gamma', 'full')], '')
        self.assertIn('plan-matrix: SKIPPED-HOST Alpha/bad budget 600s/20g (profile full)', err)
        self.assertIn('plan-matrix: SKIPPED-HOST Beta/big budget 21600s/8g (profile full)', err)
        self.assertEqual(err.count('SKIPPED-HOST'), 2)   # counted: exactly the two rows over the limit, no more

    def test_a_row_exactly_at_the_hosted_limit_runs_on_the_runner(self):
        at = BUDGETS + 'Beta\tbig\t18000\t12g\tat the limit\n'
        by, err = self.skipped('--event', 'workflow_dispatch', '--profile', 'full', budgets=at)
        self.assertEqual(set(by.values()), {''}, err)
        self.assertNotIn('SKIPPED-HOST', err)

    def test_heavy_names_only_the_heavy_rows_and_small_and_sim_name_none(self):
        by, err = self.skipped('--event', 'workflow_dispatch', '--profile', 'heavy')
        self.assertEqual(by, {('Beta', 'heavy'): 'Beta/big budget 21600s/8g', ('Gamma', 'heavy'): ''})   # Alpha/bad is not a heavy row
        for prof in ('small', 'sim'):
            by, err = self.skipped('--event', 'workflow_dispatch', '--profile', prof)
            self.assertEqual(set(by.values()), {''})
            self.assertNotIn('SKIPPED-HOST', err)

    def test_the_default_row_applies_to_a_row_without_its_own(self):
        slow_default = '*\t*\t30000\t-\tdefault over the limit\n@hosted\tlimit\t18000\t12g\tlimit\n'
        by, _ = self.skipped('--event', 'workflow_dispatch', '--profile', 'full', '--modules', 'Gamma', budgets=slow_default)
        self.assertEqual(by[('Gamma', 'full')], 'Gamma/big budget 30000s/0g, Gamma/code budget 30000s/0g')

    def test_a_budget_table_that_names_a_missing_row_or_lacks_a_required_row_is_an_error(self):
        for bad, why in ((BUDGETS + 'Nope\tcode\t600\t-\tx\n', 'no such row in models.tsv'),
                         (BUDGETS + 'Alpha\tcode\t600\t-\tx\nAlpha\tcode\t700\t-\ty\n', 'second row Alpha/code'),
                         (BUDGETS + 'Alpha\tcode\t0\t-\tx\n', 'positive whole number'),
                         (BUDGETS + 'Alpha\tcode\t600\t6\tx\n', 'heap must be'),
                         (BUDGETS + 'Alpha\tcode\t600\t-\n', 'row with 4 columns'),
                         (BUDGETS + 'Alpha\tcode\t600\t-\tx\textra\n', 'row with 6 columns'),
                         ('@hosted\tlimit\t18000\t12g\tlimit\n', 'needs a `*` default row'),
                         ('*\t*\t18000\t-\tdefault\n', 'needs a `*` default row and an @hosted row')):
            rc, out, err = plan(ROWS, '--event', 'push', budgets=bad)
            self.assertEqual((rc, out), (2, ''), err)
            self.assertIn(why, err)

    def test_no_matching_model_is_an_error_not_an_empty_run(self):
        rc, out, err = plan(ROWS, '--event', 'push', '--modules', 'Nope')
        self.assertEqual((rc, out), (2, ''), err)
        rc, out, err = plan(ROWS, '--event', 'workflow_dispatch', '--profile', 'heavy', '--modules', 'Alpha')
        self.assertEqual(rc, 2, err)
        self.assertIn('no shard to run', err)

    def test_unknown_event_and_profile_are_errors(self):
        self.assertEqual(plan(ROWS, '--event', 'pull_request')[0], 2)
        self.assertEqual(plan(ROWS, '--event', 'push', '--profile', 'huge')[0], 2)

    def test_a_row_with_too_few_columns_is_an_error(self):
        rc, _, err = plan('Alpha\trootA\tcode\tpass\n', '--event', 'push')
        self.assertEqual(rc, 2, err)

    def test_a_row_one_column_short_of_the_seven_is_an_error_and_seven_is_not(self):
        # models.tsv columns: module root variant expect property small what; run.sh reads all seven
        rc, _, err = plan('Alpha\trootA\tcode\tpass\t-\t-\n', '--event', 'push')
        self.assertEqual(rc, 2, err)
        self.assertIn('row with 6 columns', err)
        self.assertEqual(plan('Alpha\trootA\tcode\tpass\t-\t-\twhat\n', '--event', 'push')[0], 0)

    def test_a_module_with_two_source_roots_is_an_error_naming_the_module(self):
        # run.sh takes the first row's root for the whole module; a second root would be ignored, so it is refused
        rc, out, err = plan('Alpha\trootA\tcode\tpass\t-\t-\tw\nAlpha\trootB\tbad\tfail\tP\t-\tw\n', '--event', 'push')
        self.assertEqual((rc, out), (2, ''), err)
        self.assertIn('module Alpha has two source roots', err)

    def test_real_models_tsv_every_module_is_a_small_shard_and_every_heavy_row_has_a_heavy_shard(self):
        real = os.path.join(HERE, 'models.tsv')
        rows = [l.split('\t') for l in open(real) if l.strip() and not l.lstrip().startswith('#')]
        modules = []
        for c in rows:
            if c[0] not in modules:
                modules.append(c[0])
        heavy = [m for m in modules if any(c[0] == m and c[5] == 'heavy' for c in rows)]
        p = subprocess.run([sys.executable, SCRIPT, '--event', 'schedule'], capture_output=True, text=True)
        got = [(s['module'], s['profile']) for s in json.loads(p.stdout)['include']]
        small = [m for m, pr in got if pr == 'small']
        self.assertEqual([m for i, m in enumerate(small) if m not in small[:i]], modules)   # a sharded model plans one job per shard
        heavy_got = [m for m, pr in got if pr == 'heavy']
        self.assertEqual([m for i, m in enumerate(heavy_got) if m not in heavy_got[:i]], heavy)   # a sharded model plans one job per shard
        self.assertTrue(heavy, 'models.tsv has no heavy row: the heavy shard path is untested against the real table')

    def test_real_tables_name_exactly_the_rows_run_sh_lists_as_over_the_hosted_limit(self):
        # two implementations (plan-matrix.py, run.sh TLA_HOST=list) must agree on the real tables, for both full and heavy
        real = {}
        for prof in ('full', 'heavy'):
            p = subprocess.run([sys.executable, SCRIPT, '--event', 'workflow_dispatch', '--profile', prof], capture_output=True, text=True)
            self.assertEqual(p.returncode, 0, p.stderr)
            named = set()
            for s in json.loads(p.stdout)['include']:
                named |= {n.split(' budget ')[0] for n in s['skipped_host'].split(', ') if n}
            listed = subprocess.run(['bash', os.path.join(HERE, 'run.sh'), prof], capture_output=True, text=True, cwd=os.path.join(HERE, '..', '..'),
                                    env=dict(os.environ, TLA_HOST='list'))
            self.assertEqual(listed.returncode, 0, listed.stderr)
            self.assertEqual(named, {l.split('\t')[0] for l in listed.stdout.splitlines()}, prof)
            real[prof] = named
        self.assertIn('SharedPools/live', real['full'], 'the seeded budgets.tsv must put SharedPools/live over the hosted limit')
        self.assertTrue({'Fsm2Leader/code_nolate_close', 'Fsm2Leader/code_nolate_show', 'Fsm2Leader/code_nolate_persist'} <= real['full'])

    def test_the_over_limit_rule_run_sh_asks_is_the_one_plan_uses_at_and_over_each_edge(self):
        # run.sh has no rule of its own: it calls `plan-matrix.py --over-limit` (rc 0 over, 1 within, 2 unusable input).
        def asked(t, h, lt='18000', lh='12g'):
            return subprocess.run([sys.executable, SCRIPT, '--over-limit', t, h, lt, lh], capture_output=True, text=True).returncode
        self.assertEqual(
            [asked('18000', '12g'), asked('18001', '12g'), asked('18000', '13g'), asked('600', '-'), asked('18001', '-'), asked('1', '1g', '1', '1g')],
            [1, 0, 0, 1, 0, 1])
        self.assertEqual(asked('x', '8g'), 2)
        # and plan() reaches the same answers through the same function
        for t, h, over in ((18000, 12, False), (18001, 12, True), (18000, 13, True), (5, 0, False)):
            self.assertEqual(plan_skips(t, h), over, (t, h))


class TierCheckTest(unittest.TestCase):
    """C-TLA-1: every models.tsv row is in the small profile, the heavy profile or the full tier, or says `dropped:<reason>`."""

    def run_plan(self, models, tier):
        made = []
        try:
            for text in (models, BUDGETS, tier, derived_times(models)):
                with tempfile.NamedTemporaryFile('w', suffix='.tsv', delete=False) as f:
                    f.write(text)
                made.append(f.name)
            p = subprocess.run([sys.executable, SCRIPT, '--event', 'push', '--models', made[0], '--budgets', made[1], '--full-tier', made[2],
                                '--times', made[3]],
                               capture_output=True, text=True)
        finally:
            for name in made:
                os.unlink(name)
        return p.returncode, p.stderr

    MODELS = ROWS + 'Alpha\trootA\tmoved\tpass\t-\tfull\tw\n'
    TIER = '# c\nAlpha\tmoved\t-\twhy\n'

    def test_a_full_row_listed_in_the_full_tier_passes(self):
        self.assertEqual(self.run_plan(self.MODELS, self.TIER)[0], 0)

    def test_a_full_row_missing_from_the_full_tier_is_in_neither_profile_and_fails(self):
        rc, err = self.run_plan(self.MODELS, '# empty\n')
        self.assertEqual(rc, 2)
        self.assertIn('Alpha/moved: small column `full` but no full-tier.tsv row: in neither profile', err)

    def test_a_dropped_row_needs_its_reason(self):
        self.assertEqual(self.run_plan(ROWS + 'Alpha\trootA\tgone\tpass\t-\tdropped:superseded by code\tw\n', '')[0], 0)
        rc, err = self.run_plan(ROWS + 'Alpha\trootA\tgone\tpass\t-\tdropped:\tw\n', '')
        self.assertEqual(rc, 2)
        self.assertIn('Alpha/gone', err)

    def test_an_unknown_small_cell_is_in_no_profile(self):
        rc, err = self.run_plan(ROWS + 'Alpha\trootA\toops\tpass\t-\tful\tw\n', '')
        self.assertEqual(rc, 2)
        self.assertIn('Alpha/oops: small column', err)

    def test_a_full_tier_row_naming_no_models_row_or_twice_fails(self):
        rc, err = self.run_plan(self.MODELS, self.TIER + 'Alpha\tnosuch\t-\twhy\n')
        self.assertEqual(rc, 2)
        self.assertIn('Alpha/nosuch: no such models.tsv row', err)
        rc, err = self.run_plan(self.MODELS, self.TIER + self.TIER)
        self.assertEqual(rc, 2)
        self.assertIn('twice', err)

    def test_a_twin_is_a_full_row_of_its_own_with_constants_and_the_small_row_stays(self):
        models = ROWS + 'Alpha\trootA\tbad_n4\tfail\tP\tfull\ttwin of bad\n'
        self.assertEqual(self.run_plan(models, 'Alpha\tbad_n4\tK=4\ttwin\n')[0], 0)

    def test_constants_on_a_row_small_runs_would_replace_its_as_written_full_run_and_fail(self):   # 4055a 1c
        rc, err = self.run_plan(ROWS, 'Beta\tcode\tK=4\ttwin\n')
        self.assertEqual(rc, 2)
        self.assertIn('Beta/code: full-tier.tsv gives constants to a row small runs', err)

    def test_a_fail_row_moved_to_the_full_tier_without_constants_fails(self):   # 4055a 2a probe C
        models = ROWS + 'Alpha\trootA\tmovedbad\tfail\tP\tfull\tw\n'
        rc, err = self.run_plan(models, 'Alpha\tmovedbad\t-\twhy\n')
        self.assertEqual(rc, 2)
        self.assertIn('Alpha/movedbad: a fail row moved out of the small profile', err)

    def test_a_model_with_no_small_row_fails(self):   # 4055a 2a probe A
        models = ROWS + 'Delta\trootD\tonly\tpass\t-\tfull\tw\n'
        rc, err = self.run_plan(models, 'Delta\tonly\t-\twhy\n')
        self.assertEqual(rc, 2)
        self.assertIn('Delta: no row in the small profile', err)

    def test_a_tier_row_without_a_why_is_refused(self):
        rc, err = self.run_plan(self.MODELS, 'Alpha\tmoved\t-\t\n')
        self.assertEqual(rc, 2)
        self.assertIn('needs module, variant, constants and a why', err)


class SmallJobTest(unittest.TestCase):
    """C-TLA-1 amended: one pass row per model in small, and no matrix job over 1500 s of summed row time."""

    # An Epoch-like model as the first cut left it: eleven fail rows and no pass row, 1955 s measured
    EPOCH_FAILS = (('f1', 500), ('f2', 78), ('f3', 19), ('f4', 12), ('f5', 259), ('f6', 7), ('f7', 266), ('f8', 68), ('f9', 318), ('f10', 50), ('f11', 378))

    def run_plan(self, models, times):
        made = []
        try:
            for text in (models, BUDGETS, times):
                with tempfile.NamedTemporaryFile('w', suffix='.tsv', delete=False) as f:
                    f.write(text)
                made.append(f.name)
            p = subprocess.run([sys.executable, SCRIPT, '--event', 'push', '--models', made[0], '--budgets', made[1], '--times', made[2]],
                               capture_output=True, text=True)
        finally:
            for name in made:
                os.unlink(name)
        return p.returncode, p.stdout, p.stderr

    def models(self, with_pass):
        text = ''.join(f'Epoch\troot\t{v}\tfail\tP\t-\tw\n' for v, _ in self.EPOCH_FAILS)
        return text + ('Epoch\troot\tlive\tpass\t-\t-\tw\n' if with_pass else '')

    def times(self, with_pass, split):
        rows = [f'Epoch\t{v}\t{t}\t{("a" if v in ("f1", "f9", "f10", "f3", "f4", "f6") else "b") if split else "-"}\twhy\n' for v, t in self.EPOCH_FAILS]
        if with_pass:
            rows.append(f'Epoch\tlive\t12\t{"a" if split else "-"}\twhy\n')
        return ''.join(rows)

    def test_todays_rabiaepoch_set_is_red_no_pass_row_and_over_budget(self):
        rc, _, err = self.run_plan(self.models(False), self.times(False, False))
        self.assertEqual(rc, 2)
        self.assertIn('Epoch: no pass row in the small profile', err)
        self.assertIn('Epoch job : summed row time 1955 s is over the 1500 s budget', err)

    def test_adding_the_pass_row_without_splitting_is_still_over_budget(self):
        rc, _, err = self.run_plan(self.models(True), self.times(True, False))
        self.assertEqual(rc, 2)
        self.assertIn('summed row time 1967 s is over the 1500 s budget', err)
        self.assertNotIn('no pass row', err)

    def test_a_split_set_with_a_pass_row_plans_one_job_per_shard(self):
        rc, out, err = self.run_plan(self.models(True), self.times(True, True))
        self.assertEqual(rc, 0, err)
        jobs = [s for s in json.loads(out)['include'] if s['module'] == 'Epoch']
        self.assertEqual(sorted(s['shard'] for s in jobs), ['a', 'b'])
        named = [set(s['variants'].split('|')) for s in jobs]
        self.assertEqual(named[0] | named[1], {v for v, _ in self.EPOCH_FAILS} | {'live'})
        self.assertFalse(named[0] & named[1])

    def test_a_small_row_without_a_time_or_a_time_for_a_row_that_is_not_run_fails(self):
        rc, _, err = self.run_plan(self.models(True), self.times(True, True).replace('Epoch\tf6\t7\ta\twhy\n', ''))
        self.assertEqual(rc, 2)
        self.assertIn('Epoch/f6: runs in small but has no row in small-times.tsv', err)
        rc, _, err = self.run_plan(self.models(True), self.times(True, True) + 'Epoch\tnosuch\t5\ta\twhy\n')
        self.assertEqual(rc, 2)
        self.assertIn('Epoch/nosuch: small-times.tsv names a row the small profile does not run', err)

    def test_a_model_without_times_is_refused_not_skipped(self):   # 4055a 2b probe B
        models = self.models(True) + 'Other\troot\tcode\tpass\t-\t-\tw\nOther\troot\tb\tfail\tP\t-\tw\nOther\troot\tc\tfail\tP\t-\tw\n'
        rc, _, err = self.run_plan(models, self.times(True, True))
        self.assertEqual(rc, 2)
        for v in ('code', 'b', 'c'):
            self.assertIn(f'Other/{v}: runs in small but has no row in small-times.tsv', err)

    def test_a_job_eleven_seconds_over_the_budget_fails_like_rabiaadopt_in_ci(self):   # 4055a 4a: 1511 s measured, 1497 s declared
        rows = ''.join(f'Adopt\troot\tf{i}\tfail\tP\t-\tw\n' for i in range(3)) + 'Adopt\troot\tp\tpass\t-\t-\tw\n'
        times = 'Adopt\tf0\t500\t-\tx\nAdopt\tf1\t500\t-\tx\nAdopt\tf2\t500\t-\tx\nAdopt\tp\t11\t-\tx\n'
        rc, _, err = self.run_plan(rows, times)
        self.assertEqual(rc, 2)
        self.assertIn('Adopt job : summed row time 1511 s is over the 1500 s budget', err)
        rc, _, err = self.run_plan(rows, times.replace('\t11\t', '\t0\t'))
        self.assertEqual(rc, 0, err)

    ADOPT_ROWS = ''.join(f'Adopt\troot\tf{i}\tfail\tP\t-\tw\n' for i in range(3)) + 'Adopt\troot\tp\tpass\t-\t-\tw\n'

    def test_a_labelled_shard_over_the_budget_fails_with_its_label(self):   # v4055c F1: mutant `and shard == '-'` was green
        times = 'Adopt\tf0\t500\ta\tx\nAdopt\tf1\t500\ta\tx\nAdopt\tf2\t500\ta\tx\nAdopt\tp\t11\ta\tx\n'
        rc, _, err = self.run_plan(self.ADOPT_ROWS, times)
        self.assertEqual(rc, 2)
        self.assertIn('Adopt job a: summed row time 1511 s is over the 1500 s budget', err)

    def test_a_labelled_shard_under_the_budget_passes(self):
        times = 'Adopt\tf0\t500\ta\tx\nAdopt\tf1\t500\ta\tx\nAdopt\tf2\t500\ta\tx\nAdopt\tp\t0\ta\tx\n'
        rc, _, err = self.run_plan(self.ADOPT_ROWS, times)
        self.assertEqual(rc, 0, err)

    def test_the_real_tables_pass_and_every_model_keeps_a_pass_row(self):
        p = subprocess.run([sys.executable, SCRIPT, '--event', 'push'], capture_output=True, text=True)
        self.assertEqual(p.returncode, 0, p.stderr)
        sharded = {(s['module'], s['shard']) for s in json.loads(p.stdout)['include'] if s['shard']}
        # CommittedMembership, DHTDepartureDrain, DhtDataPlane and DirectiveReceipt are sharded (rows split by label in small-times.tsv, plan-matrix.py:115,171,266); RabiaEpoch, the former sharded model, was retired (#4114);
        # the sharding mechanism itself is also pinned by the Epoch fixtures above.
        self.assertEqual(sharded, {('CommittedMembership', 'a'), ('CommittedMembership', 'b'),
                                   ('DHTDepartureDrain', 'base'), ('DHTDepartureDrain', 'close'),
                                   ('DhtDataPlane', 'dht1'), ('DhtDataPlane', 'dht2'), ('DhtDataPlane', 'dht3'),
                                   ('DirectiveReceipt', 'a'), ('DirectiveReceipt', 'b'),
                                   ('StreamPartition', 'sp1'), ('StreamPartition', 'sp2'), ('StreamPartition', 'sp3')})


def plan_skips(t, h):
    import importlib.util
    spec = importlib.util.spec_from_file_location('plan_matrix', SCRIPT)
    mod = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(mod)
    return mod.over_hosted((t, h), (18000, 12))

class HeavyShardTest(unittest.TestCase):   # #4215: a heavy job's rows must fit the job cap, and every heavy row must be in some job
    MODELS = ('Alpha\trootA\tcode\tpass\t-\t-\tw\n' 'Alpha\trootA\th1\tpass\t-\theavy\tw\n' 'Alpha\trootA\th2\tpass\t-\theavy\tw\n')

    def run_plan(self, shard_text, budgets=BUDGETS, *args):
        made = []
        try:
            for text in (self.MODELS, budgets, derived_times(self.MODELS), shard_text):
                with tempfile.NamedTemporaryFile('w', suffix='.tsv', delete=False) as f:
                    f.write(text)
                made.append(f.name)
            p = subprocess.run([sys.executable, SCRIPT, '--models', made[0], '--budgets', made[1], '--times', made[2],
                                '--heavy-shards', made[3], '--event', 'schedule'], capture_output=True, text=True)
        finally:
            for name in made:
                os.unlink(name)
        return p.returncode, p.stdout, p.stderr

    def test_two_labels_plan_two_heavy_jobs_each_with_its_own_rows(self):
        rc, out, err = self.run_plan('Alpha\th1\ta\tw\nAlpha\th2\tb\tw\n')
        self.assertEqual(rc, 0, err)
        heavy = [(s['shard'], s['variants']) for s in json.loads(out)['include'] if s['profile'] == 'heavy']
        self.assertEqual(heavy, [('a', 'h1'), ('b', 'h2')])

    def test_a_heavy_row_of_a_sharded_model_missing_from_the_table_is_refused(self):
        rc, _, err = self.run_plan('Alpha\th1\ta\tw\n')
        self.assertEqual(rc, 2)
        self.assertIn('Alpha/h2', err)

    def test_a_row_listed_twice_or_not_heavy_is_refused(self):
        self.assertEqual(self.run_plan('Alpha\th1\ta\tw\nAlpha\th1\tb\tw\nAlpha\th2\ta\tw\n')[0], 2)
        self.assertEqual(self.run_plan('Alpha\th1\ta\tw\nAlpha\th2\ta\tw\nAlpha\tcode\ta\tw\n')[0], 2)

    def test_a_shard_whose_budgets_sum_over_the_job_cap_is_refused_and_one_row_at_the_hosted_limit_is_not(self):
        rc, _, err = self.run_plan('Alpha\th1\ta\tw\nAlpha\th2\ta\tw\n')   # two 18000 s defaults in one job: 36000 s > the 350 min job
        self.assertEqual(rc, 2)
        self.assertIn('summed budgets', err)
        self.assertEqual(self.run_plan('Alpha\th1\ta\tw\nAlpha\th2\tb\tw\n')[0], 0)

    def test_real_directivereceipt_heavy_rows_all_have_a_shard_and_the_shards_fit_the_job(self):
        p = subprocess.run([sys.executable, SCRIPT, '--event', 'schedule'], capture_output=True, text=True)
        self.assertEqual(p.returncode, 0, p.stderr)
        held = [v for s in json.loads(p.stdout)['include'] if s['profile'] == 'heavy' and s['module'] == 'DirectiveReceipt' for v in s['variants'].split('|')]
        rows = [l.split('\t') for l in open(os.path.join(HERE, 'models.tsv')) if l.strip() and not l.startswith('#')]
        self.assertEqual(sorted(held), sorted(c[2] for c in rows if c[0] == 'DirectiveReceipt' and c[5] == 'heavy'))


if __name__ == '__main__':
    unittest.main()
