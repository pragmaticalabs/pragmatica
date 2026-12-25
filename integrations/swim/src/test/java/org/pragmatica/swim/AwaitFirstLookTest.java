package org.pragmatica.swim;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;


/// #3954: the Awaitility defaults that `test-plan-witness` installs in every test JVM. Red with Awaitility's own fixed 100 ms.
/// The fastest of several attempts is judged, so a pause of the host does not fail it.
class AwaitFirstLookTest {
    private static final int ATTEMPTS = 5;
    private static final long LIBRARY_DEFAULT_MILLIS = 100;

    @Test
    void conditionAlreadyTrue_isSeenBeforeTheLibraryDefaultWouldFirstLook() {
        assertThat(fastestMillisToSucceedOnLook(1)).isLessThan(LIBRARY_DEFAULT_MILLIS);
    }

    @Test
    void conditionTrueOnTheFourthLook_isSeenWithinOneLibraryDefaultPause() {
        assertThat(fastestMillisToSucceedOnLook(4)).isLessThan(LIBRARY_DEFAULT_MILLIS);
    }

    @Test
    void conditionThatStaysFalseForAWhile_isLookedAtWithGrowingPauses() {
        var looks = new AtomicInteger();
        var trueAt = System.nanoTime() + Duration.ofMillis(300).toNanos();

        await().atMost(Duration.ofSeconds(10))
             .until(() -> {
                 looks.incrementAndGet();

                 return System.nanoTime() >= trueAt;
             });
        // Pauses of 5, 10, 20, 40, 80 and then 100 ms make at most 8 looks here; a fixed 5 ms would make about 60.
        assertThat(looks.get()).isLessThanOrEqualTo(8);
    }

    @Test
    void waitWithItsOwnPollInterval_looksFirstAfterThatInterval() {
        var ownInterval = Duration.ofMillis(300);
        var started = System.nanoTime();

        await().pollInterval(ownInterval)
             .atMost(Duration.ofSeconds(5))
             .until(() -> true);
        assertThat(Duration.ofNanos(System.nanoTime() - started)).isGreaterThanOrEqualTo(ownInterval);
    }

    private static long fastestMillisToSucceedOnLook(int successfulLook) {
        return IntStream.range(0, ATTEMPTS)
                        .mapToLong(_ -> millisToSucceedOnLook(successfulLook))
                        .min()
                        .orElseThrow();
    }

    private static long millisToSucceedOnLook(int successfulLook) {
        var looks = new AtomicInteger();
        var started = System.nanoTime();

        await().atMost(Duration.ofSeconds(5)).until(() -> looks.incrementAndGet() >= successfulLook);

        return Duration.ofNanos(System.nanoTime() - started).toMillis();
    }
}
