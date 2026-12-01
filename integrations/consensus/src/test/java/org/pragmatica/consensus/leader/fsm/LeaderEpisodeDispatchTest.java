/*
 *  Copyright (c) 2020-2025 Sergiy Yevtushenko.
 *
 *  Licensed under the Apache License, Version 2.0 (the "License");
 *  you may not use this file except in compliance with the License.
 */
package org.pragmatica.consensus.leader.fsm;

import java.lang.reflect.Modifier;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.fsm.ClusterFsmEvent;
import org.pragmatica.consensus.leader.LeaderManager.LeaderProposalHandler;
import org.pragmatica.consensus.leader.fsm.LeaderElectionEvents.LeaderCommitted;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.io.TimeSpan;
import org.pragmatica.lang.utils.OwnerLifetime;
import org.pragmatica.messaging.MessageRouter;
import org.pragmatica.statemachine.Fsm;
import org.pragmatica.statemachine.FsmTestHarness;
import org.pragmatica.statemachine.TransitionRequest;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/// #3846 lane C1, INV-E: the handle's own dispatch (`EpisodeHandle#dispatch`), its liveness read (`isCurrent`), the
/// handle a handler mints from its request (`handlerEpisode`) and the public read of `current()`. Deterministic rows
/// (latches, no sleeps); the FSM is driven the way production drives it, through the drainer ([OnDrainer]).
///
/// The request of `handlerEpisode` is a test double that answers `lifetime()` with the entry the Fsm holds: a real
/// [TransitionRequest] exists only inside a dispatch frame, and no handler mints from it before lane St. The frame
/// refusal itself is lane S's (`TransitionRequestFrameTest`).
class LeaderEpisodeDispatchTest {
    private static final NodeId SELF = new NodeId("node-1");
    private static final NodeId PEER = new NodeId("node-2");
    private static final NodeId PEER_B = new NodeId("node-3");
    private static final List<NodeId> CORES = List.of(SELF, PEER, PEER_B);
    private static final TimeSpan LONG = TimeSpan.timeSpan(60).seconds();
    private static final long FOREIGN_WITHIN_SECONDS = 10;

    private FsmTestHarness<LeaderElectionState, ClusterFsmEvent> harness;
    private LeaderElectionContext ctx;
    private final AtomicReference<RuntimeException> foreignRefusal = new AtomicReference<>();

    @AfterEach
    void stopTimers() {
        if (harness != null) {
            OnDrainer.dispatch(ctx, new ClusterFsmEvent.Shutdown());
        }
    }

    // ---- EpisodeHandle.dispatch ----
    @Test
    void dispatch_ofTheLiveEntry_onTheDrainer_reachesTheFsm() {
        start();
        var live = handleOfTheCurrentEntry();
        var before = harness.state();

        OnDrainer.run(ctx, () -> live.dispatch(new ClusterFsmEvent.QuorumEstablished()));

        assertThat(harness.state()).as("a live episode's dispatch did not reach the FSM").isNotSameAs(before);
    }

    @Test
    void dispatch_ofAnExitedEntry_onTheDrainer_isRefused() {
        var stale = exitQuorumWaiting();
        var exited = harness.state();

        OnDrainer.run(ctx, () -> stale.dispatch(new ClusterFsmEvent.QuorumEstablished()));

        assertThat(harness.state()).as("an event of a left episode reached the state that replaced it").isSameAs(exited);
        assertThat(ctx.confinementBreachesForTest()).as("an on-drainer refusal is not a confinement breach").isZero();
    }

    @Test
    void dispatch_offTheDrainer_onALiveHandle_throwsThroughTheConfinementBreach() {
        start();
        var live = handleOfTheCurrentEntry();
        var before = harness.state();

        onForeignThread(() -> live.dispatch(new ClusterFsmEvent.QuorumEstablished()));

        assertThat(foreignRefusal.get()).as("a foreign dispatch was not refused by a throw")
                                        .isInstanceOf(IllegalStateException.class)
                                        .hasMessageContaining("#3605 confinement rule");
        assertThat(ctx.confinementBreachesForTest()).as("the breach is counted").isEqualTo(1);
        assertThat(harness.state()).as("a foreign thread moved the FSM").isSameAs(before);
    }

    @Test
    void dispatch_offTheDrainer_onADeadHandle_stillThrows_neverASilentRefusal() {
        var stale = exitQuorumWaiting();

        onForeignThread(() -> stale.dispatch(new ClusterFsmEvent.QuorumEstablished()));

        assertThat(foreignRefusal.get()).as("a foreign dispatch on a dead handle was absorbed as a refusal")
                                        .isInstanceOf(IllegalStateException.class);
        assertThat(ctx.confinementBreachesForTest()).as("the breach is counted").isEqualTo(1);
    }

    // ---- EpisodeHandle.onResult / schedule (A9): steps bound to the handle's origin, refused by the Fsm start check ----
    @Test
    void onResult_ofTheLiveEntry_reachesTheFsmInOrder() {
        start();
        var live = handleOfTheCurrentEntry();
        var before = harness.state();

        live.onResult(Promise.success("done"), _ -> new ClusterFsmEvent.QuorumEstablished());
        OnDrainer.drained(ctx);

        assertThat(harness.state()).as("a live episode's promise result did not reach the FSM").isNotSameAs(before);
    }

    @Test
    void onResult_ofAnExitedEntry_isRefusedByTheOriginStartCheck() {
        var stale = exitQuorumWaiting();
        var exited = harness.state();

        stale.onResult(Promise.success("late"), _ -> new ClusterFsmEvent.QuorumEstablished());
        OnDrainer.drained(ctx);

        assertThat(harness.state()).as("a promise result of a left episode reached the state that replaced it")
                                   .isSameAs(exited);
    }

    @Test
    void onResult_ofAMissingLifetime_bindsToTheEndedLifetime_andDispatchesNothing() {
        start();
        var before = harness.state();

        ctx.entryEpisode(null).onResult(Promise.success("none"), _ -> new ClusterFsmEvent.QuorumEstablished());
        OnDrainer.drained(ctx);

        assertThat(harness.state()).as("a handle over a missing lifetime moved the FSM").isSameAs(before);
    }

    /// Timer rows: `schedule` returns the scheduler's one-shot handle, whose `isDone()` turns true when the timer's body (the
    /// enqueue of the step) has finished on its virtual thread (`VirtualThreadScheduler:168-181`: timekeeping is one thread,
    /// bodies run on a thread each, so a later timer firing would NOT prove the earlier body ended; `get()` is unsupported,
    /// `:302`). Waiting for `isDone()` is a condition wait, not a margin; [OnDrainer#drained] then flushes the drainer.
    @Test
    void schedule_ofTheLiveEntry_reachesTheFsm() {
        start();
        var live = handleOfTheCurrentEntry();
        var before = harness.state();

        afterTimer(live.schedule(new ClusterFsmEvent.QuorumEstablished(), TimeSpan.timeSpan(1).millis()));

        assertThat(harness.state()).as("a live episode's timed event did not reach the FSM").isNotSameAs(before);
    }

    @Test
    void schedule_ofAnExitedEntry_isRefusedByTheOriginStartCheck() {
        var stale = exitQuorumWaiting();
        var exited = harness.state();

        afterTimer(stale.schedule(new ClusterFsmEvent.QuorumEstablished(), TimeSpan.timeSpan(1).millis()));

        assertThat(harness.state()).as("a timed event of a left episode reached the state that replaced it")
                                   .isSameAs(exited);
    }

    private void afterTimer(ScheduledFuture<?> timer) {
        var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(FOREIGN_WITHIN_SECONDS);

        while (!timer.isDone() && System.nanoTime() < deadline) {
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(1));
        }
        assertThat(timer.isDone()).as("the timer's body did not finish within the bound").isTrue();
        OnDrainer.drained(ctx);
    }

    // ---- EpisodeHandle.isCurrent ----
    @Test
    void isCurrent_isTrueWhileTheEntryIsCurrent_andFalseAfterItEnds() {
        start();
        OnDrainer.dispatch(harness, new ClusterFsmEvent.QuorumEstablished());
        var handle = handleOfTheCurrentEntry();

        assertThat(handle.isCurrent()).as("the current entry's handle is not current").isTrue();

        OnDrainer.dispatch(harness, new ClusterFsmEvent.QuorumDisappeared());

        assertThat(handle.isCurrent()).as("a handle of a left entry is still current").isFalse();
    }

    @Test
    void isCurrent_isFalseForAHandleOverAnEndedLifetime() {
        start();
        var ended = OwnerLifetime.ownerLifetime();

        ended.end();

        assertThat(ctx.entryEpisode(ended).isCurrent()).as("a handle over an ended lifetime is current").isFalse();
    }

    /// The two conjuncts of `isCurrentEntry`, each alone: the lifetime has not ended AND it is the Fsm's current entry. The
    /// Fsm ends a lifetime only in a CAS winner, which replaces the entry in the same step, so through production alone the
    /// two never disagree; the row builds the disagreement (the lifetime of the Fsm's CURRENT entry, ended) and reads the
    /// handle's own check, which the dispatch-based rows of `LeaderEpisodeHandleFenceTest` do not (the Fsm start check
    /// refuses an ended origin on its own).
    @Test
    void isCurrent_isFalseForAHandleOverTheFsmsCurrentEntryWhoseLifetimeEnded() {
        start();
        OnDrainer.dispatch(harness, new ClusterFsmEvent.QuorumEstablished());
        var lifetime = harness.fsm()
                              .entered()
                              .lifetime();
        var handle = ctx.entryEpisode(lifetime);

        assertThat(handle.isCurrent()).as("instrument: before it ends, the Fsm's current entry is current")
                                      .isTrue();

        lifetime.end();

        assertThat(handle.isCurrent()).as("a handle over the Fsm's current entry is current after its lifetime ended")
                                      .isFalse();
    }

    // ---- handlerEpisode ----
    @Test
    void handlerEpisode_ofARequestOfTheCurrentEntry_isCurrent_andDiesWithThatEntry() {
        start();
        OnDrainer.dispatch(harness, new ClusterFsmEvent.QuorumEstablished());
        var episode = ctx.handlerEpisode(requestOver(harness.fsm().entered().lifetime()));

        assertThat(episode.isCurrent()).as("the handler's episode is not current inside its own entry").isTrue();

        OnDrainer.dispatch(harness, new ClusterFsmEvent.QuorumDisappeared());
        var after = harness.state();
        OnDrainer.run(ctx, () -> episode.dispatch(new ClusterFsmEvent.QuorumEstablished()));

        assertThat(episode.isCurrent()).as("the handler's episode outlived its own transition").isFalse();
        assertThat(harness.state()).as("a handler dispatched after its own transition left the entry").isSameAs(after);
    }

    @Test
    void handlerEpisode_ofARequestOverAnotherEntry_isNotTheCurrentEntry() {
        start();
        var request = requestOver(OwnerLifetime.ownerLifetime());

        assertThat(ctx.handlerEpisode(request).isCurrent()).as("a request over a lifetime the Fsm does not hold is current")
                                                           .isFalse();
    }

    @Test
    void handlerEpisode_ofANullRequest_isNeverCurrent_andCounted() {
        start();

        var episode = ctx.handlerEpisode(null);
        var before = harness.state();

        OnDrainer.run(ctx, () -> episode.dispatch(new ClusterFsmEvent.QuorumEstablished()));

        assertThat(ctx.refusedNullIdentitiesForTest()).as("the missing request is the named, counted check").isEqualTo(1);
        assertThat(episode.isCurrent()).as("a missing request yields a live handle").isFalse();
        assertThat(harness.state()).as("a missing request dispatched").isSameAs(before);
    }

    // ---- current() ----
    @Test
    void current_isPublic_andReadsTheFsmState() throws NoSuchMethodException {
        start();

        var method = LeaderElectionContext.class.getDeclaredMethod("current");

        assertThat(Modifier.isPublic(method.getModifiers())).as("current() must be callable outside leader.fsm").isTrue();
        assertThat(ctx.current()).as("current() does not read the FSM").isSameAs(harness.state());
    }

    // ---- fixture ----
    @SuppressWarnings("unchecked")
    private static TransitionRequest<LeaderElectionState, ClusterFsmEvent> requestOver(OwnerLifetime lifetime) {
        var request = (TransitionRequest<LeaderElectionState, ClusterFsmEvent>) mock(TransitionRequest.class);

        when(request.lifetime()).thenReturn(lifetime);

        return request;
    }

    /// The handle of the quorum-waiting entry, taken before the FSM leaves it: the stale handle of a left episode.
    private LeaderElectionContext.EpisodeHandle exitQuorumWaiting() {
        start();
        OnDrainer.dispatch(harness, new ClusterFsmEvent.QuorumEstablished());
        var stale = handleOfTheCurrentEntry();

        OnDrainer.dispatch(harness, new ClusterFsmEvent.QuorumDisappeared());

        return stale;
    }

    private LeaderElectionContext.EpisodeHandle handleOfTheCurrentEntry() {
        return ctx.entryEpisode(harness.fsm()
                                       .entered()
                                       .lifetime());
    }

    private void start() {
        harness = FsmTestHarness.<LeaderElectionState, ClusterFsmEvent> harness("episode-dispatch", this::contextOver);
        ctx = harness.state()
                     .ctx();
    }

    private LeaderElectionState contextOver(Fsm<LeaderElectionState, ClusterFsmEvent> fsm) {
        Option<LeaderProposalHandler> noHandler = Option.none();
        var built = new LeaderElectionContext(fsm,
                                              SELF,
                                              noHandler,
                                              CORES,
                                              MessageRouter.mutable(),
                                              LONG,
                                              LONG,
                                              TimeSpan.timeSpan(0)
                                                      .millis(),
                                              LONG,
                                              LeaderElectionDefaults.DEFAULT_STUCK_ELECTION_THRESHOLD,
                                              () -> 0.0,
                                              LeaderElectionDefaults.DEFAULT_RABIA_TERM_SUPPLIER,
                                              () -> false,
                                              Option::<LeaderCommitted> none,
                                              LONG,
                                              LONG,
                                              LONG,
                                              _ -> true,
                                              LONG);

        built.installKvSyncPending(() -> false);

        return built.dormant();
    }

    /// Runs `body` on a thread that holds no dispatch frame and no drainer, and returns after it finished (a latch,
    /// bounded: never a sleep). The throw of `body` is the observation here: it is kept in `foreignRefusal`.
    private void onForeignThread(Runnable body) {
        var finished = new CountDownLatch(1);
        var thread = new Thread(() -> runThenFinish(body, finished), "foreign-callback");

        thread.start();
        awaitFinished(finished);
    }

    private void runThenFinish(Runnable body, CountDownLatch finished) {
        try {
            body.run();
        } catch (RuntimeException thrown) {
            foreignRefusal.set(thrown);
        } finally {
            finished.countDown();
        }
    }

    private static void awaitFinished(CountDownLatch finished) {
        try {
            assertThat(finished.await(FOREIGN_WITHIN_SECONDS, TimeUnit.SECONDS)).as("the foreign thread did not finish")
                                                                                .isTrue();
        } catch (InterruptedException e) {
            Thread.currentThread()
                  .interrupt();
            throw new AssertionError("interrupted while waiting for the foreign thread", e);
        }
    }
}
