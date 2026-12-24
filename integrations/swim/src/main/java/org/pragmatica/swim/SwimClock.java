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
package org.pragmatica.swim;

/// The node's two clocks as [SwimProtocol] reads them, injected at its construction seam (#4559) so a test can step the wall
/// clock while no time passes. Both are in milliseconds, the unit of every SWIM window.
///
/// The two readings are told apart by name and are not comparable: subtract a reading only from a later one of the same clock.
interface SwimClock {
    /// Elapsed time from an arbitrary origin, possibly negative: only the difference of two readings means anything. A wall-clock
    /// step does not move it.
    long monotonicMillis();
    /// Epoch time. It steps when the wall clock is set.
    long wallMillis();

    static SwimClock systemClock() {
        return SystemSwimClock.INSTANCE;
    }

    enum SystemSwimClock implements SwimClock {
        INSTANCE;
        private static final long NANOS_PER_MILLI = 1_000_000L;
        @Override
        public long monotonicMillis() {
            return System.nanoTime() / NANOS_PER_MILLI;
        }
        @Override
        public long wallMillis() {
            return System.currentTimeMillis();
        }
    }
}
