/*
 *  Copyright (c) 2020-2025 Sergiy Yevtushenko.
 *
 *  Licensed under the Apache License, Version 2.0 (the "License");
 *  you may not use this file except in compliance with the License.
 */
package org.pragmatica.consensus.leader.fsm;

import static org.pragmatica.consensus.leader.fsm.LeaderInboundForTest.inbound;

import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.fsm.ClusterFsmEvent;
import org.pragmatica.consensus.leader.LeaderManager.LeaderProposalHandler;
import org.pragmatica.consensus.leader.LeaderNotification.LeaderChange;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.io.TimeSpan;
import org.pragmatica.messaging.MessageRouter;
import org.pragmatica.statemachine.Fsm;
import org.pragmatica.statemachine.FsmObserver;
import org.pragmatica.statemachine.FsmTags;

import static org.assertj.core.api.Assertions.assertThat;

/// The scaffolding the serial-executor census tests share ([LeaderEntryPointAtomicityTest],
/// [LeaderSerialDispatchCensusTest], [LeaderTimerSerialCensusTest], [LeaderHookFollowUpTest] and the readers of
/// `holdDrainer`): the two-node cluster-mode context whose timers are all long, the recording observer, the held
/// drainer and the no-op `LeaderChange` route. One copy each, so the census classes keep only their case tables.
final class LeaderFsmFixtures {
    private static final NodeId SELF = new NodeId("core-0");
    private static final NodeId PEER = new NodeId("core-1");
    private static final List<NodeId> CORES = List.of(SELF, PEER);
    private static final TimeSpan LONG = TimeSpan.timeSpan(60).seconds();

    private LeaderFsmFixtures() {}

    /// A drainer held by another thread until [HeldDrainer#release].
    record HeldDrainer(Thread holder, CountDownLatch latch) {
        void release() throws InterruptedException {
            latch.countDown();
            holder.join(TimeUnit.SECONDS.toMillis(10));
            assertThat(holder.isAlive()).as("instrument: the holder finished draining")
                                        .isFalse();
        }
    }

    static HeldDrainer holdDrainer(LeaderElectionContext ctx) throws InterruptedException {
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var holder = Thread.ofPlatform()
                           .start(() -> inbound(ctx).serially(() -> block(entered, release)));

        assertThat(entered.await(10, TimeUnit.SECONDS)).as("instrument: the holder owns the drainer")
                                                       .isTrue();

        return new HeldDrainer(holder, release);
    }

    private static void block(CountDownLatch entered, CountDownLatch release) {
        entered.countDown();
        try {
            release.await(10, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread()
                  .interrupt();
        }
    }

    /// The observer that appends every transition target and every handled or ignored event to `sink`.
    static FsmObserver<LeaderElectionState, ClusterFsmEvent> recorder(List<Object> sink) {
        return new FsmObserver<>() {
            @Override
            public void onTransition(FsmTags tags, LeaderElectionState from, LeaderElectionState to) {
                sink.add(to);
            }

            @Override
            public void onCasLost(FsmTags tags, LeaderElectionState expected, LeaderElectionState actual) {}

            @Override
            public void onEventIgnored(FsmTags tags, LeaderElectionState state, ClusterFsmEvent event) {
                sink.add(event);
            }

            @Override
            public void onHandled(FsmTags tags, LeaderElectionState state, ClusterFsmEvent event) {
                sink.add(event);
            }
        };
    }

    static void ignoreChange(LeaderChange change) {}

    /// A KV read that answers none on its first call and `source` on every later one: the first read is the one an
    /// earlier entry (`QuorumWaiting`) makes, so the second is `AwaitingKvSync.onEntered`'s own pull, the read under test.
    static <T> Supplier<Option<T>> noneOnFirstCall(Supplier<Option<T>> source) {
        var calls = new AtomicInteger();

        return () -> calls.incrementAndGet() == 1
                     ? Option.<T>none()
                     : source.get();
    }

    /// `core-0` in a two-node cluster-mode election whose proposal never settles; every delay is 60 s.
    static LeaderElectionContext context(Fsm<LeaderElectionState, ClusterFsmEvent> fsm, MessageRouter router) {
        LeaderProposalHandler neverSettling = (_, _) -> Promise.promise();
        var kvLeader = new AtomicReference<Option<LeaderElectionEvents.LeaderCommitted>>(Option.none());

        return new LeaderElectionContext(fsm,
                                         SELF,
                                         Option.some(neverSettling),
                                         CORES,
                                         router,
                                         LONG,
                                         LONG,
                                         LONG,
                                         LONG,
                                         LeaderElectionDefaults.DEFAULT_STUCK_ELECTION_THRESHOLD,
                                         LeaderElectionDefaults.DEFAULT_JITTER_SOURCE,
                                         LeaderElectionDefaults.DEFAULT_RABIA_TERM_SUPPLIER,
                                         () -> true,
                                         kvLeader::get,
                                         LONG,
                                         LONG);
    }
}
