// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.node.assembly;

import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import org.pragmatica.aether.deployment.membership.fsm.MembershipFsm;
import org.pragmatica.aether.metrics.DrainCommandRegistry;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.io.TimeSpan;
import org.pragmatica.statemachine.FsmObserver;
import org.pragmatica.swim.SwimObservation;

import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Test;

import static org.pragmatica.aether.node.assembly.LedgerIssuerHarness.A;
import static org.pragmatica.aether.node.assembly.LedgerIssuerHarness.B;
import static org.pragmatica.aether.node.assembly.LedgerIssuerHarness.BOUND;
import static org.pragmatica.aether.node.assembly.LedgerIssuerHarness.C;
import static org.pragmatica.aether.node.assembly.LedgerIssuerHarness.LEADER;
import static org.pragmatica.aether.node.assembly.LedgerIssuerHarness.queueTargets;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;


/// The commanded head of the drain queue whose membership holds it as MEMBER, so no DEPARTING timer bounds its drain (#4457): the head a new
/// leader inherits, and a queued entry whose request was withdrawn before it became the head. Each test asks whether the next entry can be
/// commanded while the acknowledged head may still answer and push.
class DrainQueueUntimedHeadTest {
    private static final long TOKEN = 7L;
    /// Not a voter, so the quorum budget of this three-core fixture admits its drain beside A's.
    private static final NodeId W = NodeId.nodeId("worker-1").unwrap();
    /// Cannot fire during a test.
    private static final TimeSpan NEVER = TimeSpan.timeSpan(10).minutes();
    private static final TimeSpan DEPARTURE_TIMEOUT = TimeSpan.timeSpan(100).millis();
    private static final TimeSpan DRAIN_GRACE = TimeSpan.timeSpan(200).millis();

    private final LedgerIssuerHarness h = new LedgerIssuerHarness(MembershipFsm.membershipFsm(FsmObserver.noop(),
                                                                                              System::currentTimeMillis,
                                                                                              Long.MAX_VALUE,
                                                                                              NEVER,
                                                                                              DEPARTURE_TIMEOUT,
                                                                                              DRAIN_GRACE,
                                                                                              NEVER));

    /// The new leader's state machine never saw the request. No timer ends the head, so the next entry waits for death evidence, without a bound.
    @Test
    void newLeader_acknowledgedHead_keepsTheNextDrainQueued_untilDeathEvidence() {
        var registry = DrainCommandRegistry.drainCommandRegistry();

        registry.bindSubject(DrainAssembly.drainSubject(h.fsm));
        var writer = DrainLedgerWriter.drainLedgerWriter(h::ledger,
                                                         () -> Option.some(LEADER),
                                                         h.applier(),
                                                         h.tokens,
                                                         registry,
                                                         h.membership());

        List.of(A, B).forEach(this::joinedCore);
        accepted(A);
        accepted(B);
        h.fsm.onTransition(edge -> DrainAssembly.clearOperatorDrainOnDeath(writer, edge));
        writer.rederiveGone(writer.beginTenure(), Map::of);
        assertThat(registry.drainTargets()).as("instrument: the new leader commands the inherited head")
                  .containsExactly(A);
        acknowledged(A);
        pastEveryTimer();
        assertThat(h.fsm.memberStates()).as("no DEPARTING timer on the new leader").containsEntry(A, "Member");
        assertThat(registry.drainTargets()).as("A may still push: B is not commanded").containsExactly(A);
        dead(A);
        await().atMost(BOUND.millis(),
                       TimeUnit.MILLISECONDS)
             .untilAsserted(() -> assertThat(registry.drainTargets()).containsExactly(B));
    }

    /// B is an operator's: nothing but its death ends its entry.
    @Test
    void withdrawnThenCommandedHead_keepsTheNextDrainQueued_untilDeathEvidence() {
        List.of(A, B, C).forEach(this::joinedCore);
        accepted(A);
        accepted(B);
        accepted(C);
        withdrawnThenCommandedAndAcknowledged(B);
        pastEveryTimer();
        assertThat(h.fsm.memberStates()).as("no DEPARTING timer on B").containsEntry(B, "Member");
        assertThat(h.registry.drainTargets()).as("B may still push: C is not commanded").containsExactly(B);
        dead(B);
        awaitOnlyCommanded(C);
    }

    /// Tripwire, asserts today's behaviour. W is the topology manager's: its grace timer (`provisioningTimeout`) counts from the request, not from
    /// the command, and its expiry clears the entry, so C is commanded while W may still be inside its drain grace. When this goes red, enable
    /// [#managersHead_clearedAtItsRequestGrace_keepsTheNextDrainQueued] and delete it. Both call the clear directly: a fix
    /// that moves the timer instead leaves this green and has to replace both.
    @Test
    void managersHead_clearedAtItsRequestGrace_commandsTheNextDrain_today() {
        managersHeadCommandedAndAcknowledgedThenCleared();
        awaitOnlyCommanded(C);
        assertThat(h.fsm.memberStates()).as("no death evidence for W").containsEntry(W, "Member");
    }

    @Test
    @Disabled("#4457: the manager's grace timer counts from the drain request, so it can end the entry of a node still inside its drain grace")
    void managersHead_clearedAtItsRequestGrace_keepsTheNextDrainQueued() {
        managersHeadCommandedAndAcknowledgedThenCleared();
        pastEveryTimer();
        assertThat(h.registry.drainTargets()).as("W may still push: C is not commanded").doesNotContain(C);
    }

    /// The clear is the call the manager's grace timer makes (`ClusterTopologyManager`'s `drainCommandClear`, wired to [TopologyDrains#clear]).
    private void managersHeadCommandedAndAcknowledgedThenCleared() {
        List.of(A, C).forEach(this::joinedCore);
        joined(W, "worker");
        var drains = h.topologyDrains();

        accepted(A);
        assertThat(drains.request(W,
                                  LedgerIssuerHarness.freshAttempt()).await(BOUND).isSuccess()).as("instrument: the manager's ACCEPT committed")
                  .isTrue();
        accepted(C);
        withdrawnThenCommandedAndAcknowledged(W);
        drains.clear(W);
    }

    /// The queue is [A, queued, C]. The request of `queued` reaches membership at its ACCEPT, as in production, and is withdrawn while A is the
    /// head; then A dies, `queued` becomes the head and acknowledges.
    private void withdrawnThenCommandedAndAcknowledged(NodeId queued) {
        assertThat(queueTargets(h.ledger())).as("instrument: the queue").isEqualTo(List.of(A, queued, C));
        h.fsm.onTransition(edge -> DrainAssembly.clearOperatorDrainOnDeath(h.writer(), edge));
        h.fsm.onDrainRequested(queued);
        assertThat(h.fsm.memberStates()).as("instrument: the queued drain requested").containsEntry(queued, "Departing");
        await().atMost(BOUND.millis(),
                       TimeUnit.MILLISECONDS)
             .untilAsserted(() -> assertThat(h.fsm.memberStates()).as("instrument: the queued drain withdrawn")
                                            .containsEntry(queued, "Member"));
        assertThat(h.registry.drainTargets()).as("instrument: A is still the head").containsExactly(A);
        dead(A);
        awaitOnlyCommanded(queued);
        acknowledged(queued);
    }

    private void acknowledged(NodeId node) {
        DrainAssembly.drainReportListener(h.fsm,
                                          _ -> {}).accept(node);
    }

    /// SWIM's death pair, through the production route.
    private void dead(NodeId node) {
        MembershipAssembly.routeSwimEdgeToMembershipFsm(new SwimObservation.FaultyObserved(node, 1L), h.fsm);
        MembershipAssembly.routeSwimEdgeToMembershipFsm(new SwimObservation.DepartedObserved(node, 1L), h.fsm);
        assertThat(h.fsm.memberStates()).as("instrument: death evidence").containsEntry(node, "Dead");
    }

    private void awaitOnlyCommanded(NodeId node) {
        await().atMost(BOUND.millis(),
                       TimeUnit.MILLISECONDS)
             .untilAsserted(() -> assertThat(h.registry.drainTargets()).containsExactly(node));
    }

    private static void pastEveryTimer() {
        await().pollDelay(DRAIN_GRACE.plus(DEPARTURE_TIMEOUT).millis() * 4,
                          TimeUnit.MILLISECONDS)
             .atMost(BOUND.millis(),
                     TimeUnit.MILLISECONDS)
             .until(() -> true);
    }

    private void accepted(NodeId node) {
        assertThat(h.operatorAccept(node).await(BOUND).isSuccess()).as("instrument: ACCEPT of %s", node).isTrue();
    }

    private void joinedCore(NodeId node) {
        joined(node, "core");
    }

    private void joined(NodeId node, String role) {
        h.admitted(node, TOKEN);
        h.labelled(node, role);
    }
}
