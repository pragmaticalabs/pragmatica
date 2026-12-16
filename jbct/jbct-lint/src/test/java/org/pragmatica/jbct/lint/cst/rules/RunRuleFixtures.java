package org.pragmatica.jbct.lint.cst.rules;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/// Fixture catalog of the run rules (#2528), the counterpart of [RuleFixtures] for rules that judge a whole source root
/// rather than one file: one row per run rule registered in `CstLinter.defaultRules()`.
///
/// A row pairs a POSITIVE source set (package-qualified type name to file content, written under the main root of a
/// module with `basePackage = app`) that must give the rule a finding on `positiveLine`, and a NEGATIVE set that must
/// stay clean of the rule. The coverage test (`RunRuleFixtureCoverageTest`) runs every row through a real run and
/// [RuleRegistryInvariantTest] reads the ids, so a run rule without a row is red like a per-file rule without a fixture.
public final class RunRuleFixtures {
    private RunRuleFixtures() {}

    /// A per-rule fixture pair. `positiveLine` is the 1-based line the rule reports in a file of `positive`.
    public record RunRuleFixture(String ruleId,
                                 int positiveLine,
                                 Map<String, String> positive,
                                 Map<String, String> negative) {
        @Override
        public String toString() {
            return ruleId;
        }
    }

    public static List<RunRuleFixture> all() {
        return FIXTURES;
    }

    private static RunRuleFixture fixture(String ruleId,
                                          int positiveLine,
                                          Map<String, String> positive,
                                          Map<String, String> negative) {
        return new RunRuleFixture(ruleId, positiveLine, positive, negative);
    }

    private static Map<String, String> files(String... keyAndSource) {
        var files = new LinkedHashMap<String, String>();

        for (var index = 0; index < keyAndSource.length; index += 2) {
            files.put(keyAndSource[index], keyAndSource[index + 1]);
        }

        return files;
    }

    private static String slice(String packageName, String name) {
        return "package " + packageName + ";\n\nimport org.pragmatica.aether.slice.annotation.Slice;\n\n@Slice\ninterface "
               + name + " {\n    String run(String in);\n}\n";
    }

    private static String useCase(String packageName, String name) {
        return "package " + packageName + ";\n\nimport org.pragmatica.lang.UseCase;\n\n@UseCase\ninterface " + name
               + " {\n    String execute(String in);\n}\n";
    }

    private static String record(String packageName, String name) {
        return "package " + packageName + ";\n\nrecord " + name + "(String value) {}\n";
    }

    private static final List<RunRuleFixture> FIXTURES = List.of(
        // JBCT-ANC-01: two anchors in one package, each flagged on its type-declaration line (6, below the annotation).
        fixture("JBCT-ANC-01", 6,
                files("app.two.First", slice("app.two", "First"),
                      "app.two.Second", slice("app.two", "Second"),
                      "app.pay.Pay", useCase("app.pay", "Pay")),
                files("app.one.First", slice("app.one", "First"),
                      "app.two.Second", slice("app.two", "Second"))),
        // JBCT-ANC-02: `shared` below a use case, reported on line 1 of the package's first file.
        fixture("JBCT-ANC-02", 1,
                files("app.pay.Pay", useCase("app.pay", "Pay"),
                      "app.pay.shared.Ids", record("app.pay.shared", "Ids"),
                      "app.hold.Hold", useCase("app.hold", "Hold")),
                files("app.pay.Pay", useCase("app.pay", "Pay"),
                      "app.hold.Hold", useCase("app.hold", "Hold"),
                      "app.shared.Ids", record("app.shared", "Ids"))));
}
