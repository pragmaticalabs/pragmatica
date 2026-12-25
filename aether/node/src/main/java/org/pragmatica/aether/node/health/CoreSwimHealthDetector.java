// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.node.health;

import java.net.InetSocketAddress;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.pragmatica.aether.metrics.observation.PeerObservationStore;
import org.pragmatica.aether.node.health.fsm.SwimHealthContext;
import org.pragmatica.aether.node.health.fsm.SwimHealthEvents;
import org.pragmatica.aether.node.health.fsm.SwimHealthState;
import org.pragmatica.aether.slice.generation.Epoch;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.net.BootTokens;
import org.pragmatica.consensus.net.NodeInfo;
import org.pragmatica.consensus.topology.TopologyConfig;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Contract;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.io.TimeSpan;
import org.pragmatica.lang.utils.SharedScheduler;
import org.pragmatica.messaging.MessageRouter;
import org.pragmatica.serialization.Deserializer;
import org.pragmatica.serialization.Serializer;
import org.pragmatica.statemachine.Fsm;
import org.pragmatica.swim.GossipChannel;
import org.pragmatica.swim.GossipDecryptObserver;
import org.pragmatica.swim.GossipEncryptor;
import org.pragmatica.swim.HealthSnapshot;
import org.pragmatica.consensus.net.quic.SharedUdpPort;
import org.pragmatica.swim.NettySwimTransport;
import org.pragmatica.swim.QuorumReport;
import org.pragmatica.swim.SwimConfig;
import org.pragmatica.swim.SwimHealth;
import org.pragmatica.swim.SwimMember;
import org.pragmatica.swim.SwimMembershipListener;
import org.pragmatica.swim.SwimMessage;
import org.pragmatica.swim.SwimObservation;
import org.pragmatica.swim.SwimProtocol;
import org.pragmatica.swim.SwimTransport;
import org.pragmatica.swim.TransportObservation;
import org.pragmatica.utility.warning.OperatorWarningCode;
import org.pragmatica.utility.warning.OperatorWarningSink;
import org.pragmatica.utility.warning.OperatorWarnings;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import static org.pragmatica.lang.Option.none;
import static org.pragmatica.lang.Option.option;
import static org.pragmatica.lang.io.TimeSpan.timeSpan;


public final class CoreSwimHealthDetector implements SwimMembershipListener {
    private static final Logger log = LoggerFactory.getLogger(CoreSwimHealthDetector.class);

    private final SwimHealthContext context;
    private final SwimConfig swimConfig;
    private volatile Predicate<NodeId> membershipEligibility = _ -> true;
    private volatile Option<BootTokens> bootTokens = Option.none();
    private volatile Option<OperatorWarningSink> operatorWarningSink = Option.none();
    private volatile List<NodeInfo> peerDirectory = List.of();
    /// #2936: this node's last quorum report, replayed onto a protocol created after it was made.
    private volatile QuorumReport selfQuorumReport = QuorumReport.HELD;
    /// How the detector builds the protocol it starts. Production never changes it; a test that drives the started
    /// protocol injects the test factory so every call into it completes before it returns (#3568).
    private volatile SwimProtocolFactory protocolFactory = SwimProtocol::swimProtocol;

    /// Builds the protocol the detector starts: the full production factory shape of [SwimProtocol].
    @FunctionalInterface
    public interface SwimProtocolFactory {
        Result<SwimProtocol> create(SwimConfig config,
                                    SwimTransport transport,
                                    SwimMembershipListener listener,
                                    NodeId selfId,
                                    InetSocketAddress selfAddress,
                                    BooleanSupplier isBooting,
                                    Predicate<NodeId> transportConnected);
    }

    /// Test-only (#3568): build the protocol [#start] creates with `factory`, so a test that drives that started
    /// protocol uses the test protocol factory like every other test. Call it before `start`.
    @Contract
    public void protocolFactoryForTest(SwimProtocolFactory factory) {
        protocolFactory = factory;
    }

    /// #2936: publish this node's own [QuorumReport] on its SWIM self-ALIVE (see `SwimProtocol.reportSelfQuorum`).
    /// Kept and replayed when the protocol starts later.
    public Unit reportSelfQuorum(QuorumReport report) {
        selfQuorumReport = report;
        protocol().onPresent(protocol -> protocol.reportSelfQuorum(report));

        return Unit.unit();
    }

    /// #2936: whether `peer` reports, over SWIM, that it is a voter that cannot write to its quorum. `false` before SWIM
    /// starts and for a peer that reports `OBSERVER` (passive by role).
    public boolean reportsQuorumLoss(NodeId peer) {
        return protocol().map(protocol -> protocol.reportsQuorumLoss(peer))
                       .or(false);
    }

    public Unit setMembershipEligibility(Predicate<NodeId> eligibility) {
        membershipEligibility = eligibility;
        protocol().onPresent(protocol -> protocol.setMembershipEligibility(eligibility));

        return Unit.unit();
    }

    /// Share the node's boot-token registry with SWIM — the SAME instance the QUIC transport admits
    /// Hellos through, so a process SWIM refuses cannot re-enter through the transport (terminal removal).
    public Unit setBootTokens(BootTokens registry) {
        bootTokens = Option.some(registry);
        protocol().onPresent(protocol -> protocol.setBootTokens(registry));

        return Unit.unit();
    }

    /// The registry [#setBootTokens] shared with SWIM and the QUIC transport, absent before the swim assembly set it.
    public Option<BootTokens> bootTokens() {
        return bootTokens;
    }

    /// Route SWIM's operator warnings to this node's cluster event log (#1574). Applied to a protocol
    /// that is already running, and to any protocol started later.
    public Unit setOperatorWarningSink(OperatorWarningSink sink) {
        operatorWarningSink = Option.some(sink);
        protocol().onPresent(protocol -> protocol.setOperatorWarningSink(sink));

        return Unit.unit();
    }

    /// Address hints start OBSERVED and require ordinary SWIM evidence before admission.
    public Unit observePeerDirectory(List<NodeInfo> directory) {
        peerDirectory = List.copyOf(directory);
        protocol().onPresent(this::seedPeerDirectory);

        return Unit.unit();
    }

    private void seedPeerDirectory(SwimProtocol protocol) {
        peerDirectory.forEach(node -> addSeedMember(protocol, node));
    }

    private final List<Consumer<SwimObservation>> pendingObservationListeners = new CopyOnWriteArrayList<>();

    /// Transport-observation emitters pending wiring into the underlying [`SwimProtocol`]
    /// once it is created in `seedAndWrap`. Bridges SWIM's protocol-level FAULTY edge
    /// (the only edge SWIM emits to the cluster-wide `TransportObservation` stream) to
    /// the cluster `MessageRouter`. Wired by the Aether node assembly.
    private final List<SwimProtocol.TransportObservationEmitter> pendingTransportObservationEmitters = new CopyOnWriteArrayList<>();

    /// Application gossip channels pending wiring into the underlying [`SwimProtocol`] once it is created in
    /// `seedAndWrap`; the storage prefetch channel registers here during node assembly.
    private final Map<Integer, GossipChannel> pendingGossipChannels = new ConcurrentHashMap<>();
    private volatile Option<AnnounceJoinCall> pendingAnnounceJoin = none();
    /// Guards [#assigned] and [#heldAnnounce]: a worker's seed announcement waits for its committed directive (#1840).
    private final Object assignmentGate = new Object();
    private boolean assigned;
    private Option<AnnounceJoinCall> heldAnnounce = none();
    private long heldSinceNanos;
    private boolean overdueRaised;
    private Option<ScheduledFuture<?>> overdueTimer = none();

    /// Test seam (#1840): runs inside the hold, after the decision to hold and before the call is stored, so a
    /// test can park the holder while an assignment arrives. Production never replaces it.
    private volatile Runnable afterHoldDecision = () -> {};

    private final MembershipResyncPolicy resync = MembershipResyncPolicy.membershipResyncPolicy();
    /// Test seam (#1308): runs on the starting thread once the SWIM port is bound and before the
    /// protocol is created, so a test can hold the detector in Starting or fail a start after a
    /// successful bind. Production never replaces it.
    private volatile Supplier<Result<Unit>> afterBind = Result::unitResult;
    private final AtomicInteger transportCreations = new AtomicInteger();
    /// One id per start() call. The start's own events carry it, so a result that settles late acts on no newer start.
    private final AtomicLong startIds = new AtomicLong();

    private record AnnounceJoinCall(NodeInfo self,
                                    String clusterName,
                                    long incarnation,
                                    long bootToken,
                                    List<InetSocketAddress> seeds) {}

    private CoreSwimHealthDetector(SwimHealthContext context, SwimConfig swimConfig) {
        this.context = context;
        this.swimConfig = swimConfig;
    }

    public static CoreSwimHealthDetector coreSwimHealthDetector(MessageRouter router,
                                                                TopologyConfig topologyConfig,
                                                                Serializer serializer,
                                                                Deserializer deserializer) {
        return coreSwimHealthDetector(router,
                                      topologyConfig,
                                      serializer,
                                      deserializer,
                                      () -> Epoch.ZERO,
                                      () -> true,
                                      PeerObservationStore.peerObservationStore(),
                                      SwimConfig.DEFAULT);
    }

    public static CoreSwimHealthDetector coreSwimHealthDetector(MessageRouter router,
                                                                TopologyConfig topologyConfig,
                                                                Serializer serializer,
                                                                Deserializer deserializer,
                                                                Supplier<Epoch> epochSupplier) {
        return coreSwimHealthDetector(router,
                                      topologyConfig,
                                      serializer,
                                      deserializer,
                                      epochSupplier,
                                      () -> true,
                                      PeerObservationStore.peerObservationStore(),
                                      SwimConfig.DEFAULT);
    }

    public static CoreSwimHealthDetector coreSwimHealthDetector(MessageRouter router,
                                                                TopologyConfig topologyConfig,
                                                                Serializer serializer,
                                                                Deserializer deserializer,
                                                                Supplier<Epoch> epochSupplier,
                                                                BooleanSupplier isLeaderSupplier,
                                                                PeerObservationStore observationStore) {
        return coreSwimHealthDetector(router,
                                      topologyConfig,
                                      serializer,
                                      deserializer,
                                      epochSupplier,
                                      isLeaderSupplier,
                                      observationStore,
                                      SwimConfig.DEFAULT);
    }

    public static CoreSwimHealthDetector coreSwimHealthDetector(MessageRouter router,
                                                                TopologyConfig topologyConfig,
                                                                Serializer serializer,
                                                                Deserializer deserializer,
                                                                Supplier<Epoch> epochSupplier,
                                                                BooleanSupplier isLeaderSupplier,
                                                                PeerObservationStore observationStore,
                                                                SwimConfig swimConfig) {
        return coreSwimHealthDetector(router,
                                      topologyConfig,
                                      serializer,
                                      deserializer,
                                      epochSupplier,
                                      isLeaderSupplier,
                                      observationStore,
                                      swimConfig,
                                      () -> true);
    }

    /// Phase-aware overload (D.3 three-phase model, 2026-05-11). `isBootingSupplier`
    /// is the cluster's `ClusterPhaseView.compute() == ClusterPhase.COLD_BOOT` projection
    /// wired from `AetherNode`. When `false` (NORMAL or RECOVERING), SWIM emits
    /// `FaultyObserved` regardless of per-peer `everSeenHealthy`.
    public static CoreSwimHealthDetector coreSwimHealthDetector(MessageRouter router,
                                                                TopologyConfig topologyConfig,
                                                                Serializer serializer,
                                                                Deserializer deserializer,
                                                                Supplier<Epoch> epochSupplier,
                                                                BooleanSupplier isLeaderSupplier,
                                                                PeerObservationStore observationStore,
                                                                SwimConfig swimConfig,
                                                                BooleanSupplier isBootingSupplier) {
        return coreSwimHealthDetector(router,
                                      topologyConfig,
                                      serializer,
                                      deserializer,
                                      epochSupplier,
                                      isLeaderSupplier,
                                      observationStore,
                                      swimConfig,
                                      isBootingSupplier,
                                      _ -> {});
    }

    public static CoreSwimHealthDetector coreSwimHealthDetector(MessageRouter router,
                                                                TopologyConfig topologyConfig,
                                                                Serializer serializer,
                                                                Deserializer deserializer,
                                                                Supplier<Epoch> epochSupplier,
                                                                BooleanSupplier isLeaderSupplier,
                                                                PeerObservationStore observationStore,
                                                                SwimConfig swimConfig,
                                                                BooleanSupplier isBootingSupplier,
                                                                java.util.function.Consumer<NodeId> faultyLeaderEvictor) {
        return coreSwimHealthDetector(router,
                                      topologyConfig,
                                      serializer,
                                      deserializer,
                                      epochSupplier,
                                      isLeaderSupplier,
                                      observationStore,
                                      swimConfig,
                                      isBootingSupplier,
                                      faultyLeaderEvictor,
                                      id -> false);
    }

    /// Deepest overload (gate RCA fix, 2026-06-11): additionally accepts the
    /// `transportConnected` predicate forwarded into [`SwimProtocol`] — the transport-
    /// connectivity veto for SWIM's never-HEALTHY join-grace bypass. Production wiring
    /// (`AetherNode`) sources it from the QUIC network's live `connectedPeers()` view (deref'd
    /// per call, so construction order is safe); the `id -> false` default of the shallower
    /// overloads never vetoes, preserving legacy behavior for tests.
    public static CoreSwimHealthDetector coreSwimHealthDetector(MessageRouter router,
                                                                TopologyConfig topologyConfig,
                                                                Serializer serializer,
                                                                Deserializer deserializer,
                                                                Supplier<Epoch> epochSupplier,
                                                                BooleanSupplier isLeaderSupplier,
                                                                PeerObservationStore observationStore,
                                                                SwimConfig swimConfig,
                                                                BooleanSupplier isBootingSupplier,
                                                                java.util.function.Consumer<NodeId> faultyLeaderEvictor,
                                                                Predicate<NodeId> transportConnected) {
        var ctxHolder = new AtomicReference<SwimHealthContext>();
        Function<Fsm<SwimHealthState, SwimHealthEvents>, SwimHealthState> initialStateFactory = fsm -> buildContextAndStopped(fsm,
                                                                                                                              ctxHolder,
                                                                                                                              router,
                                                                                                                              topologyConfig,
                                                                                                                              serializer,
                                                                                                                              deserializer,
                                                                                                                              epochSupplier,
                                                                                                                              isLeaderSupplier,
                                                                                                                              observationStore,
                                                                                                                              swimConfig,
                                                                                                                              isBootingSupplier,
                                                                                                                              faultyLeaderEvictor,
                                                                                                                              transportConnected);

        Fsm.fsm("swim-health",
                topologyConfig.self().id(),
                initialStateFactory);

        return new CoreSwimHealthDetector(ctxHolder.get(), swimConfig);
    }

    private static SwimHealthState buildContextAndStopped(Fsm<SwimHealthState, SwimHealthEvents> fsm,
                                                          AtomicReference<SwimHealthContext> ctxHolder,
                                                          MessageRouter router,
                                                          TopologyConfig topologyConfig,
                                                          Serializer serializer,
                                                          Deserializer deserializer,
                                                          Supplier<Epoch> epochSupplier,
                                                          BooleanSupplier isLeaderSupplier,
                                                          PeerObservationStore observationStore,
                                                          SwimConfig swimConfig,
                                                          BooleanSupplier isBootingSupplier,
                                                          java.util.function.Consumer<NodeId> faultyLeaderEvictor,
                                                          Predicate<NodeId> transportConnected) {
        var ctx = new SwimHealthContext(fsm,
                                        router,
                                        topologyConfig,
                                        serializer,
                                        deserializer,
                                        epochSupplier,
                                        isLeaderSupplier,
                                        observationStore,
                                        swimConfig,
                                        System::currentTimeMillis,
                                        isBootingSupplier,
                                        faultyLeaderEvictor,
                                        transportConnected);

        ctxHolder.set(ctx);

        return ctx.stopped();
    }

    public Promise<Unit> start() {
        return start(none(), GossipEncryptor.none());
    }

    /// When `stop()` already preceded the first start the detector is closed: no transport is built, no
    /// port is bound, and the start resolves as a no-op success (logged). It must not fail: the caller
    /// is stopping the node, and a failure would run `failNode`.
    public Promise<Unit> start(Option<SharedUdpPort> sharedUdpPort, GossipEncryptor gossipEncryptor) {
        return isClosed()
               ? refuseClosedStart()
               : startOpen(sharedUdpPort, gossipEncryptor);
    }

    private Promise<Unit> refuseClosedStart() {
        context.dispatch(new SwimHealthEvents.StartRequested(startIds.incrementAndGet()));
        log.info("SWIM start refused: the detector is closed (stop() preceded start()); nothing bound");

        return Promise.success(Unit.unit());
    }

    /// True once a `stop()` that preceded the first start has made the detector terminally stopped.
    public boolean isClosed() {
        return lifecycleState() instanceof SwimHealthState.Stopped(_, var closed) && closed;
    }

    /// True while a started protocol is owned. False after a start that resolved as a no-op because `stop()` won.
    public boolean isRunning() {
        return lifecycleState() instanceof SwimHealthState.Running;
    }

    @SuppressWarnings({"JBCT-RET-01", "JBCT-EX-01"})
    private Promise<Unit> startOpen(Option<SharedUdpPort> sharedUdpPort, GossipEncryptor gossipEncryptor) {
        var start = startIds.incrementAndGet();

        context.dispatch(new SwimHealthEvents.StartRequested(start));
        var selfAddress = new InetSocketAddress(findSelfHost(), findSelfPort());

        return createTransport(sharedUdpPort, gossipEncryptor).onSuccess(this::observeDecryption)
                              .onSuccessRun(transportCreations::incrementAndGet)
                              .flatMap(transport -> createAndStartProtocol(start,
                                                                           transport,
                                                                           selfAddress,
                                                                           gossipEncryptor))
                              .onSuccess(context::dispatch)
                              .mapToUnit()
                              .fold(cause -> startFailed(start, cause),
                                    Result::success)
                              .async();
    }

    /// FER (degrade forward): a start that fails once `stop()` has ended it is absorbed as the no-op success a refused start is, and
    /// logged. A node stop stops the detector before it closes the shared UDP socket (#3899), so a start still in flight can find the
    /// socket gone; reported as a failure it would run `failNode` (production: `Runtime.halt(2)`) under a graceful stop.
    /// Guarantee earned: a failure caused by the node's stop fails nobody, a newer start included. Mechanism: the stop takes the
    /// detector out of this start's `Starting` before the socket goes, and `Starting` with this start's id is never entered again.
    private Result<Unit> startFailed(long start, Cause cause) {
        if (!isInFlight(start)) {
            log.info("SWIM start abandoned: it was no longer the start in flight when it failed ({})", cause.message());

            return Result.unitResult();
        }

        context.dispatch(new SwimHealthEvents.StartFailed(start));

        return cause.result();
    }

    private boolean isInFlight(long start) {
        return lifecycleState() instanceof SwimHealthState.Starting(_, var current) && current == start;
    }

    @Contract
    public void stop() {
        cancelOverdueTimer();
        context.dispatch(new SwimHealthEvents.StopRequested());
    }

    /// A stopped node must not raise an overdue warning for a hold nobody will release.
    private void cancelOverdueTimer() {
        synchronized (assignmentGate) {
            overdueTimer.onPresent(timer -> timer.cancel(false));
            overdueTimer = none();
        }
    }

    public SwimHealthState lifecycleState() {
        return context.fsm()
                      .current();
    }

    /// How many transports start() has built: a refused start must leave this at zero.
    int transportCreationsForTest() {
        return transportCreations.get();
    }

    @Contract
    public void afterBindForTest(Supplier<Result<Unit>> hook) {
        afterBind = hook;
    }

    SwimHealthContext contextForTest() {
        return context;
    }

    @Contract
    public void onNodeConnected(NodeId nodeId) {
        context.dispatch(new SwimHealthEvents.PeerConnected(nodeId, none()));
    }

    @Contract
    public void onNodeConnected(NodeInfo peer) {
        context.dispatch(new SwimHealthEvents.PeerConnected(peer.id(), option(peer)));
    }

    @Override
    @Contract
    public void onMemberJoined(SwimMember member) {
        context.dispatch(new SwimHealthEvents.PeerJoined(member));
    }

    @Override
    @Contract
    public void onMemberSuspect(SwimMember member) {
        log.warn("SWIM member suspected: {}", member.nodeId());
        context.dispatch(new SwimHealthEvents.PeerSuspect(member));
    }

    @Override
    @Contract
    public void onMemberFaulty(SwimMember member, boolean firstHand) {
        context.dispatch(new SwimHealthEvents.PeerFaulty(member, firstHand));
    }

    @Override
    @Contract
    public void onMemberLeft(NodeId leftNodeId) {
        context.dispatch(new SwimHealthEvents.PeerLeft(leftNodeId));
    }

    @Contract
    public void onLeaderChanged(Option<NodeId> leader) {
        context.dispatch(new SwimHealthEvents.LeaderChanged(leader));
    }

    @Contract
    public void recordTransportHint(TransportObservation hint) {
        protocol().onPresent(p -> p.recordTransportHint(hint.peer(), hint));
    }

    @Contract
    public void addObservationListener(Consumer<SwimObservation> consumer) {
        pendingObservationListeners.add(consumer);
        protocol().onPresent(p -> p.addObservationListener(consumer));
    }

    /// `bootToken` is this process's random boot token, carried on every ANNOUNCE / self-ALIVE so peers
    /// refuse a different process reusing this NodeId (terminal removal, owner ruling session 28).
    @Contract
    public void announceJoin(NodeInfo self,
                             String clusterName,
                             long incarnation,
                             long bootToken,
                             List<InetSocketAddress> seeds) {
        pendingAnnounceJoin = option(new AnnounceJoinCall(self, clusterName, incarnation, bootToken, seeds));
        protocol().onPresent(p -> p.announceJoin(self, clusterName, incarnation, bootToken, seeds));
    }

    /// The worker form of [#announceJoin] (#1840): the node's identity is seeded at once, but the ANNOUNCE to
    /// `seeds` is held until [#markAssigned] says its activation directive is committed. Before that the node
    /// has no community, and the cores' membership scope admits no worker that is not a governor, so every round
    /// of the announce loop was traffic they dropped. Once assigned, the held announcement is released
    /// unchanged; a node already assigned announces at once.
    ///
    /// A hold is never silent: it is logged, and a hold still in place after `overdueAfter` raises
    /// [OperatorWarningCode#WORKER_ASSIGNMENT_OVERDUE], closed by [OperatorWarningCode#WORKER_ASSIGNED] when the
    /// directive finally commits. The hold itself is kept (the join does not depend on the announce).
    @Contract
    public void announceJoinWhenAssigned(NodeInfo self,
                                         String clusterName,
                                         long incarnation,
                                         long bootToken,
                                         List<InetSocketAddress> seeds,
                                         TimeSpan overdueAfter) {
        synchronized (assignmentGate) {
            var call = new AnnounceJoinCall(self, clusterName, incarnation, bootToken, seeds);

            if (assigned) {
                announceJoin(self, clusterName, incarnation, bootToken, seeds);
            } else {
                holdAnnounce(call, overdueAfter);
            }
        }
    }

    private void holdAnnounce(AnnounceJoinCall call, TimeSpan overdueAfter) {
        afterHoldDecision.run();
        heldAnnounce = option(call);
        heldSinceNanos = System.nanoTime();
        overdueTimer = option(SharedScheduler.schedule(this::raiseOverdueIfHeld, overdueAfter));
        log.info("SWIM ANNOUNCE for {} held until its activation directive is committed (overdue warning after {} ms)",
                 call.self().id().id(),
                 overdueAfter.millis());
        announceJoin(call.self(), call.clusterName(), call.incarnation(), call.bootToken(), List.of());
    }

    private void raiseOverdueIfHeld() {
        synchronized (assignmentGate) {
            if (heldAnnounce.isPresent()) {
                overdueRaised = true;
                OperatorWarnings.raise(log,
                                       warningSink(),
                                       OperatorWarningCode.WORKER_ASSIGNMENT_OVERDUE,
                                       selfIdText(),
                                       "Worker {} has no committed activation directive after {} ms: its SWIM ANNOUNCE is held and "
                                      + "the cluster's SWIM scope does not include it. Check that the leader admitted it (capacity "
                                      + "reservation or admission authorisation; the leader logs 'Cannot assign worker') and that its "
                                      + "directive was committed; otherwise replace the node with a fresh NodeId",
                                       selfIdText(),
                                       heldMillis());
            }
        }
    }

    /// This node's activation directive is committed: releases an announcement held by
    /// [#announceJoinWhenAssigned], once, and closes the overdue warning if one was raised. Idempotent; a later
    /// [#announceJoinWhenAssigned] announces at once.
    @Contract
    public void markAssigned() {
        synchronized (assignmentGate) {
            var held = heldAnnounce;
            var wasOverdue = overdueRaised;

            assigned = true;
            heldAnnounce = none();
            cancelOverdueTimer();
            held.onPresent(call -> releaseHeld(call, wasOverdue));
        }
    }

    private void releaseHeld(AnnounceJoinCall call, boolean wasOverdue) {
        var millis = heldMillis();

        log.info("SWIM ANNOUNCE for {} released after {} ms: its activation directive is committed",
                 call.self().id().id(),
                 millis);
        announceJoin(call.self(), call.clusterName(), call.incarnation(), call.bootToken(), call.seeds());
        if (wasOverdue) {
            OperatorWarnings.raise(log,
                                   warningSink(),
                                   OperatorWarningCode.WORKER_ASSIGNED,
                                   selfIdText(),
                                   "Worker {} received its activation directive after {} ms; its SWIM ANNOUNCE is released",
                                   selfIdText(),
                                   millis);
        }
    }

    private long heldMillis() {
        return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - heldSinceNanos);
    }

    private OperatorWarningSink warningSink() {
        return operatorWarningSink.or(OperatorWarningSink.logOnly());
    }

    private String selfIdText() {
        return context.topologyConfig()
                      .self()
                      .id();
    }

    /// Test seam (#1840): runs `action` while holding the assignment gate, so a test can show that a hold or a
    /// release started meanwhile waits for it.
    @Contract
    void underAssignmentGateForTest(Runnable action) {
        synchronized (assignmentGate) {
            action.run();
        }
    }

    @Contract
    void afterHoldDecisionForTest(Runnable hook) {
        afterHoldDecision = hook;
    }

    /// Asks the peers for the committed electorate's members this node's SWIM view still lacks (#1803).
    ///
    /// A replacement is minted with the peers that existed when it was minted, so the electorate it later
    /// joins can name voters its SWIM view never held: the join ack was merged through a scope that did not
    /// yet include them, and gossip about them is a one-shot. Re-announcing to the seeds and to every member
    /// already known makes each answer with its view again, merged now through the grown scope; a voter learned
    /// this way is dialed through the same discovery path as any other SWIM-introduced peer. Paced by
    /// [MembershipResyncPolicy]; a no-op while nothing is missing, before the announce call is known, or
    /// while the protocol is not running.
    @Contract
    public void requestMembershipView(Set<NodeId> electorate) {
        protocol().onPresent(protocol -> pendingAnnounceJoin.onPresent(call -> resyncMembership(protocol,
                                                                                                call,
                                                                                                electorate)));
    }

    private void resyncMembership(SwimProtocol protocol, AnnounceJoinCall call, Set<NodeId> electorate) {
        var self = call.self().id();
        var known = protocol.members();
        var missing = electorate.stream()
                                .filter(voter -> !voter.equals(self) && !known.containsKey(voter))
                                .collect(Collectors.toUnmodifiableSet());

        if (resync.permits(missing, System.nanoTime())) {
            protocol.requestMembershipView(call.self(), call.clusterName(), announceTargets(call, known.values()));
        }
    }

    private static List<InetSocketAddress> announceTargets(AnnounceJoinCall call, Collection<SwimMember> members) {
        return Stream.concat(call.seeds().stream(),
                             members.stream()
                                    .filter(member -> member.state() == SwimMember.MemberState.ALIVE)
                                    .map(SwimMember::address))
                     .distinct()
                     .toList();
    }

    public SwimHealth healthOf(NodeId nodeId) {
        return protocol().map(p -> p.healthOf(nodeId))
                       .or(SwimHealth.UNKNOWN);
    }

    /// This node's current durable SWIM self-incarnation — the single `(NodeId, incarnation)`
    /// authority fed to both SWIM membership and the metrics readiness epoch. Returns 0 before
    /// the underlying [`SwimProtocol`] is running / `announceJoin` has seeded it (pre-announce
    /// sentinel); the metrics supplier floors this at the captured boot value.
    public long selfIncarnation() {
        return protocol().map(SwimProtocol::selfIncarnation)
                       .or(0L);
    }

    /// Test-only: toggle silent-death fault injection on the SWIM UDP transport plane.
    /// Forwards to the running [`SwimTransport`] so a black-holed node goes silent on the
    /// SWIM plane in addition to QUIC, reproducing genuine silent death across both planes.
    @Contract
    public void setSwimBlackholed(boolean enabled) {
        transport().onPresent(t -> t.blackhole(enabled));
    }

    /// Test-only per-peer partition (#1730): drop SWIM traffic to and from `unreachable`, resolved to their SWIM
    /// addresses from the current membership. An empty set heals.
    @Contract
    public void setSwimPeerPartition(java.util.Set<NodeId> unreachable) {
        var addresses = protocol().map(p -> p.members()
                                             .values()
                                             .stream()
                                             .filter(member -> unreachable.contains(member.nodeId()))
                                             .map(SwimMember::address)
                                             .collect(java.util.stream.Collectors.toSet()))
                                .or(java.util.Set.of());

        transport().onPresent(t -> t.dropPeers(address -> addresses.stream()
                                                                   .anyMatch(dropped -> sameEndpoint(dropped, address))));
    }

    private static boolean sameEndpoint(InetSocketAddress left, InetSocketAddress right) {
        return left.getPort() == right.getPort()
               && (left.getAddress() == null || right.getAddress() == null || left.getAddress()
                                                                                  .isLoopbackAddress() && right.getAddress()
                                                                                                               .isLoopbackAddress() || left.getAddress()
                                                                                                                                           .equals(right.getAddress()));
    }

    private Option<SwimTransport> transport() {
        return switch (context.fsm()
                              .current()) {
            case SwimHealthState.Running r -> option(r.transport());
            default -> none();
        };
    }

    /// Register a cluster-wide [`org.pragmatica.consensus.topology.TransportObservation`] emitter.
    /// Invoked from `SwimProtocol.emitFaultyOrUnknown` whenever a peer transitions to FAULTY,
    /// producing `TransportObservation.PeerObservedFaulty` for the cluster `MessageRouter`.
    /// Buffered until the underlying [`SwimProtocol`] is constructed (start path).
    @Contract
    public void addTransportObservationEmitter(SwimProtocol.TransportObservationEmitter emitter) {
        pendingTransportObservationEmitters.add(emitter);
        protocol().onPresent(p -> p.addTransportObservationEmitter(emitter));
    }

    /// Registers an application [GossipChannel]: once per probe round SWIM asks it what to say to one random
    /// ALIVE peer, and hands it what peers say. Buffered until the underlying [`SwimProtocol`] is constructed.
    @Contract
    public void registerGossipChannel(int channel, GossipChannel handler) {
        pendingGossipChannels.put(channel, handler);
        protocol().onPresent(p -> p.registerGossipChannel(channel, handler));
    }

    /// What application gossip has done on the running protocol; absent before SWIM starts.
    public Option<SwimProtocol.AppGossipStats> appGossipStats() {
        return protocol().map(SwimProtocol::appGossipStats);
    }

    public Option<HealthSnapshot> currentHealth() {
        return protocol().map(SwimProtocol::currentHealth);
    }

    /// Read-only snapshot of the currently ALIVE SWIM members. Additive, hot-path-free
    /// projection over the underlying [`SwimProtocol`] membership map — returns an empty
    /// list before the protocol is running. Feeds the worker-side governor announcer, whose
    /// `onMembershipChange` re-reads this set on every SWIM observation edge.
    public List<SwimMember> aliveMembers() {
        return protocol().map(SwimProtocol::members)
                       .map(members -> members.values()
                                              .stream()
                                              .filter(member -> member.state() == SwimMember.MemberState.ALIVE)
                                              .toList())
                       .or(List.of());
    }

    private Option<SwimProtocol> protocol() {
        return switch (context.fsm()
                              .current()) {
            case SwimHealthState.Running r -> option(r.swim());
            default -> none();
        };
    }

    /// #1200: a datagram this node cannot open because its key id is unknown becomes a `gossip-key-unknown-from-peer` operator event
    /// naming the sender, with `gossip-key-peer-decrypted` as its recovery. The sink is read when a warning is raised, so one bound
    /// after the transport started is used.
    @Contract
    private void observeDecryption(SwimTransport transport) {
        transport.decryptObserver(GossipDecryptObserver.reporting(() -> operatorWarningSink.or(OperatorWarningSink.logOnly())));
    }

    /// SWIM rides the cluster's shared UDP socket (#3899) when the network owns one; with none, the transport is the standalone form.
    private Result<SwimTransport> createTransport(Option<SharedUdpPort> sharedUdpPort, GossipEncryptor encryptor) {
        return sharedUdpPort.map(port -> NettySwimTransport.nettySwimTransport(context.serializer(),
                                                                               context.deserializer(),
                                                                               encryptor,
                                                                               port))
                            .or(() -> NettySwimTransport.nettySwimTransport(context.serializer(),
                                                                            context.deserializer(),
                                                                            encryptor));
    }

    @SuppressWarnings({"JBCT-RET-01", "JBCT-EX-01"})
    private Result<SwimHealthEvents.ProtocolReady> createAndStartProtocol(long start,
                                                                          SwimTransport transport,
                                                                          InetSocketAddress selfAddress,
                                                                          GossipEncryptor encryptor) {
        return transport.start((sender, message) -> deliverToProtocol(sender, message))
                        .await(timeSpan(5).seconds())
                        .onFailure(cause -> log.error("SWIM transport failed to start: {}",
                                                      cause.message()))
                        .flatMap(_ -> afterBind.get())
                        .flatMap(_ -> protocolFactory.create(swimConfig,
                                                             transport,
                                                             this,
                                                             context.topologyConfig().self(),
                                                             selfAddress,
                                                             context.isBootingSupplier(),
                                                             context.transportConnected()))
                        .flatMap(SwimProtocol::start)
                        .map(protocol -> seedAndWrap(start, protocol, transport, encryptor))
                        .onFailure(_ -> transport.stop());
    }

    private SwimHealthEvents.ProtocolReady seedAndWrap(long start,
                                                       SwimProtocol protocol,
                                                       SwimTransport transport,
                                                       GossipEncryptor encryptor) {
        // Register observation listeners + transport-observation emitters BEFORE seeding members.
        // seedMembers adds the configured peers, each of which fires a `MemberDiscovered` observation
        // (notifyMemberJoined → deliverObservation) that the AetherNode listener routes into the QUIC
        // dial set. If seeding ran first (the prior order), those seed observations fired into an empty
        // observationListeners list and were lost — a last-joining node (which learns its peers only
        // from the static seed set, having missed peers' live ANNOUNCE window) then never populated its
        // dial set and, being the higher NodeId that must initiate, never dialed — wedging cold-start.
        protocol.setMembershipEligibility(membershipEligibility);
        bootTokens.onPresent(protocol::setBootTokens);
        operatorWarningSink.onPresent(protocol::setOperatorWarningSink);
        pendingObservationListeners.forEach(protocol::addObservationListener);
        pendingTransportObservationEmitters.forEach(protocol::addTransportObservationEmitter);
        pendingGossipChannels.forEach(protocol::registerGossipChannel);
        protocol.reportSelfQuorum(selfQuorumReport);
        seedMembers(protocol);
        seedPeerDirectory(protocol);
        pendingAnnounceJoin.onPresent(call -> protocol.announceJoin(call.self(),
                                                                    call.clusterName(),
                                                                    call.incarnation(),
                                                                    call.bootToken(),
                                                                    call.seeds()));

        return new SwimHealthEvents.ProtocolReady(start, protocol, transport, encryptor);
    }

    private void seedMembers(SwimProtocol protocol) {
        context.topologyConfig()
               .coreNodes()
               .stream()
               .filter(node -> !node.id()
                                    .equals(context.topologyConfig().self()))
               .forEach(node -> addSeedMember(protocol, node));
    }

    private static void addSeedMember(SwimProtocol protocol, NodeInfo node) {
        var host = node.address().host();
        var swimAddress = InetSocketAddress.createUnresolved(host,
                                                             node.address().port());

        protocol.addSeedMember(node.id(), swimAddress);
    }

    private void deliverToProtocol(InetSocketAddress sender, SwimMessage message) {
        if (context.fsm().current() instanceof SwimHealthState.Running running) {
            running.swim().onMessage(sender, message);
        }
    }

    private int findSelfPort() {
        return context.findSelfNode()
                      .map(n -> n.address()
                                 .port())
                      .or(0);
    }

    private String findSelfHost() {
        return context.findSelfNode()
                      .map(n -> n.address()
                                 .host())
                      .or("localhost");
    }
}
