// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.cluster;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;

import org.junit.jupiter.api.Test;
import org.pragmatica.aether.config.cluster.NodeRole;
import org.pragmatica.aether.deployment.DeploymentMap;
import org.pragmatica.aether.deployment.cluster.NodeReplacementPlanner.DrainState;
import org.pragmatica.aether.deployment.cluster.NodeReplacementPlanner.Effect;
import org.pragmatica.aether.deployment.cluster.NodeReplacementPlanner.Observation;
import org.pragmatica.aether.deployment.cluster.NodeReplacementPlanner.Timings;
import org.pragmatica.aether.deployment.cluster.NodeReplacementReconciler.EffectResult;
import org.pragmatica.aether.environment.AutoHealConfig;
import org.pragmatica.aether.environment.InstanceId;
import org.pragmatica.aether.environment.InstanceInfo;
import org.pragmatica.aether.environment.InstanceStatus;
import org.pragmatica.aether.environment.InstanceType;
import org.pragmatica.aether.environment.ProvisionSpec;
import org.pragmatica.aether.environment.SourceName;
import org.pragmatica.aether.slice.kvstore.AetherValue.ClusterConfigValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.ClusterPhase;
import org.pragmatica.aether.slice.kvstore.AetherValue.NodeReplacementPhase;
import org.pragmatica.aether.slice.kvstore.AetherValue.NodeReplacementValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.TopologyEntry;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.net.NetworkServiceMessage;
import org.pragmatica.consensus.net.NodeInfo;
import org.pragmatica.consensus.topology.GenerationSnapshotSource;
import org.pragmatica.consensus.topology.MembershipView;
import org.pragmatica.consensus.topology.TopologyConfig;
import org.pragmatica.consensus.topology.TopologyObserver;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;
import org.pragmatica.messaging.MessageRouter;
import org.pragmatica.net.tcp.NodeAddress;

import static org.assertj.core.api.Assertions.assertThat;
import static org.pragmatica.consensus.NodeId.nodeId;
import static org.pragmatica.lang.io.TimeSpan.timeSpan;

/// #2151: a voter with no source label, in a cluster whose committed configuration declares no source, is replaced through the source
/// "default": the REAL topology manager answers it, the REAL reconciler commits it into the replacement record, and the REAL topology
/// manager provisions from it. Only the provider, the record store and the cluster's own progress (join, swap, drain) are modelled.
class NodeReplacementDefaultSourceTest {
    private static final NodeId SELF = nodeId("node-self").unwrap();
    private static final NodeId PEER = nodeId("node-peer").unwrap();
    private static final NodeId OLD = nodeId("node-old").unwrap();
    private static final NodeId NEW = nodeId("node-new").unwrap();
    private static final String DEFAULT = SourceName.DEFAULT.value();
    private static final Timings TIMINGS = new Timings(10_000, 10_000, 10_000, 10_000, 0, 10_000, 10_000);

    private final RecordingProvider provider = new RecordingProvider();
    private final Cluster cluster = new Cluster(topologyManager(provider));

    @Test
    void voterReplacement_sourcelessVoterWithoutConfiguredSource_provisionsFromTheCommittedDefaultSource() {
        cluster.beginSourcelessReplacement();

        runToTerminal(NodeReplacementReconciler.nodeReplacementReconciler(cluster, TIMINGS));

        assertThat(cluster.committedSourceAtProvision).as("the record held the default source when the provision ran, once")
                                                      .containsExactly(DEFAULT);
        assertThat(provider.sources).as("the provider was asked for one node, in the default source")
                                    .containsExactly(DEFAULT);
        assertThat(cluster.committed().source()).isEqualTo(DEFAULT);
        assertThat(cluster.committed().phase()).isEqualTo(NodeReplacementPhase.DONE);
        assertThat(cluster.voters).as("the replacement took the seat").containsExactlyInAnyOrder(SELF, PEER, NEW);
    }

    private void runToTerminal(NodeReplacementReconciler reconciler) {
        for (int tick = 0; tick < 60 && !NodeReplacementReconciler.isTerminal(cluster.committed().phase()); tick++) {
            assertThat(reconciler.reconcile().await().isSuccess()).isTrue();
            cluster.progress();
        }
    }

    private static ClusterTopologyManager topologyManager(RecordingProvider provider) {
        var snapshots = new NoSnapshots();
        var router = MessageRouter.mutable();

        router.addRoute(NetworkServiceMessage.ListConnectedNodes.class, _ -> {});

        var topology = new TopologyConfig(SELF,
                                          3,
                                          timeSpan(60).seconds(),
                                          timeSpan(1).seconds(),
                                          List.of(info(SELF, "10.0.0.1"), info(PEER, "10.0.0.2"), info(OLD, "10.0.0.3")));
        var observer = TopologyObserver.topologyObserver(topology, router, snapshots, TopologyObserver.NEVER_DECOMMISSIONED, router).unwrap();
        var autoHeal = AutoHealConfig.autoHealConfig(timeSpan(1).millis(), AutoHealConfig.DEFAULT_PROVISIONING_TIMEOUT).unwrap();
        var manager = ClusterTopologyManager.clusterTopologyManager(observer,
                                                                    provider,
                                                                    autoHeal,
                                                                    DeploymentMap.deploymentMap(),
                                                                    snapshots,
                                                                    () -> Option.some(configurationWithoutSources()),
                                                                    _ -> Promise.success(List.of()),
                                                                    () -> ClusterPhase.NORMAL);

        manager.activate();

        return manager;
    }

    /// The bootstrap seed: a committed configuration row that carries no TOML, so it declares no source.
    private static ClusterConfigValue configurationWithoutSources() {
        return new ClusterConfigValue(Option.none(), "test-cluster", "1.0.0", List.of(new TopologyEntry("", "core", 3)), 3, 3, "", 1L, 0L);
    }

    private static NodeInfo info(NodeId id, String host) {
        return NodeInfo.nodeInfo(id, NodeAddress.nodeAddress(host, 6000).unwrap());
    }

    /// The record store and what the cluster does by itself between ticks; source resolution and provisioning go to the topology manager.
    private static final class Cluster implements NodeReplacementReconciler.Environment {
        private final ClusterTopologyManager topologyManager;
        private final Map<NodeId, NodeReplacementValue> records = new LinkedHashMap<>();
        private final AtomicLong clock = new AtomicLong(1_000);
        private final List<String> committedSourceAtProvision = new ArrayList<>();
        private final List<NodeId> voters = new ArrayList<>(List.of(SELF, PEER, OLD));
        private boolean joined;
        private boolean drained;
        private boolean retired;

        private Cluster(ClusterTopologyManager topologyManager) {
            this.topologyManager = topologyManager;
        }

        void beginSourcelessReplacement() {
            records.put(OLD, new NodeReplacementValue(NEW, "core", NodeReplacementPhase.PROVISIONING, clock.get() + 10_000));
        }

        NodeReplacementValue committed() {
            return records.get(OLD);
        }

        void progress() {
            clock.addAndGet(100);

            if (joined && committed().phase() == NodeReplacementPhase.SWAPPING && voters.remove(OLD)) {
                voters.add(NEW);
            }
        }

        @Override
        public boolean isLeader() {
            return true;
        }

        @Override
        public Map<NodeId, NodeReplacementValue> records() {
            return Map.copyOf(records);
        }

        @Override
        public Promise<Boolean> commit(NodeId original, NodeReplacementValue expected, NodeReplacementValue next) {
            return Promise.success(records.replace(original, expected, next));
        }

        @Override
        public Result<String> resolveSource(NodeId original, NodeReplacementValue record) {
            return topologyManager.sourceOfSourcelessNode(NodeRole.CORE)
                                  .map(SourceName::value);
        }

        @Override
        public Observation observe(NodeId original, NodeReplacementValue record) {
            return new Observation(clock.get(),
                                   !retired,
                                   joined,
                                   joined,
                                   joined,
                                   voters.contains(OLD),
                                   voters.contains(NEW),
                                   true,
                                   joined,
                                   "1.0.0",
                                   drained ? DrainState.COMPLETE : DrainState.NOT_REQUESTED,
                                   "",
                                   retired,
                                   true,
                                   "",
                                   retired,
                                   "",
                                   "",
                                   false,
                                   joined);
        }

        @Override
        public Promise<EffectResult> execute(Effect effect, NodeId original, NodeReplacementValue record) {
            return switch (effect) {
                case PROVISION -> provision(record);
                case DRAIN_OLD -> {
                    drained = true;
                    yield done();
                }
                case RETIRE_OLD -> {
                    retired = true;
                    yield done();
                }
                case TERMINATE_REPLACEMENT, NONE -> done();
            };
        }

        private Promise<EffectResult> provision(NodeReplacementValue record) {
            committedSourceAtProvision.add(committed().source());

            return SourceName.sourceName(record.source())
                             .async()
                             .flatMap(source -> topologyManager.provisionReplacement(NEW,
                                                                                     Option.none(),
                                                                                     Set.of(SELF, PEER, OLD),
                                                                                     NodeRole.CORE,
                                                                                     source))
                             .map(this::joinWhenDispatched);
        }

        private EffectResult joinWhenDispatched(ProvisionDisposition disposition) {
            joined = disposition instanceof ProvisionDisposition.Dispatched;

            return joined
                   ? new EffectResult.Done()
                   : new EffectResult.Deferred(disposition.toString());
        }

        private static Promise<EffectResult> done() {
            return Promise.success(new EffectResult.Done());
        }
    }

    private static final class RecordingProvider implements NodeLifecycleManager {
        private final List<String> sources = new ArrayList<>();

        @Override
        public Promise<ActionResult> executeAction(NodeAction action) {
            return Promise.success(new ActionResult.NodeStarted(instance()));
        }

        @Override
        public Promise<InstanceInfo> provisionNode(ProvisionSpec spec) {
            sources.add(spec.context().sourceName().value());

            return Promise.success(instance());
        }

        @Override
        public Promise<Unit> terminateNode(NodeId nodeId) {
            return Promise.unitPromise();
        }

        @Override
        public boolean isCloudManaged() {
            return true;
        }

        private static InstanceInfo instance() {
            return InstanceInfo.instanceInfo(InstanceId.instanceId("stub").unwrap(),
                                             InstanceStatus.RUNNING,
                                             List.of("127.0.0.1"),
                                             InstanceType.ON_DEMAND)
                               .unwrap();
        }
    }

    private static final class NoSnapshots implements GenerationSnapshotSource {
        @Override
        public Option<MembershipView> currentMembershipView() {
            return Option.none();
        }

        @Override
        public long observedRabiaTerm() {
            return 0L;
        }
    }
}
