// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.cluster;

import static org.assertj.core.api.Assertions.fail;
import static org.assertj.core.api.Assertions.assertThatCode;
import org.pragmatica.lang.utils.Time;
import org.awaitility.core.ConditionFactory;
import org.awaitility.Awaitility;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.LongSupplier;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.pragmatica.aether.deployment.DeploymentMap;
import org.pragmatica.aether.deployment.membership.fsm.WorkerJoinDecision;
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
import org.pragmatica.aether.slice.kvstore.AetherValue.ClusterConfigValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.ClusterPhase;
import org.pragmatica.aether.slice.kvstore.AetherValue.DrainLedger;
import org.pragmatica.aether.slice.kvstore.AetherValue.UnconfirmedTerminationValue;
import org.pragmatica.cluster.state.kvstore.KVCommand;
import org.pragmatica.cluster.state.kvstore.KVStoreNotification.ValueRemove;
import org.pragmatica.cluster.state.kvstore.LeaderValue;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.net.NodeInfo;
import org.pragmatica.consensus.topology.GenerationSnapshotSource;
import org.pragmatica.consensus.topology.MembershipDecision;
import org.pragmatica.consensus.topology.MembershipView;
import org.pragmatica.consensus.topology.TopologyConfig;
import org.pragmatica.consensus.topology.TopologyObserver;
import org.pragmatica.hlc.HlcTimestamp;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Contract;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.io.TimeSpan;
import org.pragmatica.lang.utils.Causes;
import org.pragmatica.messaging.MessageRouter;
import org.pragmatica.net.tcp.NodeAddress;
import org.pragmatica.testing.ControlledTime;
import org.pragmatica.testing.Pause;
import org.pragmatica.testlogging.LogCapture;

import org.apache.logging.log4j.Level;

import static org.pragmatica.consensus.NodeId.nodeId;
import static org.pragmatica.lang.io.TimeSpan.timeSpan;
import static org.assertj.core.api.Assertions.assertThat;


/// The harness for the tenure reds (#3413): a real `ClusterTopologyManagerRecord`, active, with the production order of events for a reap that
/// was ABANDONED while SWIM kept the node alive (`NodeRemoved`, then the liveness re-checks run out), and a hook that runs between the two
/// reads of `onSwimFaulty` (its guard and the capture of its epoch).
///
/// The hook is not a seam in production code. `onSwimFaulty` logs one line between its guard and its capture, so a [LogCapture] observer,
/// called on the logging thread, runs the hook at exactly that point and survives the migration to the tenure unchanged; if the line is ever
/// reworded the hook does not fire and [#faultyAcrossReactivation] fails on that, not on a count.
final class CtmTenureWorld implements AutoCloseable {
    static final NodeId SELF = nodeId("node-self").unwrap();
    static final NodeId PEER_D = nodeId("node-d").unwrap();
    static final NodeId PEER_E = nodeId("node-e").unwrap();
    static final NodeId PEER_F = nodeId("node-f").unwrap();
    static final NodeId PEER_G = nodeId("node-g").unwrap();

    private static final Set<NodeId> QUORUM = Set.of(nodeId("node-q1").unwrap(),
                                                     nodeId("node-q2").unwrap(),
                                                     nodeId("node-q3").unwrap());

    private static final String LOGGER_NAME = "org.pragmatica.aether.deployment.cluster.ClusterTopologyManager";
    private static final String REARMING_LINE = "re-arming the abandoned reap";
    private static final String ABANDONED_LINE = "ABANDONED";
    private static final String DEFERRED_LINE = "DEFERRED";
    private static final String REAPING_LINE = "drain grace expired for ";
    private static final String REAPING_ACT = "reaping container";
    /// The DEBUG line of `whileCurrent` (#4138) when a continuation of a node's reap reaches the fence under a tenure that was replaced: `DROP_LINE`, the node, `DROP_LINE_TAIL`.
    private static final String DROP_LINE = "continuation of the reap of ";
    private static final String DROP_LINE_TAIL = " dropped";
    /// The DEBUG drop lines of the fences an absence row waits on (#4170), each `<chain><subject> dropped`: the stale act of the chain met the fence
    /// and was dropped there. `reapDrainedNode`'s fence (chain A).
    private static final String DRAINED_DROP = "continuation of the drained reap of ";
    /// `terminateDeparted`'s fence (chains B1, B2, the surplus-trim F3 pair).
    private static final String DEPARTED_DROP = "continuation of the departed reap of ";
    /// `reapRetiredIn`'s fence (chains C1, C2).
    private static final String LISTING_DROP = "continuation of the reap listing of ";
    /// `confirmedReap`'s fence (the F3 pairs whose act is not refused).
    private static final String CONFIRMED_DROP = "confirmed reap of ";
    /// `retryRefusedReap`'s fence (the F3 pairs whose act is refused).
    private static final String REFUSED_DROP = "refused reap of ";
    /// `recheckDeferredReap`'s fence (the decision of `onSwimFaulty` across a reactivation).
    private static final String DEFERRED_DROP = "deferred reap of ";
    /// The line of the attempt comparison ([MarkRecords#continued]), which a step meets before its next tenure fence once the activation renewed the attempt.
    private static final String ENDED_DROP = "a step of the reap of ";
    /// The INFO line of the replay that found life in a node after its second read, before the terminate.
    private static final String ORPHAN_LIVE_LINE = "shows life after its second read";
    /// `reconcileWorkerTopologyIn`'s fence (chains D1-D3); its subject is the tenure, not a node.
    private static final String WORKER_DROP = "continuation of the worker reconcile of tenure ";
    /// The margin an effect that follows a hook IMMEDIATELY on the same thread is awaited for, while the next tenure's own timer is parked.
    private static final Duration PROBE = Duration.ofMillis(200);
    private static final TimeSpan POLL = timeSpan(100).millis();
    private static final String FORMATION_EXPIRED_LINE = "Formation cooldown expired";
    private static final String FORMATION_COMPLETE_LINE = "Cluster formation complete";
    /// Every text of the unconfirmed-termination operator event carries it (`raiseUnconfirmedEvent`).
    /// The source an activation's re-emitted provisioned-replacement warning carries (C-CTM4138-1.am2 (3)), so a reader counting lines can tell it from the first.
    private static final String RE_DERIVED_ORIGIN = "activation-rederive";
    /// The WARN a failed lookup of a dropped replacement logs right before it schedules the absence re-check.
    private static final String ABSENCE_RETRY_LINE = "asking again";
    private static final String UNCONFIRMED_EVENT = "may still be running at the provider and billing";

    private final AtomicReference<Set<NodeId>> swimAlive = new AtomicReference<>(Set.of());
    /// R4-1: a one-shot act run inside the raw-SWIM liveness call for its node ([#swimAliveOf]), the re-check's last call before its per-node act. Inert
    /// unless a row arms it.
    private final Map<NodeId, Runnable> atLivenessCheck = new ConcurrentHashMap<>();
    /// One-shot, per thread: runs when the last piece of the evidence of life (the replacements in flight) is read, after every other piece answered.
    private final ThreadLocal<Runnable> atEndOfLifeRead = ThreadLocal.withInitial(() -> () -> {});

    private final AtomicReference<Runnable> betweenGuardAndCapture = new AtomicReference<>(() -> {});

    private final HookedCell cell = HookedCell.hookedCell();
    /// The lifecycle calls that act on a node's instance (a listing for its reap, a termination), in order: what a tenure-fenced act leaves behind.
    private final Queue<NodeId> acts = new ConcurrentLinkedQueue<>();
    /// #4138: the listings, terminations, external releases and confirmed-reap retirements recorded per node, each a kind of act of its own.
    private final Queue<NodeId> listings = new ConcurrentLinkedQueue<>();
    private final Queue<NodeId> terminations = new ConcurrentLinkedQueue<>();
    private final Queue<NodeId> releases = new ConcurrentLinkedQueue<>();
    private final Queue<NodeId> retirements = new ConcurrentLinkedQueue<>();
    /// #4138 (am1/am2): the identity retirements of a FORCED clear, and the capacity returns after an operator's clear (`releaseAfterOperatorClear`), per node.
    private final Queue<NodeId> forcedRetirements = new ConcurrentLinkedQueue<>();
    private final Queue<NodeId> capacityReturns = new ConcurrentLinkedQueue<>();
    /// The next capacity return of an operator's clear fails once (am2 (5)): it is not recorded as a return, and the clear's answer carries the failure.
    private final AtomicBoolean capacityReturnFailsOnce = new AtomicBoolean();
    /// The next identity retirement of a FORCED clear fails once (A2-1, am2 (5)): it is not recorded as a retirement. Armed by one row only; inert otherwise.
    private final AtomicBoolean identityRetireFailsOnce = new AtomicBoolean();
    /// The lifecycle holds a reservation until its capacity was returned (A2-1): a retry of a clear that stopped later asks no second return. Armed by one row
    /// only; inert otherwise (the lifecycle then answers the interface default, true).
    private final AtomicBoolean reservationFollowsReturns = new AtomicBoolean();

    /// #4138: the answers the next listings of a node take, in order (a pending one keeps the listing in flight); an empty queue answers with no instance.
    private final Map<NodeId, Queue<Promise<List<InstanceInfo>>>> scriptedListings = new ConcurrentHashMap<>();

    /// #4138: the nodes the lifecycle double calls EXTERNAL, and the answer of the next release of each (absent: released at once).
    private final AtomicReference<Set<NodeId>> externalNodes = new AtomicReference<>(Set.of());
    private final Map<NodeId, Promise<Unit>> scriptedReleases = new ConcurrentHashMap<>();
    /// #4138: the answer of the next termination of a node (absent: terminated at once).
    private final Map<NodeId, Promise<Unit>> scriptedTerminations = new ConcurrentHashMap<>();
    /// #4138: the nodes the lifecycle double can name no source for (the interface default: the reap terminates by node id alone).
    private final AtomicReference<Set<NodeId>> sourcelessNodes = new AtomicReference<>(Set.of());
    private final AtomicReference<Set<NodeId>> coreCounted = new AtomicReference<>(Set.of());
    /// #4138 (rest of the manager): the KV commits the recording writer ([#recordingWriter]) saw, by key, and the answers of the next commits, in order
    /// (an unresolved one keeps its commit in flight; an empty queue accepts at once).
    private final Queue<AetherKey> commitKeys = new ConcurrentLinkedQueue<>();
    private final Queue<Promise<Unit>> pendingCommits = new ConcurrentLinkedQueue<>();
    /// #4138 R2 (inline fences): the answers the next `provisionNode` calls take (an unresolved one keeps the create in flight) and the calls so far; the answers
    /// the next WORKER listings take and the calls so far (both ahead of the world's other answers).
    private final Queue<Promise<InstanceInfo>> pendingProvisions = new ConcurrentLinkedQueue<>();
    private final AtomicInteger provisionCalls = new AtomicInteger();
    private final Queue<Promise<List<InstanceInfo>>> pendingWorkerListings = new ConcurrentLinkedQueue<>();
    private final AtomicInteger workerListingCalls = new AtomicInteger();

    /// Runs once, on the logging thread, when the lookup of a dropped replacement logs that it failed and will ask again: right before the absence re-check is scheduled.
    private final AtomicReference<Runnable> atAbsenceSchedule = new AtomicReference<>(() -> {});

    /// What the recording writer's commits left in the KV, by key, served to its reads.
    private final Map<AetherKey, AetherValue> committedValues = new ConcurrentHashMap<>();
    /// C-4186-F1: the store refuses a transaction whose mutation expects a value other than the one it holds, as the replicated store does, and keeps the
    /// refused mutations. Armed by the rows that serve their marks from this store; the others refuse a stale put-if-absent only ([#admitted]).
    private final AtomicBoolean compareAndSetStore = new AtomicBoolean();
    private final Queue<KVCommand.Mutation<?, ?>> refusedMutations = new ConcurrentLinkedQueue<>();
    /// The inventories the next worker listings answer with, in order; an empty queue answers with no instance.
    private final Queue<List<InstanceInfo>> workerInventories = new ConcurrentLinkedQueue<>();
    /// Whether the lifecycle double provisions (an instance of the node it was asked for) instead of refusing the operation.
    private final AtomicBoolean provisionable = new AtomicBoolean();
    /// The by-id provider reads (`instanceStatus`) recorded by instance id, and the answers scripted for the next read of an id (absent: unavailable).
    private final Queue<String> statusReads = new ConcurrentLinkedQueue<>();
    private final Map<String, Promise<InstanceInfo>> scriptedStatuses = new ConcurrentHashMap<>();

    private final AtomicReference<Option<ClusterConfigValue>> clusterConfig = new AtomicReference<>(Option.none());

    private final AtomicReference<NodeId> orphan = new AtomicReference<>();
    private final AtomicInteger orphanListingsLeft = new AtomicInteger();

    private final AtomicReference<Runnable> atSecondListing = new AtomicReference<>(() -> {});

    private final AtomicReference<Map<NodeId, UnconfirmedTerminationValue>> markLoan = new AtomicReference<>(Map.of());

    private final AtomicReference<Thread> chainThread = new AtomicReference<>();
    private final AtomicLong tenureAtArming = new AtomicLong();
    /// Reconciliation passes the worker topology reached the placement reconciler with ([#installWorkerPasses]); a pass is what acts on a tenure.
    private final AtomicInteger workerPasses = new AtomicInteger();
    /// The promises the next passes answer with, in order (an unresolved one keeps its pass in flight); an empty queue answers at once.
    private final Queue<Promise<Unit>> scriptedPasses = new ConcurrentLinkedQueue<>();

    private final AtomicReference<Option<MembershipView>> snapshotView = new AtomicReference<>(Option.none());

    /// Set when the replacement hook of an act has run to its end: what the refusal of a reap waits for, so it is never consumed by the hook.
    private final AtomicBoolean hookDone = new AtomicBoolean();
    /// The nodes whose next act is refused, once. Armed and consumed by node, each in ONE step: the retries of a control's reap of another node ask for a
    /// refusal too, and must not consume this one (#4170), at whatever point of the arming they ask (#4324: a flag and a node written apart let them).
    private final Set<NodeId> armedRefusals = ConcurrentHashMap.newKeySet();
    /// Runs once while the next refusal is being armed ([#armRefusal]): where another chain's attempt can ask for a refusal of its own (#4324).
    private final AtomicReference<Runnable> whileArmingRefusal = new AtomicReference<>(() -> {});
    /// Holds the timer of a replacement tenure still, so the verdict is read before it acts on its own behalf; released at [#close].
    private final AtomicBoolean timerReleased = new AtomicBoolean();
    /// The background re-check of the unconfirmed marks, held at its entry ([#parkTheRecheck]) until the row releases it; released at [#close] too.
    private static final String RECHECK_ENTRY = "recheckUnconfirmed";
    private final AtomicBoolean recheckParked = new AtomicBoolean();
    private final AtomicBoolean recheckReleased = new AtomicBoolean();
    /// A tick has begun to enter the hold, and how long the first one takes to (#4363: the gap in which another tenure's tick reaches the same entry).
    private final AtomicBoolean recheckEntering = new AtomicBoolean();
    private final AtomicLong holdEntryMillis = new AtomicLong();
    private final LogCapture capture;
    private final ClusterTopologyManagerRecord ctm;

    /// The controlled clock of the row, when it holds one. A row that parks a scheduler thread runs on real time: a parked thread is never quiet.
    private final Option<ControlledTime> heldTime;

    private CtmTenureWorld(Option<ControlledTime> heldTime) {
        this.heldTime = heldTime;
        capture = LogCapture.capture(LOGGER_NAME,
                                     Level.DEBUG,
                                     false,
                                     event -> fireHook(event.getLevel(),
                                                       event.getMessage().getFormattedMessage()));
        ctm = newCtm();
        ctm.setTerminationRetirements(this::recordRetirement, this::recordForcedRetirement);
    }

    static CtmTenureWorld ctmTenureWorld() {
        return new CtmTenureWorld(Option.none());
    }

    /// As [#ctmTenureWorld()] on `heldTime`, when present: every wait and pause of the world then moves that clock.
    static CtmTenureWorld ctmTenureWorld(Option<ControlledTime> heldTime) {
        return new CtmTenureWorld(heldTime);
    }

    private Wait await() {
        return new Wait("condition");
    }

    private Wait await(String alias) {
        return new Wait(alias);
    }

    private void pause(Duration span) {
        heldTime.onPresent(time -> time.advance(spanOf(span)))
                .onEmpty(() -> Pause.pause(span));
    }

    private static TimeSpan spanOf(Duration span) {
        return timeSpan(span.toNanos()).nanos();
    }

    ClusterTopologyManagerRecord ctm() {
        return ctm;
    }

    /// The production order of events up to a parked reap: activate, SWIM keeps `PEER_D` alive, `NodeRemoved` for it, and the re-checks run
    /// out (`ABANDONED`, parked in its mark record). Returns once that is logged.
    void armAbandonedReap() {
        swimAlive.set(Set.of(PEER_D));
        ctm.activate();
        ctm.onMembershipDecision(MembershipDecision.nodeRemoved(PEER_D, List.of(SELF)));
        await().atMost(Duration.ofSeconds(10)).until(() -> abandonedLines() == 1);
    }

    /// SWIM FAULTY for the parked node, with the tenure replaced (`deactivate`, `activate`) between `onSwimFaulty`'s guard and its capture.
    /// SWIM still shows `PEER_D` alive afterwards, so every pass of a reap chain that starts logs `DEFERRED` (or `ABANDONED` on the last one).
    /// Returns the number of passes logged after the hook: the chain of the NEW tenure runs 13 (the first pass and 12 re-checks); a decision
    /// that stayed in the old tenure finds its attempt renewed by the activation and runs none.
    long faultyAcrossReactivation() {
        var passesAtHook = new AtomicLong(-1);
        var tenureBefore = ctm.drainTenure();
        var tenureAfter = new AtomicLong();
        var dropsBefore = dropLines(ENDED_DROP, PEER_D);

        betweenGuardAndCapture.set(() -> replaceTenure(passesAtHook, tenureAfter));
        ctm.onSwimFaulty(PEER_D);
        awaitDrop(ENDED_DROP, PEER_D, dropsBefore);
        assertThat(passesAtHook.get()).as("the hook did not fire: the log line between the guard and the capture changed")
                  .isNotNegative();
        assertThat(tenureAfter.get()).as("the hook must have replaced the tenure")
                  .isPositive()
                  .isNotEqualTo(tenureBefore);

        return chainPasses() - passesAtHook.get();
    }

    /// `node` is removed while SWIM shows it alive, and the manager is deactivated, not activated again, while the first pass reads the evidence of life. The
    /// attempt is not renewed, so the tenure fence of the re-check is what stops the chain. Returns the passes logged from the deactivation on.
    long passesAfterDeactivationDuringTheDeferral(NodeId node) {
        var passesAtHook = new AtomicLong(-1);
        var dropsBefore = dropLines(DEFERRED_DROP, node);

        swimAlive.set(Set.of(node));
        atLivenessCheck.put(node, () -> deactivateCounting(passesAtHook));
        ctm.onMembershipDecision(MembershipDecision.nodeRemoved(node, List.of(SELF)));
        awaitDrop(DEFERRED_DROP, node, dropsBefore);
        assertThat(passesAtHook.get()).as("the evidence of life was not read").isNotNegative();

        return chainPasses() - passesAtHook.get();
    }

    @Contract
    private void deactivateCounting(AtomicLong passesAtHook) {
        passesAtHook.set(chainPasses());
        ctm.deactivate();
    }

    /// Activates the manager for the drain chains: a drain of an unremarkable node is neither refused nor held by a hierarchy write.
    void activateForDrains() {
        ctm.setRetirementRefusal(this::refusalOfTheReap);
        ctm.setHierarchyStateWriter(HierarchyStateWriter.unavailable());
        ctm.activate();
    }

    /// The control of the drain chains: `node` is drained with no tenure change, and the world returns once its grace expiry has reaped it
    /// (the line [#reapsOf] counts is logged). It proves the probe can answer a reap, so an absence asserted later is an absence of the act.
    void drainAndAwaitReap(NodeId node) {
        assertThat(ctm.drainNode(node, DrainReason.OPERATOR_COMMAND).await().isSuccess()).as("the drain was refused")
                  .isTrue();
        await().atMost(Duration.ofSeconds(10)).until(() -> reapsOf(node) == 1);
    }

    /// Chain A (G21): the tenure is replaced (`deactivate`, `activate`) right after the fence of the grace expiry read it
    /// (`reapOwned`'s `holds(entry.epoch())`) and before the act of the chain (`reapDrainedNode`). Returns the reaps of `node` logged after
    /// the act's own fence (`reapDrainedNode`'s `holds(e)`) has dropped it: 0 when the act stayed on the tenure the fence checked and found it gone.
    long reapsAfterReplacementAtTheFence(NodeId node) {
        var tenureBefore = ctm.drainTenure();
        var dropsBefore = dropLines(DRAINED_DROP, node);

        cell.arm(HookedCell.When.AFTER, this::reactivate, "reapOwned");
        assertThat(ctm.drainNode(node, DrainReason.OPERATOR_COMMAND).await().isSuccess()).as("the drain was refused")
                  .isTrue();
        await().atMost(Duration.ofSeconds(10)).until(cell::fired);
        awaitDrop(DRAINED_DROP, node, dropsBefore);
        assertThat(ctm.drainTenure()).as("the hook must have replaced the tenure")
                  .isPositive()
                  .isNotEqualTo(tenureBefore);

        return reapsOf(node);
    }

    /// Chain B1 (G21), the control: `node` is removed while SWIM shows it alive, the reap is DEFERRED, and SWIM clears before the re-check, which then
    /// acts on the node (a lifecycle call for it is recorded). Proves the probe can answer an act, so an absence asserted later is an absence of the act.
    void deferredReapRunsToTheAct(NodeId node) {
        swimAlive.set(Set.of(node));
        cell.arm(HookedCell.When.AFTER, this::swimCleared, "recheckDeferredReap");
        ctm.onMembershipDecision(MembershipDecision.nodeRemoved(node, List.of(SELF)));
        awaitActsOn(node);
    }

    /// Chain B1 (G21): the tenure is replaced right after the deferred re-check's fence (`recheckDeferredReap`'s `holds(epoch)`) and SWIM has cleared,
    /// so only the attempt comparison of `reapUnlessLive` stands before the act (`terminateDeparted`). Returns the lifecycle calls recorded for `node`: 0 when the act stayed on the
    /// tenure the fence checked and found gone.
    long actsAfterReplacementAtDeferredRecheck(NodeId node) {
        swimAlive.set(Set.of(node));

        return actsAfterReplacement(node,
                                    ENDED_DROP,
                                    this::swimClearedAndReactivated,
                                    () -> ctm.onMembershipDecision(MembershipDecision.nodeRemoved(node, List.of(SELF))),
                                    "recheckDeferredReap");
    }

    /// Chain C1 (G21), the control: `node` is removed with no evidence of life, the confirmed reap runs and lists the instance (a lifecycle call is
    /// recorded).
    void confirmedReapRunsToTheAct(NodeId node) {
        swimAlive.set(Set.of());
        ctm.onMembershipDecision(MembershipDecision.nodeRemoved(node, List.of(SELF)));
        awaitActsOn(node);
    }

    /// Chain C1 (G21): the tenure is replaced right after `confirmedReap`'s fence (`holds(epoch)`) and before the act (`reapOf`, which lists and
    /// terminates through `reapRetiredIn`). Returns the lifecycle calls recorded for `node`: 0 when the act stayed on the tenure the fence checked.
    long actsAfterReplacementAtConfirmedReap(NodeId node) {
        swimAlive.set(Set.of());

        return actsAfterReplacement(node,
                                    HookedCell.Scope.ARMING_THREAD,
                                    LISTING_DROP,
                                    this::reactivate,
                                    () -> ctm.onMembershipDecision(MembershipDecision.nodeRemoved(node, List.of(SELF))),
                                    "confirmedReap");
    }

    /// Chain C1 (G21) after a stale chain read the fence first (#4054): the control's reap of `rival` is not confirmed (the double lists nothing), so its
    /// retries keep reading `confirmedReap`'s fence on the scheduler thread for a few hundred milliseconds, and under load one of them can read it between the
    /// arming and the first read of the chain under test. That read is made on the thread of another chain, here a thread of its own, and runs to its end
    /// before the chain under test starts. Returns the lifecycle calls recorded for `node`: 0 when the act stayed on the tenure the fence checked.
    long actsAfterReplacementAtConfirmedReapAfterRivalRead(NodeId node, NodeId rival) {
        swimAlive.set(Set.of());

        return actsAfterReplacement(node,
                                    HookedCell.Scope.ARMING_THREAD,
                                    LISTING_DROP,
                                    this::reactivate,
                                    () -> rivalReadsFenceThenChainRuns(node, rival),
                                    "confirmedReap");
    }

    private void rivalReadsFenceThenChainRuns(NodeId node, NodeId rival) {
        Promise.<Unit> promise()
               .async(ended -> runRivalChain(rival, ended))
               .await(timeSpan(10).seconds())
               .onFailure(cause -> fail("the rival's chain did not run to its end: " + cause.message()));
        ctm.onMembershipDecision(MembershipDecision.nodeRemoved(node, List.of(SELF)));
        chainThread.set(Thread.currentThread());
    }

    @Contract
    private void runRivalChain(NodeId rival, Promise<Unit> ended) {
        ctm.onMembershipDecision(MembershipDecision.nodeRemoved(rival, List.of(SELF)));
        ended.succeed(Unit.unit());
    }

    /// Whether the hook of the last act ran on the thread that ran the chain under test, not on a thread of another chain.
    boolean hookRanOnTheChainUnderTest() {
        return cell.firedOn(chainThread.get());
    }

    /// Chain C2 (G21), the control: `node` carries an unconfirmed-termination mark, and the periodic re-check (`recheckUnconfirmed`) acts on it (a
    /// lifecycle call is recorded). The mark is withdrawn afterwards.
    void markedNodeIsRechecked(NodeId node) {
        ctm.setUnconfirmedMarks(() -> Map.of(node, mark()));
        awaitActsOn(node);
        ctm.setUnconfirmedMarks(Map::of);
    }

    /// Chain C2 (G21): the tenure is replaced right after the periodic re-check's fence (`recheckUnconfirmed`'s `holds(epoch)`) and before the act
    /// (`recheckMarked`, which reaps through `reapRetiredIn`). The mark is lent to the re-check that has passed its fence, until its act is dropped: the
    /// new tenure adopts and re-checks marks of its own and is not the subject, so it finds none. Returns the lifecycle calls recorded for `node`: 0 when the act
    /// stayed on the tenure the fence checked.
    long actsAfterReplacementAtMarkRecheck(NodeId node) {
        swimAlive.set(Set.of());
        ctm.setUnconfirmedMarks(Map::of);
        var recorded = actsAfterReplacement(node,
                                            LISTING_DROP,
                                            () -> reactivateLendingMark(node),
                                            () -> {},
                                            "recheckUnconfirmed");

        ctm.setUnconfirmedMarks(Map::of);

        return recorded;
    }

    /// Chain B2 (G21), the control: the activation replay reads the core inventory twice, `grace` apart, finds `node` unprotected at both, and its
    /// terminate acts on it (a lifecycle call is recorded).
    void orphanReplayRunsToTheAct(NodeId node) {
        lendOrphan(node,
                   () -> {});
        reactivate();
        awaitActsOn(node);
    }

    /// Chain B2 (G21): the tenure is replaced right after the guard of the replay's terminate (`terminateOrphans`' `replayMayAct(epoch)`), i.e. the
    /// third read of the activation's decision, armed when the second inventory read is issued. The act is `terminateOrphan`. The new tenure's own
    /// replay finds the inventory empty and is not the subject. Returns the lifecycle calls recorded for `node`: 0 when the act stayed on the tenure
    /// the guard checked and found gone.
    long actsAfterReplacementAtOrphanGuard(NodeId node) {
        var dropsBefore = dropLines(DEPARTED_DROP, node);

        lendOrphan(node, this::armReplacementAtTheGuard);
        reactivate();
        await().atMost(Duration.ofSeconds(10)).until(cell::fired);
        awaitDrop(DEPARTED_DROP, node, dropsBefore);
        assertThat(ctm.drainTenure()).as("the hook must have replaced the tenure")
                  .isPositive()
                  .isNotEqualTo(tenureAtArming.get());

        return actsOn(node);
    }

    /// The replay's second read finds `node` without life, and the node joins right after the last piece of that evidence was read, before the terminate asks
    /// its attempt (#4363). Returns the lifecycle calls recorded for `node` once the replay has stopped for it, or acted.
    long actsAfterAJoinBehindTheSecondOrphanRead(NodeId node) {
        var joined = new AtomicBoolean(false);

        lendOrphan(node, () -> joinBehindTheLifeRead(node, joined));
        reactivate();
        await("the replay stopped for the joined node, or acted on it").atMost(Duration.ofSeconds(10))
             .until(() -> linesContaining(ORPHAN_LIVE_LINE) > 0 || actsOn(node) > 0);
        assertThat(joined).as("the node must have joined behind the read").isTrue();

        return actsOn(node);
    }

    /// The replay finds `node` protected by SWIM life alone, and the node joins right after the last piece of that evidence was read, before the replay asks
    /// the attempt it parks under (#4363). The new incarnation then shows no life, and SWIM reports it FAULTY, 25 times over half a second. Returns the lifecycle
    /// calls recorded for `node`: a reap parked for the earlier incarnation would be re-armed by a FAULTY and act.
    long actsOfFaultyAfterAJoinBehindTheReplaysPark(NodeId node) {
        var joined = new AtomicBoolean(false);
        var edges = new AtomicLong();

        swimAlive.set(Set.of(node));
        lendOrphan(node, () -> {});
        joinBehindTheLifeRead(node, joined);
        reactivate();
        await().atMost(Duration.ofSeconds(10)).until(joined::get);
        swimAlive.set(Set.of());
        coreCounted.set(QUORUM);
        await().pollInterval(Duration.ofMillis(20))
             .atMost(Duration.ofSeconds(10))
             .until(() -> faultyActs(node) > 0 || edges.incrementAndGet() >= 25);

        return actsOn(node);
    }

    private long faultyActs(NodeId node) {
        ctm.onSwimFaulty(node);

        return actsOn(node);
    }

    /// The control of the row above: no join, so the reap the replay parked is re-armed by the FAULTY and acts.
    void replayParkedReapRunsToTheAct(NodeId node) {
        swimAlive.set(Set.of(node));
        lendOrphan(node, () -> {});
        reactivate();
        await().atMost(Duration.ofSeconds(10)).until(() -> linesContaining("parked, re-armed by the next SWIM FAULTY") > 0);
        swimAlive.set(Set.of());
        ctm.onSwimFaulty(node);
        awaitActsOn(node);
    }

    @Contract
    private void joinBehindTheLifeRead(NodeId node, AtomicBoolean joined) {
        atLivenessCheck.put(node, () -> atEndOfLifeRead.set(() -> join(node, joined)));
    }

    /// The production order of a join: the membership counts the node, then the decision reaches the manager.
    @Contract
    private void join(NodeId node, AtomicBoolean joined) {
        coreCounted.set(Stream.concat(QUORUM.stream(), Stream.of(node)).collect(Collectors.toSet()));
        ctm.onMembershipDecision(MembershipDecision.nodeJoined(node, List.of(SELF, node)));
        joined.set(true);
    }

    private Set<NodeId> noneInFlight() {
        var hook = atEndOfLifeRead.get();

        atEndOfLifeRead.remove();
        hook.run();

        return Set.of();
    }

    /// Chain D1 (G21), the control: with a placement reconciler installed, the periodic worker poll runs a pass (the reconciler is reached). Proves the
    /// probe can answer a pass, so an absence asserted later is an absence of the act. The poll is stopped afterwards (the tenure is re-activated).
    void workerPollRunsAPass() {
        installWorkerPasses();
        var before = workerPasses.get();

        ctm.startWorkerTopologyPolling(POLL);
        await().atMost(Duration.ofSeconds(10)).until(() -> workerPasses.get() > before);
        reactivate();
    }

    /// Chain D1 (G21): the tenure is replaced right after the poll's fence (`pollWorkerTopology`'s `holds(epoch)`) and before the act
    /// (`reconcileWorkerTopologyIn`). Returns the passes run AFTER the hook finished (the new tenure's own activation pass is behind it): 0 when
    /// the act stayed on the tenure the fence checked and found gone.
    long workerPassesAfterReplacementAtPoll() {
        var atHookEnd = new AtomicInteger(-1);
        var tenureAtHook = new AtomicLong();

        cell.arm(HookedCell.When.AFTER, () -> replaceTenureCountingPasses(tenureAtHook, atHookEnd), "pollWorkerTopology");
        ctm.startWorkerTopologyPolling(POLL);

        return passesAfterTheHook(tenureAtHook, atHookEnd);
    }

    /// Chain D2 (G21), the control: a trigger that arrives while a pass is in flight is recorded, and the completing pass replays it (the reconciler is
    /// reached a second time).
    void missedTriggerIsReplayed() {
        installWorkerPasses();
        var first = Promise.<Unit> promise();

        scriptedPasses.add(first);
        ctm.reconcileWorkerTopology();
        ctm.reconcileWorkerTopology();
        var before = workerPasses.get();

        first.succeed(Unit.unit());
        await().atMost(Duration.ofSeconds(10)).until(() -> workerPasses.get() > before);
    }

    /// Chain D2 (G21): the tenure is replaced right after the completing pass's fence (`completeWorkerReconcilePass`'s `holds(epoch)`), with the new
    /// tenure's own pass in flight and a trigger recorded for it, so the replay (`reconcileWorkerTopologyIn`) has something to replay. Returns the
    /// passes run AFTER the hook finished: 0 when the replay stayed on the tenure the fence checked and found gone.
    long workerPassesAfterReplacementAtPassCompletion() {
        var first = Promise.<Unit> promise();
        var atHookEnd = new AtomicInteger(-1);
        var tenureAtHook = new AtomicLong();

        scriptedPasses.add(first);
        ctm.reconcileWorkerTopology();
        scriptedPasses.add(Promise.promise());
        cell.arm(HookedCell.When.AFTER,
                 () -> replaceTenureCountingPasses(tenureAtHook, atHookEnd, ctm::reconcileWorkerTopology),
                 "completeWorkerReconcilePass");
        first.succeed(Unit.unit());

        return passesAfterTheHook(tenureAtHook, atHookEnd);
    }

    /// Chain D3 (G21), the control: an activation runs a worker pass (the reconciler is reached).
    void activationRunsAWorkerPass() {
        installWorkerPasses();
        ctm.deactivate();
        var before = workerPasses.get();

        ctm.activate();
        await().atMost(Duration.ofSeconds(10)).until(() -> workerPasses.get() > before);
    }

    /// Chain D3 (G21): the tenure is replaced between the write that began an activation and the first read of its tenure
    /// (`reconcileWorkerTopologyIn`'s fence). Returns the passes run AFTER the hook finished: 0 when the activation acted on the tenure it began
    /// and found it gone. (The polling it then starts reads the same tenure, and replaces the poll the new tenure scheduled with an equal one: no
    /// effect to count within a test, the interval being fixed at ten seconds.)
    long workerPassesAfterReplacementAtActivation() {
        var atHookEnd = new AtomicInteger(-1);
        var tenureAtHook = new AtomicLong();

        ctm.deactivate();
        cell.arm(HookedCell.When.BEFORE,
                 () -> replaceTenureCountingPasses(tenureAtHook, atHookEnd),
                 "reconcileWorkerTopology",
                 "reconcileWorkerTopologyIn");
        ctm.activate();

        return passesAfterTheHook(tenureAtHook, atHookEnd);
    }

    /// Chain E (G21), the control: an activation that finds the cluster below its desired size forms, and the formation timer acts (logs the end of
    /// the formation). Proves the probe can answer an act, so an absence asserted later is an absence of the act.
    void formationCompletesUndisturbed() {
        snapshotView.set(Option.some(viewOfDesiredSize(5)));
        ctm.deactivate();
        var before = formationLines();

        ctm.activate();
        await().atMost(Duration.ofSeconds(10)).until(() -> formationLines() > before);
    }

    /// Chain E (G21): the tenure is replaced right before the formation timer reads it (`checkFormationComplete`), with the new tenure still
    /// forming and ITS timer parked until the verdict is read. Returns the formation ends logged after the hook: 0 when the timer of the first
    /// activation did nothing in the tenure that replaced it.
    long formationActsAfterReplacementAtTimer() {
        var tenureAtHook = new AtomicLong();
        var hookEnded = new AtomicBoolean();

        ctm.deactivate();
        var baseline = formationLines();

        cell.arm(HookedCell.When.BEFORE,
                 () -> replaceTenureParkingItsTimer(tenureAtHook, hookEnded),
                 "checkFormationComplete");
        ctm.activate();
        await().atMost(Duration.ofSeconds(10)).until(hookEnded::get);
        await().pollDelay(PROBE).atMost(PROBE.plusSeconds(5)).until(() -> true);
        assertThat(ctm.drainTenure()).as("the hook must have replaced the tenure")
                  .isPositive()
                  .isNotEqualTo(tenureAtHook.get());

        return formationLines() - baseline;
    }

    /// The fences of the F3 pairs: a tenure read on the FIRST line of a method, and the act that method then performs on the epoch it read.
    enum Fence {
        /// `reapDrainedNode`: the acts are `terminateDrained` and, for a refused reap, `parkRefusedReap`.
        DRAINED_NODE("reapDrainedNode", CONFIRMED_DROP, REFUSED_DROP),
        /// `surplusTrimGraceExpired`: the act is `reapUnlessLive`.
        SURPLUS_TRIM("surplusTrimGraceExpired", DEPARTED_DROP, REFUSED_DROP),
        /// `terminateDeparted`: the acts are `terminateRetired` and, for a refused reap, `parkRefusedReap`. The chain asked its attempt before the fence, and the
        /// activation renews it, so both acts end at the attempt comparison, ahead of the tenure fences the two rows above reach.
        DEPARTED("terminateDeparted", ENDED_DROP, ENDED_DROP);
        private final String method;
        private final String drop;
        private final String refusedDrop;
        Fence(String method, String drop, String refusedDrop) {
            this.method = method;
            this.drop = drop;
            this.refusedDrop = refusedDrop;
        }

        /// The drop line of what stops the stale act next: `drop`, or `refusedDrop` for a refused act.
        private String drop(boolean refused) {
            return refused
                   ? refusedDrop
                   : drop;
        }
    }

    /// The control of an F3 pair: the hook of `fence` fires and replaces nothing, and the act that follows it reaches the node's instance (a lifecycle
    /// call is recorded; a refused reap is retried first). Proves the probe can answer the act, so an absence asserted later is an absence of the act.
    void reapRunsToTheAct(Fence fence, NodeId node, boolean refused) {
        armRefusal(node, refused);
        hookDone.set(false);
        cell.arm(HookedCell.When.AFTER, () -> hookDone.set(true), fence.method);
        triggerReap(fence, node);
        await().atMost(Duration.ofSeconds(10)).until(cell::fired);
        awaitActsOn(node);
        assertThat(armedRefusals).as("the refusal arm of the act was not reached").isEmpty();
    }

    /// An F3 pair (G21): the tenure is replaced right after the fence of `fence` and before its act. Returns the lifecycle calls recorded for `node`:
    /// 0 when the act used the epoch the fence checked, instead of reading the tenure again.
    long actsAfterReplacementAt(Fence fence, NodeId node, boolean refused) {
        armRefusal(node, refused);
        var recorded = actsAfterReplacement(node, fence.drop(refused), this::reactivate, () -> triggerReap(fence, node), fence.method);

        assertThat(armedRefusals).as("the refusal arm of the act was not reached").isEmpty();

        return recorded;
    }

    /// As [#actsAfterReplacementAt] for a refused act, with a reap attempt of `rival` asking for its own refusal while the refusal of `node` is being armed
    /// (#4324): the control's reap of `rival` is never confirmed (the double lists nothing), so its retries keep asking on the scheduler thread, and one of
    /// them can ask at that point. The refusal is for the act on `node` alone; an attempt of `rival` that took it would leave the act on `node` unrefused,
    /// so nothing would be parked and the drop line of the refused act could never come.
    long actsAfterReplacementAtWhileRivalAsks(Fence fence, NodeId node, NodeId rival) {
        var rivalAnswer = new AtomicReference<>("the rival never asked: refused");

        whileArmingRefusal.set(() -> rivalAnswer.set(answerOfTheReap(rival)));
        var recorded = actsAfterReplacementAt(fence, node, true);

        assertThat(rivalAnswer.get()).as("the attempt of the rival's reap must run and must not take the refusal of the act under test")
                  .doesNotContain("refused");

        return recorded;
    }

    private String answerOfTheReap(NodeId node) {
        return ctm.reapRetired(node, SourceName.DEFAULT, false)
                  .await(timeSpan(10).seconds())
                  .fold(Cause::message, _ -> "confirmed");
    }

    @Contract
    private void armRefusal(NodeId node, boolean refused) {
        if (refused) {
            armedRefusals.add(node);
        }

        whileArmingRefusal.getAndSet(() -> {}).run();
    }

    /// Chain F1 (#4138), the control: `node` is removed with no evidence of life, the confirmed reap lists a RUNNING instance of it and terminates it.
    /// Proves the probe can answer the act, so an absence asserted later is an absence of the act.
    void confirmedReapTerminates(NodeId node) {
        swimAlive.set(Set.of());
        scriptListing(node,
                      Promise.success(List.of(orphanInstance(node))));
        ctm.onMembershipDecision(MembershipDecision.nodeRemoved(node, List.of(SELF)));
        await().atMost(Duration.ofSeconds(10)).until(() -> countOf(terminations, node) > 0);
    }

    /// Chain F1 (#4138): the confirmed reap of `node` issues its first listing (`reapRetiredIn`'s `instancesForNode`) under tenure e, the tenure is
    /// replaced (`deactivate`, `activate`) while the listing is pending, and the listing then answers with a RUNNING instance. Returns the
    /// terminations recorded for `node`: 0 when the chain re-checked the tenure after the listing and stopped.
    long terminationsAfterReplacementDuringListing(NodeId node) {
        swimAlive.set(Set.of());
        var listing = scriptPendingListing(node);

        replaceTenureWhilePending(() -> ctm.onMembershipDecision(MembershipDecision.nodeRemoved(node, List.of(SELF))),
                                  () -> countOf(listings, node) >= 1);
        var dropsBefore = dropsOf(node);

        listing.succeed(List.of(orphanInstance(node)));
        awaitDropsOf(node, dropsBefore, 2);

        return countOf(terminations, node);
    }

    /// Chain F2 (#4138), the control: the confirmed reap lists a RUNNING instance, terminates it, lists again, finds it gone and confirms the reap (a
    /// confirmed-reap retirement is recorded).
    void confirmedReapRetires(NodeId node) {
        swimAlive.set(Set.of());
        scriptListing(node,
                      Promise.success(List.of(orphanInstance(node))));
        ctm.onMembershipDecision(MembershipDecision.nodeRemoved(node, List.of(SELF)));
        await().atMost(Duration.ofSeconds(10)).until(() -> countOf(retirements, node) > 0);
    }

    /// Chain F2 (#4138): the confirmed reap lists a RUNNING instance and terminates it under tenure e; the tenure is replaced while the listing after
    /// the terminate (`terminateThenConfirm`'s `instancesForNode`) is pending, and that listing then shows the instance gone. Returns the
    /// confirmed-reap retirements recorded for `node` (`reapConfirmed` from `confirmedByIncarnation` and from `reapOf`'s success handler): 0 when
    /// the chain re-checked the tenure after the listing and confirmed nothing under e+1.
    long retirementsAfterReplacementDuringRelisting(NodeId node) {
        swimAlive.set(Set.of());
        scriptListing(node,
                      Promise.success(List.of(orphanInstance(node))));
        var relisting = scriptPendingListing(node);

        replaceTenureWhilePending(() -> ctm.onMembershipDecision(MembershipDecision.nodeRemoved(node, List.of(SELF))),
                                  () -> countOf(terminations, node) >= 1 && countOf(listings, node) >= 2);
        var dropsBefore = dropsOf(node);

        relisting.succeed(List.of());
        awaitDropsOf(node, dropsBefore, 2);

        return countOf(retirements, node);
    }

    /// Chain F3 (#4138), the control: `node` is EXTERNAL and removed with no evidence of life; the reap releases its capacity and confirms the reap (a
    /// confirmed-reap retirement is recorded).
    void externalReapRetires(NodeId node) {
        swimAlive.set(Set.of());
        externalNodes.set(Set.of(node));
        ctm.onMembershipDecision(MembershipDecision.nodeRemoved(node, List.of(SELF)));
        await().atMost(Duration.ofSeconds(10)).until(() -> countOf(retirements, node) > 0);
    }

    /// Chain F3 (#4138): the reap of the EXTERNAL `node` issues its release (`reapRetiredIn`'s `releaseExternal`) under tenure e, the tenure is
    /// replaced while the release is pending, and the release then succeeds. Returns the confirmed-reap retirements recorded for `node`: 0 when the
    /// chain re-checked the tenure after the release and confirmed nothing under e+1.
    long retirementsAfterReplacementDuringRelease(NodeId node) {
        swimAlive.set(Set.of());
        externalNodes.set(Set.of(node));
        var release = Promise.<Unit> promise();

        scriptedReleases.put(node, release);
        replaceTenureWhilePending(() -> ctm.onMembershipDecision(MembershipDecision.nodeRemoved(node, List.of(SELF))),
                                  () -> countOf(releases, node) >= 1);
        var dropsBefore = dropsOf(node);

        release.succeed(Unit.unit());
        awaitDropsOf(node, dropsBefore, 2);

        return countOf(retirements, node);
    }

    /// Chain F4 (#4138), the control: every listing of `node` fails, the confirmed reap spends its bounded retries, and the last failure marks the
    /// termination unconfirmed (the operator event is logged).
    void reapSpendsItsRetriesAndMarks(NodeId node) {
        swimAlive.set(Set.of());
        scriptFailedListings(node, ClusterTopologyManagerRecord.FAILED_REAP_RETRIES + 1);
        ctm.onMembershipDecision(MembershipDecision.nodeRemoved(node, List.of(SELF)));
        await().atMost(Duration.ofSeconds(10)).until(() -> unconfirmedEventsOf(node) > 0);
    }

    /// Chain F4 (#4138): every listing of `node` but the last attempt's fails; the tenure is replaced while the LAST attempt's listing (the one whose
    /// failure spends the bound) is pending under tenure e, and that listing then fails. Returns the unconfirmed-termination events logged for
    /// `node`: 0 when `reapOf`'s failure handler (`reapUnconfirmed`) re-checked the tenure after the chain and marked nothing under e+1.
    long unconfirmedMarksAfterReplacementDuringLastAttempt(NodeId node) {
        swimAlive.set(Set.of());
        scriptFailedListings(node, ClusterTopologyManagerRecord.FAILED_REAP_RETRIES);
        var last = scriptPendingListing(node);

        replaceTenureWhilePending(() -> ctm.onMembershipDecision(MembershipDecision.nodeRemoved(node, List.of(SELF))),
                                  () -> countOf(listings, node) >= ClusterTopologyManagerRecord.FAILED_REAP_RETRIES + 1);
        var dropsBefore = dropsOf(node);

        last.fail(Causes.cause("test listing failure"));
        // The failure of the last attempt reaches `reapUnconfirmed`'s fence directly: that is the chain's only answer.
        awaitDropsOf(node, dropsBefore, 1);

        return unconfirmedEventsOf(node);
    }

    /// Chain F5 (#4138): the confirmed reap lists a RUNNING instance of `node` and issues its termination under tenure e; the tenure is replaced
    /// while the termination is pending, and the termination then succeeds. Returns the listings of `node` issued after the replacement
    /// (`terminateThenConfirm`'s listing after the terminate): 0 when the chain re-checked the tenure after the termination and asked the provider
    /// nothing under e+1, a read included.
    long listingsAfterReplacementDuringTermination(NodeId node) {
        swimAlive.set(Set.of());
        scriptListing(node,
                      Promise.success(List.of(orphanInstance(node))));
        var termination = Promise.<Unit> promise();

        scriptedTerminations.put(node, termination);
        replaceTenureWhilePending(() -> ctm.onMembershipDecision(MembershipDecision.nodeRemoved(node, List.of(SELF))),
                                  () -> countOf(terminations, node) >= 1);
        var before = countOf(listings, node);
        var dropsBefore = dropsOf(node);

        termination.succeed(Unit.unit());
        awaitDropsOf(node, dropsBefore, 2);

        return countOf(listings, node) - before;
    }

    /// Chain F7 (#4138), the control: the lifecycle names no source for `node`, so the reap terminates it by id alone (`reapOf`'s `terminateNode(nodeId)`
    /// branch) and confirms (a confirmed-reap retirement is recorded).
    void sourcelessReapRetires(NodeId node) {
        swimAlive.set(Set.of());
        sourcelessNodes.set(Set.of(node));
        scriptListing(node, Promise.success(List.of(orphanInstance(node))));
        ctm.onMembershipDecision(MembershipDecision.nodeRemoved(node, List.of(SELF)));
        await().atMost(Duration.ofSeconds(10)).until(() -> countOf(retirements, node) > 0);
    }

    /// Chain F7 (#4138): the sourceless reap of `node` issues its termination under tenure e, the tenure is replaced while it is pending, and it then
    /// succeeds. Returns the confirmed-reap retirements recorded for `node` (`reapOf`'s success answer, the only confirmation of this branch): 0 when
    /// the answer re-checked the tenure and confirmed nothing under e+1.
    long retirementsAfterReplacementDuringSourcelessTermination(NodeId node) {
        swimAlive.set(Set.of());
        sourcelessNodes.set(Set.of(node));
        var termination = Promise.<Unit> promise();

        scriptedTerminations.put(node, termination);
        scriptListing(node, Promise.success(List.of(orphanInstance(node))));
        replaceTenureWhilePending(() -> ctm.onMembershipDecision(MembershipDecision.nodeRemoved(node, List.of(SELF))),
                                  () -> countOf(terminations, node) >= 1);
        var dropsBefore = dropsOf(node);

        termination.succeed(Unit.unit());
        // The sourceless branch has no chain of steps: the success answer's fence in `reapOf` is its only one.
        awaitDropsOf(node, dropsBefore, 1);

        return countOf(retirements, node);
    }

    /// Chain F6 (#4138), the control: `node` carries a replicated mark that neither saw an instance nor listed none; the activation adopts it, the
    /// re-check lists no instance of it, and the operator warning of an absent instance is raised (an unconfirmed-termination event is logged).
    void adoptedMarkIsWarnedOnceAbsent(NodeId node) {
        swimAlive.set(Set.of());
        // #4363: the second warning follows a COMMITTED write that found the mark still standing.
        ctm.setHierarchyStateWriter(recordingWriter());
        ctm.setUnconfirmedMarks(() -> Map.of(node, unseenMark()));
        reactivate();
        await().atMost(Duration.ofSeconds(10)).until(() -> unconfirmedEventsOf(node) > 0);
        ctm.setUnconfirmedMarks(Map::of);
    }

    /// Chain F6 (#4138): the activation adopts the mark and its re-check lists `node` under tenure e (`recheckMarked`'s `reapRetiredIn`); the tenure
    /// is replaced while that listing is pending (the new tenure adopts the mark too and its own re-check lists no instance: its one warning), and
    /// the pending listing then shows no instance as well. Returns the unconfirmed-termination events logged for `node`: 1 when only the new tenure
    /// warned, 2 when the chain of e warned under e+1 as well (`operatorOnlyOnceAbsent`, the re-check's failure handler).
    long unconfirmedEventsAfterReplacementDuringMarkRecheck(NodeId node) {
        swimAlive.set(Set.of());
        // #4363: the second warning follows a COMMITTED write that found the mark still standing.
        ctm.setHierarchyStateWriter(recordingWriter());
        ctm.setUnconfirmedMarks(() -> Map.of(node, unseenMark()));
        var listing = scriptPendingListing(node);

        replaceTenureWhilePending(this::reactivate, () -> countOf(listings, node) >= 1);
        await().atMost(Duration.ofSeconds(10)).until(() -> unconfirmedEventsOf(node) >= 1);
        var dropsBefore = dropsOf(node);

        listing.succeed(List.of());
        awaitDropsOf(node, dropsBefore, 2);
        ctm.setUnconfirmedMarks(Map::of);

        return unconfirmedEventsOf(node);
    }

    /// Chain G1 (#4138), the control: the worker pass lists an instance of `node` and records its placement (the manager remembers it).
    void workerPlacementIsRecorded(NodeId node) {
        ctm.setHierarchyStateWriter(recordingWriter());
        ctm.activate();
        clusterConfig.set(Option.some(workerConfig()));
        workerInventories.add(List.of(orphanInstance(node)));
        ctm.reconcileWorkerTopology();
        await().atMost(Duration.ofSeconds(10)).until(() -> ctm.recordedPlacements()
                                                              .containsKey(node));
    }

    /// Chain G1 (#4138): the worker pass lists an instance of `node` under tenure e and commits its placement; the tenure is replaced while the commit
    /// is pending, and the commit then answers. Returns 1 when the manager remembered the placement (`recordedPlacements`, which the new activation had
    /// cleared), 0 when the continuation of the commit re-checked the tenure and stopped.
    long placementsRememberedAfterReplacementDuringCommit(NodeId node) {
        var commit = scriptPendingCommit();
        var key = new AetherKey.NodePlacementKey(node);

        workerInventories.add(List.of(orphanInstance(node)));

        return effectsAfterReplacement(ctm::reconcileWorkerTopology,
                                       () -> acceptedWritesOf(key) >= 1,
                                       () -> commit.succeed(Unit.unit()),
                                       dropLine("worker placement record of", WORKER_ENTRY),
                                       () -> ctm.recordedPlacements()
                                                .containsKey(node)
                                             ? 1
                                             : 0);
    }

    /// Chain G2 (#4138), the control: a placement provision of `node` writes its placement and the manager records the billable instance and the
    /// role intent.
    void placementProvisionIsRecorded(NodeId node) {
        provisionable.set(true);
        ctm.setHierarchyStateWriter(recordingWriter());
        ctm.activate();
        ctm.provisionPlacementNode(placementOperation(node));
        await().atMost(Duration.ofSeconds(10)).until(() -> provisionEffectsOf(node) > 0);
    }

    /// Chain G2 (#4138): a placement provision of `node` is created under tenure e and its placement write is pending; the tenure is replaced, and the
    /// write then answers. Returns the effects of the answer (the billable-instance warning for `node` and the role intent), 0 when the continuation
    /// of the write re-checked the tenure and stopped.
    long provisionEffectsAfterReplacementDuringWrite(NodeId node) {
        var write = scriptPendingCommit();
        var key = new AetherKey.NodePlacementKey(node);

        return effectsAfterReplacement(() -> ctm.provisionPlacementNode(placementOperation(node)),
                                       () -> acceptedWritesOf(key) >= 1,
                                       () -> write.succeed(Unit.unit()),
                                       dropLine("placement provision of", node),
                                       () -> provisionEffectsOf(node));
    }

    /// Chain G3 (#4138), the control: the lookup of a dropped replacement of `node` lists its instance and the reap goes on (the lookup's warning, and
    /// the reap's own, are logged for it).
    void droppedReplacementIsLookedUp(NodeId node) {
        swimAlive.set(Set.of(node));
        ctm.activate();
        scriptListing(node,
                      Promise.success(List.of(orphanInstance(node))));
        ctm.reapDroppedReplacement(node, "test", ClusterTopologyManager.DroppedInstance.LISTED);
        await().atMost(Duration.ofSeconds(10)).until(() -> lookupEffectsOf(node) >= 2);
    }

    /// Chain G3 (#4138): the lookup of a dropped replacement of `node` is issued under tenure e; the tenure is replaced while it is pending, and it then
    /// lists an instance. Returns the lines the answer's handler logged for the node (its warning and the reap's deferral), 0 when the answer re-checked
    /// the tenure and stopped.
    long lookupEffectsAfterReplacementDuringLookup(NodeId node) {
        swimAlive.set(Set.of(node));
        var listing = scriptPendingListing(node);

        return effectsAfterReplacement(() -> ctm.reapDroppedReplacement(node,
                                                                        "test",
                                                                        ClusterTopologyManager.DroppedInstance.LISTED),
                                       () -> countOf(listings, node) >= 1,
                                       () -> listing.succeed(List.of(orphanInstance(node))),
                                       dropLine("reap of", node),
                                       () -> lookupEffectsOf(node));
    }

    /// Chains G4-G6 (#4138), the control: the operator's clear of the mark on `node` reads the provider (labels, then the instance by id), deletes the mark
    /// and is audited (the CLEARED event).
    void operatorClearCompletes(NodeId node) {
        ctm.setHierarchyStateWriter(recordingWriter());
        ctm.activate();
        lendMark(node);
        clearOnTheLoan(node).await();
        assertThat(countOf(listings, node)).as("the clear read the labels").isPositive();
        assertThat(statusReads.stream().filter(attestedInstance(node)::equals).count()).as("the clear read the instance by id")
                  .isPositive();
        assertThat(acceptedWritesOf(new AetherKey.UnconfirmedTerminationKey(node))).as("the clear deleted the mark")
                  .isPositive();
        assertThat(clearedEventsOf(node)).as("the clear was audited").isPositive();
    }

    /// Chain G4 (#4138): the clear's read of the labels is issued under tenure e and pending; the tenure is replaced, and the read then answers. Returns the
    /// by-id reads of the attested instance that followed, 0 when the answer re-checked the tenure and stopped.
    long statusReadsAfterReplacementDuringLabelRead(NodeId node) {
        var labels = scriptPendingListing(node);

        lendMark(node);

        return effectsAfterReplacement(() -> clearOnTheLoan(node),
                                       () -> countOf(listings, node) >= 1,
                                       () -> labels.succeed(List.of()),
                                       dropLine("operator clear of", node),
                                       () -> statusReads.stream()
                                                        .filter(attestedInstance(node)::equals)
                                                        .count());
    }

    /// Chain G5 (#4138): the clear's read of the instance by id is pending under tenure e; the tenure is replaced, and the read then answers. Returns the
    /// commits that deleted the mark afterwards, 0 when the answer re-checked the tenure and stopped.
    long markDeletesAfterReplacementDuringStatusRead(NodeId node) {
        var status = Promise.<InstanceInfo> promise();
        var mark = new AetherKey.UnconfirmedTerminationKey(node);

        scriptedStatuses.put(attestedInstance(node), status);
        lendMark(node);

        return effectsAfterReplacement(() -> clearOnTheLoan(node),
                                       () -> statusReads.stream()
                                                        .anyMatch(attestedInstance(node)::equals),
                                       () -> status.fail(Causes.cause("test status read failure")),
                                       dropLine("operator clear of", node),
                                       () -> acceptedWritesOf(mark));
    }

    /// Chain G6 (#4138): the clear's delete of the mark is pending under tenure e; the tenure is replaced, and the delete then commits. Returns the CLEARED
    /// events logged for the node: 1 under W1 (the replaced tenure's one event after its own committed delete).
    long clearedEventsAfterReplacementDuringMarkDelete(NodeId node) {
        var delete = scriptPendingCommit();
        var mark = new AetherKey.UnconfirmedTerminationKey(node);

        lendMark(node);

        return effectsAfterReplacement(() -> clearOnTheLoan(node),
                                       () -> acceptedWritesOf(mark) >= 1,
                                       () -> delete.succeed(Unit.unit()),
                                       dropLine("operator clear of", node),
                                       () -> clearedEventsOf(node));
    }

    /// What an operator's FORCED clear leaves behind (#4138, am1/am2): the capacity returns and the identity retirements recorded for the node, the CLEARED
    /// events logged for it, and whether the manager still holds it as unconfirmed (the set its re-checks read). Equal across runs for equal outcomes.
    record ClearOutcome(long capacityReturns, long identityRetirements, long clearedEvents, boolean stillUnconfirmed) {
        static ClearOutcome clearOutcome(long capacityReturns,
                                         long identityRetirements,
                                         long clearedEvents,
                                         boolean stillUnconfirmed) {
            return new ClearOutcome(capacityReturns, identityRetirements, clearedEvents, stillUnconfirmed);
        }
    }

    /// Chain G6 (#4138, am1), the baseline: the node is held as unconfirmed with a mark, the provider shows no instance (the by-id read is a not-found, an
    /// answer), and the operator's forced clear runs with no tenure change. Returns what it left behind.
    ClearOutcome undisturbedForcedClear(NodeId node) {
        markedForAForcedClear(node);
        clearOnTheLoan(node).await();

        return clearOutcomeOf(node);
    }

    /// Chain G6 (#4138, am1): as the baseline, but the tenure is replaced while the delete of the mark is pending, the delete then commits, and e+1 is
    /// active. The mark is gone after that commit, so there is nothing for an operator to retry. Returns what the whole run left behind, read once the
    /// clear has answered.
    ClearOutcome forcedClearOutcomeAfterReplacementDuringMarkDelete(NodeId node) {
        var delete = scriptPendingCommit();
        var mark = new AetherKey.UnconfirmedTerminationKey(node);

        markedForAForcedClear(node);
        var answer = clearIssuedAndTenureReplaced(node, () -> acceptedWritesOf(mark) >= 1);

        delete.succeed(Unit.unit());
        awaitAnswered(answer);

        return clearOutcomeOf(node);
    }

    /// What an operator's forced clear answered (its failure, or a stand-in cause saying it succeeded) and left when its capacity return failed once while the
    /// background re-check was held, and then when the operator retried (am2 (5), am4 schedule 1).
    record FailedReturnThenRetry(Cause failedAnswer,
                                 long markDeletesAfterFailure,
                                 boolean unconfirmedAfterFailure,
                                 Result<Unit> retryAnswer,
                                 long capacityReturnsAfterRetry) {
        static FailedReturnThenRetry failedReturnThenRetry(Cause failedAnswer,
                                                           long markDeletesAfterFailure,
                                                           boolean unconfirmedAfterFailure,
                                                           Result<Unit> retryAnswer,
                                                           long capacityReturnsAfterRetry) {
            return new FailedReturnThenRetry(failedAnswer,
                                             markDeletesAfterFailure,
                                             unconfirmedAfterFailure,
                                             retryAnswer,
                                             capacityReturnsAfterRetry);
        }
    }

    /// A2-1 (#4186 round 3, am2 (5)): a FORCED clear whose capacity return succeeded and whose identity retirement failed once, then retried.
    record FailedRetireThenRetry(Cause failedAnswer,
                                 long markDeletesAfterFailure,
                                 boolean unconfirmedAfterFailure,
                                 long capacityReturnsAfterFailure,
                                 Result<Unit> retryAnswer,
                                 long capacityReturnsAfterRetry,
                                 long identityRetirementsAfterRetry) {
        static FailedRetireThenRetry failedRetireThenRetry(Cause failedAnswer,
                                                           long markDeletesAfterFailure,
                                                           boolean unconfirmedAfterFailure,
                                                           long capacityReturnsAfterFailure,
                                                           Result<Unit> retryAnswer,
                                                           long capacityReturnsAfterRetry,
                                                           long identityRetirementsAfterRetry) {
            return new FailedRetireThenRetry(failedAnswer,
                                             markDeletesAfterFailure,
                                             unconfirmedAfterFailure,
                                             capacityReturnsAfterFailure,
                                             retryAnswer,
                                             capacityReturnsAfterRetry,
                                             identityRetirementsAfterRetry);
        }
    }

    /// Chain G6, A2-1 (#4138, am2 (5)): as [#recheckHeldWhileAForcedClearFailsAndIsRetried], but the capacity return SUCCEEDS and the identity retirement of the
    /// forced clear fails once. The clear stops before the mark delete; the retry, after the fault clears, retires the identity and deletes the mark and asks no
    /// second capacity return (the lifecycle holds a reservation only until its capacity was returned).
    FailedRetireThenRetry recheckHeldWhileAForcedClearFailsItsIdentityRetireAndIsRetried(NodeId node) {
        var mark = new AetherKey.UnconfirmedTerminationKey(node);

        reservationFollowsReturns.set(true);
        markedForAForcedClearWithTheRecheckHeld(node);
        identityRetireFailsOnce.set(true);

        var failed = ctm.clearUnconfirmed(node, "operator", attestedInstance(node), true)
                        .await()
                        .fold(cause -> cause,
                              _ -> Causes.cause("the clear answered with success"));
        var deletes = acceptedWritesOf(mark);
        var unconfirmed = ctm.marks().read(node).marked();
        var returnsAfterFailure = countOf(capacityReturns, node);

        providerShowsNoInstance(node);

        var retried = ctm.clearUnconfirmed(node, "operator", attestedInstance(node), true).await();

        recheckReleased.set(true);

        return FailedRetireThenRetry.failedRetireThenRetry(failed,
                                                           deletes,
                                                           unconfirmed,
                                                           returnsAfterFailure,
                                                           retried,
                                                           countOf(capacityReturns, node),
                                                           countOf(forcedRetirements, node));
    }

    /// C-4186-R3.am1: what a committed delete of a mark key did to an entry the tenure ADOPTED (the control: it drops) and to one it RAISED itself, whose own mark
    /// write is still in flight (it stays).
    record CommittedMarkDelete(boolean adopted, boolean adoptedEntryDropped, boolean raisedEntryKept) {}

    CommittedMarkDelete committedMarkDeleteOfAnAdoptedAndOfARaisedEntry(NodeId adopted, NodeId raised) {
        ctm.setHierarchyStateWriter(recordingWriter());
        ctm.setUnconfirmedMarks(() -> Map.of(adopted, mark()));
        cell.hold(this::parkTheRecheck, RECHECK_ENTRY);
        // The rows' set-up has activated the manager already (`activateForDrains`): a new tenure is what adopts the committed mark, so the control below
        // reads a drop of a real adopted entry, not one that was never there.
        reactivate();
        await().atMost(Duration.ofSeconds(10)).until(recheckParked::get);
        var adoptedBefore = ctm.marks().read(adopted).adopted();

        scriptPendingCommit();
        reapGivenUp(raised);
        // The store removes a mark before it publishes the delete, and a delete delivered while the store holds a mark drops nothing (#4363).
        ctm.setUnconfirmedMarks(Map::of);
        ctm.onUnconfirmedMarkRemove(committedDeleteOf(adopted));
        ctm.onUnconfirmedMarkRemove(committedDeleteOf(raised));

        var outcome = new CommittedMarkDelete(adoptedBefore, !ctm.marks().read(adopted).marked(), ctm.marks().read(raised).marked());

        recheckReleased.set(true);

        return outcome;
    }

    /// C-4186-F1: what the re-check of a tenure did to a node it ADOPTED whose mark's delete has COMMITTED in the store while the delete's ValueRemove is not
    /// delivered (the manager's `onUnconfirmedMarkRemove` is never called), the provider's listing showing no instance.
    record UndeliveredMarkDelete(boolean adopted, boolean storeEmpty, long recheckTicks, long markCommits, long unconfirmedEvents) {}

    UndeliveredMarkDelete recheckAfterAnUndeliveredDeleteOfAnAdoptedMark(NodeId node) {
        return recheckAfterAnUndeliveredDelete(node, this::reactivate);
    }

    /// #4363: as above, with a re-check of an OLDER tenure still entering the hold when the adopting tenure schedules its own. Both must be held: a tick of the
    /// adopting tenure that passes the hold reads the mark before its delete, and its write and warning are then counted as acts after the delete.
    UndeliveredMarkDelete recheckAfterAnUndeliveredDeleteWhileAnOlderTickEntersTheHold(NodeId node) {
        holdEntryMillis.set(300);

        return recheckAfterAnUndeliveredDelete(node, this::reactivateWhileAnOlderTickEntersTheHold);
    }

    @Contract
    private void reactivateWhileAnOlderTickEntersTheHold() {
        reactivate();
        await("a re-check of the older tenure entered the hold").atMost(Duration.ofSeconds(10)).until(recheckEntering::get);
        reactivate();
    }

    private UndeliveredMarkDelete recheckAfterAnUndeliveredDelete(NodeId node, Runnable adoption) {
        var mark = new AetherKey.UnconfirmedTerminationKey(node);
        var deleted = new AtomicBoolean();
        var markReads = new AtomicLong();
        var tickEnds = new AtomicLong();
        var neverSeen = new UnconfirmedTerminationValue("listing failed", false, false);

        ctm.setHierarchyStateWriter(recordingWriter());
        // The drain-ledger read is the last act of a re-check tick (`e4AfterTick`): counting it tells the tick has run to its end.
        ctm.setDrainLedgerReader(() -> tickEnded(tickEnds));
        ctm.setUnconfirmedMarks(() -> markReads.incrementAndGet() > 0 && deleted.get()
                                      ? Map.of()
                                      : Map.of(node, neverSeen));
        cell.hold(this::parkTheRecheck, RECHECK_ENTRY);
        // The rows' set-up has activated the manager already (`activateForDrains`): a new tenure is what adopts the committed marks.
        adoption.run();
        await("the adoption's re-check parked").atMost(Duration.ofSeconds(10)).until(recheckParked::get);
        var adopted = ctm.marks().read(node).adopted();

        providerShowsNoInstance(node);
        deleted.set(true);
        var storeEmpty = ctm.persistedMarks().get().get().isEmpty();
        var readsBefore = markReads.get();
        var endsBefore = tickEnds.get();
        // A tick of the set-up tenure may have listed the node before the hold was set: only the listings after this point are the held ticks'.
        var listingsBefore = countOf(listings, node);

        recheckReleased.set(true);
        await("the re-check read the marks and ran to its last act").atMost(Duration.ofSeconds(10))
                                                                      .until(() -> markReads.get() > readsBefore && tickEnds.get() > endsBefore);
        // A listing the tick issued is answered at once; its effect (the event, the mark write) follows. No listing: nothing follows.
        await("a listing of the node, if any, has had its effect").atMost(Duration.ofSeconds(10))
                                                                  .until(() -> countOf(listings, node) == listingsBefore
                                                                               || unconfirmedEventsOf(node) > 0
                                                                               || acceptedWritesOf(mark) > 0);

        return new UndeliveredMarkDelete(adopted, storeEmpty, tickEnds.get() - endsBefore, acceptedWritesOf(mark), unconfirmedEventsOf(node));
    }

    /// #4363: what a re-check did to a node whose mark's delete commits at a forced point of the tenure's work, against a store that compares every mutation's
    /// expected value with what it holds.
    record DeleteRace(boolean unconfirmedAtTheDelete, boolean storeEmpty, long markCommits, long unconfirmedEvents, List<Option<?>> refusedExpected) {}

    /// #4363: the re-check read the ADOPTED mark and its provider listing is pending when the mark's delete commits; the ValueRemove is not delivered, and the
    /// listing then shows no instance. Returns once the rewrite of the mark has reached the store.
    DeleteRace recheckWhoseMarkIsDeletedDuringItsListing(NodeId node) {
        var mark = new AetherKey.UnconfirmedTerminationKey(node);

        serveTheMarkFromTheStore(node);
        ctm.setHierarchyStateWriter(recordingWriter());
        ctm.setUnconfirmedMarks(() -> storedMarkOf(node));
        var listing = scriptPendingListing(node);

        reactivate();
        await("the re-check issued its listing").atMost(Duration.ofSeconds(10)).until(() -> countOf(listings, node) >= 1);
        var unconfirmed = ctm.marks().read(node).marked();

        committedValues.remove(mark);
        listing.succeed(List.of());
        await("the rewrite of the mark reached the store").atMost(Duration.ofSeconds(10))
                                                          .until(() -> !refusedExpectedOf(mark).isEmpty() || acceptedWritesOf(mark) > 0);

        return deleteRaceOf(node, unconfirmed);
    }

    /// #4363: this manager raised the mark under an earlier tenure and is activated again; the mark's delete commits right after the FIRST read of the marks that
    /// the adoption makes, its ValueRemove is delivered after the adoption, and the re-check then runs, the provider's listing showing no instance.
    DeleteRace recheckAfterADeleteDuringTheAdoption(NodeId node) {
        var deleteOnRead = new AtomicBoolean();
        var tickEnds = new AtomicLong();

        serveTheMarkFromTheStore(node);
        ctm.deactivate();
        ctm.setHierarchyStateWriter(recordingWriter());
        ctm.setDrainLedgerReader(() -> tickEnded(tickEnds));
        ctm.setUnconfirmedMarks(() -> markReadThenDeleted(deleteOnRead, node));
        cell.hold(this::parkTheRecheck, RECHECK_ENTRY);
        ctm.marks().asked(node, ctm.tenure().current(), MarkRecord::raised);
        deleteOnRead.set(true);
        ctm.activate();
        var unconfirmed = !deleteOnRead.get();

        await("the adoption's re-check parked").atMost(Duration.ofSeconds(10)).until(recheckParked::get);
        ctm.onUnconfirmedMarkRemove(committedDeleteOf(node));
        var endsBefore = tickEnds.get();

        recheckReleased.set(true);
        await("the re-check ran to its last act").atMost(Duration.ofSeconds(10)).until(() -> tickEnds.get() > endsBefore);
        await("a listing of the node, if any, has had its effect").atMost(Duration.ofSeconds(10))
                                                                  .until(() -> countOf(listings, node) == 0 || acceptedWritesOf(new AetherKey.UnconfirmedTerminationKey(node)) > 0);

        return deleteRaceOf(node, unconfirmed);
    }

    /// #4363: what the operator-only warning of an adopted mark does while its writes are refused (no authority), and once the writer accepts again:
    /// `eventsAtTheAbsentWrite` is the count of warnings at the moment the store was asked to mark the node `absent`, the write after which no tenure warns.
    record RefusedRewrite(long eventsWhileRefused, long eventsAtTheAbsentWrite, long eventsAfter) {}

    RefusedRewrite rewriteRefusedOnceThenAccepted(NodeId node) {
        var mark = new AetherKey.UnconfirmedTerminationKey(node);
        var refusals = new AtomicLong();
        var eventsAtTheAbsentWrite = new AtomicLong(-1);

        serveTheMarkFromTheStore(node);
        ctm.setHierarchyStateWriter(HierarchyStateWriter.hierarchyStateWriter(() -> noAuthority(refusals),
                                                                              key -> Option.option(committedValues.get(key)),
                                                                              this::applyCommands));
        ctm.setUnconfirmedMarks(() -> storedMarkOf(node));
        reactivate();
        await("a rewrite was refused").atMost(Duration.ofSeconds(10)).until(() -> refusals.get() > 0);
        var whileRefused = unconfirmedEventsOf(node);

        ctm.setHierarchyStateWriter(HierarchyStateWriter.hierarchyStateWriter(() -> Option.some(new LeaderValue(SELF, 1)),
                                                                              key -> Option.option(committedValues.get(key)),
                                                                              commands -> appliedNotingTheAbsentWrite(commands, node, eventsAtTheAbsentWrite)));
        await("a later re-check marked the node absent").atMost(Duration.ofSeconds(10)).until(() -> markedAbsent(node) && unconfirmedEventsOf(node) > 0);

        return new RefusedRewrite(whileRefused, eventsAtTheAbsentWrite.get(), unconfirmedEventsOf(node));
    }

    private Promise<List<Object>> appliedNotingTheAbsentWrite(List<KVCommand<AetherKey>> commands, NodeId node, AtomicLong events) {
        if (commands.stream().anyMatch(CtmTenureWorld::writesAnAbsentMark)) {
            events.compareAndSet(-1, unconfirmedEventsOf(node));
        }

        return applyCommands(commands);
    }

    private static boolean writesAnAbsentMark(KVCommand<AetherKey> command) {
        return command instanceof KVCommand.LeaderTransaction<?, ?> transaction
               && transaction.mutations().stream()
                             .anyMatch(mutation -> mutation.replacement()
                                                           .map(value -> value instanceof UnconfirmedTerminationValue mark && mark.absent())
                                                           .or(false));
    }

    private boolean markedAbsent(NodeId node) {
        return Option.option(storedMarkOf(node).get(node)).map(UnconfirmedTerminationValue::absent).or(false);
    }

    /// #4363: what became of the warning when the leader that was about to raise it stopped.
    record StoppedBeforeTheWarning(long eventsAtTheStop, boolean absentAtTheStop, long eventsOfTheNextTenure, long eventsAfterTheLateAnswer) {}

    /// #4363: the re-check's first write, which confirms the mark still stands, has COMMITTED and its answer is in flight when the tenure ends: the warning is
    /// not raised yet. The next tenure adopts the mark from the store; the late answer then reaches the chain of the ended tenure.
    StoppedBeforeTheWarning leaderStoppedBetweenTheConfirmingWriteAndTheWarning(NodeId node) {
        var mark = new AetherKey.UnconfirmedTerminationKey(node);

        serveTheMarkFromTheStore(node);
        ctm.setHierarchyStateWriter(recordingWriter());
        ctm.setUnconfirmedMarks(() -> storedMarkOf(node));
        var answer = scriptPendingCommit();

        reactivate();
        await("the first write of the mark committed").atMost(Duration.ofSeconds(10)).until(() -> acceptedWritesOf(mark) == 1);
        var eventsAtTheStop = unconfirmedEventsOf(node);
        var absentAtTheStop = markedAbsent(node);

        reactivate();
        await("the next tenure marked the node absent").atMost(Duration.ofSeconds(10)).until(() -> markedAbsent(node));
        var eventsOfTheNext = unconfirmedEventsOf(node);

        var dropText = dropLine("reap of", node);
        var dropsBefore = dropsOfLine(dropText);

        answer.succeed(Unit.unit());
        await("the late answer was dropped, or warned").atMost(Duration.ofSeconds(10))
                                                       .until(() -> dropsOfLine(dropText) > dropsBefore || unconfirmedEventsOf(node) > eventsOfTheNext);

        return new StoppedBeforeTheWarning(eventsAtTheStop, absentAtTheStop, eventsOfTheNext, unconfirmedEventsOf(node));
    }

    private long operatorOnlyWarningsOf(NodeId node) {
        return infoMessages().stream()
                           .filter(message -> message.contains(node.id()) && message.contains("the cluster will not re-check"))
                           .count();
    }

    /// The last retry of the node's reap failed: what the reap chain does then.
    private void reapGivenUp(NodeId node) {
        var epoch = ctm.tenure().current();

        ctm.attemptFailed(node, epoch, ctm.gate().decide(node, Option.none()), ctm.marks().asked(node, epoch, held -> held).attempt(), 0, Causes.cause("listing failed"));
    }

    /// #4363: an entry this tenure RAISED whose mark was never stored, while the store refuses every write (no authority): the writes refused and the
    /// operator-only warnings, once the re-check's own write was refused too and two more re-check intervals have passed.
    record RaisedWhileRefused(long refusedWrites, long operatorOnly) {}

    RaisedWhileRefused raisedWithoutAMarkWhileWritesAreRefused(NodeId node) {
        var refusals = new AtomicLong();

        swimAlive.set(Set.of());
        compareAndSetStore.set(true);
        ctm.setHierarchyStateWriter(HierarchyStateWriter.hierarchyStateWriter(() -> noAuthority(refusals),
                                                                              key -> Option.option(committedValues.get(key)),
                                                                              this::applyCommands));
        ctm.setUnconfirmedMarks(() -> storedMarkOf(node));
        reactivate();
        reapGivenUp(node);
        await("the re-check's write was refused").atMost(Duration.ofSeconds(10)).until(() -> refusals.get() >= 2);
        pause(Duration.ofMillis(1600));

        return new RaisedWhileRefused(refusals.get(), operatorOnlyWarningsOf(node));
    }

    /// #4363: an entry this tenure RAISED, whose mark committed, and which the operator cleared before any listing succeeded: what a re-check did that ran
    /// between the committed delete and the end of the clear. `raisedNotAdopted` is the precondition, read at the committed delete.
    record RaisedThenCleared(boolean raisedNotAdopted, long writesAfterTheDelete, boolean markInTheStore, long operatorOnly) {}

    /// `lateAnswer`: the answer of a write the re-check makes, if any, arrives only after the clear has ended.
    RaisedThenCleared raisedAndClearedWhileARecheckRuns(NodeId node, boolean lateAnswer) {
        var mark = new AetherKey.UnconfirmedTerminationKey(node);
        var tickEnds = new AtomicLong();

        serveTheStoreWithoutAMark(node);
        ctm.setDrainLedgerReader(() -> tickEnded(tickEnds));
        cell.hold(this::parkTheRecheck, RECHECK_ENTRY);
        reactivate();
        await("the re-check parked").atMost(Duration.ofSeconds(10)).until(recheckParked::get);
        reapGivenUp(node);
        providerShowsNoInstance(node);
        var delete = scriptPendingCommit();
        var write = lateAnswer ? scriptPendingCommit() : Promise.<Unit> promise();
        var clear = ctm.clearUnconfirmed(node, "operator", attestedInstance(node), true);

        await("the delete committed").atMost(Duration.ofSeconds(10)).until(() -> acceptedWritesOf(mark) >= 2);
        // The clear has no answer yet, so the record is not `marked`, but its warning is still open.
        var raisedNotAdopted = storedMarkOf(node).isEmpty() && ctm.marks().read(node).warningOpen() && !ctm.marks().read(node).adopted();
        var endsBefore = tickEnds.get();

        recheckReleased.set(true);
        await("two re-checks ran inside the clear").atMost(Duration.ofSeconds(10)).until(() -> tickEnds.get() >= endsBefore + 2);
        pause(Duration.ofMillis(300));
        delete.succeed(Unit.unit());
        awaitAnswered(clear);
        write.succeed(Unit.unit());
        pause(Duration.ofMillis(1000));

        return new RaisedThenCleared(raisedNotAdopted, acceptedWritesOf(mark) - 2, !storedMarkOf(node).isEmpty(), operatorOnlyWarningsOf(node));
    }

    /// #4363: the re-check read no mark, because the raise's write was still in flight, and its listing is pending; the write then commits and is answered. With
    /// `cleared`, the mark's delete commits too before the listing shows no instance; without it the mark stands.
    RaisedThenCleared raiseCommittedDuringTheRechecksListing(NodeId node, boolean cleared) {
        var mark = new AetherKey.UnconfirmedTerminationKey(node);
        var applied = new AtomicBoolean();
        var listing = scriptPendingListing(node);

        serveTheStoreWithoutAMark(node);
        ctm.setUnconfirmedMarks(() -> applied.get() ? storedMarkOf(node) : Map.of());
        reactivate();
        var write = scriptPendingCommit();

        reapGivenUp(node);
        await("the re-check issued its listing").atMost(Duration.ofSeconds(10)).until(() -> countOf(listings, node) >= 1);
        applied.set(true);
        write.succeed(Unit.unit());
        await("the raise's write was answered").atMost(Duration.ofSeconds(10)).until(() -> ctm.marks().read(node).stored());
        var raisedNotAdopted = ctm.marks().read(node).marked() && !ctm.marks().read(node).adopted();

        if (cleared) {
            committedValues.remove(mark);
        }

        listing.succeed(List.of());
        pause(Duration.ofMillis(2500));

        return new RaisedThenCleared(raisedNotAdopted, acceptedWritesOf(mark) - 1, !storedMarkOf(node).isEmpty(), operatorOnlyWarningsOf(node));
    }

    /// #4363: the answer of the FIRST incarnation's mark write arrives after the node rejoined and was raised again, and the second raise's write was refused, so
    /// the second entry has no mark in the store. Returns the operator-only warnings of the second entry.
    record LateAnswerOfAnEarlierIncarnation(boolean markInTheStoreAtTheAnswer, long operatorOnly) {}

    LateAnswerOfAnEarlierIncarnation answerOfAnEarlierIncarnationsWrite(NodeId node) {
        var refusals = new AtomicLong();

        serveTheStoreWithoutAMark(node);
        cell.hold(this::parkTheRecheck, RECHECK_ENTRY);
        reactivate();
        await("the re-check parked").atMost(Duration.ofSeconds(10)).until(recheckParked::get);
        var firstAnswer = scriptPendingCommit();

        reapGivenUp(node);
        ctm.onMembershipDecision(MembershipDecision.nodeJoined(node, List.of(SELF, node)));
        await("the rejoin removed the mark").atMost(Duration.ofSeconds(10)).until(() -> storedMarkOf(node).isEmpty());
        ctm.setHierarchyStateWriter(HierarchyStateWriter.hierarchyStateWriter(() -> noAuthority(refusals),
                                                                              key -> Option.option(committedValues.get(key)),
                                                                              this::applyCommands));
        reapGivenUp(node);
        await("the second raise's write was refused").atMost(Duration.ofSeconds(10)).until(() -> refusals.get() > 0);
        var markAtTheAnswer = !storedMarkOf(node).isEmpty();

        firstAnswer.succeed(Unit.unit());
        pause(Duration.ofMillis(300));
        recheckReleased.set(true);
        pause(Duration.ofMillis(2500));

        return new LateAnswerOfAnEarlierIncarnation(markAtTheAnswer, operatorOnlyWarningsOf(node));
    }

    /// #4363: what became of an entry raised while the store refused its write, once an answer or a mark of an EARLIER entry of the node could have made it read
    /// as stored: the writes refused, the operator-only warnings and the confirmations.
    record RaisedRefusedAfterAnEarlierMark(boolean markInTheStore, long refusedWrites, long operatorOnly, long confirmed) {}

    /// #4363 (F6): tenure 1 raises, and its mark commits with the answer pending; another leader clears the mark; tenure 2 finds none, raises again and is refused;
    /// only then does the answer of tenure 1's write arrive.
    RaisedRefusedAfterAnEarlierMark answerOfAnEarlierTenuresWrite(NodeId node) {
        serveTheStoreWithoutAMark(node);
        reactivate();
        var firstAnswer = scriptPendingCommit();

        reapGivenUp(node);
        await("the first tenure's mark committed").atMost(Duration.ofSeconds(10)).until(() -> !storedMarkOf(node).isEmpty());
        endTheTenureWithItsRecheckHeld();
        committedValues.remove(new AetherKey.UnconfirmedTerminationKey(node));
        recheckParked.set(false);
        parkTheNextRecheck();

        return raisedRefusedThen(node, () -> firstAnswer.succeed(Unit.unit()));
    }

    /// #4363 (F7): the first entry's mark is known stored, the node rejoins, and the entry raised since is refused by the store.
    RaisedRefusedAfterAnEarlierMark storedThenRejoinedThenRaisedRefused(NodeId node) {
        serveTheStoreWithoutAMark(node);
        parkTheNextRecheck();
        reapGivenUp(node);
        await("the first mark was stored").atMost(Duration.ofSeconds(10)).until(() -> ctm.marks().read(node).stored());
        ctm.onMembershipDecision(MembershipDecision.nodeJoined(node, List.of(SELF, node)));
        await("the rejoin removed the mark").atMost(Duration.ofSeconds(10)).until(() -> storedMarkOf(node).isEmpty());

        return raisedRefusedThen(node, () -> {});
    }

    /// #4363: the first entry's mark commits with the answer pending, the operator clears it, the entry raised since is refused by the store, and only then does the
    /// answer of the first write arrive.
    RaisedRefusedAfterAnEarlierMark clearedAndRaisedAgain(NodeId node) {
        serveTheStoreWithoutAMark(node);
        parkTheNextRecheck();
        providerShowsNoInstance(node);
        var firstAnswer = scriptPendingCommit();

        reapGivenUp(node);
        await("the first mark committed").atMost(Duration.ofSeconds(10)).until(() -> !storedMarkOf(node).isEmpty());
        awaitAnswered(ctm.clearUnconfirmed(node, "operator", attestedInstance(node), true));

        return raisedRefusedThen(node, () -> firstAnswer.succeed(Unit.unit()));
    }

    /// Ends the tenure while its re-check is held before it reads the tenure, so that no re-check of it writes afterwards: released later, it finds the tenure
    /// gone. Its mark is not known stored yet, so a re-check that still ran would write back a mark removed meanwhile.
    @Contract
    private void endTheTenureWithItsRecheckHeld() {
        cell.hold(this::parkTheRecheck, RECHECK_ENTRY);
        await("a re-check of the ending tenure parked").atMost(Duration.ofSeconds(10)).until(recheckParked::get);
        ctm.deactivate();
    }

    /// Begins a tenure whose first re-check waits until the test releases it.
    @Contract
    private void parkTheNextRecheck() {
        cell.hold(this::parkTheRecheck, RECHECK_ENTRY);
        reactivate();
        await("the re-check parked").atMost(Duration.ofSeconds(10)).until(recheckParked::get);
    }

    /// Raises the node while the store refuses every write, runs `lateAnswer`, and lets the re-checks run. What is counted begins at this raise: an earlier
    /// tenure's own re-check may have warned about the entry it raised.
    private RaisedRefusedAfterAnEarlierMark raisedRefusedThen(NodeId node, Runnable lateAnswer) {
        var refusals = new AtomicLong();
        var warnedBefore = operatorOnlyWarningsOf(node);
        var confirmedBefore = confirmationsOf(node);

        ctm.setHierarchyStateWriter(HierarchyStateWriter.hierarchyStateWriter(() -> noAuthority(refusals),
                                                                              key -> Option.option(committedValues.get(key)),
                                                                              this::applyCommands));
        reapGivenUp(node);
        pause(Duration.ofMillis(300));
        var markInTheStore = !storedMarkOf(node).isEmpty();
        var refusedWrites = refusals.get();

        lateAnswer.run();
        pause(Duration.ofMillis(300));
        recheckReleased.set(true);
        pause(Duration.ofMillis(2500));

        return new RaisedRefusedAfterAnEarlierMark(markInTheStore,
                                                   refusedWrites,
                                                   operatorOnlyWarningsOf(node) - warnedBefore,
                                                   confirmationsOf(node) - confirmedBefore);
    }

    private long confirmationsOf(NodeId node) {
        return infoMessages().stream()
                           .filter(message -> message.contains(node.id()) && message.contains("is now confirmed"))
                           .count();
    }

    /// #4363: the rejoin deletes the mark of the first raise, the node is raised again and its second mark is STORED, and only then is the delete of the FIRST
    /// mark delivered. `secondStored` is the precondition, read before the delivery.
    record OldDeleteDeliveredLate(boolean secondStored, boolean entryKept, boolean markInTheStore, long operatorOnly) {}

    OldDeleteDeliveredLate oldDeleteDeliveredAfterTheNodeWasRaisedAgain(NodeId node) {
        serveTheStoreWithoutAMark(node);
        cell.hold(this::parkTheRecheck, RECHECK_ENTRY);
        reactivate();
        await("the re-check parked").atMost(Duration.ofSeconds(10)).until(recheckParked::get);
        reapGivenUp(node);
        await("the first mark was stored").atMost(Duration.ofSeconds(10)).until(() -> ctm.marks().read(node).stored());
        ctm.onMembershipDecision(MembershipDecision.nodeJoined(node, List.of(SELF, node)));
        await("the rejoin deleted the first mark").atMost(Duration.ofSeconds(10)).until(() -> storedMarkOf(node).isEmpty());
        reapGivenUp(node);
        await("the second mark was stored").atMost(Duration.ofSeconds(10)).until(() -> ctm.marks().read(node).stored());
        var secondStored = !storedMarkOf(node).isEmpty() && !ctm.marks().read(node).adopted();

        ctm.onUnconfirmedMarkRemove(committedDeleteOf(node));
        var entryKept = ctm.marks().read(node).marked();

        recheckReleased.set(true);
        pause(Duration.ofMillis(2500));

        return new OldDeleteDeliveredLate(secondStored, entryKept, !storedMarkOf(node).isEmpty(), operatorOnlyWarningsOf(node));
    }

    /// #4363: the delete of a clear COMMITTED and its answer was lost, so the clear failed and its entry is still in memory. What is reported between that failure
    /// and the operator's retry (`reportedMarked`, `operatorOnly`), what the re-checks of that time asked of the provider (`providerCalls`), and what the retry and one clear more answer.
    record ClearedWithALostAnswer(boolean entryLingers,
                                  boolean reportedMarked,
                                  long writesAfterTheDelete,
                                  long operatorOnly,
                                  long providerCalls,
                                  Result<Unit> retry,
                                  boolean entryAfterTheRetry,
                                  long clearedEvents,
                                  Result<Unit> afterTheRetry) {}

    ClearedWithALostAnswer clearedWithALostAnswer(NodeId node) {
        var mark = new AetherKey.UnconfirmedTerminationKey(node);

        serveTheStoreWithoutAMark(node);
        cell.hold(this::parkTheRecheck, RECHECK_ENTRY);
        reactivate();
        await("the re-check parked").atMost(Duration.ofSeconds(10)).until(recheckParked::get);
        reapGivenUp(node);
        await("the raise's write was answered").atMost(Duration.ofSeconds(10)).until(() -> ctm.marks().read(node).stored());
        providerShowsNoInstance(node);
        var delete = scriptPendingCommit();
        var clear = ctm.clearUnconfirmed(node, "operator", attestedInstance(node), true);

        await("the delete committed").atMost(Duration.ofSeconds(10)).until(() -> acceptedWritesOf(mark) >= 2);
        delete.fail(Causes.cause("the answer was lost"));
        assertThat(clear.await().isFailure()).as("precondition: the clear whose answer was lost failed").isTrue();
        var entryLingers = storedMarkOf(node).isEmpty() && ctm.marks().read(node).marked();
        var reportedMarked = ctm.unconfirmedMarks().containsKey(node);
        var callsBefore = countOf(listings, node) + countOf(terminations, node);

        recheckReleased.set(true);
        pause(Duration.ofMillis(2500));
        var writesAfterTheDelete = acceptedWritesOf(mark) - 2;
        var operatorOnly = operatorOnlyWarningsOf(node);
        var providerCalls = countOf(listings, node) + countOf(terminations, node) - callsBefore;
        var retry = ctm.clearUnconfirmed(node, "operator", attestedInstance(node), true).await();
        var entryAfterTheRetry = ctm.marks().read(node).marked();

        return new ClearedWithALostAnswer(entryLingers,
                                          reportedMarked,
                                          writesAfterTheDelete,
                                          operatorOnly,
                                          providerCalls,
                                          retry,
                                          entryAfterTheRetry,
                                          clearedEventsOf(node),
                                          ctm.clearUnconfirmed(node, "operator", attestedInstance(node), true).await());
    }

    /// #4363: the mark's delete commits after the re-check's confirming write committed and before its answer, so before the warning. With `delivered`, the
    /// ValueRemove has reached this manager by then.
    DeleteRace markDeletedBetweenTheConfirmingWriteAndTheWarning(NodeId node, boolean delivered) {
        var mark = new AetherKey.UnconfirmedTerminationKey(node);

        serveTheMarkFromTheStore(node);
        ctm.setHierarchyStateWriter(recordingWriter());
        ctm.setUnconfirmedMarks(() -> storedMarkOf(node));
        var answer = scriptPendingCommit();

        reactivate();
        await("the confirming write committed").atMost(Duration.ofSeconds(10)).until(() -> acceptedWritesOf(mark) == 1);
        var unconfirmed = ctm.marks().read(node).marked();

        committedValues.remove(mark);
        if (delivered) {
            ctm.onUnconfirmedMarkRemove(committedDeleteOf(node));
        }

        answer.succeed(Unit.unit());
        pause(Duration.ofMillis(2000));

        return deleteRaceOf(node, unconfirmed);
    }

    /// #4363: the mark a leader left that stopped after its confirming write committed and before its warning, and the warnings it had raised.
    record MarkLeft(UnconfirmedTerminationValue mark, long operatorOnly) {}

    MarkLeft markLeftByAStopBeforeTheWarning(NodeId node) {
        serveTheMarkFromTheStore(node);
        ctm.setHierarchyStateWriter(recordingWriter());
        ctm.setUnconfirmedMarks(() -> storedMarkOf(node));
        scriptPendingCommit();
        reactivate();
        await("the confirming write committed").atMost(Duration.ofSeconds(10))
                                               .until(() -> acceptedWritesOf(new AetherKey.UnconfirmedTerminationKey(node)) == 1);
        ctm.deactivate();

        return new MarkLeft(storedMarkOf(node).get(node), operatorOnlyWarningsOf(node));
    }

    /// #4363: as above, the leader stopping after its warning: its `absent` write never reaches the store.
    MarkLeft markLeftByAStopAfterTheWarning(NodeId node) {
        serveTheMarkFromTheStore(node);
        ctm.setHierarchyStateWriter(HierarchyStateWriter.hierarchyStateWriter(() -> Option.some(new LeaderValue(SELF, 1)),
                                                                              key -> Option.option(committedValues.get(key)),
                                                                              this::appliedUnlessAbsent));
        ctm.setUnconfirmedMarks(() -> storedMarkOf(node));
        reactivate();
        await("the leader warned").atMost(Duration.ofSeconds(10)).until(() -> operatorOnlyWarningsOf(node) > 0);
        ctm.deactivate();

        return new MarkLeft(storedMarkOf(node).get(node), operatorOnlyWarningsOf(node));
    }

    private Promise<List<Object>> appliedUnlessAbsent(List<KVCommand<AetherKey>> commands) {
        return commands.stream().anyMatch(CtmTenureWorld::writesAnAbsentMark)
               ? Causes.cause("the leader stopped before the absent write").promise()
               : applyCommands(commands);
    }

    /// #4363: the operator-only warnings of a leader that has only the mark an earlier one left in the store, once it has marked the node `absent`.
    long operatorOnlyWarningsOfALeaderAdopting(NodeId node, UnconfirmedTerminationValue left) {
        serveTheMarkFromTheStore(node);
        committedValues.put(new AetherKey.UnconfirmedTerminationKey(node), left);
        ctm.setHierarchyStateWriter(recordingWriter());
        ctm.setUnconfirmedMarks(() -> storedMarkOf(node));
        reactivate();
        await("the new leader marked the node absent").atMost(Duration.ofSeconds(10)).until(() -> markedAbsent(node));

        return operatorOnlyWarningsOf(node);
    }

    @Contract
    private void serveTheStoreWithoutAMark(NodeId node) {
        swimAlive.set(Set.of());
        compareAndSetStore.set(true);
        ctm.setHierarchyStateWriter(recordingWriter());
        ctm.setUnconfirmedMarks(() -> storedMarkOf(node));
    }

    private static Option<LeaderValue> noAuthority(AtomicLong refusals) {
        refusals.incrementAndGet();

        return Option.none();
    }

    @Contract
    private void serveTheMarkFromTheStore(NodeId node) {
        swimAlive.set(Set.of());
        compareAndSetStore.set(true);
        committedValues.put(new AetherKey.UnconfirmedTerminationKey(node), unseenMark());
    }

    private Map<NodeId, UnconfirmedTerminationValue> storedMarkOf(NodeId node) {
        return Option.option(committedValues.get(new AetherKey.UnconfirmedTerminationKey(node)))
                     .map(UnconfirmedTerminationValue.class::cast)
                     .map(value -> Map.of(node, value))
                     .or(Map.of());
    }

    private Map<NodeId, UnconfirmedTerminationValue> markReadThenDeleted(AtomicBoolean deleteOnRead, NodeId node) {
        var read = storedMarkOf(node);

        if (deleteOnRead.getAndSet(false)) {
            committedValues.remove(new AetherKey.UnconfirmedTerminationKey(node));
        }

        return read;
    }

    private List<Option<?>> refusedExpectedOf(AetherKey mark) {
        return refusedMutations.stream()
                               .filter(mutation -> mark.equals(mutation.key()))
                               .<Option<?>> map(KVCommand.Mutation::expected)
                               .toList();
    }

    private DeleteRace deleteRaceOf(NodeId node, boolean unconfirmedAtTheDelete) {
        var mark = new AetherKey.UnconfirmedTerminationKey(node);

        return new DeleteRace(unconfirmedAtTheDelete,
                              storedMarkOf(node).isEmpty(),
                              acceptedWritesOf(mark),
                              unconfirmedEventsOf(node),
                              refusedExpectedOf(mark));
    }

    private static Option<DrainLedger> tickEnded(AtomicLong tickEnds) {
        tickEnds.incrementAndGet();

        return Option.none();
    }

    /// R4-1 (#4186): what one re-check tick did to a node it ADOPTED whose mark the tick's read still held, when the mark's delete commits and its
    /// ValueRemove is delivered DURING that tick, after the filter and before the per-node act (inside the liveness call for the node), the provider's
    /// listing showing no instance.
    record DroppedMidTick(boolean adopted, boolean handlerRanInTheTick, boolean entryDropped, long recheckTicks, long listings, long terminations) {}

    DroppedMidTick recheckAfterTheHandlerDropsAnAdoptedEntryMidTick(NodeId node) {
        var deleted = new AtomicBoolean();
        var markReads = new AtomicLong();
        var tickEnds = new AtomicLong();
        var handlerRanInTheTick = new AtomicBoolean();
        var neverSeen = new UnconfirmedTerminationValue("listing failed", false, false);

        ctm.setHierarchyStateWriter(recordingWriter());
        // The drain-ledger read is the last act of a re-check tick (`e4AfterTick`): counting it tells the tick has run to its end.
        ctm.setDrainLedgerReader(() -> tickEnded(tickEnds));
        ctm.setUnconfirmedMarks(() -> markReads.incrementAndGet() > 0 && deleted.get()
                                      ? Map.of()
                                      : Map.of(node, neverSeen));
        cell.hold(this::parkTheRecheck, RECHECK_ENTRY);
        // The rows' set-up has activated the manager already (`activateForDrains`): a new tenure is what adopts the committed marks.
        reactivate();
        await("the adoption's re-check parked").atMost(Duration.ofSeconds(10)).until(recheckParked::get);
        var adopted = ctm.marks().read(node).adopted();

        providerShowsNoInstance(node);
        var readsBefore = markReads.get();
        var endsBefore = tickEnds.get();
        var listingsBefore = countOf(listings, node);
        var terminationsBefore = countOf(terminations, node);

        atLivenessCheck.put(node, () -> deliverTheDeleteMidTick(node, deleted, handlerRanInTheTick, () -> markReads.get() > readsBefore
                                                                                                           && tickEnds.get() == endsBefore));
        recheckReleased.set(true);
        // The listing of a re-checked node is issued inside the tick, before its last act: once the tick has ended, a listing it issued is counted.
        await("the re-check read the marks and ran to its last act").atMost(Duration.ofSeconds(10))
                                                                      .until(() -> markReads.get() > readsBefore && tickEnds.get() > endsBefore);

        return new DroppedMidTick(adopted,
                                  handlerRanInTheTick.get(),
                                  !ctm.marks().read(node).marked(),
                                  tickEnds.get() - endsBefore,
                                  countOf(listings, node) - listingsBefore,
                                  countOf(terminations, node) - terminationsBefore);
    }

    /// The delete of the node's mark commits in the store and its ValueRemove reaches the manager's handler, from inside the tick; `inTheTick` says whether
    /// the tick had read the marks and not yet ended when it ran.
    @Contract
    private void deliverTheDeleteMidTick(NodeId node, AtomicBoolean deleted, AtomicBoolean ranInTheTick, BooleanSupplier inTheTick) {
        ranInTheTick.set(inTheTick.getAsBoolean());
        deleted.set(true);
        ctm.onUnconfirmedMarkRemove(committedDeleteOf(node));
    }

    /// C-4186-F1 condition 1: the rewrite of an ADOPTED mark against a store whose value changed right after the re-check read it. The store compares each
    /// mutation's expected value with what it holds ([#compareAndSetStore]).
    record AdoptedMarkRewrite(boolean adopted,
                              UnconfirmedTerminationValue adoptedValue,
                              UnconfirmedTerminationValue otherValue,
                              List<Option<?>> refusedExpected,
                              long markCommits,
                              Option<AetherValue> storedAfter) {}

    AdoptedMarkRewrite rewriteOfAnAdoptedMarkReplacedAfterTheRecheckRead(NodeId node) {
        var mark = new AetherKey.UnconfirmedTerminationKey(node);
        var adoptedValue = new UnconfirmedTerminationValue("listing failed", false, false);
        var otherValue = new UnconfirmedTerminationValue("written by another leader", true, false);
        var replaceOnRead = new AtomicBoolean();

        compareAndSetStore.set(true);
        committedValues.put(mark, adoptedValue);
        ctm.setHierarchyStateWriter(recordingWriter());
        ctm.setUnconfirmedMarks(() -> markReadThenReplaced(replaceOnRead, node, adoptedValue, otherValue));
        cell.hold(this::parkTheRecheck, RECHECK_ENTRY);
        // The rows' set-up has activated the manager already (`activateForDrains`): a new tenure is what adopts the committed marks.
        reactivate();
        await("the adoption's re-check parked").atMost(Duration.ofSeconds(10)).until(recheckParked::get);
        var adopted = ctm.marks().read(node).adopted();

        providerShowsNoInstance(node);
        replaceOnRead.set(true);
        recheckReleased.set(true);
        await("the rewrite of the adopted mark reached the store").atMost(Duration.ofSeconds(10))
                                                                    .until(() -> refusedMutations.stream().anyMatch(mutation -> mark.equals(mutation.key()))
                                                                                 || acceptedWritesOf(mark) > 0);

        return new AdoptedMarkRewrite(adopted,
                                      adoptedValue,
                                      otherValue,
                                      refusedMutations.stream()
                                                      .filter(mutation -> mark.equals(mutation.key()))
                                                      .<Option<?>> map(KVCommand.Mutation::expected)
                                                      .toList(),
                                      acceptedWritesOf(mark),
                                      Option.option(committedValues.get(mark)));
    }

    /// The re-check reads the adopted value; another leader's write then replaces it in the store before the re-check's own write arrives.
    private Map<NodeId, UnconfirmedTerminationValue> markReadThenReplaced(AtomicBoolean replaceOnRead,
                                                                          NodeId node,
                                                                          UnconfirmedTerminationValue adoptedValue,
                                                                          UnconfirmedTerminationValue otherValue) {
        if (replaceOnRead.getAndSet(false)) {
            committedValues.put(new AetherKey.UnconfirmedTerminationKey(node), otherValue);
        }

        return Map.of(node, adoptedValue);
    }

    private static ValueRemove<AetherKey.UnconfirmedTerminationKey, UnconfirmedTerminationValue> committedDeleteOf(NodeId node) {
        return new ValueRemove<>(new KVCommand.Remove<>(new AetherKey.UnconfirmedTerminationKey(node)), Option.some(mark()));
    }

    /// v4186c probe (attack 1, the adoption race): the KV serves a never-seen mark until the clear's delete is ANSWERED; the tenure is replaced while that
    /// delete is pending, so e+1 adopts the mark; the delete then commits; the held re-check is released and e+1 re-checks with an empty successful listing.
    record AdoptionRace(long markCommits, long unconfirmedEventsAfterClear, boolean stillUnconfirmed, boolean adopted) {}

    AdoptionRace adoptionRaceAfterReplacementDuringMarkDelete(NodeId node) {
        var delete = scriptPendingCommit();
        var mark = new AetherKey.UnconfirmedTerminationKey(node);
        var answered = new AtomicBoolean();
        var neverSeen = new UnconfirmedTerminationValue("listing failed", false, false);
        var markReads = new AtomicLong();

        markedForAForcedClearWithTheRecheckHeld(node);
        ctm.setUnconfirmedMarks(() -> markReads.incrementAndGet() > 0 && answered.get()
                                      ? Map.of()
                                      : Map.of(node, neverSeen));
        var answer = clearIssuedAndTenureReplaced(node, () -> acceptedWritesOf(mark) >= 1);
        var adopted = ctm.marks().read(node).marked();

        answered.set(true);
        // The committed apply notifies the node's ValueRemove route (C-4186-R3.am1) before the commit's answer reaches the clear.
        ctm.onUnconfirmedMarkRemove(new ValueRemove<>(new KVCommand.Remove<>(mark), Option.some(neverSeen)));
        delete.succeed(Unit.unit());
        awaitAnswered(answer);
        var eventsBefore = unconfirmedEventsOf(node);
        var listingsBefore = countOf(listings, node);
        var readsBefore = markReads.get();
        var tickEnds = new AtomicLong();

        // The drain-ledger read is the last act of a re-check tick (`e4AfterTick`): counting it tells the tick has run to its end. The ticks are parked at
        // their entry until the release below, so a counted end is of a tick that read the marks after the delete committed.
        ctm.setDrainLedgerReader(() -> tickEnded(tickEnds));
        recheckReleased.set(true);
        // The tick settles on its last act whether it kept the entry or not: the assertions then read what it did (a kept entry fails `stillUnconfirmed`).
        await("e+1 re-check read the committed marks and ran to its last act").atMost(Duration.ofSeconds(10))
                                                                              .until(() -> markReads.get() > readsBefore && tickEnds.get() > 0);
        // A listing the tick issued is answered at once; its effect (the event, or a second mark commit) follows. No listing: nothing follows.
        await("a listing of the node, if any, has had its effect").atMost(Duration.ofSeconds(10))
                                                                  .until(() -> countOf(listings, node) == listingsBefore
                                                                               || unconfirmedEventsOf(node) > eventsBefore || acceptedWritesOf(mark) >= 2);

        return new AdoptionRace(acceptedWritesOf(mark), unconfirmedEventsOf(node) - eventsBefore, ctm.marks().read(node).marked(), adopted);
    }

    /// What the same failed clear and its retry left when the held background re-check then confirmed the node gone (am4 schedule 2).
    record ClosedByTheRecheck(Cause failedAnswer,
                              long markDeletes,
                              boolean unconfirmed,
                              long confirmedEvents,
                              Cause retryAnswer,
                              long capacityReturns,
                              long clearedEvents) {
        static ClosedByTheRecheck closedByTheRecheck(Cause failedAnswer,
                                                     long markDeletes,
                                                     boolean unconfirmed,
                                                     long confirmedEvents,
                                                     Cause retryAnswer,
                                                     long capacityReturns,
                                                     long clearedEvents) {
            return new ClosedByTheRecheck(failedAnswer,
                                          markDeletes,
                                          unconfirmed,
                                          confirmedEvents,
                                          retryAnswer,
                                          capacityReturns,
                                          clearedEvents);
        }
    }

    /// Chain G6, schedule 1 (#4138, am2 (5), C-CTM4138-1.am4): the node is held as unconfirmed with a mark, the provider shows no instance, the background
    /// re-check is HELD at its entry, and the capacity return of the operator's forced clear fails once. No delete of the mark was committed and the manager
    /// still holds the node as unconfirmed. The operator then retries (the provider answers again; the KV still holds the mark) and the re-check is released last.
    FailedReturnThenRetry recheckHeldWhileAForcedClearFailsAndIsRetried(NodeId node) {
        var mark = new AetherKey.UnconfirmedTerminationKey(node);
        var failed = forcedClearFailingOnCapacityWithTheRecheckHeld(node);
        var deletes = acceptedWritesOf(mark);
        var unconfirmed = ctm.marks().read(node).marked();

        providerShowsNoInstance(node);

        var retried = ctm.clearUnconfirmed(node, "operator", attestedInstance(node), true).await();

        recheckReleased.set(true);

        return FailedReturnThenRetry.failedReturnThenRetry(failed, deletes, unconfirmed, retried, countOf(capacityReturns, node));
    }

    /// Chain G6, schedule 2 (#4138, C-CTM4138-1.am4): as schedule 1, but the held re-check is released after the clear failed and confirms the node gone
    /// (its listing is empty and the mark says the instance was seen), and the operator retries only then.
    ClosedByTheRecheck recheckConfirmsGoneAfterAForcedClearFailed(NodeId node) {
        var mark = new AetherKey.UnconfirmedTerminationKey(node);
        var failed = forcedClearFailingOnCapacityWithTheRecheckHeld(node);

        recheckReleased.set(true);
        await().atMost(Duration.ofSeconds(10)).until(() -> confirmedEventsOf(node) >= 1);

        var retried = ctm.clearUnconfirmed(node, "operator", attestedInstance(node), true)
                         .await()
                         .fold(cause -> cause,
                               _ -> Causes.cause("the retry answered with success"));

        return ClosedByTheRecheck.closedByTheRecheck(failed,
                                                     acceptedWritesOf(mark),
                                                     ctm.marks().read(node).marked(),
                                                     confirmedEventsOf(node),
                                                     retried,
                                                     countOf(capacityReturns, node),
                                                     clearedEventsOf(node));
    }

    private Cause forcedClearFailingOnCapacityWithTheRecheckHeld(NodeId node) {
        markedForAForcedClearWithTheRecheckHeld(node);
        capacityReturnFailsOnce.set(true);

        return ctm.clearUnconfirmed(node, "operator", attestedInstance(node), true)
                  .await()
                  .fold(cause -> cause,
                        _ -> Causes.cause("the clear answered with success"));
    }

    /// As [#markedForAForcedClear], with the KV serving the mark to every reader until its delete commits (the re-check reads it from its own thread), and the
    /// background re-check parked at its entry before the node is marked: [#parkTheRecheck] holds the one an activation schedules (and any later tick).
    private void markedForAForcedClearWithTheRecheckHeld(NodeId node) {
        var mark = new AetherKey.UnconfirmedTerminationKey(node);

        ctm.setHierarchyStateWriter(recordingWriter());
        cell.hold(this::parkTheRecheck, RECHECK_ENTRY);
        ctm.activate();
        await().atMost(Duration.ofSeconds(10)).until(recheckParked::get);
        ctm.marks().asked(node, ctm.tenure().current(), MarkRecord::raised);
        providerShowsNoInstance(node);
        ctm.setUnconfirmedMarks(() -> acceptedWritesOf(mark) == 0
                                      ? Map.of(node, mark())
                                      : Map.of());
    }

    @Contract
    private void parkTheRecheck() {
        recheckEntering.set(true);
        pause(Duration.ofMillis(holdEntryMillis.getAndSet(0)));
        recheckParked.set(true);
        await().atMost(Duration.ofSeconds(60)).until(recheckReleased::get);
    }

    /// Chain G4 (#4138, am1 floor): the REST-facing answer of the clear whose label read is pending under tenure e when the tenure is replaced and the
    /// read then answers. A failed answer is returned as its cause; any other answer as a stand-in cause saying so.
    Cause clearAnswerAfterReplacementDuringLabelRead(NodeId node) {
        var labels = scriptPendingListing(node);

        lendMark(node);

        return answerOfTheReplacedClear(node,
                                        () -> countOf(listings, node) >= 1,
                                        () -> labels.succeed(List.of()));
    }

    /// Chain G5 (#4138, am1 floor): as above, for the clear whose by-id read is pending.
    Cause clearAnswerAfterReplacementDuringStatusRead(NodeId node) {
        var status = Promise.<InstanceInfo> promise();

        scriptedStatuses.put(attestedInstance(node), status);
        lendMark(node);

        return answerOfTheReplacedClear(node,
                                        () -> statusReads.stream()
                                                         .anyMatch(attestedInstance(node)::equals),
                                        () -> status.fail(Causes.cause("test status read failure")));
    }

    /// Chain G6 (#4138, am2 clarification): the whole answer of the clear whose delete of the mark committed under e+1 after the tenure was replaced.
    /// Every durable effect ran before the delete, so the answer is a success.
    Result<Unit> clearWholeAnswerAfterReplacementDuringMarkDelete(NodeId node) {
        var delete = scriptPendingCommit();
        var mark = new AetherKey.UnconfirmedTerminationKey(node);

        ctm.setHierarchyStateWriter(recordingWriter());
        lendMark(node);

        return wholeAnswerOfTheReplacedClear(node,
                                             () -> acceptedWritesOf(mark) >= 1,
                                             () -> delete.succeed(Unit.unit()));
    }

    private Cause answerOfTheReplacedClear(NodeId node, BooleanSupplier issued, Runnable answer) {
        return wholeAnswerOfTheReplacedClear(node, issued, answer).fold(cause -> cause,
                                                                        _ -> Causes.cause("the clear answered with success"));
    }

    private Result<Unit> wholeAnswerOfTheReplacedClear(NodeId node, BooleanSupplier issued, Runnable answer) {
        var clear = clearIssuedAndTenureReplaced(node, issued);

        answer.run();
        awaitAnswered(clear);

        return clear.await();
    }

    private Promise<Unit> clearIssuedAndTenureReplaced(NodeId node, BooleanSupplier issued) {
        var clear = new AtomicReference<Promise<Unit>>();

        replaceTenureWhilePending(() -> clear.set(clearOnTheLoan(node)),
                                  issued);

        return clear.get();
    }

    private void awaitAnswered(Promise<Unit> clear) {
        await("the answer of the operator's clear").atMost(Duration.ofSeconds(10)).until(clear::isResolved);
    }

    private void markedForAForcedClear(NodeId node) {
        ctm.setHierarchyStateWriter(recordingWriter());
        ctm.activate();
        ctm.marks().asked(node, ctm.tenure().current(), MarkRecord::raised);
        providerShowsNoInstance(node);
        lendMark(node);
    }

    private void providerShowsNoInstance(NodeId node) {
        scriptedStatuses.put(attestedInstance(node),
                             EnvironmentError.InstanceNotFound.instanceNotFound(new InstanceId(attestedInstance(node)))
                                                              .unwrap()
                                                              .<InstanceInfo> promise());
    }

    private ClearOutcome clearOutcomeOf(NodeId node) {
        return ClearOutcome.clearOutcome(countOf(capacityReturns, node),
                                         countOf(forcedRetirements, node),
                                         clearedEventsOf(node),
                                         ctm.marks().read(node).marked());
    }

    /// What the new tenure says about a placement provision whose write was pending when the tenure was replaced: the provisioned-replacement warnings
    /// carrying the activation re-derivation as their source, and the role-mismatch warnings a join of the node advertising a core role then logs.
    record RederivedProvision(long reDerivedWarnings, long roleMismatchWarnings) {
        static RederivedProvision rederivedProvision(long reDerivedWarnings, long roleMismatchWarnings) {
            return new RederivedProvision(reDerivedWarnings, roleMismatchWarnings);
        }
    }

    /// Chain G2 (#4138, am1 + am2 (3)): a placement provision of `node` is created under tenure e and its `NodePlacementKey` write is pending; the tenure
    /// is replaced, the write then commits, and e+1's activation pass lists the instance of `node` and records its placement (the world's writer serves
    /// what was committed). Waits for the stale continuation's drop line and for e+1's own pass to remember the placement, then joins `node` advertising
    /// a core role. Returns what e+1 logged.
    RederivedProvision provisionAfterReplacementDuringWrite(NodeId node) {
        provisionable.set(true);
        ctm.setHierarchyStateWriter(recordingWriter());
        ctm.activate();
        var write = scriptPendingCommit();
        var key = new AetherKey.NodePlacementKey(node);

        replaceTenureWhilePending(() -> ctm.provisionPlacementNode(placementOperation(node)),
                                  () -> placementWriteIssuedThenWorkersListed(key, node));
        var dropText = dropLine("placement provision of", node);
        var dropsBefore = dropsOfLine(dropText);

        write.succeed(Unit.unit());
        await("the fence's drop line \"" + dropText + "\" and e+1's own placement record").atMost(Duration.ofSeconds(10))
             .until(() -> dropsOfLine(dropText) > dropsBefore && ctm.recordedPlacements()
                                                                    .containsKey(node));
        ctm.onWorkerJoin(WorkerJoinDecision.workerJoinDecision(node,
                                                               "core",
                                                               new HlcTimestamp(HlcTimestamp.pack(1L, 0), SELF)));

        return RederivedProvision.rederivedProvision(reDerivedProvisionWarningsOf(node), roleMismatchWarningsOf(node));
    }

    /// True once the placement write of `key` is in flight; then (only then, so the provision itself ran with no worker topology) the new tenure's
    /// activation pass is given a worker topology and a listing of `node`'s instance to record.
    private boolean placementWriteIssuedThenWorkersListed(AetherKey key, NodeId node) {
        var issued = acceptedWritesOf(key) >= 1;

        if (issued) {
            clusterConfig.set(Option.some(workerConfig()));
            workerInventories.add(List.of(orphanInstance(node)));
        }

        return issued;
    }

    private long reDerivedProvisionWarningsOf(NodeId node) {
        return infoMessages().stream()
                           .filter(message -> message.contains("PROVISIONED a billable instance")
                                              && message.contains("nodeId=" + node.id() + ",")
                                              && message.contains("origin=" + RE_DERIVED_ORIGIN))
                           .count();
    }

    private long roleMismatchWarningsOf(NodeId node) {
        return infoMessages().stream()
                           .filter(message -> message.contains("node " + node.id()
                                                              + " was provisioned with intended role 'worker'"))
                           .count();
    }

    /// Row R2-1 (#4138), the positive control (A8-1): the same world, undisturbed: the create is pending, answers under the SAME tenure, and the provision's
    /// own answer ends the chain. Returns the `NodePlacementKey` commits recorded for `node`: positive when the chain writes the placement at all.
    long placementPutsOfAnUndisturbedProvision(NodeId node) {
        var create = Promise.<InstanceInfo> promise();
        var callsBefore = provisionCalls.get();

        ctm.setHierarchyStateWriter(recordingWriter());
        ctm.activate();
        pendingProvisions.add(create);
        var answer = ctm.provisionPlacementNode(placementOperation(node));

        await().atMost(Duration.ofSeconds(10)).until(() -> provisionCalls.get() > callsBefore);
        create.succeed(orphanInstance(node));
        awaitAnswered(answer);

        return acceptedWritesOf(new AetherKey.NodePlacementKey(node));
    }

    /// Row R2-1 (#4138, the inline fence of `recordPlacementProvision`): a placement provision of `node` issues its create under tenure e; the tenure is
    /// replaced while the create is pending, and the create then answers. Waits for the provision's own answer (the chain ends there, fenced or not).
    /// Returns the `NodePlacementKey` commits recorded for `node`: 0 when the continuation re-checked the tenure and put nothing under e.
    long placementPutsAfterReplacementDuringProvision(NodeId node) {
        var create = Promise.<InstanceInfo> promise();
        var answer = new AtomicReference<Promise<Unit>>();
        var callsBefore = provisionCalls.get();

        ctm.setHierarchyStateWriter(recordingWriter());
        ctm.activate();
        pendingProvisions.add(create);
        replaceTenureWhilePending(() -> answer.set(ctm.provisionPlacementNode(placementOperation(node))),
                                  () -> provisionCalls.get() > callsBefore);
        create.succeed(orphanInstance(node));
        awaitAnswered(answer.get());

        return acceptedWritesOf(new AetherKey.NodePlacementKey(node));
    }

    /// Row R2-3 (#4138, the inline fence of the worker listing's continuation): a worker pass issues its listing under tenure e; the tenure is replaced
    /// while the listing is pending, and the listing then shows an instance of `node`. The fence ends the stale pass silently, so the row waits for a
    /// pass of e+1 over an instance of `sentinel` to record it (the same writer, started after the stale answer). Returns the `NodePlacementKey` commits
    /// recorded for `node`: 0 when the stale continuation re-checked the tenure and committed nothing under e.
    long placementCommitsAfterReplacementDuringWorkerListing(NodeId node, NodeId sentinel) {
        var listing = Promise.<List<InstanceInfo>> promise();

        ctm.setHierarchyStateWriter(recordingWriter());
        ctm.activate();
        clusterConfig.set(Option.some(workerConfig()));
        pendingWorkerListings.add(listing);
        replaceTenureWhilePending(ctm::reconcileWorkerTopology, () -> workerListingCalls.get() >= 1);
        listing.succeed(List.of(orphanInstance(node)));
        workerInventories.add(List.of(orphanInstance(sentinel)));
        ctm.reconcileWorkerTopology();
        await("the pass of e+1 recording the placement of " + sentinel.id()).atMost(Duration.ofSeconds(10))
             .until(() -> ctm.recordedPlacements()
                             .containsKey(sentinel));

        return acceptedWritesOf(new AetherKey.NodePlacementKey(node));
    }

    /// Row R2-9 (#4138, the inline fence of `recheckAbsence`): the first lookup of a dropped replacement of `node` (a create that may never have existed)
    /// fails; the world replaces the tenure right before the absence re-check is scheduled (the WARN of the failed lookup), and the re-check fires under
    /// e+1. Waits for the re-check's stop line or for a listing of `node` after the first. Returns the listings of `node` after the first: 0 when the
    /// re-check's fence stopped it and asked the provider nothing under e.
    long absenceListingsAfterReplacementBetweenScheduleAndFire(NodeId node) {
        var stopText = "absence check of dropped replacement " + node + " stopped";
        var stopsBefore = dropsOfLine(stopText);
        var tenureBefore = ctm.drainTenure();

        scriptListing(node,
                      Causes.cause("test listing failure").promise());
        atAbsenceSchedule.set(this::reactivate);
        ctm.reapDroppedReplacement(node, "test", ClusterTopologyManager.DroppedInstance.MAYBE);
        assertThat(ctm.drainTenure()).as("the tenure must have been replaced between the schedule and the fire of the absence re-check")
                  .isPositive()
                  .isNotEqualTo(tenureBefore);
        await("the re-check's stop line \"" + stopText + "\" or a listing of the stale re-check").atMost(Duration.ofSeconds(10))
             .until(() -> dropsOfLine(stopText) > stopsBefore || countOf(listings, node) >= 2);

        return countOf(listings, node) - 1;
    }

    /// The confirmed-reap identity retirements recorded for `node` (the directive and departure record the reap deletes): the baseline of an undisturbed
    /// reap, and what a disturbed one is compared with.
    long retirementsOf(NodeId node) {
        return countOf(retirements, node);
    }

    /// Runs `trigger` under tenure e until `issued` (the async step is in flight), replaces the tenure, lets `answer` answer the step, and returns what
    /// `effects` counts once the stale continuation has either reached the fence (its drop line, `dropText`, is logged) or acted (`effects` is positive).
    /// A fence that is missing leaves the chain acting, so the row fails on the count it read, not on a timeout; a fence that is there ends the chain at
    /// its drop line, after which nothing of it runs.
    private long effectsAfterReplacement(Runnable trigger,
                                         BooleanSupplier issued,
                                         Runnable answer,
                                         String dropText,
                                         LongSupplier effects) {
        replaceTenureWhilePending(trigger, issued);
        var dropsBefore = dropsOfLine(dropText);

        answer.run();
        await("the fence's drop line \"" + dropText + "\" or the effect of the stale continuation").atMost(Duration.ofSeconds(10))
             .until(() -> dropsOfLine(dropText) > dropsBefore || effects.getAsLong() > 0);

        return effects.getAsLong();
    }

    private static String dropLine(String chain, Object subject) {
        return "continuation of the " + chain + " " + subject + " dropped";
    }

    /// The writer of the world: it carries a leader's authority, reads nothing, and records the keys of every mutation it is asked to commit. A commit is
    /// accepted at once unless a pending answer was scripted for it ([#scriptPendingCommit]).
    private HierarchyStateWriter recordingWriter() {
        return HierarchyStateWriter.hierarchyStateWriter(() -> Option.some(new LeaderValue(SELF, 1)),
                                                         key -> Option.option(committedValues.get(key)),
                                                         this::applyCommands);
    }

    private Promise<List<Object>> applyCommands(List<KVCommand<AetherKey>> commands) {
        var accepted = commands.stream()
                               .filter(KVCommand.LeaderTransaction.class::isInstance)
                               .map(KVCommand.LeaderTransaction.class::cast)
                               .map(this::appliedOrRefused)
                               .toList();

        return Option.option(pendingCommits.poll()).fold(() -> Promise.success(accepted),
                                                         gate -> gate.map(_ -> accepted));
    }

    private Object appliedOrRefused(KVCommand.LeaderTransaction<?, ?> transaction) {
        var accepted = transaction.mutations().stream().allMatch(this::admitted);

        if (accepted) {
            recordCommit(transaction);
        } else {
            refusedMutations.addAll(transaction.mutations());
        }

        return new KVCommand.TransactionResult(transaction.transactionId(), accepted);
    }

    /// #4363: a put-if-absent of a key the store holds is refused in every row, as the replicated store does; a stale expected VALUE only where the row serves
    /// its marks from this store ([#compareAndSetStore]), because the other rows serve marks this store was never given.
    private boolean admitted(KVCommand.Mutation<?, ?> mutation) {
        return !compareAndSetStore.get() && mutation.expected().isPresent() || expectedHolds(mutation);
    }

    private boolean expectedHolds(KVCommand.Mutation<?, ?> mutation) {
        return mutation.expected().equals(Option.option(committedValues.get((AetherKey) mutation.key())));
    }

    @Contract
    private void recordCommit(KVCommand.LeaderTransaction<?, ?> transaction) {
        transaction.mutations().forEach(this::commitMutation);
    }

    /// A commit is durable the moment it is applied (a pending answer only delays the answer): the writer's reads serve what was committed, as a new
    /// tenure's reads of the KV do.
    @Contract
    private void commitMutation(KVCommand.Mutation<?, ?> mutation) {
        var key = (AetherKey) mutation.key();

        commitKeys.add(key);
        mutation.replacement()
                .onPresent(value -> committedValues.put(key,
                                                        (AetherValue) value))
                .onEmpty(() -> committedValues.remove(key));
    }

    private Promise<Unit> scriptPendingCommit() {
        var pending = Promise.<Unit> promise();

        pendingCommits.add(pending);

        return pending;
    }

    /// The writes and deletes of the key the store ACCEPTED, a write that leaves the value as it was (a confirming compare-and-set, #4363) included: it counts
    /// acts on the key, not changes of its value.
    private long acceptedWritesOf(AetherKey key) {
        return commitKeys.stream()
                         .filter(key::equals)
                         .count();
    }

    private static final AetherValue.TopologyEntry WORKER_ENTRY = AetherValue.TopologyEntry.topologyEntry("default",
                                                                                                          "worker",
                                                                                                          1);

    private static ClusterConfigValue workerConfig() {
        return new ClusterConfigValue(Option.none(), "c4138", "1.0.0", List.of(WORKER_ENTRY), 3, 9, "test", 1L, 0L);
    }

    private static AetherValue.CommunityPlacementOperationValue placementOperation(NodeId node) {
        return new AetherValue.CommunityPlacementOperationValue("operation",
                                                                "community",
                                                                node,
                                                                "default",
                                                                Option.none(),
                                                                "binding",
                                                                Option.none(),
                                                                "",
                                                                AetherValue.PlacementOperationPhase.CREATE_REQUESTED,
                                                                new LeaderValue(SELF, 1),
                                                                1L,
                                                                1L,
                                                                "");
    }

    /// What a placement provision does after its write: the billable-instance warning for the node, and the role intent the manager remembers for it.
    private long provisionEffectsOf(NodeId node) {
        var warned = infoMessages().stream()
                                 .filter(message -> message.contains("PROVISIONED a billable instance") && message.contains("nodeId=" + node.id()
                                                                                                                           + ","))
                                 .count();

        return warned + (ctm.provisionedRoleIntents()
                            .containsKey(node)
                         ? 1
                         : 0);
    }

    /// What the answer of a dropped replacement's lookup does: its warning, and the reap's deferral (SWIM shows the node alive).
    private long lookupEffectsOf(NodeId node) {
        return infoMessages().stream()
                           .filter(message -> message.contains(node.toString()) && (message.contains("in-flight replacement") || message.contains("DEFERRED")))
                           .count();
    }

    private long confirmedEventsOf(NodeId node) {
        return infoMessages().stream()
                           .filter(message -> message.contains("Termination of the instance of retired node " + node.id() + " is now confirmed"))
                           .count();
    }

    private long clearedEventsOf(NodeId node) {
        return infoMessages().stream()
                           .filter(message -> message.contains("cleared the unconfirmed termination of retired node " + node.id()))
                           .count();
    }

    private static String attestedInstance(NodeId node) {
        return "instance-" + node.id();
    }

    /// The mark of `node` is lent to the calling thread until its clear has been issued ([#clearOnTheLoan]), however often the clear reads it: the clear reads
    /// the store again once it holds its attempt (#4363). The periodic re-check and the activations of the world read from other threads or after the loan, and
    /// find none (a re-check that took the loan would list the node itself).
    private void lendMark(NodeId node) {
        var lender = Thread.currentThread();

        markLoan.set(Map.of(node, mark()));
        ctm.setUnconfirmedMarks(() -> Thread.currentThread() == lender
                                      ? markLoan.get()
                                      : Map.of());
    }

    /// Issues the operator's forced clear of `node` and ends the loan of [#lendMark] when the call returns, before the answer: the clear reads the store in the
    /// call only.
    private Promise<Unit> clearOnTheLoan(NodeId node) {
        var clear = ctm.clearUnconfirmed(node, "operator", attestedInstance(node), true);

        markLoan.set(Map.of());

        return clear;
    }

    /// Runs `trigger`, waits until `issued` (the async step is in flight under tenure e), and replaces the tenure. Asserts the tenure was replaced.
    private void replaceTenureWhilePending(Runnable trigger, BooleanSupplier issued) {
        var tenureBefore = ctm.drainTenure();

        trigger.run();
        await().atMost(Duration.ofSeconds(10)).until(issued);
        reactivate();
        assertThat(ctm.drainTenure()).as("the tenure must have been replaced while the step was pending")
                  .isPositive()
                  .isNotEqualTo(tenureBefore);
    }

    private void scriptListing(NodeId node, Promise<List<InstanceInfo>> answer) {
        scriptedListings.computeIfAbsent(node, _ -> new ConcurrentLinkedQueue<>()).add(answer);
    }

    private Promise<List<InstanceInfo>> scriptPendingListing(NodeId node) {
        var pending = Promise.<List<InstanceInfo>> promise();

        scriptListing(node, pending);

        return pending;
    }

    private void scriptFailedListings(NodeId node, int count) {
        for (int i = 0; i < count; i++) {
            scriptListing(node,
                          Causes.cause("test listing failure").promise());
        }
    }

    private Promise<List<InstanceInfo>> nextListing(NodeId node) {
        return Option.option(scriptedListings.get(node))
                     .flatMap(script -> Option.option(script.poll()))
                     .or(() -> Promise.success(List.of()));
    }

    private Promise<Unit> recordRetirement(NodeId node) {
        retirements.add(node);

        return Promise.unitPromise();
    }

    private Promise<Unit> recordForcedRetirement(NodeId node) {
        if (identityRetireFailsOnce.compareAndSet(true, false)) {
            return Causes.cause("test identity retirement failure").promise();
        }

        forcedRetirements.add(node);

        return Promise.unitPromise();
    }

    private long unconfirmedEventsOf(NodeId node) {
        return infoMessages().stream()
                           .filter(message -> message.contains(node.id()) && message.contains(UNCONFIRMED_EVENT))
                           .count();
    }

    private static long countOf(Queue<NodeId> recorded, NodeId node) {
        return recorded.stream()
                       .filter(node::equals)
                       .count();
    }

    @Override
    public void close() {
        timerReleased.set(true);
        recheckReleased.set(true);
        ctm.deactivate();
        capture.close();
    }

    @Contract
    private void installWorkerPasses() {
        ctm.installCommunityPlacement(new CountingReconciler());
    }

    @Contract
    private void replaceTenureCountingPasses(AtomicLong tenureAtHook, AtomicInteger atHookEnd) {
        replaceTenureCountingPasses(tenureAtHook,
                                    atHookEnd,
                                    () -> {});
    }

    /// The hook of the worker chains: replaces the tenure (the new one runs its own activation pass), runs `afterwards` on it, and records the
    /// passes run so far: what a pass the old decision then runs adds to.
    @Contract
    private void replaceTenureCountingPasses(AtomicLong tenureAtHook, AtomicInteger atHookEnd, Runnable afterwards) {
        tenureAtHook.set(ctm.drainTenure());
        reactivate();
        afterwards.run();
        atHookEnd.set(workerPasses.get());
    }

    /// Waits for the worker hook and for the stale pass to be dropped at `reconcileWorkerTopologyIn`'s fence (the terminal event of the chain on the
    /// replaced tenure; no tenure's drop line precedes its replacement, so none is counted before), and asserts, before the verdict, that the hook ran
    /// to its end and replaced the tenure.
    private long passesAfterTheHook(AtomicLong tenureAtHook, AtomicInteger atHookEnd) {
        await().atMost(Duration.ofSeconds(10)).until(() -> atHookEnd.get() >= 0);
        awaitDrop(WORKER_DROP, tenureAtHook.get(), 0);
        assertThat(cell.fired()).as("the hook did not fire").isTrue();
        assertThat(ctm.drainTenure()).as("the hook must have replaced the tenure")
                  .isPositive()
                  .isNotEqualTo(tenureAtHook.get());

        return workerPasses.get() - atHookEnd.get();
    }

    @Contract
    private void replaceTenureParkingItsTimer(AtomicLong tenureAtHook, AtomicBoolean hookEnded) {
        tenureAtHook.set(ctm.drainTenure());
        cell.arm(HookedCell.When.BEFORE, this::parkUntilReleased, "checkFormationComplete");
        reactivate();
        hookEnded.set(true);
    }

    @Contract
    private void parkUntilReleased() {
        await().atMost(Duration.ofSeconds(60)).until(timerReleased::get);
    }

    private long formationLines() {
        return infoMessages().stream()
                           .filter(message -> message.contains(FORMATION_EXPIRED_LINE) || message.contains(FORMATION_COMPLETE_LINE))
                           .count();
    }

    private static MembershipView viewOfDesiredSize(int desired) {
        return new MembershipView() {
            @Override
            public Set<NodeId> coreMemberIds() {
                return Set.of();
            }

            @Override
            public Set<NodeId> onDutyMemberIds() {
                return Set.of();
            }

            @Override
            public int healthyOnDutyCount() {
                return 0;
            }

            @Override
            public int desiredCoreSize() {
                return desired;
            }
        };
    }

    /// The act of each F3 pair's chain, started the way production starts it.
    private void triggerReap(Fence fence, NodeId node) {
        switch (fence) {
            case DRAINED_NODE -> drain(node, DrainReason.OPERATOR_COMMAND);
            case SURPLUS_TRIM -> {
                coreCounted.set(QUORUM);
                drain(node, DrainReason.OVERPROVISION_SCALE_DOWN);
            }
            case DEPARTED -> {
                swimAlive.set(Set.of());
                ctm.onMembershipDecision(MembershipDecision.nodeRemoved(node, List.of(SELF)));
            }
        }
    }

    private void drain(NodeId node, DrainReason reason) {
        assertThat(ctm.drainNode(node, reason).await().isSuccess()).as("the drain was refused").isTrue();
    }

    private void replaceTenure(AtomicLong passesAtHook, AtomicLong tenureAfter) {
        passesAtHook.set(chainPasses());
        ctm.deactivate();
        ctm.activate();
        tenureAfter.set(ctm.drainTenure());
    }

    @Contract
    private void reactivate() {
        ctm.deactivate();
        ctm.activate();
    }

    /// Arms the one-shot hook at `methods`, runs `trigger`, and returns the lifecycle calls recorded for `node` once the hook has fired and the fence
    /// whose drop line is `drop` has dropped the stale act ([#awaitDrop]). Asserts, before returning, that the tenure was replaced (the hook cannot fire without a read, and cannot replace without the change).
    private long actsAfterReplacement(NodeId node, String drop, Runnable hook, Runnable trigger, String... methods) {
        return actsAfterReplacement(node, HookedCell.Scope.ANY_THREAD, drop, hook, trigger, methods);
    }

    /// As above, with the hook fired only by reads of `scope`: a chain the arming thread runs itself ([HookedCell.Scope#ARMING_THREAD]) is not interleaved by
    /// the read of another chain's retry on a timer thread (#4054), which the control of the chain leaves behind.
    private long actsAfterReplacement(NodeId node,
                                      HookedCell.Scope scope,
                                      String drop,
                                      Runnable hook,
                                      Runnable trigger,
                                      String... methods) {
        var tenureBefore = ctm.drainTenure();
        var dropsBefore = dropLines(drop, node);

        hookDone.set(false);
        cell.arm(scope, HookedCell.When.AFTER, () -> runThenMark(hook), methods);
        trigger.run();
        await().atMost(Duration.ofSeconds(10)).until(cell::fired);
        awaitDrop(drop, node, dropsBefore);
        assertThat(ctm.drainTenure()).as("the hook must have replaced the tenure")
                  .isPositive()
                  .isNotEqualTo(tenureBefore);

        return actsOn(node);
    }

    @Contract
    private void runThenMark(Runnable hook) {
        hook.run();
        hookDone.set(true);
    }

    /// The refusal of a reap, once, and only to the act on `node` that follows the replacement hook (never to the drain's own check before it, nor
    /// to a retry of another node's reap).
    private Option<String> refusalOfTheReap(NodeId node) {
        return hookDone.get() && armedRefusals.remove(node)
               ? Option.some("test refusal")
               : Option.none();
    }

    private void awaitActsOn(NodeId node) {
        await().atMost(Duration.ofSeconds(10)).until(() -> actsOn(node) > 0);
    }

    private long actsOn(NodeId node) {
        return acts.stream()
                   .filter(node::equals)
                   .count();
    }

    /// The inventory shows `node` as an unprotected core instance for the first two reads of the replay and nothing afterwards (the new tenure's
    /// replay finds none). `atSecondRead` runs when the second read is issued.
    private void lendOrphan(NodeId node, Runnable atSecondRead) {
        coreCounted.set(QUORUM);
        clusterConfig.set(Option.some(new ClusterConfigValue(Option.none(),
                                                             "c3413",
                                                             "1.0.0",
                                                             List.of(),
                                                             3,
                                                             9,
                                                             "test",
                                                             1L,
                                                             0L)));
        orphan.set(node);
        atSecondListing.set(atSecondRead);
        orphanListingsLeft.set(2);
    }

    @Contract
    private void armReplacementAtTheGuard() {
        tenureAtArming.set(ctm.drainTenure());
        cell.arm(HookedCell.When.AFTER, this::reactivate, "replayMayAct");
    }

    @Contract
    private void swimCleared() {
        swimAlive.set(Set.of());
    }

    @Contract
    private void swimClearedAndReactivated() {
        swimCleared();
        reactivate();
    }

    /// Replaces the tenure on the thread of the re-check under test and lends that tick the mark of `node`, for each of its reads (a node only the store knows
    /// is read again once its record is open, #4363). The loan ends with the drop line of the tick's act, so a later tick on the same thread finds none.
    @Contract
    private void reactivateLendingMark(NodeId node) {
        reactivate();
        var tick = Thread.currentThread();
        var dropsBefore = dropLines(LISTING_DROP, node);

        ctm.setUnconfirmedMarks(() -> Thread.currentThread() == tick && dropLines(LISTING_DROP, node) == dropsBefore
                                      ? Map.of(node, mark())
                                      : Map.of());
    }

    /// A mark whose instance was neither seen nor listed absent: the re-check of its node is the first to learn either.
    private static UnconfirmedTerminationValue unseenMark() {
        return new UnconfirmedTerminationValue("test mark", false, false);
    }

    private static UnconfirmedTerminationValue mark() {
        return new UnconfirmedTerminationValue("test mark", true, false);
    }

    private List<InstanceInfo> coreListing() {
        var left = orphanListingsLeft.getAndUpdate(n -> Math.max(0, n - 1));

        if (left == 1) {
            atSecondListing.get().run();
        }

        return left > 0
               ? List.of(orphanInstance(orphan.get()))
               : List.of();
    }

    private static InstanceInfo orphanInstance(NodeId node) {
        return new InstanceInfo(new InstanceId("instance-" + node.id()),
                                InstanceStatus.RUNNING,
                                List.of(),
                                InstanceType.ON_DEMAND,
                                Map.of(),
                                Option.some(node.id()),
                                Option.none());
    }

    private long reapsOf(NodeId node) {
        return infoMessages().stream()
                           .filter(message -> message.contains(REAPING_LINE + node) && message.contains(REAPING_ACT))
                           .count();
    }

    private long abandonedLines() {
        return linesContaining(ABANDONED_LINE);
    }

    /// Passes of any reap chain so far: each logs `DEFERRED`, or `ABANDONED` when the re-checks run out.
    private long chainPasses() {
        return linesContaining(DEFERRED_LINE) + linesContaining(ABANDONED_LINE);
    }

    private long linesContaining(String text) {
        return infoMessages().stream()
                           .filter(message -> message.contains(text))
                           .count();
    }

    /// The captured messages at INFO and more severe: the capture also holds the DEBUG line of the fence ([#dropsOf]), which no count of the world reads.
    private List<String> infoMessages() {
        return capture.entries()
                      .stream()
                      .filter(entry -> isInfoOrMore(entry.level()))
                      .map(LogCapture.Entry::message)
                      .toList();
    }

    private static boolean isInfoOrMore(Level level) {
        return level.isMoreSpecificThan(Level.INFO);
    }

    /// The drop lines of the fence ([#DROP_LINE]) logged for the reap of `node`: a stale continuation of its chain reached the fence and was dropped.
    private long dropsOf(NodeId node) {
        return dropsOfLine(DROP_LINE + node + DROP_LINE_TAIL);
    }

    /// The drop lines of the fence that contain `text`: a stale continuation of the chain it names reached the fence and was dropped.
    private long dropsOfLine(String text) {
        return capture.entries()
                      .stream()
                      .filter(entry -> entry.level() == Level.DEBUG)
                      .filter(entry -> entry.message()
                                            .contains(text))
                      .count();
    }

    /// Waits until the stale chain of `node` has run out of fences: `expected` drop lines beyond the `before` already logged. A chain that began
    /// under a replaced tenure meets the fence once per answer it still has to act on, so what it logs is fixed by its shape: the step's own
    /// answer, and, when that answer is the failure the first drop makes, the failure handler's ([#reapUnconfirmed]). Nothing of the chain acts
    /// after its last drop, so the count a row reads then is the count AFTER the fence, not after a fixed pause. A fence that is missing leaves the
    /// chain short of that count, and the row fails here, naming the node and the drops seen, not on a count read too early.
    private void awaitDropsOf(NodeId node, long before, int expected) {
        await("the fence's drop lines for the reap of " + node.id()
             + " (" + expected
             + " expected after the step answered)").atMost(Duration.ofSeconds(10))
             .untilAsserted(() -> assertThat(dropsOf(node) - before).as("drop lines of the reap of " + node.id()
                                                                       + " (\"" + DROP_LINE + node + DROP_LINE_TAIL
                                                                       + "\")")
                                            .isGreaterThanOrEqualTo(expected));
    }

    /// The drop lines of the fence `chain` logged for `subject` ([#dropsOfLine]).
    private long dropLines(String chain, Object subject) {
        return dropsOfLine(chain + subject + DROP_LINE_TAIL);
    }

    /// Waits until the fence `chain` has dropped the stale act of `subject`: one drop line beyond the `before` already logged. Nothing of the chain
    /// acts after that fence, so the count a row reads then is the count AFTER the fence, not after a fixed pause. A fence that is missing or never
    /// runs logs no line, and the row fails here, naming the subject, not on a count read too early (#4170).
    private void awaitDrop(String chain, Object subject, long before) {
        await("the fence's drop line \"" + chain + subject + DROP_LINE_TAIL + "\"").atMost(Duration.ofSeconds(10))
             .untilAsserted(() -> assertThat(dropLines(chain, subject) - before).as("drop lines \""
                                                                                   + chain + subject + DROP_LINE_TAIL
                                                                                   + "\" of " + subject)
                                            .isPositive());
    }

    private void fireHook(Level level, String message) {
        if (isInfoOrMore(level) && message.contains(REARMING_LINE)) {
            betweenGuardAndCapture.getAndSet(() -> {}).run();
        }

        if (isInfoOrMore(level) && message.contains(ABSENCE_RETRY_LINE)) {
            atAbsenceSchedule.getAndSet(() -> {}).run();
        }
    }

    private MembershipLiveness evidence() {
        return MembershipLiveness.membershipLiveness(coreCounted::get,
                                                     Set::of,
                                                     this::swimAliveOf,
                                                     _ -> false,
                                                     this::noneInFlight,
                                                     () -> 5,
                                                     _ -> Option.none());
    }

    private boolean swimAliveOf(NodeId node) {
        Option.option(atLivenessCheck.remove(node))
              .onPresent(Runnable::run);

        return swimAlive.get()
                        .contains(node);
    }

    private ClusterTopologyManagerRecord newCtm() {
        var snapshotSource = new GenerationSnapshotSource() {
            @Override
            public Option<MembershipView> currentMembershipView() {
                return snapshotView.get();
            }

            @Override
            public long observedRabiaTerm() {
                return 0L;
            }
        };
        var info = NodeInfo.nodeInfo(SELF,
                                     NodeAddress.nodeAddress("localhost", 5000).unwrap());
        var config = new TopologyConfig(SELF, 1, timeSpan(60).seconds(), timeSpan(1).seconds(), List.of(info));
        var router = MessageRouter.mutable();
        var observer = TopologyObserver.topologyObserver(config,
                                                         router,
                                                         snapshotSource,
                                                         TopologyObserver.NEVER_DECOMMISSIONED,
                                                         router).unwrap();
        var autoHeal = AutoHealConfig.autoHealConfig(timeSpan(1).millis(), timeSpan(150).millis()).unwrap();

        return ClusterTopologyManagerRecord.clusterTopologyManagerRecord(observer,
                                                                         new RecordingLifecycleManager(),
                                                                         autoHeal,
                                                                         DeploymentMap.deploymentMap(),
                                                                         snapshotSource,
                                                                         clusterConfig::get,
                                                                         _ -> Promise.success(List.of()),
                                                                         () -> ClusterPhase.NORMAL,
                                                                         Time::millis,
                                                                         DrainSink.synchronous(_ -> {},
                                                                                               _ -> {}),
                                                                         _ -> {},
                                                                         Option::none,
                                                                         Option::none,
                                                                         evidence(),
                                                                         new ActivationTenure(cell));
    }

    /// The placement reconciler of the worker chains: counts the passes that reach it, and answers each with the next scripted promise, or at once.
    private final class CountingReconciler implements CommunityPlacementReconciler {
        @Override
        public Promise<Unit> reconcile() {
            workerPasses.incrementAndGet();

            return Option.option(scriptedPasses.poll()).or(Promise::unitPromise);
        }

        @Override
        public Promise<Unit> requestRetirement(NodeId node, AetherValue.TopologyEntry expectedTopology) {
            return Promise.unitPromise();
        }

        @Override
        public Promise<Boolean> onDrainCompleted(NodeId sender, String operationId) {
            return Promise.success(false);
        }
    }

    /// Never provisions or terminates: activation only lists inventory through the interface defaults. It records every call that acts on one node's
    /// instance ([#acts]), answers the core inventory scripted by [#lendOrphan], and resolves every node to the default source, so a reap goes through
    /// `reapRetiredIn` as it does in production.
    private final class RecordingLifecycleManager implements NodeLifecycleManager {
        @Override
        public Promise<ActionResult> executeAction(NodeAction action) {
            return EnvironmentError.operationNotSupported("executeAction").promise();
        }

        @Override
        public Promise<InstanceInfo> provisionNode(ProvisionSpec spec) {
            return EnvironmentError.operationNotSupported("provisionNode").promise();
        }

        @Override
        public Promise<InstanceInfo> provisionNode(ProvisionSpec spec, String expectedBinding) {
            provisionCalls.incrementAndGet();

            return Option.option(pendingProvisions.poll()).or(() -> provisioned(spec));
        }

        private Promise<InstanceInfo> provisioned(ProvisionSpec spec) {
            return provisionable.get()
                   ? Promise.success(provisionedInstance(spec))
                   : EnvironmentError.operationNotSupported("provisionNode").promise();
        }

        @Override
        public Promise<InstanceInfo> instanceStatus(InstanceId instanceId, SourceName source) {
            statusReads.add(instanceId.value());

            return Option.option(scriptedStatuses.remove(instanceId.value())).or(() -> Causes.cause("test status unavailable").promise());
        }

        @Override
        public Promise<Unit> terminateNode(ReapTicket ticket, SourceName source) {
            return ticket.issue(() -> terminateNode(ticket.node(), source));
        }

        @Override
        public Promise<Unit> terminateNode(NodeId nodeId) {
            acts.add(nodeId);
            terminations.add(nodeId);

            return Option.option(scriptedTerminations.remove(nodeId)).or(Promise::unitPromise);
        }

        @Override
        public Promise<List<InstanceInfo>> instancesForNode(NodeId nodeId) {
            acts.add(nodeId);
            listings.add(nodeId);

            return nextListing(nodeId);
        }

        @Override
        public boolean holdsReservation(NodeId nodeId) {
            return !reservationFollowsReturns.get() || !capacityReturns.contains(nodeId);
        }

        @Override
        public boolean externalNode(NodeId nodeId) {
            return externalNodes.get()
                                .contains(nodeId);
        }

        @Override
        public Promise<Unit> releaseExternal(NodeId nodeId) {
            releases.add(nodeId);

            return Option.option(scriptedReleases.remove(nodeId)).or(Promise::unitPromise);
        }

        @Override
        public Promise<Unit> releaseAfterOperatorClear(NodeId nodeId, SourceName source) {
            if (capacityReturnFailsOnce.compareAndSet(true, false)) {
                return Causes.cause("test capacity return failure").promise();
            }

            capacityReturns.add(nodeId);

            return Promise.unitPromise();
        }

        @Override
        public Promise<List<InstanceInfo>> listInstances(Map<String, String> tagFilter) {
            return isCoreSweep(tagFilter)
                   ? Promise.success(coreListing())
                   : isWorkerListing(tagFilter)
                     ? workerListing()
                     : EnvironmentError.operationNotSupported("listInstances").promise();
        }

        private Promise<List<InstanceInfo>> workerListing() {
            workerListingCalls.incrementAndGet();

            return Option.option(pendingWorkerListings.poll()).or(() -> Promise.success(Option.option(workerInventories.poll()).or(List.of())));
        }

        @Override
        public Option<SourceName> sourceOf(NodeId nodeId) {
            return sourcelessNodes.get()
                                  .contains(nodeId)
                   ? Option.none()
                   : Option.some(SourceName.DEFAULT);
        }

        @Override
        public boolean isCloudManaged() {
            return false;
        }

        private static boolean isWorkerListing(Map<String, String> tagFilter) {
            return "worker".equals(tagFilter.get("aether-role"));
        }

        private static InstanceInfo provisionedInstance(ProvisionSpec spec) {
            return new InstanceInfo(new InstanceId("provisioned-" + spec.hashCode()),
                                    InstanceStatus.RUNNING,
                                    List.of(),
                                    InstanceType.ON_DEMAND,
                                    Map.of(),
                                    Option.none(),
                                    Option.none());
        }

        private static boolean isCoreSweep(Map<String, String> tagFilter) {
            return "core".equals(tagFilter.get("aether-role")) && !tagFilter.containsKey("aether-source");
        }
    }

    /// The waits of the world: Awaitility on real time; on the held clock the same condition, met by moving from timer to timer.
    private final class Wait {
        private final String alias;
        private Duration limit = Duration.ofSeconds(10);
        private Duration delay = Duration.ZERO;
        private Option<Duration> interval = Option.none();

        private Wait(String alias) {
            this.alias = alias;
        }

        Wait atMost(Duration value) {
            limit = value;

            return this;
        }

        Wait pollDelay(Duration value) {
            delay = value;

            return this;
        }

        Wait pollInterval(Duration value) {
            interval = Option.some(value);

            return this;
        }

        @Contract
        void until(BooleanSupplier condition) {
            heldTime.onPresent(time -> untilOnHeldClock(time, condition))
                    .onEmpty(() -> realWait().until(condition::getAsBoolean));
        }

        @Contract
        void untilAsserted(Runnable assertion) {
            heldTime.onPresent(time -> assertedOnHeldClock(time, assertion))
                    .onEmpty(() -> realWait().untilAsserted(assertion::run));
        }

        private ConditionFactory realWait() {
            var factory = Awaitility.await(alias)
                                    .atMost(limit)
                                    .pollDelay(delay);

            return interval.map(factory::pollInterval)
                           .or(factory);
        }

        @Contract
        private void untilOnHeldClock(ControlledTime time, BooleanSupplier condition) {
            time.advance(spanOf(delay));
            interval.onPresent(step -> pollOnHeldClock(time, condition, step))
                    .onEmpty(() -> assertThatCode(() -> time.until(condition, spanOf(limit))).as(alias)
                                                                                            .doesNotThrowAnyException());
        }

        /// A wait that names its poll interval may act in its condition, so the condition is read once per interval, as on real time.
        @Contract
        private void pollOnHeldClock(ControlledTime time, BooleanSupplier condition, Duration step) {
            for (var left = limit.dividedBy(step); left > 0; left--) {
                if (condition.getAsBoolean()) {
                    return;
                }

                time.advance(spanOf(step));
            }

            fail(alias + " did not hold within " + limit.toMillis() + " ms of the held clock");
        }

        @Contract
        private void assertedOnHeldClock(ControlledTime time, Runnable assertion) {
            time.advance(spanOf(delay));

            if (!holdsWithin(time, assertion)) {
                assertion.run();
            }
        }

        private boolean holdsWithin(ControlledTime time, Runnable assertion) {
            try {
                time.until(() -> passes(assertion), spanOf(limit));

                return true;
            } catch (AssertionError _) {
                return false;
            }
        }

        private boolean passes(Runnable assertion) {
            try {
                assertion.run();

                return true;
            } catch (AssertionError _) {
                return false;
            }
        }
    }

}
