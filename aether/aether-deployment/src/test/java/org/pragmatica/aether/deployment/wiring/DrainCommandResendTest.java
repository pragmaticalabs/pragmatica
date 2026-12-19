// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.wiring;

import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import org.pragmatica.aether.deployment.cluster.fsm2.ClusterEffect;
import org.pragmatica.aether.deployment.cluster.fsm2.Timing;
import org.pragmatica.aether.deployment.membership.committed.DrainCommandMessage;
import org.pragmatica.aether.deployment.membership.committed.DrainOutcome;
import org.pragmatica.aether.deployment.membership.committed.Input;
import org.pragmatica.aether.deployment.membership.committed.NodeDrainRunner;
import org.pragmatica.aether.deployment.membership.committed.NodeDrainRunner.LocalView;
import org.pragmatica.aether.deployment.membership.committed.RingId;
import org.pragmatica.aether.slice.kvstore.AetherValue.NodeRecordValue;
import org.pragmatica.aether.slice.kvstore.BootToken;
import org.pragmatica.aether.slice.kvstore.DrainCause;
import org.pragmatica.aether.slice.kvstore.DrainSpec;
import org.pragmatica.aether.slice.kvstore.NodePhase;
import org.pragmatica.aether.slice.kvstore.NodeRecordRole;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.dht.DeparturePushReport;
import org.pragmatica.dht.DepartureWindow;
import org.pragmatica.dht.api.RingId.Global;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.io.TimeSpan;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.pragmatica.aether.deployment.membership.committed.NodePhase.DRAINING;
import static org.pragmatica.aether.deployment.wiring.MembershipSliceRebuildTest.commit;
import static org.pragmatica.lang.Option.none;
import static org.pragmatica.lang.Option.some;
import static org.pragmatica.lang.Unit.unit;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;


/// Lane L6b, ruling C-L6B-1: the leader's DrainCommand is re-derived from the COMMITTED records and sent after the row settles,
/// at leader activation and on every tick (the retry interval); the node's gate dedups a repeat. The three must-fails of the
/// ruling, end to end from a committed `DRAINING` record through the production FSM assembly, the [DrainCommandSender] and a
/// lossy test transport to the node's [NodeDrainRunner]:
/// 1. a dropped first send is delivered by a re-send, and the drain ends `SAFE_HALT` before the drain timeout;
/// 2. a leader crash between commit and send: the new leader's activation sends it;
/// 3. a duplicate starts one push.
class DrainCommandResendTest {
    private static final NodeId N = NodeId.nodeId("member-1").unwrap();
    private static final NodeId M = NodeId.nodeId("member-2").unwrap();
    private static final long BOOT = 11L;
    private static final long EP = 3L;
    private static final long SEQ = 1L;
    private static final long GLOBAL_EPOCH = 2L;
    private static final RingId GLOBAL_RING = RingId.ringId(1);
    private static final TimeSpan LEASE = TimeSpan.timeSpan(30).seconds();

    private final AtomicInteger dropsLeft = new AtomicInteger();
    /// The GLOBAL ring epoch each side has applied: the node's view of it, and the leader's, which the sender reads at issue.
    private final AtomicLong nodeEpoch = new AtomicLong(GLOBAL_EPOCH);
    private final AtomicLong leaderEpoch = new AtomicLong(GLOBAL_EPOCH);
    private final List<DrainCommandMessage> delivered = new CopyOnWriteArrayList<>();
    private final List<Promise<DeparturePushReport>> pushes = new CopyOnWriteArrayList<>();
    private final List<Input> toLeader = new CopyOnWriteArrayList<>();
    private NodeDrainRunner node;
    private DrainCommandSender sender;

    @BeforeEach
    void drainingNode() {
        node = NodeDrainRunner.nodeDrainRunner(N,
                                               GLOBAL_RING,
                                               BOOT,
                                               nodeEpoch::get,
                                               this::push,
                                               toLeader::add,
                                               (_, _) -> unit(),
                                               LEASE,
                                               () -> 1_000L);
        node.onLocalView(LocalView.localView(EP, some(DRAINING), SEQ, Set.of(N, M), true));
        sender = DrainCommandSender.drainCommandSender(WiringFixtures.SELF, leaderEpoch::get, this::transport);
    }

    /// Must-fail 1. Failing input: no re-send on the retry interval, so the dropped command never reaches the node.
    @Test
    void droppedFirstSend_isDeliveredByTheReSend_andTheDrainEndsSafeHaltBeforeTheTimeout() {
        dropsLeft.set(1);
        try (var rig = new ClusterRig()) {
            rig.onDrainCommand(sender::send);
            rig.activate();
            commit(rig, N, none(), some(draining()));
            rig.awaitThat(() -> rig.drainCommands()
                                   .size() == 1);
            assertThat(delivered).as("the first send was dropped").isEmpty();
            assertThat(pushes).isEmpty();
            rig.clock.advance(Timing.DEFAULT.tick());
            await().untilAsserted(() -> assertThat(delivered).hasSize(1));
            pushes.getFirst().succeed(DeparturePushReport.COMPLETE);
            await().untilAsserted(() -> assertThat(toLeader).containsExactly(Input.DrainReport.drainReport(N,
                                                                                                           BOOT,
                                                                                                           EP,
                                                                                                           SEQ,
                                                                                                           DrainOutcome.SAFE_HALT)));
            assertThat(rig.clock.nowMs).as("SAFE_HALT within one retry interval, well before the drain timeout")
                      .isLessThan(Timing.DEFAULT.drainTimeout());
            assertThat(delivered.getFirst().command().ringEp()).as("the GLOBAL epoch the leader applied, as a literal (not derived by `issued`)")
                      .isEqualTo(2L);
            assertThat(delivered.getFirst().command()).as("the command carries the record's life, epoch and drain, at the GLOBAL epoch read at issue")
                      .isEqualTo(DrainCommandSender.issued(ClusterEffect.SendDrainCommand.sendDrainCommand(N, BOOT, EP, SEQ),
                                                           leaderEpoch::get));
        }
    }

    /// Must-fail 2. The old leader committed the `DRAINING` record and crashed before it sent: the snapshot the next leader
    /// activates on holds the record, and nothing else will send it until a tick. Failing input: no send at activation.
    @Test
    void leaderCrashBetweenCommitAndSend_theNewLeadersActivationSendsIt() {
        try (var rig = new ClusterRig()) {
            rig.onDrainCommand(sender::send);
            commit(rig, N, none(), some(draining()));
            rig.activate();
            await().untilAsserted(() -> assertThat(delivered).hasSize(1));
            assertThat(rig.clock.nowMs).as("sent by the activation itself, not by a later tick").isZero();
            assertThat(pushes).hasSize(1);
        }
    }

    /// Must-fail 3. Failing input: the node starts a push per delivered command (no `(ep, bootToken, drainSeq)` dedup).
    @Test
    void duplicateCommands_whilePushingAndAfterTheReport_startOnePush() {
        try (var rig = new ClusterRig()) {
            rig.onDrainCommand(sender::send);
            rig.activate();
            commit(rig, N, none(), some(draining()));
            await().untilAsserted(() -> assertThat(delivered).hasSize(1));
            rig.clock.advance(Timing.DEFAULT.tick());
            await().untilAsserted(() -> assertThat(delivered).hasSize(2));
            assertThat(pushes).as("a duplicate while the push runs starts nothing").hasSize(1);
            pushes.getFirst().succeed(DeparturePushReport.COMPLETE);
            await().untilAsserted(() -> assertThat(toLeader).hasSize(1));
            rig.clock.advance(Timing.DEFAULT.tick());
            await().untilAsserted(() -> assertThat(delivered).hasSize(3));
            assertThat(pushes).as("a duplicate after the report starts nothing: the report fenced its drainSeq")
                      .hasSize(1);
            assertThat(toLeader).hasSize(1);
        }
    }

    /// Must-fail 4 (C-L5B-3 am.2, the leader-side read). The command carries the GLOBAL epoch the LEADER has applied, read at
    /// issue. Failing input: the sender stamps another epoch (0), so a command ahead of the node's applied view starts its
    /// push at once instead of waiting for the view, and the delivered epoch is not the leader's.
    @Test
    void deliveredCommand_carriesTheLeadersAppliedGlobalEpoch_andTheNodeHoldsUntilItsViewReachesIt() {
        leaderEpoch.set(GLOBAL_EPOCH + 1);
        try (var rig = new ClusterRig()) {
            rig.onDrainCommand(sender::send);
            rig.activate();
            commit(rig, N, none(), some(draining()));
            await().untilAsserted(() -> assertThat(delivered).hasSize(1));
            assertThat(delivered.getFirst().command().ringEp()).as("the leader's applied GLOBAL epoch, as a literal")
                      .isEqualTo(3L);
            assertThat(pushes).as("the node has applied GLOBAL epoch 2: a command at 3 waits for its view").isEmpty();
            nodeEpoch.set(GLOBAL_EPOCH + 1);
            node.onGlobalViewApplied();
            assertThat(pushes).as("the node's applied view reached the command's epoch").hasSize(1);
        }
    }

    private Unit transport(DrainCommandMessage message) {
        return dropsLeft.getAndUpdate(left -> Math.max(0, left - 1)) > 0
               ? unit()
               : delivered(message);
    }

    /// Recorded after the node took the command, so a delivered count implies the node already decided on it.
    private Unit delivered(DrainCommandMessage message) {
        node.onCommand(message.command());
        delivered.add(message);

        return unit();
    }

    private Promise<DeparturePushReport> push(DepartureWindow window) {
        var push = Promise.<DeparturePushReport> promise();

        pushes.add(push);

        return push;
    }

    /// `N`'s committed record as the leader writes it on a commanded drain: `DRAINING` in the GLOBAL ring at `SEQ`.
    private static NodeRecordValue draining() {
        return NodeRecordValue.nodeRecordValue(EP,
                                               NodePhase.DRAINING,
                                               NodeRecordRole.CORE,
                                               none(),
                                               none(),
                                               none(),
                                               some(BootToken.bootToken(BOOT)),
                                               some(DrainSpec.drainSpec(Global.global(),
                                                                        SEQ,
                                                                        ClusterRig.START_WALL + Timing.DEFAULT.drainTimeout(),
                                                                        DrainCause.COMMANDED)),
                                               none(),
                                               none(),
                                               ClusterRig.START_WALL,
                                               0,
                                               none());
    }
}
