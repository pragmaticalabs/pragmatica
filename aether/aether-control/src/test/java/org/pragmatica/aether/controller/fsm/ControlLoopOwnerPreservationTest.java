// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.controller.fsm;

import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.function.Consumer;


import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import org.pragmatica.aether.artifact.Artifact;
import org.pragmatica.aether.controller.ClusterController;
import org.pragmatica.aether.controller.ClusterController.BlueprintChange;
import org.pragmatica.aether.controller.ClusterController.ControlDecisions;
import org.pragmatica.aether.controller.ControlLoop;
import org.pragmatica.aether.controller.ControllerConfig;
import org.pragmatica.aether.controller.ScalingConfig;
import org.pragmatica.aether.controller.ScalingEvent;
import org.pragmatica.aether.controller.ScalingMetric;
import org.pragmatica.aether.slice.blueprint.BlueprintId;
import org.pragmatica.aether.slice.kvstore.AetherKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.SliceTargetKey;
import org.pragmatica.aether.slice.kvstore.AetherValue.SliceTargetValue;
import org.pragmatica.cluster.node.ClusterNode;
import org.pragmatica.cluster.state.kvstore.KVCommand;
import org.pragmatica.cluster.state.kvstore.KVStoreNotification.ValuePut;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.topology.TopologyManager;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.io.TimeSpan;

import static org.assertj.core.api.Assertions.assertThat;
import static org.pragmatica.lang.io.TimeSpan.timeSpan;

/// #698 — `SliceTargetValue.owningBlueprint` was erased every time the autoscaler rebuilt the value.
///
/// `ControlLoopContext.applyScaling` constructed a *fresh* `SliceTargetValue` and hardcoded
/// `Option.none()` for the owner while carrying every other field forward. The write itself looked
/// correct in isolation: the loss is only observable at the *consumer*, on a later leader restore,
/// where an absent owner silently takes the historical default of `schemaRequired = true`.
///
/// `ProducerPreservesOwner` drives the real feeder (`ControlLoop.onSliceTargetPut`) and the real
/// evaluation cycle, so the owner makes the full KV → in-memory model → KV round trip through
/// production code. Nothing here is hand-constructed except the initial `SliceTargetValue` that a
/// deploy would have written. The consumer half (the legacy cluster-deployment restore path) was
/// removed with the legacy deployment engine (#2768).
class ControlLoopOwnerPreservationTest {
    private static final NodeId SELF = NodeId.nodeId("leader").unwrap();
    private static final NodeId WORKER = NodeId.nodeId("worker-1").unwrap();
    private static final Artifact SLICE = Artifact.artifact("org.example:owned-slice:1.0.0").unwrap();
    private static final BlueprintId OWNER = BlueprintId.blueprintId("org.example:owning-app:1.0.0").unwrap();
    private static final int WINDOW = 3;

    private CapturingClusterNode cluster;
    private ControlLoop controlLoop;
    private ControlLoopContext ctx;

    @BeforeEach
    void setUp() {
        cluster = new CapturingClusterNode();
        controlLoop = buildControlLoop(scaleUpBy(2));
        ctx = ((ControlLoop.ControlLoopAdapter) controlLoop).ctx();
        ctx.setTopology(List.of(SELF,
                                WORKER,
                                NodeId.nodeId("n3").unwrap(),
                                NodeId.nodeId("n4").unwrap(),
                                NodeId.nodeId("n5").unwrap()));
    }

    /// Registers the slice the way production does — through the real `ControlLoop` feeder, from a
    /// `SliceTargetValue` carrying an owner, exactly as a blueprint deploy writes it. The feeder is
    /// the only writer of the context's blueprint map, so this is the sole route by which the
    /// autoscaler can learn an owner at all.
    private void registerOwnedSliceViaRealFeeder(Option<BlueprintId> owner) {
        var key = SliceTargetKey.sliceTargetKey(SLICE.base());
        var deployed = SliceTargetValue.sliceTargetValue(SLICE.version(),
                                                         2,
                                                         1,
                                                         owner,
                                                         Option.some(8),
                                                         Option.none(),
                                                         Option.none());

        controlLoop.onSliceTargetPut(new ValuePut<>(new KVCommand.Put<>(key, deployed), Option.none()));
    }

    /// The single `SliceTargetValue` the autoscaler wrote during this test's evaluation cycle.
    private SliceTargetValue emittedTarget() {
        var emitted = cluster.sliceTargets();

        assertThat(emitted).as("the evaluation cycle must have produced exactly one SliceTarget Put")
                           .hasSize(1);

        return emitted.getFirst();
    }

    @Nested
    class ProducerPreservesOwner {
        @Test
        void applyScaling_ownedSlice_carriesOwnerOntoTheScaledValue() {
            registerOwnedSliceViaRealFeeder(Option.some(OWNER));

            ctx.runEvaluationCycle();

            var scaled = emittedTarget();

            assertThat(scaled.targetInstances()).as("the cycle must actually have scaled, or the owner assertion is vacuous")
                                                .isEqualTo(4);
            assertThat(scaled.owningBlueprint()).as("#698: the autoscaler must not erase the slice's owner")
                                                .isEqualTo(Option.some(OWNER));
        }

        /// The other fields `applyScaling` carries forward, pinned alongside the owner so a future
        /// rebuild of this value cannot drop one of them the way it dropped the owner.
        @Test
        void applyScaling_ownedSlice_carriesOperatorOverridesOntoTheScaledValue() {
            registerOwnedSliceViaRealFeeder(Option.some(OWNER));

            ctx.runEvaluationCycle();

            assertThat(emittedTarget().maxInstances()).isEqualTo(Option.some(8));
        }

        /// Opposite polarity: a genuinely unowned slice must still come out unowned. Without this
        /// the owner assertion above would also pass against an implementation that fabricated an
        /// owner from somewhere, and `none()` must keep meaning "no owning blueprint".
        @Test
        void applyScaling_unownedSlice_leavesOwnerAbsent() {
            registerOwnedSliceViaRealFeeder(Option.none());

            ctx.runEvaluationCycle();

            assertThat(emittedTarget().owningBlueprint()).isEqualTo(Option.none());
        }
    }

    // --- control-loop fixtures ---

    private static ClusterController scaleUpBy(int additional) {
        return _ -> Promise.success(ControlDecisions.controlDecisions(new BlueprintChange.ScaleUp(SLICE, additional)));
    }

    /// Assembled through the production factory (`ControlLoop.controlLoop`), which builds the
    /// context, the FSM and the adapter the same way a node does — so the feeder driven below is the
    /// real one, not a test-assembled stand-in.
    private ControlLoop buildControlLoop(ClusterController controller) {
        Consumer<ScalingEvent> sink = _ -> {};

        return ControlLoop.controlLoop(SELF,
                                       controller,
                                       new ControlLoopContextAttributionTest.StubMetricsCollector(),
                                       Option.none(),
                                       cluster,
                                       FencedTargetWrites.fencedStore(SELF, OWNER),
                                       TimeSpan.timeSpan(5_000).millis(),
                                       ControllerConfig.DEFAULT.withScalingConfig(smallWindowConfig()),
                                       sink);
    }

    private static ScalingConfig smallWindowConfig() {
        var weights = new EnumMap<ScalingMetric, Double>(ScalingMetric.class);

        weights.put(ScalingMetric.CPU, 0.0);
        weights.put(ScalingMetric.ACTIVE_INVOCATIONS, 0.6);
        weights.put(ScalingMetric.P95_LATENCY, 0.4);
        weights.put(ScalingMetric.ERROR_RATE, 0.0);

        return ScalingConfig.scalingConfig(WINDOW, 5_000L, 1.5, 0.5, weights).unwrap();
    }

    static final class CapturingClusterNode implements ClusterNode<KVCommand<AetherKey>> {
        private final List<KVCommand<AetherKey>> commands = new ArrayList<>();

        List<SliceTargetValue> sliceTargets() {
            return commands.stream()
                           .flatMap(FencedTargetWrites::targetValues)
                           .toList();
        }

        @Override public NodeId self() {return SELF;}

        @Override public TopologyManager topologyManager() {throw new UnsupportedOperationException("unused");}

        @Override public Promise<Unit> start() {return Promise.unitPromise();}

        @Override public Promise<Unit> stop() {return Promise.unitPromise();}

        @Override
        @SuppressWarnings("unchecked")
        public <R> Promise<List<R>> apply(List<KVCommand<AetherKey>> toApply) {
            commands.addAll(toApply);

            return (Promise<List<R>>) (Promise<?>) Promise.success(FencedTargetWrites.acceptedResults(toApply));
        }
    }
}
