/*
 *  Copyright (c) 2025 Sergiy Yevtushenko.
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
package org.pragmatica.json;

import org.pragmatica.lang.Cause;

import tools.jackson.databind.DeserializationContext;


/// The one carrier of a read-side refusal that OUR deserializer code authors (a value object factory's refusal, a missing
/// or null member, a `Patch` in an unsupported position, a `Result` that is not an object). Jackson's failure channel
/// takes a `Throwable`, so the refusal rides in one: its message is the refusal's `message()` (what Jackson's wrapper
/// shows in logs), and the refusal itself stays typed, so [JsonError#fromException] hands the client that cause's
/// `clientMessage()` and never reads any exception text. Only Jackson's own exceptions (malformed JSON, mismatches it
/// detects itself) are mapped to the fixed [JsonError] shapes.
///
/// Write-side failures are not refusals: they are server faults that answer 500 and keep Jackson's own exceptions.
final class JsonRefusal extends IllegalArgumentException {
    private static final long serialVersionUID = 1L;

    private final transient Cause refusal;

    private JsonRefusal(Cause refusal) {
        super(refusal.message());
        this.refusal = refusal;
    }

    Cause refusal() {
        return refusal;
    }

    /// Fails the read with `refusal` as Jackson's instantiation problem for `type`: the exception names the type and
    /// carries the refusal, so it is found anywhere on the cause chain however Jackson wraps it further out.
    static <T> T refuse(DeserializationContext context, Class<?> type, Cause refusal) {
        throw context.instantiationException(type, new JsonRefusal(refusal));
    }
}
