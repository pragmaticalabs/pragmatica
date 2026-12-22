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
import java.util.concurrent.atomic.AtomicBoolean;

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
import org.pragmatica.aether.metrics.DrainCommandRegistry;
import org.pragmatica.aether.metrics.DrainPin;
import org.pragmatica.aether.slice.kvstore.AetherValue.ClusterConfigValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.ClusterPhase;
import org.pragmatica.aether.slice.kvstore.AetherValue.TopologyEntry;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.drain.AcceptId;
import org.pragmatica.consensus.net.NetworkServiceMessage;
import org.pragmatica.consensus.net.NodeInfo;
import org.pragmatica.consensus.topology.GenerationSnapshotSource;
import org.pragmatica.consensus.topology.MembershipView;
import org.pragmatica.consensus.topology.TopologyConfig;
import org.pragmatica.consensus.topology.TopologyObserver;
import org.pragmatica.hlc.HlcTimestamp;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Result;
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

/// #3858 round 2, invariant 2: a drain entry is cleared only by the end of the drain that set it
/// (`DrainCommandRegistry:32-33`); an attempt that ends by `release` leaves its command to the DEAD edge, so no later attempt may
/// own it (`TopologyDrains:28-29`, `:61-62`).
///
/// The harness drives the events in PRODUCTION ORDER, through the real `ClusterTopologyManager` over the real `TopologyDrains` and
/// `DrainLedgerWriter` (via [LedgerIssuerHarness], the ledger path of #3413 P11a B7; the registry is its mirror), wired as `TopologyAssembly` wires them (`drains.sink`, `drains::clear`): a rejoin of a retired identity
/// is the EVICTION (`evict`, the gate, `endAttempt` by release); `drainNode` of the same, still-live process is the later DRAIN
/// attempt (the ledger holds one entry per target, so it shares the eviction's entry: #3413 G30); then each end that clears by id (grace expiry whose reap does not run, cancel on
/// rejoin, deactivation).
///
/// Each failing input asserts that the eviction's command (or the command a failed attempt left) survives the end of the later
/// attempt while the process lives; the control asserts that an attempt with no earlier command still clears its own, and the DEAD
/// edge test asserts that the surviving command still ends there.
///
/// Sites of the #3858 round 2 enumeration that no test in this class names, and why none can break the invariant [reading]:
/// - G2, O1, O2 (the OPERATOR slot's set): the slot has no attempt end; only the DEAD or rejoin edge clears it (O3 -> G4). The shared
///   id between the two requesters is F3, closed and pinned by `TopologyDrainsRequesterTest`.
/// - G3, G4, O3 (clear by id, clear by incarnation): a clear by id of a pin another attempt re-took is the failing input above; a clear
///   by incarnation at the DEAD or rejoin edge ends the life every entry of the node was set for, which is the end the invariant names.
/// - G5, O5 (reads), O4, O6, T4 (wiring): no mutation.
/// - T2 (`TopologyDrains.clear`): a no-op when the holder holds nothing (the F2 fix); it only clears when T1 re-took the pin, which is
///   the E1 input.
/// - M1's `raiseToDrain` (a pending EVICTION entry becomes a DRAIN attempt): the entry keeps its `seq`, so the same opener's gate and
///   grace timer own it: one attempt sets the command once and one end clears it.
/// - M2 joining an existing entry, M3, M4's DRAIN arm: the join sets nothing; the other two are reached by every test above.
/// - The gate against a concurrent cancel (rule M): pinned by `ClusterTopologyManagerDrainFenceTest`. [unverified: not read in this lane]
class DrainEntryOwnershipTest {
    private static final NodeId SELF = nodeId("node-self").unwrap();
    private static final NodeId TARGET = nodeId("node-d").unwrap();
    private static final HlcTimestamp HLC = new HlcTimestamp(HlcTimestamp.pack(1L, 0), SELF);
    private static final String EVICTED = OperatorWarningCode.NODE_RETIRED_IDENTITY_REJOINED.code();
    private static final String CANCELLED = OperatorWarningCode.NODE_DRAIN_CANCELLED_REJOINED.code();

    private final LedgerIssuerHarness h = new LedgerIssuerHarness();
    private final DrainCommandRegistry registry = h.registry;
    private final TopologyDrains drains = h.topologyDrains();
    private final CopyOnWriteArrayList<String> raised = new CopyOnWriteArrayList<>();
    private final CopyOnWriteArrayList<NodeId> refusalsAsked = new CopyOnWriteArrayList<>();
    private final AtomicBoolean retiring = new AtomicBoolean(true);
    private final AtomicBoolean failNextRequest = new AtomicBoolean(false);
    private ClusterTopologyManager ctm;

    @AfterEach
    void tearDown() {
        ctm.deactivate();
    }

    private void start(AutoHealConfig config) {
        h.admitted(TARGET, 7L);
        ctm = manager(config);
        ctm.setRetirementRefusal(_ -> Option.none());
        ctm.setOperatorWarningSink(OperatorWarningSink.handingOffTo(this::record));
        ctm.activate();
    }

    private void record(OperatorWarning warning) {
        raised.add(warning.code().code());
    }

    private List<DrainPin> pins() {
        return registry.pinOf(TARGET).stream().toList();
    }

    /// The ledger's refusal of an attempt over an open entry another attempt holds: the writer reports the transition's `DuplicateOpenEntry` as
    /// `NotHeld` (`DrainLedgerWriter#refused`), `OpenEntryOfAnotherOrigin` when the origin differs.
    private static boolean refusedAsAnotherAttempt(Result<Unit> answer) {
        return answer.fold(cause -> cause instanceof DrainLedgerWriter.Failure.NotHeld, _ -> false);
    }

    /// The command and its ledger entry hold for `window`, so a refused attempt's end (which has none to run) is not merely not yet observed.
    private void holdsFor(Duration window, String what) {
        await().during(window).atMost(window.plus(Duration.ofSeconds(5))).until(() -> registry.isDrainRequested(TARGET) && queueTargets(h.ledger()).equals(List.of(TARGET)));
        assertThat(registry.isDrainRequested(TARGET)).as(what).isTrue();
    }

    private void join() {
        ctm.onWorkerJoin(WorkerJoinDecision.workerJoinDecision(TARGET, "worker", HLC));
    }

    /// The eviction, then the later manager DRAIN attempt of the same live process: the ledger holds one entry per target and an entry another
    /// attempt opened is refused to this one (G37, G38: the route changed from "shares the entry" to "refused"; the property, that the later
    /// attempt's end never ends the eviction's command, is what the tests below pin through the cancel, the expiry and the deactivation).
    private void evictThenDrain() {
        join();
        await().atMost(Duration.ofSeconds(5)).until(() -> raised.contains(EVICTED));
        var evictionsPin = pins();

        assertThat(evictionsPin).as("instrument: the eviction's command is set").hasSize(1);
        assertThat(refusedAsAnotherAttempt(ctm.drainNode(TARGET, DrainReason.OPERATOR_COMMAND).await(BOUND))).as("instrument: the DRAIN attempt is refused, the entry is the eviction's (G37)").isTrue();
        assertThat(pins()).as("instrument: the refused DRAIN attempt left the eviction's command as it was").isEqualTo(evictionsPin);
        assertThat(queueTargets(h.ledger())).as("instrument: one open ledger entry for the target").containsExactly(TARGET);
    }

    // ---- E1 through grace expiry whose reap does not run (M6 `reapOwned` clears at its end, :2980) ----

    private void refuseTheReapThenExpireTheGrace() {
        ctm.setRetirementRefusal(id -> {
            refusalsAsked.add(id);
            return Option.some("#3858 test: reap refused");
        });
        await().atMost(Duration.ofSeconds(10)).until(() -> !refusalsAsked.isEmpty());
        // `graceTerminate` holds the manager's monitor from the refusal check to the clear; taking it here waits for the clear.
        synchronized (ctm) {
            assertThat(refusalsAsked).as("instrument: the grace expired and the reap was refused").isNotEmpty();
        }
    }

    /// Control: the same expiry with no eviction before it. The DRAIN attempt's own end clears its own command, so the
    /// monitor synchronisation above reaches the clear. Green before and after the fix.
    @Test
    void e1Control_graceExpiryOfAnAttemptWithNoEviction_clearsItsOwnCommand() {
        start(AutoHealConfig.DEFAULT.withProvisioningTimeout(timeSpan(1).seconds()));
        assertThat(ctm.drainNode(TARGET, DrainReason.OPERATOR_COMMAND).await().isSuccess()).as("instrument: the attempt was accepted").isTrue();
        refuseTheReapThenExpireTheGrace();

        assertThat(registry.isDrainRequested(TARGET)).as("control: the attempt's own end clears its own command").isFalse();
    }

    /// Red when: the later DRAIN attempt's grace expiry, whose reap is refused, ends the eviction's command while the node lives.
    @Test
    void e1_evictionThenDrain_refusedReapAtGraceExpiry_keepsTheEvictionsCommand() {
        start(AutoHealConfig.DEFAULT.withProvisioningTimeout(timeSpan(1).seconds()));
        evictThenDrain();
        // the refused attempt armed no grace timer; hold past the provisioning timeout (1 s) where its expiry would have run
        holdsFor(Duration.ofSeconds(3), "E1: a later attempt's expiry ended the eviction's command");
        assertThat(refusalsAsked).as("the refused attempt owns no grace timer, so no reap was asked").isEmpty();
    }

    // ---- E1 through the cancel (M7 `cancelAttempt`, :3956) ----

    /// Red when: the cancel of the later DRAIN attempt ends the eviction's command while the node lives.
    @Test
    void e1_evictionThenDrain_cancelOnRejoin_keepsTheEvictionsCommand() {
        start(AutoHealConfig.DEFAULT);
        evictThenDrain();
        retiring.set(false);
        join();

        holdsFor(Duration.ofSeconds(2), "E1: a later attempt's cancel ended the eviction's command");
        assertThat(raised).as("the refused attempt is no pending drain, so no cancel warning").doesNotContain(CANCELLED);
    }

    // ---- E1 through the deactivation (M8 `deactivate`, :4444) ----

    /// Red when: the deactivation clears the later DRAIN attempt's id, which is the eviction's, while the node lives.
    @Test
    void e1_evictionThenDrain_deactivation_keepsTheEvictionsCommand() {
        start(AutoHealConfig.DEFAULT);
        evictThenDrain();
        ctm.deactivate();

        assertThat(registry.isDrainRequested(TARGET)).as("E1: a deactivation ended the eviction's command").isTrue();
        assertThat(queueTargets(h.ledger())).as("E1: a deactivation ended the eviction's ledger entry").containsExactly(TARGET);
    }

    /// The eviction attempt ended leaving its command to the DEAD edge and handed its id over (G39): the sink forgets it, so a later clear of the
    /// target (the `drainCommandClear` every other attempt end makes) ends nothing of the eviction's entry. Red when: the manager does not hand the
    /// eviction over (`endAttempt`), the sink's handOver does not reach the holder, or the holder keeps the id: the clear then ends the entry.
    @Test
    void e1_eviction_handedOver_aLaterClearOfTheTarget_endsNothingOfTheEvictionsEntry() {
        start(AutoHealConfig.DEFAULT);
        join();
        await().atMost(Duration.ofSeconds(5)).until(() -> raised.contains(EVICTED));
        assertThat(queueTargets(h.ledger())).as("instrument: the eviction's entry is open").containsExactly(TARGET);

        drains.clear(TARGET);

        assertThat(queueTargets(h.ledger())).as("E1: a later clear ended the entry the handed-over eviction left to the DEAD edge").containsExactly(TARGET);
        assertThat(registry.isDrainRequested(TARGET)).as("E1: the eviction's command stands").isTrue();
    }

    /// The eviction's command still ends where the invariant puts its end: the DEAD edge (`DrainLedgerWriter#clearEndedLife`, the clear the node's
    /// membership listener makes on the edge into DEAD).
    @Test
    void e1_evictionThenDrain_afterTheDrainEnds_theDeadEdgeEndsTheEvictionsCommand() {
        start(AutoHealConfig.DEFAULT);
        evictThenDrain();
        ctm.deactivate();
        assertThat(registry.isDrainRequested(TARGET)).as("instrument: the refused DRAIN attempt had nothing to end and the eviction's command stands").isTrue();

        h.writer().clearEndedLife(TARGET, pins().getFirst().incarnation());

        assertThat(registry.isDrainRequested(TARGET)).as("the DEAD edge ends the eviction's command").isFalse();
    }

    // ---- M5 `untrack` (a failed request ends its attempt by release too): the same shape through the other release ----

    /// A DRAIN attempt whose request failed after the sink set the command ends by release (`untrack`, :2543) and leaves the command;
    /// a later DRAIN attempt of the same process shares the same ledger entry, and its cancel must leave it.
    private void failedAttemptThenAnotherThenCancel() {
        retiring.set(false);
        start(AutoHealConfig.DEFAULT);
        failNextRequest.set(true);
        assertThat(ctm.drainNode(TARGET, DrainReason.OPERATOR_COMMAND).await().isFailure()).as("instrument: the request failed").isTrue();
        var failedAttemptsPin = pins();

        assertThat(failedAttemptsPin).as("instrument: the failed attempt left its command").hasSize(1);
        assertThat(refusedAsAnotherAttempt(ctm.drainNode(TARGET, DrainReason.OPERATOR_COMMAND).await(BOUND))).as("instrument: the second attempt is refused, the entry is the failed attempt's (G37)").isTrue();
        assertThat(pins()).as("instrument: the refused second attempt left the failed attempt's command as it was").isEqualTo(failedAttemptsPin);
        assertThat(queueTargets(h.ledger())).as("instrument: one open ledger entry for the target").containsExactly(TARGET);
        join();
        holdsFor(Duration.ofSeconds(2), "E1: a later attempt's cancel ended the command a released attempt left");
        assertThat(raised).as("the refused attempt is no pending drain, so no cancel warning").doesNotContain(CANCELLED);
    }

    /// Red when: a later attempt's cancel ends the command a failed (released) attempt left to the DEAD edge.
    @Test
    void e1FailedRequest_failedAttemptThenAnotherThenCancel_keepsTheLeftCommand() {
        failedAttemptThenAnotherThenCancel();

        assertThat(registry.isDrainRequested(TARGET)).as("E1: a later attempt's cancel ended the command a released attempt left").isTrue();
    }

    private DrainSink sink() {
        var production = drains.sink(_ -> {});

        return new DrainSink() {
            @Override
            public Promise<Unit> request(NodeId target, DrainGate gate) {
                if (failNextRequest.compareAndSet(true, false)) {
                    drains.request(target, gate.attempt());

                    return Causes.cause("apply failed").promise();
                }

                return production.request(target, gate);
            }

            @Override
            public void release(NodeId target) {
                production.release(target);
            }

            @Override
            public void handOver(NodeId target, AcceptId attempt) {
                production.handOver(target, attempt);
            }
        };
    }

    private ClusterTopologyManager manager(AutoHealConfig autoHeal) {
        var self = NodeInfo.nodeInfo(SELF, NodeAddress.nodeAddress("localhost", 5000).unwrap());
        var peer = NodeInfo.nodeInfo(nodeId("node-a").unwrap(), NodeAddress.nodeAddress("localhost", 5001).unwrap());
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
                                                             new SwitchableLifecycle(retiring),
                                                             autoHeal,
                                                             DeploymentMap.deploymentMap(),
                                                             snapshots,
                                                             DrainEntryOwnershipTest::clusterConfig,
                                                             _ -> Promise.success(List.of()),
                                                             () -> ClusterPhase.NORMAL,
                                                             sink(),
                                                             drains::clear,
                                                             Option::none,
                                                             liveness);
    }

    static Option<ClusterConfigValue> clusterConfig() {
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

    static MessageRouter.MutableRouter quietRouter() {
        var router = MessageRouter.mutable();

        router.addRoute(NetworkServiceMessage.ListConnectedNodes.class, _ -> {});

        return router;
    }

    static final class EmptySnapshotSource implements GenerationSnapshotSource {
        @Override
        public Option<MembershipView> currentMembershipView() {
            return Option.none();
        }

        @Override
        public long observedRabiaTerm() {
            return 0L;
        }
    }

    /// Answers a re-admission as a retired identity (the join is an EVICTION) while `retiring` is set, and as done (the join is a new
    /// incarnation, which cancels a pending DRAIN) after it is cleared.
    record SwitchableLifecycle(AtomicBoolean retiring) implements NodeLifecycleManager {
        @Override
        public Promise<Unit> readmitExternal(NodeId nodeId) {
            return retiring.get()
                   ? new RetiredIdentityRejoined("rejoined", "its-replacement").promise()
                   : Promise.unitPromise();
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
