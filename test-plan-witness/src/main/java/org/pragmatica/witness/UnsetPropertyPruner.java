package org.pragmatica.witness;

import java.util.Properties;

import org.junit.platform.launcher.TestExecutionListener;
import org.junit.platform.launcher.TestPlan;


/// Makes a declared-but-unset test property read as absent (#3759).
///
/// The root pom declares every system property a test reads in the surefire and failsafe `systemPropertyVariables`, as
/// `<name>${name}</name>`, so the `-D` value is part of the effective test configuration. Surefire has no "absent" for such an entry: an
/// unset `${name}` would reach the fork as an empty string, and `System.getProperty(name)` would stop being `null`
/// (probe on surefire 3.5.4: `""`, not `null`). The pom therefore defaults each knob to the sentinel it publishes in
/// [#SENTINEL_PROPERTY], and this listener removes every property still holding the sentinel when the plan starts,
/// before a test class initialises. A knob given a `-D` value is not the sentinel and is left alone, including `-Dname=` (the empty string is a value the user chose, not the sentinel, and stays `""`).
///
/// Without [#SENTINEL_PROPERTY] (an IDE run, a plain launcher, a module outside the root pom) it does nothing.
public final class UnsetPropertyPruner implements TestExecutionListener {
    /// The pom publishes its sentinel here, so the value is written once, in the pom.
    static final String SENTINEL_PROPERTY = "pragmatica.test.unsetSentinel";

    /// `void` is JUnit's contract for a listener, not a choice made here.
    @Override
    @SuppressWarnings("JBCT-RET-01")
    public void testPlanExecutionStarted(TestPlan testPlan) {
        prune(System.getProperties());
    }

    /// Removes every property whose value is the sentinel `properties` itself publishes; returns how many.
    static int prune(Properties properties) {
        var sentinel = properties.getProperty(SENTINEL_PROPERTY);

        if (sentinel == null || sentinel.isEmpty()) {
            return 0;
        }

        var before = properties.size();

        properties.entrySet()
                  .removeIf(entry -> sentinel.equals(entry.getValue()) && !SENTINEL_PROPERTY.equals(entry.getKey()));

        return before - properties.size();
    }
}
