"""Pins for ci.yml's merge-queue dedupe of release-* pushes: when may a push skip the test jobs, and what the skipped jobs post.

A push to release-* may skip the test jobs only when exactly one merge_group run of ci.yml for the SAME head sha exists and it
completed with conclusion success; every other answer (wrong sha, wrong event, wrong workflow, failed, running, two runs, an API
error, garbage, empty) must run the tests. The step's own shell block is extracted from ci.yml and executed against a fake `gh`
that replays recorded JSON, so these pins cannot drift from what the workflow runs. The structure pins read the job blocks: every
test job must honour skip_tests, every required single-instance job must rename itself when skipped (a skipped check named like a
required context SATISFIES it), and static-gates and forge-tests must keep running."""
from pathlib import Path
import json
import os
import re
import shutil
import stat
import subprocess
import tempfile
import unittest

ROOT = Path(__file__).resolve().parent.parent
WORKFLOW = ROOT / ".github" / "workflows" / "ci.yml"

SHA = "de5b248f13aaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
OTHER = "0123456789abcdef0123456789abcdef01234567"
CI = ".github/workflows/ci.yml"


def run(sha=SHA, event="merge_group", path=CI, status="completed", conclusion="success", name="CI"):
    return {"id": 45474357274, "name": name, "event": event, "path": path, "status": status, "conclusion": conclusion,
            "head_sha": sha, "run_attempt": 1}


def answer(*runs):
    return json.dumps({"total_count": len(runs), "workflow_runs": list(runs)})


def step_block(workflow_text, step_id):
    """The `run: |` body of the step with `id: <step_id>`, de-indented."""
    lines = workflow_text.splitlines()
    ident = next(i for i, line in enumerate(lines) if line.strip() == f"id: {step_id}")
    start = next(i for i in range(ident, len(lines)) if lines[i].strip() == "run: |")
    indent = len(lines[start + 1]) - len(lines[start + 1].lstrip())
    body = []

    for line in lines[start + 1:]:
        if line.strip() and len(line) - len(line.lstrip()) < indent:
            break
        body.append(line[indent:] if line.strip() else "")

    return "\n".join(body) + "\n"


def jobs(workflow_text):
    """job id -> its text block, split on the two-space job keys under `jobs:`."""
    text = workflow_text[workflow_text.index("\njobs:\n"):]
    keys = list(re.finditer(r"^  ([a-z0-9-]+):\s*$", text, re.M))
    return {m.group(1): text[m.start():(keys[i + 1].start() if i + 1 < len(keys) else len(text))] for i, m in enumerate(keys)}


class LookupTest(unittest.TestCase):
    """The push-dedupe step, executed. `lookup(...)` returns (skip, skip_tests, gh calls)."""
    workflow_text = None

    @classmethod
    def setUpClass(cls):
        cls.workflow_text = WORKFLOW.read_text()

    def setUp(self):
        self.dir = Path(tempfile.mkdtemp(prefix="ci-push-dedupe-"))
        gh = self.dir / "gh"
        gh.write_text('#!/bin/bash\n'
                      'echo "$*" >> "$FAKE_GH_LOG"\n'
                      'if [ "$FAKE_GH_MODE" = error ]; then echo "HTTP 502" >&2; exit 1; fi\n'
                      'case "$*" in *actions/runs*) cat "$FAKE_GH_JSON" ;; esac\n')
        gh.chmod(gh.stat().st_mode | stat.S_IEXEC)

    def tearDown(self):
        shutil.rmtree(self.dir, ignore_errors=True)

    def lookup(self, body, event="push", branch="release-1.0.0-rc6", sha=SHA, mode="ok", text=None):
        script = self.dir / "step.sh"
        script.write_text(step_block(text or self.workflow_text, "lookup"))
        (self.dir / "answer.json").write_text(body)
        out = self.dir / "github-output"
        out.write_text("")
        log = self.dir / "gh-calls"
        log.write_text("")
        env = dict(os.environ, PATH=f"{self.dir}:{os.environ['PATH']}", GH_TOKEN="t", EVENT=event, BRANCH=branch, SHA=sha,
                   REPO="o/r", OWNER="o", GITHUB_OUTPUT=str(out), FAKE_GH_JSON=str(self.dir / "answer.json"),
                   FAKE_GH_LOG=str(log), FAKE_GH_MODE=mode)
        done = subprocess.run(["bash", "-e", str(script)], env=env, capture_output=True, text=True, timeout=60)
        self.assertEqual(done.returncode, 0, done.stderr + done.stdout)
        values = dict(line.split("=", 1) for line in out.read_text().splitlines())
        return values["skip"], values["skip_tests"], log.read_text()

    def assertRuns(self, body, **kw):
        skip, skip_tests, _ = self.lookup(body, **kw)
        self.assertEqual((skip, skip_tests), ("false", "false"), f"{kw}: {body}")

    def test_match_skips_the_tests_and_nothing_else(self):
        skip, skip_tests, calls = self.lookup(answer(run()))
        self.assertEqual((skip, skip_tests), ("false", "true"))
        self.assertIn(f"head_sha={SHA}", calls)
        self.assertIn("event=merge_group", calls)

    def test_match_among_runs_of_other_workflows_of_the_same_sha(self):
        other = run(path=".github/workflows/changelog.yml", name="Changelog fragment")
        self.assertEqual(self.lookup(answer(other, run(), run(event="push")))[:2], ("false", "true"))

    def test_wrong_sha(self):
        self.assertRuns(answer(run(sha=OTHER)))

    def test_event_push(self):
        self.assertRuns(answer(run(event="push")))

    def test_event_pull_request(self):
        self.assertRuns(answer(run(event="pull_request")))

    def test_other_workflow(self):
        self.assertRuns(answer(run(path=".github/workflows/changelog.yml", name="Changelog fragment")))

    def test_failed(self):
        self.assertRuns(answer(run(conclusion="failure")))

    def test_cancelled(self):
        self.assertRuns(answer(run(conclusion="cancelled")))

    def test_in_progress(self):
        self.assertRuns(answer(run(status="in_progress", conclusion=None)))

    def test_success_conclusion_on_a_run_not_completed_is_not_trusted(self):
        # GitHub never reports this pair; the check is the stated rule (completed AND success), so it is pinned on its own
        self.assertRuns(answer(run(status="in_progress", conclusion="success")))

    def test_queued(self):
        self.assertRuns(answer(run(status="queued", conclusion=None)))

    def test_two_runs_one_failed_one_success_is_ambiguous(self):
        self.assertRuns(answer(run(conclusion="failure"), run()))

    def test_two_successful_runs_are_ambiguous(self):
        self.assertRuns(answer(run(), run()))

    def test_api_error(self):
        self.assertRuns(answer(run()), mode="error")

    def test_empty(self):
        self.assertRuns(answer())

    def test_garbage_answer(self):
        self.assertRuns("<html>502</html>")

    def test_answer_without_runs_key(self):
        self.assertRuns('{"message":"Not Found"}')

    def test_answer_is_not_an_object(self):
        self.assertRuns('"x"')

    def test_main_branch_never_looks_up_the_queue(self):
        skip, skip_tests, calls = self.lookup(answer(run()), branch="main")
        self.assertEqual((skip, skip_tests), ("false", "false"))
        self.assertNotIn("actions/runs", calls)

    def test_feature_branch_never_looks_up_the_queue(self):
        skip, skip_tests, calls = self.lookup(answer(run()), branch="feature/x")
        self.assertEqual(skip_tests, "false")
        self.assertNotIn("actions/runs", calls)
        self.assertIn("pulls", calls)

    def test_overhaul_branch_never_looks_up_the_queue(self):
        self.assertRuns(answer(run()), branch="overhaul/x")

    def test_non_push_events_never_skip_tests(self):
        for event in ("pull_request", "merge_group", "workflow_dispatch"):
            skip, skip_tests, calls = self.lookup(answer(run()), event=event)
            self.assertEqual((skip, skip_tests), ("false", "false"), event)
            self.assertNotIn("actions/runs", calls)

    def test_a_release_push_is_never_skipped_whole(self):
        self.assertEqual(self.lookup(answer(run()))[0], "false")

    def test_the_other_release_branches_use_the_lookup(self):
        self.assertEqual(self.lookup(answer(run()), branch="release-1.0.0-rc7")[:2], ("false", "true"))


class StructureTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.text = WORKFLOW.read_text()
        cls.jobs = jobs(cls.text)

    TEST_JOBS = ["test-group", "build-and-test", "ember-shard", "consensus-shard", "quarantine", "stub-suites"]
    KEEPS_RUNNING = ["static-gates", "forge-tests"]
    RENAMES = {"build-and-test": "merge queue tested this commit", "stub-suites": "merge queue tested this commit"}
    # Required contexts of ruleset 26557358 that a skipped job must never post under (ember/consensus matrix jobs post their template)
    REQUIRED = ["build-and-test", "forge-tests", "stub-suites"]

    def header(self, job):
        return re.split(r"^    steps:", self.jobs[job], flags=re.M)[0]

    def test_every_test_job_honours_skip_tests(self):
        for job in self.TEST_JOBS:
            with self.subTest(job=job):
                self.assertRegex(self.header(job), r"if:.*needs\.push-dedupe\.outputs\.skip_tests != 'true'")
                self.assertRegex(self.header(job), r"if:.*needs\.push-dedupe\.outputs\.skip != 'true'")

    def test_jobs_that_keep_running_do_not_read_skip_tests(self):
        for job in self.KEEPS_RUNNING:
            with self.subTest(job=job):
                self.assertNotIn("push-dedupe.outputs.skip_tests", self.jobs[job])
                self.assertIn("needs.push-dedupe.outputs.skip != 'true'", self.header(job))

    def test_forge_tests_keeps_its_push_only_cache_steps(self):
        block = self.jobs["forge-tests"]
        self.assertEqual(block.count("github.event_name == 'push'"), 3)
        self.assertIn("actions/cache/save@v4", block)

    def test_required_single_instance_jobs_rename_when_skipped(self):
        for job in self.REQUIRED:
            with self.subTest(job=job):
                name = re.search(r"^    name: (.*)$", self.header(job), re.M).group(1)
                self.assertRegex(name, rf"skip == 'true' && '{job} \(duplicate push run, skipped\)'")
                if job in self.RENAMES:
                    self.assertRegex(name, rf"skip_tests == 'true' && '{job} \({self.RENAMES[job]}, skipped\)'")
                self.assertTrue(name.rstrip(" }").endswith(f"|| '{job}'"), name)

    def test_matrix_jobs_post_templates_no_required_context_uses(self):
        for job, template in (("test-group", "test-group-${{ matrix.group }}"), ("ember-shard", "ember-shard-${{ matrix.shard }}"),
                              ("consensus-shard", "consensus-shard-${{ matrix.shard }}")):
            with self.subTest(job=job):
                self.assertIn(f"    name: {template}\n", self.header(job))

    def test_build_and_test_still_runs_always_and_needs_its_gates(self):
        header = self.header("build-and-test")
        self.assertIn("if: always() &&", header)
        self.assertIn("needs: [push-dedupe, static-gates, test-group]", header)

    def test_only_push_dedupe_holds_actions_read(self):
        grants = re.findall(r"^\s+actions: read\s*$", self.text, re.M)
        self.assertEqual(len(grants), 1)
        self.assertRegex(self.jobs["push-dedupe"], r"(?m)^      actions: read\s*$")

    def test_push_dedupe_publishes_both_outputs(self):
        block = self.jobs["push-dedupe"]
        self.assertIn("skip: ${{ steps.lookup.outputs.skip }}", block)
        self.assertIn("skip_tests: ${{ steps.lookup.outputs.skip_tests }}", block)


class Expression:
    """The subset of GitHub's expression language the job headers use, evaluated: `||`/`&&` return an operand, `==` compares
    different types as numbers (null and '' are 0), strings compare case-insensitively, an absent field is null."""
    TOKEN = re.compile(r"\s*(\|\||&&|==|!=|!|\(|\)|,|'(?:[^']|'')*'|[A-Za-z_][\w.*-]*)")

    def __init__(self, text, context, status):
        self.tokens, at = [], 0
        while text[at:].strip():
            m = self.TOKEN.match(text, at)
            if not m:
                raise ValueError(f"unreadable expression at {text[at:]!r}")
            self.tokens.append(m.group(1))
            at = m.end()
        self.context, self.status = context, status

    def value(self):
        result = self.either()
        if self.tokens:
            raise ValueError(f"trailing tokens {self.tokens}")
        return result

    def accept(self, token):
        return bool(self.tokens and self.tokens[0] == token and self.tokens.pop(0))

    def either(self):
        left = self.both()
        while self.accept("||"):
            right = self.both()
            left = left or right
        return left

    def both(self):
        left = self.equality()
        while self.accept("&&"):
            right = self.equality()
            left = left and right
        return left

    def equality(self):
        left = self.unary()
        while self.tokens and self.tokens[0] in ("==", "!="):
            negate = self.tokens.pop(0) == "!="
            left = self.same(left, self.unary()) != negate
        return left

    @staticmethod
    def same(a, b):
        if isinstance(a, str) and isinstance(b, str):
            return a.lower() == b.lower()

        def number(v):
            try:
                return float(v or 0)
            except ValueError:
                return float("nan")
        return a is b or number(a) == number(b)

    def unary(self):
        if self.accept("!"):
            return not self.unary()
        if self.accept("("):
            inner = self.either()
            if not self.accept(")"):
                raise ValueError("missing )")
            return inner
        token = self.tokens.pop(0)
        if token[0] == "'":
            return token[1:-1].replace("''", "'")
        if self.accept("("):
            args = []
            while not self.accept(")"):
                args.append(self.either())
                self.accept(",")
            return args[1] in (args[0] or []) if token == "contains" else self.status[token]
        return {"true": True, "false": False, "null": None}[token] if token in ("true", "false", "null") else self.lookup(token)

    def lookup(self, path):
        node = self.context
        for part in path.split("."):
            if isinstance(node, list):
                node = node if part == "*" else [item.get(part) for item in node]
            else:
                node = node.get(part) if isinstance(node, dict) else None
        return node


class Job:
    """One job header of a workflow: does it run in a given context, and under which check name?"""
    def __init__(self, ident, block):
        self.ident, self.header = ident, re.split(r"^    steps:", block, flags=re.M)[0]
        self.needs = re.findall(r"[a-z0-9-]+", self.scalar("needs") or "")

    def scalar(self, key):
        m = re.search(rf"^    {key}: (.*(?:\n      .*)*)", self.header, re.M)
        return re.sub(r"^>-\s*", "", m.group(1)).replace("\n", " ").strip() if m else None

    def outcome(self, github, dedupe, cancelled=False):
        """(runs, check name). `dedupe` is push-dedupe as `needs` shows it; every other needed job passed."""
        needs = {n: dedupe if n == "push-dedupe" else {"result": "success", "outputs": {}} for n in self.needs}
        passed = not cancelled and all(n["result"] == "success" for n in needs.values())
        status = {"always": True, "cancelled": cancelled, "success": passed, "failure": not passed and not cancelled}
        context = {"github": github, "needs": needs, "matrix": {}}
        condition = self.scalar("if") or "success()"
        condition = re.sub(r"^\$\{\{(.*)\}\}$", r"\1", condition)
        runs = bool(Expression(condition, context, status).value())
        if not re.search(r"\b(always|cancelled|success|failure)\(\)", condition):
            runs = runs and passed   # GitHub prefixes success() to a condition that calls no status function
        name = re.sub(r"\$\{\{(.*?)\}\}", lambda m: str(Expression(m.group(1), context, status).value() or ""),
                      self.scalar("name") or self.ident)
        return runs, name


def workflow_jobs(file):
    return {ident: Job(ident, block) for ident, block in jobs((WORKFLOW.parent / file).read_text()).items()}


def trigger_types(file):
    block = re.search(r"^  pull_request:\n((?:    .*\n)*)", (WORKFLOW.parent / file).read_text(), re.M).group(1)
    found = re.search(r"^    types: \[(.*)\]", block, re.M)
    return set(re.split(r",\s*", found.group(1))) if found else {"opened", "synchronize", "reopened"}


def pull_request(**fields):
    return {"event_name": "pull_request", "event": {"action": "synchronize", "pull_request": {"number": 7, **fields}}}


class DraftTest(unittest.TestCase):
    """O-1222-CI: a draft PR runs the static checks only. The draft run and the run started by `gh pr ready` have the SAME head
    sha and the PR can be enqueued before the second one posts anything, so no job of the draft run may leave a check run named
    like a required context, whatever happened to push-dedupe (a cancelled one has no outputs)."""
    # ruleset 27494155, less fragment, fragment-paths and fragment-touched, which changelog.yml and tla-pr-checks.yml post
    # on drafts too, by running
    REQUIRED = {"build-and-test", "forge-tests", "stub-suites", "consensus-shard-1", "consensus-shard-2",
                *(f"ember-shard-{n}" for n in range(1, 7))}
    ON_DRAFTS = {"push-dedupe", "deps-prime", "static-gates"}
    SIBLINGS = ["hierarchy-review.yml", "hierarchy-runtime.yml", "s3-tests.yml"]
    RAN = {"result": "success", "outputs": {"skip": "false", "skip_tests": "false"}}
    DRAFT = pull_request(draft=True)
    READY = {"ready PR": pull_request(draft=False), "PR payload without a draft field": pull_request(),
             "merge_group": {"event_name": "merge_group", "event": {"merge_group": {"head_sha": SHA}}},
             "push": {"event_name": "push", "event": {}},
             "workflow_dispatch": {"event_name": "workflow_dispatch", "event": {"inputs": None}}}

    def test_a_draft_runs_the_static_checks_only(self):
        found = {ident for ident, job in workflow_jobs("ci.yml").items() if job.outcome(self.DRAFT, self.RAN)[0]}
        self.assertEqual(found, self.ON_DRAFTS)

    def test_no_job_of_a_draft_run_posts_a_required_context(self):
        dedupes = [self.RAN] + [{"result": r, "outputs": {}} for r in ("failure", "cancelled", "skipped")]
        for ident, job in workflow_jobs("ci.yml").items():
            for dedupe in dedupes:
                for cancelled in (False, True):
                    with self.subTest(job=ident, dedupe=dedupe, cancelled=cancelled):
                        runs, name = job.outcome(self.DRAFT, dedupe, cancelled)
                        self.assertNotIn(name, self.REQUIRED)
                        self.assertTrue(ident in self.ON_DRAFTS or not runs, "runs on a draft")
                        # a job skipped by its `if:` posts its unexpanded name (observed on #4321)
                        self.assertNotIn(job.scalar("name") or ident, self.REQUIRED)

    def test_every_other_event_runs_every_job_under_its_own_name(self):
        for event, github in self.READY.items():
            for ident, job in workflow_jobs("ci.yml").items():
                with self.subTest(event=event, job=ident):
                    runs, name = job.outcome(github, self.RAN)
                    self.assertTrue(runs)
                    if "matrix." not in name and "matrix." not in (job.scalar("name") or ""):
                        self.assertEqual(name, ident)

    def test_the_required_names_are_the_ones_ci_yml_posts(self):
        ci = WORKFLOW.read_text()
        posted = {"build-and-test", "forge-tests", "stub-suites"}
        for ident in ("ember-shard", "consensus-shard"):
            shards = re.search(r"^        shard: \[(.*)\]", jobs(ci)[ident], re.M).group(1)
            posted |= {f"{ident}-{n}" for n in re.split(r",\s*", shards)}
        self.assertEqual(posted, self.REQUIRED)

    def test_marking_a_pr_ready_starts_the_run_the_draft_skipped(self):
        for file in ["ci.yml", *self.SIBLINGS]:
            with self.subTest(file=file):
                self.assertLessEqual({"opened", "synchronize", "reopened", "ready_for_review"}, trigger_types(file))

    def test_sibling_workflows_skip_drafts_and_nothing_else(self):
        # `selection` takes seconds and runs on every PR, draft or not (#1662, HierarchySelectionWorkflowTest)
        on_drafts = {"selection"}
        labels = [{"name": "run-hierarchy"}]
        for file in self.SIBLINGS:
            for ident, job in workflow_jobs(file).items():
                with self.subTest(file=file, job=ident):
                    self.assertEqual(job.outcome(pull_request(draft=True, labels=labels), self.RAN)[0], ident in on_drafts)
                    self.assertTrue(job.outcome(pull_request(draft=False, labels=labels), self.RAN)[0])
                    self.assertTrue(job.outcome(self.READY["push"], self.RAN)[0])
                    self.assertTrue(job.outcome(self.READY["workflow_dispatch"], self.RAN)[0])

    def test_a_draft_run_never_cancels_the_full_run_of_the_same_pr(self):
        # `git push && gh pr ready`: the two runs can be created in either order, and a late draft run sharing the group would
        # cancel the full one and leave the ready PR blocked with nothing running
        def group(file, github):
            text = re.search(r"^concurrency:\n  group: (.*)$", (WORKFLOW.parent / file).read_text(), re.M).group(1)
            return re.sub(r"\$\{\{(.*?)\}\}", lambda m: str(Expression(m.group(1), {"github": github}, {}).value() or ""), text)

        for file in ("ci.yml", "hierarchy-review.yml"):
            with self.subTest(file=file):
                prefix = {"ci.yml": "ci", "hierarchy-review.yml": "hierarchy-review"}[file]
                self.assertEqual(group(file, pull_request(draft=False)), f"{prefix}-7")
                self.assertEqual(group(file, pull_request(draft=True)), f"{prefix}-7-draft")
                self.assertEqual(group(file, {"event_name": "merge_group", "sha": SHA, "event": {}}), f"{prefix}-{SHA}")


class ScopeTest(unittest.TestCase):
    """The push-dedupe `scope` step, executed. `light` is true only for a pull request whose head and base are both
    this repository and which does not carry `full-ci`; every other event and every unreadable answer runs the tests. It reads
    the pull request from the API, not the event payload, so that re-running a run sees a label added after it started."""

    def setUp(self):
        self.dir = Path(tempfile.mkdtemp(prefix="ci-scope-"))
        self.addCleanup(shutil.rmtree, self.dir, True)
        gh = self.dir / "gh"
        gh.write_text('#!/bin/bash\n'
                      'echo "$*" >> "$FAKE_GH_LOG"\n'
                      'if [ "$FAKE_GH_MODE" = error ]; then cat "$FAKE_GH_JSON"; echo "HTTP 502" >&2; exit 1; fi\n'
                      'cat "$FAKE_GH_JSON"\n')
        gh.chmod(gh.stat().st_mode | stat.S_IEXEC)

    def light(self, body, event="pull_request", mode="ok"):
        script = self.dir / "step.sh"
        script.write_text(step_block(WORKFLOW.read_text(), "scope"))
        (self.dir / "answer.json").write_text(body)
        out = self.dir / "github-output"
        out.write_text("")
        env = dict(os.environ, PATH=f"{self.dir}:{os.environ['PATH']}", GH_TOKEN="t", EVENT=event, REPO="o/r", PR="7",
                   GITHUB_OUTPUT=str(out), FAKE_GH_JSON=str(self.dir / "answer.json"),
                   FAKE_GH_LOG=str(self.dir / "gh-calls"), FAKE_GH_MODE=mode)
        done = subprocess.run(["bash", "-e", str(script)], env=env, capture_output=True, text=True, timeout=60)
        self.assertEqual(done.returncode, 0, done.stderr + done.stdout)
        return dict(line.split("=", 1) for line in out.read_text().splitlines())["light"]

    @staticmethod
    def pr(head="o/r", base="o/r", labels=()):
        return json.dumps({"head": {"repo": head and {"full_name": head}}, "base": {"repo": {"full_name": base}},
                           "labels": [{"name": name} for name in labels]})

    def test_a_pull_request_from_this_repository_is_light(self):
        self.assertEqual(self.light(self.pr(labels=["bug", "run-heavy"])), "true")
        self.assertIn("repos/o/r/pulls/7", (self.dir / "gh-calls").read_text())

    def test_the_label_full_ci_runs_everything(self):
        self.assertEqual(self.light(self.pr(labels=["bug", "full-ci"])), "false")

    def test_a_fork_runs_everything(self):
        self.assertEqual(self.light(self.pr(head="someone/r")), "false")

    def test_a_base_in_another_repository_runs_everything(self):
        self.assertEqual(self.light(self.pr(head="someone/r", base="someone/r")), "false")

    def test_other_events_run_everything(self):
        for event in ("merge_group", "push", "workflow_dispatch", "schedule", ""):
            with self.subTest(event=event):
                self.assertEqual(self.light(self.pr(), event=event), "false")

    def test_an_unreadable_origin_runs_everything(self):
        deleted_fork = self.pr(head=None)
        no_labels = json.dumps({"head": {"repo": {"full_name": "o/r"}}, "base": {"repo": {"full_name": "o/r"}}})
        for body in ("", "<html>502</html>", '"x"', '{"message":"Not Found"}', deleted_fork, no_labels):
            with self.subTest(body=body):
                self.assertEqual(self.light(body), "false")

    def test_a_failed_call_runs_everything_whatever_it_printed(self):
        self.assertEqual(self.light(self.pr(), mode="error"), "false")


class LightRunTest(unittest.TestCase):
    """What a light run does to each job: no test step runs, every required name still posts success with a line saying why,
    and the checks that exist only on a pull request keep running."""
    GUARD = "needs.push-dedupe.outputs.no_tests != 'true'"
    OWN_GUARD = {"build-and-test": "needs.push-dedupe.outputs.light != 'true'",   # its groups run on a documentation change
                 "stub-suites": "needs.push-dedupe.outputs.docs_only != 'true'"}  # the steps a light run keeps
    WHY = "Say why nothing is tested here"
    REPORT_WHY = ["build-and-test", "forge-tests", "stub-suites", "ember-shard", "consensus-shard"]
    KEPT = {"stub-suites": {"Checkout code", "Tools the suites use", "Integration test lint", "Flake allow-list does not grow",
                            "No .temper paths in the PR"},
            "build-and-test": {"Static gates and every test group passed"}}

    @classmethod
    def setUpClass(cls):
        cls.jobs = jobs(WORKFLOW.read_text())

    def steps(self, job):
        found = re.split(r"^      - ", self.jobs[job], flags=re.M)[1:]
        return {re.match(r"name: (.*)", step).group(1): step for step in found}

    def test_the_verdict_is_published_from_the_live_pull_request(self):
        block = self.jobs["push-dedupe"]
        self.assertIn("light: ${{ steps.scope.outputs.light }}", block)
        self.assertIn("PR: ${{ github.event.pull_request.number }}", block)

    def test_every_other_step_of_a_reporting_job_is_skipped_by_one_switch(self):
        for job in self.REPORT_WHY:
            switch = "light" if job == "build-and-test" else "no_tests"
            for name, step in self.steps(job).items():
                condition = re.search(r"^        if: (.*)$", step, re.M)
                condition = condition.group(1) if condition else ""
                with self.subTest(job=job, step=name):
                    if name == self.WHY:
                        self.assertEqual(condition, f"needs.push-dedupe.outputs.{switch} == 'true'")
                        self.assertIn("::notice::", step)
                    elif name in self.KEPT.get(job, set()):
                        self.assertNotIn("outputs.light", condition)
                        self.assertNotIn("outputs.no_tests", condition)
                        if job == "stub-suites":
                            self.assertIn(self.OWN_GUARD[job], condition)
                    else:
                        self.assertIn(self.OWN_GUARD[job] if job == "build-and-test" else self.GUARD, condition)
            self.assertIn(self.WHY, self.steps(job))
            self.assertLessEqual(self.KEPT.get(job, set()), set(self.steps(job)))

    def test_no_tests_is_true_for_either_reason_and_a_missing_answer_runs_everything(self):
        expression = re.search(r"^      no_tests: \$\{\{(.*)\}\}$", self.jobs["push-dedupe"], re.M).group(1)
        for docs, light, expected in (("true", "false", True), ("false", "true", True), ("true", "true", True),
                                      ("false", "false", False), ("", "", False), (None, None, False)):
            steps = {"docs": {"outputs": {"docs_only": docs}}, "scope": {"outputs": {"light": light}}}
            with self.subTest(docs=docs, light=light):
                self.assertIs(bool(Expression(expression, {"steps": steps}, {}).value()), expected)

    def test_the_line_names_the_reason(self):
        for job in ("forge-tests", "stub-suites", "ember-shard", "consensus-shard"):
            step = self.steps(job)[self.WHY]
            message = re.search(r"\$\{\{(.*?)\}\}", step).group(1)
            for docs, word in (("true", "documentation only"), ("false", "label full-ci")):
                context = {"needs": {"push-dedupe": {"outputs": {"docs_only": docs}}}}
                with self.subTest(job=job, docs=docs):
                    self.assertIn(word, Expression(message, context, {}).value())

    def test_every_required_name_is_posted_under_every_verdict(self):
        for docs in ("false", "true"):
            for light in ("false", "true"):
                dedupe = {"result": "success", "outputs": {"skip": "false", "skip_tests": "false", "docs_only": docs,
                                                           "light": light}}
                outcomes = {i: j.outcome(pull_request(draft=False), dedupe) for i, j in workflow_jobs("ci.yml").items()}
                skipped = {i for i, (runs, _) in outcomes.items() if not runs}
                with self.subTest(docs=docs, light=light):
                    self.assertLessEqual(skipped, {"test-group", "quarantine"})
                    for name in ("build-and-test", "forge-tests", "stub-suites"):
                        self.assertEqual(outcomes[name], (True, name))

    def test_a_required_job_is_never_skipped_for_a_light_run(self):
        for ident, block in self.jobs.items():
            condition = re.search(r"(?m)^    if: .*$", block)
            if condition and re.search(r"outputs\.(light|no_tests)", condition.group()):
                with self.subTest(job=ident):
                    self.assertEqual(ident, "test-group")

    def test_the_test_groups_are_skipped_whole(self):
        dedupe = {"result": "success", "outputs": {"skip": "false", "skip_tests": "false", "light": "true"}}
        outcomes = {i: j.outcome(pull_request(draft=False), dedupe) for i, j in workflow_jobs("ci.yml").items()}
        self.assertEqual({i for i, (runs, _) in outcomes.items() if not runs}, {"test-group"})

    def test_static_gates_and_quarantine_do_not_read_the_verdict(self):
        for job in ("static-gates", "quarantine", "deps-prime"):
            with self.subTest(job=job):
                self.assertNotIn("outputs.light", self.jobs[job])
                self.assertNotIn("outputs.no_tests", self.jobs[job])

    def gate(self, static, groups, light):
        """build-and-test's verdict step, executed with the expressions filled in."""
        step = self.steps("build-and-test")["Static gates and every test group passed"]
        script = step_block("id: gate\n" + step, "gate")
        for expression, value in (("needs.static-gates.result", static), ("needs.test-group.result", groups),
                                  ("needs.push-dedupe.outputs.light", light)):
            script = script.replace("${{ " + expression + " }}", value)
        self.assertNotIn("${{", script)
        return subprocess.run(["bash", "-e", "-c", script], capture_output=True, timeout=60).returncode == 0

    def test_build_and_test_accepts_skipped_groups_on_a_light_run_only(self):
        self.assertTrue(self.gate("success", "success", "false"))
        self.assertTrue(self.gate("success", "skipped", "true"))
        for static, groups, light in (("success", "skipped", "false"), ("success", "skipped", ""), ("failure", "skipped", "true"),
                                      ("skipped", "skipped", "true"), ("success", "failure", "true"),
                                      ("success", "cancelled", "true"), ("success", "failure", "false")):
            with self.subTest(static=static, groups=groups, light=light):
                self.assertFalse(self.gate(static, groups, light))


if __name__ == "__main__":
    unittest.main()
