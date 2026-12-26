// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.node.deployment;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentSkipListMap;
import java.util.concurrent.Executor;
import java.util.concurrent.ScheduledFuture;
import java.util.function.BiConsumer;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import java.util.stream.Collectors;

import org.pragmatica.aether.slice.kvstore.AetherKey;
import org.pragmatica.aether.slice.kvstore.AetherValue;
import org.pragmatica.aether.slice.kvstore.AetherKey.NodeDepartureKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.SliceObservedKey;
import org.pragmatica.aether.slice.kvstore.AetherValue.DeploymentEngine;
import org.pragmatica.aether.slice.kvstore.ObservedSliceFeed;
import org.pragmatica.aether.slice.kvstore.ObservedSliceListener;
import org.pragmatica.aether.slice.kvstore.SliceRowSource;
import org.pragmatica.aether.deployment.cluster.fsm2.ClusterInput;
import org.pragmatica.aether.deployment.cluster.fsm2.ClusterState;
import org.pragmatica.aether.deployment.cluster.fsm2.MembershipSlice;
import org.pragmatica.aether.deployment.cluster.fsm2.Timing;
import org.pragmatica.aether.deployment.membership.committed.NodeReadyMessage;
import org.pragmatica.aether.deployment.membership.committed.NodeRecordApplier.NodeSide;
import org.pragmatica.aether.deployment.membership.committed.NodeSideHolder;
import org.pragmatica.aether.deployment.membership.committed.OwnRecordRead;
import org.pragmatica.aether.deployment.membership.committed.QuorumServingMonitor;
import org.pragmatica.aether.deployment.membership.committed.QuorumServingRule.QuorumTimeout;
import org.pragmatica.aether.deployment.membership.committed.SuspicionReportMessage;
import org.pragmatica.aether.deployment.membership.fsm.MemberDescriptor;
import org.pragmatica.aether.deployment.membership.fsm.WorkerJoinDecision;
import org.pragmatica.aether.deployment.membership.fsm.WorkerLeaveDecision;
import org.pragmatica.aether.deployment.membership.ntt.QuorumLossDetector;
import org.pragmatica.aether.deployment.node.machine.NodeFsmInput;
import org.pragmatica.aether.deployment.schema.SchemaOrchestratorService;
import org.pragmatica.cluster.state.kvstore.KVCommand;
import org.pragmatica.cluster.state.kvstore.KVNotificationRouter;
import org.pragmatica.cluster.state.kvstore.KVStore;
import org.pragmatica.cluster.state.kvstore.KVStoreNotification;
import org.pragmatica.cluster.state.kvstore.KVStoreNotification.ValuePut;
import org.pragmatica.hlc.HlcTimestamp;
import org.pragmatica.utility.warning.OperatorWarningCode;
import org.pragmatica.utility.warning.OperatorWarningSink;
import org.pragmatica.utility.warning.OperatorWarnings;
import org.pragmatica.aether.deployment.wiring.FsmTimers;
import org.pragmatica.aether.deployment.wiring.NodeReadySender;
import org.pragmatica.aether.deployment.wiring.SuspicionReportSender;
import org.pragmatica.cluster.state.kvstore.LeaderKey;
import org.pragmatica.aether.deployment.cluster.TerminationRetirement;
import org.pragmatica.aether.node.AetherNodeConfig;
import org.pragmatica.cluster.metrics.ClusterSyncMessage.ClusterSyncPong;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.ProtocolMessage;
import org.pragmatica.consensus.leader.LeaderNotification;
import org.pragmatica.consensus.topology.ClusterStateNotification;
import org.pragmatica.consensus.topology.ObserverResumedNotification;
import org.pragmatica.consensus.topology.MembershipDecision;
import org.pragmatica.lang.Contract;
import org.pragmatica.lang.Functions.Fn1;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.io.TimeSpan;
import org.pragmatica.lang.utils.SharedScheduler;
import org.pragmatica.messaging.Message;
import org.pragmatica.messaging.MessageRouter;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import static org.pragmatica.lang.Promise.promise;


/// **The only place a deployment hook of the node is bound** (phase-3 design 8.3, D2, W-15, W-32). Every deployment hook of the node goes through
/// here, and each binding is recorded as `<branch point> -> <target>`; the record is compared with the checked-in baseline (`wiring-fsm2.txt`), so
/// a hook bound to the wrong target, or a branch point nobody bound, is a red test and not a silent behaviour.
///
/// A hook is bound through [Fsm2System] and [Fsm2Routes], or, where the FSM2 side exists only on a core (or only on a worker), it is an explicit
/// **counted drop** on the other role (`aether_deployment_fsm2_dropped_total{point}`).
///
/// The activation hooks (B2 the quorum edge, B7 the leader toggle) are additionally gated by the [EngineMarkerGuard]: a node whose marker
/// disagrees with the cluster's activates no FSMs during its window (design 8.2).
///
/// **N-2, discharged.** `ConfigChanged` (B5) reaches the node interpreter on a FSM2 core: the adapter executes every `LocalStep`, `NOTIFY_CONFIG`
/// included (its switch is exhaustive, so a step it could not run is a compile error), and the hook is bound without a condition, on a core
/// and on a worker (#2757).
///
/// **The worker arm (F3, P3-D; replaces N-3).** A FSM2 worker gets the node half of a [Fsm2System]: the node FSM's KV routes (B1.node, over the
/// replica feed, know `23ca0fd65f` D.2), the quorum edge (B2), the level-heal (B3), the passive-client switch as its entry edge (B4), the config
/// hook (B5), the self-ready signal (B6) and the stop drain (B13). Every cluster-side hook (B1.cluster, B7, B8, B9, B12, B14, B16) stays
/// unbound or a counted drop on a worker: a worker never leads.
public final class DeploymentWiring {
    private static final Logger log = LoggerFactory.getLogger(DeploymentWiring.class);
    private static final String DROPPED_TARGET = "dropped";
    /// The drop point of a config change applied before the FSM2 system is attached (#2757).
    static final String B5_PRE_ATTACH = "B5.ConfigApplied.preAttach";

    /// What the wiring reads from the node: its identity, the store's thread-scoped stamp accessors and the admission seam (the one reader
    /// of tokens and incarnations, delta 7), and the ordered read of its own committed record (#4271).
    public record Node(NodeId self,
                       LongSupplier revision,
                       BooleanSupplier replaying,
                       AdmissionSeam admissions,
                       OwnRecordRead ownRecord) {}

    /// The links a core's suspicion reports leave by: the cores of the local membership, the peers connected now, the targeted send
    /// of the cluster network, and `local`, this node's own router.
    public record SuspicionLinks(Supplier<Set<NodeId>> cores,
                                 Supplier<Set<NodeId>> connectedPeers,
                                 BiConsumer<NodeId, ProtocolMessage> send,
                                 Consumer<Message> local) {
        public static SuspicionLinks suspicionLinks(Supplier<Set<NodeId>> cores,
                                                    Supplier<Set<NodeId>> connectedPeers,
                                                    BiConsumer<NodeId, ProtocolMessage> send,
                                                    Consumer<Message> local) {
            return new SuspicionLinks(cores, connectedPeers, send, local);
        }

        /// Not a broadcast: that one also reaches the workers, which have no route for the report and would warn about every one.
        @Contract
        private void deliver(SuspicionReportMessage message) {
            var connected = connectedPeers.get();

            cores.get().stream().filter(connected::contains).forEach(peer -> send.accept(peer, message));
            local.accept(message);
        }
    }

    private final NodeId self;
    private final boolean worker;
    private final MeterRegistry registry;
    private final EngineMarkerGuard guard;
    private final AdmissionSeam admissions;
    private final Fsm2Routes routes;
    private final Option<NodeSideHolder> nodeSide;
    private final Option<QuorumServingMonitor> quorumMonitor;
    private volatile Option<ScheduledFuture<?>> quorumTicks = Option.none();
    private final Map<String, String> bindings = new ConcurrentSkipListMap<>();
    private volatile Option<Fsm2System> system = Option.none();
    private volatile Option<NodeReadySender> nodeReady = Option.none();
    private volatile Option<SuspicionReportSender> suspicionReports = Option.none();

    private DeploymentWiring(boolean worker,
                             MeterRegistry registry,
                             EngineMarkerGuard guard,
                             Node node,
                             Runnable ownDeparted) {
        this.self = node.self();
        this.worker = worker;
        this.registry = registry;
        this.guard = guard;
        this.admissions = node.admissions();
        bindings.put("B13.Stop", fsm2TargetOrDrop("fsm2:Fsm2System.deactivateCluster"));
        bindings.put("B13.StopDrain", "fsm2:Fsm2System.drainNode");
        bindings.put("B16.Seams", fsm2TargetOrDrop("fsm2:SeamPoller"));
        bindings.put("B20.LineageMint", "marker=" + DeploymentEngine.FSM2);
        bindings.put("B21.SliceRows", "fsm2:SliceRowSource.observed");
        this.routes = Fsm2Routes.fsm2Routes(routeTargets(node, this::deliverToNode, this::deliverToCluster));
        this.nodeSide = nodeSideOf(worker, node.self(), ownDeparted);
        this.quorumMonitor = nodeSide.map(holder -> QuorumServingMonitor.quorumServingMonitor(holder, node.ownRecord()));
    }

    /// The core's one [NodeSideHolder] (lane L7a, OneNodeSidePerNode), at the Init of its record on the global ring (a core record
    /// is on the global ring, C-4137-1); a worker holds none (worker records wait for Q-D). The core's record route writes it; the
    /// NodeReady sender reads it (lane L7c, [#bindNodeReady]), and lane L7h's quorum monitor steps and reads it. `ownDeparted` runs once, on its own
    /// thread, when the record the holder applied says this node has departed.
    private static Option<NodeSideHolder> nodeSideOf(boolean worker, NodeId self, Runnable ownDeparted) {
        return worker
               ? Option.none()
               : Option.some(NodeSideHolder.nodeSideHolder(NodeSide.nodeSide(self, MembershipSlice.GLOBAL_RING),
                                                           ownDeparted));
    }

    /// The core's quorum timer (lane L7h, membership N-3/A-3): one `NodeQuorumTick` per leader heartbeat interval, and
    /// [#QUORUM_TIMEOUT] ticks without a majority heartbeat halt the node. Marked guess: the spec fixes no `quorum_loss_timeout`,
    /// only `quorum_heartbeat_interval <= quorum_loss_timeout / 5`; 15 ticks of 1 s keeps today's 15 s `QuorumLossDetector`
    /// split timeout.
    static final long QUORUM_TICK_MS = Timing.DEFAULT.heartbeatInterval();
    /// Design-out: the literal is positive, the factory's only refusal.
    static final QuorumTimeout QUORUM_TIMEOUT = QuorumTimeout.quorumTimeout(15).unwrap();
    /// How long a closed gate waits for one read of the node's own record before a later tick reads again. Five ticks is a chosen value,
    /// not derived from another timeout; a commit takes milliseconds, so only a read that will not be answered reaches it.
    static final TimeSpan OWN_RECORD_READ_TIMEOUT = TimeSpan.timeSpan(5 * QUORUM_TICK_MS).millis();

    private static ScheduledFuture<?> quorumTicking(QuorumServingMonitor monitor) {
        return SharedScheduler.scheduleAtFixedRate(() -> monitor.onTick(QUORUM_TIMEOUT),
                                                   TimeSpan.timeSpan(QUORUM_TICK_MS).millis());
    }

    /// The core's node-side holder; none on a worker (tests).
    Option<NodeSideHolder> nodeSideHolder() {
        return nodeSide;
    }

    /// The core's quorum monitor (lane L7h, C-L9-1), over the core's ONE [NodeSideHolder] (OneNodeSidePerNode, v4248a N1):
    /// the record apply and the heartbeat and tick steps update the same side. None on a worker (tests).
    Option<QuorumServingMonitor> quorumServingMonitor() {
        return quorumMonitor;
    }

    /// The monitor that drives the node's serving gate (#4271): the core's quorum monitor; none on a worker, which keeps the quorum-loss
    /// drain as its only fence.
    public Option<QuorumServingMonitor> servingGateMonitor() {
        return quorumMonitor;
    }

    /// The core's armed quorum tick, from [#start] (v4271a F2): none on a worker or before [#start]; [#stop] cancels it (tests).
    Option<ScheduledFuture<?>> quorumTicks() {
        return quorumTicks;
    }

    /// The FSM2 routes' targets: the node's stamp accessors and, for the writer's boot token, its admission seam (delta 7).
    static Fsm2Routes.Targets routeTargets(Node node,
                                           Fsm2Routes.Sink<NodeFsmInput> toNode,
                                           Fsm2Routes.Sink<ClusterInput> toCluster) {
        return new Fsm2Routes.Targets(node.self(),
                                      node.revision(),
                                      node.replaying(),
                                      node.admissions()::tokenOf,
                                      toNode,
                                      toCluster);
    }

    /// The node's wiring: builds the engine marker guard over the node's own committed mirror (a refused node exits through `exit`), and records
    /// every binding. The guard's window is `engineMismatchWindowMs`. A core whose own committed record says it has departed exits through
    /// `exit` too ([#ownDeparted]), unless `draining` says the node's drain already runs. `cluster` is the node's consensus `apply`: a core
    /// whose serving gate closed reads its own record through it before the gate reopens.
    public static DeploymentWiring deploymentWiring(AetherNodeConfig config,
                                                    boolean worker,
                                                    KVStore<AetherKey, AetherValue> store,
                                                    AdmissionSeam admissions,
                                                    MeterRegistry registry,
                                                    OperatorWarningSink warnings,
                                                    BooleanSupplier draining,
                                                    Runnable exit,
                                                    Fn1<Promise<List<Object>>, List<KVCommand<AetherKey>>> cluster) {
        var guard = EngineMarkerGuard.engineMarkerGuard(config.self(),
                                                        engineMismatchWindowMs(config),
                                                        EngineMarkerGuard.readerOver(store),
                                                        FsmTimers.sharedScheduler(),
                                                        System::currentTimeMillis,
                                                        warnings,
                                                        _ -> Thread.ofVirtual()
                                                                   .name("engine-mismatch-exit")
                                                                   .start(exit));
        // The stamp is read only by the Fsm2Routes handlers, inside the dispatch, where it is present. Empty (a read off the dispatching
        // thread, a wiring bug) maps to 0, which FsmRuntime drops and counts as dropped_revision (watermark >= 0): the fail-safe Fsm2Routes
        // documents. NodeFsmInterpreterTest (aRevisionZeroKvInput_againstAFreshWatermark_isDropped_notStepped) pins the drop; the binding itself is
        // pinned by DeploymentWiringProductionBindingTest; Fsm2RoutesTest pins only that the stamp reads 0 outside the dispatch.
        var wiring = deploymentWiring(worker,
                                      registry,
                                      guard,
                                      new Node(config.self(),
                                               () -> store.notificationRevision()
                                                          .or(0L),
                                               store::isReplaying,
                                               admissions,
                                               OwnRecordRead.consensusRead(config.self(),
                                                                           OWN_RECORD_READ_TIMEOUT,
                                                                           cluster)),
                                      () -> ownDeparted(config.self(), draining, warnings, exit));

        return listeningForInstalls(wiring, store);
    }

    /// This node applied its own departed record: the majority removed it, and its NodeId cannot serve again, so one operator warning says so
    /// and the node exits through `exit`. A node whose drain already runs keeps the drain's own exit: it is leaving as planned, and the drain's
    /// grace deadline bounds it.
    private static Unit ownDeparted(NodeId self,
                                    BooleanSupplier draining,
                                    OperatorWarningSink warnings,
                                    Runnable exit) {
        if (draining.getAsBoolean()) {
            log.info("Node {} applied its own departed record while draining; the drain exits the node", self.id());

            return Unit.unit();
        }

        OperatorWarnings.raise(log,
                               warnings,
                               OperatorWarningCode.NODE_REMOVED_BY_MAJORITY,
                               self.id(),
                               "Node {} was removed by the majority; start it under a fresh NodeId. The node exits now, and a restart under"
                              + " the same NodeId exits again.",
                               self.id());
        exit.run();

        return Unit.unit();
    }

    /// D8: on an FSM2 worker every replay item of the store, the replica feed's and the metadata channel's alike, tells the node FSM which snapshot it
    /// installs. A core registers nothing: its interpreter drops replay-flagged inputs.
    static DeploymentWiring listeningForInstalls(DeploymentWiring wiring, KVStore<AetherKey, AetherValue> store) {
        if (wiring.worker) {
            store.onReplayStart(wiring::snapshotInstalled);
        }

        return wiring;
    }

    /// A replica snapshot was installed in the worker's store at `revision`; the node FSM resets its replay watermark to it (ruling D8).
    @Contract
    void snapshotInstalled(long revision) {
        system.onPresent(fsm2 -> fsm2.nodeInterpreter()
                                     .installedAt(revision));
    }

    /// The routes resolve the interpreters when an input arrives, not when the routes are built: the system is assembled after the route table
    /// is, and a notification can only arrive once the table is wired. `ownDeparted` runs once when this core applied its own departed record.
    public static DeploymentWiring deploymentWiring(boolean worker,
                                                    MeterRegistry registry,
                                                    EngineMarkerGuard guard,
                                                    Node node,
                                                    Runnable ownDeparted) {
        return new DeploymentWiring(worker, registry, guard, node, ownDeparted);
    }

    private boolean deliverToNode(NodeFsmInput input, long revision, boolean replay) {
        return system.map(fsm2 -> fsm2.nodeInterpreter()
                                      .deliverKv(input, revision, replay))
                     .or(false);
    }

    private boolean deliverToCluster(ClusterInput input, long revision, boolean replay) {
        return system.map(fsm2 -> fsm2.clusterInterpreter()
                                      .deliverKv(input, revision, replay))
                     .or(false);
    }

    /// The target of a hook whose FSM2 side exists only on a core: the FSM2 target there, a drop on a FSM2 worker (a worker never leads).
    private String fsm2TargetOrDrop(String fsm2Target) {
        return worker
               ? DROPPED_TARGET
               : fsm2Target;
    }

    /// The registry the FSM2 metrics are published to (the sensor arms T reads).
    public MeterRegistry meters() {
        return registry;
    }

    /// The committed model the FSM2 cluster FSM holds, for the management API's community count (#3159): a read of the interpreter's
    /// published state at answer time, a dormant state while the system is not attached.
    public Option<Supplier<ClusterState>> clusterModel() {
        return Option.some(this::clusterState);
    }

    private ClusterState clusterState() {
        return system.map(fsm2 -> fsm2.clusterInterpreter()
                                      .state())
                     .or(ClusterState.initial());
    }

    public EngineMarkerGuard guard() {
        return guard;
    }

    /// The admission seam the routes, the seam poller and the FSM2 system read tokens and incarnations through (delta 7).
    public AdmissionSeam admissions() {
        return admissions;
    }

    /// B21 (deployment state machine spec 1.6.1): where a reader that scans the store reads the per-node slice rows: the current
    /// `SliceObservedKey` rows, stale only when the seam's token for the node is known and differs from the row's (C8: an unknown token reads current).
    public SliceRowSource sliceRows() {
        return SliceRowSource.observed(admissions::tokenOf);
    }

    // -- the FSM2 engine -------------------------------------------------------------------------------------------
    /// Attaches the assembled FSM2 system: a core's whole system, a worker's node half. Refused when the system's role
    /// is not the node's (a core's system handed to a worker, or the reverse).
    @Contract
    public void attach(Fsm2System assembled) {
        if (assembled.worker() == worker) {
            system = Option.some(assembled);
            bindings.put("B15.construction", "fsm2:Fsm2System");
            bindings.put("B6.SelfReady", "fsm2:SelfReady effect");
        }
    }

    public Option<Fsm2System> system() {
        return system;
    }

    /// Lane L7c (C-L5A-1): binds the core's [NodeReadySender] over its node-side holder. Its `NodeReady` goes to `peers` (every
    /// other core, through the cluster network) and to `local` (this node's own router): the leader the report is for may be
    /// this node, and a broadcast skips its sender. Every core's route delivers it to that core's cluster FSM, and only an
    /// active leader's FSM acts on it (a dormant one drops it). The sender runs from [#start()] to [#stop()]. On a worker
    /// nothing is bound. The resend interval is the production `Timing.nodeReadyResend`: [Fsm2System#timing]
    /// builds the production [Timing] from [Timing#DEFAULT] and overrides only the tick and the apply bounds.
    @Contract
    public void bindNodeReady(Consumer<ProtocolMessage> peers, Consumer<Message> local) {
        nodeReady = nodeSide.map(holder -> NodeReadySender.nodeReadySender(holder,
                                                                           message -> reported(peers, local, message),
                                                                           FsmTimers.sharedScheduler(),
                                                                           Timing.DEFAULT.nodeReadyResend()));
        nodeReady.onPresent(_ -> bindings.put("B9.NodeReadySender", "fsm2:NodeReadySender"));
    }

    /// Binds the core's [SuspicionReportSender]: every `Timing.suspicionReport` it reports the cores this node holds failed to every other
    /// connected core and to this node itself, because the leader evaluates its tally only on its own report. It runs from [#start()] to
    /// [#stop()]. On a worker nothing is bound. The timings are the production ones: [Fsm2System#timing] leaves the
    /// suspicion timings of [Timing#DEFAULT] as they are, so the leader expires a report by the same interval.
    @Contract
    public void bindSuspicionReports(SuspicionReportSender.Facts facts,
                                     SuspicionLinks links,
                                     FsmTimers.TimerService clock) {
        if (!worker) {
            suspicionReports = Option.some(SuspicionReportSender.suspicionReportSender(self,
                                                                                       facts,
                                                                                       links::deliver,
                                                                                       clock,
                                                                                       Timing.DEFAULT,
                                                                                       System::currentTimeMillis));
            bindings.put("B9.SuspicionReportSender", "fsm2:SuspicionReportSender");
        }
    }

    /// What the suspicion reports read on this node: the quorum-loss detector, the core half of the local membership's DEAD set (a worker is
    /// no voter and never departs by a tally), the peers connected now, and the monotonic clock.
    public static SuspicionReportSender.Facts suspicionFacts(QuorumLossDetector detector,
                                                             Supplier<Map<NodeId, MemberDescriptor>> deadMembers,
                                                             Supplier<Set<NodeId>> connectedPeers,
                                                             LongSupplier monoNs) {
        return SuspicionReportSender.Facts.facts(detector::isArmed,
                                                 detector::currentReport,
                                                 () -> MembershipInputs.deadSet(deadMembers.get()).cores(),
                                                 connectedPeers,
                                                 monoNs);
    }

    private static Unit reported(Consumer<ProtocolMessage> peers, Consumer<Message> local, NodeReadyMessage message) {
        peers.accept(message);
        local.accept(message);

        return Unit.unit();
    }

    // -- counted drops -----------------------------------------------------------------------------------------------
    /// A hook taking one event that has no FSM2 target in this node's role: a counted drop.
    private <T> Consumer<T> droppedHook(String point) {
        return recorded(point, DROPPED_TARGET, dropped(point));
    }

    /// A hook without an event that has no FSM2 target in this node's role: a counted drop.
    private Runnable droppedRunnable(String point) {
        return recorded(point, DROPPED_TARGET, () -> dropCounter(point).increment());
    }

    private <T> Consumer<T> dropped(String point) {
        return _ -> dropCounter(point).increment();
    }

    private Counter dropCounter(String point) {
        return registry.counter("aether_deployment_fsm2_dropped_total", "point", point);
    }

    private <T> T recorded(String point, String target, T hook) {
        bindings.put(point, target);

        return hook;
    }

    // -- FSM2 hooks --------------------------------------------------------------------------------------------------
    /// B1, B8: the KV routes of both FSMs; for a worker the node FSM's routes only.
    @Contract
    public void registerKv(KVNotificationRouter.Builder<AetherKey, AetherValue> builder) {
        if (worker) {
            registerNodeKv(builder);
        } else {
            registerFsm2Kv(builder);
        }
    }

    private void registerFsm2Kv(KVNotificationRouter.Builder<AetherKey, AetherValue> builder) {
        routes.register(builder);
        nodeSide.onPresent(holder -> routes.registerNodeRecords(builder, holder));
        quorumMonitor.onPresent(monitor -> routes.registerQuorumHeartbeats(builder, monitor));
        Fsm2Routes.CLUSTER_PUT_FAMILIES.forEach(type -> bindings.put("B1.cluster." + type.getSimpleName() + ".put",
                                                                     "fsm2:Fsm2Routes"));
        Fsm2Routes.CLUSTER_REMOVE_FAMILIES.forEach(type -> bindings.put("B1.cluster." + type.getSimpleName() + ".remove",
                                                                        "fsm2:Fsm2Routes"));
        recordNodeRoutes();
    }

    private void registerNodeKv(KVNotificationRouter.Builder<AetherKey, AetherValue> builder) {
        routes.registerNode(builder);
        recordNodeRoutes();
    }

    private void recordNodeRoutes() {
        List.of("SliceDesiredKey", "SliceObservedKey", "SliceTargetKey", "VersionRoutingKey").forEach(family -> bindings.put("B1.node." + family,
                                                                                                                             "fsm2:Fsm2Routes"));
    }

    /// B21 (deployment state machine spec 1.6.1, R-1.6.6): the routes of the readers outside the two FSMs that follow the observed rows. On a core and on a worker alike, the `SliceObservedKey` puts and removes feed the `state` listeners through a state feed and the
    /// `traffic` listeners through a traffic feed, which also follows the `NodeDepartureKey` records; both read tokens through the admission
    /// seam.
    @Contract
    public void registerReaders(KVNotificationRouter.Builder<AetherKey, AetherValue> builder,
                                List<ObservedSliceListener> state,
                                List<ObservedSliceListener> traffic) {
        registerObservedFeeds(builder,
                              ObservedSliceFeed.stateFeed(admissions::tokenOf, state),
                              ObservedSliceFeed.trafficFeed(admissions::tokenOf, traffic),
                              readerNames(state),
                              readerNames(traffic));
    }

    private void registerObservedFeeds(KVNotificationRouter.Builder<AetherKey, AetherValue> builder,
                                       ObservedSliceFeed stateFeed,
                                       ObservedSliceFeed trafficFeed,
                                       String stateReaders,
                                       String trafficReaders) {
        builder.onPut(SliceObservedKey.class, stateFeed::onObservedPut)
               .onRemove(SliceObservedKey.class, stateFeed::onObservedRemove)
               .onPut(SliceObservedKey.class, trafficFeed::onObservedPut)
               .onRemove(SliceObservedKey.class, trafficFeed::onObservedRemove)
               .onPut(NodeDepartureKey.class, trafficFeed::onDeparturePut)
               .onRemove(NodeDepartureKey.class, trafficFeed::onDepartureRemove);
        bindings.put("B21.readers.state.SliceObservedKey", "fsm2:ObservedSliceFeed.stateFeed" + stateReaders);
        bindings.put("B21.readers.traffic.SliceObservedKey", "fsm2:ObservedSliceFeed.trafficFeed" + trafficReaders);
        bindings.put("B21.readers.traffic.NodeDepartureKey", "fsm2:ObservedSliceFeed.trafficFeed" + trafficReaders);
    }

    /// The readers a feed hands rows to, by type, so the baseline pins WHICH readers `AetherNode` wired and a dropped one is a changed row.
    private static String readerNames(List<ObservedSliceListener> readers) {
        return readers.stream()
                      .map(DeploymentWiring::typeName)
                      .collect(Collectors.joining(",", "[", "]"));
    }

    /// The class name without its package; unlike `getSimpleName` it is not empty for an anonymous class.
    private static String typeName(Object reader) {
        var name = reader.getClass().getName();

        return name.substring(name.lastIndexOf('.') + 1);
    }

    /// B2, B3, B7, B8, B9: the message routes the FSM2 engine consumes; for a worker the quorum edge (B2) only.
    @Contract
    public void registerEntries(List<MessageRouter.Entry<?>> entries, BooleanSupplier consensusReady) {
        if (worker) {
            registerQuorumEdge(entries);
        } else {
            registerFsm2Entries(entries);
            registerObserverEdge(entries, consensusReady);
        }
    }

    /// B3, the edge beside the level-heal (#2221): an observer publishes no `ACTIVE` quorum edge, so its own signal asks for entry. A worker's
    /// engine is a passive client and never publishes it.
    private void registerObserverEdge(List<MessageRouter.Entry<?>> entries, BooleanSupplier consensusReady) {
        entries.add(MessageRouter.Entry.route(ObserverResumedNotification.class,
                                              _ -> system.onPresent(fsm2 -> fsm2.onObserverResumed(consensusReady))));
        bindings.put("B3.ObserverResumed", "fsm2:Fsm2System.onObserverResumed");
    }

    private void registerQuorumEdge(List<MessageRouter.Entry<?>> entries) {
        entries.add(MessageRouter.Entry.route(ClusterStateNotification.class,
                                              notification -> system.onPresent(fsm2 -> fsm2.onClusterStateNotification(notification))));
        bindings.put("B2.ClusterStateNotification", "fsm2:Fsm2System.onClusterStateNotification");
    }

    private void registerFsm2Entries(List<MessageRouter.Entry<?>> entries) {
        registerQuorumEdge(entries);
        entries.add(MessageRouter.Entry.route(LeaderNotification.LeaderChange.class,
                                              change -> system.onPresent(fsm2 -> fsm2.onLeaderChange(change))));
        entries.addAll(routes.leaderEntries());
        entries.add(MessageRouter.Entry.route(MembershipDecision.NodeJoined.class,
                                              decision -> system.onPresent(fsm2 -> fsm2.membership()
                                                                                       .onNodeJoined(decision))));
        entries.add(MessageRouter.Entry.route(MembershipDecision.NodeRemoved.class,
                                              decision -> system.onPresent(fsm2 -> fsm2.membership()
                                                                                       .onNodeRemoved(decision))));
        // Lane L7c (C-L5A-1): a core's NodeReady, from a peer or from this node, reaches the cluster FSM's membership step.
        entries.add(MessageRouter.Entry.route(NodeReadyMessage.class,
                                              message -> system.onPresent(fsm2 -> fsm2.clusterInterpreter()
                                                                                      .deliver(ClusterInput.NodeReady.nodeReady(message)))));
        // A core's suspicion report, from a peer or from this node, reaches the cluster FSM; only an active leader's tally counts it.
        entries.add(MessageRouter.Entry.route(SuspicionReportMessage.class,
                                              message -> system.onPresent(fsm2 -> fsm2.clusterInterpreter()
                                                                                      .deliver(ClusterInput.SuspicionReported.suspicionReported(message)))));
        bindings.put("B7.LeaderChange", "fsm2:Fsm2System.onLeaderChange");
        bindings.put("B8.LeaderKey", "fsm2:Fsm2Routes.leaderEntries");
        bindings.put("B9.NodeJoined", "fsm2:MembershipInputs");
        bindings.put("B9.NodeRemoved", "fsm2:MembershipInputs");
        bindings.put("B9.NodeReadyMessage", "fsm2:ClusterInput.NodeReady");
        bindings.put("B9.SuspicionReportMessage", "fsm2:ClusterInput.SuspicionReported");
    }

    /// B3: the 5 s activation level-heal: the interpreter's entry request, resolved when it fires (the system is attached right after the wiring is built).
    public Runnable activationDriver(BooleanSupplier consensusActive) {
        return recorded("B3.ActivationDriver", "fsm2:Fsm2System.reconcileActivation", fsm2Driver(consensusActive));
    }

    private Runnable fsm2Driver(BooleanSupplier consensusActive) {
        return () -> system.onPresent(fsm2 -> fsm2.reconcileActivation(consensusActive));
    }

    /// B6: the self-ready signal is driven by the `SelfReady` effect.
    public Unit selfReady(String target) {
        bindings.put("B6.SelfReady", target);

        return Unit.unit();
    }

    /// B4: the passive-client switch. Under FSM2 on a worker, the worker's entry edge ([Fsm2System#onPassiveClientReady], resolved when it fires:
    /// the hook is built before the system is attached); on a core a counted drop.
    public Runnable passiveClientSwitch() {
        return worker
               ? recorded("B4.PassiveClientSwitch", "fsm2:Fsm2System.onPassiveClientReady", this::passiveClientReady)
               : droppedRunnable("B4.PassiveClientSwitch");
    }

    private void passiveClientReady() {
        system.onPresent(Fsm2System::onPassiveClientReady);
    }

    /// B5: a config applied. On a core and on a worker (#2757), the node interpreter's `ConfigChanged` (NI-5).
    public Consumer<String> configApplied() {
        return recorded("B5.ConfigApplied", "fsm2:NodeFsmInput.ConfigChanged", this::configChanged);
    }

    /// #2757: a change applied before [#attach] is dropped and counted (`aether_deployment_fsm2_dropped_total{point=B5.ConfigApplied.preAttach}`).
    /// Design-out, not loss: no FSM2 chain has run before attach, so no slice is registered for config, and REGISTER_CONFIG reads the current
    /// value at registration (`SliceRuntimeAdapter` `notifyInitial`). The count makes a reachable drop visible.
    private void configChanged(String key) {
        system.onPresent(fsm2 -> fsm2.nodeInterpreter()
                                     .deliver(new NodeFsmInput.ConfigChanged(key)))
              .onEmpty(() -> dropCounter(B5_PRE_ATTACH).increment());
    }

    /// B12: a node reported itself DRAINING. On a core, the cluster interpreter's `NodeDraining` (CI-10); on a worker a counted drop (a worker runs no cluster FSM).
    /// The membership FSM's acknowledgement is not part of this hook.
    public Consumer<NodeId> drainReport() {
        return worker
               ? droppedHook("B12.DrainReport")
               : recorded("B12.DrainReport", "fsm2:Fsm2System.onNodeDraining", this::nodeDraining);
    }

    private void nodeDraining(NodeId node) {
        system.onPresent(fsm2 -> fsm2.onNodeDraining(node));
    }

    /// B12: a core answered this node's ping (#4509). On a core, the cluster interpreter's `CoreAnswered` (CI-15d); on a worker a counted drop
    /// (a worker runs no cluster FSM). The pong's `incarnation` is the answering node's boot token.
    public Consumer<ClusterSyncPong> coreAnswer() {
        return worker
               ? droppedHook("B12.CoreAnswered")
               : recorded("B12.CoreAnswered", "fsm2:Fsm2System.onCoreAnswered", this::coreAnswered);
    }

    private void coreAnswered(ClusterSyncPong pong) {
        system.onPresent(fsm2 -> fsm2.onCoreAnswered(pong.sender(), pong.incarnation()));
    }

    /// B10: membership admitted a worker (the direct admission call and the `WorkerJoinDecision` route). On a core, the cluster
    /// interpreter's `WorkerJoin` (CI-7) with the admission membership attaches; on a worker a counted drop (a worker runs no cluster FSM).
    public Consumer<WorkerJoinDecision> workerJoin(String point) {
        return worker
               ? droppedHook(point)
               : recorded(point, "fsm2:MembershipInputs.onWorkerJoin", this::workerJoined);
    }

    private void workerJoined(WorkerJoinDecision decision) {
        system.onPresent(fsm2 -> fsm2.membership()
                                     .onWorkerJoin(decision));
    }

    /// B11: a worker's placement record was written. On a core, translated to the cluster interpreter's `WorkerJoin` (design 8.3);
    /// on a worker a counted drop.
    public Consumer<ValuePut<AetherKey.NodePlacementKey, AetherValue.NodePlacementValue>> placementRedrive() {
        return worker
               ? droppedHook("B11.PlacementRedrive")
               : recorded("B11.PlacementRedrive", "fsm2:MembershipInputs.onWorkerJoin", this::placementPut);
    }

    private void placementPut(ValuePut<AetherKey.NodePlacementKey, AetherValue.NodePlacementValue> put) {
        workerJoined(WorkerJoinDecision.workerJoinDecision(put.cause().key().nodeId(),
                                                           "worker",
                                                           HlcTimestamp.ZERO));
    }

    /// B9 (worker arm): a worker left. On a core, the cluster interpreter's `WorkerLeave` (CI-9); on a worker a counted drop.
    public Consumer<WorkerLeaveDecision> workerLeave() {
        return worker
               ? droppedHook("B9.cdm.WorkerLeave")
               : recorded("B9.cdm.WorkerLeave", "fsm2:MembershipInputs.onWorkerLeave", this::workerLeft);
    }

    private void workerLeft(WorkerLeaveDecision decision) {
        system.onPresent(fsm2 -> fsm2.membership()
                                     .onWorkerLeave(decision));
    }

    /// B14: the committed snapshot was restored (`onStateRestored`). On a core, the leader FSM's re-incarnation rule; on a worker a counted
    /// drop (the node FSM needs nothing, design 4.4).
    public Runnable stateRestored() {
        return worker
               ? droppedRunnable("B14.StateRestored")
               : recorded("B14.StateRestored", "fsm2:Fsm2System.onStateRestored", this::restored);
    }

    private void restored() {
        system.onPresent(Fsm2System::onStateRestored);
    }

    // -- 4a sources (F5b, phase-3 design 8.2 D-10) ------------------------------------------------------------------
    /// B22: a source read on demand: FSM2's observed rows.
    public <T> Supplier<T> source(String point, Supplier<T> fsm2) {
        return recorded(point, "fsm2:observed", fsm2);
    }

    /// B17 (Q8): whether the blueprint publish batch writes the apply record: on.
    public boolean applyRecords() {
        bindings.put("B17.ApplyRecord", "on");

        return true;
    }

    /// B18 (Q1b, 12 item 4b): what the CTM's confirmed reap retires. The node's directive and departure record, in one transaction.
    public TerminationRetirement reaperRetirement(TerminationRetirement retirement) {
        return recorded("B18.CtmReaperDirectiveDelete", "on", retirement);
    }

    /// B19 (C3, 12 item 4b): what the operator `--force` clear retires, retired like [#reaperRetirement].
    public TerminationRetirement forceClearRetirement(TerminationRetirement retirement) {
        return recorded("B19.ForceClearDirectiveDelete", "on", retirement);
    }

    /// B20: the engine marker guard's own triggers: the three keys it reads, and the leader edge.
    public List<MessageRouter.Entry<?>> guardEntries() {
        bindings.put("B20.EngineMarkerGuard", "guard");

        return List.of(MessageRouter.Entry.route(KVStoreNotification.ValuePut.class, this::guardPut),
                       MessageRouter.Entry.route(KVStoreNotification.ValueRemove.class, this::guardRemove),
                       MessageRouter.Entry.route(LeaderNotification.LeaderChange.class, _ -> guard.evaluate()));
    }

    @SuppressWarnings("rawtypes")
    private void guardPut(KVStoreNotification.ValuePut put) {
        if (readByGuard(put.cause().key())) {
            guard.evaluate();
        }
    }

    @SuppressWarnings("rawtypes")
    private void guardRemove(KVStoreNotification.ValueRemove remove) {
        if (readByGuard(remove.cause().key())) {
            guard.evaluate();
        }
    }

    private static boolean readByGuard(Object key) {
        return key instanceof AetherKey.DeploymentEngineKey || key instanceof AetherKey.ClusterIncarnationKey || key instanceof LeaderKey;
    }

    /// `B_engine` = 2 x the leader-election timeout `[guess, ruled to stay a guess; settled by E-14]`: the longest a node waits by rank before it
    /// proposes itself when the others fail (base + one rank step per other core + the retry delay), doubled.
    public static long engineMismatchWindowMs(AetherNodeConfig config) {
        var election = config.timeouts().election();
        var ranks = Math.max(0,
                             config.topology().coreNodes().size() - 1);

        return 2 * (election.baseDelay()
                            .millis() + ranks * election.perRankDelay()
                                                        .millis() + election.retryDelay()
                                                                            .millis());
    }

    // -- lifecycle -----------------------------------------------------------------------------------------------------
    /// Starts the FSM2 consumers and the seam cadence, and reads the marker once (a boot read).
    @Contract
    public void start() {
        guard.evaluate();
        system.onPresent(Fsm2System::start);
        nodeReady.onPresent(NodeReadySender::start);
        suspicionReports.onPresent(SuspicionReportSender::start);
        quorumTicks = quorumMonitor.map(DeploymentWiring::quorumTicking);
        log.info("Deployment wiring started");
    }

    /// The node is stopping: the FSM2 interpreters close (`Close` only, design 7). Idempotent.
    @Contract
    public void stop() {
        nodeReady.onPresent(NodeReadySender::stop);
        suspicionReports.onPresent(SuspicionReportSender::stop);
        quorumTicks.onPresent(ticks -> ticks.cancel(false));
        system.onPresent(Fsm2System::stop);
        log.info("Deployment wiring stopped");
    }

    /// #3754: ends the schema orchestrator's lifetime, from the node's component stops (after the quiesce and the FSM2 close). No engine
    /// marker gates the orchestrator, so none gates its stop. It ends renewal
    /// and releases nothing (a held lock lapses by TTL); it is NOT ended by [#deactivateCluster], because a lease outlives leader deactivation.
    /// Idempotent (the orchestrator's stop is), and called once.
    public Unit stopSchemaOrchestrator(SchemaOrchestratorService orchestrator) {
        return orchestrator.stop();
    }

    /// B13, the first half of the node's stop (design 7, 2a and 2b): the PASSIVE edge is routed, the FSM2 node interpreter drains (the `SUSPEND`s of the
    /// quorum loss run, within a bound), and only then the router is quiesced (design 7's order, W-16 (a): the quiesce never precedes the drain).
    ///
    /// #2688: `delivered` is taken right after PASSIVE is routed and resolves once the reactions that edge queued (the `LeaderChange` the FSM routes onto
    /// a react executor) have run; the quiesce, which would drop them, waits for it. The returned promise resolves after the quiesce.
    ///
    /// Threads, per step (#2806, #3002):
    /// - The quiesce is a pooled task started once `delivered` has resolved, so it runs on a pooled virtual thread in every ordering (`delivered`
    ///   resolved before this call or after it), never on the thread that resolved `delivered` and never on the caller.
    /// - The returned promise is resolved ONLY by a task on the async executor ([Promise#continueOn()]), after the quiesce. A continuation the caller
    ///   chains on it therefore runs on that executor's thread, or on the caller's own thread if the hop has already finished when it is attached,
    ///   and never on the thread that resolved `delivered`: that is the react executor whose reactions it waited for, or the shared timeout
    ///   scheduler when the caller bounded the wait, and the node's teardown chained here blocks (the final cursor commits are awaited, bounded).
    ///   Without the hop, the `flatMap` into the pooled quiesce resolved the returned promise inline on the thread that resolved `delivered`
    ///   whenever the quiesce finished before `flatMap` looked at it (#3002).
    public Promise<Unit> leaveQuorum(Runnable routePassive, Supplier<Promise<Unit>> delivered, Runnable quiesce) {
        return leftQuorum(routePassive, delivered, quiesce).continueOn();
    }

    /// Test seam (#3002): `hop` runs the task that resolves the returned promise ([Promise#continueOn(Executor)]); production uses the async
    /// executor. A test executor that finishes the task before `execute` returns forces the "already resolved when attached" ordering.
    Promise<Unit> leaveQuorum(Runnable routePassive,
                              Supplier<Promise<Unit>> delivered,
                              Runnable quiesce,
                              Executor hop) {
        return leftQuorum(routePassive, delivered, quiesce).continueOn(hop);
    }

    private Promise<Unit> leftQuorum(Runnable routePassive, Supplier<Promise<Unit>> delivered, Runnable quiesce) {
        routePassive.run();
        var reactionsRun = delivered.get();

        system.onPresent(Fsm2System::drainNode);

        return reactionsRun.flatMap(unit -> quiescedOnPool(quiesce));
    }

    private static Promise<Unit> quiescedOnPool(Runnable quiesce) {
        return promise(() -> quiesced(quiesce));
    }

    private static Result<Unit> quiesced(Runnable quiesce) {
        quiesce.run();

        return Result.unitResult();
    }

    /// The first step of the stop sequence (B13): the cluster interpreter deactivates and closes.
    public Promise<Unit> deactivateCluster() {
        return fsm2Deactivation();
    }

    private Promise<Unit> fsm2Deactivation() {
        system.onPresent(Fsm2System::deactivateCluster);

        return Promise.unitPromise();
    }

    // -- the record --------------------------------------------------------------------------------------------------
    /// The recorded bindings, sorted: one `<branch point> -> <target>` line each.
    public List<String> recorded() {
        return bindings.entrySet()
                       .stream()
                       .map(DeploymentWiring::row)
                       .toList();
    }

    private static String row(Map.Entry<String, String> binding) {
        return binding.getKey() + " -> " + binding.getValue();
    }
}
