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
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;
import java.util.stream.Stream;

import org.pragmatica.aether.deployment.DeploymentMap;
import org.pragmatica.aether.deployment.cluster.ClusterTopologyManager;
import org.pragmatica.aether.deployment.cluster.DrainReason;
import org.pragmatica.aether.deployment.cluster.MembershipLiveness;
import org.pragmatica.aether.environment.AutoHealConfig;
import org.pragmatica.aether.slice.kvstore.AetherValue.ClusterPhase;
import org.pragmatica.aether.slice.kvstore.AetherValue.DrainLedger;
import org.pragmatica.aether.slice.kvstore.DrainLedgerTransitions.Refusal;
import org.pragmatica.cluster.state.kvstore.LeaderValue;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.drain.AcceptId;
import org.pragmatica.consensus.drain.EndedAttempt;
import org.pragmatica.consensus.net.NodeInfo;
import org.pragmatica.consensus.topology.TopologyConfig;
import org.pragmatica.consensus.topology.TopologyObserver;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;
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

    /// Deactivate mid-retry red: the leader's DEAD-edge Gone keeps losing, so a retry is in flight (instrument: more commit attempts than one call
    /// makes); the manager then deactivates, and no ledger write may follow (G45: the retry ends with the tenure). At the head the edge is not retried,
    /// so the instrument fails first; once it is retried this pins that the retry does not outlive the deactivate.
    @Test
    void deactivateMidRetry_ofTheLeadersDeadEdgeGone_noLedgerWriteFollows() {
        var before = retryInFlightOnTheLeader("G45 deactivate-mid-retry");

        oldLeader.deactivate();
        pause(SETTLE);
        var written = h.ledgerTransactions();
        pause(Duration.ofSeconds(3));

        assertThat(h.ledgerTransactions()).as("G45: a ledger write followed the deactivate (transactions " + before + " -> " + written + " at the deactivate)")
                  .isEqualTo(written);
    }

    /// Authority loss mid-retry red: as above, but the authority ends (the committed leader changes) without the manager's deactivate. The retry's
    /// next step finds `NotActive`, and no ledger write may follow (G45: `NotActive` ends the retry on a node that is not the writer).
    @Test
    void authorityLostMidRetry_ofTheLeadersDeadEdgeGone_noLedgerWriteFollows() {
        var before = retryInFlightOnTheLeader("G45 authority-loss-mid-retry");

        oldAuthority.set(Option.none());
        pause(SETTLE);
        var written = h.ledgerTransactions();
        pause(Duration.ofSeconds(3));

        assertThat(h.ledgerTransactions()).as("G45: a ledger write followed the loss of the authority (transactions " + before + " -> " + written + ")")
                  .isEqualTo(written);
    }

    /// One retry per (target, life) red: the activation's Gone of the dead target keeps losing, so its retry is in flight (instrument: a second burst of
    /// commit attempts); the same life's DEAD edge then reaches the same writer. G45: the edge and the activation are the same path keyed by
    /// (target, life), so the edge joins the retry in flight and issues no attempt of its own in the quiet between the retry's ticks.
    @Test
    void oneRetryPerTargetAndLife_aDeadEdgeOfTheLifeAlreadyBeingRetried_issuesNoAttemptOfItsOwn() {
        var writer = retryOfTheActivationInFlight();
        var quiet = h.ledgerTransactions();

        writer.clearEndedLife(TARGET, targetLife);
        pause(SETTLE);

        assertThat(h.ledgerTransactions()).as("G45: the DEAD edge of a life whose Gone is already being retried issued its own attempt (transactions "
                                              + quiet + " -> " + h.ledgerTransactions() + "): two retries of one (target, life)")
                  .isEqualTo(quiet);
    }

    /// Control: the same retry in flight and the same quiet window with NO edge: the window holds no attempt, so the red's attempt is the edge's.
    @Test
    void oneRetryPerTargetAndLife_control_noEdge_theQuietWindowHoldsNoAttempt() {
        retryOfTheActivationInFlight();
        var quiet = h.ledgerTransactions();

        pause(SETTLE);

        assertThat(h.ledgerTransactions()).as("control: the retry's own ticks are further apart than the window").isEqualTo(quiet);
    }

    /// The leader keeps losing the Gone's compare-and-set, its DEAD edge arrives, and the Gone is retried: more commit attempts than one call makes.
    /// Answers the transactions at that point.
    private int retryInFlightOnTheLeader(String red) {
        openedUnderTheOldLeader();
        contendForever();
        var before = h.ledgerTransactions();

        deadEdgeOnTheLeader();

        assertThat(within(LONG_ENOUGH,
                          () -> h.ledgerTransactions() > before + DrainLedgerWriter.MAX_ATTEMPTS)).as(red + ": the leader's DEAD-edge Gone lost every compare-and-set and was not retried (transactions "
                                                                                                    + before + " -> " + h.ledgerTransactions() + ")")
                  .isTrue();

        return before;
    }

    /// The entry is open and the old leader is gone; the target died while no node held the authority, and the next leader's activation Gone keeps
    /// losing. Waits until a second burst of attempts is done and the retry is in its quiet. Answers the next leader's writer.
    private DrainLedgerWriter retryOfTheActivationInFlight() {
        openedUnderTheOldLeader();
        killedThenTargetDies();
        contendForever();
        var before = h.ledgerTransactions();
        var writer = writerOf(() -> Option.some(LedgerIssuerHarness.LEADER));

        nextLeader = manager(h.topologyDrainsOver(writer));
        activate(nextLeader);
        assertThat(within(LONG_ENOUGH,
                          () -> h.ledgerTransactions() >= before + 2 * DrainLedgerWriter.MAX_ATTEMPTS)).as("instrument: the activation's Gone is retried (transactions "
                                                                                                          + before + " -> " + h.ledgerTransactions() + ")")
                  .isTrue();
        pause(SETTLE);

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
        return DrainLedgerWriter.drainLedgerWriter(h::ledger, authority, h.applier(), h.tokens, h.registry);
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
        var self = NodeInfo.nodeInfo(SELF,
                                     NodeAddress.nodeAddress("localhost", 5000).unwrap());
        var peer = NodeInfo.nodeInfo(nodeId("node-a").unwrap(),
                                     NodeAddress.nodeAddress("localhost", 5001).unwrap());
        var config = new TopologyConfig(SELF, 5, timeSpan(60).seconds(), timeSpan(1).seconds(), List.of(self, peer));
        var snapshots = new DrainEntryOwnershipTest.EmptySnapshotSource();
        var observer = TopologyObserver.topologyObserver(config,
                                                         DrainEntryOwnershipTest.quietRouter(),
                                                         snapshots)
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
                                                             drains.sink(_ -> {}),
                                                             drains::clear,
                                                             Option::none,
                                                             liveness);
    }
}
