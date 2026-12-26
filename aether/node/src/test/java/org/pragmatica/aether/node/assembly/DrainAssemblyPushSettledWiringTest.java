// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.node.assembly;

import java.time.Duration;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.Predicate;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;
import org.pragmatica.aether.deployment.cluster.DrainReason;
import org.pragmatica.aether.invoke.InvocationHandler;
import org.pragmatica.aether.metrics.ClusterSyncCollector;
import org.pragmatica.aether.metrics.NodeReportedState;
import org.pragmatica.aether.metrics.NodeReportedStateHolder;
import org.pragmatica.aether.node.AetherNodeConfig;
import org.pragmatica.aether.slice.kvstore.AetherKey;
import org.pragmatica.aether.slice.kvstore.AetherValue;
import org.pragmatica.consensus.net.ClusterNetwork;
import org.pragmatica.cluster.node.WorkerNode;
import org.pragmatica.cluster.state.kvstore.KVCommand;
import org.pragmatica.cluster.state.kvstore.KVStore;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.dht.DHTRebalancer;
import org.pragmatica.dht.DHTTopologyListener;
import org.pragmatica.dht.DeparturePushReport;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.utils.Time;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;

/// #3413 P6 (G20): the node reports `SETTLED` exactly when `DrainProcedure`'s departure push settles. The test drives the
/// production wiring, `DrainAssembly.drainInfrastructure`, through a real drain and reads the real holder: a `DrainProcedure`
/// built with a `_ -> {}` push-settled emitter, or one not pointing at the holder, leaves the holder at DRAINING.
/// Mutation: pass `_ -> {}` instead of `_ -> nodeReportedStateHolder.onPushSettled()` at the hold-aware factory call in `DrainAssembly`.
class DrainAssemblyPushSettledWiringTest {
    private static final NodeId SELF = new NodeId("node-1");

    @Test
    void pushSettling_makesTheHolderReportSettled_andNotBefore() {
        var holder = NodeReportedStateHolder.nodeReportedStateHolder(() -> true);
        var push = Promise.<DeparturePushReport>promise();
        var exits = new AtomicInteger();
        var rebalancer = Mockito.mock(DHTRebalancer.class);
        var infrastructure = DrainAssembly.drainInfrastructure(inputs(holder, rebalancer, push, exits));

        infrastructure.drainProcedure().initiate(DrainReason.COMMANDED);
        Mockito.verify(rebalancer, Mockito.timeout(5000)).pushOnDeparture(any(), any(), any(), any());
        await().during(Duration.ofMillis(300)).atMost(5, TimeUnit.SECONDS).untilAsserted(() -> assertThat(holder.current()).isNotEqualTo(NodeReportedState.SETTLED));
        assertThat(exits.get()).isZero();

        push.succeed(DeparturePushReport.COMPLETE);

        await().atMost(5, TimeUnit.SECONDS).untilAsserted(() -> assertThat(holder.current()).isEqualTo(NodeReportedState.SETTLED));
        await().atMost(5, TimeUnit.SECONDS).untilAsserted(() -> assertThat(exits.get()).isEqualTo(1));
    }

    /// #4457: the production wiring gives the rebalancer its read deadline: the end of the grace window when the drain starts, and the
    /// present time once the push has settled.
    @Test
    void drain_closesTheStoreToReads_atTheGraceDeadline_andOnceThePushSettles() {
        var push = Promise.<DeparturePushReport>promise();
        var exits = new AtomicInteger();
        var rebalancer = Mockito.mock(DHTRebalancer.class);
        var deadlines = ArgumentCaptor.forClass(Long.class);
        var infrastructure = DrainAssembly.drainInfrastructure(inputs(NodeReportedStateHolder.nodeReportedStateHolder(() -> true), rebalancer, push, exits));

        infrastructure.drainProcedure().initiate(DrainReason.COMMANDED);
        Mockito.verify(rebalancer, Mockito.timeout(5000)).pushOnDeparture(any(), any(), any(), any());
        Mockito.verify(rebalancer, Mockito.times(1)).closeToReadsAt(deadlines.capture());
        assertThat(deadlines.getValue()).as("the grace deadline is ahead").isGreaterThan(Time.nanos());

        push.succeed(DeparturePushReport.COMPLETE);

        await().atMost(5, TimeUnit.SECONDS).untilAsserted(() -> assertThat(exits.get()).isEqualTo(1));
        Mockito.verify(rebalancer, Mockito.atLeast(2)).closeToReadsAt(deadlines.capture());
        assertThat(deadlines.getValue()).as("closed at once").isLessThanOrEqualTo(Time.nanos());
    }

    /// M-A: through the production wiring, a local halt reaches the exit and the `SETTLED` report without the DHT push ever starting:
    /// the rebalancer's `pushOnDeparture` is never called for QUORUM_LOSS, CORE_ABSENCE or DIRECTIVE_RETIRED. The COMMANDED test above is
    /// the positive control (the same wiring does push).
    @ParameterizedTest
    @EnumSource(value = DrainReason.class, names = {"QUORUM_LOSS", "CORE_ABSENCE", "DIRECTIVE_RETIRED"})
    void localHalt_exitsAndSettles_withoutStartingTheDhtPush(DrainReason reason) {
        var holder = NodeReportedStateHolder.nodeReportedStateHolder(() -> true);
        var exits = new AtomicInteger();
        var rebalancer = Mockito.mock(DHTRebalancer.class);
        var infrastructure = DrainAssembly.drainInfrastructure(inputs(holder, rebalancer, Promise.promise(), exits));

        infrastructure.drainProcedure().initiate(reason);

        await().atMost(5, TimeUnit.SECONDS).untilAsserted(() -> assertThat(exits.get()).isEqualTo(1));
        await().atMost(5, TimeUnit.SECONDS).untilAsserted(() -> assertThat(holder.current()).isEqualTo(NodeReportedState.SETTLED));
        Mockito.verify(rebalancer, Mockito.never()).pushOnDeparture(any(), any(), any(), any());
    }

    @SuppressWarnings("unchecked")
    private static DrainAssembly.InfrastructureInputs inputs(NodeReportedStateHolder holder,
                                                             DHTRebalancer rebalancer,
                                                             Promise<DeparturePushReport> push,
                                                             AtomicInteger exits) {
        var config = Mockito.mock(AetherNodeConfig.class);
        var clusterNode = (WorkerNode<KVCommand<AetherKey>>) Mockito.mock(WorkerNode.class);
        var kvStore = (KVStore<AetherKey, AetherValue>) Mockito.mock(KVStore.class);
        when(config.self()).thenReturn(SELF);
        when(clusterNode.network()).thenReturn(Mockito.mock(ClusterNetwork.class));
        when(rebalancer.pushOnDeparture(any(), any(), any(), any())).thenReturn(push);

        return new DrainAssembly.InfrastructureInputs(config,
                                                      kvStore,
                                                      clusterNode,
                                                      Mockito.mock(InvocationHandler.class),
                                                      new AtomicReference<BooleanSupplier>(() -> true),
                                                      new AtomicReference<Predicate<NodeId>>(_ -> false),
                                                      Set::of,
                                                      Mockito.mock(ClusterSyncCollector.class),
                                                      rebalancer,
                                                      Mockito.mock(DHTTopologyListener.class),
                                                      holder,
                                                      Map.of(),
                                                      exits::incrementAndGet);
    }
}
