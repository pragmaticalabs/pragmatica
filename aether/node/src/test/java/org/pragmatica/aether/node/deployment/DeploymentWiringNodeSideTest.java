// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.node.deployment;

import java.util.List;
import java.util.function.Consumer;

import org.junit.jupiter.api.Test;
import org.pragmatica.aether.deployment.cluster.fsm2.MembershipSlice;
import org.pragmatica.aether.deployment.membership.committed.NodeRecordApplier.NodeSide;
import org.pragmatica.aether.slice.kvstore.AetherKey;
import org.pragmatica.aether.slice.kvstore.AetherValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.DeploymentEngine;
import org.pragmatica.aether.slice.kvstore.AetherValue.NodeRecordValue;
import org.pragmatica.aether.slice.kvstore.BootToken;
import org.pragmatica.aether.slice.kvstore.NodePhase;
import org.pragmatica.aether.slice.kvstore.NodeRecordRole;
import org.pragmatica.cluster.state.kvstore.IncarnationTag;
import org.pragmatica.cluster.state.kvstore.KVCommand;
import org.pragmatica.cluster.state.kvstore.KVNotificationRouter;
import org.pragmatica.cluster.state.kvstore.KVStore;
import org.pragmatica.cluster.state.kvstore.ReplicaEntry;
import org.pragmatica.lang.Option;
import org.pragmatica.messaging.MessageRouter;

import static org.assertj.core.api.Assertions.assertThat;
import static org.pragmatica.aether.node.deployment.Fsm2Harness.PEER;
import static org.pragmatica.aether.node.deployment.Fsm2Harness.SELF;


/// Lane L7a at the wiring site: a FSM2 core constructs exactly one node-side holder and routes its own committed record
/// to it through the KV routes it registers; a worker constructs none.
class DeploymentWiringNodeSideTest {
    @Test
    void fsm2Core_holdsOneNodeSide_fedByItsOwnCommittedRecord() {
        try (var harness = new Fsm2Harness(DeploymentEngine.FSM2, false)) {
            registerRoutes(harness);

            assertThat(harness.wiring.nodeSideHolder()
                                     .map(holder -> holder.nodeSide())).as("Init on the global ring")
                      .isEqualTo(Option.some(NodeSide.nodeSide(SELF, MembershipSlice.GLOBAL_RING)));

            plant(harness, AetherKey.NodeRecordKey.nodeRecordKey(PEER), nodeRecord(5L));
            assertThat(harness.wiring.nodeSideHolder()
                                     .map(holder -> holder.nodeSide().applied().ep())).as("another node's record")
                      .isEqualTo(Option.some(0L));

            plant(harness, AetherKey.NodeRecordKey.nodeRecordKey(SELF), nodeRecord(2L));
            assertThat(harness.wiring.nodeSideHolder()
                                     .map(holder -> holder.nodeSide().applied().ep())).as("this node's record")
                      .isEqualTo(Option.some(2L));
            assertThat(harness.wiring.nodeSideHolder()
                                     .map(holder -> holder.nodeSide().self())).isEqualTo(Option.some(SELF));
        }
    }

    @Test
    void fsm2Worker_holdsNoNodeSide() {
        try (var harness = new Fsm2Harness(DeploymentEngine.FSM2, true)) {
            assertThat(harness.wiring.nodeSideHolder().isPresent()).isFalse();
        }
    }

    private static void registerRoutes(Fsm2Harness harness) {
        var builder = KVNotificationRouter.<AetherKey, AetherValue> builder(AetherKey.class);

        harness.wiring.registerKv(builder);
        builder.build().asRouteEntries().forEach(entry -> register(harness, entry));
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private static void register(Fsm2Harness harness, MessageRouter.Entry<?> entry) {
        entry.entries().forEach(route -> harness.router.addRoute((Class) route.first(), (Consumer) route.last()));
    }

    /// A committed record as the leader's effect reaches the store (the path `Fsm2RoutesTest` plants it on).
    @SuppressWarnings({"unchecked", "rawtypes"})
    private static void plant(Fsm2Harness harness, AetherKey key, AetherValue value) {
        var raw = (KVStore) harness.store;
        var revision = raw.committedRevision();

        raw.applyEffects(new ReplicaEntry(IncarnationTag.NONE, revision, revision, "plant", List.of(new KVCommand.Put(key, value))));
    }

    private static NodeRecordValue nodeRecord(long epoch) {
        return NodeRecordValue.nodeRecordValue(epoch,
                                               NodePhase.ACTIVE,
                                               NodeRecordRole.CORE,
                                               Option.none(),
                                               Option.none(),
                                               Option.none(),
                                               Option.some(BootToken.bootToken(0xB1L)),
                                               Option.none(),
                                               Option.none(),
                                               Option.none(),
                                               0L,
                                               0,
                                               Option.none());
    }
}
