/*
 *  Copyright (c) 2020-2025 Sergiy Yevtushenko.
 *
 *  Licensed under the Apache License, Version 2.0 (the "License");
 *  you may not use this file except in compliance with the License.
 */
package org.pragmatica.consensus.leader.fsm;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Supplier;

import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.fsm.ClusterFsmEvent;
import org.pragmatica.consensus.leader.LeaderManager.LeaderProposalHandler;
import org.pragmatica.consensus.leader.LeaderNotification.LeaderChange;
import org.pragmatica.consensus.leader.fsm.LeaderElectionEvents.ConsensusReady;
import org.pragmatica.consensus.leader.fsm.LeaderElectionEvents.LeaderCommitted;
import org.pragmatica.consensus.net.NetworkMessage.LeaderPreVoteRequest;
import org.pragmatica.consensus.net.NetworkMessage.LeaderPreVoteResponse;
import org.pragmatica.consensus.net.NetworkServiceMessage.Send;
import org.pragmatica.consensus.topology.TransportView;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.io.TimeSpan;
import org.pragmatica.messaging.MessageRouter;
import org.pragmatica.utility.react.ReactExecutor;
import org.pragmatica.statemachine.Fsm;
import org.pragmatica.statemachine.FsmTestHarness;

import org.awaitility.Awaitility;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import static org.pragmatica.consensus.fsm.Observations.seq;
import static org.pragmatica.consensus.leader.fsm.LeaderInboundForTest.inbound;
import static org.pragmatica.consensus.leader.fsm.LeaderElectionEvents.LeaderCommitted.leaderCommitted;
import static org.pragmatica.lang.Option.none;
import static org.pragmatica.lang.Option.some;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.assertThat;


/// #3846 lane A3a: the run-time rows of memo r3 section 4 that hold at the head, in production event order, through the
/// harness helpers ([OnDrainer], [LeaderCommits], [FsmTestHarness]). Each row states what happens TODAY; a row that lane
/// St, C or F changes was a pair of methods (the ENABLED tripwire asserted the head's behaviour; the `@Disabled` twin
/// asserted the rule). Lane St flipped R-4: it keeps the rule only. The row table, its mutants and its flipping lanes are in the
/// memo; a pin (no lane flips it) is asserted so that a change is visible, never claimed.
@Timeout(value = 120, unit = TimeUnit.SECONDS)
class LeaderRunTimeRowsTest {
    private static final NodeId SELF = new NodeId("node-1");
    private static final NodeId PEER_A = new NodeId("node-2");
    private static final NodeId PEER_B = new NodeId("node-3");
    private static final List<NodeId> ALL = List.of(SELF, PEER_A, PEER_B);
    private static final TimeSpan LONG = TimeSpan.timeSpan(60).seconds();
    private static final TimeSpan SHORT = TimeSpan.timeSpan(50).millis();
    private static final long POLL_WITHIN_SECONDS = 15;

    /// Cluster mode (a proposal handler is present): a committed KV leader absent from the view is adopted only there.
    private static final LeaderProposalHandler CLUSTER_HANDLER = (candidate, viewSequence) -> Promise.success(Unit.unit());

    // ---------------------------------------------------------------------------------------------------------------
    // Group 1: R-4 (P3), the QuorumWaiting poll task.
    // ---------------------------------------------------------------------------------------------------------------
    /// R-4 instrument and control: the poll tick with NO KV leader and consensus ready dispatches `ConsensusReady` into
    /// `QuorumWaiting`, which moves to `AwaitingKvSync`. Observed through the harness observer, the same instrument the
    /// tripwire reads, so a missing `(Led, ConsensusReady)` pair in the tripwire cannot come from a dead observer: this
    /// control sees the observer's `Transition` for the same dispatch. ENABLED at every head.
    @Test
    void r4Control_pollWithNoKvLeader_dispatchesConsensusReadyIntoQuorumWaiting() {
        var h = quorumWaitingAwaitingPoll(false);

        try {
            awaitState(h, LeaderElectionState.AwaitingKvSync.class);
            OnDrainer.drained(h.state().ctx());
            assertThat(h.transitions()).as("instrument: ConsensusReady moved QuorumWaiting to AwaitingKvSync")
                      .anyMatch(t -> t.from() instanceof LeaderElectionState.QuorumWaiting && t.to() instanceof LeaderElectionState.AwaitingKvSync);
            assertThat(ignoredConsensusReadyInLed(h)).as("instrument: with no KV leader no Led ever saw ConsensusReady")
                      .isZero();
        } finally {
            shutdown(h);
        }
    }

    /// The rule (#3846 INV-E, A10): the `PollDue` step adopts the KV leader (`Led`), which ends the QuorumWaiting entry; the
    /// step's second dispatch (`ConsensusReady`) is queued with that ended entry as its origin, so the Fsm start check
    /// REFUSES it (`FsmObserver#onStaleStep`), and `Led` sees no `ConsensusReady`.
    @Test
    void r4_pollThatAdoptsAKvLeader_underInvE_isRefusedAndLedSeesNoConsensusReady() {
        var h = quorumWaitingAwaitingPoll(true);

        try {
            awaitState(h, LeaderElectionState.Led.class);
            OnDrainer.drained(h.state().ctx());
            assertThat(ignoredConsensusReadyInLed(h)).as("the second dispatch was refused: Led saw no ConsensusReady")
                      .isZero();
            assertThat(h.staleSteps()).as("the refusal is reported: the poll's second dispatch, refused at its start")
                      .hasSize(1)
                      .allMatch(event -> event instanceof ConsensusReady);
        } finally {
            shutdown(h);
        }
    }

    /// Builds a harness in `QuorumWaiting` (consensus not ready, no KV leader), then arms ONE poll tick that sees both
    /// signals: the first KV read after arming flips consensus readiness and, when `kvNamesLeader`, names `PEER_A`.
    /// `pollConsensusAndKv` reads KV first and readiness second, so both are visible to the same tick and the order of
    /// the two reads cannot split them.
    private static FsmTestHarness<LeaderElectionState, ClusterFsmEvent> quorumWaitingAwaitingPoll(boolean kvNamesLeader) {
        var ready = new AtomicBoolean(false);
        var armed = new AtomicBoolean(false);
        var h = harness(ready::get, () -> armedKvRead(armed, ready, kvNamesLeader), LONG);

        OnDrainer.dispatch(h, new ClusterFsmEvent.NodeAdded(PEER_A, ALL, seq()));
        OnDrainer.dispatch(h, new ClusterFsmEvent.QuorumEstablished());
        assertThat(h.state()).as("instrument: consensus not ready and KV empty keep the node in QuorumWaiting, polling")
                  .isInstanceOf(LeaderElectionState.QuorumWaiting.class);
        armed.set(true);

        return h;
    }

    private static Option<LeaderCommitted> armedKvRead(AtomicBoolean armed,
                                                       AtomicBoolean ready,
                                                       boolean kvNamesLeader) {
        if (!armed.get()) {
            return none();
        }

        ready.set(true);

        return kvNamesLeader
               ? some(leaderCommitted(PEER_A, 1L))
               : none();
    }

    private static long ignoredConsensusReadyInLed(FsmTestHarness<LeaderElectionState, ClusterFsmEvent> h) {
        return h.ignored()
                .stream()
                .filter(ignored -> ignored.state() instanceof LeaderElectionState.Led && ignored.event() instanceof ConsensusReady)
                .count();
    }

    private static void awaitState(FsmTestHarness<LeaderElectionState, ClusterFsmEvent> h,
                                   Class<? extends LeaderElectionState> expected) {
        Awaitility.await("instrument: the 1 s poll tick moved the FSM to " + expected.getSimpleName())
                  .atMost(POLL_WITHIN_SECONDS, TimeUnit.SECONDS)
                  .until(() -> expected.isInstance(h.state()));
    }

    private static void shutdown(FsmTestHarness<LeaderElectionState, ClusterFsmEvent> h) {
        OnDrainer.dispatch(h, new ClusterFsmEvent.Shutdown());
    }

    // ---------------------------------------------------------------------------------------------------------------
    // Group 2: K24 (forged pre-vote over the node's ctx) and K24b (the installed pre-vote).
    // ---------------------------------------------------------------------------------------------------------------
    /// K24 (the forged pre-vote refused by the installed-pre-vote anchor of `Suspicion.isLive`) was deleted with `Suspicion` by A13
    /// (#3846 L3b2): the verdict is now admitted by the `Led` entry's handle, the authority a pre-vote receives from the state
    /// that suspects ([LeaderPreVote#suspect(NodeId, LeaderElectionContext.EpisodeHandle)]); a pre-vote built over the context
    /// without such a handle opens no episode. The stale-handle half is pinned by [#a13_staleLedHandle_timerAndVerdictDoNothing].
    /// K24b (pin, no lane flips it): the same round through the pre-vote the node INSTALLED. Its verdict is the supported
    /// path and acts (`Led` leaves), whoever supplied the responses: pinned, not claimed (memo 7.7, 7.10).
    @Test
    void k24b_forgedResponsesThroughTheInstalledPreVote_atHead_ledLeaves() {
        var h = ledUnderPeerA(MessageRouter.mutable());

        try {
            var ctx = h.state().ctx();

            ctx.enablePreVote(LONG);
            assertThat(ctx.removeFromView(PEER_A)).as("instrument: the leader left the stored view").isTrue();
            roundWithDoubtingMajorityOnDrainer(ctx,
                                               ctx.preVote().unwrap(),
                                               ledHandle(h));
            assertThat(h.state()).as("K24b pin changed: the installed pre-vote's verdict no longer takes Led to ReElecting")
                      .isInstanceOf(LeaderElectionState.ReElecting.class);
        } finally {
            shutdown(h);
        }
    }

    // ---------------------------------------------------------------------------------------------------------------
    // Group 3: K29 and K30, the verdict path and the suspicion episode (green at head).
    // ---------------------------------------------------------------------------------------------------------------
    /// K29: a verdict the handler DISCARDS (the leader is still in the view, so `Led` does not suspect it) leaves the
    /// installed pre-vote free to open a new round for the same leader: `rounds` advances, observed as the round numbers
    /// of the requests the node sends (round 1 asks the two other voters, the next suspicion's round is 2).
    @Test
    void k29_discardedVerdict_thenSuspectOfTheSameLeader_opensANewRound() {
        var sends = new CopyOnWriteArrayList<Send>();
        var h = ledUnderPeerA(routerCapturing(sends));

        try {
            var ctx = h.state().ctx();

            ctx.enablePreVote(LONG);
            var preVote = ctx.preVote().unwrap();
            var led = ledHandle(h);

            roundWithDoubtingMajorityOnDrainer(ctx, preVote, led);
            assertThat(h.state()).as("instrument: the verdict was discarded (the leader is in the view), Led stays")
                      .isInstanceOf(LeaderElectionState.Led.class);
            assertThat(ctx.confinementBreachesForTest()).as("instrument: the verdict dispatch was admitted, not refused")
                      .isZero();
            assertThat(requestRounds(sends)).as("instrument: round 1 asked the two other voters")
                      .containsExactlyInAnyOrder(1L, 1L);
            OnDrainer.run(ctx, () -> preVote.suspect(PEER_A, led));
            assertThat(requestRounds(sends)).as("K29: the suspicion after a discarded verdict opens round 2")
                      .contains(2L);
        } finally {
            shutdown(h);
        }
    }

    /// K30 (R4): the verdict's dispatch THROWS (the installed pre-vote's quorum `onResponse` runs on a thread that is not the
    /// drainer, so `dispatchConfined` refuses with an `IllegalStateException`, which propagates to the caller of
    /// `onResponse`); `Led` stays, and the next `suspect(sameLeader)` still opens a new round.
    @Test
    void k30_verdictDispatchThrows_thenSuspectOfTheSameLeader_opensANewRound() {
        var sends = new CopyOnWriteArrayList<Send>();
        var h = ledUnderPeerA(routerCapturing(sends));

        try {
            var ctx = h.state().ctx();

            ctx.enablePreVote(LONG);
            var preVote = ctx.preVote().unwrap();
            var led = ledHandle(h);

            OnDrainer.run(ctx, () -> preVote.suspect(PEER_A, led));
            assertThatThrownBy(() -> preVote.onResponse(doubt(PEER_B, 1L))).as("the verdict dispatch off the drainer throws to the caller")
                              .isInstanceOf(IllegalStateException.class);
            assertThat(ctx.confinementBreachesForTest()).as("instrument: the throw is the confinement refusal")
                      .isEqualTo(1);
            assertThat(h.state()).as("instrument: the refused verdict left Led standing")
                      .isInstanceOf(LeaderElectionState.Led.class);
            OnDrainer.run(ctx, () -> preVote.suspect(PEER_A, led));
            assertThat(requestRounds(sends)).as("K30: the suspicion after a throwing verdict opens round 2")
                      .contains(2L);
        } finally {
            shutdown(h);
        }
    }

    /// K31 (#3846 INV-E): the verdict ends ITS OWN episode, by identity, and no other. During the verdict's dispatch the
    /// episode of `PEER_A` is cancelled by `Led.onExit`, and the entry hook of `ReElecting` reads the KV record: that read
    /// (the harness's KV supplier, on the drainer, inside the dispatch) opens a NEWER episode, for `PEER_B`. The verdict's
    /// closing `endEpisode` must leave it standing: a repeated suspicion of `PEER_B` is then a no-op (no round 3), where an
    /// `endEpisode` that ends whatever episode is live would let it open one.
    @Test
    void k31_verdictEndsOnlyItsOwnEpisode_aSuspicionOpenedDuringItsDispatchSurvives() {
        var sends = new CopyOnWriteArrayList<Send>();
        var hook = new AtomicReference<Runnable>(() -> {});
        var h = harness(() -> true, () -> readKvThroughHook(hook), LONG, routerCapturing(sends));

        try {
            OnDrainer.dispatch(h, new ClusterFsmEvent.NodeAdded(PEER_A, ALL, seq()));
            OnDrainer.dispatch(h, new ClusterFsmEvent.QuorumEstablished());
            LeaderCommits.commitLeaderOnDrainer(h, PEER_A, 1L);
            var ctx = h.state().ctx();

            ctx.enablePreVote(LONG);
            var preVote = ctx.preVote().unwrap();
            var fired = new AtomicBoolean(false);

            assertThat(ctx.removeFromView(PEER_A)).as("instrument: the leader left the stored view").isTrue();
            var led = ledHandle(h);

            hook.set(() -> suspectPeerBOnce(preVote, led, fired));
            roundWithDoubtingMajorityOnDrainer(ctx, preVote, led);
            assertThat(h.state()).as("instrument: the verdict was honoured, Led left for ReElecting")
                      .isInstanceOf(LeaderElectionState.ReElecting.class);
            assertThat(fired.get()).as("instrument: the entry hook's KV read opened the newer episode inside the dispatch")
                      .isTrue();
            assertThat(requestRounds(sends)).as("instrument: the newer episode asked in round 2").contains(2L);
            OnDrainer.run(ctx, () -> preVote.suspect(PEER_B, led));
            assertThat(requestRounds(sends)).as("K31: the newer episode survived the verdict's end, so no round 3 opens")
                      .doesNotContain(3L);
        } finally {
            shutdown(h);
        }
    }

    // ---------------------------------------------------------------------------------------------------------------
    // Group 3b: A13 and D2 (#3846 L3b2): the pre-vote's timers and verdict go through the Led entry's handle.
    // ---------------------------------------------------------------------------------------------------------------
    /// A13 control: with the LIVE `Led` handle the round timer (a `PreVoteRoundDue` step) refrains and the retry timer (a
    /// `PreVoteRetryDue` step) opens round 2, observed as the requests the node sends. It is the control of the stale-handle
    /// rows below: the same sequence, only the handle's entry differs, and the timers are the instrument that fires.
    @Test
    void a13Control_liveLedHandle_roundTimerRefrains_thenRetryOpensRound2() {
        var sends = new CopyOnWriteArrayList<Send>();
        var h = ledUnderPeerA(routerCapturing(sends), SHORT);

        try {
            var ctx = h.state().ctx();

            ctx.enablePreVote(SHORT);
            assertThat(ctx.removeFromView(PEER_A)).as("instrument: the leader left the stored view, so the retry still suspects it")
                      .isTrue();
            var preVote = ctx.preVote().unwrap();
            var led = ledHandle(h);

            OnDrainer.run(ctx, () -> preVote.suspect(PEER_A, led));
            Awaitility.await("the round timer refrained and the retry timer opened round 2")
                      .atMost(POLL_WITHIN_SECONDS, TimeUnit.SECONDS)
                      .until(() -> requestRounds(sends).contains(2L));
            assertThat(h.handled()).as("both timers arrived as steps of the Led entry")
                      .anyMatch(handled -> handled.event() instanceof LeaderElectionEvents.PreVoteRoundDue)
                      .anyMatch(handled -> handled.event() instanceof LeaderElectionEvents.PreVoteRetryDue);
        } finally {
            shutdown(h);
        }
    }

    /// A13: a pre-vote timer armed through a handle of a `Led` entry that has ENDED is refused by the Fsm's start check
    /// (`FsmObserver#onStaleStep`): no refrain, no retry, no round 2. The entry ends by the leader swap to `PEER_B`; the
    /// episode is then opened through the old handle (the pre-vote does not check it: the handle does).
    @Test
    void a13_staleLedHandle_roundTimerIsRefused_noRefrainNoRetry() {
        var sends = new CopyOnWriteArrayList<Send>();
        var h = ledUnderPeerA(routerCapturing(sends), SHORT);

        try {
            var ctx = h.state().ctx();

            ctx.enablePreVote(SHORT);
            var preVote = ctx.preVote().unwrap();
            var stale = ledHandle(h);

            LeaderCommits.commitLeaderOnDrainer(h, PEER_B, 2L);
            assertThat(((LeaderElectionState.Led) h.state()).leader()).as("instrument: the Led(PEER_A) entry ended")
                      .isEqualTo(PEER_B);
            OnDrainer.run(ctx, () -> preVote.suspect(PEER_A, stale));
            Awaitility.await("instrument: the round timer fired and the Fsm refused it at its start")
                      .atMost(POLL_WITHIN_SECONDS, TimeUnit.SECONDS)
                      .until(() -> h.staleSteps()
                                    .stream()
                                    .anyMatch(LeaderElectionEvents.PreVoteRoundDue.class::isInstance));
            OnDrainer.drained(ctx);
            assertThat(requestRounds(sends)).as("A13: the refused timer neither refrained nor opened round 2")
                      .containsExactlyInAnyOrder(1L, 1L);
            assertThat(h.handled()).as("A13: no pre-vote step ran in the new entry")
                      .noneMatch(handled -> handled.event() instanceof LeaderElectionEvents.PreVoteRoundDue || handled.event() instanceof LeaderElectionEvents.PreVoteRetryDue);
        } finally {
            shutdown(h);
        }
    }

    /// A13: a verdict reached through a handle of an ended `Led` entry is refused by the Fsm start check (no step handled, `Led(PEER_B)` stays).
    @Test
    void a13_staleLedHandle_verdictIsRefused() {
        var h = ledUnderPeerA(MessageRouter.mutable());

        try {
            var ctx = h.state().ctx();

            ctx.enablePreVote(LONG);
            var preVote = ctx.preVote().unwrap();
            var stale = ledHandle(h);

            LeaderCommits.commitLeaderOnDrainer(h, PEER_B, 2L);
            assertThat(((LeaderElectionState.Led) h.state()).leader()).as("instrument: the Led(PEER_A) entry ended")
                      .isEqualTo(PEER_B);
            assertThat(h.staleSteps()).as("instrument: no verdict was refused so far")
                      .noneMatch(LeaderElectionEvents.LeaderDoubtConfirmed.class::isInstance);
            roundWithDoubtingMajorityOnDrainer(ctx, preVote, stale);
            OnDrainer.drained(ctx);
            assertThat(h.staleSteps()).as("A13: the verdict of the ended entry was refused at the start check and reported as a stale step")
                      .anyMatch(LeaderElectionEvents.LeaderDoubtConfirmed.class::isInstance);
            assertThat(h.state()).as("A13: the ended entry's verdict deposed nobody")
                      .isInstanceOf(LeaderElectionState.Led.class);
        } finally {
            shutdown(h);
        }
    }

    /// D2 failure row: the electorate shrinks to the asker alone DURING the retry delay (`installVoters`). The retry step
    /// then decides on the shrunk electorate: the asker alone is a majority, the verdict is dispatched from inside the
    /// `PreVoteRetryDue` step (the Fsm defers it until the step returns) and `Led` leaves for `ReElecting`. REACHABLE: the
    /// retry delay is the window and `installVoters` the shrink; `loseLeader`'s `electorate().size() > 1` guard only fences
    /// the FIRST round, which this row passes at full size.
    @Test
    void d2_electorateShrinksDuringRetryDelay_retryDecidesOnTheShrunkElectorate_ledLeaves() {
        var sends = new CopyOnWriteArrayList<Send>();
        var h = ledUnderPeerA(routerCapturing(sends),
                              TimeSpan.timeSpan(400).millis());

        try {
            var ctx = h.state().ctx();

            ctx.enablePreVote(SHORT);
            assertThat(ctx.removeFromView(PEER_A)).as("instrument: the leader left the stored view, so the retry still suspects it")
                      .isTrue();
            var preVote = ctx.preVote().unwrap();
            var led = ledHandle(h);

            OnDrainer.run(ctx, () -> preVote.suspect(PEER_A, led));
            Awaitility.await("instrument: round 1 timed out and the retry is armed")
                      .atMost(POLL_WITHIN_SECONDS, TimeUnit.SECONDS)
                      .until(() -> h.handled()
                                    .stream()
                                    .anyMatch(handled -> handled.event() instanceof LeaderElectionEvents.PreVoteRoundDue));
            assertThat(h.state()).as("instrument: round 1 decided nothing").isInstanceOf(LeaderElectionState.Led.class);
            ctx.installVoters(List.of(SELF));
            Awaitility.await("D2: the retry decided on the shrunk electorate and Led left")
                      .atMost(POLL_WITHIN_SECONDS, TimeUnit.SECONDS)
                      .until(() -> h.state() instanceof LeaderElectionState.ReElecting);
            assertThat(h.handled()).as("instrument: the verdict came from the retry step")
                      .anyMatch(handled -> handled.event() instanceof LeaderElectionEvents.PreVoteRetryDue);
            assertThat(h.staleSteps()).as("D2: the deferred verdict was admitted by the live Led entry: the start check refused no step")
                      .noneMatch(LeaderElectionEvents.LeaderDoubtConfirmed.class::isInstance);
            assertThat(requestRounds(sends)).as("instrument: no second round was asked: the shrunk electorate has no one to ask")
                      .containsExactlyInAnyOrder(1L, 1L);
        } finally {
            shutdown(h);
        }
    }

    /// D2: a verdict whose episode has ended dispatches nothing (`isLive` in `verdict`). The sequential API cannot reach it
    /// (a response is accepted only for a live episode), so the row drives the window the guard exists for: the effect was
    /// built while the episode was live, and a `cancel` (`Led.onExit`) ended it before the effect ran. The effect is built
    /// here by hand: the episode is read from the pre-vote, cancelled, and its `verdict` run afterwards.
    @Test
    void d2_verdictOfAnEndedEpisode_dispatchesNothing() throws ReflectiveOperationException {
        var h = ledUnderPeerA(MessageRouter.mutable());

        try {
            var ctx = h.state().ctx();

            ctx.enablePreVote(LONG);
            assertThat(ctx.removeFromView(PEER_A)).as("instrument: the leader left the stored view, so Led honours a verdict")
                      .isTrue();
            var preVote = ctx.preVote().unwrap();
            var led = ledHandle(h);

            OnDrainer.run(ctx, () -> preVote.suspect(PEER_A, led));
            var field = LeaderPreVote.class.getDeclaredField("episode");

            field.setAccessible(true);
            var ended = ((Option<?>) field.get(preVote)).unwrap();
            var verdict = LeaderPreVote.class.getDeclaredMethod("verdict", ended.getClass(), NodeId.class);

            verdict.setAccessible(true);
            preVote.cancel(PEER_A);
            OnDrainer.run(ctx, () -> invokeVerdict(verdict, preVote, ended));
            OnDrainer.drained(ctx);
            assertThat(h.state()).as("D2: the ended episode's verdict deposed nobody (the control row shows a live one does)")
                      .isInstanceOf(LeaderElectionState.Led.class);
        } finally {
            shutdown(h);
        }
    }

    /// Control of the row above: the same hand-run `verdict` on the LIVE episode dispatches the doubt confirmation and `Led`
    /// honours it (the leader left the stored view, so `Led` suspects it), so the row above can see a dispatch when there is
    /// one. Without the suspicion `Led` discards the verdict and both rows read `Led`: the control would not be one.
    @Test
    void d2Control_verdictOfALiveEpisode_dispatchesTheConfirmation() throws ReflectiveOperationException {
        var h = ledUnderPeerA(MessageRouter.mutable());

        try {
            var ctx = h.state().ctx();

            ctx.enablePreVote(LONG);
            assertThat(ctx.removeFromView(PEER_A)).as("instrument: the leader left the stored view, so Led honours a verdict")
                      .isTrue();
            var preVote = ctx.preVote().unwrap();
            var led = ledHandle(h);

            OnDrainer.run(ctx, () -> preVote.suspect(PEER_A, led));
            var field = LeaderPreVote.class.getDeclaredField("episode");

            field.setAccessible(true);
            var live = ((Option<?>) field.get(preVote)).unwrap();
            var verdict = LeaderPreVote.class.getDeclaredMethod("verdict", live.getClass(), NodeId.class);

            verdict.setAccessible(true);
            OnDrainer.run(ctx, () -> invokeVerdict(verdict, preVote, live));
            OnDrainer.drained(ctx);
            assertThat(h.state()).as("D2 control: the verdict of the live episode dispatched the doubt confirmation, Led honoured it")
                      .isInstanceOf(LeaderElectionState.ReElecting.class);
        } finally {
            shutdown(h);
        }
    }

    private static void invokeVerdict(java.lang.reflect.Method verdict, LeaderPreVote preVote, Object episode) {
        try {
            verdict.invoke(preVote, episode, PEER_A);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("verdict is not reachable: " + e, e);
        }
    }

    private static Option<LeaderCommitted> readKvThroughHook(AtomicReference<Runnable> hook) {
        hook.get().run();

        return none();
    }

    private static void suspectPeerBOnce(LeaderPreVote preVote,
                                         LeaderElectionContext.EpisodeHandle led,
                                         AtomicBoolean fired) {
        if (fired.compareAndSet(false, true)) {
            preVote.suspect(PEER_B, led);
        }
    }

    /// One serial task: the installed or forged pre-vote suspects `PEER_A` (round 1, the node counts itself as doubting)
    /// and `PEER_B` answers that it doubts too, a majority of three, so the verdict is dispatched on the drainer.
    private static void roundWithDoubtingMajorityOnDrainer(LeaderElectionContext ctx,
                                                           LeaderPreVote preVote,
                                                           LeaderElectionContext.EpisodeHandle led) {
        OnDrainer.run(ctx, () -> suspectAndAnswer(preVote, led));
    }

    /// The handle of the entry the harness's Fsm holds: what the `Led` state hands the pre-vote when it suspects.
    private static LeaderElectionContext.EpisodeHandle ledHandle(FsmTestHarness<LeaderElectionState, ClusterFsmEvent> h) {
        return h.state()
                .ctx()
                .entryEpisode(h.fsm().entered().lifetime());
    }

    private static void suspectAndAnswer(LeaderPreVote preVote, LeaderElectionContext.EpisodeHandle led) {
        preVote.suspect(PEER_A, led);
        preVote.onResponse(doubt(PEER_B, 1L));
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

    // ---------------------------------------------------------------------------------------------------------------
    // Group 4: the pins O09, K23b, K25, K26 and K27 (install-time wiring; asserted so a change is visible, never claimed).
    // ---------------------------------------------------------------------------------------------------------------
    /// O09 (P1, pin): the body of the transport-view supplier runs on the drainer, in the reassert task the removal arms,
    /// and the view it returns is admitted as the node's stored view: the removed `PEER_B` is back. (`currentTopology()`
    /// keeps only the eligible nodes of the configured cluster, so a node outside it would be stored yet invisible: the
    /// chosen view is `ALL`.) The reassert's own dispatch is confined, so a task that ran off the drainer would leave the
    /// breach count at 1 and the view unchanged.
    @Test
    void o09_transportViewSupplierBody_runsOnTheDrainerAndItsViewIsAdmitted() {
        var h = ledUnderPeerA(MessageRouter.mutable());

        try {
            var ctx = h.state().ctx();
            var ran = new AtomicBoolean(false);
            var chosen = ALL;

            ctx.installTransportView(() -> chosenView(ran, chosen),
                                     TimeSpan.timeSpan(1).millis());
            assertThat(ctx.removeFromView(PEER_B)).as("instrument: the removal is applied and arms the reassert")
                      .isTrue();
            Awaitility.await("the reassert task ran the supplier and dispatched its view")
                      .atMost(POLL_WITHIN_SECONDS, TimeUnit.SECONDS)
                      .until(() -> ran.get() && ctx.currentTopology()
                                                   .contains(PEER_B));
            assertThat(ctx.currentTopology()).as("O09: the caller-chosen view is the stored view")
                      .containsExactlyInAnyOrderElementsOf(chosen);
            assertThat(ctx.confinementBreachesForTest()).as("O09: the supplier's view was dispatched on the drainer, not refused")
                      .isZero();
        } finally {
            shutdown(h);
        }
    }

    private static Option<TransportView> chosenView(AtomicBoolean ran, List<NodeId> topology) {
        ran.set(true);

        return some(new TransportView(topology, seq()));
    }

    /// K23b (pin): a closure installed through `installKvSyncPending` that publishes a leader (`setCurrentLeader`) ACTS: the
    /// published leader is the context's leader. The closure is read by the production path, the `AwaitingKvSync` grace
    /// timeout (it answers "still pending", so the node keeps waiting inside the maximum wait).
    @Test
    void k23b_kvSyncPendingClosurePublishingALeader_atHead_acts() {
        var called = new AtomicBoolean(false);
        var h = harness(() -> true, Option::none, SHORT);

        try {
            var ctx = h.state().ctx();

            ctx.installKvSyncPending(() -> publishLeaderAndStayPending(ctx, called));
            OnDrainer.dispatch(h, new ClusterFsmEvent.NodeAdded(PEER_A, ALL, seq()));
            OnDrainer.dispatch(h, new ClusterFsmEvent.QuorumEstablished());
            Awaitility.await("instrument: the grace timeout read the closure")
                      .atMost(POLL_WITHIN_SECONDS, TimeUnit.SECONDS)
                      .until(called::get);
            assertThat(ctx.currentLeader()).as("K23b pin changed: the closure's setCurrentLeader no longer publishes")
                      .isEqualTo(some(PEER_B));
        } finally {
            shutdown(h);
        }
    }

    private static boolean publishLeaderAndStayPending(LeaderElectionContext ctx, AtomicBoolean called) {
        ctx.setCurrentLeader(some(PEER_B));
        called.set(true);

        return true;
    }

    /// K25 (pin): the `installReplaySource` supplier is read while the leader change is absorbed, on the drainer task that
    /// dispatched the commit (the thread that runs that task), and its answer is the change's `replayed` bit.
    @Test
    void k25_replaySourceSupplier_atHead_runsInTheDrainerTaskThatAbsorbedTheCommit() {
        var carried = new CopyOnWriteArrayList<Boolean>();
        var router = MessageRouter.mutable();

        router.addRoute(LeaderChange.class,
                        (Consumer<LeaderChange>) change -> carried.add(change.replayed()));
        var h = awaitingKvSync(router);

        try {
            var ctx = h.state().ctx();
            var supplierThreads = new CopyOnWriteArrayList<Thread>();
            var drainerThread = new AtomicReference<Thread>();

            ctx.installReplaySource(() -> recordThread(supplierThreads));
            OnDrainer.run(ctx, () -> commitFromTask(ctx, drainerThread));
            assertThat(h.state()).as("instrument: the commit moved the node to Led")
                      .isInstanceOf(LeaderElectionState.Led.class);
            assertThat(supplierThreads).as("K25: the supplier was read, in the thread of the task that absorbed the commit")
                      .isNotEmpty()
                      .containsOnly(drainerThread.get());
            assertThat(carried).as("K25: the supplier's answer is the replay bit of the change").containsOnly(true);
        } finally {
            shutdown(h);
        }
    }

    private static boolean recordThread(List<Thread> threads) {
        threads.add(Thread.currentThread());

        return true;
    }

    private static void commitFromTask(LeaderElectionContext ctx, AtomicReference<Thread> drainerThread) {
        drainerThread.set(Thread.currentThread());
        inbound(ctx).submit(leaderCommitted(PEER_A, LeaderCommitted.NO_SEQUENCE));
    }

    /// K26 (pin): with an executor installed through `installReactExecutor`, the leader-change route is handed to it and
    /// does NOT run inside the absorbing task: nothing is routed until the executor runs the callback (here, on the test
    /// thread, after the commit returned).
    @Test
    void k26_reactExecutor_atHead_receivesTheRouteAndTheCallbackRunsOutsideTheOrder() {
        var routed = new CopyOnWriteArrayList<LeaderChange>();
        var router = MessageRouter.mutable();

        router.addRoute(LeaderChange.class, (Consumer<LeaderChange>) routed::add);
        var h = awaitingKvSync(router);

        try {
            var ctx = h.state().ctx();
            var executor = new CapturingReactExecutor();

            ctx.installReactExecutor(executor);
            LeaderCommits.commitLeaderOnDrainer(h, PEER_A, 1L);
            assertThat(h.state()).as("instrument: the commit moved the node to Led")
                      .isInstanceOf(LeaderElectionState.Led.class);
            assertThat(executor.reactions).as("K26: the executor received the route of the leader change")
                      .containsExactly("LeaderChange(other)");
            assertThat(routed).as("K26: the callback has not run inside the order").isEmpty();
            executor.calls.forEach(Runnable::run);
            assertThat(routed).as("K26: the callback routes the change when the executor runs it")
                      .extracting(LeaderChange::leaderId)
                      .containsExactly(some(PEER_A));
        } finally {
            shutdown(h);
        }
    }

    /// K27 (pin): `enablePreVote()` after a pre-vote is installed is a no-op: the installed instance stays.
    @Test
    void k27_enablePreVoteAfterInstall_atHead_isANoOp() {
        var h = harness(() -> true, Option::none, LONG);

        try {
            var ctx = h.state().ctx();

            assertThat(ctx.preVote().isEmpty()).as("instrument: no pre-vote before the first enable").isTrue();
            ctx.enablePreVote(LONG);
            var installed = ctx.preVote().unwrap();

            ctx.enablePreVote();
            assertThat(ctx.preVote().unwrap()).as("K27 pin changed: a second enable replaced the installed pre-vote")
                      .isSameAs(installed);
        } finally {
            shutdown(h);
        }
    }

    /// A `ReactExecutor` that keeps the callbacks it is handed instead of running them.
    private static final class CapturingReactExecutor implements ReactExecutor {
        final List<String> reactions = new CopyOnWriteArrayList<>();
        final List<Runnable> calls = new CopyOnWriteArrayList<>();

        @Override
        public Unit react(String reaction, Runnable call) {
            reactions.add(reaction);
            calls.add(call);

            return Unit.unit();
        }

        @Override
        public Unit undo(String reaction, Runnable call) {
            return react(reaction, call);
        }

        @Override
        public String component() {
            return "capturing";
        }

        @Override
        public long queueDepth() {
            return calls.size();
        }

        @Override
        public long highWater() {
            return calls.size();
        }

        @Override
        public long droppedEngineStopped() {
            return 0;
        }

        @Override
        public Unit close() {
            return Unit.unit();
        }
    }

    // ---------------------------------------------------------------------------------------------------------------
    // Shared harness.
    // ---------------------------------------------------------------------------------------------------------------
    /// `Led(PEER_A)` reached the way production reaches it: view, quorum, then the leader commit on the drainer.
    private static FsmTestHarness<LeaderElectionState, ClusterFsmEvent> ledUnderPeerA(MessageRouter router) {
        return ledUnderPeerA(router, LONG);
    }

    private static FsmTestHarness<LeaderElectionState, ClusterFsmEvent> ledUnderPeerA(MessageRouter router,
                                                                                      TimeSpan retryDelay) {
        var h = awaitingKvSync(router, retryDelay);

        LeaderCommits.commitLeaderOnDrainer(h, PEER_A, 1L);
        assertThat(h.state()).as("instrument: the commit moved the node to Led(PEER_A)")
                  .isInstanceOf(LeaderElectionState.Led.class);

        return h;
    }

    /// Consensus ready and no KV leader: the view, then `QuorumEstablished`, leave the node in `AwaitingKvSync` (long grace).
    private static FsmTestHarness<LeaderElectionState, ClusterFsmEvent> awaitingKvSync(MessageRouter router) {
        return awaitingKvSync(router, LONG);
    }

    private static FsmTestHarness<LeaderElectionState, ClusterFsmEvent> awaitingKvSync(MessageRouter router,
                                                                                       TimeSpan retryDelay) {
        var h = harness(() -> true, Option::none, LONG, router, retryDelay);

        OnDrainer.dispatch(h, new ClusterFsmEvent.NodeAdded(PEER_A, ALL, seq()));
        OnDrainer.dispatch(h, new ClusterFsmEvent.QuorumEstablished());
        assertThat(h.state()).as("instrument: ready consensus and no KV leader wait in AwaitingKvSync")
                  .isInstanceOf(LeaderElectionState.AwaitingKvSync.class);

        return h;
    }

    private static FsmTestHarness<LeaderElectionState, ClusterFsmEvent> harness(BooleanSupplier consensusReady,
                                                                                Supplier<Option<LeaderCommitted>> kv,
                                                                                TimeSpan grace) {
        return harness(consensusReady, kv, grace, MessageRouter.mutable());
    }

    private static FsmTestHarness<LeaderElectionState, ClusterFsmEvent> harness(BooleanSupplier consensusReady,
                                                                                Supplier<Option<LeaderCommitted>> kv,
                                                                                TimeSpan grace,
                                                                                MessageRouter router) {
        return harness(consensusReady, kv, grace, router, LONG);
    }

    /// `retryDelay` is the context's proposal retry delay, which is also the pre-vote's back-off between two rounds.
    private static FsmTestHarness<LeaderElectionState, ClusterFsmEvent> harness(BooleanSupplier consensusReady,
                                                                                Supplier<Option<LeaderCommitted>> kv,
                                                                                TimeSpan grace,
                                                                                MessageRouter router,
                                                                                TimeSpan retryDelay) {
        return FsmTestHarness.<LeaderElectionState, ClusterFsmEvent> harness("run-time-rows",
                                                                             fsm -> context(fsm,
                                                                                            consensusReady,
                                                                                            kv,
                                                                                            grace,
                                                                                            router,
                                                                                            retryDelay).dormant());
    }

    /// The lease and its checks are long (a lease check never ends a tenure inside a test); the grace is the caller's.
    private static LeaderElectionContext context(Fsm<LeaderElectionState, ClusterFsmEvent> fsm,
                                                 BooleanSupplier consensusReady,
                                                 Supplier<Option<LeaderCommitted>> kv,
                                                 TimeSpan grace,
                                                 MessageRouter router,
                                                 TimeSpan retryDelay) {
        return new LeaderElectionContext(fsm,
                                         SELF,
                                         some(CLUSTER_HANDLER),
                                         ALL,
                                         router,
                                         retryDelay,
                                         LONG,
                                         LONG,
                                         LONG,
                                         LeaderElectionDefaults.DEFAULT_STUCK_ELECTION_THRESHOLD,
                                         LeaderElectionDefaults.DEFAULT_JITTER_SOURCE,
                                         LeaderElectionDefaults.DEFAULT_RABIA_TERM_SUPPLIER,
                                         consensusReady::getAsBoolean,
                                         kv,
                                         grace,
                                         LONG,
                                         LONG,
                                         leader -> true);
    }
}
