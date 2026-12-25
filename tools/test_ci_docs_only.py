"""Pins for the documentation-only shortcut: the cluster, consensus and simulator jobs run no test only when EVERY file changed
against the commit the change is merged onto is documentation. Anything unknown runs everything. The verdict is computed by
tools/ci/docs-only.py over real git repositories here; the workflow pins read ci.yml."""
from pathlib import Path
import importlib.util
import itertools
import os
import re
import subprocess
import sys
import tempfile
import unittest

sys.path.insert(0, str(Path(__file__).resolve().parent))
from test_ci_push_dedupe import WORKFLOW, jobs, pull_request, step_block, workflow_jobs  # noqa: E402

SCRIPT = Path(__file__).resolve().parent / "ci" / "docs-only.py"
SPEC = importlib.util.spec_from_file_location("docs_only", SCRIPT)
docs = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(docs)
GROUPS_SPEC = importlib.util.spec_from_file_location("ci_test_groups", SCRIPT.parent.parent / "ci-test-groups.py")
groups = importlib.util.module_from_spec(GROUPS_SPEC)
GROUPS_SPEC.loader.exec_module(groups)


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
    # the contexts of ci.yml the branch rule of the release branch requires, as data
    REQUIRED = ("build-and-test", "forge-tests", "stub-suites",
                "ember-shard-1", "ember-shard-2", "ember-shard-3", "ember-shard-4", "ember-shard-5", "ember-shard-6",
                "consensus-shard-1", "consensus-shard-2")
    GUARD = "needs.push-dedupe.outputs.no_tests != 'true'"   # true for documentation or a light run
    PULL_REQUEST_CHECKS = {"Checkout code", "Tools the suites use", "Integration test lint", "Flake allow-list does not grow",
                           "No .temper paths in the PR"}  # stub-suites: skipped for documentation, run when light
    DOCS = {"result": "success", "outputs": {"skip": "false", "skip_tests": "false", "docs_only": "true"}}
    EVENTS = {"pull_request": pull_request(draft=False),
              "merge_group": {"event_name": "merge_group", "event": {"merge_group": {}}}}

    def setUp(self):
        self.jobs = jobs(WORKFLOW.read_text())

    def posted(self, github, verdicts):
        """The check names a run reports as having run or been skipped. A job skipped by `if:` posts its `name:` unexpanded."""
        names = []
        for ident, job in workflow_jobs("ci.yml").items():
            runs, name = job.outcome(github, {"result": "success", "outputs": verdicts})
            if not runs:
                names.append(job.scalar("name") or ident)
            elif ident.endswith("-shard"):
                shards = re.search(r"^        shard: \[(.*)\]", self.jobs[ident], re.M).group(1)
                names += [f"{ident}-{n}" for n in re.split(r",\s*", shards)]
            else:
                names.append(name)
        return names

    def test_every_required_name_reports_whatever_the_verdicts_on_an_event_that_merges(self):
        values = ("true", "false", "")
        for event, github in self.EVENTS.items():
            # push-dedupe answers skip and skip_tests for pushes only (test_no_event_that_merges_gets_a_push_verdict)
            for docs_only, light in itertools.product(values, repeat=2):
                verdicts = {"skip": "false", "skip_tests": "false", "docs_only": docs_only, "light": light}
                with self.subTest(event=event, **verdicts):
                    self.assertEqual(set(self.REQUIRED) - set(self.posted(github, verdicts)), set())

    def test_no_event_that_merges_gets_a_push_verdict(self):
        script = step_block(WORKFLOW.read_text(), "lookup")
        for event in self.EVENTS:
            with self.subTest(event=event), tempfile.TemporaryDirectory() as tmp:
                out = Path(tmp) / "out"
                subprocess.run(["bash", "-euo", "pipefail", "-c", script], check=True, capture_output=True,
                               env={"PATH": os.environ["PATH"], "EVENT": event, "BRANCH": "release-1", "REPO": "o/r",
                                    "OWNER": "o", "SHA": "0" * 40, "GITHUB_OUTPUT": str(out)})
                self.assertEqual(out.read_text(), "skip=false\nskip_tests=false\n")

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
        self.assertEqual(readers, self.SKIPPED_WHOLE | set(self.GUARDED) | {"test-group", "build-and-test"})

    def step(self, job, name):
        return next(s for s in re.split(r"^      - ", self.jobs[job], flags=re.M)[1:] if s.startswith(f"name: {name}"))

    def test_a_documentation_change_runs_the_document_readers_and_nothing_else_in_a_test_group(self):
        full = "needs.push-dedupe.outputs.docs_only != 'true'"   # anything but 'true', an empty answer included, runs all
        for name in ("Pre-pull this group", "Record the images", "Test this group's modules", "Docker-hidden control"):
            with self.subTest(step=name):
                self.assertRegex(self.step("test-group", name), rf"(?m)^        if: .*{re.escape(full)}")
        readers = self.step("test-group", "Test the document readers")
        self.assertIn("if: needs.push-dedupe.outputs.docs_only == 'true' && steps.plan.outputs.modules != ''", readers)
        self.assertIn("-Dtest=", readers)
        self.assertIn("ci-test-groups.py docs-plan", self.step("test-group", "Plan this group"))
        self.assertIn("verify-reports $DOCS_ONLY reports", self.step("build-and-test", "Every grouped module reported"))
        self.assertIn("docs_only == 'true' && '--docs-only' || ''", self.step("build-and-test", "Every grouped module reported"))

    def test_push_dedupe_publishes_the_verdict_and_cannot_fail_on_it(self):
        block = self.jobs["push-dedupe"]
        self.assertIn("docs_only: ${{ steps.docs.outputs.docs_only }}", block)
        self.assertEqual(block.count("continue-on-error: true"), 2)
        self.assertIn("run: python3 -I -B tools/ci/docs-only.py", block)

    def test_static_gates_runs_these_pins(self):
        self.assertIn("-p test_ci_docs_only.py", self.jobs["static-gates"])


class DocReadersTest(unittest.TestCase):
    """tools/ci-doc-readers.txt is what a documentation-only change still runs. The pin is textual: a test source that names a
    document must be listed or excused. A test that walks the tree and reads documents without naming one is not seen."""

    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.tree = Path(temp.name)

    def write(self, path, text):
        (self.tree / path).parent.mkdir(parents=True, exist_ok=True)
        (self.tree / path).write_text(text)

    def test_every_test_source_that_names_a_document_is_listed_or_excused(self):
        self.assertEqual(groups.unlisted_readers(), [])

    def test_a_test_that_starts_naming_a_document_is_reported(self):
        for literal in ('"../docs/reference/a.md"', '"docs"', '"changelog.d"', '"CHANGELOG.md"', '".md"', '"aether/docs/x"'):
            with self.subTest(literal=literal):
                self.write("m/src/test/java/p/NewTest.java", f"class NewTest {{ String s = {literal}; }}\n")
                self.assertEqual(len(groups.unlisted_readers(self.tree, {"m"}, {}, {})), 1)

    def test_comments_name_no_document_and_an_excuse_covers_only_its_own_literal(self):
        self.write("m/src/test/java/p/NewTest.java", '/// reads "docs/a.md"\n// "b.md"\nString column = "docs";\n')
        excused = {("m", "NewTest"): {'"docs"'}}
        self.assertEqual(groups.unlisted_readers(self.tree, {"m"}, {}, excused), [])
        self.write("m/src/test/java/p/NewTest.java", 'String column = "docs";\nString page = "b.md";\n')
        self.assertEqual(len(groups.unlisted_readers(self.tree, {"m"}, {}, excused)), 1)

    def test_a_helper_needs_its_whole_module(self):
        self.write("m/src/test/java/p/Corpus.java", 'String root = "docs";\n')
        self.assertEqual(len(groups.unlisted_readers(self.tree, {"m"}, {"m": {"Corpus"}}, {})), 1)
        self.assertEqual(groups.unlisted_readers(self.tree, {"m"}, {"m": {"*"}}, {}), [])

    def test_every_listed_reader_exists_in_a_grouped_module(self):
        listed, excused = groups.read_doc_readers()
        grouped = {module for owner, module in groups.read_groups() if not owner.startswith("job:")}
        self.assertEqual(set(listed) - grouped, set())
        for (module, name) in [(m, n) for m, names in listed.items() for n in names if n != "*"] + list(excused):
            with self.subTest(module=module, name=name):
                self.assertTrue(list((groups.ROOT / module / "src/test/java").rglob(f"{name}.java")))

    def test_the_plan_of_a_group_is_its_listed_modules(self):
        rows = [("g1", "a"), ("g1", "b"), ("g1", "c"), ("g2", "d")]
        self.assertEqual(groups.docs_plan("g1", rows, {"a": {"*"}, "c": {"YTest", "XTest"}, "d": {"ZTest"}}),
                         {"modules": "a,c", "whole": "a", "classed": "c", "tests": "XTest,YTest"})

    def test_a_listed_reader_that_wrote_no_report_is_a_problem(self):
        rows, listed = [("g1", "a"), ("g1", "c")], {"a": {"*"}, "c": {"XTest"}}
        self.write("a/target/surefire-reports/TEST-p.ATest.xml", "<testsuite><testcase/></testsuite>")
        self.write("c/target/surefire-reports/TEST-p.OtherTest.xml", "<testsuite><testcase/></testsuite>")
        self.assertEqual(len(groups.verify_doc_reports(self.tree, rows, listed)), 1)
        self.write("c/target/surefire-reports/TEST-p.XTest.xml", "<testsuite><testcase/></testsuite>")
        self.assertEqual(groups.verify_doc_reports(self.tree, rows, listed), [])


if __name__ == "__main__":
    unittest.main()
