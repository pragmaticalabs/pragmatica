// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.node.assembly;

import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiConsumer;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;
import java.util.stream.Stream;

import org.pragmatica.aether.deployment.DeploymentMap;
import org.pragmatica.aether.deployment.cluster.ClusterTopologyManager;
import org.pragmatica.aether.deployment.cluster.DrainGate;
import org.pragmatica.aether.deployment.cluster.DrainReason;
import org.pragmatica.aether.deployment.cluster.DrainSink;
import org.pragmatica.aether.deployment.cluster.MembershipLiveness;
import org.pragmatica.aether.environment.AutoHealConfig;
import org.pragmatica.aether.slice.kvstore.AetherValue.ClusterPhase;
import org.pragmatica.aether.slice.kvstore.AetherValue.DrainLedger;
import org.pragmatica.aether.slice.kvstore.DrainLedgerTransitions.Refusal;
import org.pragmatica.cluster.state.kvstore.LeaderValue;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.drain.AcceptId;
import org.pragmatica.consensus.drain.EndedAttempt;
import org.pragmatica.consensus.drain.OpenDrain;
import org.pragmatica.consensus.net.NodeInfo;
import org.pragmatica.consensus.topology.TopologyConfig;
import org.pragmatica.consensus.topology.TopologyObserver;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.io.TimeSpan;
import org.pragmatica.lang.utils.SharedScheduler;
import org.pragmatica.net.tcp.NodeAddress;

import org.awaitility.core.ConditionTimeoutException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import static org.pragmatica.aether.node.assembly.LedgerIssuerHarness.A;
import static org.pragmatica.aether.node.assembly.LedgerIssuerHarness.BOUND;
import static org.pragmatica.aether.node.assembly.LedgerIssuerHarness.queueTargets;
import static org.pragmatica.consensus.NodeId.nodeId;
import static org.pragmatica.lang.io.TimeSpan.timeSpan;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/// #3413 G45 lane A (reds first): the one dead-life reconciler. The invariant (G45): while this node holds drain-writer authority, for every member
/// observed Dead with terminal life L the committed ledger's `deadLives` holds a life at or above L for that member, whether or not an entry of it is
/// open (G44 F1), and every path that feeds that fact (the activation, every DEAD edge) is ONE retry keyed by (target, life), which ends with the
/// tenure or the authority. Each red below is an input of the ruling's failure list: P1 (M1: a death in a leaderless window with no open entry),
/// P2 (M2: the leader's own DEAD-edge Gone lost every compare-and-set), the deactivate and the authority loss of a retry in flight, and the one retry
/// per (target, life). Each control differs from its red by the one input. Driven in PRODUCTION ORDER over the one [LedgerIssuerHarness] ledger, the
/// production writer, roster, topology manager and membership state machine, as `DrainLeaderChangeRedsTest` is; the interleaving of M3 is in
/// `DrainDeadLifeSingleReadRedsTest`.
class DrainDeadLifeReconcilerRedsTest {
    private static final NodeId SELF = nodeId("node-self").unwrap();
    private static final NodeId TARGET = nodeId("node-d").unwrap();
    private static final long TOKEN = 7L;
    private static final Duration LONG_ENOUGH = Duration.ofSeconds(8);
    private static final Duration SETTLE = Duration.ofMillis(300);

    private final LedgerIssuerHarness h = new LedgerIssuerHarness();
    private final AtomicReference<Option<LeaderValue>> oldAuthority = new AtomicReference<>(Option.some(LedgerIssuerHarness.LEADER));
    private final AtomicBoolean contending = new AtomicBoolean(false);
    private final AtomicInteger attempts = new AtomicInteger();
    /// The retries of a test that decides an absence run on this clock (see [#onTheManualClock]); every other test retries on the production clock.
    private final ManualRetryClock clock = new ManualRetryClock();
    private BiConsumer<Runnable, TimeSpan> retryClock = SharedScheduler::schedule;

    private ClusterTopologyManager oldLeader;
    private ClusterTopologyManager nextLeader;
    private DrainLedgerWriter oldWriter;
    private long targetLife;

    @AfterEach
    void tearDown() {
        contending.set(false);
        if (oldLeader != null) {
            oldLeader.deactivate();
        }
        if (nextLeader != null) {
            nextLeader.deactivate();
        }
    }

    /// P1 red (M1): the target dies while NO node holds the authority (the edge's Gone is `NotActive` everywhere) and no entry of it is open. The next
    /// leader activates: the activation re-derives only targets with an open entry, so the dead life is never recorded, and an ACCEPT of that dead
    /// life opens an entry. G45: every Dead member's life is committed, so the ACCEPT of the dead life is `TargetGone`.
    @Test
    void p1_leaderlessDeathWithNoEntry_thenActivation_acceptOfTheDeadLife_isTargetGone() {
        diedWithNoEntry(Option.none());
        nextLeader = leaderOver(() -> Option.some(LedgerIssuerHarness.LEADER));

        var result = acceptOfTheDeadLife();

        assertThat(isTargetGone(result)).as("G45 P1: ACCEPT of dead life " + targetLife + " answered " + result + ", ledger queue "
                                            + queueTargets(h.ledger()) + ": the activation recorded no dead life of a member with no open entry")
                  .isTrue();
    }

    /// Control P1: the same death and no entry with the authority held at the edge (G44 F1): the edge's Gone commits the dead life, the ACCEPT is `TargetGone`.
    @Test
    void p1_control_deathWithNoEntryAndAuthorityAtTheEdge_acceptOfTheDeadLife_isTargetGone() {
        diedWithNoEntry(Option.some(LedgerIssuerHarness.LEADER));
        nextLeader = leaderOver(() -> Option.some(LedgerIssuerHarness.LEADER));

        var result = acceptOfTheDeadLife();

        assertThat(isTargetGone(result)).as("control P1: answered " + result).isTrue();
    }

    /// P2 red (M2): the leader holds the authority and the entry is open; the DEAD edge's Gone loses every compare-and-set of its one call (`Contended`),
    /// and then the ledger is quiet. G45: the edge feeds the reconciler, which retries until the life is committed, so the entry ends.
    @Test
    void p2_deadEdgeOnTheLeader_contendedOnce_theEntryEnds() {
        openedUnderTheOldLeader();
        contendOneCall();
        var before = h.ledgerTransactions();

        deadEdgeOnTheLeader();

        assertThat(within(LONG_ENOUGH,
                          () -> queueTargets(h.ledger()).isEmpty())).as("G45 P2: Contended DEAD-edge Gone on the leader, never retried; ledger still holds "
                                                                       + queueTargets(h.ledger()) + " after " + LONG_ENOUGH + ", transactions "
                                                                       + before + " -> " + h.ledgerTransactions())
                  .isTrue();
    }

    /// Control P2: the same DEAD edge on the leader with no contention: the entry ends.
    @Test
    void p2_control_deadEdgeOnTheLeader_uncontended_theEntryEnds() {
        openedUnderTheOldLeader();

        deadEdgeOnTheLeader();

        assertThat(within(LONG_ENOUGH,
                          () -> queueTargets(h.ledger()).isEmpty())).as("control P2: ledger holds " + queueTargets(h.ledger()))
                  .isTrue();
    }

    /// Deactivate mid-retry red: the leader's DEAD-edge Gone keeps losing, so a retry is in flight (instrument: its tick wrote more commit attempts than
    /// one call makes, which is also the positive control: a tick before the deactivate writes); the manager then deactivates, and no ledger write may
    /// follow (G45: the retry ends with the tenure). The retry runs on the test's clock: the tick after the deactivate is run by the test (instrument:
    /// it ran), so the absence is decided by that tick and not by a delay.
    @Test
    void deactivateMidRetry_ofTheLeadersDeadEdgeGone_noLedgerWriteFollows() {
        var before = retryInFlightOnTheLeader("G45 deactivate-mid-retry");

        oldLeader.deactivate();
        var written = h.ledgerTransactions();

        assertThat(clock.runDue()).as("instrument: the retry's tick ran after the deactivate").isEqualTo(1);
        assertThat(h.ledgerTransactions()).as("G45: a ledger write followed the deactivate (transactions " + before + " -> " + written + " at the deactivate)")
                  .isEqualTo(written);
    }

    /// Authority loss mid-retry red: as above, but the authority ends (the committed leader changes) without the manager's deactivate. The retry's
    /// next step finds `NotActive`, and no ledger write may follow (G45: `NotActive` ends the retry on a node that is not the writer). The tick after
    /// the loss is run by the test (instrument: it ran; the positive control is the tick before the loss, which wrote).
    @Test
    void authorityLostMidRetry_ofTheLeadersDeadEdgeGone_noLedgerWriteFollows() {
        var before = retryInFlightOnTheLeader("G45 authority-loss-mid-retry");

        oldAuthority.set(Option.none());
        var written = h.ledgerTransactions();

        assertThat(clock.runDue()).as("instrument: the retry's tick ran after the loss of the authority").isEqualTo(1);
        assertThat(h.ledgerTransactions()).as("G45: a ledger write followed the loss of the authority (transactions " + before + " -> " + written + ")")
                  .isEqualTo(written);
    }

    /// One retry per (target, life) red: the activation's Gone of the dead target keeps losing, so its retry is in flight (instrument: a second burst of
    /// commit attempts, the second burst's last transaction being the named event the quiet starts at); the same life's DEAD edge then reaches the same
    /// writer. G45: the edge and the activation are the same path keyed by (target, life), so the edge joins the retry in flight and issues no attempt of
    /// its own. The retry runs on the test's clock: no tick arrives unless the test runs it, so an attempt counted when `clearEndedLife` returns is the
    /// edge's own (an attempt of the edge's own runs synchronously on its caller).
    @Test
    void oneRetryPerTargetAndLife_aDeadEdgeOfTheLifeAlreadyBeingRetried_issuesNoAttemptOfItsOwn() {
        var writer = retryOfTheActivationInFlight();
        var quiet = h.ledgerTransactions();

        writer.clearEndedLife(TARGET, targetLife);

        assertThat(h.ledgerTransactions()).as("G45: the DEAD edge of a life whose Gone is already being retried issued its own attempt (transactions "
                                              + quiet + " -> " + h.ledgerTransactions() + "): two retries of one (target, life)")
                  .isEqualTo(quiet);
    }

    /// Control: the same retry in flight and NO edge: nothing is issued at the quiet (the red's attempt is the edge's), and the retry's own next tick
    /// then runs (positive control: the quiet is the gap between the retry's ticks, not a dead retry).
    @Test
    void oneRetryPerTargetAndLife_control_noEdge_onlyTheRetrysOwnTickFollows() {
        retryOfTheActivationInFlight();
        var quiet = h.ledgerTransactions();

        assertThat(clock.runDue()).as("control: the retry's own next tick ran").isEqualTo(1);
        assertThat(h.ledgerTransactions()).as("control: the retry's own next tick wrote (transactions " + quiet + " -> " + h.ledgerTransactions() + ")")
                  .isGreaterThan(quiet);
    }

    /// G45.2 W red: the manager activates while the writer reads `NotActive` (the window before it sees the leader's authority), the target dies after
    /// the activation's membership read, and the authority then arrives. The tenure is current at the edge, so the edge is admitted and its retry
    /// commits the dead life once the authority is there; gated on the committed LeaderValue (which the edge found absent) nothing feeds it, and the
    /// dead life is never committed in this tenure.
    @Test
    void tenure_deathAfterTheActivation_whileTheWriterReadsNotActive_theDeadLifeIsCommittedOnceTheAuthorityArrives() {
        activatedWhileTheWriterReadsNotActive();
        deadEdgeOnTheLeader();
        assertThat(h.fsm.memberStates()).as("instrument: the target is DEAD").containsEntry(TARGET, "Dead");
        oldAuthority.set(Option.some(LedgerIssuerHarness.LEADER));

        assertThat(within(LONG_ENOUGH, this::deadLifeCommitted)).as("G45.2 W: dead life " + targetLife + " not committed within " + LONG_ENOUGH
                                                                    + " after the authority arrived, the edge having come in the tenure; deadLives "
                                                                    + h.ledger().map(DrainLedger::deadLives))
                  .isTrue();
    }

    /// Control W: the same activation and death, the authority visible BEFORE the edge: the dead life is committed. The red differs by the order only.
    @Test
    void tenure_control_authorityBeforeTheEdge_theDeadLifeIsCommitted() {
        activatedWhileTheWriterReadsNotActive();
        oldAuthority.set(Option.some(LedgerIssuerHarness.LEADER));
        deadEdgeOnTheLeader();
        assertThat(h.fsm.memberStates()).as("instrument: the target is DEAD").containsEntry(TARGET, "Dead");

        assertThat(within(LONG_ENOUGH, this::deadLifeCommitted)).as("control W: deadLives " + h.ledger().map(DrainLedger::deadLives)).isTrue();
    }

    /// G45.2 F red: a node whose manager holds no tenure (a follower, or a deposed leader) still sees the committed LeaderValue; a DEAD edge reaches its
    /// writer. The edge is admitted by the tenure and by nothing else, so it issues no attempt; gated on the committed LeaderValue the node attempts
    /// (and commits) a terminal fact it has no tenure to write.
    @Test
    void tenure_deadEdgeOnANodeWithNoTenure_issuesNoAttempt() {
        h.admitted(TARGET, TOKEN);
        targetLife = h.registry.incarnationOf(TARGET);
        oldWriter = countingWriterOf(oldAuthority::get);
        nextLeader = manager(h.topologyDrainsOver(oldWriter));
        deadEdgeOnTheLeader();
        assertThat(h.fsm.memberStates()).as("instrument: the target is DEAD").containsEntry(TARGET, "Dead");
        pause(SETTLE);

        assertThat(attempts.get()).as("G45.2 F: the DEAD edge of a node with no tenure issued attempts (commit attempts of the writer); dead life committed: "
                                      + deadLifeCommitted())
                  .isZero();
    }

    /// Control F: the same node and edge with the manager ACTIVATED (the tenure current): the edge issues an attempt, so the red's zero is the missing
    /// tenure and the counter does count an attempt.
    @Test
    void tenure_control_deadEdgeOnANodeWithATenure_issuesAnAttempt() {
        h.admitted(TARGET, TOKEN);
        targetLife = h.registry.incarnationOf(TARGET);
        oldWriter = countingWriterOf(oldAuthority::get);
        nextLeader = manager(h.topologyDrainsOver(oldWriter));
        activate(nextLeader);
        deadEdgeOnTheLeader();

        assertThat(within(LONG_ENOUGH, this::deadLifeCommitted)).as("control F: attempts " + attempts.get()).isTrue();
        assertThat(attempts.get()).as("control F: the edge issued an attempt").isPositive();
    }

    /// G45.2 S red: the manager's monitored half of `activate()` ran and a `deactivate` came in before the sink's half (the feed of every dead life,
    /// run after the monitor is released). The feed belongs to the tenure that ended, so it issues no attempt; taking its stamp at the feed (after the
    /// deactivate) instead of from the first half makes it a fresh tenure's attempt, which commits the dead life although no tenure holds it.
    @Test
    void tenure_deactivateBetweenTheTwoHalvesOfActivate_theSinkFeedIssuesNoAttempt() {
        betweenTheHalves(() -> nextLeader.deactivate());
        pause(SETTLE);

        assertThat(attempts.get()).as("G45.2 S: the sink's half of an activation whose tenure had ended issued attempts (commit attempts of the writer); dead life committed: "
                                      + deadLifeCommitted())
                  .isZero();
    }

    /// Control S: the same activation with nothing between the halves: the feed commits the dead life, so the red's silence is the deactivate.
    @Test
    void tenure_control_nothingBetweenTheTwoHalvesOfActivate_theSinkFeedCommitsTheDeadLife() {
        betweenTheHalves(DrainDeadLifeReconcilerRedsTest::nothingBetweenTheHalves);

        assertThat(within(LONG_ENOUGH, this::deadLifeCommitted)).as("control S: attempts " + attempts.get()).isTrue();
    }

    /// G45.2 T red: between the halves the manager deactivates and activates again (a second tenure), whose own feed commits the dead life; the first
    /// tenure's late sink half then runs. It carries the first tenure's stamp, which is stale, so it is dropped and issues no attempt; with a stamp
    /// taken at the feed it is an attempt of the second tenure and runs again after the second tenure's commit.
    @Test
    void tenure_anAttemptOfAnEarlierTenure_afterTheReactivation_isDropped() {
        var attemptsAtTheLateFeed = new AtomicInteger(-1);

        betweenTheHalves(() -> reactivatedAndCommitted(attemptsAtTheLateFeed));
        pause(SETTLE);

        assertThat(attemptsAtTheLateFeed.get()).as("instrument: the second tenure committed and its attempts were counted").isPositive();
        assertThat(attempts.get()).as("G45.2 T: the late feed of the first tenure issued attempts (ledger reads of the writer " + attemptsAtTheLateFeed.get()
                                      + " -> " + attempts.get() + ") after the second tenure committed")
                  .isEqualTo(attemptsAtTheLateFeed.get());
    }

    /// G45.2 M: the ledger write of an activation's feed runs on a thread that holds no monitor of the topology manager (G45 L1: the membership read
    /// and the first attempts run on the caller after the monitor is released). The apply seam answers `Thread.holdsLock` of the manager instance.
    @Test
    void tenure_theLedgerWriteOfTheActivationFeed_holdsNoManagerMonitor() {
        var held = new AtomicBoolean(false);
        var writes = new AtomicInteger();

        diedBeforeTheActivation();
        oldWriter = countingWriterOf(oldAuthority::get);
        nextLeader = manager(h.topologyDrainsOver(oldWriter));
        h.beforeNextLedgerCommit(() -> atTheApplySeam(held, writes));
        activate(nextLeader);

        assertThat(within(LONG_ENOUGH, () -> writes.get() > 0)).as("instrument: the activation's feed reached the apply seam").isTrue();
        assertThat(held.get()).as("G45.2 M: the ledger write of the activation's feed ran on a thread holding the manager's monitor").isFalse();
    }

    private void atTheApplySeam(AtomicBoolean held, AtomicInteger writes) {
        writes.incrementAndGet();
        if (Thread.holdsLock(nextLeader)) {
            held.set(true);
        }
    }

    /// The member is Dead before the manager activates and the committed authority is visible; `between` runs after the manager's monitored half and
    /// before the sink's half of the one `activate()` call (the seam is the sink, the only place production runs between the two).
    private void betweenTheHalves(Runnable between) {
        diedBeforeTheActivation();
        oldWriter = countingWriterOf(oldAuthority::get);
        var drains = h.topologyDrainsOver(oldWriter);

        nextLeader = manager(drains, runningBeforeActivated(drains.sink(_ -> {}), between));
        activate(nextLeader);
    }

    private static void nothingBetweenTheHalves() {}

    /// The first tenure is over and a second one began and committed the dead life (instrument), all before the first tenure's sink half.
    private void reactivatedAndCommitted(AtomicInteger attemptsAtTheLateFeed) {
        nextLeader.deactivate();
        nextLeader.activate();
        assertThat(within(LONG_ENOUGH, this::deadLifeCommitted)).as("instrument: the second tenure committed the dead life").isTrue();
        pause(SETTLE);
        attemptsAtTheLateFeed.set(attempts.get());
    }

    /// `inner` with `before` run once ahead of its [DrainSink#activated] (the sink half of the manager's `activate()`); every other call passes through.
    private static DrainSink runningBeforeActivated(DrainSink inner, Runnable before) {
        var pending = new AtomicBoolean(true);

        return new DrainSink() {
            @Override
            public Promise<Unit> request(NodeId target, DrainGate gate) {
                return inner.request(target, gate);
            }

            @Override
            public void release(NodeId target) {
                inner.release(target);
            }

            @Override
            public void handOver(NodeId target, AcceptId attempt) {
                inner.handOver(target, attempt);
            }

            @Override
            public void adopt(OpenDrain entry) {
                inner.adopt(entry);
            }

            @Override
            public void deactivated() {
                inner.deactivated();
            }

            @Override
            public long activating() {
                return inner.activating();
            }

            @Override
            public void activated(long stamp) {
                if (pending.compareAndSet(true, false)) {
                    before.run();
                }
                inner.activated(stamp);
            }
        };
    }

    /// The target is admitted and dies with the membership edge listener NOT wired: no DEAD edge reaches the writer, the dead life is only in
    /// membership when the manager activates (the committed authority is visible).
    private void diedBeforeTheActivation() {
        h.admitted(TARGET, TOKEN);
        targetLife = h.registry.incarnationOf(TARGET);
        h.fsm.onSwimDeparted(TARGET, targetLife);
        assertThat(h.fsm.memberStates()).as("instrument: the target is DEAD").containsEntry(TARGET, "Dead");
    }

    /// The manager activates over a writer that reads `NotActive`; the target is alive (nothing for the activation's feed).
    private void activatedWhileTheWriterReadsNotActive() {
        h.admitted(TARGET, TOKEN);
        targetLife = h.registry.incarnationOf(TARGET);
        oldAuthority.set(Option.none());
        oldWriter = writerOf(oldAuthority::get);
        nextLeader = manager(h.topologyDrainsOver(oldWriter));
        activate(nextLeader);
    }

    private boolean deadLifeCommitted() {
        return h.ledger()
                .map(ledger -> ledger.deadAt(TARGET, targetLife))
                .or(false);
    }

    /// A writer over the one ledger whose every attempt that reaches the commit (its read of the committed authority) is counted in [#attempts]. The
    /// ledger reads are not the count: since #3980 D1 (INV-P) every edge and activation also reads the store to project the registry, which is no attempt.
    private DrainLedgerWriter countingWriterOf(Supplier<Option<LeaderValue>> authority) {
        return DrainLedgerWriter.drainLedgerWriter(h::ledger, () -> countedAuthority(authority), h.applier(), h.tokens, h.registry, h.membership());
    }

    private Option<LeaderValue> countedAuthority(Supplier<Option<LeaderValue>> authority) {
        attempts.incrementAndGet();

        return authority.get();
    }

    /// The leader keeps losing the Gone's compare-and-set, its DEAD edge arrives, and the Gone is retried: more commit attempts than one call makes.
    /// Answers the transactions at that point.
    private int retryInFlightOnTheLeader(String red) {
        onTheManualClock();
        openedUnderTheOldLeader();
        contendForever();
        var before = h.ledgerTransactions();

        deadEdgeOnTheLeader();
        assertThat(within(LONG_ENOUGH, () -> clock.queued() == 1)).as("instrument: the Gone's retry is queued (the first burst answered Contended)").isTrue();
        clock.runDue();
        assertThat(within(LONG_ENOUGH,
                          () -> h.ledgerTransactions() > before + DrainLedgerWriter.MAX_ATTEMPTS)).as(red + ": the leader's DEAD-edge Gone lost every compare-and-set and was not retried (transactions "
                                                                                                    + before + " -> " + h.ledgerTransactions() + ")")
                  .isTrue();
        assertThat(within(LONG_ENOUGH, () -> clock.queued() == 1)).as("instrument: the retry is queued again after its tick (one chain)").isTrue();

        return before;
    }

    /// The entry is open and the old leader is gone; the target died while no node held the authority, and the next leader's activation Gone keeps
    /// losing. Waits until the second burst's last attempt is counted (the retry is then in its quiet). Answers the next leader's writer.
    private DrainLedgerWriter retryOfTheActivationInFlight() {
        onTheManualClock();
        openedUnderTheOldLeader();
        killedThenTargetDies();
        contendForever();
        var before = h.ledgerTransactions();
        var writer = writerOf(() -> Option.some(LedgerIssuerHarness.LEADER));

        nextLeader = manager(h.topologyDrainsOver(writer));
        activate(nextLeader);
        assertThat(within(LONG_ENOUGH, () -> clock.queued() == 1)).as("instrument: the activation's Gone retry is queued (the first burst answered Contended)")
                  .isTrue();
        clock.runDue();
        assertThat(within(LONG_ENOUGH,
                          () -> h.ledgerTransactions() >= before + 2 * DrainLedgerWriter.MAX_ATTEMPTS)).as("instrument: the activation's Gone is retried (transactions "
                                                                                                          + before + " -> " + h.ledgerTransactions() + ")")
                  .isTrue();
        assertThat(within(LONG_ENOUGH, () -> clock.queued() == 1)).as("instrument: the activation's retry is queued again after its tick (one chain)").isTrue();

        return writer;
    }

    /// Every ledger commit the writer attempts is preceded by a competing commit, until the test ends: the writer's call answers `Contended`.
    private void contendForever() {
        contending.set(true);
        h.beforeNextLedgerCommit(new Runnable() {
            @Override
            public void run() {
                if (contending.get()) {
                    competingCommit();
                    h.beforeNextLedgerCommit(this);
                }
            }
        });
    }

    /// The next `MAX_ATTEMPTS` commits each lose to a competing commit (one call answers `Contended`), then the ledger is quiet.
    private void contendOneCall() {
        for (var i = 0; i < DrainLedgerWriter.MAX_ATTEMPTS; i++) {
            h.beforeNextLedgerCommit(this::competingCommit);
        }
    }

    private void competingCommit() {
        var current = h.ledger().unwrap();
        var markers = Stream.concat(current.endedAttempts().stream(),
                                    Stream.of(EndedAttempt.endedAttempt(A,
                                                                        AcceptId.acceptId(UUID.randomUUID()),
                                                                        Long.MAX_VALUE)))
                            .toList();

        h.commit(h.ledger(),
                 DrainLedger.drainLedger(current.queue(), current.ends(), markers, current.deadLives()));
    }

    private static void pause(Duration length) {
        await().pollDelay(length).atMost(length.plusSeconds(5)).until(() -> true);
    }

    private void openedUnderTheOldLeader() {
        h.admitted(TARGET, TOKEN);
        targetLife = h.registry.incarnationOf(TARGET);
        oldWriter = writerOf(oldAuthority::get);
        oldLeader = manager(h.topologyDrainsOver(oldWriter));
        activate(oldLeader);
        assertThat(oldLeader.drainNode(TARGET, DrainReason.OPERATOR_COMMAND).await(BOUND).isSuccess()).as("instrument: the manager's ACCEPT committed")
                  .isTrue();
        assertThat(queueTargets(h.ledger())).as("instrument: the entry is open").containsExactly(TARGET);
    }

    /// The old leader loses its authority and is deactivated; the target then dies, and the edge reaches the old leader's writer, which holds no
    /// authority (the production edge listener, [DrainAssembly#clearOperatorDrainOnDeath]).
    private void killedThenTargetDies() {
        oldAuthority.set(Option.none());
        oldLeader.deactivate();
        deadEdgeOnTheLeader();
        assertThat(h.fsm.memberStates()).as("instrument: the target is DEAD").containsEntry(TARGET, "Dead");
        assertThat(queueTargets(h.ledger())).as("instrument: the edge ended nothing (no authority)")
                  .containsExactly(TARGET);
    }

    /// The production DEAD-edge listener over the old leader's writer, then the target's death.
    private void deadEdgeOnTheLeader() {
        h.fsm.onTransition(record -> DrainAssembly.clearOperatorDrainOnDeath(oldWriter, record));
        h.fsm.onSwimDeparted(TARGET, targetLife);
    }

    private void diedWithNoEntry(Option<LeaderValue> authorityAtTheEdge) {
        h.admitted(TARGET, TOKEN);
        targetLife = h.registry.incarnationOf(TARGET);
        oldAuthority.set(authorityAtTheEdge);
        oldWriter = writerOf(oldAuthority::get);
        deadEdgeOnTheLeader();
        assertThat(h.fsm.memberStates()).as("instrument: the target is DEAD").containsEntry(TARGET, "Dead");
        assertThat(targetLife).as("instrument: the target had a life").isPositive();
        assertThat(queueTargets(h.ledger())).as("instrument: no entry of the target").isEmpty();
    }

    private Result<Unit> acceptOfTheDeadLife() {
        var writer = writerOf(() -> Option.some(LedgerIssuerHarness.LEADER));

        assertThat(writer.lifeOf(TARGET)).as("instrument: the ACCEPT is for the dead life").isEqualTo(targetLife);

        return h.topologyDrainsOver(writer)
                .request(TARGET, AcceptId.acceptId(UUID.randomUUID()))
                .await(BOUND);
    }

    private static boolean isTargetGone(Result<Unit> result) {
        return result.fold(cause -> cause instanceof Refusal.TargetGone, _ -> false);
    }

    private ClusterTopologyManager leaderOver(Supplier<Option<LeaderValue>> authority) {
        var manager = manager(h.topologyDrainsOver(writerOf(authority)));

        activate(manager);

        return manager;
    }

    private void activate(ClusterTopologyManager manager) {
        manager.setRetirementRefusal(_ -> Option.none());
        manager.setDrainLedgerReader(h::ledger);
        manager.activate();
    }

    private DrainLedgerWriter writerOf(Supplier<Option<LeaderValue>> authority) {
        return new DrainLedgerWriter(h::ledger, authority, h.applier(), h.tokens, h.registry, h.membership(), DrainLedgerWriter.Rederiving.rederiving(retryClock), DrainLedgerWriter.noPinListener());
    }

    /// The writers made after this call retry on [#clock]: the test runs each tick, so an absence it asserts is decided by a tick it ran.
    private void onTheManualClock() {
        retryClock = clock;
    }

    private static boolean within(Duration window, BooleanSupplier condition) {
        try {
            await().pollInterval(Duration.ofMillis(10)).atMost(window).until(condition::getAsBoolean);

            return true;
        } catch (ConditionTimeoutException _) {
            return false;
        }
    }

    private ClusterTopologyManager manager(TopologyDrains drains) {
        return manager(drains, drains.sink(_ -> {}));
    }

    private ClusterTopologyManager manager(TopologyDrains drains, DrainSink sink) {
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
                                                             AutoHealConfig.DEFAULT,
                                                             DeploymentMap.deploymentMap(),
                                                             snapshots,
                                                             DrainEntryOwnershipTest::clusterConfig,
                                                             _ -> Promise.success(List.of()),
                                                             () -> ClusterPhase.NORMAL,
                                                             sink,
                                                             drains::clear,
                                                             Option::none,
                                                             liveness);
    }
}
