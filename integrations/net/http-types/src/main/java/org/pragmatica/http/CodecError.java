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
package org.pragmatica.http;

import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.utils.Causes;


public sealed interface CodecError extends Cause {
    record SerializationFailed(String message, Option<Cause> source) implements CodecError {
        @Override
        public String clientMessage() {
            return "Serialization failed";
        }
    }

    /// A body the codec could not read. A typed source carries the request's own diagnostics (the target type, the field
    /// path, a value object's refusal), so the client text is the source's `clientMessage()`, never its `message()`. A
    /// source that is a caught throwable (or none) leaves the fixed text: a throwable's text is not the client's to read.
    record DeserializationFailed(String message, Option<Cause> source) implements CodecError {
        private static final String CLIENT_TEXT = "Deserialization failed";

        @Override
        public String clientMessage() {
            return source.filter(held -> !(held instanceof Causes.ThrowableCause))
                         .map(Cause::clientMessage)
                         .or(CLIENT_TEXT);
        }
    }

    static CodecError serializationFailed(String message, Cause source) {
        return new SerializationFailed(message, Option.option(source));
    }

    static CodecError deserializationFailed(String message, Cause source) {
        return new DeserializationFailed(message, Option.option(source));
    }

    static CodecError fromSerializationThrowable(Throwable t) {
        return new SerializationFailed("Serialization failed: " + t.getMessage(),
                                       Option.option(Causes.fromThrowable(t)));
    }

    static CodecError fromDeserializationThrowable(Throwable t) {
        return new DeserializationFailed("Deserialization failed: " + t.getMessage(),
                                         Option.option(Causes.fromThrowable(t)));
    }
}
