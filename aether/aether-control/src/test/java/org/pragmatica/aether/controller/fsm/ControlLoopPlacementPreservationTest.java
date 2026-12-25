// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.controller.fsm;

import java.util.EnumMap;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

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
import org.pragmatica.aether.slice.kvstore.AetherKey.SliceTargetKey;
import org.pragmatica.aether.slice.kvstore.AetherValue.SliceTargetValue;
import org.pragmatica.cluster.state.kvstore.KVCommand;
import org.pragmatica.cluster.state.kvstore.KVStoreNotification.ValuePut;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.io.TimeSpan;

import static org.assertj.core.api.Assertions.assertThat;
import static org.pragmatica.lang.io.TimeSpan.timeSpan;

/// #937 — an operator's slice placement was silently reset to `CORE_ONLY` on the first autoscale,
/// and the reset value was acted on.
///
/// `SliceTargetValue` carries nine components; the autoscaler held seven of them and rebuilt the
/// record from a factory overload in which `placement` is **not expressible** at all — it is
/// hardcoded to the default. So the operator's placement did not merely fail to be copied, it could
/// not have been copied. This is the same rebuild-from-a-subset root as #698 (owner) and #936
/// (`minInstances`), at the same expression; the fix derives the new value from the observed one, so
/// no component can go missing by omission.
///
/// A reset placement is not bookkeeping: the allocation engine consumes `effectivePlacement()`, so a
/// workload an operator deliberately placed on worker nodes is **relocated** on its first scale
/// event, with no command, event or log saying so. The consumer half (the legacy cluster-deployment
/// leader allocation path) was removed with the legacy deployment engine (#2768); this class pins the
/// producer.
@ExtendWith(FencedTargetWrites.RefusedWrites.class)
class ControlLoopPlacementPreservationTest {
    private static final BlueprintId TARGET_OWNER = BlueprintId.blueprintId("org.example:owner:1.0.0").unwrap();
    private static final NodeId SELF = NodeId.nodeId("leader").unwrap();
    private static final NodeId WORKER = NodeId.nodeId("worker-1").unwrap();
    private static final Artifact SLICE = Artifact.artifact("org.example:placed-slice:1.0.0").unwrap();
    /// A real [org.pragmatica.aether.config.PlacementPolicy] constant that is not the default and
    /// that `SliceAllocationEngine` routes differently from it — `WORKERS_ONLY` takes the worker
    /// branch and skips core allocation entirely, so the two are distinguishable by what they emit.
    private static final String OPERATOR_PLACEMENT = "WORKERS_ONLY";
    private static final String DEFAULT_PLACEMENT = "CORE_ONLY";
    private static final int WINDOW = 3;

    private ControlLoopOwnerPreservationTest.CapturingClusterNode cluster;
    private ControlLoop controlLoop;
    private ControlLoopContext ctx;
    private final AtomicReference<ControlDecisions> nextDecision = new AtomicReference<>(ControlDecisions.none());

    @BeforeEach
    void setUp() {
        cluster = new ControlLoopOwnerPreservationTest.CapturingClusterNode();
        controlLoop = buildControlLoop();
        ctx = ((ControlLoop.ControlLoopAdapter) controlLoop).ctx();
        ctx.setTopology(List.of(SELF,
                                WORKER,
                                NodeId.nodeId("n3").unwrap(),
                                NodeId.nodeId("n4").unwrap(),
                                NodeId.nodeId("n5").unwrap()));
    }

    @Nested
    class ProducerPreservesPlacement {
        @Test
        void applyScaling_operatorPlacedSlice_carriesThePlacementOntoTheScaledValue() {
            deploy(OPERATOR_PLACEMENT);

            var scaled = scaleUp();

            assertThat(scaled.targetInstances()).as("the cycle must actually have scaled, or the placement assertion is vacuous")
                                                .isEqualTo(4);
            assertThat(scaled.effectivePlacement()).as("#937: the autoscaler must not reset the operator's placement")
                                                   .isEqualTo(OPERATOR_PLACEMENT);
        }

        /// Opposite polarity: a slice on the default must still come out on the default. Without
        /// this, an implementation that hardcoded `WORKERS_ONLY` would pass the test above, and
        /// `CORE_ONLY` must keep meaning "placed on the core" rather than "placement was lost".
        @Test
        void applyScaling_defaultPlacedSlice_staysOnTheDefault() {
            deploy(DEFAULT_PLACEMENT);

            assertThat(scaleUp().effectivePlacement()).isEqualTo(DEFAULT_PLACEMENT);
        }
    }

    // --- sequence helpers ---

    /// Registers the slice through the production feeder, from a `SliceTargetValue` carrying the
    /// operator's placement exactly as `SliceRoutes.applyScaleToExisting` writes it.
    private void deploy(String placement) {
        controlLoop.onSliceTargetPut(valuePut(SliceTargetValue.sliceTargetValue(SLICE.version(), 2, 1, TARGET_OWNER)
                                                              .withPlacement(placement)));
    }

    private SliceTargetValue scaleUp() {
        nextDecision.set(ControlDecisions.controlDecisions(new BlueprintChange.ScaleUp(SLICE, 2)));
        ctx.runEvaluationCycle();

        var emitted = cluster.sliceTargets();

        assertThat(emitted).as("the evaluation cycle must have produced exactly one SliceTarget Put")
                           .hasSize(1);

        return emitted.getFirst();
    }

    private static ValuePut<SliceTargetKey, SliceTargetValue> valuePut(SliceTargetValue value) {
        return new ValuePut<>(new KVCommand.Put<>(SliceTargetKey.sliceTargetKey(SLICE.base()), value), Option.none());
    }

    // --- control-loop fixtures (mirrors ControlLoopOwnerPreservationTest's) ---

    private ControlLoop buildControlLoop() {
        Consumer<ScalingEvent> sink = _ -> {};
        ClusterController controller = _ -> Promise.success(nextDecision.get());

        return ControlLoop.controlLoop(SELF,
                                       controller,
                                       new ControlLoopContextAttributionTest.StubMetricsCollector(),
                                       Option.none(),
                                       cluster,
                                       FencedTargetWrites.fencedStore(SELF, TARGET_OWNER),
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
}
