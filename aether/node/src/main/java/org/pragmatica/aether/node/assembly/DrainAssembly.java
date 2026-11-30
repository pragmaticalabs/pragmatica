// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.node.assembly;

import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.function.Function;
import java.util.function.Supplier;

import org.pragmatica.aether.api.AlertManager;
import org.pragmatica.aether.api.routes.NodeLifecycleRoutes;
import org.pragmatica.aether.deployment.cluster.ClusterDeploymentManager;
import org.pragmatica.aether.deployment.cluster.DrainGate;
import org.pragmatica.aether.deployment.cluster.DrainReason;
import org.pragmatica.aether.deployment.cluster.DrainSink;
import org.pragmatica.aether.deployment.drain.InFlightRequestTracker;
import org.pragmatica.aether.deployment.membership.fsm.MembershipFsm;
import org.pragmatica.aether.deployment.membership.fsm.MembershipTransitionRecord;
import org.pragmatica.aether.deployment.membership.ntt.DrainEpisode;
import org.pragmatica.aether.deployment.membership.ntt.DrainProcedure;
import org.pragmatica.aether.deployment.membership.ntt.HoldAnswerSource;
import org.pragmatica.aether.deployment.membership.ntt.LeaderReconciler;
import org.pragmatica.aether.deployment.membership.ntt.QuorumLossDetector;
import org.pragmatica.aether.deployment.membership.ntt.QuorumLossIntent;
import org.pragmatica.aether.invoke.InvocationHandler;
import org.pragmatica.aether.metrics.ClusterSyncCollector;
import org.pragmatica.aether.metrics.ClusterSyncPongSignalFan;
import org.pragmatica.aether.metrics.DrainCommandRegistry;
import org.pragmatica.aether.metrics.DrainSubject;
import org.pragmatica.aether.metrics.NodeReportedState;
import org.pragmatica.aether.metrics.NodeReportedStateHolder;
import org.pragmatica.aether.node.AetherNodeConfig;
import org.pragmatica.aether.node.DepartureLegs;
import org.pragmatica.aether.node.DhtDeparturePush;
import org.pragmatica.aether.node.StorageFactory;
import org.pragmatica.aether.node.health.CoreSwimHealthDetector;
import org.pragmatica.aether.slice.*;
import org.pragmatica.aether.slice.kvstore.AetherKey;
import org.pragmatica.aether.slice.kvstore.AetherValue;
import org.pragmatica.aether.slice.kvstore.DrainLedgerTransitions.Floor;
import org.pragmatica.aether.slice.kvstore.SliceRowSource;
import org.pragmatica.aether.worker.governor.CommunityDrainCoordinator;
import org.pragmatica.aether.worker.isolation.CoreAbsenceDetector;
import org.pragmatica.cluster.node.rabia.RabiaNode;
import org.pragmatica.cluster.state.kvstore.*;
import org.pragmatica.cluster.state.kvstore.KVCommand;
import org.pragmatica.cluster.state.kvstore.LeaderKey;
import org.pragmatica.cluster.state.kvstore.LeaderValue;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.drain.AcceptId;
import org.pragmatica.consensus.drain.Origin;
import org.pragmatica.dht.DHTRebalancer;
import org.pragmatica.dht.DHTTopologyListener;
import org.pragmatica.dht.DeparturePushObserver;
import org.pragmatica.lang.Contract;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.utils.SharedScheduler;
import org.pragmatica.utility.warning.OperatorWarningSink;

import static org.pragmatica.aether.node.AetherNode.LOG;
import static org.pragmatica.aether.node.AetherNode.buildQuorumCoConfirmation;
import static org.pragmatica.aether.node.AetherNode.configuredWorker;
import static org.pragmatica.aether.node.AetherNode.installedVoterIds;
import static org.pragmatica.aether.node.AetherNode.selfPlacementOperation;
import static org.pragmatica.aether.node.AetherNode.stopStorageMaintenance;
import static org.pragmatica.aether.node.AetherNode.wireQuorumCountTriggers;


/// The drain unit of the node assembly: everything that decides WHEN this node drains (quorum loss, core absence,
/// an operator command) and WHAT a drain does (stop scheduled fires and storage maintenance, announce, push DHT chunks,
/// exit). Moved out of `AetherNode` without change; the root calls the phases in the order it always ran them.
public sealed interface DrainAssembly {
    /// Everything the drain infrastructure reads from the assembly built so far.
    record InfrastructureInputs(AetherNodeConfig config,
                                KVStore<AetherKey, AetherValue> kvStore,
                                RabiaNode<KVCommand<AetherKey>> clusterNode,
                                InvocationHandler invocationHandler,
                                AtomicReference<BooleanSupplier> workerProjectionFreshRef,
                                AtomicReference<Predicate<NodeId>> departingSendersRef,
                                ClusterSyncCollector metricsCollector,
                                DHTRebalancer dhtRebalancer,
                                DHTTopologyListener dhtTopologyListener,
                                NodeReportedStateHolder nodeReportedStateHolder,
                                Map<String, StorageFactory.StorageSetup> storageSetups,
                                Runnable jvmExit) {}

    /// The drain infrastructure the rest of the assembly binds to. The three forward-declared refs are bound later by their
    /// owners (the cluster-event aggregator, the scheduled-task manager).
    record Infrastructure(InFlightRequestTracker inFlightTrackerForDrain,
                          AtomicReference<Consumer<DrainReason>> clusterEventDrainEmitterRef,
                          AtomicReference<Function<String, DeparturePushObserver>> departurePushObserverRef,
                          AtomicReference<Runnable> scheduledTaskDrainHookRef,
                          DrainProcedure drainProcedure,
                          CommunityDrainCoordinator communityDrain) {}

    /// Everything the quorum-loss and core-absence drain triggers read from the assembly built so far.
    /// `defer` is `PeriodicTasks::defer`, passed in because the arming list is package-private to the node package.
    record QuorumLossInputs(AetherNodeConfig config,
                            RabiaNode<KVCommand<AetherKey>> clusterNode,
                            LeaderReconciler leaderReconciler,
                            QuorumLossDetector quorumLossDetector,
                            MembershipFsm membershipFsm,
                            CoreSwimHealthDetector swimHealthDetector,
                            BooleanSupplier swimIsBootingSupplier,
                            ClusterSyncCollector metricsCollector,
                            NodeReportedStateHolder nodeReportedStateHolder,
                            DrainProcedure drainProcedure,
                            AlertManager alertManager,
                            BooleanSupplier isLeaderSupplier,
                            DrainCommandRegistry drainCommandRegistry,
                            DrainLedgerWriter drainLedgerWriter,
                            OperatorWarningSink operatorWarningSink,
                            Consumer<Supplier<ScheduledFuture<?>>> defer,
                            KVStore<AetherKey, AetherValue> kvStore,
                            SliceRowSource sliceRows,
                            ClusterSyncPongSignalFan pongSignalFan) {}

    /// The quorum-loss listener chain and the core-absence detector, which the assembly later reads again.
    /// `drainPort` is the leader's DRAIN channel the management server takes from here (C6-W0).
    record QuorumLossDrain(Consumer<QuorumLossIntent> quorumLossChain,
                           CoreAbsenceDetector coreAbsenceDetector,
                           NodeLifecycleRoutes.DrainPort drainPort) {}

    /// Drain infrastructure: the in-flight tracker, the invocation admission gate, the DHT departure push and the `DrainProcedure`.
    static Infrastructure drainInfrastructure(InfrastructureInputs in) {
        var config = in.config();
        var kvStore = in.kvStore();
        var clusterNode = in.clusterNode();
        var invocationHandler = in.invocationHandler();
        var workerProjectionFreshRef = in.workerProjectionFreshRef();
        var departingSendersRef = in.departingSendersRef();
        var metricsCollector = in.metricsCollector();
        var dhtRebalancer = in.dhtRebalancer();
        var dhtTopologyListener = in.dhtTopologyListener();
        var nodeReportedStateHolder = in.nodeReportedStateHolder();
        var storageSetups = in.storageSetups();
        var jvmExit = in.jvmExit();
        // Drain infrastructure: tracker is shared with NodeLifecycleRoutes (/api/node/inflight).
        // The DRAINING-atom-writing ConsensusDrainCoordinator was removed in Phase 2b — the
        // FSM-integrated DrainCoordinator wired into MembershipFsm/CTM is now a no-op stub.
        // The §8.2 unified drain procedure is owned by DrainProcedure (constructed below).
        var inFlightTrackerForDrain = InFlightRequestTracker.inFlightRequestTracker();

        invocationHandler.setInvocationAdmission(org.pragmatica.aether.invoke.InvocationAdmission.gated(inFlightTrackerForDrain,
                                                                                                        () -> workerProjectionFreshRef.get()
                                                                                                                                      .getAsBoolean()));
        // E2 Phase 2b (2026-05-28): DrainProcedure replaces SelfDrainCoordinator's execution
        // surface. It is a *pure procedure* — no triggers, no periodic ticks, no orphan
        // checker. The single caller in Phase 2b is the QuorumLossDetector quorum-loss
        // listener wired further down. Operator/CTM-initiated drain is delivered as a `DRAIN`
        // command on the leader↔node heartbeat (membership v2 §7.5.4) — there is no KV drain
        // record. Drain is heartbeat-reported and leader-cached, never stored in the KV-Store.
        //
        // `jvmExit` is threaded in from the factory: production is
        // `Runtime.getRuntime().halt(2)`, single-JVM hosts (Forge/Ember) pass a per-node
        // callback that stops the node gracefully without taking down the whole test JVM.
        //
        // `swimLeaveEmitter` is a no-op for Phase 2b — the SWIM `LEAVE` acceleration wiring
        // (spec §8.2 step 3) lands in Phase 6 once the SwimHealthDetector exposes a
        // `voluntaryLeave` API. The drain still halts the node; LEAVE is purely an
        // acceleration of peer-side suspect aging, not a correctness requirement.
        // Item-8 graft (stream-namespaces rebuild): forward-declared best-effort emitter resolved
        // once the ClusterEventAggregator is constructed below. DrainProcedure invokes it once at
        // the INACTIVE→DRAINING transition (single-shot via its CAS gate); the lambda no-ops until
        // the aggregator is bound. Kept as a Consumer<DrainReason> so aether-deployment stays free
        // of any ClusterEvent dependency.
        var clusterEventDrainEmitterRef = new java.util.concurrent.atomic.AtomicReference<java.util.function.Consumer<org.pragmatica.aether.deployment.cluster.DrainReason>>(reason -> {});
        // #427 graceful-departure push: the leaving node pushes its held DHT chunks to their new
        // replicas, ack-gated, before it halts. The DrainProcedure invokes it once the node quiesced,
        // inside the drain's DrainWindow, and its quiesced-fork exit waits for it (the push resolves
        // before the window's deadline; the grace fork never waits). #2034: sole-copy pages are resent
        // within an extra window and the push reports a DepartureOutcome. The observer factory —
        // resolved once the ClusterEventAggregator is bound below — maps the drain-episode subject to
        // the observer that raises the at-risk / delivered / incomplete events; it stays a no-op until
        // then, keeping aether-deployment free of any ClusterEvent / DHT-event dependency.
        // #1818: the push excludes every node the leader commanded to drain alongside this one (the
        // ping's global drain set), so it never lands on, or counts as a survivor, a co-drainer.
        var departurePushObserverRef = new AtomicReference<Function<String, DeparturePushObserver>>(_ -> DeparturePushObserver.noop());
        var movementDrain = new AtomicReference<Option<CommunityDrainCoordinator>>(Option.none());

        departingSendersRef.set(DhtDeparturePush.departingSenders(metricsCollector, dhtTopologyListener));
        var dhtDeparturePush = DhtDeparturePush.dhtDeparturePush(dhtRebalancer,
                                                                 metricsCollector,
                                                                 config.self(),
                                                                 departurePushObserverRef::get);
        var departurePush = DepartureLegs.composed(dhtDeparturePush,
                                                   movementDrain::get,
                                                   CommunityDrainCoordinator.ACK_BUDGET);
        // #273 item 1: forward-declared hook resolved once the ScheduledTaskManager is built below. The
        // drain edge for scheduled tasks is THIS emitter, not a MembershipDecision — `NodeDraining` has
        // no producer since the membership-v2 finale removed the per-node lifecycle projection.
        var scheduledTaskDrainHookRef = new java.util.concurrent.atomic.AtomicReference<Runnable>(() -> {});
        var drainProcedure = DrainProcedure.drainProcedure(inFlightTrackerForDrain,
                                                           () -> {},
                                                           drainInitiatedEmitter(scheduledTaskDrainHookRef,
                                                                                 () -> stopStorageMaintenance(storageSetups),
                                                                                 clusterEventDrainEmitterRef),
                                                           departurePush,
                                                           jvmExit,
                                                           () -> HoldAnswerSource.notHeld().holdAnswer(DrainEpisode.drainEpisode(config.self(),
                                                                                                                                 0)),
                                                           nodeReportedStateHolder::onPushSettled);
        var communityDrain = CommunityDrainCoordinator.communityDrainCoordinator(config.self(),
                                                                                 () -> kvStore.getTyped(LeaderKey.INSTANCE,
                                                                                                        LeaderValue.class)
                                                                                              .map(LeaderValue::leader),
                                                                                 () -> selfPlacementOperation(kvStore,
                                                                                                              config.self()),
                                                                                 clusterNode.network()::send,
                                                                                 () -> commandedDrain(drainProcedure,
                                                                                                      nodeReportedStateHolder));

        movementDrain.set(Option.some(communityDrain));

        return new Infrastructure(inFlightTrackerForDrain,
                                  clusterEventDrainEmitterRef,
                                  departurePushObserverRef,
                                  scheduledTaskDrainHookRef,
                                  drainProcedure,
                                  communityDrain);
    }

    /// DRAINING reports from the pong fan reach the membership FSM and the cluster deployment manager.
    static Unit bindDrainReport(ClusterSyncPongSignalFan pongSignalFan,
                                MembershipFsm membershipFsm,
                                Consumer<NodeId> drainReportTarget) {
        // #1054: every DRAINING pong the leader records is a drain acknowledgement, latched by the FSM for the
        // member's drain episode. It is latched as the pong lands because the readiness sweep forgets a halted
        // drainee within three pings, long before the DEPARTING timeout. An acknowledged drain terminalizes at
        // expiry; an undelivered DRAIN to a live target is withdrawn to MEMBER instead of reaped.
        pongSignalFan.onDrainingReported(drainReportListener(membershipFsm, drainReportTarget));

        return Unit.unit();
    }

    /// Quorum loss and core absence drive the drain procedure; the drain set observer marks announced departures.
    static QuorumLossDrain quorumLossDrain(QuorumLossInputs in) {
        var config = in.config();
        var clusterNode = in.clusterNode();
        var leaderReconciler = in.leaderReconciler();
        var quorumLossDetector = in.quorumLossDetector();
        var membershipFsm = in.membershipFsm();
        var swimHealthDetector = in.swimHealthDetector();
        var swimIsBootingSupplier = in.swimIsBootingSupplier();
        var metricsCollector = in.metricsCollector();
        var nodeReportedStateHolder = in.nodeReportedStateHolder();
        var drainProcedure = in.drainProcedure();
        var alertManager = in.alertManager();
        var isLeaderSupplier = in.isLeaderSupplier();
        var drainCommandRegistry = in.drainCommandRegistry();
        var drainLedgerWriter = in.drainLedgerWriter();
        var operatorWarningSink = in.operatorWarningSink();
        var defer = in.defer();
        // P3 (membership unification): quorum-loss is detected by QuorumLossDetector from the
        // unified tracker's stable membership (armed after first quorum; grace =
        // quorumLossDrainThreshold) and drives the §8.2 unified `DrainProcedure` directly.
        // Trigger detection (QuorumLossDetector) and procedure execution (DrainProcedure)
        // stay separated.
        Consumer<QuorumLossIntent> quorumLossChain = ((Consumer<QuorumLossIntent>) leaderReconciler::onQuorumLossIntent).andThen(intent -> drainProcedure.initiate(DrainReason.QUORUM_LOSS))
                                                                                                                        .andThen(intent -> nodeReportedStateHolder.onDrainStarted());

        quorumLossDetector.setQuorumLossListener(quorumLossChain);
        wireQuorumCountTriggers(quorumLossDetector, membershipFsm, clusterNode::onVoterConfiguration);
        // Fix C (split-brain self-fence co-confirmation): before the QUORUM_LOSS drain commits, the
        // detector consults this snapshot of the FSM's counted (MEMBER+SUSPECT) set vs raw-SWIM
        // liveness of the members missing from the STRICT (MEMBER-only) count. The strict count is
        // the detector's numerator; a false-FAULTY storm can wedge a still-present, SWIM-alive peer
        // pre-MEMBER (SUSPECT), dropping strict below quorum while the cluster is intact. Suppression
        // requires counted-still-quorate AND every stuck member SWIM-alive — a genuine partition
        // fails both (unreachable members are NOT SWIM-alive and age out of SUSPECT), so the real
        // self-fence is never masked.
        quorumLossDetector.setCoConfirmationSupplier(() -> buildQuorumCoConfirmation(membershipFsm,
                                                                                     swimHealthDetector::healthOf,
                                                                                     installedVoterIds(clusterNode)));
        // A6: gate the quorum-loss self-drain with the SAME cold-boot window the SWIM FAULTY-suppression
        // uses. On a simultaneous full-cluster restart SWIM's first probe-acks lag the QUIC attach, so the
        // detector's SWIM-alive count momentarily decays below threshold and healthy nodes would self-fence
        // before convergence (the 3/5-wedge root cause). Deferring the fence during the bounded cold-boot
        // window lets all nodes reform; a genuine minority still self-fences once the window elapses.
        quorumLossDetector.setColdBootSupplier(swimIsBootingSupplier);
        // #2315: the registry pins each drain to the target's boot token and incarnation, and compares an FSM edge against them.
        drainCommandRegistry.bindSubject(drainSubject(swimHealthDetector, membershipFsm));
        metricsCollector.setDrainCommandHandler(() -> commandedDrain(drainProcedure, nodeReportedStateHolder));
        // #2014: the leader is the only node that saw DrainRequested, so its FSM edge is the only place the
        // announced-departure mark was set. The leader's broadcast ping carries the global drain set to every
        // peer: mark each commanded node here so a follower's DEAD edge reads a planned departure as one.
        var drainEnded = nodeReadyAgain(metricsCollector::reportedStates).or(nodeUntracked(membershipFsm));
        var holdsDeadLife = nodeHoldsDeadLife(membershipFsm);

        metricsCollector.setDrainSetObserver(drainSetObserver(alertManager, config.self(), drainEnded, holdsDeadLife));
        // The leader never processes its own ping, so it re-derives its mark from its own registry each interval. Only
        // the LEADER: an operator drain never leaves the registry, so a node that was leader once and is not now would
        // keep re-marking a node that restarted under the new leader, silencing that node's next real crash (v-2043 N1).
        var ownDrainRecord = leaderOnlyDrainRecordTick(isLeaderSupplier,
                                                       drainCommandRegistry::drainTargets,
                                                       drainSetObserver(alertManager,
                                                                        config.self(),
                                                                        drainEnded,
                                                                        holdsDeadLife));

        defer.accept(() -> SharedScheduler.scheduleAtFixedRate(ownDrainRecord,
                                                               config.timeouts().cluster().pingInterval()));
        // Workers renew core contact from identified core ping OR pong responses. This is
        // reachability evidence only; all mutations still require committed core authority.
        var coreAbsenceDetector = CoreAbsenceDetector.coreAbsenceDetector(config.timeouts().cluster().coreAbsence(),
                                                                          config.timeouts().cluster().pingInterval());

        coreAbsenceDetector.setCoreAbsenceListener(_ -> initiateDrain(drainProcedure,
                                                                      nodeReportedStateHolder,
                                                                      DrainReason.CORE_ABSENCE));
        coreAbsenceDetector.setFenceSuppressor(() -> !configuredWorker(config));
        coreAbsenceDetector.setOperatorWarningSink(operatorWarningSink);
        metricsCollector.setCorePingObserver(coreAbsenceDetector::recordCorePing);
        coreAbsenceDetector.start();

        return new QuorumLossDrain(quorumLossChain,
                                   coreAbsenceDetector,
                                   drainPort(drainLedgerWriter,
                                             membershipFsm,
                                             DrainRoster.drainRoster(() -> installedVoterIds(clusterNode),
                                                                     () -> Option.some(membershipFsm),
                                                                     in.kvStore(),
                                                                     () -> Option.some(in.sliceRows()))));
    }

    /// Operator/controller drain sink (M10, cluster-topology-overhaul Wave 7): every drain command is the drain ledger's ACCEPT
    /// (#3413 P11a: the leader's cluster-sync ping carries it from the registry mirror the writer derives from the committed ledger; the
    /// target self-drains via its `DrainProcedure`, unchanged) and, once the ACCEPT is committed, a `DrainRequested` event through the
    /// authoritative `MembershipFsm` — the target transitions to DEPARTING (stops counting toward effective, H2 timeout terminalizes it
    /// if it goes silent, higher-incarnation `SwimHealthy` recovers it mid-drain) instead of the drain bypassing the FSM entirely. A
    /// refused ACCEPT fails the request and never reaches the FSM. The FSM holder is deref'd lazily: pre-FSM the ledger path alone
    /// applies (boot window only).
    static Promise<Unit> requestDrainThroughFsm(DrainLedgerWriter writer,
                                                DrainRoster roster,
                                                AtomicReference<MembershipFsm> membershipFsmRef,
                                                NodeId target) {
        return operatorAccept(writer,
                              roster,
                              target,
                              AcceptId.acceptId(UUID.randomUUID()),
                              roster::floorFor).onSuccess(_ -> Option.option(membershipFsmRef.get()).onPresent(fsm -> fsm.onDrainRequested(target)));
    }

    /// The drain ledger's committed core authority (#3413 P11a): the committed LeaderKey, only while it names `self` AND this node's leader
    /// manager holds the leadership AND consensus is active here. Any one false is no authority, and the writer refuses NOT_ACTIVE with
    /// nothing committed. `leader` and `active` are read lazily, in that order, only while the key names `self`.
    static Option<LeaderValue> committedCoreAuthority(Option<LeaderValue> committed,
                                                      NodeId self,
                                                      BooleanSupplier leader,
                                                      BooleanSupplier active) {
        return committed.filter(value -> value.leader()
                                              .equals(self)
                                         && leader.getAsBoolean()
                                         && active.getAsBoolean());
    }

    /// The leader's DRAIN channel for the management server (C6-W0, moved from the management unit): a request is the ledger's ACCEPT
    /// through the [DrainSink] (the FSM is told once it is committed), and the pending read is the committed ledger's open entries. A
    /// seam of its own so a test can pin both halves without building the quorum-loss inputs.
    static NodeLifecycleRoutes.DrainPort drainPort(DrainLedgerWriter writer,
                                                   MembershipFsm membershipFsm,
                                                   DrainRoster roster) {
        var sink = DrainSink.acknowledging((target, attempt) -> operatorAccept(writer,
                                                                               roster,
                                                                               target,
                                                                               attempt,
                                                                               roster::floorFor),
                                           membershipFsm::onDrainRequested);
        var forcedSink = DrainSink.acknowledging((target, attempt) -> operatorAccept(writer,
                                                                                     roster,
                                                                                     target,
                                                                                     attempt,
                                                                                     _ -> Floor.none()),
                                                 membershipFsm::onDrainRequested);

        return NodeLifecycleRoutes.DrainPort.registry(target -> sink.request(target, DrainGate.always()),
                                                      target -> forcedSink.request(target, DrainGate.always()),
                                                      writer::queuedTargets,
                                                      null);
    }

    /// The operator's ACCEPT of the attempt `attempt` (G37: one route request is one attempt, its id minted where the request's gate is made
    /// and never here). `floor` reads the slice floor the ledger's admission judges; a request forced past the floor (#1720) reads
    /// [Floor#none()], and the budget and the open entries are judged all the same.
    private static Promise<Unit> operatorAccept(DrainLedgerWriter writer,
                                                DrainRoster roster,
                                                NodeId target,
                                                AcceptId attempt,
                                                Function<NodeId, Floor> floor) {
        return writer.accept(target,
                             Origin.OPERATOR,
                             attempt,
                             roster.roleOf(target),
                             roster::budget,
                             () -> floor.apply(target));
    }

    /// #2063, #2315: an operator drain target stays in the leader's `DrainCommandRegistry` until the drain that set it is done or
    /// withdrawn, and each edge here names that drain by the identity the entry was pinned with, never by the node alone:
    ///
    /// - into DEAD: the life the drain was for ended. An entry pinned at a LATER incarnation is a drain of a newer life that this
    ///   (late) edge does not describe, and is kept ([DrainCommandRegistry#clearEndedLife]).
    /// - out of DEAD: a drain commanded on an already-DEAD node is ignored by the FSM, so it leaves no edge of its own and would be
    ///   inherited by the rejoin; an entry pinned before the re-admitted incarnation is cleared, one pinned at it is the new
    ///   life's ([DrainCommandRegistry#clearPriorLives]).
    /// - into MEMBER: no edge clears. A restarted process never reaches MEMBER under the id it drained under: the real `BootTokens`
    ///   keeps the first token of an id, refuses the restarted process and retires its id, so the drain of that life ends at its
    ///   own DEAD edge (pinned by `OperatorDrainRealTokensTest`). The SAME process back as MEMBER is the FSM's VIEW refuting or
    ///   withdrawing the drain (a higher-incarnation `SwimHealthy` from a live SWIM refutation, or the #1054 undelivered-drain
    ///   withdrawal) while the command is still in flight and the target is still to be told to drain; its entry stays, or the
    ///   leader stops pinging the DRAIN and the node never leaves.
    @Contract
    static void clearOperatorDrainOnDeath(DrainLedgerWriter writer, MembershipTransitionRecord record) {
        if ("Dead".equals(record.toState())) {
            writer.clearEndedLife(record.nodeId(), record.incarnation());
        } else if ("Dead".equals(record.fromState())) {
            writer.clearPriorLives(record.nodeId(), record.incarnation());
        }
    }

    /// The identity facts the registry pins a drain with and compares an edge against (#2315): the boot token the node's id names
    /// now (`0` without a token registry, or while none is recorded for the node) and the FSM's incarnation high-water mark for it.
    static DrainSubject drainSubject(CoreSwimHealthDetector swimHealthDetector, MembershipFsm membershipFsm) {
        return DrainSubject.drainSubject(node -> swimHealthDetector.bootTokens()
                                                                   .map(tokens -> tokens.tokenOf(node))
                                                                   .or(0L),
                                         node -> Option.option(membershipFsm.memberIncarnations().get(node)).or(0L));
    }

    @Contract
    private static void commandedDrain(DrainProcedure drainProcedure, NodeReportedStateHolder holder) {
        initiateDrain(drainProcedure, holder, DrainReason.COMMANDED);
    }

    /// #3193 ruling item 2: the halt a live worker runs when its own activation directive is retired (#3330: whatever the store holds)
    /// (`OwnDirectiveRetirement`). The same local drain the core-absence fence starts, under its own reason, so the drain
    /// ends in the node's drained exit (`AetherNode.EXIT_DRAINED`, through `jvmExit`) and no second exit route exists.
    static Runnable directiveRetiredHalt(DrainProcedure drainProcedure, NodeReportedStateHolder holder) {
        return () -> initiateDrain(drainProcedure, holder, DrainReason.DIRECTIVE_RETIRED);
    }

    private static void initiateDrain(DrainProcedure drainProcedure,
                                      NodeReportedStateHolder holder,
                                      DrainReason reason) {
        holder.onDrainStarted();
        drainProcedure.initiate(reason);
    }

    /// `DrainProcedure`'s single-shot `drainInitiatedEmitter`, invoked once inside the INACTIVE->DRAINING
    /// CAS and therefore the node's one drain edge, shared by all three triggers (QUORUM_LOSS,
    /// CORE_ABSENCE, COMMANDED). Three consumers, in falling order of consequence:
    ///
    ///   1. #273 item 1 — stop this node's ALL-mode scheduled fires. A correctness action.
    ///   2. Stop this node's storage promotion and per-node demotion.
    ///   3. #565 — emit `SelfDrainInitiated`, the one event that explains why a node left.
    ///
    /// The two hooks run FIRST but each inside its own no-throw guard, so neither can delay nor
    /// suppress (3). `DrainProcedure.emitDrainInitiatedSafely` already wraps the whole consumer, but that
    /// outer guard would let a throw from (1) or (2) swallow (3) — the exact loss #565 was filed for.
    ///
    /// Package-private and named rather than an inline lambda so the composition itself is testable:
    /// `ScheduledTaskDrainWiringBootTest` drives a real drain through it. Both arguments are
    /// forward-declared refs — the manager and the event aggregator are both constructed after
    /// `DrainProcedure`.
    static Consumer<DrainReason> drainInitiatedEmitter(AtomicReference<Runnable> scheduledTaskDrainHookRef,
                                                       Runnable storageMaintenanceStop,
                                                       AtomicReference<Consumer<DrainReason>> clusterEventDrainEmitterRef) {
        return reason -> {
            runDrainHookSafely("Scheduled-task", scheduledTaskDrainHookRef.get());
            runDrainHookSafely("Storage-maintenance", storageMaintenanceStop);
            clusterEventDrainEmitterRef.get()
                                       .accept(reason);
        };
    }

    private static void runDrainHookSafely(String name, Runnable hook) {
        try {
            hook.run();
        } catch (Throwable t) {
            LOG.warn("{} drain hook failed: {} — drain proceeds", name, t.getMessage());
        }
    }

    /// The leader's own-registry tick (#2014, v-2043 N1): feeds the registry's drain targets to `record` only while this
    /// node is the leader. Package-private so the gate and the feed are pinned without booting a node.
    static Runnable leaderOnlyDrainRecordTick(BooleanSupplier isLeader,
                                              Supplier<Set<NodeId>> registryTargets,
                                              Consumer<Set<NodeId>> record) {
        return () -> {
            if (isLeader.getAsBoolean()) {
                record.accept(registryTargets.get());
            }
        };
    }

    /// #2014: the drain record (the leader's broadcast set, or the leader's own registry) marks each commanded node
    /// (never self; the marks keep their order against each life's DEAD edge) as an announced departure on this observer. `drainEnded` is the only thing
    /// that ends a mark early. Package-private so the composition is pinned without booting a node.
    static Consumer<Set<NodeId>> drainSetObserver(AlertManager alertManager,
                                                  NodeId self,
                                                  Predicate<NodeId> drainEnded,
                                                  Predicate<NodeId> holdsDeadLife) {
        return drained -> alertManager.observeDrainSet(drained,
                                                       self,
                                                       System.currentTimeMillis(),
                                                       drainEnded,
                                                       holdsDeadLife);
    }

    /// The node reports itself READY in the readiness view this observer holds (the leader's pong fan, or a
    /// follower's cache of it): alive, responsive and not draining. One of the two facts that end a planned-departure
    /// mark short of its DEAD edge's consumer (#2014; the other is [#nodeUntracked]). Absence from the view is NOT evidence.
    /// Package-private for the pin.
    static java.util.function.Predicate<NodeId> nodeReadyAgain(java.util.function.Supplier<Map<NodeId, NodeReportedState>> reportedStates) {
        return id -> reportedStates.get()
                                   .get(id) == NodeReportedState.READY;
    }

    /// The membership FSM holds the node's life as DEAD, or its DEAD edge is still in flight (#2315, #3858 round 2): see
    /// `MembershipFsm#holdsDeadLife`. NOT drain-ended evidence: the FSM changes the state before its DEAD hooks run, so a mark whose
    /// departure notification is pending reads DEAD. It refuses an early drop of the mark and tells a settled id that the FSM has
    /// moved on to a later life. Package-private for the pin.
    static Predicate<NodeId> nodeHoldsDeadLife(MembershipFsm membershipFsm) {
        return membershipFsm::holdsDeadLife;
    }

    /// The membership FSM does not track the node (#2315 L5): a directory scope change dropped it (`MembershipFsm.setTrackingEligibility`)
    /// or it was never eligible. No DEAD edge, hence no departure notification, will ever come for it, so nothing is pending and its
    /// mark, which nothing else consumes, ends with the drain record. A tracked node, DEAD included, is never untracked: the FSM keeps
    /// a DEAD entry. It is not proof that no edge is in flight (a scope change can remove the tracking inside the DEAD window): the
    /// age-out pairs it with [`#nodeHoldsDeadLife`], which refuses. Package-private for the pin.
    static Predicate<NodeId> nodeUntracked(MembershipFsm membershipFsm) {
        return id -> !membershipFsm.memberStates()
                                   .containsKey(id);
    }

    /// #688: one DRAINING report feeds both halves of a drain — the membership FSM's acknowledgement
    /// (#1054) and the leader-side eviction loop. The CDM's `MembershipDecision.NodeDraining` arm is
    /// never emitted (membership-v2 finale), so this listener is the ONLY production entry to
    /// `startDrainEviction`. Package-private so the composition is pinned without booting a node.
    static Consumer<NodeId> drainReportListener(MembershipFsm membershipFsm,
                                                ClusterDeploymentManager clusterDeploymentManager) {
        return drainReportListener(membershipFsm, clusterDeploymentManager::onNodeDraining);
    }

    /// The same composition with the eviction half given as a target, which the deployment wiring binds per engine (B12).
    static Consumer<NodeId> drainReportListener(MembershipFsm membershipFsm, Consumer<NodeId> eviction) {
        return drainingNode -> {
            membershipFsm.onDrainAcknowledged(drainingNode);
            eviction.accept(drainingNode);
        };
    }

    record unused() implements DrainAssembly {}
}
