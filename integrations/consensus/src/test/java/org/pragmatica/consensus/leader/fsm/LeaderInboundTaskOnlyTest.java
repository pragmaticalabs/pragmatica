/*
 *  Copyright (c) 2020-2025 Sergiy Yevtushenko.
 *
 *  Licensed under the Apache License, Version 2.0 (the "License");
 *  you may not use this file except in compliance with the License.
 */
package org.pragmatica.consensus.leader.fsm;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.fsm.ClusterFsmEvent;
import org.pragmatica.consensus.fsm.ClusterFsmEvent.NodeAdded;
import org.pragmatica.consensus.fsm.ClusterFsmEvent.NodeGone;
import org.pragmatica.consensus.leader.LeaderManager.LeaderProposalHandler;
import org.pragmatica.consensus.leader.LeaderNotification.LeaderChange;
import org.pragmatica.consensus.net.NetworkMessage.LeaderPreVoteRequest;
import org.pragmatica.consensus.net.NetworkMessage.LeaderPreVoteResponse;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.io.TimeSpan;
import org.pragmatica.messaging.MessageRouter;
import org.pragmatica.statemachine.Fsm;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.pragmatica.consensus.leader.fsm.LeaderInboundForTest.inbound;

/// #3846 L4b, rulings R1 and R2.
///
/// R1: every member of [LeaderInbound] that keeps a context mutator out of the foreign package (`votersChanged`,
/// `viewChanged`, `peerRemoved`, `viewSequenceObserved`, `preVoteRequest`, `preVoteResponse`) acts only inside a task of the
/// node's order; called from any other thread it is refused, counted, and the context is unchanged. Each case pairs the
/// refusal with a control, the same call inside `serially`, which is not refused and (for the four that write) DOES change
/// the snapshot: a snapshot that no call could move would pass the refusal without proving it.
///
/// R2: a `LeaderCommitted` that reaches a node in `Dormant` (no arm for it, the event is ignored) still advances the
/// view-sequence baseline, because production OBSERVES the sequence before it dispatches the commit
/// (`LeaderManager.commitLeader(leader, viewSequence)`), and the observation does not depend on the state.
class LeaderInboundTaskOnlyTest {
    private static final NodeId SELF = new NodeId("core-0");
    private static final NodeId PEER = new NodeId("core-1");
    private static final NodeId OUTSIDER = new NodeId("core-9");
    private static final List<NodeId> CORES = List.of(SELF, PEER);
    private static final TimeSpan LONG = TimeSpan.timeSpan(60).seconds();
    private static final String FOREIGN = "non-task-caller-3846";

    private Fsm<LeaderElectionState, ClusterFsmEvent> fsm;

    /// What the context offers to read, taken on the test thread (the view reads are lock-free).
    record Snapshot(String state, List<NodeId> topology, long nextViewSequence, boolean outsiderEligible) {
        static Snapshot snapshot(LeaderElectionContext ctx) {
            return new Snapshot(ctx.current().getClass().getSimpleName(),
                                ctx.currentTopology(),
                                ctx.nextViewSequence(),
                                ctx.isEligible(OUTSIDER));
        }
    }

    static List<Arguments> taskOnlyMembers() {
        return List.of(Arguments.of("votersChanged",
                                    (Consumer<LeaderInbound>) in -> in.votersChanged(List.of(SELF, PEER, OUTSIDER)),
                                    true),
                       Arguments.of("viewChanged",
                                    (Consumer<LeaderInbound>) in -> in.viewChanged(new NodeGone(PEER, List.of(SELF), 7L)),
                                    true),
                       Arguments.of("peerRemoved",
                                    (Consumer<LeaderInbound>) in -> in.peerRemoved(PEER),
                                    true),
                       Arguments.of("viewSequenceObserved",
                                    (Consumer<LeaderInbound>) in -> in.viewSequenceObserved(41L),
                                    true),
                       Arguments.of("preVoteRequest",
                                    (Consumer<LeaderInbound>) in -> in.preVoteRequest(new LeaderPreVoteRequest(PEER, PEER, 1L)),
                                    false),
                       Arguments.of("preVoteResponse",
                                    (Consumer<LeaderInbound>) in -> in.preVoteResponse(new LeaderPreVoteResponse(PEER, PEER, 1L, true)),
                                    false));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("taskOnlyMembers")
    void taskOnlyMember_calledFromANonTaskThread_isRefusedAndTheContextIsUnchanged(String name,
                                                                                   Consumer<LeaderInbound> call) throws InterruptedException {
        var ctx = dormantContext();

        try {
            seedView(ctx);

            var before = Snapshot.snapshot(ctx);
            var refusedBefore = ctx.refusedInboundForTest();
            var thrown = onNonTaskThread(() -> call.accept(inbound(ctx)));

            assertThat(thrown.get()).as("the refusal is a counted no-op, not a throw")
                                    .isNull();
            assertThat(ctx.refusedInboundForTest() - refusedBefore).as("the refusal is counted once")
                                                                   .isEqualTo(1L);
            assertThat(Snapshot.snapshot(ctx)).as("Ctx is unchanged by the refused call")
                                              .isEqualTo(before);
        } finally {
            inbound(ctx).stop();
        }
    }

    @ParameterizedTest(name = "control: {0}")
    @MethodSource("taskOnlyMembers")
    void taskOnlyMember_calledInsideATask_isNotRefused_andTheWritingOnesMoveTheSnapshot(String name,
                                                                                         Consumer<LeaderInbound> call,
                                                                                         boolean writes) {
        var ctx = dormantContext();

        try {
            seedView(ctx);

            var before = Snapshot.snapshot(ctx);
            var refusedBefore = ctx.refusedInboundForTest();

            inbound(ctx).serially(() -> call.accept(inbound(ctx)));

            assertThat(ctx.refusedInboundForTest() - refusedBefore).as("a call inside a task is not refused")
                                                                   .isZero();
            assertThat(Snapshot.snapshot(ctx).equals(before)).as("instrument: a writing member moves the snapshot")
                                                             .isEqualTo(!writes);
        } finally {
            inbound(ctx).stop();
        }
    }

    @Test
    void leaderCommitted_whileDormant_stillAdvancesTheViewSequence() {
        var ctx = dormantContext();

        try {
            assertThat(ctx.nextViewSequence()).as("instrument: nothing observed yet")
                                              .isEqualTo(1L);
            LeaderCommits.commitLeader(LeaderView.leaderView(ctx), inbound(ctx), PEER, 5L);

            assertThat(ctx.current()).as("Dormant has no arm for the commit: the event is ignored")
                                     .isInstanceOf(LeaderElectionState.Dormant.class);
            assertThat(ctx.nextViewSequence()).as("the sequence was observed before the dispatch, state-independent")
                                              .isEqualTo(6L);
        } finally {
            inbound(ctx).stop();
        }
    }

    private static void seedView(LeaderElectionContext ctx) {
        inbound(ctx).serially(() -> inbound(ctx).viewChanged(new NodeAdded(PEER, List.of(SELF, PEER), 3L)));
    }

    private static AtomicReference<Throwable> onNonTaskThread(Runnable call) throws InterruptedException {
        var thrown = new AtomicReference<Throwable>();
        var caller = Thread.ofPlatform()
                           .name(FOREIGN)
                           .start(() -> runCapturing(call, thrown));

        assertThat(caller.join(Duration.ofSeconds(10))).as("instrument: the non-task caller finished")
                                                       .isTrue();

        return thrown;
    }

    private static void runCapturing(Runnable call, AtomicReference<Throwable> thrown) {
        try {
            call.run();
        } catch (Throwable failure) {
            thrown.set(failure);
        }
    }

    private static void ignoreChange(LeaderChange change) {}

    private LeaderElectionContext dormantContext() {
        var router = MessageRouter.mutable();

        router.addRoute(LeaderChange.class, LeaderInboundTaskOnlyTest::ignoreChange);
        fsm = Fsm.<LeaderElectionState, ClusterFsmEvent> fsm("leader-inbound-task-only",
                                                                 f -> context(f, router).dormant());

        return fsm.current()
                  .ctx();
    }

    private static LeaderElectionContext context(Fsm<LeaderElectionState, ClusterFsmEvent> fsm, MessageRouter router) {
        var proposal = Promise.<Unit>promise();
        LeaderProposalHandler pending = (_, _) -> proposal;

        return new LeaderElectionContext(fsm,
                                         SELF,
                                         Option.some(pending),
                                         CORES,
                                         router,
                                         LONG,
                                         LONG,
                                         LONG,
                                         LONG,
                                         LeaderElectionDefaults.DEFAULT_STUCK_ELECTION_THRESHOLD,
                                         LeaderElectionDefaults.DEFAULT_JITTER_SOURCE,
                                         LeaderElectionDefaults.DEFAULT_RABIA_TERM_SUPPLIER,
                                         () -> false,
                                         Option::none,
                                         LONG,
                                         LONG,
                                         LONG,
                                         _ -> true,
                                         LONG);
    }
}
