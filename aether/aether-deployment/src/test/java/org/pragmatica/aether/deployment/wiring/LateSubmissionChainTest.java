// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.wiring;

import java.net.SocketAddress;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.apache.logging.log4j.Level;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.pragmatica.aether.deployment.cluster.fsm2.ClusterEffect;
import org.pragmatica.aether.slice.blueprint.BlueprintId;
import org.pragmatica.aether.slice.kvstore.AetherKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.SliceDesiredKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.SliceTargetKey;
import org.pragmatica.aether.slice.kvstore.AetherValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.SliceGoal;
import org.pragmatica.aether.slice.kvstore.AetherValue.SliceTargetValue;
import org.pragmatica.cluster.state.kvstore.KVCommand;
import org.pragmatica.cluster.state.kvstore.StaleSubmission;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.ProtocolMessage;
import org.pragmatica.consensus.net.ClusterNetwork;
import org.pragmatica.consensus.net.NetworkServiceMessage;
import org.pragmatica.consensus.net.NodeInfo;
import org.pragmatica.consensus.net.WriteOutcome;
import org.pragmatica.consensus.rabia.ConsensusMetrics;
import org.pragmatica.consensus.rabia.ProtocolConfig;
import org.pragmatica.consensus.rabia.RabiaEngine;
import org.pragmatica.consensus.topology.ClusterStateNotification;
import org.pragmatica.consensus.topology.NodeState;
import org.pragmatica.consensus.topology.TopologyManager;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.io.TimeSpan;
import org.pragmatica.net.tcp.NodeAddress;
import org.pragmatica.net.tcp.Server;
import org.pragmatica.testlogging.LogCapture;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.pragmatica.aether.deployment.wiring.ClusterRig.CORE_2;
import static org.pragmatica.aether.deployment.wiring.ClusterRig.CORE_3;
import static org.pragmatica.aether.deployment.wiring.WiringFixtures.*;
import static org.pragmatica.lang.io.TimeSpan.timeSpan;

/// #4334, the whole chain: a late step of the deployment engine is refused whole by the real applier and reaches the cluster FSM's Outbox as a
/// failed write, never as a verdict of `false`.
///
/// Real: `KVStore` applier, `RabiaEngine` (one voter), `Submitter`, `ClusterFsmInterpreter`, `ClusterFsm`, `Outbox`.
///
/// Stubbed: the `ClusterNode` between `Submitter` and the engine, which hands the step over under a submission id minted before the newer
/// writes (that is what makes it late); the engine's topology and network (one voter, no peers); the rig's seams, timers and effect sink.
class LateSubmissionChainTest {
    private static final String SUBMISSIONS = "aether_deployment_fsm_submissions_total";
    private static final BlueprintId TARGET_OWNER = BlueprintId.blueprintId("org.example:owner:1.0.0").unwrap();

    private final ClusterRig rig = new ClusterRig();
    private final RabiaEngine<KVCommand<AetherKey>> engine = new RabiaEngine<>(new SoleVoterTopology(),
                                                                               new NoPeerNetwork(),
                                                                               rig.store,
                                                                               ProtocolConfig.testConfig(),
                                                                               ConsensusMetrics.noop());

    @BeforeEach
    void startEngine() {
        engine.clusterState(ClusterStateNotification.active());
        await().atMost(Duration.ofSeconds(10)).until(engine::isActive);
    }

    @AfterEach
    void stop() {
        rig.close();
        engine.stop().await(timeSpan(10).seconds());
    }

    @Test
    void aLateGoalStep_reachesTheOutboxAsAFailedWrite_notAsAVerdictOfFalse() {
        var late = engine.submissionIds().next();
        var goalKeys = Stream.of(SELF, CORE_2, CORE_3).<AetherKey> map(node -> SliceDesiredKey.sliceDesiredKey(node, ORDERS)).toList();
        // Newer writes: each goal key is written and removed again. It is as absent as the late step expects; only its stamp is newer.
        commit(goalKeys.stream().<KVCommand<AetherKey>> map(key -> new KVCommand.Put<AetherKey, AetherValue>(key, desired(SliceGoal.ACTIVE))).toList());
        commit(goalKeys.stream().<KVCommand<AetherKey>> map(key -> new KVCommand.Remove<AetherKey>(key)).toList());
        var refusals = new CopyOnWriteArrayList<Cause>();

        try (var logs = LogCapture.capture(Submitter.class, Level.ALL, false)) {
            rig.activate();
            rig.cluster.script = commands -> engine.<Object> apply(late, commands).onFailure(refusals::add);
            commit(List.of(target()));

            rig.awaitThat(() -> outcomes().getOrDefault("failed", 0L) == 2 && !refusals.isEmpty());
            rig.settle();

            assertThat(rig.cluster.applied).as("control: one apply, carrying the two goal transactions")
                                           .singleElement()
                                           .satisfies(batch -> assertThat(batch).hasSize(2));
            assertThat(refusals).as("the engine fails its caller with the applier's refusal").singleElement().isInstanceOf(StaleSubmission.class);
            assertThat(outcomes()).as("both writes failed in the Outbox; none accepted, none refused by a verdict")
                                  .containsOnly(Map.entry("submitted", 2L), Map.entry("failed", 2L));
            assertThat(logs.messages(Level.WARN)).as("the failure the FSM was given carries that refusal")
                                                 .anyMatch(line -> line.contains("was not confirmed: " + refusals.getFirst().message()));
            assertThat(goalKeys).allSatisfy(key -> assertThat(rig.store.get(key).isEmpty()).isTrue());
        }
    }

    private static KVCommand<AetherKey> target() {
        return new KVCommand.Put<AetherKey, AetherValue>(new SliceTargetKey(ORDERS.base()),
                                                         SliceTargetValue.sliceTargetValue(ORDERS.version(), 2, 1, TARGET_OWNER));
    }

    private void commit(List<KVCommand<AetherKey>> commands) {
        engine.<Object> apply(commands).await(timeSpan(10).seconds()).unwrap();
    }

    private Map<String, Long> outcomes() {
        synchronized (rig.sunk) {
            return rig.sunk.stream()
                           .filter(ClusterEffect.Metric.class::isInstance)
                           .map(ClusterEffect.Metric.class::cast)
                           .filter(metric -> metric.name().equals(SUBMISSIONS))
                           .collect(Collectors.groupingBy(metric -> metric.tags().get("outcome"),
                                                          Collectors.summingLong(ClusterEffect.Metric::delta)));
        }
    }

    private static NodeInfo nodeInfo(NodeId id) {
        return NodeInfo.nodeInfo(id, NodeAddress.nodeAddress("localhost", 5000).unwrap());
    }

    private static final class SoleVoterTopology implements TopologyManager {
        @Override
        public NodeInfo self() {
            return nodeInfo(SELF);
        }

        @Override
        public Option<NodeInfo> get(NodeId id) {
            return Option.some(nodeInfo(id));
        }

        @Override
        public int clusterSize() {
            return 1;
        }

        @Override
        public Set<NodeId> coreNodes() {
            return Set.of(SELF);
        }

        @Override
        public boolean isConsensusMember(NodeId id) {
            return SELF.equals(id);
        }

        @Override
        public List<NodeId> topology() {
            return List.of(SELF);
        }

        @Override
        public Option<NodeId> reverseLookup(SocketAddress socketAddress) {
            return Option.none();
        }

        @Override
        public Promise<Unit> start() {
            return Promise.success(Unit.unit());
        }

        @Override
        public Promise<Unit> stop() {
            return Promise.success(Unit.unit());
        }

        @Override
        public TimeSpan pingInterval() {
            return timeSpan(1).seconds();
        }

        @Override
        public TimeSpan helloTimeout() {
            return timeSpan(5).seconds();
        }

        @Override
        public Option<NodeState> getState(NodeId id) {
            return Option.none();
        }
    }

    private static final class NoPeerNetwork implements ClusterNetwork {
        @Override
        public <M extends ProtocolMessage> Unit broadcast(M message) {
            return Unit.unit();
        }

        @Override
        public void connect(NetworkServiceMessage.ConnectNode connectNode) {}

        @Override
        public void disconnect(NetworkServiceMessage.DisconnectNode disconnectNode) {}

        @Override
        public void listNodes(NetworkServiceMessage.ListConnectedNodes listConnectedNodes) {}

        @Override
        public void handleSend(NetworkServiceMessage.Send send) {}

        @Override
        public void handleBroadcast(NetworkServiceMessage.Broadcast broadcast) {}

        @Override
        public <M extends ProtocolMessage> Promise<WriteOutcome> send(NodeId nodeId, M message) {
            return Promise.success(new WriteOutcome.Sent(nodeId));
        }

        @Override
        public <M extends ProtocolMessage> Promise<WriteOutcome> send(NodeId nodeId, M message, TimeSpan offlineTtl) {
            return send(nodeId, message);
        }

        @Override
        public Promise<Unit> start() {
            return Promise.success(Unit.unit());
        }

        @Override
        public Promise<Unit> stop() {
            return Promise.success(Unit.unit());
        }

        @Override
        public int connectedNodeCount() {
            return 0;
        }

        @Override
        public Set<NodeId> connectedPeers() {
            return Set.of();
        }

        @Override
        public Option<Server> server() {
            return Option.none();
        }
    }
}
