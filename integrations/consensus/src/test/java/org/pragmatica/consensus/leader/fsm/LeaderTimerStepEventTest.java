/*
 *  Copyright (c) 2020-2025 Sergiy Yevtushenko.
 *
 *  Licensed under the Apache License, Version 2.0 (the "License");
 *  you may not use this file except in compliance with the License.
 */
package org.pragmatica.consensus.leader.fsm;

import java.util.List;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.LockSupport;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.fsm.ClusterFsmEvent;
import org.pragmatica.consensus.leader.LeaderManager.LeaderProposalHandler;
import org.pragmatica.consensus.leader.fsm.LeaderElectionEvents.ConsensusReady;
import org.pragmatica.consensus.leader.fsm.LeaderElectionEvents.KvSyncGraceTimeout;
import org.pragmatica.consensus.leader.fsm.LeaderElectionEvents.LeaseCheckDue;
import org.pragmatica.consensus.leader.fsm.LeaderElectionEvents.LeaderCommitted;
import org.pragmatica.consensus.leader.fsm.LeaderElectionEvents.ObservationDue;
import org.pragmatica.consensus.leader.fsm.LeaderElectionEvents.PollDue;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.io.TimeSpan;
import org.pragmatica.messaging.MessageRouter;
import org.pragmatica.statemachine.Fsm;
import org.pragmatica.statemachine.FsmTestHarness;

import static org.assertj.core.api.Assertions.assertThat;
import static org.pragmatica.consensus.fsm.Observations.seq;
import static org.pragmatica.consensus.leader.fsm.LeaderCommits.commitLeaderOnDrainer;

/// #3846 L3a, A10: the state's own timers (`PollDue` of QuorumWaiting, `ObservationDue` of Electing and ReElecting,
/// `LeaseCheckDue` of Led) are step events bound to the origin of the entry that armed them. INVARIANT: a timer's body
/// runs as an FSM step through its origin, so the Fsm start check refuses it once its entry has exited. ENFORCER:
/// the origin start check of `EpisodeHandle` (L1, L2); these rows pin it per event. Per event, two rows: the stale
/// event (a handle taken before the exit, the FSM now in a NEW entry of the same state, whose arm would run the body
/// were the origin not checked) leaves the body's read counter and the state untouched, and the live event
/// (control) moves that counter, so the counter can fail. Deterministic: the timer's own body is awaited by `isDone()`
/// and the drainer is flushed ([OnDrainer#drained]); no margin.
class LeaderTimerStepEventTest {
    private static final NodeId SELF = new NodeId("node-1");
    private static final NodeId PEER = new NodeId("node-2");
    private static final NodeId PEER_B = new NodeId("node-3");
    private static final List<NodeId> CORES = List.of(SELF, PEER, PEER_B);
    private static final TimeSpan LONG = TimeSpan.timeSpan(60).seconds();
    private static final TimeSpan ONE_MS = TimeSpan.timeSpan(1).millis();
    private static final long WITHIN_SECONDS = 10;

    private FsmTestHarness<LeaderElectionState, ClusterFsmEvent> harness;
    private LeaderElectionContext ctx;
    private final AtomicBoolean consensusReady = new AtomicBoolean(false);
    private final AtomicInteger kvReads = new AtomicInteger();
    private final AtomicInteger pingReads = new AtomicInteger();

    @AfterEach
    void stopTimers() {
        if (harness != null) {
            OnDrainer.dispatch(ctx, new ClusterFsmEvent.Shutdown());
        }
    }

    // ---- PollDue (QuorumWaiting) ----
    @Test
    void pollDue_ofAnExitedQuorumWaiting_runsNoBody() {
        var stale = exitQuorumWaiting();
        var exited = harness.state();
        var reads = kvReads.get();

        afterTimer(stale.schedule(new PollDue(), ONE_MS));

        assertThat(kvReads.get()).as("a PollDue of an exited QuorumWaiting ran the poll body").isEqualTo(reads);
        assertThat(harness.state()).as("a PollDue of an exited entry reached the state that replaced it")
                                   .isSameAs(exited);
    }

    @Test
    void pollDue_ofTheLiveQuorumWaiting_runsTheBody() {
        start();
        OnDrainer.dispatch(harness, new ClusterFsmEvent.QuorumEstablished());
        var reads = kvReads.get();

        afterTimer(handleOfTheCurrentEntry().schedule(new PollDue(), ONE_MS));

        assertThat(kvReads.get()).as("control: a live PollDue did not run the poll body").isGreaterThan(reads);
    }

    // ---- ObservationDue (Electing) ----
    @Test
    void observationDue_ofAnExitedElecting_runsNoBody() {
        var stale = exitElecting();
        var exited = harness.state();
        var reads = kvReads.get();

        afterTimer(stale.schedule(new ObservationDue(), ONE_MS));

        assertThat(kvReads.get()).as("an ObservationDue of an exited Electing ran the observation body")
                                 .isEqualTo(reads);
        assertThat(harness.state()).as("an ObservationDue of an exited entry reached the state that replaced it")
                                   .isSameAs(exited);
    }

    @Test
    void observationDue_ofTheLiveElecting_runsTheBody() {
        enterElecting();
        var reads = kvReads.get();

        afterTimer(handleOfTheCurrentEntry().schedule(new ObservationDue(), ONE_MS));

        assertThat(kvReads.get()).as("control: a live ObservationDue did not run the observation body")
                                 .isGreaterThan(reads);
    }

    // ---- ObservationDue (ReElecting) ----
    @Test
    void observationDue_ofAnExitedReElecting_runsNoBody() {
        var stale = exitReElecting();
        var exited = harness.state();
        var reads = kvReads.get();

        afterTimer(stale.schedule(new ObservationDue(), ONE_MS));

        assertThat(kvReads.get()).as("an ObservationDue of an exited ReElecting ran the observation body")
                                 .isEqualTo(reads);
        assertThat(harness.state()).as("an ObservationDue of an exited entry reached the state that replaced it")
                                   .isSameAs(exited);
    }

    @Test
    void observationDue_ofTheLiveReElecting_runsTheBody() {
        enterReElecting();
        var reads = kvReads.get();

        afterTimer(handleOfTheCurrentEntry().schedule(new ObservationDue(), ONE_MS));

        assertThat(kvReads.get()).as("control: a live ObservationDue did not run the observation body")
                                 .isGreaterThan(reads);
    }

    // ---- LeaseCheckDue (Led, follower tenure) ----
    @Test
    void leaseCheckDue_ofAnExitedLed_runsNoBody() {
        var stale = exitLed();
        var exited = harness.state();
        var reads = pingReads.get();

        afterTimer(stale.schedule(new LeaseCheckDue(), ONE_MS));

        assertThat(pingReads.get()).as("a LeaseCheckDue of an exited Led ran the lease body").isEqualTo(reads);
        assertThat(harness.state()).as("a LeaseCheckDue of an exited entry reached the state that replaced it")
                                   .isSameAs(exited);
    }

    @Test
    void leaseCheckDue_ofTheLiveLed_runsTheBody() {
        enterLed();
        var reads = pingReads.get();

        afterTimer(handleOfTheCurrentEntry().schedule(new LeaseCheckDue(), ONE_MS));

        assertThat(pingReads.get()).as("control: a live LeaseCheckDue did not run the lease body")
                                   .isGreaterThan(reads);
    }

    private LeaderElectionContext.EpisodeHandle exitQuorumWaiting() {
        start();
        OnDrainer.dispatch(harness, new ClusterFsmEvent.QuorumEstablished());

        var stale = exitCurrentEntry();

        OnDrainer.dispatch(harness, new ClusterFsmEvent.QuorumEstablished());
        assertThat(harness.state()).as("control: the QuorumWaiting that replaced the exited one is a new entry")
                                   .isInstanceOf(LeaderElectionState.QuorumWaiting.class);

        return stale;
    }

    private LeaderElectionContext.EpisodeHandle exitElecting() {
        enterElecting();

        var stale = exitCurrentEntry();

        OnDrainer.dispatch(harness, new ClusterFsmEvent.QuorumEstablished());
        OnDrainer.dispatch(harness, new KvSyncGraceTimeout());
        assertThat(harness.state()).as("control: the Electing that replaced the exited one is a new entry")
                                   .isInstanceOf(LeaderElectionState.Electing.class);

        return stale;
    }

    private LeaderElectionContext.EpisodeHandle exitReElecting() {
        enterReElecting();

        var stale = exitCurrentEntry();

        OnDrainer.dispatch(harness, new ClusterFsmEvent.QuorumEstablished());
        OnDrainer.dispatch(harness, new KvSyncGraceTimeout());
        assertThat(harness.state()).as("control: the ReElecting that replaced the exited one is a new entry")
                                   .isInstanceOf(LeaderElectionState.ReElecting.class);

        return stale;
    }

    private LeaderElectionContext.EpisodeHandle exitLed() {
        enterLed();

        var stale = exitCurrentEntry();

        OnDrainer.dispatch(harness, new ClusterFsmEvent.QuorumEstablished());
        commitLeaderOnDrainer(harness, PEER);
        assertThat(harness.state()).as("control: the Led that replaced the exited one is a new entry")
                                   .isInstanceOf(LeaderElectionState.Led.class);

        return stale;
    }

    /// The handle of the current entry, taken before the FSM leaves it: the stale handle of a left episode.
    private LeaderElectionContext.EpisodeHandle exitCurrentEntry() {
        var stale = handleOfTheCurrentEntry();

        OnDrainer.dispatch(harness, new ClusterFsmEvent.QuorumDisappeared());

        return stale;
    }

    private void enterElecting() {
        reachAwaitingKvSync();
        OnDrainer.dispatch(harness, new KvSyncGraceTimeout());
        assertThat(harness.state()).as("control: the grace fall-through reached Electing")
                                   .isInstanceOf(LeaderElectionState.Electing.class);
    }

    /// A node that has led before re-elects: Led, the quorum lost and back, the grace elapsed with no committed leader.
    private void enterReElecting() {
        enterLed();
        OnDrainer.dispatch(harness, new ClusterFsmEvent.QuorumDisappeared());
        OnDrainer.dispatch(harness, new ClusterFsmEvent.QuorumEstablished());
        OnDrainer.dispatch(harness, new KvSyncGraceTimeout());
        assertThat(harness.state()).as("control: the grace fall-through of a node that has led reached ReElecting")
                                   .isInstanceOf(LeaderElectionState.ReElecting.class);
    }

    private void enterLed() {
        reachAwaitingKvSync();
        commitLeaderOnDrainer(harness, PEER);
        assertThat(harness.state()).as("control: a committed peer leader reached Led")
                                   .isInstanceOf(LeaderElectionState.Led.class);
    }

    private void reachAwaitingKvSync() {
        start();
        OnDrainer.dispatch(harness, new ClusterFsmEvent.QuorumEstablished());
        OnDrainer.dispatch(harness, new ClusterFsmEvent.NodeAdded(SELF, CORES, seq()));
        consensusReady.set(true);
        OnDrainer.dispatch(harness, new ConsensusReady());
    }

    private void afterTimer(ScheduledFuture<?> timer) {
        var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(WITHIN_SECONDS);

        while (!timer.isDone() && System.nanoTime() < deadline) {
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(1));
        }
        assertThat(timer.isDone()).as("the timer's body did not finish within the bound").isTrue();
        OnDrainer.drained(ctx);
    }

    private LeaderElectionContext.EpisodeHandle handleOfTheCurrentEntry() {
        return ctx.entryEpisode(harness.fsm()
                                       .entered()
                                       .lifetime());
    }

    private void start() {
        harness = FsmTestHarness.<LeaderElectionState, ClusterFsmEvent> harness("timer-step-event", this::contextOver);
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
                                              LONG,
                                              LONG,
                                              LeaderElectionDefaults.DEFAULT_STUCK_ELECTION_THRESHOLD,
                                              () -> 0.0,
                                              LeaderElectionDefaults.DEFAULT_RABIA_TERM_SUPPLIER,
                                              consensusReady::get,
                                              this::readKv,
                                              LONG,
                                              LONG,
                                              LONG,
                                              this::readPing,
                                              LONG);

        built.installKvSyncPending(() -> false);

        return built.dormant();
    }

    private Option<LeaderCommitted> readKv() {
        kvReads.incrementAndGet();

        return Option.none();
    }

    private boolean readPing(NodeId leader) {
        pingReads.incrementAndGet();

        return true;
    }
}
