package org.pragmatica.jbct.lint.cst;

import java.io.IOException;
import java.util.List;

import org.pragmatica.jbct.lint.cst.rules.RunRuleFixtures;
import org.pragmatica.jbct.lint.cst.rules.RunRuleFixtures.RunRuleFixture;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/// The coverage harness of the run rules (#2528): every row of [RunRuleFixtures] runs through a real [LintRun], its
/// positive source set must give the rule a finding on the row's line and its negative one none.
class RunRuleFixtureCoverageTest extends StructureRunSupport {
    static List<RunRuleFixture> fixtures() {
        return RunRuleFixtures.all();
    }

    @ParameterizedTest
    @MethodSource("fixtures")
    void positive_givesTheRuleAFindingOnItsLine(RunRuleFixture fixture) throws IOException {
        var module = module(ROOTED);

        write(module, fixture.positive());
        var lines = findings(linted(module), fixture.ruleId()).map(diagnostic -> diagnostic.line()).toList();

        assertTrue(lines.contains(fixture.positiveLine()), () -> fixture.ruleId() + " lines " + lines);
    }

    @ParameterizedTest
    @MethodSource("fixtures")
    void negative_staysCleanOfTheRule(RunRuleFixture fixture) throws IOException {
        var module = module(ROOTED);

        write(module, fixture.negative());
        assertEquals(List.of(), found(linted(module), fixture.ruleId()));
    }
}
