// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.config;

import java.util.List;
import java.util.Locale;
import java.util.stream.Stream;

import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.io.TimeSpan;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.DynamicTest.dynamicTest;

/// #4685: a config that names a removed timing key, or carries a timeout the runtime cannot honour, is refused at load
/// with a message naming the key and what applies instead.
class TimingKeysLoadRefusalTest {
    /// Red when: `channel_protection` loads again (nothing reads it), or the refusal does not state the fixed window, or it
    /// points at `hello`, which no node reads in this release.
    @Test
    void channelProtection_isRefused_namingTheFixedWindow() {
        assertThat(load("timeouts.cluster", "channel_protection = \"15s\"")).contains("[timeouts.cluster]")
                                                                               .contains("channel_protection")
                                                                               .contains("removed in rc6")
                                                                               .contains("is 15 s and no key changes it in this release")
                                                                               .doesNotContain("hello");
    }

    /// Red when: an `activating` longer than the default `activation_chain` loads; the chain bound would cut it at 90 s.
    @Test
    void activating_longerThanTheDefaultChain_isRefused_namingBothKeys() {
        assertThat(load("timeouts.deployment", "activating = \"3m\"")).contains("timeouts.deployment.activation_chain (90000ms)")
                                                                     .contains("timeouts.deployment.activating (180000ms)");
    }

    /// Red when: an `activation_chain` shorter than the default `activating` loads.
    @Test
    void activationChain_shorterThanTheDefaultActivating_isRefused_namingBothKeys() {
        assertThat(load("timeouts.deployment", "activation_chain = \"30s\"")).contains("timeouts.deployment.activation_chain (30000ms)")
                                                                             .contains("timeouts.deployment.activating (60000ms)");
    }

    /// Red when: a chain equal to `activating` is refused.
    @Test
    void activationChain_equalToActivating_loads() {
        assertThat(load("timeouts.deployment", "activating = \"3m\"\nactivation_chain = \"3m\"")).isEqualTo("loaded");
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

    /// Red when: a duration of `[timeouts]` may be zero, or shorter than the millisecond the runtime counts in. The keys come from the record
    /// itself, so a new duration without a check goes red. `apply_schema_pause_max` is the one duration that may be zero.
    @TestFactory
    Stream<DynamicTest> everyDurationBelowAMillisecond_isRefusedNamingItsKey() {
        var keys = durationKeys();

        assertThat(keys).as("the enumeration sees the record").hasSizeGreaterThan(25);

        return keys.stream()
                   .filter(key -> !key.equals("deployment.apply_schema_pause_max"))
                   .flatMap(key -> Stream.of("0s", "100us").map(value -> dynamicTest(key + " = " + value, () -> assertZeroRefused(key, value))));
    }

    /// Red when: a ping interval equal to or above `core_absence` loads; every node would fence itself in a healthy cluster.
    @ParameterizedTest
    @ValueSource(strings = {"10s", "11s"})
    void pingIntervalNotBelowCoreAbsence_isRefused(String ping) {
        assertThat(load("timeouts.cluster", "ping_interval = \"" + ping + "\"\ncore_absence = \"10s\"\ncommunity_absence = \"60s\""))
            .contains("timeouts.cluster.ping_interval (")
            .contains("must be strictly less than timeouts.cluster.core_absence");
    }

    /// Red when: a ping interval equal to or above `community_absence` loads; the core would read every node as absent.
    @ParameterizedTest
    @ValueSource(strings = {"20s", "21s"})
    void pingIntervalNotBelowCommunityAbsence_isRefused(String ping) {
        // Matched as one sentence: the older core_absence and stop-bound refusals hold both halves in two separate messages.
        assertThat(load("timeouts.cluster", "ping_interval = \"" + ping + "\"\ncommunity_absence = \"20s\""))
            .containsPattern("timeouts\\.cluster\\.ping_interval \\([^)]*\\) must be strictly less than timeouts\\.cluster\\.community_absence");
    }

    /// Red when: a value documented as "disables" is refused.
    @ParameterizedTest
    @CsvSource({"timeouts.invocation, max_retries = 0",
                "timeouts.invocation, max_retries = -1",
                "timeouts.deployment, apply_schema_pause_max = \"0s\""})
    void valueThatDisables_loads(String section, String line) {
        assertThat(load(section, line)).isEqualTo("loaded");
    }

    private static void assertZeroRefused(String key, String value) {
        var dot = key.indexOf('.');
        var message = load("timeouts." + key.substring(0, dot), key.substring(dot + 1) + " = \"" + value + "\"");
        var rule = key.equals("cluster.offline_buffer_cap") ? " (" : " must be positive";

        assertThat(message).contains("timeouts." + key + rule);
    }

    /// `<section>.<key>` of every duration in [TimeoutsConfig], spelled as in the TOML.
    private static List<String> durationKeys() {
        return Stream.of(TimeoutsConfig.class.getRecordComponents())
                     .flatMap(section -> Stream.of(section.getType().getRecordComponents())
                                               .filter(key -> key.getType() == TimeSpan.class)
                                               .map(key -> snakeCase(section.getName()) + "." + snakeCase(key.getName())))
                     .toList();
    }

    private static String snakeCase(String name) {
        return name.replaceAll("([A-Z])", "_$1").toLowerCase(Locale.ROOT);
    }

    /// The refusal message, or `loaded` when the document loads.
    private static String load(String section, String line) {
        return ConfigLoader.loadFromString("[" + section + "]\n" + line + "\n")
                           .fold(Cause::message, _ -> "loaded");
    }
}
