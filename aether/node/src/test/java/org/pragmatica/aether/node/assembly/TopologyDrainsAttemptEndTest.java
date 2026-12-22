// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.node.assembly;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;

import org.pragmatica.aether.deployment.DeploymentMap;
import org.pragmatica.aether.deployment.cluster.ActionResult;
import org.pragmatica.aether.deployment.cluster.ClusterTopologyManager;
import org.pragmatica.aether.deployment.cluster.DrainGate;
import org.pragmatica.aether.deployment.cluster.DrainReason;
import org.pragmatica.aether.deployment.cluster.DrainSink;
import org.pragmatica.aether.deployment.cluster.MembershipLiveness;
import org.pragmatica.aether.deployment.cluster.NodeAction;
import org.pragmatica.aether.deployment.cluster.NodeLifecycleManager;
import org.pragmatica.aether.deployment.cluster.ReapTicket;
import org.pragmatica.aether.deployment.membership.fsm.WorkerJoinDecision;
import org.pragmatica.aether.environment.AutoHealConfig;
import org.pragmatica.aether.environment.InstanceInfo;
import org.pragmatica.aether.environment.ProvisionSpec;
import org.pragmatica.aether.environment.SourceName;
import org.pragmatica.aether.slice.kvstore.AetherValue.ClusterConfigValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.ClusterPhase;
import org.pragmatica.aether.slice.kvstore.AetherValue.TopologyEntry;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.net.NetworkServiceMessage;
import org.pragmatica.consensus.net.NodeInfo;
import org.pragmatica.consensus.topology.GenerationSnapshotSource;
import org.pragmatica.consensus.topology.MembershipView;
import org.pragmatica.consensus.topology.TopologyConfig;
import org.pragmatica.consensus.topology.TopologyObserver;
import org.pragmatica.hlc.HlcTimestamp;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.utils.Causes;
import org.pragmatica.messaging.MessageRouter;
import org.pragmatica.net.tcp.NodeAddress;
import org.pragmatica.utility.warning.OperatorWarning;
import org.pragmatica.utility.warning.OperatorWarningCode;
import org.pragmatica.utility.warning.OperatorWarningSink;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import static org.pragmatica.aether.node.assembly.LedgerIssuerHarness.BOUND;
import static org.pragmatica.aether.node.assembly.LedgerIssuerHarness.queueTargets;
import static org.pragmatica.consensus.NodeId.nodeId;
import static org.pragmatica.lang.io.TimeSpan.timeSpan;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;


/// #2315 round 1, F2, restated on the ledger path (#3413 P11a B7): every path that ends a drain attempt reaches the ledger. The real
/// topology manager runs over the real `TopologyDrains` and `DrainLedgerWriter` (via `LedgerIssuerHarness`), wired as `TopologyAssembly`
/// wires them (the eviction end is pinned by `TopologyDrainsEvictionReleaseTest`). Each end that clears the command commits END CLEARED, so
/// the ledger no longer names the target; the failed request, which leaves the command, leaves the committed entry.
class TopologyDrainsAttemptEndTest {
    private static final NodeId SELF = nodeId("node-self").unwrap();
    private static final NodeId TARGET = nodeId("node-d").unwrap();
    private static final HlcTimestamp HLC = new HlcTimestamp(HlcTimestamp.pack(1L, 0), SELF);
    private static final long TOKEN = 7L;
    private static final String CANCELLED = OperatorWarningCode.NODE_DRAIN_CANCELLED_REJOINED.code();

    private final LedgerIssuerHarness h = new LedgerIssuerHarness();
    private final TopologyDrains drains = h.topologyDrains();
    private final CopyOnWriteArrayList<String> raised = new CopyOnWriteArrayList<>();
    private ClusterTopologyManager ctm;

    @AfterEach
    void tearDown() {
        ctm.deactivate();
    }

    private void start(AutoHealConfig config, DrainSink sink) {
        ctm = manager(config, sink);
        ctm.setRetirementRefusal(_ -> Option.none());
        ctm.setOperatorWarningSink(OperatorWarningSink.handingOffTo(this::record));
        ctm.activate();
    }

    private void record(OperatorWarning warning) {
        raised.add(warning.code().code());
    }

    private DrainSink productionSink() {
        return drains.sink(_ -> {});
    }

    private void drainTheTarget() {
        h.admitted(TARGET, TOKEN);
        ctm.drainNode(TARGET, DrainReason.OPERATOR_COMMAND).await();
        assertThat(queueTargets(h.ledger())).as("instrument: the attempt's ACCEPT is committed to the ledger").containsExactly(TARGET);
    }

    private boolean ledgerNamesTheTarget() {
        return queueTargets(h.ledger()).contains(TARGET);
    }

    /// G43. Red when: deactivate ends the manager's entries (END CLEARED) in the ledger. The entry is held by the manager role, so it stays
    /// for the next leader's activation to adopt; a deactivating node has lost authority and its END would be refused anyway.
    @Test
    void deactivate_withAPendingDrain_leavesTheLedgerEntry() {
        start(AutoHealConfig.DEFAULT, productionSink());
        drainTheTarget();
        ctm.deactivate();
        assertThat(ledgerNamesTheTarget()).as("deactivate must leave the entry in the ledger").isTrue();
        // the mirror is written in the continuation after the commit (G37), so a reader awaits it
        await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> assertThat(h.registry.isDrainRequested(TARGET)).as("the registry mirror follows the ledger").isTrue());
    }

    /// Red when: the cancel of a pending drain (the node joined again) removes the attempt and leaves its entry in the ledger.
    @Test
    void cancelOfAPendingDrain_endsTheLedgerEntry() {
        start(AutoHealConfig.DEFAULT, productionSink());
        drainTheTarget();
        ctm.onWorkerJoin(WorkerJoinDecision.workerJoinDecision(TARGET, "worker", HLC));
        await().atMost(Duration.ofSeconds(5)).until(() -> raised.contains(CANCELLED));
        assertThat(ledgerNamesTheTarget()).as("the cancel left the entry in the ledger").isFalse();
        // the mirror is written in the continuation after the commit (G37), so a reader that saw the ledger change on another thread awaits it
        await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> assertThat(h.registry.isDrainRequested(TARGET)).as("the registry mirror follows the ledger").isFalse());
    }

    /// Red when: the grace-terminate backstop removes the attempt and leaves its entry in the ledger.
    @Test
    void graceTerminate_endsTheLedgerEntry() {
        start(AutoHealConfig.DEFAULT.withProvisioningTimeout(timeSpan(1).seconds()),
              productionSink());
        drainTheTarget();
        await().atMost(Duration.ofSeconds(10)).until(() -> !ledgerNamesTheTarget());
        // the mirror is written in the continuation after the commit (G37), so a reader that saw the ledger change on another thread awaits it
        await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> assertThat(h.registry.isDrainRequested(TARGET)).as("the registry mirror follows the ledger").isFalse());
    }

    /// A request that failed after the ACCEPT committed ends the attempt through `DrainSink#release`, which has no ledger step
    /// (`TopologyDrains` class doc): the entry stays in the ledger until the node's own END. Red when: the failure surfaces as success, or
    /// the failed attempt starts ending the entry (a release that clears is a different contract, and this pin names it).
    @Test
    void failedRequest_afterTheAcceptCommitted_surfacesTheFailure_andLeavesTheLedgerEntry() {
        start(AutoHealConfig.DEFAULT, failingAfterTakingTheId());
        h.admitted(TARGET, TOKEN);
        var outcome = ctm.drainNode(TARGET, DrainReason.OPERATOR_COMMAND).await();

        assertThat(outcome.isFailure()).as("instrument: the request failed").isTrue();
        assertThat(ledgerNamesTheTarget()).as("the committed ACCEPT stays: release has no ledger step").isTrue();
    }

    private DrainSink failingAfterTakingTheId() {
        return new DrainSink() {
            @Override
            public Promise<Unit> request(NodeId target, DrainGate gate) {
                drains.request(target,
                               gate.attempt())
                      .await(BOUND);

                return Causes.cause("apply failed").promise();
            }

            @Override
            public void release(NodeId target) {}
        };
    }

    private ClusterTopologyManager manager(AutoHealConfig autoHeal, DrainSink sink) {
        var self = NodeInfo.nodeInfo(SELF,
                                     NodeAddress.nodeAddress("localhost", 5000).unwrap());
        var peer = NodeInfo.nodeInfo(nodeId("node-a").unwrap(),
                                     NodeAddress.nodeAddress("localhost", 5001).unwrap());
        var config = new TopologyConfig(SELF, 5, timeSpan(60).seconds(), timeSpan(1).seconds(), List.of(self, peer));
        var snapshots = new EmptySnapshotSource();
        var observerRouter = quietRouter();
        var observer = TopologyObserver.topologyObserver(config, observerRouter, snapshots, TopologyObserver.NEVER_DECOMMISSIONED, observerRouter).unwrap();
        var liveness = MembershipLiveness.membershipLiveness(Set::of,
                                                             Set::of,
                                                             _ -> false,
                                                             _ -> false,
                                                             Set::of,
                                                             () -> 5,
                                                             _ -> Option.none());

        return ClusterTopologyManager.clusterTopologyManager(observer,
                                                             new ReadmittingLifecycle(),
                                                             autoHeal,
                                                             DeploymentMap.deploymentMap(),
                                                             snapshots,
                                                             TopologyDrainsAttemptEndTest::clusterConfig,
                                                             _ -> Promise.success(List.of()),
                                                             () -> ClusterPhase.NORMAL,
                                                             sink,
                                                             drains::clear,
                                                             Option::none,
                                                             liveness);
    }

    private static Option<ClusterConfigValue> clusterConfig() {
        return Option.some(new ClusterConfigValue(Option.none(),
                                                  "",
                                                  "1.0.0",
                                                  List.of(new TopologyEntry("primary", "core", 5)),
                                                  3,
                                                  9,
                                                  "test",
                                                  1L,
                                                  System.currentTimeMillis()));
    }

    private static MessageRouter.MutableRouter quietRouter() {
        var router = MessageRouter.mutable();

        router.addRoute(NetworkServiceMessage.ListConnectedNodes.class,
                        _ -> {});

        return router;
    }

    private static final class EmptySnapshotSource implements GenerationSnapshotSource {
        @Override
        public Option<MembershipView> currentMembershipView() {
            return Option.none();
        }

        @Override
        public long observedRabiaTerm() {
            return 0L;
        }
    }

    /// Answers every re-admission as done: the join is a new incarnation, not an eviction.
    private static final class ReadmittingLifecycle implements NodeLifecycleManager {
        @Override
        public Promise<Unit> readmitExternal(NodeId nodeId) {
            return Promise.unitPromise();
        }

        @Override
        public Promise<ActionResult> executeAction(NodeAction action) {
            return Causes.cause("not used").promise();
        }

        @Override
        public Promise<InstanceInfo> provisionNode(ProvisionSpec spec) {
            return Causes.cause("not used").promise();
        }

        @Override
        public Promise<Unit> terminateNode(ReapTicket ticket, SourceName source) {
            return ticket.issue(() -> terminateNode(ticket.node(), source));
        }

        @Override
        public Promise<Unit> terminateNode(NodeId nodeId) {
            return Promise.unitPromise();
        }

        @Override
        public Promise<List<InstanceInfo>> listInstances(Map<String, String> tagFilter) {
            return Promise.success(List.of());
        }

        @Override
        public Promise<List<InstanceInfo>> instancesForNode(NodeId nodeId) {
            return Promise.success(List.of());
        }

        @Override
        public boolean isCloudManaged() {
            return true;
        }
    }
}
