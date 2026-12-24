// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.node.deployment;

import java.util.List;
import java.util.Set;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;
import org.pragmatica.aether.deployment.membership.committed.QuorumServingMonitor;
import org.pragmatica.aether.deployment.membership.committed.QuorumServingRule.RequestClass;
import org.pragmatica.aether.slice.kvstore.AetherKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.QuorumHeartbeatKey;
import org.pragmatica.aether.slice.kvstore.AetherValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.DeploymentEngine;
import org.pragmatica.aether.slice.kvstore.AetherValue.NodeRecordValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.QuorumHeartbeatValue;
import org.pragmatica.aether.slice.kvstore.BootToken;
import org.pragmatica.aether.slice.kvstore.NodePhase;
import org.pragmatica.aether.slice.kvstore.NodeRecordRole;
import org.pragmatica.cluster.state.kvstore.IncarnationTag;
import org.pragmatica.cluster.state.kvstore.KVCommand;
import org.pragmatica.cluster.state.kvstore.KVNotificationRouter;
import org.pragmatica.cluster.state.kvstore.KVStore;
import org.pragmatica.cluster.state.kvstore.ReplicaEntry;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.lang.Option;
import org.pragmatica.messaging.MessageRouter;

import static org.assertj.core.api.Assertions.assertThat;
import static org.pragmatica.aether.node.deployment.Fsm2Harness.PEER;
import static org.pragmatica.aether.node.deployment.Fsm2Harness.SELF;

/// Lane L7h (ruling C-L9-1) at the wiring site: a FSM2 core builds its quorum monitor over the wiring's ONE node-side
/// holder, and the KV routes it registers deliver every committed `QuorumHeartbeatKey` put to that monitor. The node's own
/// ACTIVE record and a majority heartbeat make it serve; [DeploymentWiring#QUORUM_TIMEOUT] ticks without one halt it; a
/// later majority heartbeat resumes it (A-3, NoServingWithoutQuorum, MinorityEventuallyHalts).
class DeploymentWiringQuorumMonitorTest {
    private static final NodeId THIRD = NodeId.nodeId("core-3").unwrap();
    private static final Set<NodeId> VOTERS = Set.of(SELF, PEER, THIRD);

    /// Must-fail (c), v4248a N1: the monitor steps the wiring's holder, not a copy. A copy built from the holder's side would
    /// start equal and then miss every later step on either side.
    @Test
    void fsm2Core_quorumMonitor_sharesTheWiringsOneHolder() {
        try (var harness = new Fsm2Harness(DeploymentEngine.FSM2, false)) {
            registerRoutes(harness);
            var holder = harness.wiring.nodeSideHolder()
                                       .unwrap();
            var monitor = monitorOf(harness);

            plant(harness, AetherKey.NodeRecordKey.nodeRecordKey(SELF), activeRecord(2L));
            assertThat(monitor.nodeSide()).as("the record apply on the holder is the monitor's side")
                                          .isSameAs(holder.nodeSide());

            plant(harness, QuorumHeartbeatKey.INSTANCE, majorityHeartbeat(1L));
            assertThat(holder.nodeSide()
                             .quorum()
                             .serving()).as("the monitor's heartbeat step is the holder's side")
                                        .isTrue();
            assertThat(monitor.nodeSide()).isSameAs(holder.nodeSide());
        }
    }

    /// Must-fail (a): a node whose heartbeats stop halts after `QuorumTimeout` ticks, and not one tick earlier.
    @Test
    void fsm2Core_heartbeatsStop_haltsAfterQuorumTimeoutTicks() {
        try (var harness = new Fsm2Harness(DeploymentEngine.FSM2, false)) {
            registerRoutes(harness);
            var monitor = monitorOf(harness);

            plant(harness, AetherKey.NodeRecordKey.nodeRecordKey(SELF), activeRecord(2L));
            plant(harness, QuorumHeartbeatKey.INSTANCE, majorityHeartbeat(1L));
            assertThat(monitor.serves(RequestClass.ORDINARY)).as("an ACTIVE node on a majority heartbeat serves")
                                                             .isTrue();

            silentTicks(monitor, DeploymentWiring.QUORUM_TIMEOUT.ticks() - 1);
            assertThat(monitor.serves(RequestClass.ORDINARY)).as("one tick short of QuorumTimeout")
                                                             .isTrue();
            silentTicks(monitor, 1);
            assertThat(monitor.serves(RequestClass.ORDINARY)).as("QuorumTimeout ticks without a majority heartbeat halt it")
                                                             .isFalse();
        }
    }

    /// Must-fail (b): after a halt, a majority heartbeat with a higher slot, delivered through the KV route, resumes serving.
    @Test
    void fsm2Core_majorityHeartbeatAfterHalt_resumesServing() {
        try (var harness = new Fsm2Harness(DeploymentEngine.FSM2, false)) {
            registerRoutes(harness);
            var monitor = monitorOf(harness);

            plant(harness, AetherKey.NodeRecordKey.nodeRecordKey(SELF), activeRecord(2L));
            plant(harness, QuorumHeartbeatKey.INSTANCE, majorityHeartbeat(1L));
            silentTicks(monitor, DeploymentWiring.QUORUM_TIMEOUT.ticks());
            assertThat(monitor.serves(RequestClass.ORDINARY)).isFalse();

            plant(harness, QuorumHeartbeatKey.INSTANCE, majorityHeartbeat(2L));
            assertThat(monitor.serves(RequestClass.ORDINARY)).as("heartbeat-only serving: the healed node serves again")
                                                             .isTrue();
        }
    }

    @Test
    void fsm2Worker_buildsNoQuorumMonitor() {
        try (var harness = new Fsm2Harness(DeploymentEngine.FSM2, true)) {
            assertThat(harness.wiring.quorumServingMonitor()
                                     .isPresent()).isFalse();
        }
    }

    private static QuorumServingMonitor monitorOf(Fsm2Harness harness) {
        return harness.wiring.quorumServingMonitor()
                             .unwrap();
    }

    private static void silentTicks(QuorumServingMonitor monitor, int ticks) {
        for (var tick = 0; tick < ticks; tick++) {
            monitor.onTick(DeploymentWiring.QUORUM_TIMEOUT);
        }
    }

    private static void registerRoutes(Fsm2Harness harness) {
        var builder = KVNotificationRouter.<AetherKey, AetherValue> builder(AetherKey.class);

        harness.wiring.registerKv(builder);
        builder.build()
               .asRouteEntries()
               .forEach(entry -> register(harness, entry));
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private static void register(Fsm2Harness harness, MessageRouter.Entry<?> entry) {
        entry.entries()
             .forEach(route -> harness.router.addRoute((Class) route.first(), (Consumer) route.last()));
    }

    /// A committed value as the leader's effect reaches the store (the path `DeploymentWiringNodeSideTest` plants on).
    @SuppressWarnings({"unchecked", "rawtypes"})
    private static void plant(Fsm2Harness harness, AetherKey key, AetherValue value) {
        var raw = (KVStore) harness.store;
        var revision = raw.committedRevision();

        raw.applyEffects(new ReplicaEntry(IncarnationTag.NONE, revision, revision, "plant", List.of(new KVCommand.Put(key, value))));
    }

    private static QuorumHeartbeatValue majorityHeartbeat(long slot) {
        return QuorumHeartbeatValue.quorumHeartbeatValue(slot, VOTERS, VOTERS);
    }

    private static NodeRecordValue activeRecord(long epoch) {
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
