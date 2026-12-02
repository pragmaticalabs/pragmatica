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
import java.util.stream.Stream;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

import org.pragmatica.aether.deployment.DeploymentMap;
import org.pragmatica.aether.deployment.cluster.ClusterTopologyManager;
import org.pragmatica.aether.deployment.cluster.DrainReason;
import org.pragmatica.aether.deployment.cluster.MembershipLiveness;
import org.pragmatica.aether.environment.AutoHealConfig;
import org.pragmatica.aether.metrics.DrainPin;
import org.pragmatica.aether.slice.kvstore.AetherValue.ClusterPhase;
import org.pragmatica.aether.slice.kvstore.AetherValue.DrainLedger;
import org.pragmatica.aether.slice.kvstore.DrainLedgerTransitions.Budget;
import org.pragmatica.aether.slice.kvstore.DrainLedgerTransitions.Floor;
import org.pragmatica.aether.slice.kvstore.DrainLedgerTransitions.TargetRole;
import org.pragmatica.aether.slice.kvstore.DrainLedgerTransitions.EndKind;
import org.pragmatica.cluster.state.kvstore.LeaderValue;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.drain.AcceptId;
import org.pragmatica.consensus.drain.EndedAttempt;
import org.pragmatica.consensus.drain.OpenDrain;
import org.pragmatica.consensus.drain.Origin;
import org.pragmatica.consensus.net.NodeInfo;
import org.pragmatica.consensus.topology.TopologyConfig;
import org.pragmatica.consensus.topology.TopologyObserver;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Unit;
import org.pragmatica.net.tcp.NodeAddress;

import org.awaitility.core.ConditionTimeoutException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import static org.pragmatica.aether.node.assembly.LedgerIssuerHarness.A;
import static org.pragmatica.aether.node.assembly.LedgerIssuerHarness.BOUND;
import static org.pragmatica.aether.node.assembly.LedgerIssuerHarness.ledgerOf;
import static org.pragmatica.aether.node.assembly.LedgerIssuerHarness.queueTargets;
import static org.pragmatica.consensus.NodeId.nodeId;
import static org.pragmatica.lang.io.TimeSpan.timeSpan;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;


/// #3413 G44 lane A (reds first), the two inputs that need the production writer, registry and topology manager (the ledger-level ones are in
/// `DrainRefusalFactsRedsTest`). Refusal facts are LEVEL, not edge (G44): F3 a target that is DEAD when a leader activates ends its open entry
/// although no new DEAD edge reaches the new leader (the edge reached the old leader's writer with no authority, `NotActive`, and was swallowed);
/// F4 the registry pin of a ledger entry is the ENTRY's life, never the node's current one. Driven in PRODUCTION ORDER over the one
/// [LedgerIssuerHarness] ledger, as `DrainLeaderChangeRedsTest` is. Each red names its input; each control differs only by it.
class DrainRefusalFactsLedgerRedsTest {
    private static final NodeId SELF = nodeId("node-self").unwrap();
    private static final NodeId TARGET = nodeId("node-d").unwrap();
    private static final long TOKEN = 7L;
    private static final Duration LONG_ENOUGH = Duration.ofSeconds(8);

    private final LedgerIssuerHarness h = new LedgerIssuerHarness();

    private final AtomicReference<Option<LeaderValue>> oldAuthority = new AtomicReference<>(Option.some(LedgerIssuerHarness.LEADER));

    private ClusterTopologyManager oldLeader;
    private ClusterTopologyManager nextLeader;
    private DrainLedgerWriter oldWriter;
    private long targetLife;
    private final AcceptId entryId = AcceptId.acceptId(UUID.randomUUID());

    @AfterEach
    void tearDown() {
        if (oldLeader != null) {
            oldLeader.deactivate();
        }

        if (nextLeader != null) {
            nextLeader.deactivate();
        }
    }

    /// F3 red when: the target dies while the old leader has lost its authority (the DEAD edge reaches its writer as `NotActive` and is dropped), and
    /// the next leader activates over a target that is already DEAD with its entry open: no DEAD edge will reach it again. The terminal fact is a
    /// level, so the activation must re-derive it from membership and end the entry (G44).
    @Test
    void probe_f3_leaderChangeWhileTheTargetIsDead_theNextLeaderEndsTheEntry() {
        openedUnderTheOldLeader();
        killedThenTargetDies();
        assertThat(queueTargets(h.ledger())).as("instrument: the entry is open when the next leader activates")
                  .containsExactly(TARGET);
        nextLeader = leaderOf();
        assertThat(within(LONG_ENOUGH,
                          () -> queueTargets(h.ledger()).isEmpty())).as("F3 (G44): the target is DEAD at the activation and its entry must end; ledger still holds " + queueTargets(h.ledger())
                                                                       + " after " + LONG_ENOUGH)
                  .isTrue();
    }

    /// Control: the same death and the same next leader, with the DEAD edge delivered to the next leader's writer (what a leader that saw the edge
    /// does today): the terminal fact ends the entry. Green before and after the fix.
    @Test
    void control_f3_theDeadEdgeReachesTheNextLeader_theEntryEnds() {
        openedUnderTheOldLeader();
        killedThenTargetDies();
        nextLeader = leaderOf();
        writerOf(() -> Option.some(LedgerIssuerHarness.LEADER)).clearEndedLife(TARGET, targetLife);
        assertThat(within(LONG_ENOUGH,
                          () -> queueTargets(h.ledger()).isEmpty())).as("control: the DEAD edge ended the entry, ledger holds " + queueTargets(h.ledger()))
                  .isTrue();
    }

    /// F4 red when: the ledger holds the entry of life L of A (committed under an earlier registry state), A is now at life L+1, and a late answer of
    /// another attempt's END is answered, so the writer mirrors the entry onto the registry. The pin must record the ENTRY's life L (G41.1: registry and
    /// ledger read the same (node, life)), not A's current life.
    @Test
    void probe_f4_mirrorOfAnEntryOfLifeL_pinsLifeL_whileTheNodeIsAtLifePlusOne() {
        var life = entryOfTheCurrentLifeWithNoPin();

        h.fsm.onSwimHealthy(A, life + 1);
        assertThat(h.registry.incarnationOf(A)).as("instrument: A is now at life L+1").isEqualTo(life + 1);
        assertThat(lateAnswerOfAnotherAttemptsEnd().await(BOUND).isSuccess()).as("instrument: the late END was answered")
                  .isTrue();
        assertThat(pinLife()).as("F4 (G44): the mirrored pin of the entry of life " + life
                                + " carries the node's current life")
                  .isEqualTo(life);
    }

    /// Control: the same entry and late END while A is still at life L: the pin carries L. Green before and after the fix.
    @Test
    void control_f4_mirrorOfAnEntryOfLifeL_pinsLifeL_whileTheNodeIsAtLifeL() {
        var life = entryOfTheCurrentLifeWithNoPin();

        assertThat(lateAnswerOfAnotherAttemptsEnd().await(BOUND).isSuccess()).as("instrument: the late END was answered")
                  .isTrue();
        assertThat(pinLife()).as("control: the pin of the entry of life " + life).isEqualTo(life);
    }

    /// G44.2 (e) red: the target is DEAD with its entry open, the next leader's manager activates while its writer still reads `NotActive` (the committed
    /// authority has not reached it), and the authority arrives afterwards. The activation's Gone failed `NotActive`, was dropped, and nothing retries it:
    /// the entry stays for ever. The terminal fact is a level, so the writer must retry the Gone until it commits.
    @Test
    void probe_g442_activationWhileTheWriterReadsNotActive_theGoneCommitsWhenTheAuthorityArrives() {
        openedUnderTheOldLeader();
        killedThenTargetDies();
        var authority = new AtomicReference<Option<LeaderValue>>(Option.none());

        nextLeader = leaderOver(authority::get);
        pause(Duration.ofSeconds(1));
        assertThat(queueTargets(h.ledger())).as("instrument: no authority, so the activation's Gone could not commit")
                  .containsExactly(TARGET);
        authority.set(Option.some(LedgerIssuerHarness.LEADER));
        assertThat(within(LONG_ENOUGH,
                          () -> queueTargets(h.ledger()).isEmpty())).as("G44.2: the authority arrived and the target is DEAD; the Gone must commit, ledger still holds " + queueTargets(h.ledger())
                                                                       + " after " + LONG_ENOUGH)
                  .isTrue();
    }

    /// G44.2 (f) red: the activation's Gone loses every compare-and-set of one `gone` call (five competing commits, the writer answers `Contended`), then
    /// the ledger is quiet. Today `Contended` is logged and dropped; the level must be retried until it commits.
    @Test
    void probe_g442_oneContendedGone_commitsOnRetry() {
        openedUnderTheOldLeader();
        killedThenTargetDies();
        for (var i = 0; i < DrainLedgerWriter.MAX_ATTEMPTS; i++) {
            h.beforeNextLedgerCommit(this::competingCommit);
        }
        nextLeader = leaderOver(() -> Option.some(LedgerIssuerHarness.LEADER));
        assertThat(within(LONG_ENOUGH,
                          () -> queueTargets(h.ledger()).isEmpty())).as("G44.2: one Contended Gone, then a quiet ledger; the Gone must commit on retry, ledger still holds " + queueTargets(h.ledger())
                                                                       + " after " + LONG_ENOUGH + ", ledger transactions " + h.ledgerTransactions())
                  .isTrue();
    }

    /// G44.2 (g) control-like (may pass today: nothing retries at the head): the manager deactivates while its Gone is unwritten (`NotActive`), and the
    /// authority arrives afterwards. A deactivated writer's retry must end, so NO Gone reaches the ledger after the deactivate. Green at the head
    /// because nothing retries; it goes red if lane B's retry loop outlives the deactivate.
    @Test
    void control_g442_deactivateMidRetry_noGoneIsWrittenAfterwards() {
        openedUnderTheOldLeader();
        killedThenTargetDies();
        var authority = new AtomicReference<Option<LeaderValue>>(Option.none());

        nextLeader = leaderOver(authority::get);
        nextLeader.deactivate();
        var written = h.ledgerTransactions();

        authority.set(Option.some(LedgerIssuerHarness.LEADER));
        pause(Duration.ofSeconds(4));
        assertThat(queueTargets(h.ledger())).as("no Gone after the deactivate: the entry stays").containsExactly(TARGET);
        assertThat(h.ledgerTransactions()).as("no ledger transaction after the deactivate").isEqualTo(written);
    }

    /// G44.1 (d), writer half, red: the identity of A is retired for good (a second process presented a token), the ledger holds no dead life of A (the
    /// state after IdentityRemoved dropped it), and an ACCEPT for A arrives. The ruling says the identity read refuses it, not the ledger. Today no
    /// read of retirement stands on the ACCEPT path: the writer reads only the boot token's presence, so the ACCEPT opens an entry for a retired identity.
    @Test
    void probe_g441_acceptForARetiredIdentity_isRefusedByTheIdentityRead() {
        h.admitted(TARGET, TOKEN);
        h.tokens.admit(TARGET, TOKEN + 1);
        assertThat(h.tokens.isRetired(TARGET)).as("instrument: a second process retired the identity").isTrue();
        var answer = h.writer()
                      .accept(TARGET,
                              Origin.OPERATOR,
                              AcceptId.acceptId(UUID.randomUUID()),
                              TargetRole.WORKER,
                              () -> Budget.budget(Set.of(), Set.of()),
                              Floor::none)
                      .await(BOUND);
        assertThat(answer.isFailure()).as("G44.1: the ACCEPT for a retired identity is refused; ledger holds " + queueTargets(h.ledger()))
                  .isTrue();
    }

    private void competingCommit() {
        var current = h.ledger().unwrap();
        var markers = Stream.concat(current.endedAttempts().stream(),
                                    Stream.of(EndedAttempt.endedAttempt(A, AcceptId.acceptId(UUID.randomUUID()))))
                            .toList();

        h.commit(h.ledger(), DrainLedger.drainLedger(current.queue(), current.ends(), markers, current.deadLives()));
    }

    private static void pause(Duration length) {
        await().pollDelay(length).atMost(length.plusSeconds(5)).until(() -> true);
    }

    /// A is admitted at its first life, the ledger holds a MANAGER entry of that life (committed directly), and the registry holds no pin of A.
    private long entryOfTheCurrentLifeWithNoPin() {
        h.admitted(A, TOKEN);
        var life = h.registry.incarnationOf(A);

        assertThat(life).as("instrument: A has a life").isPositive();
        assertThat(h.commit(Option.none(),
                            ledgerOf(OpenDrain.openDrain(A,
                                                         entryId,
                                                         TOKEN,
                                                         Origin.MANAGER,
                                                         false,
                                                         Option.none(),
                                                         life)))).as("instrument: the entry committed")
                  .isTrue();
        assertThat(h.registry.pinOf(A).isPresent()).as("instrument: no pin of A yet").isFalse();

        return life;
    }

    /// The late answer of a step that decided there was nothing of its own to end: an END of another attempt than the one that opened the entry is
    /// answered, and the writer mirrors the STORED entry onto the registry (G37 clause 2). A replay of the entry's own ACCEPT can no longer drive this
    /// at life L+1: the ledger admits a replay only at the entry's own life, so it is a duplicate there.
    private Promise<Unit> lateAnswerOfAnotherAttemptsEnd() {
        return h.writer()
                .end(A,
                     EndKind.CLEARED,
                     AcceptId.acceptId(UUID.randomUUID()));
    }

    private long pinLife() {
        return h.registry.pinOf(A)
                         .map(DrainPin::incarnation)
                         .or(-1L);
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
        h.fsm.onTransition(record -> DrainAssembly.clearOperatorDrainOnDeath(oldWriter, record));
        h.fsm.onSwimDeparted(TARGET, targetLife);
        assertThat(h.fsm.memberStates()).as("instrument: the target is DEAD").containsEntry(TARGET, "Dead");
        assertThat(queueTargets(h.ledger())).as("instrument: the edge ended nothing (no authority)")
                  .containsExactly(TARGET);
    }

    private ClusterTopologyManager leaderOf() {
        var manager = manager(h.topologyDrainsOver(writerOf(() -> Option.some(LedgerIssuerHarness.LEADER))));

        activate(manager);

        return manager;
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
            await().atMost(window).until(condition::getAsBoolean);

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
