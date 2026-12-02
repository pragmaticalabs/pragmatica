// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.cluster;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BiConsumer;

import org.junit.jupiter.api.Test;
import org.pragmatica.aether.artifact.Artifact;
import org.pragmatica.aether.slice.kvstore.AetherKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.SliceObservedKey;
import org.pragmatica.aether.slice.kvstore.AetherValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.Generation;
import org.pragmatica.aether.slice.kvstore.AetherValue.ProcessIncarnation;
import org.pragmatica.aether.slice.kvstore.AetherValue.SliceObservedState;
import org.pragmatica.aether.slice.kvstore.AetherValue.SliceObservedValue;
import org.pragmatica.aether.slice.kvstore.SliceRowSource;
import org.pragmatica.cluster.state.kvstore.KVStore;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.lang.Option;

import static org.assertj.core.api.Assertions.assertThat;

/// #3413 P11a G37 (lane-2 survivor s02): the floor's inputs ([SliceOwnershipQuery#floorOf]) carry for each artifact the nodes that HOLD a live
/// instance (`hosts`, in any live state) and, apart, the nodes whose instance is ACTIVE (`active`). A node still LOADING hosts the artifact
/// without counting as capacity; a `hosts` restricted to ACTIVE would let a drain skip an artifact its candidate is still bringing up.
class SliceOwnershipQueryFloorTest {
    private static final NodeId LOADING_NODE = NodeId.nodeId("core-1").unwrap();
    private static final NodeId ACTIVE_NODE = NodeId.nodeId("core-2").unwrap();
    private static final Artifact ARTIFACT = Artifact.artifact("org.example:orders:1.0.0").unwrap();

    private final MapStore store = new MapStore();
    private final Map<NodeId, Long> tokens = new HashMap<>();
    private final SliceRowSource rows = SliceRowSource.observed(node -> tokens.getOrDefault(node, 0L));

    @Test
    void floorOf_aNodeStillLoading_hostsTheArtifactWithoutBeingActive() {
        store.put(SliceObservedKey.sliceObservedKey(LOADING_NODE, ARTIFACT), row(SliceObservedState.LOADING, 0L));
        store.put(SliceObservedKey.sliceObservedKey(ACTIVE_NODE, ARTIFACT), row(SliceObservedState.ACTIVE, 0L));

        var hostings = SliceOwnershipQuery.floorOf(store, rows, Set.of(LOADING_NODE, ACTIVE_NODE)).hostings();

        assertThat(hostings).singleElement().satisfies(hosting -> {
            assertThat(hosting.hosts()).as("s02: hosts holds every live instance, LOADING included").containsExactlyInAnyOrder(LOADING_NODE, ACTIVE_NODE);
            assertThat(hosting.active()).as("active holds only the ACTIVE instance").containsExactly(ACTIVE_NODE);
        });
    }

    private static SliceObservedValue row(SliceObservedState state, long token) {
        return new SliceObservedValue(state, 1L, new Generation(1L, 1L), new ProcessIncarnation(1L, token), Option.none(), false, 0, List.of(), 0L);
    }

    /// A store whose `forEach` and `get` read a plain map: the readers only scan and look up slice targets.
    private static final class MapStore extends KVStore<AetherKey, AetherValue> {
        private final Map<AetherKey, AetherValue> storage = new HashMap<>();

        MapStore() {
            super(null, null, null);
        }

        void put(AetherKey key, AetherValue value) {
            storage.put(key, value);
        }

        @Override
        public Option<AetherValue> get(AetherKey key) {
            return Option.option(storage.get(key));
        }

        @Override
        public <KK, VV> void forEach(Class<KK> keyClass, Class<VV> valueClass, BiConsumer<KK, VV> consumer) {
            storage.forEach((key, value) -> accept(keyClass, valueClass, consumer, key, value));
        }

        @SuppressWarnings("unchecked")
        private static <KK, VV> void accept(Class<KK> keyClass, Class<VV> valueClass, BiConsumer<KK, VV> consumer, Object key, Object value) {
            if (keyClass.isInstance(key) && valueClass.isInstance(value)) {
                consumer.accept((KK) key, (VV) value);
            }
        }
    }
}
