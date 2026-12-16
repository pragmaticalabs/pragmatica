package org.pragmatica.jbct.lint.cst;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/// When ANC-01 and ANC-02 judge and when they stay silent (#2528): only a source root the run covers whole (Q12), never a
/// test root (Q15), never a root without a usable `basePackage` (Q4), each root on its own facts, and the coverage line
/// printed for each, `0` included.
class AnchorUseCaseGatesTest extends StructureRunSupport {
    private static final List<String> ROWS = List.of("JBCT-ANC-01", "JBCT-ANC-02");

    /// Two anchors in `app.two` (ANC-01), an anchor in `app.shared` (ANC-02) and a clean use case.
    private Path broken(String toml) throws IOException {
        var module = module(toml);

        source(module, "main", "app.two", "First", slice("app.two", "First", 1));
        source(module, "main", "app.two", "Second", slice("app.two", "Second", 1));
        source(module, "main", "app.shared", "Stray", useCase("app.shared", "Stray"));
        source(module, "main", "app.pay", "Pay", useCase("app.pay", "Pay"));
        return module;
    }

    private static List<String> anc(RunOutcome.RunResult result) {
        return Stream.concat(found(result, "JBCT-ANC-01").stream(), found(result, "JBCT-ANC-02").stream())
                     .sorted()
                     .toList();
    }

    private static List<String> rowLines(RunOutcome.RunResult result) {
        return coverage(result).stream()
                               .filter(line -> ROWS.stream().anyMatch(line::startsWith))
                               .toList();
    }

    @Test
    void aWholeModuleRun_judgesAndPrintsItsRows() throws IOException {
        var result = linted(broken(ROOTED));

        assertEquals(List.of("JBCT-ANC-01:First.java", "JBCT-ANC-01:Second.java", "JBCT-ANC-02:Stray.java"), anc(result));
        assertEquals(List.of("JBCT-ANC-01: judged 4 of 4 file(s)", "JBCT-ANC-02: judged 4 of 4 file(s)"),
                     rowLines(result));
    }

    /// Q12: one file of a broken module linted alone gives no finding and the coverage lines say `0 judged`.
    @Test
    void aPartialRun_isSilent_andItsCoverageLinesSayZero() throws IOException {
        var result = linted(broken(ROOTED).resolve("src/main/java/app/pay/Pay.java"));

        assertEquals(List.of(), anc(result));
        assertEquals(List.of("JBCT-ANC-01: judged 0 of 1 file(s)", "JBCT-ANC-02: judged 0 of 1 file(s)"),
                     rowLines(result));
    }

    /// Q4: a root with no `basePackage` is refused its tree; the rules read nothing from it.
    @Test
    void aRootWithoutBasePackage_isNotJudged() throws IOException {
        var result = linted(broken(BUSINESS));

        assertEquals(List.of(), anc(result));
        assertEquals(List.of("JBCT-ANC-01: judged 0 of 4 file(s)", "JBCT-ANC-02: judged 0 of 4 file(s)"),
                     rowLines(result));
    }

    /// A `basePackage` that covers no main file is refused too (TreeRoot), so the same silence.
    @Test
    void aBasePackageThatCoversNoFile_isNotJudged() throws IOException {
        assertEquals(List.of(), anc(linted(broken(BUSINESS + "[project]\nbasePackage = \"elsewhere\"\n"))));
    }

    /// Q15: the same broken layout in a test root is judged by no structure rule.
    @Test
    void aTestRoot_isNeverJudged() throws IOException {
        var module = module(ROOTED);

        source(module, "test", "app.two", "First", slice("app.two", "First", 1));
        source(module, "test", "app.two", "Second", slice("app.two", "Second", 1));
        source(module, "test", "app.shared", "Stray", useCase("app.shared", "Stray"));
        var result = linted(module.resolve("src/test/java"));

        assertEquals(List.of(), anc(result));
        assertEquals(List.of("JBCT-ANC-01: judged 0 of 3 file(s)", "JBCT-ANC-02: judged 0 of 3 file(s)"),
                     rowLines(result));
    }

    /// F2: a run over a whole broken module and one file of a second broken module judges the first only.
    @Test
    void twoRoots_areJudgedEachOnItsOwnCompleteness() throws IOException {
        var whole = broken(ROOTED);
        var other = broken(ROOTED);
        var result = linted(whole, other.resolve("src/main/java/app/pay/Pay.java"));

        assertEquals(List.of("JBCT-ANC-01:First.java", "JBCT-ANC-01:Second.java", "JBCT-ANC-02:Stray.java"), anc(result));
        assertTrue(coverage(result).contains("JBCT-ANC-01: judged 4 of 5 file(s)"), () -> "" + coverage(result));
    }

    /// A file in `[lint] excludePackages` is neither judged nor part of the layout, and the root stays complete.
    @Test
    void anExcludedPackage_isNotPartOfTheLayout() throws IOException {
        var module = module(BUSINESS + "excludePackages = [\"app.legacy\"]\n[project]\nbasePackage = \"app\"\n");

        source(module, "main", "app.pay", "Pay", useCase("app.pay", "Pay"));
        source(module, "main", "app.legacy", "First", slice("app.legacy", "First", 1));
        source(module, "main", "app.legacy", "Second", slice("app.legacy", "Second", 1));
        var result = linted(module);

        assertEquals(List.of(), anc(result));
        assertTrue(coverage(result).contains("JBCT-ANC-01: judged 1 of 3 file(s)"), () -> "" + coverage(result));
    }

    /// `[lint.tree] exclude`: a package the tree excludes is no own package, so it has no class.
    @Test
    void aTreeExcludedPackage_isNotPartOfTheLayout() throws IOException {
        var module = module(BUSINESS + "[project]\nbasePackage = \"app\"\n[lint.tree]\nexclude = [\"app.legacy\"]\n");

        source(module, "main", "app.pay", "Pay", useCase("app.pay", "Pay"));
        source(module, "main", "app.legacy", "First", slice("app.legacy", "First", 1));
        source(module, "main", "app.legacy", "Second", slice("app.legacy", "Second", 1));

        assertEquals(List.of(), anc(linted(module)));
    }

    @Test
    void ruleSetOff_isNotJudged_andPrintsZero() throws IOException {
        var result = linted(broken(ROOTED + "[lint.rules]\nJBCT-ANC-01 = \"off\"\n"));

        assertEquals(List.of("JBCT-ANC-02:Stray.java"), anc(result));
        assertTrue(coverage(result).contains("JBCT-ANC-01: judged 0 of 4 file(s)"), () -> "" + coverage(result));
    }

    /// The mode filter: infrastructure runs no structure rule.
    @Test
    void infrastructureMode_runsNeitherRule() throws IOException {
        assertEquals(List.of(), anc(linted(broken("[lint]\nmode = \"infrastructure\"\n"))));
    }

    /// Order independence: the same layout under file names that sort the other way gives the same verdict.
    @Test
    void theVerdict_doesNotDependOnFileOrder() throws IOException {
        var module = module(ROOTED);

        source(module, "main", "app.two", "Zed", slice("app.two", "Zed", 1));
        source(module, "main", "app.two", "Alpha", slice("app.two", "Alpha", 1));
        source(module, "main", "app.shared", "Zzz", useCase("app.shared", "Zzz"));
        source(module, "main", "app.pay", "Pay", useCase("app.pay", "Pay"));
        assertEquals(List.of("JBCT-ANC-01:Alpha.java", "JBCT-ANC-01:Zed.java", "JBCT-ANC-02:Zzz.java"),
                     anc(linted(module)));
    }
}
