"""Pins for the documentation-only shortcut: the cluster, consensus and simulator jobs are skipped only when EVERY file changed
against the commit the change is merged onto is documentation. Anything unknown runs everything. The verdict is computed by
tools/ci/docs-only.py over real git repositories here; the workflow pins read ci.yml."""
from pathlib import Path
import importlib.util
import os
import re
import subprocess
import sys
import tempfile
import unittest

sys.path.insert(0, str(Path(__file__).resolve().parent))
from test_ci_push_dedupe import DraftTest, WORKFLOW, jobs, pull_request, workflow_jobs  # noqa: E402

SCRIPT = Path(__file__).resolve().parent / "ci" / "docs-only.py"
SPEC = importlib.util.spec_from_file_location("docs_only", SCRIPT)
docs = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(docs)


class VerdictTest(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.repo = Path(temp.name)
        self.git("init", "-q", "-b", "main")
        self.base = self.commit({"README.md": "r\n", "aether/node/Node.java": "class Node {}\n" * 20})

    def git(self, *args):
        return subprocess.run(["git", "-C", str(self.repo), "-c", "user.name=t", "-c", "user.email=t@localhost", *args],
                              check=True, capture_output=True, text=True).stdout.strip()

    def commit(self, write=None, remove=()):
        for path, text in (write or {}).items():
            (self.repo / path).parent.mkdir(parents=True, exist_ok=True)
            (self.repo / path).write_text(text)
        for path in remove:
            (self.repo / path).unlink()
        self.git("add", "-A")
        self.git("commit", "-q", "--allow-empty", "-m", "c")
        return self.git("rev-parse", "HEAD")

    def verdict(self, base, event="merge_group"):
        return docs.docs_only(event, base, self.repo)

    def test_documentation_only(self):
        self.commit({"README.md": "new\n", "changelog.d/1.md": "x\n", "aether/docs/reference/management-api.md": "x\n",
                     "docs/a/b.md": "x\n", "core/docs/c.md": "x\n", "jbct/docs/d.md": "x\n"})
        self.assertTrue(self.verdict(self.base))

    def test_documentation_plus_one_code_file(self):
        self.commit({"docs/a.md": "x\n", "aether/node/Node.java": "changed\n"})
        self.assertFalse(self.verdict(self.base))

    def test_code_renamed_to_documentation(self):
        self.commit({"docs/Node.md": "class Node {}\n" * 20}, remove=["aether/node/Node.java"])
        self.assertFalse(self.verdict(self.base))

    def test_documentation_renamed_to_code(self):
        self.commit({"aether/node/Readme.java": "r\n"}, remove=["README.md"])
        self.assertFalse(self.verdict(self.base))

    def test_not_documentation(self):
        for path in ("aether/node/src/test/resources/docs/a.md", "docs/src/a.md", "docs/tools/a.md", "tools/a.md",
                     ".github/a.md", "aether/aether-stream/README.md", "aether/tests/integration/a.md",
                     "aether/docs/a.sh", "aether/docs/a.MD", "changelog.d/.gitkeep", "pom.xml"):
            with self.subTest(path=path):
                self.assertFalse(docs.is_documentation(path))

    def test_empty_change(self):
        self.commit()
        self.assertFalse(self.verdict(self.base))

    def test_unknown_base_runs_everything(self):
        self.commit({"docs/a.md": "x\n"})
        for base in ("", "0" * 40, "no-such-ref"):
            with self.subTest(base=base):
                self.assertFalse(self.verdict(base))

    def test_other_events_run_everything(self):
        self.commit({"docs/a.md": "x\n"})
        for event in ("push", "workflow_dispatch", "schedule", ""):
            with self.subTest(event=event):
                self.assertFalse(self.verdict(self.base, event))

    def test_merge_group_with_a_code_change_in_front_judges_this_entry_alone(self):
        front = self.commit({"aether/node/Node.java": "changed\n"})
        self.commit({"docs/a.md": "x\n"})
        self.assertTrue(self.verdict(front))
        self.assertFalse(self.verdict(self.base))

    def test_pull_request_is_judged_against_the_first_parent_of_its_merge_commit(self):
        self.git("checkout", "-q", "-b", "pr")
        self.commit({"docs/a.md": "x\n"})
        self.git("checkout", "-q", "main")
        self.commit({"aether/node/Node.java": "moved on\n"})
        self.git("merge", "-q", "--no-ff", "-m", "m", "pr")
        self.assertTrue(self.verdict("", "pull_request"))

    def test_pull_request_checkout_that_is_not_a_merge_commit_runs_everything(self):
        self.commit({"aether/node/Node.java": "changed\n"})
        self.commit({"docs/a.md": "x\n"})
        self.assertFalse(self.verdict("", "pull_request"))

    def test_the_script_writes_the_step_output(self):
        self.commit({"docs/a.md": "x\n"})
        out = self.repo / "out"
        env = {**os.environ, "EVENT": "merge_group", "BASE_SHA": self.base, "GITHUB_OUTPUT": str(out)}
        subprocess.run([sys.executable, "-I", "-B", str(SCRIPT)], cwd=self.repo, env=env, check=True, capture_output=True)
        self.assertEqual(out.read_text(), "docs_only=true\n")


class WorkflowTest(unittest.TestCase):
    SKIPPED_WHOLE = {"quarantine"}  # not a required context
    GUARDED = ("forge-tests", "stub-suites", "ember-shard", "consensus-shard")
    GUARD = "needs.push-dedupe.outputs.no_tests != 'true'"   # true for documentation or a light run
    PULL_REQUEST_CHECKS = {"Checkout code", "Tools the suites use", "Integration test lint", "Flake allow-list does not grow",
                           "No .temper paths in the PR"}  # stub-suites: skipped for documentation, run when light
    DOCS = {"result": "success", "outputs": {"skip": "false", "skip_tests": "false", "docs_only": "true"}}
    EVENTS = {"pull_request": pull_request(draft=False),
              "merge_group": {"event_name": "merge_group", "event": {"merge_group": {}}}}

    def setUp(self):
        self.jobs = jobs(WORKFLOW.read_text())

    def test_a_documentation_change_skips_only_the_job_no_context_requires(self):
        for event, github in self.EVENTS.items():
            outcomes = {ident: job.outcome(github, self.DOCS) for ident, job in workflow_jobs("ci.yml").items()}
            with self.subTest(event=event):
                self.assertEqual({i for i, (runs, _) in outcomes.items() if not runs}, self.SKIPPED_WHOLE)

    def test_a_required_job_is_never_skipped_for_documentation(self):
        # GitHub does not evaluate the `name:` expression of a job skipped by `if:`, so the required context never reports
        for ident, block in self.jobs.items():
            condition = re.search(r"(?m)^    if: .*$", block)
            if condition and "docs_only" in condition.group():
                with self.subTest(job=ident):
                    self.assertIn(ident, self.SKIPPED_WHOLE)

    def test_guarded_jobs_start_and_every_step_of_theirs_is_guarded(self):
        for job in self.GUARDED:
            steps = re.split(r"^      - ", self.jobs[job], flags=re.M)[1:]
            self.assertGreater(len(steps), 5)
            for step in steps:
                name = step.splitlines()[0].removeprefix("name: ")
                if name == "Say why nothing is tested here":
                    continue
                guard = self.GUARD
                if job == "stub-suites" and name in self.PULL_REQUEST_CHECKS:
                    guard = "needs.push-dedupe.outputs.docs_only != 'true'"
                with self.subTest(job=job, step=name):
                    self.assertRegex(step, rf"(?m)^        if: .*{re.escape(guard)}")

    def test_no_other_job_reads_the_verdict(self):
        readers = {ident for ident, block in self.jobs.items() if "push-dedupe.outputs.docs_only" in block}
        self.assertEqual(readers, self.SKIPPED_WHOLE | set(self.GUARDED))

    def test_push_dedupe_publishes_the_verdict_and_cannot_fail_on_it(self):
        block = self.jobs["push-dedupe"]
        self.assertIn("docs_only: ${{ steps.docs.outputs.docs_only }}", block)
        self.assertEqual(block.count("continue-on-error: true"), 2)
        self.assertIn("run: python3 -I -B tools/ci/docs-only.py", block)

    def test_static_gates_runs_these_pins(self):
        self.assertIn("-p test_ci_docs_only.py", self.jobs["static-gates"])


if __name__ == "__main__":
    unittest.main()
