// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.node.assembly;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.Predicate;

import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.pragmatica.aether.deployment.cluster.DrainReason;
import org.pragmatica.aether.deployment.membership.ntt.DepartureOutcome;
import org.pragmatica.aether.invoke.InvocationHandler;
import org.pragmatica.aether.metrics.ClusterSyncCollector;
import org.pragmatica.aether.metrics.NodeReportedState;
import org.pragmatica.aether.metrics.NodeReportedStateHolder;
import org.pragmatica.aether.node.AetherNodeConfig;
import org.pragmatica.aether.slice.kvstore.AetherKey;
import org.pragmatica.aether.slice.kvstore.AetherValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.DrainLedger;
import org.pragmatica.aether.slice.kvstore.DrainLedgerTransitions;
import org.pragmatica.aether.slice.kvstore.DrainLedgerTransitions.Input;
import org.pragmatica.aether.slice.kvstore.DrainLedgerTransitions.Transition;
import org.pragmatica.cluster.node.rabia.RabiaNode;
import org.pragmatica.cluster.state.kvstore.KVCommand;
import org.pragmatica.cluster.state.kvstore.KVStore;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.drain.AcceptId;
import org.pragmatica.consensus.drain.DrainView;
import org.pragmatica.consensus.drain.OpenDrain;
import org.pragmatica.consensus.drain.Origin;
import org.pragmatica.consensus.net.ClusterNetwork;
import org.pragmatica.dht.DHTRebalancer;
import org.pragmatica.dht.DHTTopologyListener;
import org.pragmatica.dht.DeparturePushReport;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.utils.Causes;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;

/// #3980 D2 (C-P12B-RULING-A-ANSWER), lane A: an at-risk drain is recorded as COMPLETED. Proceeding with the drain stays right; losing the
/// at-risk fact is the defect. INVARIANT: the departure outcome and the ledger end record whether every page was acked, and an at-risk
/// end never reads as a clean COMPLETED to ANY consumer (here: `DrainView.plannedGone`).
///
/// Every scenario runs the production wiring `DrainAssembly.drainInfrastructure` through a real drain, reading the real
/// `DrainProcedure.departureOutcome()` and the real `NodeReportedStateHolder`.
///
/// SIMULATED, because no production code exists at rc6 [verified: grep `Input.Settled` over aether/*/src/main finds only
/// `DrainLedgerTransitions` itself]: the leader's E1 feed, "a pong reporting SETTLED submits `Input.Settled`". `leaderE1PlannedGone`
/// stands in for it; when the real feed lands, the consumer tests move onto it. `DrainView.plannedGone` also has no production caller at rc6.
///
/// Sites (producer): `DrainProcedure.startDeparturePush` (`result.or(COMPLETED)`, a failed push) and `DrainProcedure.kickoffFailed`
/// (a synchronous throw). Sites (carrier): `DrainProcedure.onPushSettled` hands the `pushSettledEmitter` a bare `Runnable`,
/// `NodeReportedStateHolder.onPushSettled()` takes no outcome, `Input.Settled` has no outcome field and `DrainLedgerTransitions.completed`
/// writes `EndCause.COMPLETED` for any settle. A push that ends with unacked sole-copy pages already yields AT_RISK at the producer
/// (`DhtDeparturePush.outcome`); the control below pins that, and the consumer test shows the fact is lost after it.
///
/// Each real assertion is `@Disabled` and has an ENABLED tripwire beside it asserting today's behaviour.
class DrainAtRiskEndRedTest {
    private static final NodeId SELF = new NodeId("node-1");
    private static final long TOKEN = 7L;
    private static final String FIX_PRODUCER = "the failed or thrown push is at risk: enable DrainAtRiskEndRedTest.*_outcomeIsAtRisk (and delete the tripwire beside it)";
    private static final String FIX_CONSUMER = "an at-risk end never reads as COMPLETED: enable DrainAtRiskEndRedTest.*_plannedGoneIsFalse (and delete the tripwire beside it)";

    private enum Push {
        FAILED,
        THROWN,
        UNACKED_SOLE_COPY
    }

    private record Settled(Option<DepartureOutcome> outcome, NodeReportedState reported) {}

    // ---- control: the producer path that already works
    @Test
    void control_unackedSoleCopyPush_outcomeIsAtRisk_andTheNodeReportsSettled() {
        var settled = drain(Push.UNACKED_SOLE_COPY);

        assertThat(settled.outcome()).as("control: a push ending with unacked sole-copy pages is already AT_RISK at the producer")
                                     .isEqualTo(Option.some(DepartureOutcome.COMPLETED_WITH_DATA_AT_RISK));
        assertThat(settled.reported()).as("control: the node still reports plain SETTLED, the only thing a leader reads").isEqualTo(NodeReportedState.SETTLED);
    }

    // ---- site 1: a failed push
    @Test
    void failedPush_tripwire_outcomeReadsCompletedToday() {
        assertThat(drain(Push.FAILED).outcome()).as("TRIPWIRE: today a failed push reads COMPLETED. If this fails the defect changed: " + FIX_PRODUCER)
                                                .isEqualTo(Option.some(DepartureOutcome.COMPLETED));
    }

    @Test
    @Disabled("enable with #3980 fix")
    void failedPush_outcomeIsAtRisk() {
        assertThat(drain(Push.FAILED).outcome()).isEqualTo(Option.some(DepartureOutcome.COMPLETED_WITH_DATA_AT_RISK));
    }

    // ---- site 2: a synchronous throw
    @Test
    void thrownPush_tripwire_outcomeReadsCompletedToday() {
        assertThat(drain(Push.THROWN).outcome()).as("TRIPWIRE: today a thrown push reads COMPLETED. If this fails the defect changed: " + FIX_PRODUCER)
                                                .isEqualTo(Option.some(DepartureOutcome.COMPLETED));
    }

    @Test
    @Disabled("enable with #3980 fix")
    void thrownPush_outcomeIsAtRisk() {
        assertThat(drain(Push.THROWN).outcome()).isEqualTo(Option.some(DepartureOutcome.COMPLETED_WITH_DATA_AT_RISK));
    }

    // ---- consumer: plannedGone, for the three at-risk inputs
    @Test
    void unackedSoleCopyPush_tripwire_plannedGoneIsTrueToday() {
        assertThat(leaderE1PlannedGone(drain(Push.UNACKED_SOLE_COPY))).as("TRIPWIRE: today an at-risk end reads planned-gone. If this fails the defect changed: " + FIX_CONSUMER)
                                                                      .isTrue();
    }

    @Test
    @Disabled("enable with #3980 fix")
    void unackedSoleCopyPush_plannedGoneIsFalse() {
        assertThat(leaderE1PlannedGone(drain(Push.UNACKED_SOLE_COPY))).isFalse();
    }

    @Test
    void failedPush_tripwire_plannedGoneIsTrueToday() {
        assertThat(leaderE1PlannedGone(drain(Push.FAILED))).as("TRIPWIRE: today a failed push reads planned-gone. If this fails the defect changed: " + FIX_CONSUMER)
                                                           .isTrue();
    }

    @Test
    @Disabled("enable with #3980 fix")
    void failedPush_plannedGoneIsFalse() {
        assertThat(leaderE1PlannedGone(drain(Push.FAILED))).isFalse();
    }

    @Test
    void thrownPush_tripwire_plannedGoneIsTrueToday() {
        assertThat(leaderE1PlannedGone(drain(Push.THROWN))).as("TRIPWIRE: today a thrown push reads planned-gone. If this fails the defect changed: " + FIX_CONSUMER)
                                                           .isTrue();
    }

    @Test
    @Disabled("enable with #3980 fix")
    void thrownPush_plannedGoneIsFalse() {
        assertThat(leaderE1PlannedGone(drain(Push.THROWN))).isFalse();
    }

    // ---- harness
    /// Runs a real drain to push-settled, in production order: initiate, tracker quiesces, push runs, push settles, node reports.
    private static Settled drain(Push scenario) {
        var holder = NodeReportedStateHolder.nodeReportedStateHolder(() -> true);
        var rebalancer = Mockito.mock(DHTRebalancer.class);
        var exits = new AtomicInteger();

        switch (scenario) {
            case FAILED -> when(rebalancer.pushOnDeparture(any(), any(), any(), any()))
                                    .thenReturn(Promise.failure(Causes.cause("push failed")));
            case THROWN -> when(rebalancer.pushOnDeparture(any(), any(), any(), any()))
                                    .thenThrow(new IllegalStateException("push threw"));
            case UNACKED_SOLE_COPY -> when(rebalancer.pushOnDeparture(any(), any(), any(), any()))
                                              .thenReturn(Promise.success(DeparturePushReport.departurePushReport(2, 0)));
        }

        var infrastructure = DrainAssembly.drainInfrastructure(inputs(holder, rebalancer, exits));

        infrastructure.drainProcedure().initiate(DrainReason.OPERATOR_COMMAND);
        await().atMost(10, TimeUnit.SECONDS).until(() -> holder.current() == NodeReportedState.SETTLED);

        return new Settled(infrastructure.drainProcedure().departureOutcome(), holder.current());
    }

    /// SIMULATION of the leader's E1 feed (no production caller at rc6): a started entry for SELF, then `Input.Settled` iff the node reports
    /// SETTLED, then `DrainView.plannedGone`. A fix that stops an at-risk node reporting SETTLED, or that makes the feed carry the outcome,
    /// changes this harness, not the invariant.
    private static boolean leaderE1PlannedGone(Settled settled) {
        var started = OpenDrain.openDrain(SELF, AcceptId.acceptId(UUID.randomUUID()), TOKEN, Origin.OPERATOR, true, Option.none(), 0L);
        var ledger = DrainLedger.drainLedger(List.of(started), List.of());
        var after = settled.reported() == NodeReportedState.SETTLED
                    ? ((Transition.Next) DrainLedgerTransitions.apply(Option.some(ledger), Input.Settled.settled(SELF, TOKEN)).unwrap()).next()
                    : ledger;

        return DrainView.drainView(1L, after.queue(), after.ends()).plannedGone(SELF, TOKEN);
    }

    @SuppressWarnings("unchecked")
    private static DrainAssembly.InfrastructureInputs inputs(NodeReportedStateHolder holder, DHTRebalancer rebalancer, AtomicInteger exits) {
        var config = Mockito.mock(AetherNodeConfig.class);
        var clusterNode = (RabiaNode<KVCommand<AetherKey>>) Mockito.mock(RabiaNode.class);
        var kvStore = (KVStore<AetherKey, AetherValue>) Mockito.mock(KVStore.class);
        when(config.self()).thenReturn(SELF);
        when(clusterNode.network()).thenReturn(Mockito.mock(ClusterNetwork.class));

        return new DrainAssembly.InfrastructureInputs(config,
                                                      kvStore,
                                                      clusterNode,
                                                      Mockito.mock(InvocationHandler.class),
                                                      new AtomicReference<BooleanSupplier>(() -> true),
                                                      new AtomicReference<Predicate<NodeId>>(_ -> false),
                                                      Mockito.mock(ClusterSyncCollector.class),
                                                      rebalancer,
                                                      Mockito.mock(DHTTopologyListener.class),
                                                      holder,
                                                      Map.of(),
                                                      exits::incrementAndGet);
    }
}
