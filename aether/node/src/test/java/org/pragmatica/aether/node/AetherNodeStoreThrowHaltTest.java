// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.node;

import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.pragmatica.aether.resource.ResourceProvider;
import org.pragmatica.aether.slice.kvstore.AetherKey;
import org.pragmatica.aether.slice.kvstore.AetherValue;
import org.pragmatica.cluster.state.kvstore.KVCommand;
import org.pragmatica.config.ConfigService;
import org.pragmatica.config.ConfigurationProvider;
import org.pragmatica.lang.Option;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.fail;
import static org.pragmatica.lang.io.TimeSpan.timeSpan;

/// #4775 — on a node built with the production sink, a throw in the store's apply reaches the halt with exit code 70, and so
/// does a voter-change listener's throw, which the engine hands to the same store (`RabiaVoterListenerThrowTest` pins that half).
/// The halt is recorded instead of taken; everything else is the node's own wiring.
class AetherNodeStoreThrowHaltTest {
    @TempDir
    Path tempDir;

    private final List<Integer> halts = new CopyOnWriteArrayList<>();
    private AetherNode node;

    @BeforeEach
    void boot() {
        var config = AetherNodeContentStorageWarnBootTest.minimalConfig(Option.none(),
                                                                       Option.none(),
                                                                       ConfigurationProvider.builder().build(),
                                                                       tempDir);

        node = AetherNode.aetherNode(config, AetherNode.haltingDispatcherSink(halts::add))
                         .onFailure(cause -> fail("boot must succeed: " + cause.message()))
                         .unwrap();
    }

    @AfterEach
    void tearDown() {
        node.stop()
            .await(timeSpan(10).seconds());
        ConfigService.clear();
        ResourceProvider.clear();
    }

    /// A null value is the one command found that throws while it is applied.
    @Test
    @Timeout(value = 60, unit = SECONDS)
    void throwInTheStoresApply_haltsTheNodeWithCode70() {
        var store = node.kvStore();
        var poison = store.createBatch(List.of(new KVCommand.Put<AetherKey, AetherValue>(AetherKey.LogLevelKey.forLogger("h4775"), null)));

        assertThat(halts).as("control: nothing halts before the throw").isEmpty();
        assertThatThrownBy(() -> store.processCommitted(poison, 1L)).isInstanceOf(NullPointerException.class);
        assertThat(halts).containsExactly(70);
    }

    @Test
    @Timeout(value = 60, unit = SECONDS)
    void stopOwner_fromAVoterChangeListener_haltsTheNodeWithCode70() {
        node.kvStore().stopOwner("voter-change listener", new IllegalStateException("h4775"));

        assertThat(halts).containsExactly(70);
    }
}
