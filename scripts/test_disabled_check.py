#!/usr/bin/env python3
"""Stub tests for disabled-check.py on synthetic git repositories: a reason without a ticket is flagged (the control that makes a 0 mean
something), each accepted form is not, and a stale allowlist line fails."""
import importlib.util
import os
import subprocess
import tempfile
import unittest

HERE = os.path.dirname(os.path.abspath(__file__))
spec = importlib.util.spec_from_file_location("disabled_check", os.path.join(HERE, "disabled-check.py"))
dc = importlib.util.module_from_spec(spec)
spec.loader.exec_module(dc)

GOOD = '    @Disabled("#1: enable later") @Test void good() {}\n'


class DisabledCheck(unittest.TestCase):
    def findings(self, body, allow=None, head="class XTest {\n"):
        with tempfile.TemporaryDirectory() as d:
            subprocess.run(["git", "init", "-q"], cwd=d, check=True)
            os.makedirs(os.path.join(d, "scripts"))
            with open(os.path.join(d, "XTest.java"), "w") as f:
                f.write(head + body + "}\n")
            if allow is not None:
                with open(os.path.join(d, dc.ALLOWLIST), "w") as f:
                    f.write("# comment\n" + "".join(a + "\n" for a in allow))
            subprocess.run(["git", "add", "-A"], cwd=d, check=True)
            return dc.check(d)[1]

    def assertFlags(self, where, findings):
        self.assertEqual(1, len(findings), findings)
        self.assertIn(where, findings[0])

    def test_a_reason_without_a_ticket_is_flagged_with_its_line_and_method(self):
        self.assertFlags("XTest.java:3: XTest#bad:", self.findings(GOOD + '    @Disabled("later")\n    @Test\n    void bad() {}\n'))

    def test_no_reason_is_flagged(self):
        self.assertFlags("XTest#bad:", self.findings("    @Disabled\n    @Test\n    void bad() {}\n"))

    def test_the_qualified_annotation_is_flagged(self):
        self.assertFlags("XTest#bad:", self.findings('    @org.junit.jupiter.api.Disabled("later") @Test void bad() {}\n'))

    def test_a_ticket_and_the_two_prefixes_are_accepted(self):
        for reason in ("#12: enable when wired", "enable at #12", "design: off on purpose", "manual: bench"):
            self.assertEqual([], self.findings(f'    @Disabled("{reason}") @Test void ok() {{}}\n'), reason)

    def test_a_prefix_counts_only_at_the_start(self):
        self.assertFlags("XTest#bad:", self.findings('    @Disabled("by design: off") @Test void bad() {}\n'))

    def test_a_joined_string_and_a_constant_are_read(self):
        text = '    static final String WHY = "design: " + "off";\n    @Disabled(WHY) @Test void a() {}\n    @Disabled("later, " + "#12") @Test void b() {}\n'
        self.assertEqual([], self.findings(text))
        self.assertFlags("XTest#bad:", self.findings('    static final String WHY = "later";\n    @Disabled(WHY) @Test void bad() {}\n'))

    def test_conditional_annotations_comments_and_strings_are_not_looked_at(self):
        text = ('    /// @Disabled("later")\n    /* @Disabled("later") */\n    String s = "@Disabled(later)";\n'
                '    @DisabledOnOs(OS.WINDOWS) @Test void a() {}\n    @DisabledIfEnvironmentVariable(named = "CI", matches = "1") @Test void b() {}\n')
        self.assertEqual([], self.findings(GOOD + text))

    def test_a_class_and_a_nested_method_are_named(self):
        self.assertFlags("XTest.java:1: XTest:", self.findings("", head='@Disabled("later")\nclass XTest {\n'))
        nested = '    @Nested class Inner {\n        @Disabled("later") @ParameterizedTest(name = "{0}") void bad(int n) {}\n    }\n'
        self.assertFlags("XTest$Inner#bad:", self.findings(nested))

    def test_an_allowlisted_method_passes_and_its_neighbour_does_not(self):
        text = '    @Disabled("later") @Test void known() {}\n    @Disabled("later") @Test void fresh() {}\n'
        self.assertFlags("XTest#fresh:", self.findings(text, ["XTest.java XTest#known"]))

    def test_an_allowlist_line_without_its_annotation_fails(self):
        self.assertFlags("XTest#gone", self.findings(GOOD, ["XTest.java XTest#gone"]))

    def test_an_allowlist_line_whose_reason_got_a_ticket_fails(self):
        self.assertFlags("XTest#good", self.findings(GOOD, ["XTest.java XTest#good"]))

    def test_a_tree_without_any_annotation_fails(self):
        self.assertFlags("no @Disabled found", self.findings("    @Test void a() {}\n"))


if __name__ == "__main__":
    unittest.main()
