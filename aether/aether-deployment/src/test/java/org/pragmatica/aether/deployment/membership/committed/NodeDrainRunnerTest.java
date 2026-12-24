// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.membership.committed;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicLong;

import org.pragmatica.aether.deployment.membership.committed.NodeDrainGate.DrainInput;
import org.pragmatica.aether.deployment.membership.committed.NodeDrainRunner.LocalView;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.dht.DeparturePushReport;
import org.pragmatica.dht.DepartureWindow;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.io.TimeSpan;
import org.pragmatica.lang.utils.Causes;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.pragmatica.lang.Option.some;
import static org.pragmatica.lang.Unit.unit;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;


/// The node half of the drain (lane L6b) against its failing inputs: a stale `DrainCommand` (older record epoch, older
/// boot) starts no push; a command ahead of the applied GLOBAL epoch starts none until the view reaches it (M-1,
/// C-L5B-3.am2); the push stops at the local lease expiry (AtMostOnePusherPerRing, node half); a push that left anything
/// owed reports `AT_RISK`, never `SAFE_HALT` (NoLastCopyLoss).
class NodeDrainRunnerTest {
    private static final NodeId N = node("n");
    private static final NodeId M = node("m");
    private static final NodeId P = node("p");
    private static final RingId RING = RingId.ringId(1);
    private static final long BOOT = 0xB1L;
    private static final long EP = 4;
    private static final long SEQ = 3;
    private static final long RING_EP = 5;
    private static final TimeSpan LEASE = TimeSpan.timeSpan(30).seconds();
    // The push resolves on the promise's executor: an absence is asserted over this window.
    private static final Duration SETTLE = Duration.ofMillis(300);

    private final AtomicLong appliedGlobalEpoch = new AtomicLong(RING_EP);
    private final List<DepartureWindow> windows = new ArrayList<>();
    private final List<Promise<DeparturePushReport>> pushes = new ArrayList<>();
    private final List<Runnable> leases = new ArrayList<>();
    private final List<Input> toLeader = new CopyOnWriteArrayList<>();
    private NodeDrainRunner runner;

    @BeforeEach
    void draining() {
        runner = NodeDrainRunner.nodeDrainRunner(N,
                                                 RING,
                                                 BOOT,
                                                 appliedGlobalEpoch::get,
                                                 this::push,
                                                 toLeader::add,
                                                 this::lease,
                                                 LEASE,
                                                 () -> 1_000L);
        runner.onLocalView(LocalView.localView(EP, some(NodePhase.DRAINING), SEQ, Set.of(N, M, P), true));
    }

    // --- the start guard, through the wiring -------------------------------------------------------------------------
    @Test
    void onCommand_currentCommandAtAppliedGlobalEpoch_startsOnePushAndArmsTheLease() {
        runner.onCommand(command(BOOT, EP, RING_EP));
        assertThat(windows).hasSize(1);
        assertThat(leases).hasSize(1);
        assertThat(windows.getFirst().halted().getAsBoolean()).as("the push runs while the gate pushes this drain")
                  .isFalse();
        assertThat(toLeader).isEmpty();
    }

    /// Failing input of `cmd.ep = procAppliedEp[n]`: a command for the record epoch before the applied one starts no push.
    @Test
    void onCommand_commandForOlderRecordEpoch_startsNoPush() {
        runner.onCommand(command(BOOT, EP - 1, RING_EP));
        assertThat(windows).as("a command for an older record epoch never starts a push").isEmpty();
        assertThat(leases).isEmpty();
        assertThat(runner.state().pushing()).isFalse();
    }

    /// Failing input of `cmd.boot = procBoot[n]`: a command from an older boot is dropped and starts no push.
    @Test
    void onCommand_commandFromOlderBoot_startsNoPush() {
        runner.onCommand(command(BOOT - 1, EP, RING_EP));
        assertThat(windows).as("a command naming an older life of this node never starts a push").isEmpty();
        assertThat(leases).isEmpty();
        assertThat(runner.state().waiting()).as("the stale command is consumed").isEmpty();
    }

    /// Failing input of M-1 (`NoViewWait`): a command issued under a GLOBAL epoch this node has not applied yet holds the
    /// push until the applied view reaches it.
    @Test
    void onCommand_ringEpochAboveAppliedGlobalEpoch_holdsThePushUntilTheViewReachesIt() {
        appliedGlobalEpoch.set(RING_EP - 1);
        runner.onCommand(command(BOOT, EP, RING_EP));
        assertThat(windows).as("no push before the applied GLOBAL view reaches cmd.ringEpoch").isEmpty();
        runner.onGlobalViewApplied();
        assertThat(windows).as("still below cmd.ringEpoch").isEmpty();
        appliedGlobalEpoch.set(RING_EP);
        runner.onGlobalViewApplied();
        assertThat(windows).as("the view reached cmd.ringEpoch: the waiting command starts its push").hasSize(1);
    }

    // --- the local push lease ----------------------------------------------------------------------------------------
    /// AtMostOnePusherPerRing, node half. Failing input: the push keeps running past the lease.
    @Test
    void leaseExpiry_whilePushing_haltsThePushAndTellsTheLeaderTheWindowElapsed() {
        runner.onCommand(command(BOOT, EP, RING_EP));
        leases.getFirst().run();
        assertThat(windows.getFirst().halted().getAsBoolean()).as("the push stops at the local lease expiry").isTrue();
        assertThat(runner.state().pushing()).isFalse();
        assertThat(runner.state().expiredSeq()).as("the drain is fenced: its command can never start again")
                  .isEqualTo(SEQ);
        assertThat(toLeader).containsExactly(Input.LeaseWindowElapsed.leaseWindowElapsed(RING, N, BOOT, SEQ));
        pushes.getFirst().succeed(DeparturePushReport.COMPLETE);
        await().during(SETTLE)
               .atMost(SETTLE.multipliedBy(4))
               .untilAsserted(() -> assertThat(toLeader).as("a push the lease ended reports nothing")
                                                        .containsExactly(Input.LeaseWindowElapsed.leaseWindowElapsed(RING, N, BOOT, SEQ)));
    }

    @Test
    void leaseExpiry_afterTheReport_sendsNothing() {
        runner.onCommand(command(BOOT, EP, RING_EP));
        pushes.getFirst().succeed(DeparturePushReport.COMPLETE);
        await().untilAsserted(() -> assertThat(toLeader).containsExactly(report(DrainOutcome.SAFE_HALT)));
        leases.getFirst().run();
        assertThat(toLeader).as("the lease of a reported drain sends nothing")
                  .containsExactly(report(DrainOutcome.SAFE_HALT));
    }

    // --- the report ----------------------------------------------------------------------------------------------------
    /// NoLastCopyLoss, node half. Failing input: a push that left keys owed (a receiver's PushAck missing).
    @Test
    void pushResolved_withKeysStillOwed_reportsAtRiskNeverSafeHalt() {
        runner.onCommand(command(BOOT, EP, RING_EP));
        pushes.getFirst().succeed(DeparturePushReport.departurePushReport(0, 1));
        await().untilAsserted(() -> assertThat(toLeader).containsExactly(report(DrainOutcome.AT_RISK)));
        assertThat(windows.getFirst().halted().getAsBoolean()).isTrue();
    }

    @Test
    void pushResolved_inventoryNotEnumerated_reportsAtRisk() {
        runner.onCommand(command(BOOT, EP, RING_EP));
        pushes.getFirst().succeed(DeparturePushReport.NOT_ENUMERATED);
        await().untilAsserted(() -> assertThat(toLeader).containsExactly(report(DrainOutcome.AT_RISK)));
    }

    @Test
    void pushFailed_reportsAtRisk() {
        runner.onCommand(command(BOOT, EP, RING_EP));
        pushes.getFirst().fail(Causes.cause("push failed"));
        await().untilAsserted(() -> assertThat(toLeader).containsExactly(report(DrainOutcome.AT_RISK)));
    }

    @Test
    void pushResolved_withNothingOwed_reportsSafeHalt() {
        runner.onCommand(command(BOOT, EP, RING_EP));
        pushes.getFirst().succeed(DeparturePushReport.COMPLETE);
        await().untilAsserted(() -> assertThat(toLeader).containsExactly(report(DrainOutcome.SAFE_HALT)));
        assertThat(runner.state().pushing()).isFalse();
    }

    @Test
    void onCommand_withoutCopy_reportsSafeHaltWithoutAPush() {
        runner.onLocalView(LocalView.localView(EP, some(NodePhase.DRAINING), SEQ, Set.of(N, M, P), false));
        runner.onCommand(command(BOOT, EP, RING_EP));
        assertThat(windows).isEmpty();
        assertThat(toLeader).containsExactly(report(DrainOutcome.SAFE_HALT));
    }

    private Promise<DeparturePushReport> push(DepartureWindow window) {
        var pending = Promise.<DeparturePushReport> promise();

        windows.add(window);
        pushes.add(pending);

        return pending;
    }

    private Unit lease(TimeSpan delay, Runnable expiry) {
        assertThat(delay).isEqualTo(LEASE);
        leases.add(expiry);

        return unit();
    }

    private static DrainInput.DrainCommand command(long boot, long ep, long ringEp) {
        return DrainInput.DrainCommand.drainCommand(N, boot, ep, SEQ, ringEp);
    }

    private static Input report(DrainOutcome outcome) {
        return Input.DrainReport.drainReport(N, BOOT, EP, SEQ, outcome);
    }

    private static NodeId node(String id) {
        return NodeId.nodeId(id).unwrap();
    }
}
