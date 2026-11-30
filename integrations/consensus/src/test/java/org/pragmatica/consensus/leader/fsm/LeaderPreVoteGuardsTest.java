/*
 *  Copyright (c) 2020-2025 Sergiy Yevtushenko.
 *
 *  Licensed under the Apache License, Version 2.0 (the "License");
 *  you may not use this file except in compliance with the License.
 */
package org.pragmatica.consensus.leader.fsm;

import java.lang.reflect.Method;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;

import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.fsm.ClusterFsmEvent;
import org.pragmatica.consensus.net.NetworkMessage.LeaderPreVoteRequest;
import org.pragmatica.consensus.net.NetworkMessage.LeaderPreVoteResponse;
import org.pragmatica.consensus.net.NetworkServiceMessage.Send;
import org.pragmatica.lang.Option;
import org.pragmatica.messaging.MessageRouter;
import org.pragmatica.statemachine.FsmTestHarness;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import static org.pragmatica.consensus.leader.fsm.PinNode.PEER_A;
import static org.pragmatica.consensus.leader.fsm.PinNode.PEER_B;
import static org.assertj.core.api.Assertions.assertThat;

/// #3855 edit round: the pre-vote's own guards, one row per guard, each against a node whose timers are all long, so the
/// row calls the entry point itself ([LeaderPreVote#onRoundTimeout], [LeaderPreVote#onRetry], a response, the verdict) with the
/// stale input the guard exists to refuse. Every call runs as one task of the node's serial order ([OnDrainer]), as the timers
/// and the network do. A row asserts what the guard keeps (no round, no verdict, the round still asking), never a log line.
@Timeout(60)
class LeaderPreVoteGuardsTest {
    /// A round timeout names the round it was armed for; a timeout of another round is not this round's: it refrains from nothing.
    /// Observed through the round still asking: the doubting answer of round 1 still counts and the majority confirms the doubt.
    @Test
    void roundTimeoutOfAnotherRound_leavesTheRoundAsking() {
        var h = PinNode.ledUnderPeerA(MessageRouter.mutable(), _ -> true);

        try {
            var ctx = PinNode.ctxOf(h);
            var preVote = suspectedPreVote(h);

            OnDrainer.run(ctx, () -> preVote.onRoundTimeout(PEER_A, 99L));
            OnDrainer.run(ctx, () -> preVote.onResponse(doubt(PEER_B, 1L)));
            OnDrainer.drained(ctx);
            assertThat(h.state()).as("round 1 still asked: the stale round timeout did not close it, so PEER_B's doubt was counted")
                      .isInstanceOf(LeaderElectionState.ReElecting.class);
        } finally {
            PinNode.shutdown(h);
        }
    }

    /// Control of the row above: the timeout of the round itself closes it, so the same doubt is no longer counted.
    @Test
    void roundTimeoutOfTheRound_closesTheRound_aLateDoubtIsNotCounted() {
        var h = PinNode.ledUnderPeerA(MessageRouter.mutable(), _ -> true);

        try {
            var ctx = PinNode.ctxOf(h);
            var preVote = suspectedPreVote(h);

            OnDrainer.run(ctx, () -> preVote.onRoundTimeout(PEER_A, 1L));
            OnDrainer.run(ctx, () -> preVote.onResponse(doubt(PEER_B, 1L)));
            OnDrainer.drained(ctx);
            assertThat(h.state()).as("round 1 was closed by its own timeout: the late doubt deposed nobody")
                      .isInstanceOf(LeaderElectionState.Led.class);
        } finally {
            PinNode.shutdown(h);
        }
    }

    /// A retry names the round whose timeout armed it; a retry of another round opens no round 2 while the leader is suspected.
    @Test
    void retryOfAnotherRound_opensNoRound() {
        var sends = new CopyOnWriteArrayList<Send>();
        var h = PinNode.ledUnderPeerA(routerCapturing(sends), _ -> true);

        try {
            var ctx = PinNode.ctxOf(h);
            var preVote = suspectedPreVote(h);

            OnDrainer.run(ctx, () -> preVote.onRoundTimeout(PEER_A, 1L));
            OnDrainer.run(ctx, () -> preVote.onRetry(PEER_A, 99L));
            assertThat(requestRounds(sends)).as("a retry of round 99 is not round 1's retry: no round 2 is asked")
                      .doesNotContain(2L);
            OnDrainer.run(ctx, () -> preVote.onRetry(PEER_A, 1L));
            assertThat(requestRounds(sends)).as("control: the retry of round 1 itself opens round 2 (the leader is still suspected)")
                      .contains(2L);
        } finally {
            PinNode.shutdown(h);
        }
    }

    /// The retry asks again only while the follower still suspects the leader: a leader still in the stored view is not
    /// suspected, so the retry ends the episode and asks nobody.
    @Test
    void retryAfterTheSuspicionLifted_opensNoRound() {
        var sends = new CopyOnWriteArrayList<Send>();
        var h = PinNode.ledUnderPeerA(routerCapturing(sends), _ -> true);

        try {
            var ctx = PinNode.ctxOf(h);
            var led = PinNode.ledHandle(h);
            var preVote = installed(ctx);

            assertThat(ctx.current()).as("instrument: the leader is still in the stored view, so Led does not suspect it")
                      .isInstanceOfSatisfying(LeaderElectionState.Led.class, led1 -> assertThat(led1.isLeaderSuspected()).isFalse());
            OnDrainer.run(ctx, () -> preVote.suspect(PEER_A, led));
            OnDrainer.run(ctx, () -> preVote.onRoundTimeout(PEER_A, 1L));
            OnDrainer.run(ctx, () -> preVote.onRetry(PEER_A, 1L));
            assertThat(requestRounds(sends)).as("the suspicion lifted before the retry: no round 2")
                      .doesNotContain(2L);
        } finally {
            PinNode.shutdown(h);
        }
    }

    /// An episode that ended is not live even while another episode is: the verdict built for the ended one dispatches
    /// nothing (the guard compares the episode itself, not "some episode exists").
    @Test
    void verdictOfAnEndedEpisode_whileAnotherEpisodeIsLive_dispatchesNothing() throws ReflectiveOperationException {
        var h = PinNode.ledUnderPeerA(MessageRouter.mutable(), _ -> true);

        try {
            var ctx = PinNode.ctxOf(h);
            var led = PinNode.ledHandle(h);
            var preVote = installed(ctx);

            assertThat(ctx.removeFromView(PEER_A)).as("instrument: the leader left the stored view, so Led honours a verdict").isTrue();
            OnDrainer.run(ctx, () -> preVote.suspect(PEER_A, led));
            var ended = currentEpisode(preVote);
            var verdict = verdictMethod(ended);

            preVote.cancel(PEER_A);
            OnDrainer.run(ctx, () -> preVote.suspect(PEER_B, led));
            assertThat(currentEpisode(preVote)).as("instrument: another episode is live").isNotSameAs(ended);
            OnDrainer.run(ctx, () -> invokeVerdict(verdict, preVote, ended));
            OnDrainer.drained(ctx);
            assertThat(h.state()).as("the ended episode's verdict deposed nobody although another episode is live")
                      .isInstanceOf(LeaderElectionState.Led.class);
        } finally {
            PinNode.shutdown(h);
        }
    }

    private static LeaderPreVote suspectedPreVote(FsmTestHarness<LeaderElectionState, ClusterFsmEvent> h) {
        var ctx = PinNode.ctxOf(h);
        var led = PinNode.ledHandle(h);
        var preVote = installed(ctx);

        assertThat(ctx.removeFromView(PEER_A)).as("instrument: the leader left the stored view, so Led honours a verdict").isTrue();
        OnDrainer.run(ctx, () -> preVote.suspect(PEER_A, led));

        return preVote;
    }

    private static LeaderPreVote installed(LeaderElectionContext ctx) {
        ctx.enablePreVote(PinNode.LONG);

        return ctx.preVote().unwrap();
    }

    private static Object currentEpisode(LeaderPreVote preVote) throws ReflectiveOperationException {
        var field = LeaderPreVote.class.getDeclaredField("episode");

        field.setAccessible(true);

        return ((Option<?>) field.get(preVote)).unwrap();
    }

    private static Method verdictMethod(Object episode) throws ReflectiveOperationException {
        var verdict = LeaderPreVote.class.getDeclaredMethod("verdict", episode.getClass(), NodeId.class);

        verdict.setAccessible(true);

        return verdict;
    }

    private static void invokeVerdict(Method verdict, LeaderPreVote preVote, Object episode) {
        try {
            verdict.invoke(preVote, episode, PEER_A);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("verdict is not reachable: " + e, e);
        }
    }

    private static LeaderPreVoteResponse doubt(NodeId sender, long round) {
        return new LeaderPreVoteResponse(sender, PEER_A, round, false);
    }

    private static List<Long> requestRounds(List<Send> sends) {
        return sends.stream()
                    .map(Send::payload)
                    .filter(LeaderPreVoteRequest.class::isInstance)
                    .map(LeaderPreVoteRequest.class::cast)
                    .map(LeaderPreVoteRequest::round)
                    .toList();
    }

    private static MessageRouter routerCapturing(List<Send> sends) {
        var router = MessageRouter.mutable();

        router.addRoute(Send.class, (Consumer<Send>) sends::add);

        return router;
    }
}
