package org.pragmatica.scriptgate;

import org.pragmatica.witness.UnsetPropertyPruner;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;


/// #3759 - every system property a test reads is declared in the root pom's surefire and failsafe `systemPropertyVariables`, so the
/// the `-D` value is part of the effective surefire configuration. Surefire hands an unset `${name}` to the fork as an empty string, never `null`, so each knob
/// defaults to a sentinel the pom publishes and [UnsetPropertyPruner] removes at plan start.
///
/// The WIRING is observed from inside this fork: a declared knob nobody passed reads `null`, as it did before the declaration. Drop
/// the pom entry, the sentinel property or the service file and a knob reads `""` or the sentinel here. The MECHANISM is driven on
/// scratch property names: only the sentinel-valued ones go, a value passed with `-D` stays, and so does an empty one.
class UnsetKnobsTest {
    private static final String SCRATCH_UNSET = "unsetknobs.scratch.unset";
    private static final String SCRATCH_GIVEN = "unsetknobs.scratch.given";
    private static final String SCRATCH_EMPTY = "unsetknobs.scratch.empty";

    @Test
    void aDeclaredKnobNobodyPassed_readsAsAbsent_inThisFork() {
        assertThat(System.getProperty("pragmatica.test.unsetSentinel")).as("the pom publishes its sentinel to the fork")
                  .isNotBlank();
        assertThat(System.getProperty("m1.n")).isNull();
        assertThat(System.getProperty("tla.spec")).isNull();
        assertThat(System.getProperty("aether.s3.region")).isNull();
        assertThat(Integer.getInteger("t3348.size")).isNull();
        assertThat(Boolean.getBoolean("golden.regenerate")).isFalse();
    }

    @Test
    void theListener_removesTheSentinelValuedProperties_andNothingElse() {
        var sentinel = System.getProperty("pragmatica.test.unsetSentinel");

        System.setProperty(SCRATCH_UNSET, sentinel);
        System.setProperty(SCRATCH_GIVEN, "7");
        try {
            new UnsetPropertyPruner().testPlanExecutionStarted(null);
            assertThat(System.getProperty(SCRATCH_UNSET)).isNull();
            assertThat(System.getProperty(SCRATCH_GIVEN)).isEqualTo("7");
            assertThat(System.getProperty("pragmatica.test.unsetSentinel")).isEqualTo(sentinel);
        } finally {
            System.clearProperty(SCRATCH_UNSET);
            System.clearProperty(SCRATCH_GIVEN);
        }
    }

    @Test
    void aPropertyTheUserSetsToEmpty_isNotTheSentinel_andStaysEmpty() {
        var sentinel = System.getProperty("pragmatica.test.unsetSentinel");

        System.setProperty(SCRATCH_EMPTY, "");
        System.setProperty(SCRATCH_UNSET, sentinel);
        try {
            new UnsetPropertyPruner().testPlanExecutionStarted(null);
            assertThat(System.getProperty(SCRATCH_EMPTY)).as("`-Dname=` is a value, not the unset sentinel")
                      .isEqualTo("");
            assertThat(System.getProperty(SCRATCH_UNSET)).as("control: the sentinel-valued one is pruned in the same pass")
                      .isNull();
        } finally {
            System.clearProperty(SCRATCH_EMPTY);
            System.clearProperty(SCRATCH_UNSET);
        }
    }
}
