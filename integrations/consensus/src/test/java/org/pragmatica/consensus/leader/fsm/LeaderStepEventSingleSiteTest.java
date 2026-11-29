/*
 *  Copyright (c) 2020-2025 Sergiy Yevtushenko.
 *
 *  Licensed under the Apache License, Version 2.0 (the "License");
 *  you may not use this file except in compliance with the License.
 */
package org.pragmatica.consensus.leader.fsm;

import java.lang.reflect.Method;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.fsm.ClusterFsmEvent;
import org.pragmatica.consensus.leader.LeaderManager.LeaderProposalHandler;
import org.pragmatica.consensus.leader.fsm.LeaderElectionEvents.ViewReassertDue;
import org.pragmatica.consensus.topology.TransportView;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.io.TimeSpan;
import org.pragmatica.messaging.MessageRouter;
import org.pragmatica.statemachine.Fsm;
import org.pragmatica.statemachine.FsmTestHarness;

import static org.assertj.core.api.Assertions.assertThat;

/// #3846 L3b, A12: the machine has ONE `handle` site, [LeaderElectionState#handle]. INVARIANT: a step of the node's own
/// lifetime (`ViewReassertDue`, A11) is taken at that site in every state, so no state can drop it or take it
/// differently. ENFORCER: the reflection row (no permit declares `handle`, with a control that the scan can see a
/// declaration) and the behaviour row (the re-assertion fired as a step: disarmed, one `NodeAdded` handled, and the view
/// it carried is the transport's CURRENT view at fire time, not the view at arm time).
class LeaderStepEventSingleSiteTest {
    private static final NodeId SELF = new NodeId("node-1");
    private static final NodeId PEER = new NodeId("node-2");
    private static final NodeId PEER_B = new NodeId("node-3");
    private static final List<NodeId> CORES = List.of(SELF, PEER, PEER_B);
    private static final List<NodeId> WITHOUT_PEER_B = List.of(SELF, PEER);
    private static final TimeSpan LONG = TimeSpan.timeSpan(60).seconds();
    private static final TimeSpan ONE_MS = TimeSpan.timeSpan(1).millis();
    private static final long WITHIN_SECONDS = 10;

    private FsmTestHarness<LeaderElectionState, ClusterFsmEvent> harness;
    private LeaderElectionContext ctx;

    @AfterEach
    void stopTimers() {
        if (harness != null) {
            OnDrainer.dispatch(ctx, new ClusterFsmEvent.Shutdown());
        }
    }

    @Test
    void noPermittedState_declaresHandle() {
        var permits = LeaderElectionState.class.getPermittedSubclasses();

        assertThat(declaresHandle(LeaderElectionState.class)).as("control: the scan sees the interface's own `handle`")
                                                             .isTrue();
        assertThat(permits).as("instrument: the scan covers the nine permitted states").hasSize(9);
        assertThat(Arrays.stream(permits)
                         .filter(LeaderStepEventSingleSiteTest::declaresHandle)
                         .toList()).as("permitted states that declare `handle`, a second site for the steps of the node's lifetime")
                                   .isEmpty();
    }

    @Test
    void viewReassertDue_runsAsAStep_disarms_andReadsTheViewCurrentAtFireTime() {
        start();
        var transport = new AtomicReference<>(TransportView.transportView(WITHOUT_PEER_B, 7L));

        assertThat(ctx.applyTopology(new ClusterFsmEvent.NodeAdded(SELF, CORES, 6L))).as("instrument: the view is stored")
                                                                                     .isTrue();
        ctx.installTransportView(() -> Option.some(transport.get()), ONE_MS);
        // Armed and re-read inside ONE drainer task: the timer's step queues behind it, so it fires after the view changed.
        OnDrainer.run(ctx, () -> armThenChangeTheTransportView(transport));
        Awaitility.await("the re-assertion step handled the NodeAdded it dispatched")
                  .atMost(WITHIN_SECONDS, TimeUnit.SECONDS)
                  .until(() -> handledCount(ClusterFsmEvent.NodeAdded.class) > 0);
        OnDrainer.drained(ctx);

        assertThat(handledCount(ViewReassertDue.class)).as("the re-assertion fired once, as a step").isEqualTo(1);
        assertThat(handledCount(ClusterFsmEvent.NodeAdded.class)).as("one NodeAdded handled").isEqualTo(1);
        assertThat(ctx.reassertionArmedForTest()).as("the re-assertion disarmed when it fired").isFalse();
        assertThat(ctx.currentTopology()).as("the view the transport had at FIRE time, not at arm time")
                                         .containsExactlyElementsOf(CORES);
    }

    private void armThenChangeTheTransportView(AtomicReference<TransportView> transport) {
        assertThat(ctx.removeFromView(PEER_B)).as("instrument: the removal applies and arms the re-assertion").isTrue();
        assertThat(ctx.reassertionArmedForTest()).as("instrument: armed").isTrue();
        transport.set(TransportView.transportView(CORES, 8L));
    }

    private long handledCount(Class<? extends ClusterFsmEvent> type) {
        return harness.handled()
                      .stream()
                      .filter(handled -> type.isInstance(handled.event()))
                      .count();
    }

    private static boolean declaresHandle(Class<?> type) {
        return Arrays.stream(type.getDeclaredMethods())
                     .map(Method::getName)
                     .anyMatch("handle"::equals);
    }

    private void start() {
        harness = FsmTestHarness.<LeaderElectionState, ClusterFsmEvent> harness("single-site", this::contextOver);
        ctx = harness.state()
                     .ctx();
    }

    private LeaderElectionState contextOver(Fsm<LeaderElectionState, ClusterFsmEvent> fsm) {
        Option<LeaderProposalHandler> noHandler = Option.none();

        return new LeaderElectionContext(fsm,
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
                                         () -> false,
                                         Option::none,
                                         LONG,
                                         LONG,
                                         LONG,
                                         _ -> true,
                                         LONG).dormant();
    }
}
