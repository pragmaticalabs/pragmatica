/*
 *  Copyright (c) 2020-2025 Sergiy Yevtushenko.
 *
 *  Licensed under the Apache License, Version 2.0 (the "License");
 *  you may not use this file except in compliance with the License.
 */

package org.pragmatica.consensus.leader.fsm;

import org.apache.logging.log4j.Level;
import org.junit.jupiter.api.Test;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.fsm.ClusterFsmEvent;
import org.pragmatica.consensus.leader.LeaderManager.LeaderProposalHandler;
import org.pragmatica.consensus.leader.fsm.LeaderElectionEvents.ElectionTick;
import org.pragmatica.consensus.leader.fsm.LeaderElectionEvents.LeaderCommitted;
import org.pragmatica.consensus.leader.fsm.LeaderElectionEvents.ObservationDue;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.io.TimeSpan;
import org.pragmatica.messaging.MessageRouter;
import org.pragmatica.statemachine.FsmTestHarness;
import org.pragmatica.testlogging.LogCapture;

import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.pragmatica.consensus.fsm.Observations.seq;
import static org.pragmatica.consensus.leader.fsm.LeaderCommits.commitLeaderOnDrainer;

/// #3846 §C (a'): the election's KV pull adopts only a commit the election admits (`adoptsInElection`), so the tick's
/// choice between ADOPT and PROPOSE is decided by the one predicate the `LeaderCommitted` arm decides by. Four rows of
/// the memo's failure-input table, driven in production order through the leader-FSM harness (a sequenced commit is
/// observed, then dispatched; every delay is 60 s, so the test dispatches the `ElectionTick` itself):
///
/// - stale record: `ReElecting` entered at baseline N; the KV still holds the killed leader's `LC(L, N)`. The pull
///   refuses it, so the first tick PROPOSES. A pull wider than the arm would dispatch it, the arm would refuse it, and no
///   proposal would follow: every survivor holds the same record and no leader is ever elected (the wedge).
/// - stale record, first election (`Electing` entered at baseline N): the same refusal, the same proposal.
/// - fresh record: the KV holds `LC(M, N+1)` and the node observed N+1. The pull adopts it and the tick does not propose.
/// - waiting form: `QuorumWaiting` pulls through `kvCommitToAdopt`, which filters exactly what `adoptLeaderUnconditionally`
///   refuses, so a record of a leader absent from the stored view, newer than the adopted one, ends in `Led(L)`.
class LeaderElectionAdoptionRowsTest {
    private static final NodeId SELF = new NodeId("node-1");
    private static final NodeId KILLED = new NodeId("node-2");
    private static final NodeId PEER = new NodeId("node-3");
    private static final long N = 5L;
    private static final TimeSpan LONG = TimeSpan.timeSpan(60).seconds();

    private final AtomicReference<Option<LeaderCommitted>> kv = new AtomicReference<>(Option.none());
    private final AtomicInteger proposals = new AtomicInteger();
    private final AtomicInteger kvReads = new AtomicInteger();

    private FsmTestHarness<LeaderElectionState, ClusterFsmEvent> harness() {
        LeaderProposalHandler handler = (candidate, viewSeq) -> {
            proposals.incrementAndGet();
            return Promise.success(Unit.unit());
        };

        return FsmTestHarness.<LeaderElectionState, ClusterFsmEvent>harness(
                "leader-adoption-rows-test",
                fsm -> new LeaderElectionContext(fsm,
                                                 SELF,
                                                 Option.some(handler),
                                                 List.of(SELF, KILLED, PEER),
                                                 MessageRouter.mutable(),
                                                 LONG,
                                                 LONG,
                                                 LONG,
                                                 LONG,
                                                 LeaderElectionDefaults.DEFAULT_STUCK_ELECTION_THRESHOLD,
                                                 LeaderElectionDefaults.DEFAULT_JITTER_SOURCE,
                                                 LeaderElectionDefaults.DEFAULT_RABIA_TERM_SUPPLIER,
                                                 () -> true,
                                                 this::readKv,
                                                 LONG,
                                                 LONG).dormant());
    }

    private Option<LeaderCommitted> readKv() {
        kvReads.incrementAndGet();

        return kv.get();
    }

    /// The killed leader committed at N, then died: `Led(KILLED)` moves to `ReElecting` with entryBaseline N.
    private static void leaderCommittedThenKilled(FsmTestHarness<LeaderElectionState, ClusterFsmEvent> h) {
        ledByKilledAtN(h);
        killTheLeader(h);
    }

    private static void ledByKilledAtN(FsmTestHarness<LeaderElectionState, ClusterFsmEvent> h) {
        OnDrainer.dispatch(h, new ClusterFsmEvent.QuorumEstablished());
        OnDrainer.dispatch(h, new ClusterFsmEvent.NodeAdded(SELF, List.of(SELF, KILLED, PEER), seq()));
        OnDrainer.dispatch(h, new LeaderElectionEvents.ConsensusReady());
        commitLeaderOnDrainer(h, KILLED, N);
        assertThat(h.state()).as("instrument: the killed leader was adopted").isInstanceOf(LeaderElectionState.Led.class);
    }

    private static void killTheLeader(FsmTestHarness<LeaderElectionState, ClusterFsmEvent> h) {
        OnDrainer.dispatch(h, new ClusterFsmEvent.NodeGone(KILLED, List.of(SELF, PEER), seq()));
        assertThat(h.state()).as("instrument: the death moved the node to ReElecting")
                             .isInstanceOf(LeaderElectionState.ReElecting.class);
    }

    @Test
    void reElectingTick_kvHoldsTheKilledLeadersStaleRecord_proposes() {
        var h = harness();
        leaderCommittedThenKilled(h);
        kv.set(Option.some(new LeaderCommitted(KILLED, N)));
        assertThat(proposals.get()).as("instrument: nothing proposed yet").isZero();

        OnDrainer.dispatch(h, new ElectionTick());

        assertThat(h.state()).as("the stale record N <= baseline N is not adopted")
                             .isInstanceOf(LeaderElectionState.ReElecting.class);
        assertThat(proposals.get()).as("the tick proposes within one tick: a refused record must not suppress the proposal")
                                   .isEqualTo(1);
        OnDrainer.dispatch(h, new ClusterFsmEvent.Shutdown());
    }

    @Test
    void electingTick_kvHoldsTheStaleRecordAtTheEntryBaseline_proposes() {
        var h = harness();
        OnDrainer.dispatch(h, new ClusterFsmEvent.QuorumEstablished());
        OnDrainer.dispatch(h, new ClusterFsmEvent.NodeAdded(SELF, List.of(SELF, PEER), seq()));
        var ctx = ((LeaderElectionState) h.state()).ctx();
        OnDrainer.run(ctx, () -> ctx.observeViewSequence(N));
        OnDrainer.dispatch(h, new LeaderElectionEvents.ConsensusReady());
        OnDrainer.dispatch(h, new LeaderElectionEvents.KvSyncGraceTimeout());
        assertThat(h.state()).as("instrument: the grace fall-through entered Electing")
                             .isInstanceOf(LeaderElectionState.Electing.class);
        assertThat(((LeaderElectionState.Electing) h.state()).entryBaseline()).as("instrument: baseline N").isEqualTo(N);
        kv.set(Option.some(new LeaderCommitted(KILLED, N)));

        OnDrainer.dispatch(h, new ElectionTick());

        assertThat(h.state()).as("the record at the baseline is not adopted")
                             .isInstanceOf(LeaderElectionState.Electing.class);
        assertThat(proposals.get()).as("the Electing tick proposes too: a refused record must not suppress the proposal")
                                   .isEqualTo(1);
        OnDrainer.dispatch(h, new ClusterFsmEvent.Shutdown());
    }

    @Test
    void reElectingTick_kvHoldsAFreshRecordTheNodeObserved_adoptsAndDoesNotPropose() {
        var h = harness();
        leaderCommittedThenKilled(h);
        kv.set(Option.some(new LeaderCommitted(PEER, N + 1)));
        var ctx = ((LeaderElectionState.ReElecting) h.state()).ctx();
        OnDrainer.run(ctx, () -> ctx.observeViewSequence(N + 1));

        OnDrainer.dispatch(h, new ElectionTick());

        assertThat(h.state()).as("the record postdates the baseline: adopted").isInstanceOf(LeaderElectionState.Led.class);
        assertThat(((LeaderElectionState.Led) h.state()).leader()).isEqualTo(PEER);
        assertThat(proposals.get()).as("an adopting tick proposes nothing").isZero();
        OnDrainer.dispatch(h, new ClusterFsmEvent.Shutdown());
    }

    // ---- the other two electing pull sites (#3846 C2): the peer-observation step and the entry follow-up ----
    // Both pull through `electionCommitToAdopt`, so neither dispatches a record the election refuses. The refusal is
    // visible only through a record whose own sequence the ARRIVAL would observe: the arm observes the carried sequence
    // before it decides (S9) while the pull observes nothing, so a pull that dispatched the refused record would be
    // adopted by the arm. The record below (a peer at N+1, with the node having observed only N) is that record; the
    // tick rows above use a record the arm refuses too, which the pull's filter cannot be told from.

    @Test
    void reElectingObservation_kvHoldsARecordTheNodeHasNotObserved_adoptsNothing() {
        var h = harness();
        leaderCommittedThenKilled(h);
        kv.set(Option.some(new LeaderCommitted(PEER, N + 1)));
        var reads = kvReads.get();

        OnDrainer.dispatch(h, new ObservationDue());

        assertThat(kvReads.get()).as("instrument: the observation step pulled the KV record")
                                 .isGreaterThan(reads);
        assertThat(h.state()).as("the record's sequence is not observed: the pull is not wider than the arm's admission")
                             .isInstanceOf(LeaderElectionState.ReElecting.class);
        OnDrainer.dispatch(h, new ClusterFsmEvent.Shutdown());
    }

    @Test
    void reElectingObservation_kvHoldsARecordTheNodeObserved_adopts() {
        var h = harness();
        leaderCommittedThenKilled(h);
        kv.set(Option.some(new LeaderCommitted(PEER, N + 1)));
        var ctx = ((LeaderElectionState.ReElecting) h.state()).ctx();
        OnDrainer.run(ctx, () -> ctx.observeViewSequence(N + 1));

        OnDrainer.dispatch(h, new ObservationDue());

        assertThat(h.state()).as("instrument: the observation step adopts a record the election admits")
                             .isInstanceOf(LeaderElectionState.Led.class);
        assertThat(((LeaderElectionState.Led) h.state()).leader()).isEqualTo(PEER);
        OnDrainer.dispatch(h, new ClusterFsmEvent.Shutdown());
    }

    @Test
    void electingObservation_kvHoldsARecordTheNodeHasNotObserved_adoptsNothing() {
        var h = electingAtN();
        kv.set(Option.some(new LeaderCommitted(PEER, N + 1)));
        var reads = kvReads.get();

        OnDrainer.dispatch(h, new ObservationDue());

        assertThat(kvReads.get()).as("instrument: the observation step pulled the KV record")
                                 .isGreaterThan(reads);
        assertThat(h.state()).as("the record's sequence is not observed: the pull is not wider than the arm's admission")
                             .isInstanceOf(LeaderElectionState.Electing.class);
        OnDrainer.dispatch(h, new ClusterFsmEvent.Shutdown());
    }

    @Test
    void electingObservation_kvHoldsARecordTheNodeObserved_adopts() {
        var h = electingAtN();
        kv.set(Option.some(new LeaderCommitted(PEER, N + 1)));
        var ctx = ((LeaderElectionState.Electing) h.state()).ctx();
        OnDrainer.run(ctx, () -> ctx.observeViewSequence(N + 1));

        OnDrainer.dispatch(h, new ObservationDue());

        assertThat(h.state()).as("instrument: the observation step adopts a record the election admits")
                             .isInstanceOf(LeaderElectionState.Led.class);
        assertThat(((LeaderElectionState.Led) h.state()).leader()).isEqualTo(PEER);
        OnDrainer.dispatch(h, new ClusterFsmEvent.Shutdown());
    }

    /// The entry follow-up of `ReElecting` (`followUpKvLeader`): the KV record is read at entry, and a record the election
    /// refuses (the node observed N, the record carries N+1, the entry baseline is N) is not dispatched. `Electing`'s entry
    /// is not a row: it is entered only from the grace fall-through, which adopts any record the shared candidate filter
    /// admits, so no record the election refuses can be present there (`graceTimeoutFallthrough`).
    @Test
    void reElectingEntry_kvHoldsARecordTheNodeHasNotObserved_adoptsNothing() {
        var h = harness();
        ledByKilledAtN(h);
        kv.set(Option.some(new LeaderCommitted(PEER, N + 1)));
        var reads = kvReads.get();

        killTheLeader(h);

        assertThat(kvReads.get()).as("instrument: the entry follow-up pulled the KV record")
                                 .isGreaterThan(reads);
        assertThat(h.state()).as("the entry pull is not wider than the arm's admission")
                             .isInstanceOf(LeaderElectionState.ReElecting.class);
        OnDrainer.dispatch(h, new ClusterFsmEvent.Shutdown());
    }

    private FsmTestHarness<LeaderElectionState, ClusterFsmEvent> electingAtN() {
        var h = harness();

        OnDrainer.dispatch(h, new ClusterFsmEvent.QuorumEstablished());
        OnDrainer.dispatch(h, new ClusterFsmEvent.NodeAdded(SELF, List.of(SELF, PEER), seq()));
        var ctx = ((LeaderElectionState) h.state()).ctx();
        OnDrainer.run(ctx, () -> ctx.observeViewSequence(N));
        OnDrainer.dispatch(h, new LeaderElectionEvents.ConsensusReady());
        OnDrainer.dispatch(h, new LeaderElectionEvents.KvSyncGraceTimeout());
        assertThat(h.state()).as("instrument: the grace fall-through entered Electing")
                             .isInstanceOf(LeaderElectionState.Electing.class);
        assertThat(((LeaderElectionState.Electing) h.state()).entryBaseline()).as("instrument: baseline N")
                                                                              .isEqualTo(N);

        return h;
    }

    // ---- the skip log of the arm (#3846 C1): which half of `adoptsInElection` refused ----
    // The arm decides by the one predicate and logs the half that refused (`logElectionSkip`); a skip that logged nothing,
    // or named the wrong half, leaves an operator no way to tell a pre-election record from an older one.

    @Test
    void reElectingPush_commitAtTheEntryBaseline_isSkippedAndTheLogNamesTheBaseline() {
        var h = harness();
        leaderCommittedThenKilled(h);

        try (var log = LogCapture.capture(LeaderElectionState.class, Level.INFO, false)) {
            commitLeaderOnDrainer(h, KILLED, N);

            assertThat(h.state()).as("the pre-election commit is refused").isInstanceOf(LeaderElectionState.ReElecting.class);
            assertThat(log.messages()).as("the skip names the half that refused: the committed sequence does not postdate the baseline")
                                      .anyMatch(m -> m.startsWith("ReElecting: skipping STALE LeaderCommitted(")
                                                     && m.contains("committed viewSequence " + N + " <= election entryBaseline " + N));
            assertThat(log.messages()).as("a refused commit is not logged as adopted")
                                      .noneMatch(m -> m.contains("adopting post-election"));
        }
        OnDrainer.dispatch(h, new ClusterFsmEvent.Shutdown());
    }

    @Test
    void reElectingPush_commitOlderThanTheAdoptedLeader_isSkippedAndTheLogNamesTheAdoptedSequence() {
        var h = harness();
        leaderCommittedThenKilled(h);
        var ctx = ((LeaderElectionState.ReElecting) h.state()).ctx();
        OnDrainer.run(ctx, () -> ctx.observeViewSequence(N + 1));

        try (var log = LogCapture.capture(LeaderElectionState.class, Level.INFO, false)) {
            commitLeaderOnDrainer(h, PEER, N);

            assertThat(h.state()).as("the commit is older than the adopted sequence: refused")
                                 .isInstanceOf(LeaderElectionState.ReElecting.class);
            assertThat(log.messages()).as("the skip names the half that refused: older than the adopted sequence, not the baseline")
                                      .anyMatch(m -> m.startsWith("ReElecting: skipping STALE LeaderCommitted(")
                                                     && m.contains("older than the adopted sequence " + N))
                                      .noneMatch(m -> m.contains("entryBaseline"));
        }
        OnDrainer.dispatch(h, new ClusterFsmEvent.Shutdown());
    }

    @Test
    void reElectingPush_commitPostdatingTheBaseline_isAdoptedAndLoggedAsAdopted() {
        var h = harness();
        leaderCommittedThenKilled(h);

        try (var log = LogCapture.capture(LeaderElectionState.class, Level.INFO, false)) {
            commitLeaderOnDrainer(h, PEER, N + 1);

            assertThat(h.state()).as("instrument: a commit the election admits is adopted")
                                 .isInstanceOf(LeaderElectionState.Led.class);
            assertThat(log.messages()).as("instrument: the capture sees the arm's log")
                                      .anyMatch(m -> m.startsWith("ReElecting: adopting post-election LeaderCommitted("))
                                      .noneMatch(m -> m.contains("skipping"));
        }
        OnDrainer.dispatch(h, new ClusterFsmEvent.Shutdown());
    }

    @Test
    void quorumWaitingEntry_kvHoldsANewerRecordOfALeaderAbsentFromTheView_endsInLed() {
        var h = harness();
        OnDrainer.dispatch(h, new ClusterFsmEvent.NodeAdded(SELF, List.of(SELF, PEER), seq()));
        kv.set(Option.some(new LeaderCommitted(KILLED, N)));

        OnDrainer.dispatch(h, new ClusterFsmEvent.QuorumEstablished());

        assertThat(h.state()).as("the waiting pull dispatched the record and the unconditional arm adopted it")
                             .isInstanceOf(LeaderElectionState.Led.class);
        assertThat(((LeaderElectionState.Led) h.state()).leader()).isEqualTo(KILLED);
        OnDrainer.dispatch(h, new ClusterFsmEvent.Shutdown());
    }
}
