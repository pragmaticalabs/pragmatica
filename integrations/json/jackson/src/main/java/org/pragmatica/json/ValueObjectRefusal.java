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


/// The exception a value object deserializer hands Jackson's instantiation-problem path when the factory refuses a value.
/// Jackson's contract takes a `Throwable`, so the refusal rides in one: its message is the refusal's `message()` (what
/// Jackson's wrapper has always shown in logs), and the refusal itself stays typed, so [JsonError#fromException] can hand
/// the domain cause's `clientMessage()` to the client instead of reading any exception text.
final class ValueObjectRefusal extends IllegalArgumentException {
    private static final long serialVersionUID = 1L;

    private final transient Cause refusal;

    ValueObjectRefusal(Cause refusal) {
        super(refusal.message());
        this.refusal = refusal;
    }

    Cause refusal() {
        return refusal;
    }
}
