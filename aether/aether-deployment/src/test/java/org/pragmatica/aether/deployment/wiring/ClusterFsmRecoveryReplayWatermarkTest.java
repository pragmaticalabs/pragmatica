// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.wiring;

import java.time.Duration;

import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Test;
import org.pragmatica.aether.deployment.cluster.fsm2.ClusterEffect;
import org.pragmatica.aether.deployment.cluster.fsm2.ClusterInput;
import org.pragmatica.aether.deployment.cluster.fsm2.ClusterModel;
import org.pragmatica.aether.deployment.cluster.fsm2.ClusterState;
import org.pragmatica.aether.deployment.cluster.fsm2.PMap;
import org.pragmatica.aether.deployment.cluster.fsm2.Timing;
import org.pragmatica.aether.slice.kvstore.AetherValue.SliceTargetValue;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.utility.warning.OperatorWarningCode;

import static org.assertj.core.api.Assertions.assertThat;
import static org.pragmatica.aether.deployment.wiring.WiringFixtures.ORDERS;

/// #3886 round 2, the cluster side of the recovery (CTO rulings 2 and 4), through the production path (`ClusterRig`).
///
/// R5 (invariant S) and R3's cluster analogue each have a TRIPWIRE (enabled, asserts what the code does TODAY, its message names the real test to
/// enable) and the real assertions beside it as a `@Disabled` test over the same scenario. The rest are PINS of behaviour that is correct today and
/// that planted bugs (a02, a03, b03, b08, b10 of the v3886b matrix) survived.
class ClusterFsmRecoveryReplayWatermarkTest {
    private static final long TICK_MS = 30_000L;
    private static final String RECOVERED = OperatorWarningCode.DEPLOYMENT_FSM_STEP_RECOVERED.code();

    @SuppressWarnings("unchecked")
    private static int targetInstances(ClusterModel model) throws Exception {
        var field = ClusterModel.class.getDeclaredField("targets");

        field.setAccessible(true);

        var targets = (PMap<Object, SliceTargetValue>) field.get(model);

        return targets.get(ORDERS.base()).map(SliceTargetValue::targetInstances).or(-1);
    }

    private static long warnings(ClusterRig rig, String code) {
        synchronized (rig.sunk) {
            return rig.sunk.stream()
                           .filter(ClusterEffect.Warn.class::isInstance)
                           .map(ClusterEffect.Warn.class::cast)
                           .filter(warn -> warn.code().equals(code))
                           .count();
        }
    }

    // -- R5: the model after a recovery is the snapshot plus only the inputs newer than THAT snapshot (ruling 4, invariant S) ---------------

    /// The activation's snapshot read fails, so the FSM rests in Rebuilding and HOLDS the target put (instances 1, at r1). The recovery item
    /// is queued, and the target then changes to 3 (at r2) while the consumer is parked, so its notification is queued behind the recovery. The
    /// recovery's snapshot reads r2 (instances 3) and moves the watermark to r2; the r2 notification is then dropped as already in the snapshot.
    /// Returns the model's target right after the recovery's Rebuild step (what the store holds is 3). The model that results later heals through the
    /// write fence (Outbox.java:712-722), so the read is taken at the Rebuild step itself.
    private static int targetAfterTheRecoverysRebuild() throws Exception {
        try (var rig = new ClusterRig()) {
            rig.failNextSnapshot = true;
            rig.activate();

            assertThat(rig.isActive()).as("control: the failed snapshot read left the FSM resting in Rebuilding").isFalse();

            rig.target(ORDERS, 1);
            rig.settle();

            assertThat(rig.metric("KvPut", "held")).as("control: the r1 target put was held while Rebuilding").isEqualTo(1);

            rig.holdConsumerAt("ProcessKnown");
            var before = rig.countOf("ProcessKnown");

            rig.interpreter.deliver(new ClusterInput.ProcessKnown(NodeId.nodeId("park").unwrap(), 0L));
            rig.awaitThat(() -> rig.countOf("ProcessKnown") > before);
            rig.clock.advance(TICK_MS);
            rig.target(ORDERS, 3);
            rig.release();
            rig.awaitThat(rig::isActive);
            rig.settle();

            assertThat(rig.metric("KvPut", "dropped_revision"))
                .as("control: the r2 notification was dropped as already inside the recovery's snapshot")
                .isEqualTo(1);

            return targetInstances(rig.modelAtRebuild);
        }
    }

    @Test
    void aTargetHeldWhileRebuilding_tripwire_isStillReplayedOverTheRecoverysNewerSnapshot() throws Exception {
        assertThat(targetAfterTheRecoverysRebuild())
            .as("TRIPWIRE #3886 R5: the held r1 put is still replayed over the recovery's newer snapshot (ClusterFsm.java:128-130), so the model reads 1 "
                + "where the store holds 3. When fixed this fails with 3: delete this test and enable aTargetHeldWhileRebuilding_isNotReplayedOverTheRecoverysNewerSnapshot")
            .isEqualTo(1);
    }

    @Disabled("#3886 R5 (CTO ruling 4, invariant S): enable when a recovery's model is the snapshot plus only the inputs newer than that snapshot's watermark; delete the tripwire")
    @Test
    void aTargetHeldWhileRebuilding_isNotReplayedOverTheRecoverysNewerSnapshot() throws Exception {
        assertThat(targetAfterTheRecoverysRebuild())
            .as("the model's target right after the recovery's Rebuild step (the store holds 3)")
            .isEqualTo(3);
    }

    // -- R3, cluster analogue: no RECOVERED for an FSM that is Dormant (ruling 2) ----------------------------------------------------------

    /// A step fails, the FSM is deactivated (Dormant), then the recovery period passes. Returns the rig's counts as [Rebuilds, RECOVERED events].
    private static long[] aRecoveryOverADormantFsm() {
        try (var rig = new ClusterRig()) {
            rig.activate();
            rig.failNextSink();
            rig.target(ORDERS, 1);
            rig.settle();
            rig.interpreter.deactivate();
            rig.settle();

            assertThat(rig.isActive()).as("control: the FSM is Dormant").isFalse();
            assertThat(rig.countOf("KvPut")).as("control: the failed step was the KvPut").isZero();

            rig.clock.advance(TICK_MS);
            rig.settle();
            rig.settle();

            return new long[]{rig.countOf("Rebuild"), rig.metric("Rebuild", "dropped_dormant"), warnings(rig, RECOVERED)};
        }
    }

    /// b03 (the Dormant guard of the cluster's `rederive` dropped): a recovery over a Dormant FSM reads no snapshot and sends it no Rebuild.
    @Test
    void aRecoveryOverADormantFsm_readsNoSnapshotAndSendsNoRebuild() {
        var counts = aRecoveryOverADormantFsm();

        assertThat(counts[0]).as("only the activation's Rebuild: the recovery did not rebuild a Dormant FSM").isEqualTo(1);
        assertThat(counts[1]).as("and no Rebuild reached the FSM to be dropped as dormant").isZero();
    }

    @Test
    void aRecoveryOverADormantFsm_tripwire_stillReportsRecovered() {
        assertThat(aRecoveryOverADormantFsm()[2])
            .as("TRIPWIRE #3886 R3 (cluster): a recovery that finds the FSM Dormant re-derives nothing and still publishes RECOVERED. "
                + "When fixed this fails with 0: delete this test and enable aRecoveryOverADormantFsm_reportsNoRecovered")
            .isEqualTo(1);
    }

    @Disabled("#3886 R3 (CTO ruling 2, invariant E): enable when RECOVERED is never published while Dormant or inactive; delete the tripwire")
    @Test
    void aRecoveryOverADormantFsm_reportsNoRecovered() {
        assertThat(aRecoveryOverADormantFsm()[2]).as("nothing was re-derived, so nothing recovered").isZero();
    }

    // -- R7 pins ----------------------------------------------------------------------------------------------------------------------------

    /// a02 and a03 at the cluster: two failed steps inside one recovery period give ONE recovery: one `Rebuild` beyond the activation's.
    @Test
    void twoFailuresInOnePeriod_giveOneRecovery() {
        try (var rig = new ClusterRig()) {
            rig.activate();

            assertThat(rig.countOf("Rebuild")).as("control: the activation's Rebuild").isEqualTo(1);

            rig.failNextSink();
            rig.target(ORDERS, 1);
            rig.settle();
            rig.clock.advance(1_000);
            rig.failNextSink();
            rig.target(ORDERS, 2);
            rig.settle();

            assertThat(rig.countOf("KvPut")).as("control: both KvPut dispatches threw").isZero();

            rig.clock.advance(TICK_MS);
            rig.settle();
            rig.clock.advance(TICK_MS);
            rig.settle();

            assertThat(rig.countOf("Rebuild")).as("one recovery for two failures in one period, none after it").isEqualTo(2);
        }
    }

    /// b08 (delay 0), b09 (delay 2 ticks), b10 (delay `RECOVERY_DELAY_MS`, equivalent only at the default tick): the cluster's recovery is armed one
    /// TICK out, the tick being `timeouts.deployment.reconciliation_interval`, and a configured tick moves it. A tick that is NOT the default is used.
    @Test
    void aFailedStep_armsTheClustersRecoveryOneConfiguredTickOut_andNothingIsReadEarlier() {
        var tick = 12_345L;

        try (var rig = new ClusterRig(Timing.DEFAULT.withTick(tick))) {
            rig.activate();

            assertThat(rig.countOf("Rebuild")).as("control: the activation's Rebuild").isEqualTo(1);

            rig.failNextSink();
            rig.target(ORDERS, 1);
            rig.settle();

            assertThat(rig.countOf("KvPut")).as("control: the KvPut dispatch threw").isZero();
            assertThat(rig.clock.entries.getLast().delayMs).as("the recovery, the last timer armed, is one configured tick out").isEqualTo(tick);

            rig.clock.advance(tick - 1);
            rig.settle();

            assertThat(rig.countOf("Rebuild")).as("nothing re-derives before the configured tick has passed").isEqualTo(1);

            rig.clock.advance(1);
            rig.settle();
            rig.awaitThat(() -> rig.countOf("Rebuild") == 2);

            assertThat(rig.countOf("Rebuild")).as("the recovery rebuilds once the configured tick has passed").isEqualTo(2);
        }
    }
}
