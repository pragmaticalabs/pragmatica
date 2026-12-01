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
import org.pragmatica.consensus.leader.fsm.LeaderElectionEvents.LeaderCommitted;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.io.TimeSpan;
import org.pragmatica.messaging.MessageRouter;
import org.pragmatica.statemachine.FsmTestHarness;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.pragmatica.consensus.fsm.Observations.seq;
import static org.pragmatica.consensus.leader.fsm.LeaderCommits.commitLeaderOnDrainer;

/// #3846 S9 (L3b2, ruling R-L3b2-1): the view sequence a `LeaderCommitted` carries is observed by the FSM arm that handles
/// it, with NO observation made by the test (the push boundary's observation, `LeaderManager#commitLeader`, is not part of
/// this instrument: the event goes straight to the drainer).
///
/// - Ordering rows, one per state: in `Electing`, in `ReElecting` and in `Led`'s idempotent-replay return, the observation
///   PRECEDES the arm's decision. `Electing` / `ReElecting` decide by `committedViewSequence() > entryBaseline`, so a commit
///   at N+1 is adopted only if the arm's own observation of N+1 ran first; `Led` returns early for the adopted leader, so the
///   observation of a replay's higher sequence is made only if it runs before that return.
/// - The max-merge row: the baseline is N; an arm then observes N-1 (a snapshot replay of an older pushed record).
///   `committedViewSequence` stays N. ENFORCER: the max-merge in `LeaderElectionContext#observeViewSequence`; a plain set
///   there regresses the baseline and this row goes RED.
class LeaderArmObservationTest {
    private static final NodeId SELF = new NodeId("node-1");
    private static final NodeId KILLED = new NodeId("node-2");
    private static final NodeId PEER = new NodeId("node-3");
    private static final long N = 5L;
    private static final TimeSpan LONG = TimeSpan.timeSpan(60).seconds();

    private FsmTestHarness<LeaderElectionState, ClusterFsmEvent> harness() {
        LeaderProposalHandler neverSettling = (candidate, viewSeq) -> Promise.promise();

        return FsmTestHarness.<LeaderElectionState, ClusterFsmEvent> harness("leader-arm-observation-test",
                                                                             fsm -> new LeaderElectionContext(fsm,
                                                                                                              SELF,
                                                                                                              Option.some(neverSettling),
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
                                                                                                              Option::none,
                                                                                                              LONG,
                                                                                                              LONG).dormant());
    }

    /// Electing entered at baseline N (the baseline is observed on the drainer, as the push boundary would have).
    private static void electingAtBaselineN(FsmTestHarness<LeaderElectionState, ClusterFsmEvent> h) {
        OnDrainer.dispatch(h, new ClusterFsmEvent.QuorumEstablished());
        OnDrainer.dispatch(h, new ClusterFsmEvent.NodeAdded(SELF, List.of(SELF, PEER), seq()));
        var ctx = h.state().ctx();

        OnDrainer.run(ctx, () -> ctx.observeViewSequence(N));
        OnDrainer.dispatch(h, new LeaderElectionEvents.ConsensusReady());
        OnDrainer.dispatch(h, new LeaderElectionEvents.KvSyncGraceTimeout());
        assertThat(h.state()).as("instrument: the grace fall-through entered Electing")
                             .isInstanceOf(LeaderElectionState.Electing.class);
        assertThat(((LeaderElectionState.Electing) h.state()).entryBaseline()).as("instrument: baseline N")
                                                                              .isEqualTo(N);
    }

    /// `Led(KILLED)` adopted at N, then the leader died: `ReElecting` with entryBaseline N.
    private static void reElectingAtBaselineN(FsmTestHarness<LeaderElectionState, ClusterFsmEvent> h) {
        ledUnderKilledAtN(h);
        OnDrainer.dispatch(h, new ClusterFsmEvent.NodeGone(KILLED, List.of(SELF, PEER), seq()));
        assertThat(h.state()).as("instrument: the death moved the node to ReElecting")
                             .isInstanceOf(LeaderElectionState.ReElecting.class);
        assertThat(((LeaderElectionState.ReElecting) h.state()).entryBaseline()).as("instrument: baseline N")
                                                                                .isEqualTo(N);
    }

    private static void ledUnderKilledAtN(FsmTestHarness<LeaderElectionState, ClusterFsmEvent> h) {
        OnDrainer.dispatch(h, new ClusterFsmEvent.QuorumEstablished());
        OnDrainer.dispatch(h, new ClusterFsmEvent.NodeAdded(SELF, List.of(SELF, KILLED, PEER), seq()));
        OnDrainer.dispatch(h, new LeaderElectionEvents.ConsensusReady());
        commitLeaderOnDrainer(h, KILLED, N);
        assertThat(h.state()).as("instrument: the killed leader was adopted at N")
                             .isInstanceOf(LeaderElectionState.Led.class);
        assertThat(h.state().ctx().committedViewSequence()).as("instrument: the baseline is N")
                                                           .isEqualTo(N);
    }

    private static void commitWithoutObserving(FsmTestHarness<LeaderElectionState, ClusterFsmEvent> h, NodeId leader, long sequence) {
        OnDrainer.dispatch(h, LeaderCommitted.leaderCommitted(leader, sequence));
    }

    /// Ordering row, Electing: the commit at N+1 is the first the node hears of N+1. The arm adopts it only because its
    /// observation of N+1 runs before `committedViewSequence() > entryBaseline` is read.
    @Test
    void electing_commitAboveBaseline_isObservedBeforeTheDecision_andAdopted() {
        var h = harness();

        electingAtBaselineN(h);
        commitWithoutObserving(h, PEER, N + 1);

        assertThat(h.state()).as("the arm observed N+1 first, so the post-election commit is adopted")
                             .isInstanceOf(LeaderElectionState.Led.class);
        assertThat(((LeaderElectionState.Led) h.state()).leader()).isEqualTo(PEER);
        assertThat(h.state().ctx().committedViewSequence()).isEqualTo(N + 1);
        OnDrainer.dispatch(h, new ClusterFsmEvent.Shutdown());
    }

    /// Ordering row, ReElecting: as above, from the death of an adopted leader.
    @Test
    void reElecting_commitAboveBaseline_isObservedBeforeTheDecision_andAdopted() {
        var h = harness();

        reElectingAtBaselineN(h);
        commitWithoutObserving(h, PEER, N + 1);

        assertThat(h.state()).as("the arm observed N+1 first, so the post-election commit is adopted")
                             .isInstanceOf(LeaderElectionState.Led.class);
        assertThat(((LeaderElectionState.Led) h.state()).leader()).isEqualTo(PEER);
        assertThat(h.state().ctx().committedViewSequence()).isEqualTo(N + 1);
        OnDrainer.dispatch(h, new ClusterFsmEvent.Shutdown());
    }

    /// Ordering row, Led's idempotent-replay return: the adopted leader's record replays at a higher sequence; the arm
    /// returns without a transition, and the observation of that sequence was made before the return.
    @Test
    void led_idempotentReplay_isObservedBeforeTheReturn() {
        var h = harness();

        ledUnderKilledAtN(h);
        commitWithoutObserving(h, KILLED, N + 3);

        assertThat(h.state()).as("an idempotent replay is no transition")
                             .isInstanceOf(LeaderElectionState.Led.class);
        assertThat(((LeaderElectionState.Led) h.state()).leader()).isEqualTo(KILLED);
        assertThat(h.state().ctx().committedViewSequence()).as("the replay's sequence was observed before the early return")
                                                           .isEqualTo(N + 3);
        OnDrainer.dispatch(h, new ClusterFsmEvent.Shutdown());
    }

    /// Max-merge row, Led: the baseline is N; an arm then observes N-1 (an older pushed record from a replay).
    /// The baseline stays N: a plain set in `observeViewSequence` would regress it to N-1.
    @Test
    void led_olderCommitAfterTheBaseline_doesNotRegressIt() {
        var h = harness();

        ledUnderKilledAtN(h);
        commitWithoutObserving(h, KILLED, N - 1);

        assertThat(h.state().ctx().committedViewSequence()).as("an arm's observation of N-1 never lowers the baseline N")
                                                           .isEqualTo(N);
        OnDrainer.dispatch(h, new ClusterFsmEvent.Shutdown());
    }

    /// Max-merge row, Electing: the same failure input in a state whose decision reads the baseline.
    @Test
    void electing_olderCommitAfterTheBaseline_doesNotRegressIt() {
        var h = harness();

        electingAtBaselineN(h);
        commitWithoutObserving(h, PEER, N - 1);

        assertThat(h.state()).as("instrument: an older record is not adopted by the election")
                             .isInstanceOf(LeaderElectionState.Electing.class);
        assertThat(h.state().ctx().committedViewSequence()).as("an arm's observation of N-1 never lowers the baseline N")
                                                           .isEqualTo(N);
        OnDrainer.dispatch(h, new ClusterFsmEvent.Shutdown());
    }
}
