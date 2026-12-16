import importlib.util
import tempfile
import unittest
from pathlib import Path

_spec = importlib.util.spec_from_file_location("jbct_gate_coverage", Path(__file__).with_name("jbct-gate-coverage.py"))
gate = importlib.util.module_from_spec(_spec)
_spec.loader.exec_module(gate)

NS = 'xmlns="http://maven.apache.org/POM/4.0.0"'


def pom(artifact, parent=None, modules=(), properties="", packaging="jar", profile_modules=(), profile_id="with-e2e"):
    parent_xml = f"<parent><artifactId>{parent}</artifactId></parent>" if parent else ""
    modules_xml = "<modules>" + "".join(f"<module>{m}</module>" for m in modules) + "</modules>" if modules else ""
    profile_xml = (f"<profiles><profile><id>{profile_id}</id><modules>"
                   + "".join(f"<module>{m}</module>" for m in profile_modules) + "</modules></profile></profiles>"
                   if profile_modules else "")
    return (f"<project {NS}>{parent_xml}<artifactId>{artifact}</artifactId><packaging>{packaging}</packaging>"
            f"<properties>{properties}</properties>{modules_xml}{profile_xml}</project>")


class Tree:
    """A throwaway reactor on disk: add(path, pom_xml, main=0, tests=0)."""

    def __init__(self):
        self._holder = tempfile.TemporaryDirectory()
        self.root = Path(self._holder.name).resolve()
        gate.ROOT = self.root

    def add(self, path, xml, main=0, tests=0):
        directory = self.root / path
        directory.mkdir(parents=True, exist_ok=True)
        (directory / "pom.xml").write_text(xml)
        for kind, count in (("main", main), ("test", tests)):
            for number in range(count):
                source = directory / "src" / kind / "java" / f"C{number}.java"
                source.parent.mkdir(parents=True, exist_ok=True)
                source.write_text("class C {}")

    def rows(self):
        return {row["path"]: row for row in gate.rows(self.root / "pom.xml")}


def fixture():
    tree = Tree()
    tree.add(".", pom("root", modules=["skipped", "gated", "testonly", "vacuous", "agg", "e2e"], packaging="pom",
                      properties="<jbct.skip>true</jbct.skip>"))
    tree.add("skipped", pom("skipped", parent="root"), main=3)
    tree.add("gated", pom("gated", parent="root", properties="<jbct.skip>false</jbct.skip>"), main=2, tests=1)
    tree.add("testonly", pom("testonly", parent="root", properties="<jbct.skip>false</jbct.skip><jbct.includeTests>true</jbct.includeTests>"), tests=2)
    tree.add("vacuous", pom("vacuous", parent="root", properties="<jbct.skip>false</jbct.skip>"), tests=2)
    tree.add("agg", pom("agg", parent="root", packaging="pom", properties="<jbct.skip>false</jbct.skip>"))
    tree.add("e2e", pom("e2e", parent="root", packaging="pom", profile_modules=["e2e-tests"]))
    tree.add("e2e/e2e-tests", pom("e2e-tests", parent="e2e", properties="<jbct.skip>false</jbct.skip><jbct.includeTests>true</jbct.includeTests>"), tests=1)
    tree.add("lone", pom("lone", properties="<jbct.skip>false</jbct.skip>"), main=1)
    return tree


class Classification(unittest.TestCase):
    def test_each_state_the_gate_can_be_in(self):
        rows = fixture().rows()
        self.assertEqual("SKIPPED", rows["skipped"]["status"])
        self.assertEqual("GATED", rows["gated"]["status"])
        self.assertEqual("GATED", rows["testonly"]["status"], "includeTests=true makes a test-only module examined")
        self.assertEqual("VACUOUS", rows["vacuous"]["status"], "not skipped, no main sources, includeTests=false: examined NOTHING")
        self.assertEqual("NO-SOURCES", rows["agg"]["status"])

    def test_the_property_is_inherited_down_the_parent_chain_nearest_first(self):
        rows = fixture().rows()
        self.assertEqual("SKIPPED", rows["skipped"]["status"], "inherits the root's true")
        self.assertEqual("with-e2e", rows["e2e/e2e-tests"]["step"])
        self.assertEqual("GATED", rows["e2e/e2e-tests"]["status"], "a profile module in a CI step is judged like any other")

    def test_a_pom_no_modules_list_reaches_is_a_standalone_module(self):
        row = fixture().rows()["lone"]
        self.assertEqual("standalone", row["step"])
        self.assertEqual("GATED", row["status"])

    def test_a_module_only_an_unrun_profile_adds_is_profile_only(self):
        tree = fixture()
        tree.add(".", pom("root", modules=["skipped", "gated", "testonly", "vacuous", "agg", "e2e", "bench"], packaging="pom",
                          properties="<jbct.skip>true</jbct.skip>"))
        tree.add("bench", pom("bench", parent="root", packaging="pom", profile_modules=["b1"], profile_id="benchmark"))
        tree.add("bench/b1", pom("b1", parent="bench", properties="<jbct.skip>false</jbct.skip>"), main=1)
        row = tree.rows()["bench/b1"]
        self.assertEqual("benchmark", row["step"])
        self.assertEqual("PROFILE-ONLY", row["status"], "no CI step runs the gate under the benchmark profile")


class Documentation(unittest.TestCase):
    def setUp(self):
        self.tree = fixture()
        self.reasons = self.tree.root / "reasons.txt"
        self.doc = self.tree.root / "doc.md"

    def write(self, reasons, doc_table=None):
        self.reasons.write_text(reasons)
        table = gate.render_table(self.tree.root / "pom.xml", gate.exclusions(self.reasons)) if doc_table is None else doc_table
        self.doc.write_text(f"prose\n{gate.BEGIN}\n\n{table}\n\n{gate.END}\ntail\n")

    def problems(self):
        return gate.doc_violations(self.tree.root / "pom.xml", self.doc, self.reasons)

    def test_a_documented_tree_passes(self):
        self.write("skipped | test fixture\nvacuous | test fixture\n")
        self.assertEqual([], self.problems())

    def test_an_exclusion_without_a_reason_fails(self):
        self.write("skipped | test fixture\n")
        self.assertTrue(any(p.startswith("vacuous: not examined") for p in self.problems()), self.problems())

    def test_a_reason_for_a_module_that_is_now_gated_fails(self):
        self.write("skipped | r\nvacuous | r\ngated | r\n")
        self.assertTrue(any(p.startswith("gated: has a reason") for p in self.problems()), self.problems())

    def test_a_stale_table_fails(self):
        self.write("skipped | r\nvacuous | r\n", doc_table="| old |")
        self.assertTrue(any("stale against the poms" in p for p in self.problems()), self.problems())

    def test_flipping_a_pom_makes_the_checked_in_table_stale(self):
        self.write("skipped | r\nvacuous | r\n")
        self.tree.add("gated", pom("gated", parent="root"), main=2, tests=1)
        self.assertTrue(any("stale against the poms" in p for p in self.problems()), self.problems())


LOG_HEADER = "[INFO] --- jbct:1.0.0-rc5:check (default-cli) @ {} ---"


class LogCheck(unittest.TestCase):
    def setUp(self):
        self.tree = fixture()
        self.reasons = self.tree.root / "reasons.txt"
        self.reasons.write_text("skipped | r\nvacuous | r\n")

    def log(self, **outcomes):
        lines = []
        for artifact, outcome in outcomes.items():
            lines.append(LOG_HEADER.format(artifact))
            lines.append(outcome)
        return lines

    def run_check(self, lines, step="default"):
        return gate.log_violations(self.tree.root / "pom.xml", self.reasons, step, lines)

    def healthy(self, **overrides):
        base = {"skipped": "[INFO] Skipping JBCT check", "gated": "[INFO] Running JBCT check on 5 Java file(s)",
                "testonly": "[INFO] Running JBCT check on 2 Java file(s)",
                "vacuous": "[WARNING] JBCT check examined NOTHING in vacuous: no Java files under x, and 2 test file(s) under y were excluded",
                "agg": "[INFO] No Java files found.", "e2e": "[INFO] No Java files found."}
        base.update(overrides)
        return self.log(**base)

    def test_a_healthy_run_passes_and_reports_the_total_examined(self):
        problems, summary = self.run_check(self.healthy())
        self.assertEqual([], problems)
        self.assertIn("examined 7 Java file(s) in 2 module(s)", summary)

    def test_a_covered_module_that_examined_nothing_fails(self):
        problems, _ = self.run_check(self.healthy(gated="[WARNING] JBCT check examined NOTHING in gated: no Java files"))
        self.assertTrue(any(p.startswith("gated:") and "examined NOTHING" in p for p in problems), problems)

    def test_a_covered_module_that_was_skipped_fails(self):
        problems, _ = self.run_check(self.healthy(gated="[INFO] Skipping JBCT check"))
        self.assertTrue(any(p.startswith("gated:") for p in problems), problems)

    def test_a_covered_module_the_gate_never_reached_fails(self):
        lines = [line for line in self.healthy() if "@ gated" not in line and "Running JBCT check on 5" not in line]
        problems, _ = self.run_check(lines)
        self.assertTrue(any(p.startswith("gated:") and "never ran" in p for p in problems), problems)

    def test_a_module_skipped_without_the_poms_saying_so_fails(self):
        problems, _ = self.run_check(self.healthy(testonly="[INFO] Skipping JBCT check"))
        self.assertTrue(any(p.startswith("testonly:") for p in problems), problems)

    def test_a_documented_exclusion_that_starts_examining_files_is_a_stale_list(self):
        problems, _ = self.run_check(self.healthy(skipped="[INFO] Running JBCT check on 3 Java file(s)"))
        self.assertTrue(any(p.startswith("skipped:") and "coverage list says SKIPPED" in p for p in problems), problems)

    def test_the_other_goals_header_lines_do_not_leak_into_a_module(self):
        lines = self.healthy()
        lines.insert(2, "[INFO] --- maven-compiler-plugin:3.15.0:compile (default-compile) @ skipped ---")
        lines.insert(3, "[INFO] Running JBCT check on 99 Java file(s)")
        problems, summary = self.run_check(lines)
        self.assertEqual([], problems)
        self.assertIn("examined 7 Java file(s)", summary)


if __name__ == "__main__":
    unittest.main()
