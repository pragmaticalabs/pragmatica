// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.node.assembly;

import java.util.List;
import java.util.function.Predicate;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.pragmatica.aether.slice.kvstore.AetherKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.NodeDepartureKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.NodeRecordKey;
import org.pragmatica.aether.slice.kvstore.AetherValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.DepartureCause;
import org.pragmatica.aether.slice.kvstore.AetherValue.DepartureState;
import org.pragmatica.aether.slice.kvstore.AetherValue.NodeDepartureValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.NodeRecordValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.ProcessIncarnation;
import org.pragmatica.aether.slice.kvstore.NodePhase;
import org.pragmatica.aether.slice.kvstore.NodeRecordRole;
import org.pragmatica.cluster.state.kvstore.IncarnationTag;
import org.pragmatica.cluster.state.kvstore.KVCommand;
import org.pragmatica.cluster.state.kvstore.KVStore;
import org.pragmatica.cluster.state.kvstore.ReplicaEntry;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.messaging.MessageRouter;
import org.pragmatica.serialization.Serializer;

import io.netty.buffer.ByteBuf;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.fail;
import static org.pragmatica.lang.Option.none;
import static org.pragmatica.lang.Option.some;


/// #4757: a yes stops the node that asks, so only its committed member record counts, and only in a phase it cannot leave.
class DepartedByRecordTest {
    private static final NodeId PEER = NodeId.nodeId("node-peer").unwrap();

    private final KVStore<AetherKey, AetherValue> store = new KVStore<>(MessageRouter.mutable(), noopSerializer(), null);
    private final Predicate<NodeId> departed = MembershipAssembly.departedByRecord(store);

    @ParameterizedTest
    @EnumSource(value = NodePhase.class, names = {"DEPARTED", "TERMINATED", "FREED"})
    void departedRecord_isDeparted(NodePhase phase) {
        apply(NodeRecordKey.nodeRecordKey(PEER), record(phase));

        assertThat(departed.test(PEER)).isTrue();
    }

    @ParameterizedTest
    @EnumSource(value = NodePhase.class, names = {"DEPARTED", "TERMINATED", "FREED"}, mode = EnumSource.Mode.EXCLUDE)
    void recordInAnyOtherPhase_isNotDeparted(NodePhase phase) {
        apply(NodeRecordKey.nodeRecordKey(PEER), record(phase));

        assertThat(departed.test(PEER)).isFalse();
    }

    @Test
    void noRecord_isNotDeparted() {
        assertThat(departed.test(PEER)).isFalse();
    }

    /// A STALE departure can be withdrawn when the node is heard again: answering on it would stop a healthy node.
    @Test
    void staleDepartureOfAnActiveMember_isNotDeparted() {
        apply(NodeRecordKey.nodeRecordKey(PEER), record(NodePhase.ACTIVE));
        apply(new NodeDepartureKey(PEER),
              new NodeDepartureValue(DepartureState.DEPARTED,
                                     1L,
                                     new ProcessIncarnation(1L, 1L),
                                     some(DepartureCause.STALE),
                                     1L));

        assertThat(store.getTyped(new NodeDepartureKey(PEER), NodeDepartureValue.class).isPresent())
            .as("control: the store holds the departure").isTrue();
        assertThat(departed.test(PEER)).isFalse();
    }

    /// The record as the leader's effect reaches the store: the keys are leader-authorized, so a plain put is refused.
    private void apply(AetherKey key, AetherValue value) {
        var revision = store.committedRevision();

        store.applyEffects(new ReplicaEntry(IncarnationTag.NONE,
                                            revision,
                                            revision,
                                            "plant",
                                            List.of(new KVCommand.Put<>(key, value))))
             .onFailure(cause -> fail("instrument: the record must be applied: " + cause.message()));
    }

    private static NodeRecordValue record(NodePhase phase) {
        return NodeRecordValue.nodeRecordValue(1L,
                                               phase,
                                               NodeRecordRole.CORE,
                                               none(),
                                               none(),
                                               none(),
                                               none(),
                                               none(),
                                               none(),
                                               none(),
                                               0L,
                                               0,
                                               none());
    }

    private static Serializer noopSerializer() {
        return new Serializer() {
            @Override
            public <T> void write(ByteBuf byteBuf, T object) {}
        };
    }
}
