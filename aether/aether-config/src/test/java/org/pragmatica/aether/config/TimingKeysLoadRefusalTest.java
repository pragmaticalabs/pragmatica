// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.config;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.pragmatica.lang.Cause;

import static org.assertj.core.api.Assertions.assertThat;

/// #4685: a config that names a removed timing key, or carries a timeout the runtime cannot honour, is refused at load
/// with a message naming the key and what applies instead.
class TimingKeysLoadRefusalTest {
    /// Red when: `channel_protection` loads again (nothing reads it), or the refusal does not say that `hello` sets the window.
    @Test
    void channelProtection_isRefused_namingHello() {
        assertThat(load("timeouts.cluster", "channel_protection = \"15s\"")).contains("[timeouts.cluster]")
                                                                               .contains("channel_protection")
                                                                               .contains("removed in rc6")
                                                                               .contains("three times the hello timeout");
    }

    /// Red when: `max_lifecycle_retries` loads again (nothing reads it), or the refusal does not say what bounds the retries.
    @Test
    void maxLifecycleRetries_isRefused_namingTheRetryDelay() {
        assertThat(load("timeouts.deployment", "max_lifecycle_retries = 60")).contains("[timeouts.deployment]")
                                                                                .contains("max_lifecycle_retries")
                                                                                .contains("removed in rc6")
                                                                                .contains("transition_retry_delay");
    }

    /// Red when: a `[dht.replication]` cooldown key loads again (nothing paces replication by it), or its refusal names no substitute.
    @ParameterizedTest
    @ValueSource(strings = {"cooldown_delay = \"10s\"", "cooldown_delay_ms = 10000", "cooldown_rate = 10000"})
    void replicationCooldownKey_isRefused_namingTheRepairInterval(String line) {
        assertThat(load("dht.replication", line)).contains("[dht.replication]")
                                                 .contains(line.substring(0, line.indexOf(' ')))
                                                 .contains("removed in rc6")
                                                 .contains("[timeouts.dht] anti_entropy_interval");
    }

    /// The refusal message, or `loaded` when the document loads.
    private static String load(String section, String line) {
        return ConfigLoader.loadFromString("[" + section + "]\n" + line + "\n")
                           .fold(Cause::message, _ -> "loaded");
    }
}
