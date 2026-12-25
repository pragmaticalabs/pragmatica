// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.slice.kvstore;

import java.util.Map;

import org.pragmatica.aether.slice.kvstore.AetherKey.ConfigKey;
import org.pragmatica.aether.slice.kvstore.AetherValue.ConfigValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.GossipKeyRotationValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.LogLevelValue;
import org.pragmatica.cluster.state.kvstore.KVCommand;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.lang.Cause;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.pragmatica.aether.slice.kvstore.BackupFixtures.codec;


/// A configuration key has two text forms: the stored one (`asString`), exact, and the printed one (`toString` and every
/// refusal), which masks the secret segment of the key.
class PrintedConfigKeyTest {
    private static final NodeId NODE = NodeId.nodeId("node-1").unwrap();
    private static final String SEGMENT = "planted-segment";
    private static final String KEY = "app-http.api-keys." + SEGMENT + ".roles";
    private static final String MASKED = "app-http.api-keys.<redacted>.roles";
    private static final BackupEntryCodec CODEC = BackupEntryCodec.backupEntryCodec(codec());

    @Test
    void printedForm_masksTheSegment_inBothScopes() {
        assertThat(ConfigKey.forKey(KEY)).hasToString("config/" + MASKED);
        assertThat(ConfigKey.forKey(KEY, NODE)).hasToString("config-node/node-1/" + MASKED);
    }

    @Test
    void printedCommand_masksTheSegment() {
        assertThat(new KVCommand.Put<>(ConfigKey.forKey(KEY), "value").toString()).contains(MASKED).doesNotContain(SEGMENT);
        assertThat(new KVCommand.Remove<>(ConfigKey.forKey(KEY)).toString()).contains(MASKED).doesNotContain(SEGMENT);
    }

    @Test
    void printedValue_masksTheSegment_andKeepsTheKeyExact() {
        var value = ConfigValue.configValue(KEY, "planted-value");

        assertThat(value.toString()).contains("key=" + MASKED).doesNotContain(SEGMENT).doesNotContain("planted-value");
        assertThat(value.key()).isEqualTo(KEY);
        assertThat(value.value()).isEqualTo("planted-value");
    }

    @Test
    void printedRotation_namesTheKeyIds_notTheKeys() {
        var value = new GossipKeyRotationValue(7, "planted-current", 6, "planted-previous", 1L);

        assertThat(value.toString()).contains("currentKeyId=7").contains("previousKeyId=6").doesNotContain("planted");
    }

    @Test
    void printedDocument_countsTheEntries_withoutPrintingThem() {
        var entries = Map.<AetherKey, AetherValue> of(ConfigKey.forKey("a.b"), ConfigValue.configValue("a.b", "planted-value"));

        assertThat(CODEC.encode(1L, entries).flatMap(CODEC::decode).unwrap().toString()).contains("entries=1")
                                                                                       .doesNotContain("a.b")
                                                                                       .doesNotContain("planted-value");
    }

    @Test
    void storedForm_isExact_andParsesBackToTheSameKey() {
        var clusterWide = ConfigKey.forKey(KEY);
        var nodeScoped = ConfigKey.forKey(KEY, NODE);

        assertThat(clusterWide.key()).isEqualTo(KEY);
        assertThat(clusterWide.asString()).isEqualTo("config/" + KEY);
        assertThat(nodeScoped.asString()).isEqualTo("config-node/node-1/" + KEY);
        assertThat(ConfigKey.configKey(clusterWide.asString()).unwrap()).isEqualTo(clusterWide);
        assertThat(ConfigKey.configKey(nodeScoped.asString()).unwrap()).isEqualTo(nodeScoped);
    }

    @Test
    void backupDocument_keepsTheStoredForm() {
        var entries = Map.<AetherKey, AetherValue> of(ConfigKey.forKey(KEY), ConfigValue.configValue(KEY, "admin"));

        assertThat(CODEC.encode(1L, entries).flatMap(CODEC::decode).unwrap().entries()).isEqualTo(entries);
    }

    @Test
    void refusedKeyText_isPrintedMasked() {
        assertThat(ConfigKey.configKey("config-node//" + KEY).fold(Cause::message, _ -> "accepted")).contains(MASKED)
                                                                                                     .doesNotContain(SEGMENT);
    }

    @Test
    void refusedBackupEntry_namesTheKeyMasked() {
        var entries = Map.<AetherKey, AetherValue> of(ConfigKey.forKey(KEY), LogLevelValue.logLevelValue("a.b", "INFO"));

        assertThat(CODEC.encode(1L, entries).fold(Cause::message, _ -> "accepted")).contains(MASKED).doesNotContain(SEGMENT);
    }
}
