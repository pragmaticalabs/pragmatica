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

import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.utils.Causes;

import static org.assertj.core.api.Assertions.assertThat;
import static org.pragmatica.lang.io.TimeSpan.timeSpan;


/// #4356: the once-guard both servers stop through, for the calls that overlap the first stop.
class StopOnceTest {
    private final StopOnce stopOnce = new StopOnce();
    private final Promise<Unit> running = Promise.promise();
    private final AtomicInteger runs = new AtomicInteger();

    @Test
    void stop_calledWhileTheFirstRuns_doesNotRunAgain_andReportsTheFirstOutcome() {
        var first = stop();
        var second = stop();

        assertThat(runs).as("the stop ran once").hasValue(1);
        assertThat(second.isResolved()).as("the second call waits for the running stop").isFalse();

        var failure = Causes.cause("close refused").<Unit> result();

        running.resolve(failure);

        assertThat(first.await(timeSpan(10).seconds())).isEqualTo(failure);
        assertThat(second.await(timeSpan(10).seconds())).isEqualTo(failure);
    }

    @Test
    void stop_oneCallerGivesUp_theOthersStillGetTheRealOutcome() {
        stop();
        stop().cancel();

        var third = stop();

        assertThat(third.isResolved()).as("the stop is still running").isFalse();

        running.resolve(Result.unitResult());

        assertThat(third.await(timeSpan(10).seconds()).isSuccess()).isTrue();
    }

    @Test
    void stop_firstCallerGivesUp_aLaterCallerStillGetsTheRealOutcome() {
        stop().cancel();

        var later = stop();

        assertThat(later.isResolved()).as("the stop is still running").isFalse();

        running.resolve(Result.unitResult());

        assertThat(later.await(timeSpan(10).seconds()).isSuccess()).isTrue();
    }

    private Promise<Unit> stop() {
        return stopOnce.stop(() -> {
            runs.incrementAndGet();

            return running;
        });
    }
}
