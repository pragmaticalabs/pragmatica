package org.pragmatica.jbct.lint;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/// Pins JBCT-VO-01 (value-object factory) at ERROR in the default configuration (#3020).
///
/// The rule was a WARNING while its false positives were burned down (#647, #3018, #3019, all closed);
/// a factory-less record now fails the gate like its sibling JBCT-VO-02. Lowering it again is a change
/// to the gate and needs its own ruling.
class LintConfigValueObjectGateTest {
    @Test
    void defaultConfig_holdsFactoryRuleAtError() {
        assertThat(LintConfig.DEFAULT.ruleSeverities()
                                     .get("JBCT-VO-01")).isEqualTo(DiagnosticSeverity.ERROR);
    }

    @Test
    void defaultConfig_holdsConstructorBypassRuleAtError() {
        assertThat(LintConfig.DEFAULT.ruleSeverities()
                                     .get("JBCT-VO-02")).isEqualTo(DiagnosticSeverity.ERROR);
    }
}
