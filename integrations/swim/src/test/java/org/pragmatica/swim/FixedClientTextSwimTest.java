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

import java.util.stream.Stream;

import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.TestFactory;
import org.pragmatica.lang.Cause;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.DynamicTest.stream;
import static org.junit.jupiter.api.Named.named;

/// #4080 (C-2108-2): each SWIM cause type that holds a caught throwable declares a FIXED client text naming its failure
/// class. The throwable carries a sentinel: `message()` keeps it for logs (the control), `clientMessage()` never does.
class FixedClientTextSwimTest {
    private static final String SENTINEL = "SECRET-/etc/x";
    private static final Throwable THROWABLE = new IllegalStateException(SENTINEL);

    @TestFactory
    Stream<DynamicTest> fixedClientText_neverCarriesThrowableText() {
        return stream(Stream.of(named("GossipEncryptionError.EncryptionFailed", new GossipEncryptionError.EncryptionFailed(THROWABLE)),
                                named("GossipEncryptionError.DecryptionFailed", new GossipEncryptionError.DecryptionFailed(THROWABLE)),
                                named("SwimError.TransportFailure", new SwimError.TransportFailure(THROWABLE)),
                                named("SwimError.ShutdownFailed", new SwimError.ShutdownFailed("close", THROWABLE)),
                                named("SwimError.SerializationFailure", new SwimError.SerializationFailure(THROWABLE))),
                      FixedClientTextSwimTest::assertHidesSentinel);
    }

    private static void assertHidesSentinel(Cause cause) {
        assertThat(cause.message()).contains(SENTINEL);
        assertThat(cause.clientMessage()).doesNotContain(SENTINEL);
    }
}
