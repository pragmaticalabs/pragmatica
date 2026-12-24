/*
 *  Copyright (c) 2020-2025 Sergiy Yevtushenko.
 *
 *  Licensed under the Apache License, Version 2.0 (the "License");
 *  you may not use this file except in compliance with the License.
 *  You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 *  Unless required by applicable law or agreed to in writing, software
 *  distributed under the License is distributed on an "AS IS" BASIS,
 *  WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *  See the License for the specific language governing permissions and
 *  limitations under the License.
 */
package org.pragmatica.http.server;

import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import io.netty.channel.embedded.EmbeddedChannel;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.pragmatica.lang.io.TimeSpan.timeSpan;

/// #4072: the keepalive runs if and only if the owed count is above zero. Driven on an `EmbeddedChannel`'s event loop with
/// frozen time, so each interval is advanced explicitly.
class OwedResponsesTest {
    private static final long INTERVAL_MS = 1_000;

    private final AtomicInteger pings = new AtomicInteger();
    private final EmbeddedChannel loop = new EmbeddedChannel();
    private final OwedResponses.Keepalive keepalive;

    OwedResponsesTest() {
        loop.freezeTime();
        keepalive = new OwedResponses.Keepalive(loop.eventLoop(),
                                                TimeUnit.MILLISECONDS.toNanos(INTERVAL_MS),
                                                pings::incrementAndGet);
    }

    private void elapse(int intervals) {
        for (int i = 0; i < intervals; i++) {
            loop.advanceTimeBy(INTERVAL_MS, TimeUnit.MILLISECONDS);
            loop.runPendingTasks();
            loop.runScheduledPendingTasks();
        }
    }

    @Test
    void nothingOwed_neverPings() {
        loop.runPendingTasks();
        elapse(5);

        assertThat(pings).hasValue(0);
    }

    @Test
    void whileAResponseIsOwed_pingsEveryInterval_andStopsOnceItIsReleased() {
        var owed = keepalive.owe();

        loop.runPendingTasks();
        elapse(3);
        assertThat(pings).hasValue(3);

        owed.release();
        elapse(1);
        var atRelease = pings.get();
        elapse(5);

        assertThat(pings).as("the keepalive stops once the last owed response is released").hasValue(atRelease);
    }

    @Test
    void keepsPinging_untilTheLastOwedResponseIsReleased() {
        var first = keepalive.owe();
        var second = keepalive.owe();

        loop.runPendingTasks();
        first.release();
        elapse(2);
        assertThat(pings.get()).as("one response is still owed").isGreaterThanOrEqualTo(2);

        second.release();
        elapse(1);
        var atRelease = pings.get();
        elapse(5);

        assertThat(pings).hasValue(atRelease);
    }

    @Test
    void aTokenReleasedTwice_countsOnce() {
        var first = keepalive.owe();

        keepalive.owe();
        loop.runPendingTasks();
        first.release();
        first.release();
        elapse(3);

        assertThat(pings.get()).as("the second response is still owed after the first token is released twice")
                               .isGreaterThanOrEqualTo(3);
    }

    @Test
    void owingAgainAfterTheKeepaliveStopped_startsItAgain() {
        keepalive.owe().release();
        loop.runPendingTasks();
        elapse(3);
        var idle = pings.get();

        var again = keepalive.owe();

        loop.runPendingTasks();
        elapse(2);

        assertThat(pings.get()).isGreaterThan(idle);
        again.release();
    }

    @Test
    void theKeepaliveInterval_isBelowHalfTheNegotiatedIdleTimeout_forAnyTimeout() {
        for (var seconds : new long[]{1, 5, 30, 120}) {
            var idle = timeSpan(seconds).seconds();

            assertThat(OwedResponses.keepaliveNanos(idle)).isPositive().isLessThan(idle.nanos() / 2);
        }
    }
}
