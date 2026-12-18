/*
 *  Copyright (c) 2023-2025 Sergiy Yevtushenko.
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
 *
 */

package org.pragmatica.lang;

import java.util.concurrent.atomic.AtomicBoolean;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.pragmatica.lang.io.TimeSpan.timeSpan;

/// [Promise#onTimeoutScheduler()] answers by the thread the scheduler's own factory made, never by the thread's name:
/// #749/#750 -- a continuation that blocks on a timeout scheduler thread stalls every other pending timeout, so a caller
/// that is about to block must be able to tell that thread from every other one, including a thread that only borrows the
/// name and a virtual thread.
class PromiseTimeoutSchedulerThreadTest {
    private static final String SCHEDULER_NAME = "promise-timeout-scheduler-9";

    @Test
    void onTimeoutScheduler_isTrue_onATaskRunByTheTimeoutScheduler() {
        var observed = Promise.<Boolean>promise(timeSpan(10).millis(), () -> Result.success(Promise.onTimeoutScheduler()))
                              .await()
                              .unwrap();

        assertThat(observed).isTrue();
    }

    @Test
    void onTimeoutScheduler_isFalse_onAPlatformThreadOnlyNamedLikeTheScheduler() throws InterruptedException {
        var observed = new AtomicBoolean(true);
        var thread = Thread.ofPlatform()
                           .name(SCHEDULER_NAME)
                           .unstarted(() -> observed.set(Promise.onTimeoutScheduler()));

        thread.start();
        thread.join();

        assertThat(observed.get()).as("a name is not a marker").isFalse();
    }

    @Test
    void onTimeoutScheduler_isFalse_onAVirtualThread() {
        var observed = Promise.<Boolean>promise(() -> Result.success(Promise.onTimeoutScheduler()))
                              .await()
                              .unwrap();

        assertThat(observed).isFalse();
    }

    @Test
    void onTimeoutScheduler_isFalse_onTheCallingThread() {
        assertThat(Promise.onTimeoutScheduler()).isFalse();
    }
}
