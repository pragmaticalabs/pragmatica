/*
 *  Copyright (c) 2020-2025 Sergiy Yevtushenko.
 *
 *  Licensed under the Apache License, Version 2.0 (the "License");
 *  you may not use this file except in compliance with the License.
 */
package org.pragmatica.consensus.leader.fsm;

import static org.pragmatica.consensus.leader.fsm.LeaderInboundForTest.inbound;

import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.fsm.ClusterFsmEvent;
import org.pragmatica.consensus.leader.LeaderManager.LeaderProposalHandler;
import org.pragmatica.consensus.leader.fsm.LeaderElectionEvents.LeaderCommitted;
import org.pragmatica.consensus.leader.fsm.LeaderElectionEvents.PassiveDirectory;
import org.pragmatica.consensus.leader.fsm.LeaderView.LeaderPhase;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.io.TimeSpan;
import org.pragmatica.messaging.MessageRouter;
import org.pragmatica.statemachine.Fsm;
import org.pragmatica.statemachine.FsmTestHarness;

import static org.assertj.core.api.Assertions.assertThat;
import static org.pragmatica.consensus.leader.fsm.LeaderElectionEvents.LeaderCommitted.leaderCommitted;

/// #3846 edit round, v3855q survivors of the `LeaderView` accessors: the view is what every reader outside the package
/// holds, and each accessor must answer from the context, state for state. A reader that mapped one phase to another
/// (`PASSIVE` read as `DORMANT`, `LED` as `ELECTING`), or that answered `isLeader`, `replaying` or `nextViewSequence` with a
/// constant, read a different election than the one running. Each row drives the context to the value under test and reads
/// it through the view; the first assertion of a row is the instrument (the state the row built).
class LeaderViewAccessorsTest {
    private static final NodeId SELF = new NodeId("core-0");
    private static final NodeId OTHER = new NodeId("core-1");
    private static final List<NodeId> CORES = List.of(SELF, OTHER);
    private static final TimeSpan LONG = TimeSpan.timeSpan(60).seconds();

    private final AtomicReference<Option<LeaderCommitted>> kvLeader = new AtomicReference<>(Option.none());
    private final AtomicLong viewSequence = new AtomicLong();
    private FsmTestHarness<LeaderElectionState, ClusterFsmEvent> harness;
    private LeaderElectionContext ctx;
    private LeaderView view;

    @AfterEach
    void tearDown() {
        inbound(ctx).stop();
    }

    @Test
    void phase_ofADormantNode_isDormant() {
        startDormant();

        assertThat(harness.state()).as("instrument: the node is Dormant")
                                   .isInstanceOf(LeaderElectionState.Dormant.class);
        assertThat(view.phase()).isEqualTo(LeaderPhase.DORMANT);
    }

    @Test
    void phase_ofAPassiveNode_isPassive() {
        startDormant();
        OnDrainer.dispatch(harness, new PassiveDirectory(CORES));

        assertThat(harness.state()).as("instrument: the node is Passive")
                                   .isInstanceOf(LeaderElectionState.Passive.class);
        assertThat(view.phase()).isEqualTo(LeaderPhase.PASSIVE);
    }

    @Test
    void phase_ofALedNode_isLed() {
        startLedBy(OTHER);

        assertThat(harness.state()).as("instrument: the node is Led")
                                   .isInstanceOf(LeaderElectionState.Led.class);
        assertThat(view.phase()).isEqualTo(LeaderPhase.LED);
    }

    @Test
    void isLeader_isFalseWhenAPeerLeads_andTrueWhenSelfLeads() {
        startLedBy(OTHER);

        assertThat(view.currentLeader()).as("instrument: a peer leads")
                                        .isEqualTo(Option.some(OTHER));
        assertThat(view.isLeader()).isFalse();

        tearDown();
        startLedBy(SELF);

        assertThat(view.currentLeader()).as("instrument: self leads")
                                        .isEqualTo(Option.some(SELF));
        assertThat(view.isLeader()).isTrue();
    }

    @Test
    void replaying_readsTheInstalledReplaySource() {
        startDormant();

        assertThat(view.replaying()).as("no replay source installed: not replaying")
                                    .isFalse();

        ctx.installReplaySource(() -> true);

        assertThat(ctx.replaying()).as("instrument: the context itself replays")
                                   .isTrue();
        assertThat(view.replaying()).isTrue();
    }

    @Test
    void nextViewSequence_isOneAboveTheHighestObservedSequence() {
        startDormant();

        assertThat(view.nextViewSequence()).as("nothing observed yet")
                                           .isEqualTo(1L);

        OnDrainer.run(ctx, () -> inbound(ctx).viewSequenceObserved(41L));

        assertThat(view.nextViewSequence()).as("one above the observed sequence, not a constant")
                                           .isEqualTo(42L);
    }

    private void startLedBy(NodeId leader) {
        startDormant();
        OnDrainer.dispatch(harness, new ClusterFsmEvent.NodeAdded(OTHER, CORES, viewSequence.incrementAndGet()));
        kvLeader.set(Option.some(leaderCommitted(leader, 5)));
        OnDrainer.dispatch(harness, new ClusterFsmEvent.QuorumEstablished());
    }

    private void startDormant() {
        var router = MessageRouter.mutable();

        harness = FsmTestHarness.<LeaderElectionState, ClusterFsmEvent>harness("leader-view-accessors",
                                                                               fsm -> context(fsm, router).dormant());
        ctx = harness.state()
                     .ctx();
        view = LeaderView.leaderView(ctx);
    }

    private LeaderElectionContext context(Fsm<LeaderElectionState, ClusterFsmEvent> fsm, MessageRouter router) {
        LeaderProposalHandler neverSettling = (_, _) -> Promise.promise();

        return new LeaderElectionContext(fsm, SELF, Option.some(neverSettling), CORES, router, LONG, LONG, LONG, LONG,
                                         LeaderElectionDefaults.DEFAULT_STUCK_ELECTION_THRESHOLD,
                                         LeaderElectionDefaults.DEFAULT_JITTER_SOURCE,
                                         LeaderElectionDefaults.DEFAULT_RABIA_TERM_SUPPLIER,
                                         () -> true, kvLeader::get, LONG, LONG);
    }
}
