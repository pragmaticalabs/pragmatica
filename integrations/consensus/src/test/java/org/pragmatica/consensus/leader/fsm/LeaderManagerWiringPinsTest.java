/*
 *  Copyright (c) 2020-2025 Sergiy Yevtushenko.
 *
 *  Licensed under the Apache License, Version 2.0 (the "License");
 *  you may not use this file except in compliance with the License.
 */
package org.pragmatica.consensus.leader.fsm;

import java.util.concurrent.atomic.AtomicReference;

import org.pragmatica.lang.Option;
import org.pragmatica.lang.io.TimeSpan;
import org.pragmatica.messaging.MessageRouter;

import org.junit.jupiter.api.Test;

import static org.pragmatica.consensus.leader.fsm.PinNode.PEER_A;
import static org.assertj.core.api.Assertions.assertThat;

/// #3855 edit round: what the manager's install-time calls leave in the context, read from the context itself (the manager
/// has no accessor for it): the pre-vote it switches on, the round timeout the wiring passes, the re-assertion period the
/// transport view is installed with, and the view sequence a push records before the FSM sees the commit.
class LeaderManagerWiringPinsTest {
    @Test
    void enableLeaderPreVote_installsThePreVote() {
        var h = PinNode.dormant(MessageRouter.mutable(), _ -> true, () -> true);

        try {
            var ctx = PinNode.ctxOf(h);
            var manager = LeaderInboundForTest.manager(ctx, false);

            assertThat(ctx.preVote().isEmpty()).as("instrument: no pre-vote before the manager enables it").isTrue();
            manager.enableLeaderPreVote();
            assertThat(ctx.preVote().isPresent()).as("the manager's enable reached the context").isTrue();
        } finally {
            PinNode.shutdown(h);
        }
    }

    /// The wiring's timed overload hands the pre-vote the round timeout it was given, not the default.
    @Test
    void wiringEnablePreVote_withATimeout_handsItToThePreVote() throws ReflectiveOperationException {
        var h = PinNode.dormant(MessageRouter.mutable(), _ -> true, () -> true);

        try {
            var ctx = PinNode.ctxOf(h);
            var timeout = TimeSpan.timeSpan(7).seconds();

            assertThat(timeout).as("instrument: the row's timeout is not the default").isNotEqualTo(LeaderPreVote.DEFAULT_TIMEOUT);
            LeaderInboundForTest.wiring(ctx).enablePreVote(timeout);
            var field = LeaderPreVote.class.getDeclaredField("timeout");

            field.setAccessible(true);
            assertThat(field.get(ctx.preVote().unwrap())).as("the round timeout the wiring was given").isEqualTo(timeout);
        } finally {
            PinNode.shutdown(h);
        }
    }

    /// `installTransportView` on the manager re-asserts at the documented period.
    @Test
    void installTransportView_usesTheDefaultReassertPeriod() throws ReflectiveOperationException {
        var h = PinNode.dormant(MessageRouter.mutable(), _ -> true, () -> true);

        try {
            var ctx = PinNode.ctxOf(h);
            var manager = LeaderInboundForTest.manager(ctx, false);
            var field = LeaderElectionContext.class.getDeclaredField("reassertPeriod");

            field.setAccessible(true);

            manager.installTransportView(Option::none);
            assertThat(((AtomicReference<?>) field.get(ctx)).get()).as("the period the manager installed")
                      .isEqualTo(LeaderElectionDefaults.DEFAULT_REASSERT_PERIOD);
        } finally {
            PinNode.shutdown(h);
        }
    }

    /// A commit pushed while the node is `Dormant` is dropped by the FSM, so the manager's own observation is the only
    /// record of its sequence.
    @Test
    void pushedCommit_inDormant_isRecordedByTheManager() {
        var h = PinNode.dormant(MessageRouter.mutable(), _ -> true, () -> true);

        try {
            var ctx = PinNode.ctxOf(h);
            var manager = LeaderInboundForTest.manager(ctx, false);

            manager.onLeaderCommitted(PEER_A, 42L);
            OnDrainer.drained(ctx);
            assertThat(h.state()).as("instrument: Dormant dropped the commit").isInstanceOf(LeaderElectionState.Dormant.class);
            assertThat(ctx.committedViewSequence()).as("the manager recorded the pushed sequence").isEqualTo(42L);
        } finally {
            PinNode.shutdown(h);
        }
    }
}
