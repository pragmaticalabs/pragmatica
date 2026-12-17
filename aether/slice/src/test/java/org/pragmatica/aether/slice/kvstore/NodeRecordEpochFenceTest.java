// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.

package org.pragmatica.aether.slice.kvstore;

import java.util.List;

import io.netty.buffer.ByteBuf;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.pragmatica.aether.slice.kvstore.AetherValue.NodeRecordValue;
import org.pragmatica.cluster.state.kvstore.KVCommand.Put;
import org.pragmatica.cluster.state.kvstore.KVStore;
import org.pragmatica.cluster.state.kvstore.StructuredKey;
import org.pragmatica.lang.Option;
import org.pragmatica.messaging.MessageRouter;
import org.pragmatica.serialization.Deserializer;
import org.pragmatica.serialization.Serializer;

import static org.assertj.core.api.Assertions.assertThat;

/// Invariant RecordEpochStepMonotonic (membership plan lane L1): a [NodeRecordValue] is written only as the immediate
/// successor of the committed row. The one enforcer is the `KVStore` applier arm of `VersionFenced`; these tests drive that
/// arm through a test key, so they pin that the value is on the chain (`fenceVersion` is `recordEpoch`) and that the arm
/// refuses an equal epoch and a jump. A refused write mutates nothing, so each case reads the committed row back.
class NodeRecordEpochFenceTest {
    private record TestKey(String name) implements StructuredKey {}

    private static final TestKey KEY = new TestKey("node-record");

    private KVStore<StructuredKey, Object> store;

    private static Serializer stubSerializer() {
        return new Serializer() {
            @Override public <T> void write(ByteBuf byteBuf, T object) {}
        };
    }

    private static Deserializer stubDeserializer() {
        return new Deserializer() {
            @Override public <T> T read(ByteBuf byteBuf) {
                return null;
            }
        };
    }

    @BeforeEach
    void setUp() {
        store = new KVStore<>(MessageRouter.mutable(), stubSerializer(), stubDeserializer());
    }

    private void put(StructuredKey key, Object value) {
        store.process(store.createBatch(List.of(new Put<>(key, value))));
    }

    private Object stored(StructuredKey key) {
        return store.get(key)
                    .or((Object) null);
    }

    private static NodeRecordValue record(long recordEpoch, NodePhase phase) {
        return NodeRecordValue.nodeRecordValue(recordEpoch,
                                               phase,
                                               NodeRecordRole.CORE,
                                               Option.none(),
                                               Option.none(),
                                               Option.none(),
                                               Option.none(),
                                               Option.none(),
                                               Option.none(),
                                               Option.none(),
                                               0L,
                                               0,
                                               Option.none());
    }

    @Test
    void firstWrite_isAccepted_atAnyEpoch() {
        put(KEY, record(1, NodePhase.RESERVED));

        assertThat(stored(KEY)).isEqualTo(record(1, NodePhase.RESERVED));
    }

    @Test
    void put_atCommittedPlusOne_isAccepted() {
        put(KEY, record(1, NodePhase.RESERVED));
        put(KEY, record(2, NodePhase.PROVISIONING));

        assertThat(stored(KEY)).isEqualTo(record(2, NodePhase.PROVISIONING));
    }

    @Test
    void put_atTheCommittedEpoch_isRefused_evenWithAnotherPhase() {
        put(KEY, record(1, NodePhase.RESERVED));
        put(KEY, record(1, NodePhase.PROVISIONING));

        assertThat(stored(KEY)).as("an equal epoch is the second writer of a lost-update race").isEqualTo(record(1, NodePhase.RESERVED));
    }

    @Test
    void put_atCommittedPlusTwo_isRefused() {
        put(KEY, record(1, NodePhase.RESERVED));
        put(KEY, record(3, NodePhase.ACTIVE));

        assertThat(stored(KEY)).as("a jump is a write built on a stale read").isEqualTo(record(1, NodePhase.RESERVED));
    }

    @Test
    void put_belowTheCommittedEpoch_isRefused() {
        put(KEY, record(1, NodePhase.RESERVED));
        put(KEY, record(2, NodePhase.PROVISIONING));
        put(KEY, record(1, NodePhase.RESERVED));

        assertThat(stored(KEY)).isEqualTo(record(2, NodePhase.PROVISIONING));
    }
}
