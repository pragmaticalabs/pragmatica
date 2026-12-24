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

package org.pragmatica.dht;

import java.util.concurrent.locks.LockSupport;
import java.util.function.BooleanSupplier;

/// #4088: how a test waits for a consequence instead of a duration. A test that sleeps for a timer to fire passes or fails by the
/// timer's lateness; one that waits for the observable the firing leaves behind (a stored entry, a page sent, a page retired) holds by
/// the order of events, whatever the timer's lateness.
final class EventWait {
    /// A hang ceiling, not a margin: a condition that never comes true ends the wait here and the caller's assertion reports it.
    private static final long HANG_CEILING_NANOS = 15_000_000_000L;
    private static final long POLL_NANOS = 1_000_000L;

    private EventWait() {}

    /// Returns when `condition` holds, or at the hang ceiling when it never does; the caller's own assertion decides the verdict.
    static void until(BooleanSupplier condition) {
        var ceiling = System.nanoTime() + HANG_CEILING_NANOS;

        while (!condition.getAsBoolean() && System.nanoTime() < ceiling) {
            LockSupport.parkNanos(POLL_NANOS);
        }
    }
}
