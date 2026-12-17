// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.resource;

import java.util.stream.Stream;

import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;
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

    @TestFactory
    Stream<DynamicTest> fixedClientText_neverCarriesStoredCauseText() {
        return stream(Stream.of(named("ConfigError.ParseFailed", new ConfigError.ParseFailed("settings.toml", SENTINEL)),
                                named("HttpClientError.DeserializationFailed", new HttpClientError.DeserializationFailed(SENTINEL, "{}")),
                                named("HttpClientError.SerializationFailed", new HttpClientError.SerializationFailed(SENTINEL)),
                                named("JsonSettingsError.InvalidOption", new JsonSettingsError.InvalidOption("timeout", "abc", SENTINEL))),
                      FixedClientTextResourceApiTest::assertHidesSentinel);
    }

    @Test
    void invalidRequest_clientMessageNeverCarriesTheBuildFailureText() {
        assertHidesSentinel(new HttpClientError.InvalidRequest("/x", SENTINEL));
    }

    private static void assertHidesSentinel(Cause cause) {
        assertThat(cause.message()).contains(SENTINEL);
        assertThat(cause.clientMessage()).doesNotContain(SENTINEL);
    }
}
