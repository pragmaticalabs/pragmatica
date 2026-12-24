// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.node.deployment;

import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;
import java.util.function.Function;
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
import org.pragmatica.lang.Promise;
import org.pragmatica.messaging.MessageRouter;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.pragmatica.aether.node.deployment.Fsm2Harness.PEER;
import static org.pragmatica.aether.node.deployment.Fsm2Harness.SELF;

/// Lane L7h (ruling C-L9-1) at the wiring site: a FSM2 core builds its quorum monitor over the wiring's ONE node-side
/// holder, and the KV routes it registers deliver every committed `QuorumHeartbeatKey` put to that monitor. The node's own
/// ACTIVE record and a majority heartbeat make it serve; [DeploymentWiring#QUORUM_TIMEOUT] ticks without one halt it; a
/// later majority heartbeat resumes it (A-3, NoServingWithoutQuorum, MinorityEventuallyHalts).
class DeploymentWiringQuorumMonitorTest {
    private static final NodeId THIRD = NodeId.nodeId("core-3").unwrap();
    private static final Set<NodeId> VOTERS = Set.of(SELF, PEER, THIRD);
    private static final Duration ANSWER_BOUND = Duration.ofSeconds(10);
    private static final KVCommand<AetherKey> OWN_RECORD_GET = new KVCommand.Get<>(AetherKey.NodeRecordKey.nodeRecordKey(SELF));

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

    /// #4271, through the production factory: the healed core's gate waits for one consensus read of its own record, answered here
    /// by the committed store, and then opens because the core still votes.
    @Test
    void fsm2Core_healedAndStillInTheRecords_reopensOnTheReadOfItsOwnRecord() {
        try (var harness = Fsm2Harness.production(DeploymentEngine.FSM2)) {
            var reads = recordingOwnReads(harness, harness.cluster.script);
            var monitor = closedGate(harness);

            monitor.votesWhen(() -> true);
            assertThat(reads).as("nothing is read before the first closing ends").isEmpty();
            plant(harness, QuorumHeartbeatKey.INSTANCE, majorityHeartbeat(2L));

            await("the ordered read opens the gate").atMost(ANSWER_BOUND)
                                                    .until(monitor::gateOpen);
            assertThat(reads).containsExactly(OWN_RECORD_GET);
        }
    }

    /// #4271, through the production factory: the majority removed this core while it was cut off. It applies an older majority
    /// heartbeat first, while its own applied record is still ACTIVE; the consensus read already answers DEPARTED. The gate never
    /// opens, before or after the removal applies.
    @Test
    void fsm2Core_removedWhileCutOff_olderHeartbeatFirst_neverReopens() {
        try (var harness = Fsm2Harness.production(DeploymentEngine.FSM2)) {
            var reads = recordingOwnReads(harness,
                                          _ -> Promise.success(List.of(Option.some(ownRecord(3L, NodePhase.DEPARTED)))));
            var monitor = closedGate(harness);
            var edges = new CopyOnWriteArrayList<Boolean>();

            monitor.onGateEdge(edges::add);
            plant(harness, QuorumHeartbeatKey.INSTANCE, majorityHeartbeat(2L));
            assertThat(monitor.serves(RequestClass.ORDINARY)).as("precondition: the older heartbeat satisfies the rule").isTrue();
            assertThat(monitor.gateOpen()).as("the heartbeat alone does not open the gate").isFalse();

            // Only an answered read is repeated, so a second read proves the first answer was processed.
            await("the first answer is processed").atMost(ANSWER_BOUND)
                                                  .until(() -> tickedWithoutSilence(harness, monitor, reads));
            assertThat(monitor.gateOpen()).as("the read says this core departed").isFalse();

            plant(harness, AetherKey.NodeRecordKey.nodeRecordKey(SELF), ownRecord(3L, NodePhase.DEPARTED));
            silentTicks(monitor, 1);
            assertThat(monitor.gateOpen()).isFalse();
            assertThat(edges).as("no reopening edge").isEmpty();
        }
    }

    @Test
    void fsm2Worker_buildsNoQuorumMonitor() {
        try (var harness = new Fsm2Harness(DeploymentEngine.FSM2, true)) {
            assertThat(harness.wiring.quorumServingMonitor()
                                     .isPresent()).isFalse();
        }
    }

    /// Records the commands of every own-record read and answers it by `answer`; every other command keeps the harness's script.
    private static List<KVCommand<AetherKey>> recordingOwnReads(Fsm2Harness harness,
                                                               Function<List<KVCommand<AetherKey>>, Promise<List<Object>>> answer) {
        var reads = new CopyOnWriteArrayList<KVCommand<AetherKey>>();
        var others = harness.cluster.script;

        harness.cluster.script = commands -> commands.contains(OWN_RECORD_GET)
                                             ? recorded(reads, commands, answer)
                                             : others.apply(commands);
        return reads;
    }

    private static Promise<List<Object>> recorded(List<KVCommand<AetherKey>> reads,
                                                  List<KVCommand<AetherKey>> commands,
                                                  Function<List<KVCommand<AetherKey>>, Promise<List<Object>>> answer) {
        reads.addAll(commands);
        return answer.apply(commands);
    }

    /// The monitor of a core that served on the heartbeat of slot 1 and then heard nothing for a quorum timeout.
    private static QuorumServingMonitor closedGate(Fsm2Harness harness) {
        registerRoutes(harness);
        var monitor = monitorOf(harness);

        plant(harness, AetherKey.NodeRecordKey.nodeRecordKey(SELF), activeRecord(2L));
        plant(harness, QuorumHeartbeatKey.INSTANCE, majorityHeartbeat(1L));
        assertThat(monitor.gateOpen()).as("precondition: armed and open").isTrue();
        silentTicks(monitor, DeploymentWiring.QUORUM_TIMEOUT.ticks());
        assertThat(monitor.gateOpen()).as("precondition: the gate closed").isFalse();
        return monitor;
    }

    /// One tick after a fresh majority heartbeat, so the rule keeps serving while the test waits; true once a second read was submitted.
    private static boolean tickedWithoutSilence(Fsm2Harness harness, QuorumServingMonitor monitor, List<?> reads) {
        plant(harness, QuorumHeartbeatKey.INSTANCE, majorityHeartbeat(monitor.nodeSide().quorum().lastBallotSlot() + 1));
        silentTicks(monitor, 1);
        return reads.size() > 1;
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
        return ownRecord(epoch, NodePhase.ACTIVE);
    }

    private static NodeRecordValue ownRecord(long epoch, NodePhase phase) {
        return NodeRecordValue.nodeRecordValue(epoch,
                                               phase,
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
