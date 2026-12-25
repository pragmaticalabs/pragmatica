package org.pragmatica.witness;

import java.time.Duration;

import org.awaitility.Awaitility;
import org.junit.platform.launcher.LauncherSession;
import org.junit.platform.launcher.LauncherSessionListener;


/// Makes every `await()` of a test JVM look at once and then after growing pauses (#3954).
///
/// Awaitility's own default is a fixed 100 ms poll interval with no explicit poll delay, and an unset delay with a fixed
/// interval means the delay equals the interval: the first look comes after 100 ms even when the condition already holds.
/// Here the pauses are 5, 10, 20, 40, 80 and then 100 ms, so an await is never slower than before and a condition that stays
/// false is not evaluated more often than every 100 ms after the first five pauses. No default poll delay is set: Awaitility
/// gives an interval that is not fixed, such as this one, no delay, so the first look comes at once.
///
/// A test that sets its own poll delay or interval behaves as it did: a fixed interval of its own without a delay still looks
/// first after that interval. Modules without Awaitility on the test class path are left alone.
public final class AwaitFirstLook implements LauncherSessionListener {
    private static final String AWAITILITY = "org.awaitility.Awaitility";
    private static final long FIRST_PAUSE_MILLIS = 5;
    private static final long LONGEST_PAUSE_MILLIS = 100;
    private static final int LAST_DOUBLING = 5;

    /// `void` is JUnit's contract for a listener, not a choice made here.
    @Override
    @SuppressWarnings("JBCT-RET-01")
    public void launcherSessionOpened(LauncherSession session) {
        if (awaitilityPresent(AwaitFirstLook.class.getClassLoader())) {
            Defaults.install();
        }
    }

    static boolean awaitilityPresent(ClassLoader loader) {
        return loader.getResource(AWAITILITY.replace('.', '/') + ".class") != null;
    }

    static Duration pause(int pollCount) {
        var doublings = Math.min(Math.max(pollCount - 1, 0), LAST_DOUBLING);

        return Duration.ofMillis(Math.min(FIRST_PAUSE_MILLIS << doublings, LONGEST_PAUSE_MILLIS));
    }

    /// Kept apart so that loading the listener does not link against Awaitility.
    private static final class Defaults {
        @SuppressWarnings("JBCT-RET-01")
        static void install() {
            Awaitility.setDefaultPollInterval((pollCount, _) -> pause(pollCount));
        }
    }
}
