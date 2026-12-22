// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.wiring;

import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.pragmatica.aether.deployment.cluster.fsm2.MembershipSlice;
import org.pragmatica.aether.deployment.membership.committed.Effect;
import org.pragmatica.aether.deployment.membership.committed.Input;
import org.pragmatica.aether.deployment.membership.committed.NodeReadyMessage;
import org.pragmatica.aether.deployment.membership.committed.NodeRecordApplier.NodeSide;
import org.pragmatica.aether.deployment.membership.committed.NodeSideHolder;
import org.pragmatica.aether.slice.kvstore.AetherValue.NodeRecordValue;
import org.pragmatica.consensus.NodeId;

import static org.assertj.core.api.Assertions.assertThat;
import static org.pragmatica.aether.deployment.wiring.MembershipSliceRebuildTest.active;
import static org.pragmatica.aether.deployment.wiring.MembershipSliceRebuildTest.admitted;

/// Lane L7c (C-L5A-1): the node half of `NodeReady` reads this node's committed record from its holder and reports the
/// admitted life it applied, on every interval while the record stays `ADMITTED`, and nothing once it moves on.
class NodeReadySenderTest {
    private static final NodeId JOINER = NodeId.nodeId("member-7").unwrap();
    private static final long BOOT = 41L;
    /// Not `Timing.DEFAULT.nodeReadyResend()`, so a sender that ignores the interval it is given is caught.
    private static final long RESEND = 7_000L;

    private final ManualTimerService clock = new ManualTimerService();
    private final List<NodeReadyMessage> sent = new ArrayList<>();
    private final NodeSideHolder holder = NodeSideHolder.nodeSideHolder(NodeSide.nodeSide(JOINER, MembershipSlice.GLOBAL_RING));
    private final NodeReadySender sender = NodeReadySender.nodeReadySender(holder, sent::add, clock, RESEND);

    /// Must-fail: an ADMITTED record is reported with the life it applied (`NodeSendNodeReady`), and again on the next
    /// interval: a report lost while no leader FSM is active is repeated, not dropped for good.
    @Test
    void admittedRecord_eachInterval_sendsTheAppliedLife() {
        apply(admitted(BOOT));
        sender.start();

        clock.advance(RESEND);
        assertThat(sent).containsExactly(NodeReadyMessage.nodeReadyMessage(Input.NodeReady.nodeReady(JOINER, BOOT, 1L)));

        clock.advance(RESEND);
        assertThat(sent).as("resent while ADMITTED")
                        .hasSize(2);
    }

    /// Must-fail: the report stops once the record moves on; an ACTIVE node reports nothing.
    @Test
    void recordMovesOnToActive_sendsNothingMore() {
        apply(admitted(BOOT));
        sender.start();
        clock.advance(RESEND);

        apply(activeAt(2L));
        clock.advance(3 * RESEND);

        assertThat(sent).hasSize(1);
    }

    /// Must-fail: the cadence is the interval the sender is given (`Timing.nodeReadyResend` in production), not a literal of its own.
    @Test
    void firstSend_isOneGivenIntervalOut() {
        apply(admitted(BOOT));
        sender.start();

        clock.advance(RESEND - 1);
        assertThat(sent).as("nothing before the given interval").isEmpty();

        clock.advance(1);
        assertThat(sent).as("one send at the given interval").hasSize(1);
    }

    /// The first send is one interval out, and a stopped sender sends nothing more.
    @Test
    void stop_endsTheCadence() {
        apply(admitted(BOOT));
        sender.start();
        assertThat(sent).as("nothing before the first interval").isEmpty();

        sender.stop();
        clock.advance(3 * RESEND);

        assertThat(sent).isEmpty();
    }

    private void apply(NodeRecordValue value) {
        holder.onRecord(Effect.RecordUpdate.recordUpdate(JOINER, MembershipSlice.toRecord(value).unwrap()));
    }

    private static NodeRecordValue activeAt(long ep) {
        var value = active(BOOT);

        return NodeRecordValue.nodeRecordValue(ep,
                                               value.phase(),
                                               value.role(),
                                               value.communityId(),
                                               value.storageId(),
                                               value.placement(),
                                               value.bootToken(),
                                               value.drain(),
                                               value.drainOutcome(),
                                               value.replacedBy(),
                                               value.phaseEnteredAtMs(),
                                               value.reapAttempts(),
                                               value.freedAtMs());
    }
}
