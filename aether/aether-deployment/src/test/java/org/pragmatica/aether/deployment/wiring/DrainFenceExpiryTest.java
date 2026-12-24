// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.wiring;

import java.util.Set;

import org.pragmatica.aether.deployment.cluster.fsm2.ClusterInput;
import org.pragmatica.aether.deployment.cluster.fsm2.Timing;
import org.pragmatica.aether.slice.kvstore.AetherValue.NodeRecordValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.RingStateValue;
import org.pragmatica.aether.slice.kvstore.BootToken;
import org.pragmatica.aether.slice.kvstore.DrainCause;
import org.pragmatica.aether.slice.kvstore.DrainOutcome;
import org.pragmatica.aether.slice.kvstore.DrainOutcome.AtRisk;
import org.pragmatica.aether.slice.kvstore.DrainSpec;
import org.pragmatica.aether.slice.kvstore.NodePhase;
import org.pragmatica.aether.slice.kvstore.NodeRecordRole;
import org.pragmatica.aether.slice.kvstore.RingFence;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.dht.api.RingId;
import org.pragmatica.lang.Option;

import org.junit.jupiter.api.Test;

import static org.pragmatica.aether.deployment.wiring.MembershipSliceRebuildTest.GLOBAL_RING_STATE;
import static org.pragmatica.aether.deployment.wiring.MembershipSliceRebuildTest.active;
import static org.pragmatica.aether.deployment.wiring.MembershipSliceRebuildTest.commit;
import static org.pragmatica.aether.deployment.wiring.MembershipSliceRebuildTest.commitRing;
import static org.pragmatica.aether.deployment.wiring.WiringFixtures.SELF;
import static org.pragmatica.lang.Option.none;
import static org.pragmatica.lang.Option.some;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;


/// How a ring's push-lease fence ends when the deposed head never reports: a crashed head sends no `LeaseWindowElapsed`, so
/// the leader ends the window itself, and only then is the ring's next drain commanded. Through the production cluster FSM
/// and its timers; no test hands the FSM the end of the window. Each names its failing input.
class DrainFenceExpiryTest {
    private static final NodeId HEAD = NodeId.nodeId("member-a").unwrap();
    private static final NodeId NEXT = NodeId.nodeId("member-b").unwrap();
    private static final NodeId C = NodeId.nodeId("member-c").unwrap();
    private static final NodeId D = NodeId.nodeId("member-d").unwrap();
    private static final long HEAD_BOOT = 21L;
    private static final long NEXT_BOOT = 22L;
    private static final long HEAD_SEQ = 1L;
    private static final long NEXT_SEQ = 2L;
    private static final long WINDOW = Timing.DEFAULT.pushLeaseWindow();
    /// Far past every time these tests reach, so only the fence decides when the next drain is commanded.
    private static final long FAR_DEADLINE = ClusterRig.START_WALL + 100 * WINDOW;
    private static final RingFence HEAD_FENCE = RingFence.ringFence(HEAD, BootToken.bootToken(HEAD_BOOT), HEAD_SEQ);

    /// Failing input: a majority of the voters reports the drain head failed, its end fences the ring, and nothing ever sends
    /// the end of the window: the head is gone, and only its own node would have sent it.
    @Test
    void crashedHead_fenceEndsAfterTheWindow_andTheNextDrainIsCommanded() {
        try (var rig = new ClusterRig()) {
            commitVoters(rig);
            commitRing(rig, none(), ringState(none()));
            commit(rig, HEAD, none(), some(draining(HEAD_BOOT, HEAD_SEQ)));
            commit(rig, NEXT, none(), some(draining(NEXT_BOOT, NEXT_SEQ)));
            rig.activate();
            reportFailed(rig, C);
            reportFailed(rig, D);
            reportFailed(rig, SELF);
            await().untilAsserted(() -> assertThat(fenceOf(rig)).as("the crashed head's end fences the ring")
                                                  .isEqualTo(some(HEAD_FENCE)));
            rig.settle();
            assertFenceEndsAfterTheWindow(rig);
        }
    }

    /// Failing input: a new leader reads a committed fence at activation and never ends its window, so the ring's next drain is
    /// never commanded; or it ends the window at once, though it cannot know how much of it has passed.
    @Test
    void fenceReadAtActivation_endsOneFullWindowLater_andTheNextDrainIsCommanded() {
        try (var rig = new ClusterRig()) {
            commitVoters(rig);
            commitFencedRing(rig);
            rig.activate();
            assertFenceEndsAfterTheWindow(rig);
        }
    }

    // -- fixtures ------------------------------------------------------------------------------------------------------
    private static void assertFenceEndsAfterTheWindow(ClusterRig rig) {
        advance(rig, WINDOW - 1);
        assertThat(fenceOf(rig)).as("still fenced 1 ms before the window ends").isEqualTo(some(HEAD_FENCE));
        assertThat(isNextCommanded(rig)).as("no drain is commanded while the ring is fenced").isFalse();
        advance(rig, 1);
        awaitNextCommanded(rig);
    }

    private static void awaitNextCommanded(ClusterRig rig) {
        await().untilAsserted(() -> assertThat(fenceOf(rig)).as("the leader ends the window of a head that cannot")
                                              .isEqualTo(none()));
        await().untilAsserted(() -> assertThat(isNextCommanded(rig)).as("the ring's next drain is commanded").isTrue());
    }

    private static void commitVoters(ClusterRig rig) {
        commit(rig, SELF, none(), some(active(7L)));
        commit(rig, C, none(), some(active(23L)));
        commit(rig, D, none(), some(active(24L)));
    }

    /// The head already departed at risk with its fence committed, the next drain queued behind it.
    private static void commitFencedRing(ClusterRig rig) {
        commit(rig, HEAD, none(), some(departedAtRisk()));
        commit(rig, NEXT, none(), some(draining(NEXT_BOOT, NEXT_SEQ)));
        commitRing(rig, none(), ringState(some(HEAD_FENCE)));
    }

    private static RingStateValue ringState(Option<RingFence> fence) {
        return RingStateValue.ringStateValue(RingId.Global.global(), none(), NEXT_SEQ, fence).unwrap();
    }

    private static NodeRecordValue draining(long boot, long drainSeq) {
        return record(NodePhase.DRAINING,
                      boot,
                      some(DrainSpec.drainSpec(RingId.Global.global(), drainSeq, FAR_DEADLINE, DrainCause.COMMANDED)),
                      none());
    }

    private static NodeRecordValue departedAtRisk() {
        return record(NodePhase.DEPARTED, HEAD_BOOT, none(), some(AtRisk.atRisk("HEAD_CRASHED")));
    }

    private static NodeRecordValue record(NodePhase phase, long boot, Option<DrainSpec> drain, Option<DrainOutcome> outcome) {
        return NodeRecordValue.nodeRecordValue(1L,
                                               phase,
                                               NodeRecordRole.CORE,
                                               none(),
                                               none(),
                                               none(),
                                               some(BootToken.bootToken(boot)),
                                               drain,
                                               outcome,
                                               none(),
                                               ClusterRig.START_WALL,
                                               0,
                                               none());
    }

    /// `voter`'s first report, naming the drain head, delivered as the leader's report route delivers it.
    private static void reportFailed(ClusterRig rig, NodeId voter) {
        rig.interpreter.deliver(ClusterInput.SuspicionReported.suspicionReported(voter, 1L, Set.of(HEAD)));
        rig.settle();
    }

    private static void advance(ClusterRig rig, long ms) {
        rig.clock.advance(ms);
        rig.settle();
        rig.interpreter.deliver(new ClusterInput.Flush());
        rig.settle();
    }

    private static boolean isNextCommanded(ClusterRig rig) {
        return rig.drainCommands().stream()
                  .anyMatch(command -> command.node().equals(NEXT));
    }

    private static Option<RingFence> fenceOf(ClusterRig rig) {
        return rig.store.get(GLOBAL_RING_STATE)
                        .map(RingStateValue.class::cast)
                        .flatMap(RingStateValue::fence);
    }
}
