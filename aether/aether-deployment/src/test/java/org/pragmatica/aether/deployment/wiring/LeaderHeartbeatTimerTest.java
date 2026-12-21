// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.wiring;

import java.time.Duration;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.pragmatica.aether.deployment.cluster.fsm2.Timing;
import org.pragmatica.aether.slice.kvstore.AetherKey.QuorumHeartbeatKey;
import org.pragmatica.aether.slice.kvstore.AetherValue.QuorumHeartbeatValue;
import org.pragmatica.cluster.state.kvstore.KVCommand;
import org.pragmatica.lang.Option;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.pragmatica.aether.deployment.wiring.MembershipSliceRebuildTest.active;
import static org.pragmatica.aether.deployment.wiring.MembershipSliceRebuildTest.commit;
import static org.pragmatica.aether.deployment.wiring.WiringFixtures.SELF;
import static org.pragmatica.lang.Option.none;
import static org.pragmatica.lang.Option.some;

/// Lane L7h (ruling C-L9-1), leader side, through the production FSM interpreter: the leader's `HEARTBEAT` timer is
/// scheduled at `Rebuild` and re-armed on each firing, and each firing commits the next `QuorumHeartbeatKey` slot over the
/// committed voters (A-3, N-3). The heartbeat is gated by `leaderReady()`: a leader with no committed voter record
/// commits none.
class LeaderHeartbeatTimerTest {
    private static final int INTERVALS = 3;

    /// Must-fail (d): the leader commits `QuorumHeartbeatKey` on each tick. Red while nothing schedules the `HEARTBEAT` timer.
    @Test
    void readyLeader_commitsTheNextQuorumHeartbeatSlot_onEachHeartbeatInterval() {
        try (var rig = new ClusterRig()) {
            commit(rig, SELF, none(), some(active(7L)));
            rig.activate();

            for (var interval = 1; interval <= INTERVALS; interval++) {
                var slot = interval;

                rig.clock.advance(Timing.DEFAULT.heartbeatInterval());
                rig.settle();
                await("the leader's heartbeat timer commits QuorumHeartbeatKey slot " + slot).atMost(Duration.ofSeconds(10))
                                                                                       .until(() -> committedSlot(rig) >= slot);
            }

            assertThat(committedHeartbeat(rig)).as("one committed heartbeat per interval, the committed voters as ballots")
                                                .isEqualTo(some(QuorumHeartbeatValue.quorumHeartbeatValue(INTERVALS,
                                                                                                          Set.of(SELF),
                                                                                                          Set.of(SELF))));
            assertThat(heartbeatWrites(rig)).as("each interval's CAS commits once")
                                            .isEqualTo(INTERVALS);
        }
    }

    /// The `leaderReady()` gate (C-L9-1): with no committed voter record the timer fires and commits nothing.
    @Test
    void leaderWithoutCommittedVoterRecord_commitsNoHeartbeat() {
        try (var rig = new ClusterRig()) {
            rig.activate();

            for (var interval = 1; interval <= INTERVALS; interval++) {
                rig.clock.advance(Timing.DEFAULT.heartbeatInterval());
                rig.settle();
            }

            assertThat(committedHeartbeat(rig)).isEqualTo(none());
            assertThat(heartbeatWrites(rig)).isZero();
        }
    }

    private static Option<QuorumHeartbeatValue> committedHeartbeat(ClusterRig rig) {
        return rig.store.get(QuorumHeartbeatKey.INSTANCE)
                        .map(QuorumHeartbeatValue.class::cast);
    }

    private static long committedSlot(ClusterRig rig) {
        return committedHeartbeat(rig).map(QuorumHeartbeatValue::slot)
                                      .or(0L);
    }

    private static long heartbeatWrites(ClusterRig rig) {
        return rig.cluster.applied.stream()
                                  .flatMap(List::stream)
                                  .filter(KVCommand.LeaderTransaction.class::isInstance)
                                  .<KVCommand.LeaderTransaction<?, ?>> map(KVCommand.LeaderTransaction.class::cast)
                                  .filter(LeaderHeartbeatTimerTest::writesHeartbeat)
                                  .count();
    }

    private static boolean writesHeartbeat(KVCommand.LeaderTransaction<?, ?> transaction) {
        return transaction.mutations()
                          .stream()
                          .anyMatch(mutation -> mutation.key() instanceof QuorumHeartbeatKey);
    }
}
