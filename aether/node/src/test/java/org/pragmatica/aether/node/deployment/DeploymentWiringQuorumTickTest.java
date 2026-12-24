// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.node.deployment;

import java.time.Duration;
import java.util.List;

import org.pragmatica.aether.deployment.cluster.fsm2.Timing;
import org.pragmatica.aether.deployment.membership.MembershipConfig;
import org.pragmatica.aether.deployment.membership.committed.NodeRecordApplier.NodeSide;
import org.pragmatica.aether.slice.kvstore.AetherKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.NodeRecordKey;
import org.pragmatica.aether.slice.kvstore.AetherValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.DeploymentEngine;
import org.pragmatica.aether.slice.kvstore.AetherValue.NodeRecordValue;
import org.pragmatica.aether.slice.kvstore.BootToken;
import org.pragmatica.aether.slice.kvstore.NodePhase;
import org.pragmatica.aether.slice.kvstore.NodeRecordRole;
import org.pragmatica.cluster.state.kvstore.IncarnationTag;
import org.pragmatica.cluster.state.kvstore.KVCommand;
import org.pragmatica.cluster.state.kvstore.KVStore;
import org.pragmatica.cluster.state.kvstore.ReplicaEntry;
import org.pragmatica.lang.Option;

import org.junit.jupiter.api.Test;

import static org.pragmatica.aether.node.deployment.Fsm2Harness.SELF;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;


/// Lane L7h (v4271a F2): the PRODUCTION quorum tick, through the real wiring. A node assembled and started the way `AetherNode`
/// does it ([DeploymentWiring#start]) arms the 1 s `NodeQuorumTick` under an FSM2 core only, the tick reaches the core's quorum
/// monitor, and [DeploymentWiring#stop] cancels it. Mutant: `start()` arming no tick (`filter(_ -> false)`) goes red here.
class DeploymentWiringQuorumTickTest {
    private static final Duration TICK_BOUND = Duration.ofSeconds(10);

    @Test
    void start_fsm2Core_armsTheQuorumTick_andTheMonitorReceivesOnTick() {
        try (var harness = Fsm2Harness.production(DeploymentEngine.FSM2).assembled()) {
            assertThat(harness.wiring.quorumTicks().isPresent()).as("start() under an FSM2 core arms the quorum tick")
                      .isTrue();
            plant(harness, NodeRecordKey.nodeRecordKey(SELF), activeRecord(2L));
            await("the core's own ACTIVE record makes its quorum monitor's side running").atMost(TICK_BOUND)
                 .until(() -> monitorSide(harness).running());
            await("the FSM2 core's quorum monitor receives onTick from the armed tick").atMost(TICK_BOUND)
                 .until(() -> noProgressTicks(harness) >= 1);
        }
    }

    /// #4271: a core cut off from the majority closes its gate no later than the split timeout that precedes its removal. The
    /// gate's ordered read guards only a REopening, so a core removed before its gate closed would serve until it applies its record.
    @Test
    void quorumTimeout_isNotLongerThanTheDefaultSplitTimeout() {
        assertThat(MembershipConfig.DEFAULT_SPLIT_TIMEOUT.millis()).as("splitTimeout >= quorum timeout ticks * tick")
                  .isGreaterThanOrEqualTo(DeploymentWiring.QUORUM_TIMEOUT.ticks() * DeploymentWiring.QUORUM_TICK_MS);
    }

    @Test
    void start_legacyCore_armsNoQuorumTick() {
        try (var harness = Fsm2Harness.production(DeploymentEngine.LEGACY).assembled()) {
            assertThat(harness.wiring.quorumServingMonitor().isPresent()).as("a LEGACY core still builds its monitor; only the engine disarms the tick")
                      .isTrue();
            assertThat(harness.wiring.quorumTicks().isPresent()).as("start() under LEGACY arms no quorum tick")
                      .isFalse();
        }
    }

    @Test
    void start_fsm2Worker_armsNoQuorumTick() {
        try (var harness = new Fsm2Harness(DeploymentEngine.FSM2, true).assembled()) {
            assertThat(harness.wiring.quorumTicks().isPresent()).as("start() on a worker arms no quorum tick").isFalse();
        }
    }

    @Test
    void stop_fsm2Core_cancelsTheQuorumTick() {
        try (var harness = Fsm2Harness.production(DeploymentEngine.FSM2).assembled()) {
            var ticks = harness.wiring.quorumTicks();

            assertThat(ticks.isPresent()).as("start() under an FSM2 core arms the quorum tick").isTrue();
            harness.wiring.stop();
            assertThat(ticks.unwrap().isCancelled()).as("stop() cancels the quorum tick").isTrue();
        }
    }

    /// v4271a F3: a pin, not a red-first. `Timing`'s components are positional `long`s, so a swapped `DEFAULT` literal (a 120 s
    /// heartbeat beside the coming `joinTimeout`, #4275) compiles; the leader heartbeat and the node's quorum tick both read it.
    @Test
    void timingDefault_heartbeatInterval_isOneSecond_andWithinAFifthOfTheQuorumTimeout() {
        assertThat(Timing.DEFAULT.heartbeatInterval()).as("Timing.DEFAULT.heartbeatInterval is the 1 s leader heartbeat")
                  .isEqualTo(1_000L);
        assertThat(5 * Timing.DEFAULT.heartbeatInterval()).as("N-3: heartbeat interval <= quorum loss timeout / 5")
                  .isLessThanOrEqualTo(DeploymentWiring.QUORUM_TIMEOUT.ticks() * DeploymentWiring.QUORUM_TICK_MS);
    }

    private static int noProgressTicks(Fsm2Harness harness) {
        return monitorSide(harness).quorum()
                          .noProgressTicks();
    }

    private static NodeSide monitorSide(Fsm2Harness harness) {
        return harness.wiring.quorumServingMonitor()
                             .unwrap()
                             .nodeSide();
    }

    /// A committed value as the leader's effect reaches the store (`DeploymentWiringQuorumMonitorTest`'s plant). Not `Fsm2Harness.put`:
    /// a `NodeRecordKey` is leader-authorized, so the store drops a bare `Put` of it and the side would never run.
    @SuppressWarnings({"unchecked", "rawtypes"})
    private static void plant(Fsm2Harness harness, AetherKey key, AetherValue value) {
        var raw = (KVStore) harness.store;
        var revision = raw.committedRevision();

        raw.applyEffects(new ReplicaEntry(IncarnationTag.NONE,
                                          revision,
                                          revision,
                                          "plant",
                                          List.of(new KVCommand.Put(key, value))));
    }

    private static NodeRecordValue activeRecord(long epoch) {
        return NodeRecordValue.nodeRecordValue(epoch,
                                               NodePhase.ACTIVE,
                                               NodeRecordRole.CORE,
                                               Option.none(),
                                               Option.none(),
                                               Option.none(),
                                               Option.some(BootToken.bootToken(0xB1L)),
                                               Option.none(),
                                               Option.none(),
                                               Option.none(),
                                               0L,
                                               0,
                                               Option.none());
    }
}
