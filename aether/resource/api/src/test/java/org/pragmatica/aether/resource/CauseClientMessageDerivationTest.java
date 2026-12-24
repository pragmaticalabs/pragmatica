// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.resource;

import java.util.stream.Stream;

import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.TestFactory;
import org.pragmatica.aether.resource.db.RowDecodeError;
import org.pragmatica.lang.Cause;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.DynamicTest.stream;
import static org.junit.jupiter.api.Named.named;


/// #2108: a cause that embeds another cause's text derives its client text from that cause's `clientMessage()`, never
/// its `message()`. The inner cause carries a marker in `message()` and hides it in `clientMessage()`.
class CauseClientMessageDerivationTest {
    private static final String MARKER = "SECRET-MARKER";

    private record Hiding() implements Cause {
        static Hiding hiding() {
            return new Hiding();
        }

        @Override
        public String message() {
            return "inner " + MARKER;
        }

        @Override
        public String clientMessage() {
            return "inner redacted";
        }
    }

    @TestFactory
    Stream<DynamicTest> embeddingTypes_clientMessageNeverCarriesInnerMessage() {
        var inner = Hiding.hiding();

        return stream(Stream.of(named("CreationFailed", ResourceProvisioningError.CreationFailed.creationFailed(String.class, "section", inner)),
                                named("ConfigLoadFailed", ResourceProvisioningError.ConfigLoadFailed.configLoadFailed("section", inner)),
                                named("RowDecode", new RowDecodeError.RowDecode("column", inner))),
                      CauseClientMessageDerivationTest::assertHidesMarker);
    }

    private static void assertHidesMarker(Cause cause) {
        assertThat(cause.message()).contains(MARKER);
        assertThat(cause.clientMessage()).doesNotContain(MARKER);
    }
}
