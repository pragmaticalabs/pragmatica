package org.pragmatica.swim;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;

import org.awaitility.core.ConditionTimeoutException;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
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
    void conditionThatStaysFalse_isLookedAtWithGrowingPauses() {
        var looks = new AtomicInteger();

        assertThatThrownBy(() -> await().atMost(Duration.ofMillis(300))
                                      .until(() -> looks.incrementAndGet() < 0)).isInstanceOf(ConditionTimeoutException.class);
        // Pauses of 5, 10, 20, 40, 80 and then 100 ms leave room for at most 7 looks; a fixed 5 ms would make about 60.
        assertThat(looks.get()).isLessThanOrEqualTo(8);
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
