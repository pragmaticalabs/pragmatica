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


class FileFilters(unittest.TestCase):
    """The plugin drops root jbct.toml `[files]` excludes and files over maxFileSize before it counts (jbct-parser v6/ is why #880 saw 435 vs 431)."""

    def test_glob_semantics_of_the_subset_the_repository_uses(self):
        match = lambda pattern, text: bool(gate.glob_regex(pattern).match(text))
        self.assertTrue(match("**/v6/**", "/r/jbct/src/main/java/v6/A.java"))
        self.assertTrue(match("**/A.java", "/r/x/y/A.java"))
        self.assertFalse(match("*/A.java", "/r/x/y/A.java"), "a single * does not cross a separator")
        self.assertTrue(match("A?.java", "AB.java"))

    def test_an_excluded_file_is_not_examined_and_does_not_count(self):
        tree = fixture()
        (tree.root / "jbct.toml").write_text('[files]\nexcludes = ["**/C0.java"]\n')
        row = tree.rows()["gated"]
        self.assertEqual(1, row["main"], "2 main files, one excluded by jbct.toml")

    def test_an_oversized_file_is_not_examined(self):
        tree = fixture()
        (tree.root / "jbct.toml").write_text("[files]\nmaxFileSize = 5\n")
        row = tree.rows()["gated"]
        self.assertEqual(0, row["main"], "`class C {}` is 10 bytes, over the 5 byte limit")

    def test_a_module_whose_every_file_is_excluded_has_nothing_for_the_gate_to_see(self):
        tree = fixture()
        (tree.root / "jbct.toml").write_text('[files]\nexcludes = ["**/src/main/java/**"]\n')
        self.assertEqual("NO-SOURCES", tree.rows()["skipped"]["status"], "3 main files, all excluded")


class ExcludeAudit(unittest.TestCase):
    def test_hits_name_the_modules_and_a_dead_pattern_has_none(self):
        tree = fixture()
        (tree.root / "jbct.toml").write_text('[files]\nexcludes = ["**/gated/**", "**/nothing/**"]\n')
        hits = gate.exclude_hits(tree.root / "pom.xml")
        self.assertEqual(["gated"], hits["**/gated/**"])
        self.assertEqual([], hits["**/nothing/**"])

    def test_check_docs_fails_on_a_dead_pattern_and_on_a_files_table_outside_the_root(self):
        tree = fixture()
        (tree.root / "jbct.toml").write_text('[files]\nexcludes = ["**/nothing/**"]\n')
        (tree.root / "gated" / "jbct.toml").write_text('[files]\nexcludes = ["**/C0.java"]\n')
        problems = gate.doc_violations(tree.root / "pom.xml", tree.root / "doc.md", tree.root / "reasons.txt")
        self.assertTrue(any("matches no file" in problem for problem in problems), problems)
        self.assertTrue(any("outside the root jbct.toml" in problem for problem in problems), problems)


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


class LogCheck(unittest.TestCase):
    """The fixture's default step: skipped (3 files, skip), gated (2 files), testonly (2 test files, includeTests),
    vacuous (documented vacuous), agg (no sources, skip=false) and the e2e aggregator (skip inherited true)."""

    def setUp(self):
        self.tree = fixture()
        self.reasons = self.tree.root / "reasons.txt"
        self.reasons.write_text("skipped | r\nvacuous | r\n")

    def run_check(self, lines, step="default", **options):
        return gate.log_violations(self.tree.root / "pom.xml", self.reasons, step, lines, **options)

    def healthy(self, drop=(), extra=()):
        lines = ["[INFO] Skipping JBCT check", "[INFO] Skipping JBCT check", "[INFO] Skipping JBCT check",
                 "[INFO] Running JBCT check on 2 Java file(s)", "[INFO] Running JBCT check on 2 Java file(s)",
                 "[WARNING] JBCT check examined NOTHING in vacuous: no Java files under x, and 2 test file(s) under y were excluded",
                 "[INFO] No Java files found."]
        for line in drop:
            lines.remove(line)
        return lines + list(extra)

    def test_a_healthy_run_passes_and_reports_the_total_examined(self):
        problems, summary = self.run_check(self.healthy())
        self.assertEqual([], problems)
        self.assertIn("examined 4 Java file(s) in 2 module(s)", summary)

    def test_a_gated_module_that_examined_nothing_fails_the_step(self):
        lines = self.healthy(drop=["[INFO] Running JBCT check on 2 Java file(s)"],
                             extra=["[WARNING] JBCT check examined NOTHING in gated: no Java files under x, and 1 test file(s)"])
        problems, _ = self.run_check(lines)
        self.assertTrue(any(p.startswith("gated: the gate reported `examined NOTHING`") for p in problems), problems)

    def test_a_vacuous_module_the_list_does_not_document_fails_the_step(self):
        self.reasons.write_text("skipped | r\n")
        problems, _ = self.run_check(self.healthy())
        self.assertTrue(any(p.startswith("vacuous: the gate reported `examined NOTHING`") for p in problems), problems)

    def test_a_module_that_silently_stops_being_examined_fails_on_the_counts(self):
        problems, _ = self.run_check(self.healthy(drop=["[INFO] Running JBCT check on 2 Java file(s)"]))
        self.assertTrue(any(p.startswith("modules that examined files: the log has 1, the poms say 2") for p in problems), problems)

    def test_a_module_examining_fewer_files_than_the_tree_holds_fails_on_the_file_total(self):
        lines = self.healthy(drop=["[INFO] Running JBCT check on 2 Java file(s)"], extra=["[INFO] Running JBCT check on 1 Java file(s)"])
        problems, _ = self.run_check(lines)
        self.assertEqual(1, sum("Java files examined: the log has 3, the poms and sources say 4" in p for p in problems), problems)

    def test_a_module_skipped_that_the_poms_say_is_gated_fails(self):
        lines = self.healthy(drop=["[INFO] Running JBCT check on 2 Java file(s)"], extra=["[INFO] Skipping JBCT check"])
        problems, _ = self.run_check(lines)
        self.assertTrue(any(p.startswith("modules skipped (jbct.skip): the log has 4, the poms say 3") for p in problems), problems)

    def test_interleaved_parallel_output_does_not_confuse_the_totals(self):
        lines = ["[INFO] --- jbct:1.0.0-rc5:check (default-cli) @ gated ---", "[INFO] --- jbct:1.0.0-rc5:check (default-cli) @ testonly ---"]
        problems, summary = self.run_check(lines + self.healthy())
        self.assertEqual([], problems)
        self.assertIn("examined 4 Java file(s)", summary)

    def test_a_step_restricted_with_only_expects_just_those_modules(self):
        problems, summary = self.run_check(["[INFO] Running JBCT check on 2 Java file(s)"], only=["gated"])
        self.assertEqual([], problems)
        self.assertIn("examined 2 Java file(s) in 1 module(s)", summary)

    def test_exclude_drops_a_module_from_the_expectation(self):
        lines = self.healthy(drop=["[INFO] No Java files found."])
        problems, _ = self.run_check(lines, exclude=["agg"])
        self.assertEqual([], problems)


class CheckedInCopy(unittest.TestCase):
    def test_the_checked_in_list_matches_the_poms_of_this_repository(self):
        problems = gate.doc_violations(gate.ROOT / "pom.xml", gate.ROOT / gate.DOC, gate.ROOT / gate.EXCLUSIONS)
        self.assertEqual([], problems, "the checked-in JBCT gate list is stale or an exclusion has no reason: "
                         "run `python3 tools/jbct-gate-coverage.py write-docs` and document it in tools/jbct-gate-exclusions.txt")


if __name__ == "__main__":
    unittest.main()
