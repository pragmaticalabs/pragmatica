package org.pragmatica.testing;

import java.time.Duration;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.BooleanSupplier;

import org.pragmatica.lang.Contract;
import org.pragmatica.lang.io.TimeSpan;
import org.pragmatica.lang.utils.Time;

import org.junit.jupiter.api.extension.AfterEachCallback;
import org.junit.jupiter.api.extension.AfterTestExecutionCallback;
import org.junit.jupiter.api.extension.BeforeEachCallback;
import org.junit.jupiter.api.extension.ExtensionContext;

import static org.pragmatica.lang.io.TimeSpan.timeSpan;


/// Lets a test own the clock of everything that goes through [Time].
///
/// ```java
/// @RegisterExtension final ControlledTime time = ControlledTime.controlledTime();
/// ```
///
/// Time moves only inside a call of the test: [#advance], [#until], [#never], or `await` on the test's own thread. After
/// every timer the call waits until all is quiet. A run that is not quiet for [#QUIET_LIMIT] of real time fails and
/// names the running tasks.
///
/// Build every node after `hold()`, that is inside the test or a `@BeforeEach`: a timer armed before runs on real
/// time. A task that already runs when time is held, for example one left behind by an earlier test or started in
/// `@BeforeAll`, is not waited for: a call can return while it still runs. Neither a thread started before `hold()` nor
/// a library task run inline on it is counted. So build everything after `hold()` and stop it before `release()`.
///
/// A test that opens sockets or does asynchronous disk work must not use this class, as the threads that
/// serve them are not seen. Timers due at one instant run in a random order; the seed is printed when the test fails, and
/// `-Dpragmatica.time.seed` repeats the choice among timers armed in the same order.
public final class ControlledTime implements BeforeEachCallback, AfterTestExecutionCallback, AfterEachCallback {
    public static final TimeSpan QUIET_LIMIT = timeSpan(10).seconds();
    private static final String SEED_PROPERTY = "pragmatica.time.seed";

    private final TimeSpan quietLimit;
    private long seed;
    private boolean holding;

    private ControlledTime(TimeSpan quietLimit) {
        this.quietLimit = quietLimit;
    }

    public static ControlledTime controlledTime() {
        return new ControlledTime(QUIET_LIMIT);
    }

    public static ControlledTime controlledTime(TimeSpan quietLimit) {
        return new ControlledTime(quietLimit);
    }

    /// Runs every timer due within `span`, in order of its due time, then leaves time at the end of the span.
    @Contract
    public void advance(TimeSpan span) {
        ControlledClock.drive(span.nanos(), () -> false);
    }

    /// Steps the wall clock (`Time.millis`, `Time.instant`) alone, forward or back, as a corrected or wrong host clock
    /// does. `Time.nanos` and the timers do not move; [#advance] moves both clocks.
    @Contract
    public void stepWall(Duration step) {
        ControlledClock.stepWall(step.toMillis());
    }

    /// Moves from timer to timer until `condition` holds; fails if it does not within `limit`.
    @Contract
    public void until(BooleanSupplier condition, TimeSpan limit) {
        if (!ControlledClock.drive(limit.nanos(), condition)) {
            throw new AssertionError("Condition not reached within " + limit.millis() + " ms [time seed " + seed + "]");
        }
    }

    /// Fails if `condition` holds now or after any timer due within `span`.
    @Contract
    public void never(BooleanSupplier condition, TimeSpan span) {
        var start = Time.nanos();

        if (ControlledClock.drive(span.nanos(), condition)) {
            throw new AssertionError("Condition held after " + (Time.nanos() - start) / 1_000_000
                                    + " ms [time seed " + seed
                                    + "]");
        }
    }

    @Contract
    @Override
    public void beforeEach(ExtensionContext context) {
        hold(Long.getLong(SEED_PROPERTY,
                          ThreadLocalRandom.current().nextLong()));
    }

    @Contract
    @Override
    public void afterTestExecution(ExtensionContext context) {
        context.getExecutionException()
               .ifPresent(_ -> System.err.println(context.getDisplayName() + " failed with time seed " + seed));
    }

    @Contract
    @Override
    public void afterEach(ExtensionContext context) {
        release();
    }

    /// For tests of this module, which choose the seed.
    @Contract
    void hold(long chosenSeed) {
        if (Time.control() == null) {
            throw new IllegalStateException("No Time.Control is on the class path");
        }

        if (! (Time.control() instanceof ControlledClock)) {
            throw new IllegalStateException("Another Time.Control is on the class path: " + Time.control());
        }

        seed = chosenSeed;
        ControlledClock.hold(chosenSeed, quietLimit.nanos());
        holding = true;
    }

    @Contract
    void release() {
        // afterEach also runs when hold was refused: time then belongs to another test.
        if (holding) {
            holding = false;
            ControlledClock.release();
        }
    }
}
