/*
 *  Copyright (c) 2020-2025 Sergiy Yevtushenko.
 *
 *  Licensed under the Apache License, Version 2.0 (the "License");
 *  you may not use this file except in compliance with the License.
 */

package org.pragmatica.consensus.leader.fsm;

import org.junit.jupiter.api.Test;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.fsm.ClusterFsmEvent;
import org.pragmatica.consensus.leader.LeaderManager.LeaderProposalHandler;
import org.pragmatica.consensus.leader.fsm.LeaderElectionEvents.ElectionTick;
import org.pragmatica.consensus.leader.fsm.LeaderElectionEvents.LeaderCommitted;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.io.TimeSpan;
import org.pragmatica.messaging.MessageRouter;
import org.pragmatica.statemachine.FsmTestHarness;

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
                                                 kv::get,
                                                 LONG,
                                                 LONG).dormant());
    }

    /// The killed leader committed at N, then died: `Led(KILLED)` moves to `ReElecting` with entryBaseline N.
    private static void leaderCommittedThenKilled(FsmTestHarness<LeaderElectionState, ClusterFsmEvent> h) {
        OnDrainer.dispatch(h, new ClusterFsmEvent.QuorumEstablished());
        OnDrainer.dispatch(h, new ClusterFsmEvent.NodeAdded(SELF, List.of(SELF, KILLED, PEER), seq()));
        OnDrainer.dispatch(h, new LeaderElectionEvents.ConsensusReady());
        commitLeaderOnDrainer(h, KILLED, N);
        assertThat(h.state()).as("instrument: the killed leader was adopted").isInstanceOf(LeaderElectionState.Led.class);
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
