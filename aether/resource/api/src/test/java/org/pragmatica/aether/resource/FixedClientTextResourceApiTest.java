// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.resource;

import java.util.stream.Stream;

import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;
import org.pragmatica.aether.resource.aspect.TransactionError;
import org.pragmatica.aether.resource.config.ConfigError;
import org.pragmatica.aether.resource.http.HttpClientError;
import org.pragmatica.aether.resource.json.JsonSettingsError;
import org.pragmatica.lang.Cause;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.DynamicTest.stream;
import static org.junit.jupiter.api.Named.named;


/// #2108 (C-2108-1): each cause type that embeds another cause's text declares a FIXED client text naming its failure
/// class. The stored text carries a sentinel: `message()` keeps it for logs (the control), `clientMessage()` never does.
class FixedClientTextResourceApiTest {
    private static final String SENTINEL = "SECRET-/etc/x";
    private static final String HELD_CLIENT_TEXT = "held client text";
    private static final Cause HELD = new Cause() {
        @Override
        public String message() {
            return SENTINEL;
        }

        @Override
        public String clientMessage() {
            return HELD_CLIENT_TEXT;
        }
    };

    @TestFactory
    Stream<DynamicTest> fixedClientText_neverCarriesStoredCauseText() {
        return stream(Stream.of(named("ConfigError.ParseFailed", new ConfigError.ParseFailed("settings.toml", SENTINEL)),
                                named("HttpClientError.DeserializationFailed", new HttpClientError.DeserializationFailed(SENTINEL, "{}")),
                                named("HttpClientError.SerializationFailed", new HttpClientError.SerializationFailed(SENTINEL)),
                                named("JsonSettingsError.InvalidOption", new JsonSettingsError.InvalidOption("timeout", "abc", SENTINEL))),
                      FixedClientTextResourceApiTest::assertHidesSentinel);
    }

    /// #4080 (C-2108-2): a type that holds a cause derives its client text from the held cause's `clientMessage()`.
    @Test
    void replicationRefused_clientMessageDerivesFromTheHeldClientText() {
        var refused = new TopicConfigError.ReplicationRefused(HELD);

        assertThat(refused.message()).contains(SENTINEL);
        assertThat(refused.clientMessage()).doesNotContain(SENTINEL).contains(HELD_CLIENT_TEXT);
    }

    @Test
    void invalidRequest_clientMessageNeverCarriesTheBuildFailureText() {
        assertHidesSentinel(new HttpClientError.InvalidRequest("/x", SENTINEL));
    }

    /// #4081: the transaction errors keep the failure's detail in `message()` for logs; their client text names only the transaction or operation.
    @Test
    void transactionErrors_clientMessageNeverCarriesTheFailureText() {
        assertHidesSentinel(TransactionError.transactionRolledBack("tx-1", new IllegalStateException(SENTINEL)));
        assertHidesSentinel(TransactionError.operationFailed("commit", new IllegalStateException(SENTINEL)));
    }

    private static void assertHidesSentinel(Cause cause) {
        assertThat(cause.message()).contains(SENTINEL);
        assertThat(cause.clientMessage()).doesNotContain(SENTINEL);
    }
}
