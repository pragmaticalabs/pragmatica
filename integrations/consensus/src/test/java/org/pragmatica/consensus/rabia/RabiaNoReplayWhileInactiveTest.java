// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.consensus.rabia;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;

import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.StateMachine;
import org.pragmatica.consensus.rabia.RabiaEngineTest.TestClusterNetwork;
import org.pragmatica.consensus.rabia.RabiaEngineTest.TestCommand;
import org.pragmatica.consensus.rabia.RabiaEngineTest.TestStateMachine;
import org.pragmatica.consensus.rabia.RabiaEngineTest.TestTopologyManager;
import org.pragmatica.consensus.rabia.RabiaProtocolMessage.Asynchronous.SyncRequest;
import org.pragmatica.consensus.rabia.RabiaProtocolMessage.Synchronous.Decision;
import org.pragmatica.consensus.rabia.RabiaProtocolMessage.Synchronous.SyncResponse;
import org.pragmatica.consensus.topology.ClusterStateNotification;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.utils.Causes;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import static java.util.concurrent.TimeUnit.MILLISECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.pragmatica.consensus.NodeId.nodeId;
import static org.pragmatica.lang.io.TimeSpan.timeSpan;

/// #1516 — a notification implies ACTIVE. While the engine cannot activate, a sync restore installs the state
/// silently and marks it unannounced: the synthetic notification replay and the `onStateRestored` hooks must not run,
/// however many sync rounds retry, and they run exactly once, on the latest state, at the first transition into a
/// serving state however that happens (here: a resume from `Paused`). The fixture refuses activation through a participation record that
/// cannot be written. The control runs the identical restore with a writable record and sees exactly one replay and one hook call, so
/// the guard is not a mute.
class RabiaNoReplayWhileInactiveTest {
    private static final NodeId NODE_1 = nodeId("node-1").unwrap();
    private static final NodeId NODE_2 = nodeId("node-2").unwrap();
    private static final NodeId NODE_3 = nodeId("node-3").unwrap();
    private static final Phase PEER_PHASE = Phase.phase(10);
    private static final byte[] PEER_SNAPSHOT = "peer".getBytes(StandardCharsets.UTF_8);
    private static final Cause MARKER_REFUSED = Causes.cause("participation record not writable");
    private static final long TIMEOUT_MILLIS = 5_000;
    private static final long SETTLE_MILLIS = 300;

    private final List<RabiaEngine<TestCommand>> engines = new CopyOnWriteArrayList<>();

    @AfterEach
    void tearDown() {
        engines.forEach(engine -> engine.stop().await());
    }

    @Test
    void successfulRestore_replaysOnceAndRunsTheHookOnce_afterActivating() {
        var machine = new CountingStateMachine();
        var hooks = new AtomicInteger();
        var activeAtHook = new AtomicInteger();
        var engine = coldStarted(machine, hooks);

        engine.onStateRestored(() -> machine.order.add("hook"));
        engine.onStateRestored(() -> activeAtHook.addAndGet(engine.isActive() ? 1 : 0));
        var lastHookRan = new AtomicBoolean();

        engine.onStateRestored(() -> lastHookRan.set(true));
        engine.processSyncResponse(cold(PEER_PHASE, PEER_SNAPSHOT));

        assertThat(awaitCondition(engine::isActive)).isTrue();
        assertThat(awaitCondition(lastHookRan::get)).as("the hooks run in registration order on the apply thread; the last one marks completion").isTrue();
        assertThat(hooks.get()).as("the hook runs once").isEqualTo(1);
        assertThat(machine.replays.get()).as("the replay runs once").isEqualTo(1);
        assertThat(activeAtHook.get()).as("the hook saw an ACTIVE engine").isEqualTo(1);
        assertThat(machine.order).as("the replay precedes the hooks").containsExactly("replay", "hook");
    }

    /// The post-restore listeners accumulate (the node registers several: committed-leader refresh, the
    /// node-replacement and upgrade-run restores, the worker metadata channel). None may run on a node that never
    /// activated, and every one runs exactly once when the same restore does activate.
    @Test
    void everyRegisteredListener_staysSilentOnARefusedNode_andRunsOnceOnAnActivatedOne() {
        var refusedMachine = new CountingStateMachine();
        var refusedCalls = new AtomicInteger[] {new AtomicInteger(), new AtomicInteger(), new AtomicInteger()};
        var refused = coldStarted(refusedMachine, new AtomicInteger(), false, refusingConfig(new GateMarker()));

        for (var calls : refusedCalls) {
            refused.onStateRestored(calls::incrementAndGet);
        }
        refused.processSyncResponse(cold(PEER_PHASE, PEER_SNAPSHOT));
        assertThat(awaitCondition(() -> refusedMachine.restores.get() >= 1)).as("precondition: the snapshot was restored").isTrue();
        assertThat(awaitCondition(() -> refusedCalls[0].get() + refusedCalls[1].get() + refusedCalls[2].get() > 0, SETTLE_MILLIS)).isFalse();

        var activeCalls = new AtomicInteger[] {new AtomicInteger(), new AtomicInteger(), new AtomicInteger()};
        var active = coldStarted(new CountingStateMachine(), new AtomicInteger());

        for (var calls : activeCalls) {
            active.onStateRestored(calls::incrementAndGet);
        }
        active.processSyncResponse(cold(PEER_PHASE, PEER_SNAPSHOT));
        assertThat(awaitCondition(active::isActive)).isTrue();
        assertThat(awaitCondition(() -> activeCalls[0].get() + activeCalls[1].get() + activeCalls[2].get() >= 3)).isTrue();
        assertThat(awaitCondition(() -> activeCalls[0].get() + activeCalls[1].get() + activeCalls[2].get() > 3, SETTLE_MILLIS)).as("no listener runs twice").isFalse();
        assertThat(activeCalls[0].get() + activeCalls[1].get() + activeCalls[2].get()).isEqualTo(3);
    }

    /// The lost-notification case: activation is refused (the participation record cannot be written), the restore is
    /// installed silently, quorum is lost and returns, and the node resumes into a fresh sync round (#3211). The deferred
    /// announce must run on the activation that round completes, once, with the hooks.
    @Test
    void restoreWhileRefused_thenPauseAndResume_announcesOnceOnTheResume() {
        var marker = new GateMarker();
        var machine = new CountingStateMachine();
        var hooks = new AtomicInteger();
        var engine = coldStarted(machine, hooks, false, refusingConfig(marker));

        engine.processSyncResponse(cold(PEER_PHASE, PEER_SNAPSHOT));
        assertThat(awaitCondition(() -> machine.restores.get() >= 1)).as("precondition: the snapshot was restored").isTrue();
        assertThat(effectsWithin(machine, hooks)).as("refused activation: nothing is announced").isFalse();
        assertThat(engine.isActive()).isFalse();

        engine.clusterState(ClusterStateNotification.passive());
        assertThat(awaitCondition(engine::isPaused)).as("quorum loss from Syncing pauses the engine").isTrue();
        assertThat(effectsWithin(machine, hooks)).as("nothing is announced while Paused").isFalse();
        marker.allow.set(true);
        engine.clusterState(ClusterStateNotification.active());

        assertThat(engine.isActive()).as("#3211: the resume enters a fresh sync round, not a serving state").isFalse();
        assertThat(effectsWithin(machine, hooks)).as("nothing is announced before the fresh round activates").isFalse();
        // Behind the floor (the restored phase is PEER_PHASE): the round activates without adopting, so no second
        // restore re-arms the announce and only the deferred mark can carry it.
        engine.processSyncResponse(cold(Phase.phase(9), PEER_SNAPSHOT));

        assertThat(awaitCondition(engine::isActive)).as("the fresh round leaves Syncing for a serving state").isTrue();
        assertThat(awaitCondition(() -> machine.replays.get() >= 1 && hooks.get() >= 1)).as("the deferred announce ran on the activation").isTrue();
        assertThat(machine.restores.get()).as("the resume did not restore again").isEqualTo(1);
        assertThat(awaitCondition(() -> machine.replays.get() > 1 || hooks.get() > 1, SETTLE_MILLIS)).as("and only once").isFalse();

        engine.clusterState(ClusterStateNotification.passive());
        assertThat(awaitCondition(engine::isPaused)).isTrue();
        engine.clusterState(ClusterStateNotification.active());
        assertThat(awaitCondition(engine::isActive)).isTrue();
        assertThat(awaitCondition(() -> machine.replays.get() > 1 || hooks.get() > 1, SETTLE_MILLIS)).as("a later pause and resume does not announce again").isFalse();
    }

    /// The empty-snapshot branch marks the restore unannounced too.
    @Test
    void emptySnapshotWhileRefused_thenPauseAndResume_announcesOnceOnTheResume() {
        var marker = new GateMarker();
        var machine = new CountingStateMachine();
        var hooks = new AtomicInteger();
        var engine = coldStarted(machine, hooks, false, refusingConfig(marker));

        engine.processSyncResponse(cold(PEER_PHASE, new byte[0]));
        assertThat(awaitCondition(() -> marker.attempts.get() >= 1)).as("precondition: the empty answer was applied and activation attempted").isTrue();
        assertThat(effectsWithin(machine, hooks)).isFalse();

        engine.clusterState(ClusterStateNotification.passive());
        assertThat(awaitCondition(engine::isPaused)).isTrue();
        marker.allow.set(true);
        engine.clusterState(ClusterStateNotification.active());
        engine.processSyncResponse(cold(PEER_PHASE, new byte[0]));

        assertThat(awaitCondition(() -> machine.replays.get() == 1 && hooks.get() == 1)).isTrue();
    }

    @Test
    void twoRestoresWhileRefused_giveOneAnnounceAfterwards() {
        var marker = new GateMarker();
        var machine = new CountingStateMachine();
        var hooks = new AtomicInteger();
        var engine = coldStarted(machine, hooks, false, refusingConfig(marker));

        engine.processSyncResponse(cold(PEER_PHASE, PEER_SNAPSHOT));
        assertThat(awaitCondition(() -> machine.restores.get() >= 1)).isTrue();
        engine.processSyncResponse(cold(Phase.phase(11), PEER_SNAPSHOT));
        assertThat(awaitCondition(() -> machine.restores.get() >= 2)).as("precondition: a second restore while refused").isTrue();
        assertThat(effectsWithin(machine, hooks)).isFalse();

        engine.clusterState(ClusterStateNotification.passive());
        assertThat(awaitCondition(engine::isPaused)).isTrue();
        marker.allow.set(true);
        engine.clusterState(ClusterStateNotification.active());
        engine.processSyncResponse(cold(Phase.phase(12), PEER_SNAPSHOT));

        assertThat(awaitCondition(() -> machine.replays.get() >= 1 && hooks.get() >= 1)).isTrue();
        assertThat(awaitCondition(() -> machine.replays.get() > 1 || hooks.get() > 1, SETTLE_MILLIS)).as("one announce for the restores").isFalse();
    }

    /// A stopped engine is not serving: with the participation record writable again, nothing announces, because no
    /// transition into a serving state happens.
    @Test
    void restoreWhileRefused_thenStopped_announcesNothing() {
        var marker = new GateMarker();
        var machine = new CountingStateMachine();
        var hooks = new AtomicInteger();
        var engine = coldStarted(machine, hooks, false, refusingConfig(marker));

        engine.processSyncResponse(cold(PEER_PHASE, PEER_SNAPSHOT));
        assertThat(awaitCondition(() -> machine.restores.get() >= 1)).isTrue();
        engine.stop().await();
        marker.allow.set(true);

        assertThat(engine.isActive()).isFalse();
        assertThat(effectsWithin(machine, hooks)).as("nothing is announced while Stopped").isFalse();
    }

    /// A hook-driven derived view, shaped like `WorkerMetadataServer`: built lazily from the store, valid until the
    /// restore hook invalidates it. While the restore is unannounced the view keeps serving what it had (the node is
    /// not serving a new world yet); the deferred announce invalidates it exactly once, when the node first serves.
    @Test
    void derivedView_isInvalidatedOnceByTheDeferredAnnounce() {
        var marker = new GateMarker();
        var machine = new CountingStateMachine();
        var view = new DerivedView();
        var engine = coldStarted(machine, new AtomicInteger(), false, refusingConfig(marker));

        engine.onStateRestored(view::onStateRestored);
        view.capture();
        engine.processSyncResponse(cold(PEER_PHASE, PEER_SNAPSHOT));
        assertThat(awaitCondition(() -> machine.restores.get() >= 1)).isTrue();
        assertThat(awaitCondition(() -> view.invalidations.get() > 0, SETTLE_MILLIS)).as("not invalidated while the restore is unannounced").isFalse();
        assertThat(view.initialized).isTrue();

        engine.clusterState(ClusterStateNotification.passive());
        assertThat(awaitCondition(engine::isPaused)).isTrue();
        marker.allow.set(true);
        engine.clusterState(ClusterStateNotification.active());
        engine.processSyncResponse(cold(PEER_PHASE, PEER_SNAPSHOT));

        assertThat(awaitCondition(() -> view.invalidations.get() == 1)).as("invalidated by the deferred announce").isTrue();
        assertThat(view.initialized).as("the next capture rebuilds it from the restored store").isFalse();
        assertThat(awaitCondition(() -> view.invalidations.get() > 1, SETTLE_MILLIS)).as("and only once").isFalse();
    }

    private static final class DerivedView {
        volatile boolean initialized;
        final AtomicInteger invalidations = new AtomicInteger();

        void capture() {
            initialized = true;
        }

        void onStateRestored() {
            initialized = false;
            invalidations.incrementAndGet();
        }
    }

    /// A refused OBSERVER applies a Decision while Paused: applying does not resume it (`advancePhaseAsObserver` keeps `Paused`), so nothing
    /// is announced yet. The quorum ACTIVE resumes it into a fresh sync round (#3211); the activation that round completes is the
    /// transition into `Observing`, which must announce, once.
    @Test
    void refusedObserver_pausedThenDecisionApplied_announcesOnceOnResumingToObserving() {
        var marker = new GateMarker();
        var machine = new CountingStateMachine();
        var hooks = new AtomicInteger();
        var engine = coldStarted(machine, hooks, true, refusingConfig(marker));

        engine.processSyncResponse(cold(PEER_PHASE, PEER_SNAPSHOT));
        engine.processSyncResponse(new SyncResponse<>(NODE_3, SyncedState.syncedState(PEER_SNAPSHOT, PEER_PHASE, List.of()), ResponderState.COLD));
        assertThat(awaitCondition(() -> machine.restores.get() >= 1)).as("precondition: the observer restored").isTrue();
        assertThat(effectsWithin(machine, hooks)).as("refused: nothing announced").isFalse();

        engine.clusterState(ClusterStateNotification.passive());
        assertThat(awaitCondition(engine::isPaused)).isTrue();
        var before = engine.currentPhaseForTesting();

        engine.processDecision(new Decision<>(NODE_2, PEER_PHASE, StateValue.V0, StateMachine.Batch.<TestCommand>emptyBatch()));

        assertThat(awaitCondition(() -> engine.currentPhaseForTesting().compareTo(before) > 0)).as("precondition: the decision was applied").isTrue();
        assertThat(engine.isPaused()).as("applying the decision does not resume the paused observer").isTrue();
        assertThat(effectsWithin(machine, hooks)).as("still paused: nothing announced").isFalse();
        marker.allow.set(true);
        engine.clusterState(ClusterStateNotification.active());

        assertThat(engine.isObserving()).as("#3211: the quorum ACTIVE resumes the observer into a fresh sync round, not Observing").isFalse();
        engine.processSyncResponse(cold(PEER_PHASE, PEER_SNAPSHOT));
        engine.processSyncResponse(new SyncResponse<>(NODE_3, SyncedState.syncedState(PEER_SNAPSHOT, PEER_PHASE, List.of()), ResponderState.COLD));

        assertThat(awaitCondition(engine::isObserving)).as("the fresh round activates the observer").isTrue();
        assertThat(awaitCondition(() -> machine.replays.get() >= 1 && hooks.get() >= 1)).as("reaching Observing announced the restore").isTrue();
        assertThat(awaitCondition(() -> machine.replays.get() > 1 || hooks.get() > 1, SETTLE_MILLIS)).as("once").isFalse();
    }

    private static ProtocolConfig refusingConfig(GateMarker marker) {
        // A 60 s sync retry (the test config's 100 ms would do): `doSynchronize` has no guard for `Paused`, so a retry
        // tick queued before the pause would run after it and turn the engine back into `Syncing` mid-test, under load.
        return ProtocolConfig.consensusConfig(timeSpan(60).seconds(), timeSpan(60).seconds(), Option.some(marker));
    }

    /// A participation marker whose record is refused until `allow` is set: `activate()` fails closed meanwhile.
    private static final class GateMarker implements ParticipationMarker {
        final AtomicBoolean allow = new AtomicBoolean();
        final AtomicInteger attempts = new AtomicInteger();

        @Override
        public Participation resolve() {
            return Participation.UNKNOWN;
        }

        @Override
        public Result<Unit> recordParticipation() {
            attempts.incrementAndGet();

            return allow.get()
                   ? Result.success(Unit.unit())
                   : MARKER_REFUSED.result();
        }
    }

    /// A listener that throws is logged and skipped: the activation tail (start promise, buffered decisions, first phase)
    /// has already run or still runs, `start()` resolves, and the listeners registered after it still run.
    @Test
    void aThrowingListener_doesNotWedgeStart_andTheOtherListenersStillRun() {
        var machine = new CountingStateMachine();
        var hooks = new AtomicInteger();
        var engine = coldStarted(machine, hooks);
        var startPromise = engine.start();
        var after = new AtomicInteger();

        engine.onStateRestored(() -> {
            throw new IllegalStateException("listener failure");
        });
        engine.onStateRestored(after::incrementAndGet);
        engine.processSyncResponse(cold(PEER_PHASE, PEER_SNAPSHOT));

        assertThat(awaitCondition(engine::isActive)).isTrue();
        assertThat(awaitCondition(startPromise::isResolved)).as("start() resolves although a listener threw").isTrue();
        assertThat(awaitCondition(() -> after.get() == 1)).as("the listener registered after the failing one still ran").isTrue();
        assertThat(hooks.get()).as("and the one registered before it").isEqualTo(1);
        assertThat(machine.replays.get()).isEqualTo(1);
    }

    /// The replay is contained too: it is the first step of the announce, and the listeners after it still run.
    @Test
    void aThrowingReplay_doesNotWedgeStart_andTheListenersStillRun() {
        var machine = new CountingStateMachine();
        var hooks = new AtomicInteger();
        var engine = coldStarted(machine, hooks);
        var startPromise = engine.start();

        machine.failReplay = true;
        engine.processSyncResponse(cold(PEER_PHASE, PEER_SNAPSHOT));

        assertThat(awaitCondition(engine::isActive)).isTrue();
        assertThat(awaitCondition(startPromise::isResolved)).as("start() resolves although the replay threw").isTrue();
        assertThat(awaitCondition(() -> hooks.get() == 1)).as("the listeners ran after the failed replay").isTrue();
    }

    /// The announce follows the activation event: a consumer sees `ConsensusActive` first (the deployment manager drops
    /// replayed puts while it still considers the node dormant), then the replay, then the listeners.
    @Test
    void theAnnounceFollowsTheConsensusActiveEvent_replayBeforeListeners() {
        var machine = new CountingStateMachine();
        var sequence = machine.order;
        var network = new TestClusterNetwork();
        var engine = new RabiaEngine<>(new TestTopologyManager(NODE_1, 3),
                                       network,
                                       machine,
                                       ProtocolConfig.consensusConfig(timeSpan(60).seconds(), timeSpan(60).seconds()),
                                       ConsensusMetrics.noop(),
                                       false,
                                       timeSpan(50).millis(),
                                       event -> sequence.add(event.getClass().getSimpleName()));

        engines.add(engine);
        engine.onStateRestored(() -> sequence.add("listener"));
        engine.clusterState(ClusterStateNotification.active());
        assertThat(awaitCondition(() -> network.getMessages().stream().anyMatch(SyncRequest.class::isInstance))).isTrue();
        engine.processSyncResponse(cold(PEER_PHASE, PEER_SNAPSHOT));

        assertThat(awaitCondition(() -> sequence.contains("listener"))).isTrue();
        assertThat(sequence.indexOf("ConsensusActive")).as("%s", sequence).isGreaterThanOrEqualTo(0);
        assertThat(sequence.indexOf("ConsensusActive")).as("%s", sequence).isLessThan(sequence.indexOf("replay"));
        assertThat(sequence.indexOf("replay")).as("%s", sequence).isLessThan(sequence.indexOf("listener"));
    }

    /// An observer is not ACTIVE in the voting sense but does serve the restored state, so its restore must still
    /// replay and run the hooks: the guard is "left Syncing", not "is a voter".
    @Test
    void successfulRestore_onAnObserver_stillReplaysOnceAndRunsTheHookOnce() {
        var machine = new CountingStateMachine();
        var hooks = new AtomicInteger();
        var engine = coldStarted(machine, hooks, true);

        // An observer is not part of the majority it adopts from, so it needs a majority of the voters' answers.
        engine.processSyncResponse(cold(PEER_PHASE, PEER_SNAPSHOT));
        engine.processSyncResponse(new SyncResponse<>(NODE_3, SyncedState.syncedState(PEER_SNAPSHOT, PEER_PHASE, List.of()), ResponderState.COLD));

        assertThat(awaitCondition(() -> machine.replays.get() >= 1)).as("the observer replays after it leaves Syncing").isTrue();
        assertThat(awaitCondition(() -> hooks.get() >= 1)).isTrue();
        assertThat(machine.replays.get()).isEqualTo(1);
        assertThat(hooks.get()).isEqualTo(1);
    }

    private RabiaEngine<TestCommand> coldStarted(StateMachine<TestCommand> machine, AtomicInteger hooks) {
        return coldStarted(machine, hooks, false);
    }

    private RabiaEngine<TestCommand> coldStarted(StateMachine<TestCommand> machine,
                                                 AtomicInteger hooks,
                                                 boolean gatedObserver) {
        return coldStarted(machine,
                           hooks,
                           gatedObserver,
                           ProtocolConfig.consensusConfig(timeSpan(60).seconds(), timeSpan(60).seconds()));
    }

    private RabiaEngine<TestCommand> coldStarted(StateMachine<TestCommand> machine,
                                                 AtomicInteger hooks,
                                                 boolean gatedObserver,
                                                 ProtocolConfig config) {
        var network = new TestClusterNetwork();
        var engine = new RabiaEngine<>(new TestTopologyManager(NODE_1, 3),
                                       network,
                                       machine,
                                       config,
                                       ConsensusMetrics.noop(),
                                       gatedObserver,
                                       timeSpan(50).millis());

        engines.add(engine);
        engine.onStateRestored(hooks::incrementAndGet);
        engine.clusterState(ClusterStateNotification.active());
        if (gatedObserver) {
            engine.authorizeObservation();
        }
        assertThat(awaitCondition(() -> network.getMessages().stream().anyMatch(SyncRequest.class::isInstance)))
            .as("the engine started its sync round before responses are delivered")
            .isTrue();

        return engine;
    }

    private static SyncResponse<TestCommand> cold(Phase phase, byte[] snapshot) {
        return new SyncResponse<>(NODE_2, SyncedState.syncedState(snapshot, phase, List.of()), ResponderState.COLD);
    }

    /// True if a replay or a hook shows up within the settle window. A bounded negative wait: on the unfixed engine the
    /// replay follows the failed activation within microseconds, so a quiet window of this length is not a race.
    private static boolean effectsWithin(CountingStateMachine machine, AtomicInteger hooks) {
        var deadline = System.nanoTime() + MILLISECONDS.toNanos(SETTLE_MILLIS);

        while (System.nanoTime() < deadline) {
            if (machine.replays.get() > 0 || hooks.get() > 0) {
                return true;
            }

            Thread.onSpinWait();
        }

        return machine.replays.get() > 0 || hooks.get() > 0;
    }

    private static boolean awaitCondition(BooleanSupplier condition) {
        return awaitCondition(condition, TIMEOUT_MILLIS);
    }

    private static boolean awaitCondition(BooleanSupplier condition, long millis) {
        var deadline = System.nanoTime() + MILLISECONDS.toNanos(millis);

        while (System.nanoTime() < deadline) {
            if (condition.getAsBoolean()) {
                return true;
            }

            Thread.onSpinWait();
        }

        return condition.getAsBoolean();
    }

    /// Counts the two restore effects the engine drives: the silent install and the notification replay.
    private static final class CountingStateMachine extends TestStateMachine {
        final AtomicInteger restores = new AtomicInteger();
        final AtomicInteger replays = new AtomicInteger();
        final List<String> order = new CopyOnWriteArrayList<>();
        volatile boolean failReplay;

        @Override
        public Result<Unit> restoreCommittedSnapshot(byte[] snapshot, long nextSlot) {
            restores.incrementAndGet();

            return super.restoreCommittedSnapshot(snapshot, nextSlot);
        }

        @Override
        public Unit replayNotifications() {
            replays.incrementAndGet();
            order.add("replay");
            if (failReplay) {
                throw new IllegalStateException("replay failure");
            }

            return Unit.unit();
        }
    }
}
