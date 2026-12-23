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

import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;

import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Unit;


/// Stops one server once (#4356). The first call runs the stop; every other call, concurrent or later, gets the
/// outcome of that one stop, failure included.
///
/// Why: a stop terminates the event loop its own listeners run on, so a second stop of the same server waited for a
/// notification that could no longer be delivered, and reported a timeout for a server that had stopped.
final class StopOnce {
    private final AtomicBoolean requested = new AtomicBoolean();
    private final Promise<Unit> outcome = Promise.promise();

    /// Each caller gets a promise of its own: `Promise.timeout` fails the promise it is called on, and one caller's
    /// timeout must not become the outcome the others see.
    Promise<Unit> stop(Supplier<Promise<Unit>> action) {
        return requested.compareAndSet(false, true)
               ? action.get()
                       .withResult(outcome::resolve)
               : outcome.fold(Promise::resolved);
    }
}
