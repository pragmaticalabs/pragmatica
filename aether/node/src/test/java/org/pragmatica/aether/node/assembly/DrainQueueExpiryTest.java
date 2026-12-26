// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.node.assembly;

import java.util.List;
import java.util.concurrent.TimeUnit;

import org.pragmatica.aether.deployment.membership.fsm.MembershipFsm;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.lang.io.TimeSpan;
import org.pragmatica.statemachine.FsmObserver;
import org.pragmatica.swim.SwimObservation;

import org.junit.jupiter.api.Test;

import static org.pragmatica.aether.node.assembly.LedgerIssuerHarness.A;
import static org.pragmatica.aether.node.assembly.LedgerIssuerHarness.B;
import static org.pragmatica.aether.node.assembly.LedgerIssuerHarness.BOUND;
import static org.pragmatica.aether.node.assembly.LedgerIssuerHarness.queueTargets;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;


/// Two queued drains do not overlap (#4457): while the acknowledged head of the queue may still answer and push, which is until its drain grace
/// has passed, the leader does not command the next one. The leader commands the next entry when the head's DEAD edge ends the head's entry,
/// so the DEPARTING expiry of the head bounds it. The membership state machine, the ledger writer, the drain registry and the functions that
/// connect them (acknowledgement, SWIM edges, DEAD edge) are the production ones.
class DrainQueueExpiryTest {
    private static final long TOKEN = 7L;
    /// Cannot fire during a test.
    private static final TimeSpan NEVER = TimeSpan.timeSpan(10).minutes();
    private static final TimeSpan DEPARTURE_TIMEOUT = TimeSpan.timeSpan(200).millis();

    private record Queue(LedgerIssuerHarness h, MembershipFsm fsm) {}

    @Test
    void acknowledgedHead_pastTheDepartureTimeout_keepsTheNextDrainQueued_untilDeathEvidence() {
        var q = acknowledgedHeadThenQueuedB(NEVER);

        await().pollDelay(DEPARTURE_TIMEOUT.millis() * 4,
                          TimeUnit.MILLISECONDS)
             .atMost(BOUND.millis(),
                     TimeUnit.MILLISECONDS)
             .until(() -> true);
        assertThat(q.h().registry.drainTargets()).as("A may still push: B is not commanded").containsExactly(A);
        MembershipAssembly.routeSwimEdgeToMembershipFsm(new SwimObservation.FaultyObserved(A, 1L), q.fsm());
        MembershipAssembly.routeSwimEdgeToMembershipFsm(new SwimObservation.DepartedObserved(A, 1L), q.fsm());
        assertThat(q.fsm().memberStates()).as("death evidence ends the drain at once").containsEntry(A, "Dead");
        awaitOnlyBCommanded(q);
    }

    @Test
    void acknowledgedHead_silentPastItsGrace_letsTheNextDrainBeCommanded_notBefore() {
        var drainGrace = TimeSpan.timeSpan(600).millis();
        var queuedAt = System.nanoTime();
        var q = acknowledgedHeadThenQueuedB(drainGrace);

        awaitOnlyBCommanded(q);
        assertThat(System.nanoTime() - queuedAt).as("nanoseconds until B was commanded")
                  .isGreaterThanOrEqualTo(drainGrace.plus(DEPARTURE_TIMEOUT).nanos());
    }

    private static void awaitOnlyBCommanded(Queue q) {
        await().atMost(BOUND.millis(),
                       TimeUnit.MILLISECONDS)
             .untilAsserted(() -> assertThat(q.h().registry.drainTargets()).containsExactly(B));
    }

    private static Queue acknowledgedHeadThenQueuedB(TimeSpan drainGrace) {
        var fsm = MembershipFsm.membershipFsm(FsmObserver.noop(),
                                              System::currentTimeMillis,
                                              Long.MAX_VALUE,
                                              NEVER,
                                              DEPARTURE_TIMEOUT,
                                              drainGrace,
                                              NEVER);
        var h = new LedgerIssuerHarness(fsm);

        fsm.onTransition(edge -> DrainAssembly.clearOperatorDrainOnDeath(h.writer(), edge));
        List.of(A, B).forEach(node -> joinedCore(h, node));
        assertThat(h.operatorAccept(A).await(BOUND).isSuccess()).as("instrument: A's ACCEPT committed").isTrue();
        assertThat(h.operatorAccept(B).await(BOUND).isSuccess()).as("instrument: B's ACCEPT committed").isTrue();
        assertThat(queueTargets(h.ledger())).as("instrument: [head A, queued B]").isEqualTo(List.of(A, B));
        fsm.onDrainRequested(A);
        DrainAssembly.drainReportListener(fsm,
                                          _ -> {},
                                          _ -> {}).accept(A);

        return new Queue(h, fsm);
    }

    private static void joinedCore(LedgerIssuerHarness h, NodeId node) {
        h.admitted(node, TOKEN);
        h.labelled(node, "core");
    }
}
