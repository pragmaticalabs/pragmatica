// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.cluster;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import org.pragmatica.aether.deployment.DeploymentMap;
import org.pragmatica.aether.environment.AutoHealConfig;
import org.pragmatica.aether.environment.EnvironmentError;
import org.pragmatica.aether.environment.InstanceId;
import org.pragmatica.aether.environment.InstanceInfo;
import org.pragmatica.aether.environment.InstanceStatus;
import org.pragmatica.aether.environment.InstanceType;
import org.pragmatica.aether.environment.ProvisionSpec;
import org.pragmatica.aether.environment.SourceName;
import org.pragmatica.aether.slice.kvstore.AetherKey;
import org.pragmatica.aether.slice.kvstore.AetherValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.AutoHealStateValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.ClusterConfigValue;
import org.pragmatica.cluster.state.kvstore.KVCommand;
import org.pragmatica.cluster.state.kvstore.LeaderValue;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.net.NodeInfo;
import org.pragmatica.consensus.topology.GenerationSnapshotSource;
import org.pragmatica.consensus.topology.MembershipView;
import org.pragmatica.consensus.topology.TopologyConfig;
import org.pragmatica.consensus.topology.TopologyObserver;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.utils.Causes;
import org.pragmatica.messaging.MessageRouter;
import org.pragmatica.net.tcp.NodeAddress;
import org.pragmatica.testing.ControlledTime;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import static org.pragmatica.consensus.NodeId.nodeId;
import static org.pragmatica.lang.io.TimeSpan.timeSpan;
import static org.assertj.core.api.Assertions.assertThat;


/// A failed reap arms a retry on a timer, and the timer outlives the tenure that armed it. A retry that fires after that tenure ended drops:
/// it neither parks the node nor raises or writes its warning, whatever the node shows. The next leader's replay owns the instance.
class ClusterTopologyManagerEndedTenureRetryTest {
    private static final NodeId SELF = nodeId("node-self").unwrap();
    private static final NodeId RETIRED = nodeId("aether-prod-node-01J00000000000000000TENR01").unwrap();
    /// A failed reap is retried every sixth of it.
    private static final long PROVISIONING_WINDOW_MILLIS = 1800;

    @RegisterExtension
    final ControlledTime time = ControlledTime.controlledTime();

    private final Set<NodeId> live = ConcurrentHashMap.newKeySet();
    private final AtomicInteger writes = new AtomicInteger();

    private final AtomicReference<List<InstanceInfo>> shown = new AtomicReference<>(List.of(instance("i-1")));

    private ClusterTopologyManagerRecord ctm;

    @BeforeEach
    void setUp() {
        ctm = (ClusterTopologyManagerRecord) newCtm();
        ctm.setHierarchyStateWriter(HierarchyStateWriter.hierarchyStateWriter(() -> Option.some(new LeaderValue(SELF, 1)),
                                                                              _ -> Option.none(),
                                                                              this::apply));
        ctm.activate();
    }

    @AfterEach
    void tearDown() {
        ctm.deactivate();
    }

    @Test
    void failedReapRetry_tenureEndedAndNodeShowsLife_doesNothing() {
        failOnceWithARetryLeft();
        live.add(RETIRED);
        ctm.deactivate();
        var writesBefore = writes.get();

        time.advance(timeSpan(PROVISIONING_WINDOW_MILLIS).millis());
        assertThat(record().parked()).as("parked").isFalse();
        assertThat(record().marked()).as("warning raised").isFalse();
        assertThat(writes.get()).as("store writes").isEqualTo(writesBefore);
    }

    /// Control: the same retry in the running tenure parks the node and raises the warning.
    @Test
    void failedReapRetry_tenureRunningAndNodeShowsLife_parksAndWarns() {
        failOnceWithARetryLeft();
        live.add(RETIRED);
        var writesBefore = writes.get();

        time.advance(timeSpan(PROVISIONING_WINDOW_MILLIS).millis());
        assertThat(record().parked()).as("parked").isTrue();
        assertThat(record().marked()).as("warning raised").isTrue();
        assertThat(writes.get()).as("store writes").isGreaterThan(writesBefore);
    }

    private void failOnceWithARetryLeft() {
        var attempt = ctm.marks().asked(RETIRED,
                                        ctm.tenure().current(),
                                        record -> record).attempt();

        ctm.attemptFailed(RETIRED,
                          ctm.tenure().current(),
                          ctm.gate().decide(RETIRED, Option.none()),
                          attempt,
                          1,
                          Causes.cause("the provider refused the delete"));
    }

    private MarkRecord record() {
        return ctm.marks()
                  .read(RETIRED);
    }

    private Promise<List<Object>> apply(List<KVCommand<AetherKey>> commands) {
        writes.incrementAndGet();

        return Promise.promise();
    }

    private static InstanceInfo instance(String instanceId) {
        return new InstanceInfo(InstanceId.instanceId(instanceId).unwrap(),
                                InstanceStatus.RUNNING,
                                List.of(),
                                InstanceType.ON_DEMAND,
                                Map.of("aether.node-id", RETIRED.id(), "aether-role", "worker"),
                                Option.some(RETIRED.id()),
                                Option.none());
    }

    private ClusterTopologyManager newCtm() {
        var snapshotSource = new StubSnapshotSource();
        var self = NodeInfo.nodeInfo(SELF,
                                     NodeAddress.nodeAddress("localhost", 5000).unwrap());
        var config = new TopologyConfig(SELF, 3, timeSpan(60).seconds(), timeSpan(1).seconds(), List.of(self));
        var router = MessageRouter.mutable();
        var observer = TopologyObserver.topologyObserver(config,
                                                         router,
                                                         snapshotSource,
                                                         TopologyObserver.NEVER_DECOMMISSIONED,
                                                         router).unwrap();
        var autoHeal = AutoHealConfig.autoHealConfig(timeSpan(1).millis(),
                                                     timeSpan(PROVISIONING_WINDOW_MILLIS).millis())
                                     .unwrap();
        var liveness = MembershipLiveness.membershipLiveness(Set::of,
                                                             Set::of,
                                                             live::contains,
                                                             _ -> false,
                                                             Set::of,
                                                             () -> 3,
                                                             _ -> Option.some("worker"));

        return ClusterTopologyManager.clusterTopologyManager(observer,
                                                             new ListedLifecycle(),
                                                             autoHeal,
                                                             DeploymentMap.deploymentMap(),
                                                             snapshotSource,
                                                             () -> Option.<ClusterConfigValue> none(),
                                                             _ -> Promise.success(List.<Object> of()),
                                                             () -> AetherValue.ClusterPhase.NORMAL,
                                                             DrainSink.synchronous(_ -> {},
                                                                                   _ -> {}),
                                                             _ -> {},
                                                             () -> Option.some(new AutoHealStateValue(true,
                                                                                                      "test",
                                                                                                      0L,
                                                                                                      0L,
                                                                                                      Map.of())),
                                                             liveness);
    }

    /// Lists what the test shows. A terminate records the instances shown at that moment and removes them.
    private final class ListedLifecycle implements NodeLifecycleManager {
        @Override
        public Promise<List<InstanceInfo>> instancesForNode(NodeId node, SourceName source) {
            return Promise.success(shown.get());
        }

        @Override
        public Promise<List<InstanceInfo>> readInstancesForNode(NodeId node, SourceName source) {
            return Promise.success(shown.get());
        }

        @Override
        public Promise<Unit> terminateNode(NodeId node, SourceName source) {
            shown.set(List.of());

            return Promise.unitPromise();
        }

        @Override
        public Promise<Unit> terminateNode(ReapTicket ticket, SourceName source) {
            return ticket.issue(() -> terminateNode(ticket.node(), source));
        }

        @Override
        public Promise<Unit> terminateNode(NodeId node) {
            return terminateNode(node, SourceName.DEFAULT);
        }

        @Override
        public Option<SourceName> sourceOf(NodeId node) {
            return Option.some(SourceName.DEFAULT);
        }

        @Override
        public boolean holdsReservation(NodeId node) {
            return false;
        }

        @Override
        public Promise<ActionResult> executeAction(NodeAction action) {
            return EnvironmentError.operationNotSupported("executeAction").promise();
        }

        @Override
        public Promise<InstanceInfo> provisionNode(ProvisionSpec spec) {
            return EnvironmentError.operationNotSupported("provisionNode").promise();
        }

        @Override
        public boolean isCloudManaged() {
            return true;
        }
    }

    private static final class StubSnapshotSource implements GenerationSnapshotSource {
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
