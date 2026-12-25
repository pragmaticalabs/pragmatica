// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.node.assembly;

import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.Function;

import org.pragmatica.aether.deployment.DeploymentMap;
import org.pragmatica.aether.deployment.cluster.ClusterTopologyManager;
import org.pragmatica.aether.deployment.cluster.DrainReason;
import org.pragmatica.aether.deployment.cluster.MembershipLiveness;
import org.pragmatica.aether.deployment.membership.fsm.WorkerJoinDecision;
import org.pragmatica.aether.environment.AutoHealConfig;
import org.pragmatica.aether.slice.kvstore.AetherKey;
import org.pragmatica.aether.slice.kvstore.AetherValue.ClusterPhase;
import org.pragmatica.cluster.state.kvstore.KVCommand;
import org.pragmatica.consensus.ConsensusError;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.drain.AcceptId;
import org.pragmatica.consensus.net.NodeInfo;
import org.pragmatica.consensus.topology.TopologyConfig;
import org.pragmatica.consensus.topology.TopologyObserver;
import org.pragmatica.hlc.HlcTimestamp;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.utils.Causes;
import org.pragmatica.net.tcp.NodeAddress;
import org.pragmatica.utility.warning.OperatorWarning;
import org.pragmatica.utility.warning.OperatorWarningCode;
import org.pragmatica.utility.warning.OperatorWarningSink;

import org.awaitility.core.ConditionTimeoutException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import static org.pragmatica.aether.node.assembly.LedgerIssuerHarness.BOUND;
import static org.pragmatica.aether.node.assembly.LedgerIssuerHarness.queueTargets;
import static org.pragmatica.consensus.NodeId.nodeId;
import static org.pragmatica.lang.io.TimeSpan.timeSpan;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;


/// #3413 P11a G39 lane A (reds only): no orphan entries. Each red is one failure input of the ruling's clauses 1 to 3 (facts §7 paths 1, 7,
/// 3, 4); each has a control that differs from it only by the input and is GREEN at the head.
///
/// r1, r2 and r3 drive the events in PRODUCTION ORDER through the real `ClusterTopologyManager` over the real `TopologyDrains` and
/// `DrainLedgerWriter` (the ledger of [LedgerIssuerHarness]); the only substitute is the cluster apply seam the writer commits through
/// (`DrainLedgerWriter#apply`), which answers as consensus does: an `ApplyTimeout` after the step committed (r1), a step that did not
/// commit (r2's END), a step whose commit lands later (r3, the asynchronous commit production has and the harness's synchronous seam hides).
///
/// r4 is driven at `TopologyDrains` through its production entry (`request` and `clear`): production reaches a refused request only after
/// the attempt that holds the entry has left the manager's pending map (paths 1 and 7), so the manager cannot keep that attempt alive to
/// issue the later clear; the property is the map's own.
class DrainOrphanEntryRedsTest {
    private static final NodeId SELF = nodeId("node-self").unwrap();
    private static final NodeId TARGET = nodeId("node-d").unwrap();
    private static final HlcTimestamp HLC = new HlcTimestamp(HlcTimestamp.pack(1L, 0), SELF);
    private static final String CANCELLED = OperatorWarningCode.NODE_DRAIN_CANCELLED_REJOINED.code();
    private static final Duration LONG_ENOUGH = Duration.ofSeconds(8);

    private final LedgerIssuerHarness h = LedgerIssuerHarness.withBriefDrainWindow();
    private final AtomicInteger applyCalls = new AtomicInteger();
    private final AtomicBoolean refuseReap = new AtomicBoolean(false);
    private final CopyOnWriteArrayList<NodeId> refusalsAsked = new CopyOnWriteArrayList<>();
    private final CopyOnWriteArrayList<String> raised = new CopyOnWriteArrayList<>();
    private final AtomicReference<List<KVCommand<AetherKey>>> deferredCommands = new AtomicReference<>();
    private final Promise<List<Object>> deferredAnswer = Promise.promise();
    private ClusterTopologyManager ctm;

    @AfterEach
    void tearDown() {
        if (ctm != null) {
            ctm.deactivate();
        }
    }

    // ---- r1 (§7 path 1): the final ApplyTimeout of an ACCEPT that committed ----
    /// Red when: the ACCEPT of a manager drain committed and answered a final `ApplyTimeout` (outcome unknown, `drainNode` does not retry),
    /// the manager forgot the attempt, and the entry it opened refuses every later `drainNode` of the live node.
    @Test
    void r1_finalApplyTimeoutOfACommittedAccept_thenANewDrainNode_iseventuallyAccepted() {
        start(AutoHealConfig.DEFAULT, committedThenTimedOut());
        var first = ctm.drainNode(TARGET, DrainReason.OPERATOR_COMMAND).await(BOUND);

        assertThat(first.isFailure()).as("instrument: the first drainNode answered the ApplyTimeout").isTrue();
        assertThat(queueTargets(h.ledger())).as("instrument: the timed-out ACCEPT did commit").containsExactly(TARGET);
        var last = new AtomicReference<Result<Unit>>();

        assertThat(within(LONG_ENOUGH,
                          () -> acceptedNow(last))).as("r1 (G39 path 1): a new drainNode of the live node must eventually be accepted, "
                                                      + "the entry of the timed-out ACCEPT is left to the DEAD edge; every answer in " + LONG_ENOUGH
                                                      + " was refused, last: " + last.get()
                                                      + "; ledger " + queueTargets(h.ledger()))
                  .isTrue();
    }

    /// Control: the same final `ApplyTimeout`, but the ACCEPT did not commit: nothing was written, and a new `drainNode` is accepted.
    @Test
    void r1Control_finalApplyTimeoutOfAnAcceptThatDidNotCommit_thenANewDrainNode_isAccepted() {
        start(AutoHealConfig.DEFAULT, timedOutBeforeCommit());
        var first = ctm.drainNode(TARGET, DrainReason.OPERATOR_COMMAND).await(BOUND);

        assertThat(first.isFailure()).as("instrument: the first drainNode answered the ApplyTimeout").isTrue();
        assertThat(queueTargets(h.ledger())).as("instrument: the timed-out ACCEPT did not commit").isEmpty();
        var last = new AtomicReference<Result<Unit>>();

        assertThat(within(LONG_ENOUGH,
                          () -> acceptedNow(last))).as("control: a new drainNode is accepted, last: " + last.get())
                  .isTrue();
    }

    // ---- r2 (§7 path 7): the END at grace expiry fails ----
    /// Red when: the grace of an accepted drain expires, the reap is refused, the END that clears the entry does not commit, and no live
    /// attempt remains to end it (the entry stays until the DEAD edge).
    @Test
    void r2_endFailsAtGraceExpiry_theEntryStillEnds() {
        start(AutoHealConfig.DEFAULT.withProvisioningTimeout(timeSpan(3).seconds()),
              secondTransactionDoesNotCommit());
        acceptedAndExpired();
        assertThat(applyCalls.get()).as("instrument: the END was submitted (ACCEPT and END)").isEqualTo(2);
        assertThat(queueTargets(h.ledger())).as("instrument: the failed END left the entry open")
                  .containsExactly(TARGET);
        assertThat(within(LONG_ENOUGH,
                          () -> queueTargets(h.ledger()).isEmpty())).as("r2 (G39 path 7): the entry must still end after the END failed at grace expiry; "
                                                                       + "ledger still holds " + queueTargets(h.ledger())
                                                                       + " after " + LONG_ENOUGH)
                  .isTrue();
    }

    /// Control: the same expiry with an END that commits: the entry ends.
    @Test
    void r2Control_endCommitsAtGraceExpiry_theEntryEnds() {
        start(AutoHealConfig.DEFAULT.withProvisioningTimeout(timeSpan(3).seconds()),
              counting());
        acceptedAndExpired();
        assertThat(within(LONG_ENOUGH,
                          () -> queueTargets(h.ledger()).isEmpty())).as("control: the END committed, ledger holds " + queueTargets(h.ledger()))
                  .isTrue();
    }

    private void acceptedAndExpired() {
        // the refusal is also asked when `drainNode` decides (the retirement table), so it is switched on only once the attempt is accepted
        assertThat(ctm.drainNode(TARGET, DrainReason.OPERATOR_COMMAND).await(BOUND).isSuccess()).as("instrument: the attempt was accepted")
                  .isTrue();
        refuseReap.set(true);
        // the expiry is seen at its effect: the END the clear submits (a refusal asked by `drainNode` itself is not recorded)
        await().atMost(Duration.ofSeconds(15)).until(() -> applyCalls.get() >= 2);
        // `graceTerminate` holds the manager's monitor from the refusal check to the clear; taking it here waits for the clear.
        synchronized (ctm) {
            assertThat(refusalsAsked).as("instrument: the grace expired and the reap was refused").isNotEmpty();
        }
    }

    // ---- r3 (§7 path 3): END(id) answered while ACCEPT(id) is in flight ----
    /// Red when: the pending drain is cancelled (the node joined again) while its ACCEPT is submitted and not yet committed; the cancel's
    /// END reads the ledger before the ACCEPT's commit, answers "nothing to end", and the ACCEPT then commits an entry no attempt owns.
    @Test
    void r3_endAnsweredWhileTheAcceptIsInFlight_noAcceptCommitsAfterIt() {
        start(AutoHealConfig.DEFAULT, firstCommitIsDeferred());
        var drain = ctm.drainNode(TARGET, DrainReason.OPERATOR_COMMAND);

        await().atMost(Duration.ofSeconds(5)).until(() -> deferredCommands.get() != null);
        join();
        await().atMost(Duration.ofSeconds(5)).until(() -> raised.contains(CANCELLED));
        assertThat(queueTargets(h.ledger())).as("instrument: the ACCEPT has not committed when the cancel's END answered")
                  .isEmpty();
        await().pollDelay(Duration.ofMillis(500)).atMost(Duration.ofSeconds(5))
               .untilAsserted(() -> assertThat(applyCalls.get()).as("r3 (G39 path 1 release rule): no END is submitted while the ACCEPT is unanswered; "
                                                                    + "the END runs after the ACCEPT answers, never in flight")
                                                                .isEqualTo(1));
        deferredAnswer.resolve(h.applier().apply(deferredCommands.get()).await(BOUND));
        drain.await(BOUND);
        assertThat(queueTargets(h.ledger())).as("r3 (G39 path 3): END(id) was answered by the cancel while ACCEPT(id) was in flight, "
                                               + "and ACCEPT(id) committed after it; the ledger holds an entry no attempt can end")
                  .isEmpty();
    }

    /// Control: the same cancel after the ACCEPT committed: the END commits and ends the entry.
    @Test
    void r3Control_endAfterTheAcceptCommitted_endsTheEntry() {
        start(AutoHealConfig.DEFAULT, firstCommitIsDeferred());
        var drain = ctm.drainNode(TARGET, DrainReason.OPERATOR_COMMAND);

        await().atMost(Duration.ofSeconds(5)).until(() -> deferredCommands.get() != null);
        deferredAnswer.resolve(h.applier().apply(deferredCommands.get()).await(BOUND));
        drain.await(BOUND);
        assertThat(queueTargets(h.ledger())).as("instrument: the ACCEPT committed before the cancel")
                  .containsExactly(TARGET);
        join();
        await().atMost(Duration.ofSeconds(5)).until(() -> raised.contains(CANCELLED));
        assertThat(queueTargets(h.ledger())).as("control: the cancel's END ended the committed entry").isEmpty();
    }

    // ---- r4 (§7 path 4): a refused request records nothing ----
    /// Red when: an attempt the ledger refused (an entry of another attempt is open) replaces the id `TopologyDrains` holds for the target,
    /// so the later clear names the refused attempt and ends nothing.
    @Test
    void r4_refusedRequest_leavesTheAttemptMapUnchanged_aLaterClearEndsTheOriginalEntry() {
        var worker = nodeId("worker-d").unwrap();
        var drains = h.topologyDrains();
        var original = LedgerIssuerHarness.freshAttempt();
        var refused = LedgerIssuerHarness.freshAttempt();

        h.admitted(worker, 7L);
        assertThat(drains.request(worker, original).await(BOUND).isSuccess()).as("instrument: the original attempt opened the entry")
                  .isTrue();
        assertThat(drains.request(worker, refused).await(BOUND).isFailure()).as("instrument: the second attempt is refused")
                  .isTrue();
        assertThat(queueTargets(h.ledger())).as("instrument: the refusal left the original entry")
                  .containsExactly(worker);
        var before = h.ledgerTransactions();

        drains.clear(worker);
        assertThat(h.ledgerTransactions() - before).as("r4 (G39 clause 3): the refused request recorded nothing held, so the clear issues one END, "
                                                       + "for the original attempt only")
                  .isEqualTo(1);
        assertThat(queueTargets(h.ledger())).as("r4 (G39 path 4): a refused request replaced the held attempt id, so the later clear ended nothing; "
                                               + "the original entry stays")
                  .isEmpty();
    }

    /// Control: the same clear with no refused request between: it ends the original entry.
    @Test
    void r4Control_clearWithNoRefusedRequest_endsTheOriginalEntry() {
        var worker = nodeId("worker-d").unwrap();
        var drains = h.topologyDrains();

        h.admitted(worker, 7L);
        assertThat(drains.request(worker,
                                  LedgerIssuerHarness.freshAttempt()).await(BOUND).isSuccess()).as("instrument: the attempt opened the entry")
                  .isTrue();
        drains.clear(worker);
        assertThat(queueTargets(h.ledger())).as("control: the clear ended the entry").isEmpty();
    }

    // ---- r5 (G39.2a): an ACCEPT of unknown outcome lands after its END answered "nothing to end" ----
    /// Red when: the ACCEPT of an attempt answered a final `ApplyTimeout` without having committed, the END of the attempt (issued after
    /// [TopologyDrains#RETRY_DELAY]) found nothing to end, and the ACCEPT then commits: it must be refused inside the committed step, so
    /// the ledger holds no entry no attempt can end.
    @Test
    void r5_acceptOfUnknownOutcomeLandsAfterItsEnd_isRefusedAndTheLedgerHoldsNoEntry() {
        var worker = nodeId("worker-d").unwrap();
        var drains = lateAcceptDrains(worker);
        var attempt = LedgerIssuerHarness.freshAttempt();

        assertThat(drains.request(worker, attempt).await(BOUND).isFailure()).as("instrument: the ACCEPT answered the ApplyTimeout")
                  .isTrue();
        assertThat(deferredCommands.get()).as("instrument: the ACCEPT's transaction was submitted").isNotNull();
        assertThat(queueTargets(h.ledger())).as("instrument: the ACCEPT has not committed").isEmpty();
        // the END is issued after the retry delay; it finds nothing to end and commits its marker (G39.2a). The premise is that END(id) has
        // ANSWERED: the seam seeing a second call only means the END was submitted, and landing the ACCEPT while the END is still in flight
        // lets the END end the entry afterwards (r5Control's order), so the ledger read below would race the END.
        assertThat(within(LONG_ENOUGH, () -> markerRecorded(worker))).as("instrument: END(id) answered, its marker is in the ledger").isTrue();
        h.applier().apply(deferredCommands.get()).await(BOUND);
        assertThat(queueTargets(h.ledger())).as("r5 (G39.2a): the late ACCEPT(id) committed after END(id) answered; the ledger holds an entry no attempt can end")
                  .isEmpty();
    }

    /// Control: the same unknown outcome, but the ACCEPT commits BEFORE the END: the END ends the entry.
    @Test
    void r5Control_acceptOfUnknownOutcomeLandsBeforeItsEnd_theEndEndsTheEntry() {
        var worker = nodeId("worker-d").unwrap();
        var drains = lateAcceptDrains(worker);

        assertThat(drains.request(worker,
                                  LedgerIssuerHarness.freshAttempt()).await(BOUND).isFailure()).as("instrument: the ACCEPT answered the ApplyTimeout")
                  .isTrue();
        h.applier().apply(deferredCommands.get()).await(BOUND);
        assertThat(queueTargets(h.ledger())).as("instrument: the ACCEPT committed").containsExactly(worker);
        assertThat(within(LONG_ENOUGH,
                          () -> queueTargets(h.ledger()).isEmpty())).as("control: the END ended the committed entry, ledger holds " + queueTargets(h.ledger()))
                  .isTrue();
    }

    private TopologyDrains lateAcceptDrains(NodeId worker) {
        var writer = DrainLedgerWriter.drainLedgerWriter(h::ledger,
                                                         () -> Option.some(LedgerIssuerHarness.LEADER),
                                                         firstTransactionTimesOutAndLandsLater(),
                                                         h.tokens,
                                                         h.registry,
                                                         h.membership());

        h.admitted(worker, 7L);

        return h.topologyDrainsOver(writer);
    }

    /// The first transaction (the ACCEPT) answers a final `ApplyTimeout` and is kept: the test lands it later, as consensus may. Later ones commit.
    private Function<List<KVCommand<AetherKey>>, Promise<List<Object>>> firstTransactionTimesOutAndLandsLater() {
        return commands -> applyCalls.getAndIncrement() == 0
                           ? timeOutAndKeep(commands)
                           : h.applier()
                              .apply(commands);
    }

    private Promise<List<Object>> timeOutAndKeep(List<KVCommand<AetherKey>> commands) {
        deferredCommands.set(commands);

        return new ConsensusError.ApplyTimeout(1000L).promise();
    }

    // ---- the manager over the real drain wiring, and the apply seams ----
    private void start(AutoHealConfig config, Function<List<KVCommand<AetherKey>>, Promise<List<Object>>> apply) {
        var writer = DrainLedgerWriter.drainLedgerWriter(h::ledger,
                                                         () -> Option.some(LedgerIssuerHarness.LEADER),
                                                         apply,
                                                         h.tokens,
                                                         h.registry,
                                                         h.membership());
        var drains = h.topologyDrainsOver(writer);

        h.admitted(TARGET, 7L);
        ctm = manager(config, drains);
        ctm.setRetirementRefusal(this::reapRefusal);
        ctm.setOperatorWarningSink(OperatorWarningSink.handingOffTo(this::record));
        ctm.activate();
    }

    private Option<String> reapRefusal(NodeId id) {
        return refuseReap.get()
               ? refused(id)
               : Option.none();
    }

    private Option<String> refused(NodeId id) {
        refusalsAsked.add(id);

        return Option.some("#3413 G39 test: reap refused");
    }

    private void record(OperatorWarning warning) {
        raised.add(warning.code().code());
    }

    private void join() {
        ctm.onWorkerJoin(WorkerJoinDecision.workerJoinDecision(TARGET, "worker", HLC));
    }

    private boolean acceptedNow(AtomicReference<Result<Unit>> last) {
        last.set(ctm.drainNode(TARGET, DrainReason.OPERATOR_COMMAND).await(BOUND));

        return last.get()
                   .isSuccess();
    }

    private boolean markerRecorded(NodeId target) {
        return h.ledger()
                .map(ledger -> ledger.endedAttempts()
                                     .stream()
                                     .anyMatch(marker -> marker.target()
                                                               .equals(target)))
                .or(false);
    }

    private static boolean within(Duration window, BooleanSupplier condition) {
        try {
            await().atMost(window).until(condition::getAsBoolean);

            return true;
        } catch (ConditionTimeoutException _) {
            return false;
        }
    }

    /// Every ledger transaction commits; they are counted.
    private Function<List<KVCommand<AetherKey>>, Promise<List<Object>>> counting() {
        return commands -> {
            applyCalls.incrementAndGet();

            return h.applier()
                    .apply(commands);
        };
    }

    /// The first ledger transaction commits and then the seam answers a final `ApplyTimeout`; the rest commit.
    private Function<List<KVCommand<AetherKey>>, Promise<List<Object>>> committedThenTimedOut() {
        return commands -> applyCalls.getAndIncrement() == 0
                           ? commitThenTimeOut(commands)
                           : h.applier()
                              .apply(commands);
    }

    private Promise<List<Object>> commitThenTimeOut(List<KVCommand<AetherKey>> commands) {
        h.applier().apply(commands).await(BOUND);

        return new ConsensusError.ApplyTimeout(1000L).promise();
    }

    /// The first ledger transaction answers `ApplyTimeout` without committing; the rest commit.
    private Function<List<KVCommand<AetherKey>>, Promise<List<Object>>> timedOutBeforeCommit() {
        return commands -> applyCalls.getAndIncrement() == 0
                           ? new ConsensusError.ApplyTimeout(1000L).<List<Object>> promise()
                           : h.applier()
                              .apply(commands);
    }

    /// The first transaction (the ACCEPT) commits; the second (the END) does not commit; later ones commit.
    private Function<List<KVCommand<AetherKey>>, Promise<List<Object>>> secondTransactionDoesNotCommit() {
        return commands -> applyCalls.getAndIncrement() == 1
                           ? Causes.cause("#3413 G39 test: the END did not commit").<List<Object>> promise()
                           : h.applier()
                              .apply(commands);
    }

    /// The first transaction (the ACCEPT) is accepted by the seam and its commit lands when the test resolves [#deferredAnswer]: the
    /// asynchronous commit of production. Later transactions commit at once.
    private Function<List<KVCommand<AetherKey>>, Promise<List<Object>>> firstCommitIsDeferred() {
        return commands -> applyCalls.getAndIncrement() == 0
                           ? defer(commands)
                           : h.applier()
                              .apply(commands);
    }

    private Promise<List<Object>> defer(List<KVCommand<AetherKey>> commands) {
        deferredCommands.set(commands);

        return deferredAnswer;
    }

    private ClusterTopologyManager manager(AutoHealConfig autoHeal, TopologyDrains drains) {
        var self = NodeInfo.nodeInfo(SELF,
                                     NodeAddress.nodeAddress("localhost", 5000).unwrap());
        var peer = NodeInfo.nodeInfo(nodeId("node-a").unwrap(),
                                     NodeAddress.nodeAddress("localhost", 5001).unwrap());
        var config = new TopologyConfig(SELF, 5, timeSpan(60).seconds(), timeSpan(1).seconds(), List.of(self, peer));
        var snapshots = new DrainEntryOwnershipTest.EmptySnapshotSource();
        var router = DrainEntryOwnershipTest.quietRouter();
        var observer = TopologyObserver.topologyObserver(config,
                                                         router,
                                                         snapshots,
                                                         TopologyObserver.NEVER_DECOMMISSIONED,
                                                         router)
                                       .unwrap();
        var liveness = MembershipLiveness.membershipLiveness(Set::of,
                                                             Set::of,
                                                             _ -> false,
                                                             _ -> false,
                                                             Set::of,
                                                             () -> 5,
                                                             _ -> Option.none());

        return ClusterTopologyManager.clusterTopologyManager(observer,
                                                             new DrainEntryOwnershipTest.SwitchableLifecycle(new AtomicBoolean(false)),
                                                             autoHeal,
                                                             DeploymentMap.deploymentMap(),
                                                             snapshots,
                                                             DrainEntryOwnershipTest::clusterConfig,
                                                             _ -> Promise.success(List.of()),
                                                             () -> ClusterPhase.NORMAL,
                                                             drains.sink(_ -> {}),
                                                             drains::clear,
                                                             Option::none,
                                                             liveness);
    }
}
