// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.

package org.pragmatica.aether.metrics.deployment;

import org.apache.logging.log4j.Level;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.pragmatica.aether.artifact.Artifact;
import org.pragmatica.aether.metrics.deployment.DeploymentEvent.*;
import org.pragmatica.aether.metrics.deployment.DeploymentMetrics.DeploymentStatus;
import org.pragmatica.aether.slice.SliceState;
import org.pragmatica.cluster.metrics.DeploymentMetricsMessage.DeploymentMetricsEntry;
import org.pragmatica.cluster.metrics.DeploymentMetricsMessage.DeploymentMetricsPing;
import org.pragmatica.consensus.net.ClusterNetwork;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.topology.MembershipDecision;

import org.pragmatica.consensus.net.NetworkServiceMessage;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Unit;
import org.pragmatica.messaging.MessageRouter;
import org.pragmatica.net.tcp.Server;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import org.pragmatica.consensus.net.WriteOutcome;
import org.pragmatica.lang.io.TimeSpan;
import org.pragmatica.testlogging.LogCapture;

import static org.assertj.core.api.Assertions.assertThat;

class DeploymentMetricsCollectorTest {

    private NodeId self;
    private NodeId remoteNode;
    private TestClusterNetwork network;
    private DeploymentMetricsCollector collector;
    private Artifact artifact;

    @BeforeEach
    void setUp() {
        self = NodeId.randomNodeId();
        remoteNode = NodeId.randomNodeId();
        network = new TestClusterNetwork();
        collector = DeploymentMetricsCollector.deploymentMetricsCollector(self, network);
        artifact = Artifact.artifact("org.example:test:1.0.0").unwrap();
    }

    // === Deployment Started Tests ===

    @Test
    void onDeploymentStarted_newDeployment_createsInProgressMetrics() {
        collector.onDeploymentStarted(DeploymentStarted.deploymentStarted(artifact, self, 1000L));

        var inProgress = collector.inProgressDeployments();

        assertThat(inProgress).hasSize(1);
        var key = new DeploymentMetricsCollector.DeploymentKey(artifact, self);
        assertThat(inProgress).containsKey(key);
        assertThat(inProgress.get(key).status()).isEqualTo(DeploymentStatus.IN_PROGRESS);
        assertThat(inProgress.get(key).startTime()).isEqualTo(1000L);
    }

    // === State Transition Tests ===

    @Test
    void onStateTransition_loadState_updatesLoadTime() {
        collector.onDeploymentStarted(DeploymentStarted.deploymentStarted(artifact, self, 1000L));
        collector.onStateTransition(StateTransition.stateTransition(artifact, self, SliceState.LOAD, SliceState.LOAD, 1100L));

        var key = new DeploymentMetricsCollector.DeploymentKey(artifact, self);
        var metrics = collector.inProgressDeployments().get(key);

        assertThat(metrics.loadTime()).isEqualTo(1100L);
    }

    @Test
    void onStateTransition_loadedState_updatesLoadedTime() {
        collector.onDeploymentStarted(DeploymentStarted.deploymentStarted(artifact, self, 1000L));
        collector.onStateTransition(StateTransition.stateTransition(artifact, self, SliceState.LOADING, SliceState.LOADED, 1500L));

        var key = new DeploymentMetricsCollector.DeploymentKey(artifact, self);
        var metrics = collector.inProgressDeployments().get(key);

        assertThat(metrics.loadedTime()).isEqualTo(1500L);
    }

    @Test
    void onStateTransition_activateState_updatesActivateTime() {
        collector.onDeploymentStarted(DeploymentStarted.deploymentStarted(artifact, self, 1000L));
        collector.onStateTransition(StateTransition.stateTransition(artifact, self, SliceState.LOADED, SliceState.ACTIVATE, 1600L));

        var key = new DeploymentMetricsCollector.DeploymentKey(artifact, self);
        var metrics = collector.inProgressDeployments().get(key);

        assertThat(metrics.activateTime()).isEqualTo(1600L);
    }

    @Test
    void onStateTransition_unknownDeployment_isIgnored() {
        // No deployment started, transition should be ignored
        collector.onStateTransition(StateTransition.stateTransition(artifact, self, SliceState.LOAD, SliceState.LOADED, 1500L));

        assertThat(collector.inProgressDeployments()).isEmpty();
    }

    // === Deployment Completed Tests ===

    @Test
    void onDeploymentCompleted_existingDeployment_movesToCompletedMetrics() {
        collector.onDeploymentStarted(DeploymentStarted.deploymentStarted(artifact, self, 1000L));
        collector.onStateTransition(StateTransition.stateTransition(artifact, self, SliceState.LOAD, SliceState.LOAD, 1100L));
        collector.onStateTransition(StateTransition.stateTransition(artifact, self, SliceState.LOADING, SliceState.LOADED, 1500L));
        collector.onDeploymentCompleted(DeploymentCompleted.deploymentCompleted(artifact, self, 2000L));

        assertThat(collector.inProgressDeployments()).isEmpty();

        var completed = collector.metricsFor(artifact);
        assertThat(completed).hasSize(1);
        assertThat(completed.getFirst().status()).isEqualTo(DeploymentStatus.SUCCESS);
        assertThat(completed.getFirst().fullDeploymentTime()).isEqualTo(1000L);
    }

    @Test
    void onDeploymentCompleted_unknownDeployment_isIgnored() {
        collector.onDeploymentCompleted(DeploymentCompleted.deploymentCompleted(artifact, self, 2000L));

        assertThat(collector.metricsFor(artifact)).isEmpty();
    }

    // === Deployment Failed Tests ===

    @Test
    void onDeploymentFailed_atLoadingState_setsFailedLoadingStatus() {
        collector.onDeploymentStarted(DeploymentStarted.deploymentStarted(artifact, self, 1000L));
        collector.onDeploymentFailed(DeploymentFailed.deploymentFailed(artifact, self, SliceState.LOADING, "Test load failure", 1200L));

        assertThat(collector.inProgressDeployments()).isEmpty();

        var completed = collector.metricsFor(artifact);
        assertThat(completed).hasSize(1);
        assertThat(completed.getFirst().status()).isEqualTo(DeploymentStatus.FAILED_LOADING);
    }

    @Test
    void onDeploymentFailed_atActivatingState_setsFailedActivatingStatus() {
        collector.onDeploymentStarted(DeploymentStarted.deploymentStarted(artifact, self, 1000L));
        collector.onDeploymentFailed(DeploymentFailed.deploymentFailed(artifact, self, SliceState.ACTIVATING, "Test activation failure", 1700L));

        var completed = collector.metricsFor(artifact);
        assertThat(completed).hasSize(1);
        assertThat(completed.getFirst().status()).isEqualTo(DeploymentStatus.FAILED_ACTIVATING);
    }

    // === History Retention Tests ===

    @Test
    void metricsFor_retentionLimitReached_retainsLastNEntries() {
        // Create collector with retention of 3
        collector = DeploymentMetricsCollector.deploymentMetricsCollector(self, network, 3);

        // Complete 5 deployments
        for (int i = 1; i <= 5; i++) {
            collector.onDeploymentStarted(DeploymentStarted.deploymentStarted(artifact, self, i * 1000L));
            collector.onDeploymentCompleted(DeploymentCompleted.deploymentCompleted(artifact, self, i * 1000L + 500L));
        }

        var completed = collector.metricsFor(artifact);

        assertThat(completed).hasSize(3);
        // Most recent first (5, 4, 3)
        assertThat(completed.get(0).startTime()).isEqualTo(5000L);
        assertThat(completed.get(1).startTime()).isEqualTo(4000L);
        assertThat(completed.get(2).startTime()).isEqualTo(3000L);
    }

    // === allDeploymentMetrics Tests ===

    @Test
    void allDeploymentMetrics_withCompletedDeployment_returnsLocalMetrics() {
        collector.onDeploymentStarted(DeploymentStarted.deploymentStarted(artifact, self, 1000L));
        collector.onDeploymentCompleted(DeploymentCompleted.deploymentCompleted(artifact, self, 2000L));

        var all = collector.allDeploymentMetrics();

        assertThat(all).containsKey(artifact);
        assertThat(all.get(artifact)).hasSize(1);
    }

    @Test
    void allDeploymentMetrics_noDeployments_returnsEmpty() {
        var all = collector.allDeploymentMetrics();

        assertThat(all).isEmpty();
    }

    // === Ping/Pong Tests ===

    @Test
    void onDeploymentMetricsPing_fromRemoteNode_respondsWithPong() {
        // Add local metrics
        collector.onDeploymentStarted(DeploymentStarted.deploymentStarted(artifact, self, 1000L));
        collector.onDeploymentCompleted(DeploymentCompleted.deploymentCompleted(artifact, self, 2000L));

        // Receive ping from remote node
        var ping = new DeploymentMetricsPing(remoteNode, Map.of());
        collector.onDeploymentMetricsPing(ping);

        // Should have sent pong
        assertThat(network.sentMessages).hasSize(1);
        assertThat(network.sentMessages.getFirst().target()).isEqualTo(remoteNode);
    }

    @Test
    void onDeploymentMetricsPing_withRemoteMetrics_storesRemoteMetrics() {
        var remoteArtifact = Artifact.artifact("org.remote:slice:1.0.0").unwrap();
        var remoteEntry = new DeploymentMetricsEntry(
            remoteArtifact.asString(),
            remoteNode.id(),
            1000L, 1100L, 1500L, 1600L, 2000L,
            "SUCCESS"
        );

        var ping = new DeploymentMetricsPing(remoteNode, Map.of(remoteArtifact.asString(), List.of(remoteEntry)));
        collector.onDeploymentMetricsPing(ping);

        var all = collector.allDeploymentMetrics();
        assertThat(all).containsKey(remoteArtifact);
    }

    /// Metrics under an artifact name this node cannot read are left out; the log says so once per name, not on every ping.
    /// Mutation: drop the `onFailure` of `storeRemoteArtifactMetrics`, or its once-guard.
    @Test
    void onDeploymentMetricsPing_unreadableArtifactName_isSaidOncePerName() {
        try (var capture = LogCapture.capture(DeploymentMetricsCollectorImpl.class, Level.WARN, false)) {
            collector.onDeploymentMetricsPing(new DeploymentMetricsPing(remoteNode, Map.of("not-an-artifact", List.of())));
            collector.onDeploymentMetricsPing(new DeploymentMetricsPing(remoteNode, Map.of("not-an-artifact", List.of())));
            assertThat(capture.messages()).singleElement().asString().contains("not-an-artifact");

            collector.onDeploymentMetricsPing(new DeploymentMetricsPing(remoteNode, Map.of("another", List.of())));
            assertThat(capture.messages()).hasSize(2);
        }
    }

    /// The names come from peers and are held for the life of the node, so their number is bounded; the reader is told that the list ends.
    /// Mutation: drop the bound, or the last line.
    @Test
    void onDeploymentMetricsPing_moreUnreadableNamesThanTheBound_endsWithOneLastLine() {
        try (var capture = LogCapture.capture(DeploymentMetricsCollectorImpl.class, Level.WARN, false)) {
            for (var name = 0; name < 105; name++) {
                collector.onDeploymentMetricsPing(new DeploymentMetricsPing(remoteNode, Map.of("unreadable-" + name, List.of())));
            }

            assertThat(capture.messages()).hasSize(101);
            assertThat(capture.messages().getLast()).contains("more than 100");
        }
    }

    @Test
    void onDeploymentMetricsPong_withRemoteMetrics_storesRemoteMetrics() {
        var remoteArtifact = Artifact.artifact("org.remote:slice:1.0.0").unwrap();
        var remoteEntry = new DeploymentMetricsEntry(
            remoteArtifact.asString(),
            remoteNode.id(),
            1000L, 1100L, 1500L, 1600L, 2000L,
            "SUCCESS"
        );

        var pong = new org.pragmatica.cluster.metrics.DeploymentMetricsMessage.DeploymentMetricsPong(
            remoteNode, Map.of(remoteArtifact.asString(), List.of(remoteEntry))
        );
        collector.onDeploymentMetricsPong(pong);

        var all = collector.allDeploymentMetrics();
        assertThat(all).containsKey(remoteArtifact);
    }

    @Test
    void onDeploymentMetricsPing_fromSelf_doesNotStoreMetrics() {
        var entry = new DeploymentMetricsEntry(
            artifact.asString(),
            self.id(),
            1000L, 1100L, 1500L, 1600L, 2000L,
            "SUCCESS"
        );

        var ping = new DeploymentMetricsPing(self, Map.of(artifact.asString(), List.of(entry)));
        collector.onDeploymentMetricsPing(ping);

        // Should not store our own metrics from ping
        assertThat(collector.allDeploymentMetrics()).isEmpty();
    }

    // === Topology Change Tests ===

    @Test
    void onTopologyChange_nodeRemoved_cleansUpInProgressDeployments() {
        // Start deployment on remote node
        collector.onDeploymentStarted(DeploymentStarted.deploymentStarted(artifact, remoteNode, 1000L));
        assertThat(collector.inProgressDeployments()).hasSize(1);

        // Remove remote node
        collector.onMembershipDecision(MembershipDecision.nodeRemoved(remoteNode, List.of(self)));

        // In-progress deployment should be removed
        assertThat(collector.inProgressDeployments()).isEmpty();
    }

    @Test
    void onTopologyChange_nodeRemoved_cleansUpRemoteMetrics() {
        // Store remote metrics via ping
        var remoteEntry = new DeploymentMetricsEntry(
            artifact.asString(),
            remoteNode.id(),
            1000L, 1100L, 1500L, 1600L, 2000L,
            "SUCCESS"
        );
        var ping = new DeploymentMetricsPing(remoteNode, Map.of(artifact.asString(), List.of(remoteEntry)));
        collector.onDeploymentMetricsPing(ping);

        assertThat(collector.allDeploymentMetrics()).containsKey(artifact);

        // Remove remote node
        collector.onMembershipDecision(MembershipDecision.nodeRemoved(remoteNode, List.of(self)));

        // Remote metrics should be removed
        assertThat(collector.allDeploymentMetrics()).isEmpty();
    }

    @Test
    void onTopologyChange_nodeRemoved_keepsLocalMetrics() {
        // Complete local deployment
        collector.onDeploymentStarted(DeploymentStarted.deploymentStarted(artifact, self, 1000L));
        collector.onDeploymentCompleted(DeploymentCompleted.deploymentCompleted(artifact, self, 2000L));

        // Start in-progress on remote
        collector.onDeploymentStarted(DeploymentStarted.deploymentStarted(artifact, remoteNode, 3000L));

        // Remove remote node
        collector.onMembershipDecision(MembershipDecision.nodeRemoved(remoteNode, List.of(self)));

        // Local metrics should remain
        assertThat(collector.metricsFor(artifact)).hasSize(1);
        assertThat(collector.metricsFor(artifact).getFirst().nodeId()).isEqualTo(self);
    }

    @Test
    void onTopologyChange_nodeAdded_isIgnored() {
        // Complete deployment
        collector.onDeploymentStarted(DeploymentStarted.deploymentStarted(artifact, self, 1000L));
        collector.onDeploymentCompleted(DeploymentCompleted.deploymentCompleted(artifact, self, 2000L));

        var newNode = NodeId.randomNodeId();
        collector.onMembershipDecision(MembershipDecision.nodeJoined(newNode, List.of(self, newNode)));

        // Metrics should remain unchanged
        assertThat(collector.metricsFor(artifact)).hasSize(1);
    }

    // === Sorting Tests ===

    @Test
    void metricsFor_multipleDeployments_sortedByStartTimeDescending() {
        // Complete multiple deployments
        collector.onDeploymentStarted(DeploymentStarted.deploymentStarted(artifact, self, 1000L));
        collector.onDeploymentCompleted(DeploymentCompleted.deploymentCompleted(artifact, self, 1500L));

        collector.onDeploymentStarted(DeploymentStarted.deploymentStarted(artifact, self, 3000L));
        collector.onDeploymentCompleted(DeploymentCompleted.deploymentCompleted(artifact, self, 3500L));

        collector.onDeploymentStarted(DeploymentStarted.deploymentStarted(artifact, self, 2000L));
        collector.onDeploymentCompleted(DeploymentCompleted.deploymentCompleted(artifact, self, 2500L));

        var metrics = collector.metricsFor(artifact);

        // Should be ordered by startTime descending (3000, 2000, 1000)
        assertThat(metrics.get(0).startTime()).isEqualTo(3000L);
        assertThat(metrics.get(1).startTime()).isEqualTo(2000L);
        assertThat(metrics.get(2).startTime()).isEqualTo(1000L);
    }

    @Test
    void metricsFor_failedAndCompleted_sortedByStartTimeDescending() {
        // Failed deployment has activeTime=0 but should still be sorted by startTime
        collector.onDeploymentStarted(DeploymentStarted.deploymentStarted(artifact, self, 1000L));
        collector.onDeploymentCompleted(DeploymentCompleted.deploymentCompleted(artifact, self, 1500L));

        collector.onDeploymentStarted(DeploymentStarted.deploymentStarted(artifact, self, 2000L));
        collector.onDeploymentFailed(DeploymentFailed.deploymentFailed(artifact, self, SliceState.LOADING, "Test load failure", 2200L));

        var metrics = collector.metricsFor(artifact);

        // Failed deployment (startTime=2000) should come before completed (startTime=1000)
        assertThat(metrics.get(0).startTime()).isEqualTo(2000L);
        assertThat(metrics.get(0).status()).isEqualTo(DeploymentStatus.FAILED_LOADING);
        assertThat(metrics.get(1).startTime()).isEqualTo(1000L);
    }

    // === Test Doubles ===

    record SentMessage(NodeId target, Object message) {}

    static class TestClusterNetwork implements ClusterNetwork {
        final List<SentMessage> sentMessages = new CopyOnWriteArrayList<>();

        @Override
        public <M extends org.pragmatica.consensus.ProtocolMessage> Promise<WriteOutcome> send(NodeId target, M message) {
            sentMessages.add(new SentMessage(target, message));
            return Promise.success(new WriteOutcome.Sent(target));
        }

        @Override
        public <M extends org.pragmatica.consensus.ProtocolMessage> Promise<WriteOutcome> send(NodeId nodeId, M message, TimeSpan offlineTtl) {
            return send(nodeId, message);
        }

        @Override
        public <M extends org.pragmatica.consensus.ProtocolMessage> Unit broadcast(M message) {
            // Not used in these tests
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
        public java.util.Set<NodeId> connectedPeers() {
            return java.util.Set.of();
        }

        @Override
        public Option<Server> server() {
            return Option.empty();
        }

        public void configure(MessageRouter.MutableRouter router) {}
    }
}
