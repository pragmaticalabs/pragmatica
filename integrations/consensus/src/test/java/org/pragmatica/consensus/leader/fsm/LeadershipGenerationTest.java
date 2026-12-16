/*
 *  Copyright (c) 2020-2025 Sergiy Yevtushenko.
 *
 *  Licensed under the Apache License, Version 2.0 (the "License");
 *  you may not use this file except in compliance with the License.
 */

package org.pragmatica.consensus.leader.fsm;

import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.fsm.ClusterFsmEvent;
import org.pragmatica.consensus.leader.LeaderManager.LeaderProposalHandler;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.io.TimeSpan;
import org.pragmatica.messaging.MessageRouter;
import org.pragmatica.statemachine.FsmTestHarness;

import static org.assertj.core.api.Assertions.assertThat;

/// #3980 D1 round 3b, E3: the leadership generation moves in the same step that stores the leader, so it moves with `isLeader` and not after the queued
/// leader-change reactions. A holder of one uninterrupted leadership reads one value; a lose-and-regain reads another although `isLeader` is true again.
class LeadershipGenerationTest {
    private static final NodeId SELF = new NodeId("node-1");
    private static final NodeId PEER = new NodeId("node-2");
    private static final TimeSpan LONG = TimeSpan.timeSpan(60).seconds();

    private static LeaderElectionContext context() {
        var held = new AtomicReference<LeaderElectionContext>();

        FsmTestHarness.<LeaderElectionState, ClusterFsmEvent>harness("leadership-generation-test",
                                                                   fsm -> {
                                                                       var ctx = new LeaderElectionContext(fsm,
                                                                                                           SELF,
                                                                                                           Option.<LeaderProposalHandler>none(),
                                                                                                           List.of(SELF, PEER),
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
                                                                                                           LONG,
                                                                                                           LONG,
                                                                                                           LeaderElectionDefaults.DEFAULT_LEADER_PING_FRESH_FN,
                                                                                                           LONG);
                                                                       held.set(ctx);
                                                                       return ctx.dormant();
                                                                   });
        return held.get();
    }

    @Test
    void sameLeaderStoredAgain_doesNotMoveTheGeneration() {
        var ctx = context();

        ctx.setCurrentLeader(Option.some(SELF));
        var held = ctx.leadershipGeneration();

        ctx.setCurrentLeader(Option.some(SELF));
        assertThat(ctx.isLeader()).as("instrument: self leads").isTrue();
        assertThat(ctx.leadershipGeneration()).as("one uninterrupted leadership reads one value").isEqualTo(held);
    }

    @Test
    void loseAndRegain_moveTheGeneration_whileIsLeaderIsTrueAgain() {
        var ctx = context();

        ctx.setCurrentLeader(Option.some(SELF));
        var first = ctx.leadershipGeneration();

        ctx.setCurrentLeader(Option.some(PEER));
        assertThat(ctx.isLeader()).as("instrument: leadership lost").isFalse();
        var lost = ctx.leadershipGeneration();

        ctx.setCurrentLeader(Option.some(SELF));
        assertThat(ctx.isLeader()).as("instrument: leadership regained").isTrue();
        assertThat(lost).as("the loss moved the generation").isNotEqualTo(first);
        assertThat(ctx.leadershipGeneration()).as("the regain moved it again: not the first leadership's value").isNotEqualTo(first).isNotEqualTo(lost);
    }

    @Test
    void leaderCleared_movesTheGeneration() {
        var ctx = context();

        ctx.setCurrentLeader(Option.some(SELF));
        var first = ctx.leadershipGeneration();

        ctx.setCurrentLeader(Option.none());
        assertThat(ctx.leadershipGeneration()).isNotEqualTo(first);
    }
}
