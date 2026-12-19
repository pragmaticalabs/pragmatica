// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.slice;

import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.Test;
import org.pragmatica.config.ConfigSource;
import org.pragmatica.config.ConfigurationProvider;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Result;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.fail;

/// #4080 (C-2108-2): `StreamPublisher.StreamPublisherError.PrecedingEventFailed` holds the cause of the earlier failed event and
/// derives its client text from that cause's `clientMessage()`, never from its `message()`. The held cause hides the sentinel in
/// `message()` (the control: the type's own `message()` keeps it for logs) and gives its own `clientMessage()`.
class FixedClientTextSliceApiTest {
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

    @Test
    void precedingEventFailed_clientTextDerivesFromTheHeldClientText() {
        var failed = StreamPublisher.StreamPublisherError.PrecedingEventFailed.precedingEventFailed(3, HELD);

        assertThat(failed.message()).contains(SENTINEL);
        assertThat(failed.clientMessage()).doesNotContain(SENTINEL).contains(HELD_CLIENT_TEXT).contains("partition 3");
    }

    /// #4081: the facade's malformed-value refusal is a base cause built from the reader's cause, so its client text is that cause's
    /// `clientMessage()`, never its `message()` (the reader here fails with a cause that hides the sentinel).
    @Test
    void malformedValueRefusal_clientTextDerivesFromTheReaderCausesClientText() {
        var facade = ConfigProviderFacade.configProviderFacade("org.example:probe:1.0.0", new FailingProvider());

        facade.requireInt("app", "port")
              .onSuccess(value -> fail("a failing reader bound " + value))
              .onFailure(cause -> assertThat(cause.message()).contains(HELD_CLIENT_TEXT))
              .onFailure(cause -> assertThat(cause.clientMessage()).doesNotContain(SENTINEL).contains(HELD_CLIENT_TEXT));
    }

    private static final class FailingProvider implements ConfigurationProvider {
        @Override
        public List<ConfigSource> sources() {
            return List.of();
        }

        @Override
        public Option<String> getString(String key) {
            return Option.none();
        }

        @Override
        public Result<Option<Integer>> getInt(String key) {
            return HELD.result();
        }

        @Override
        public Set<String> keys() {
            return Set.of();
        }

        @Override
        public Map<String, String> asMap() {
            return Map.of();
        }

        @Override
        public String name() {
            return "failing";
        }
    }
}
