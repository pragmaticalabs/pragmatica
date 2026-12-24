// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.membership.committed;

import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.Test;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.lang.Option;

import static org.assertj.core.api.Assertions.assertThat;
import static org.pragmatica.aether.deployment.membership.committed.Fixture.BOOT;
import static org.pragmatica.aether.deployment.membership.committed.Fixture.L1;
import static org.pragmatica.aether.deployment.membership.committed.Fixture.L2;
import static org.pragmatica.aether.deployment.membership.committed.Fixture.M;
import static org.pragmatica.aether.deployment.membership.committed.Fixture.N;
import static org.pragmatica.aether.deployment.membership.committed.Fixture.OTHER_BOOT;
import static org.pragmatica.aether.deployment.membership.committed.Fixture.OTHER_RING;
import static org.pragmatica.aether.deployment.membership.committed.Fixture.RING;
import static org.pragmatica.aether.deployment.membership.committed.Fixture.record;

/// `ProjectAllCommanded`: one head per ring (AtMostOneCommandedPerRing), never a dead life (NeverCommandDeadLife), nothing
/// while the ring's push-lease fence is armed.
class RingDrainQueueTest {
    private static final Map<NodeId, NodeRecord> QUEUE = Map.of(L1,
                                                                                          record(NodePhase.ACTIVE, 2, BOOT),
                                                                                          N,
                                                                                          record(NodePhase.DRAINING, 3, BOOT, RING, 1),
                                                                                          M,
                                                                                          record(NodePhase.DRAINING, 3, OTHER_BOOT, RING, 2));

    @Test
    void projectAllCommanded_noDrainingMember_commandsNothing() {
        assertThat(RingDrainQueue.projectAllCommanded(Map.of(L1, record(NodePhase.ACTIVE, 2, BOOT)), Set.of(), Map.of())).isEmpty();
    }

    @Test
    void projectAllCommanded_twoQueuedMembers_commandsOnlyTheLeastDrainSeq() {
        assertThat(RingDrainQueue.projectAllCommanded(QUEUE, Set.of(), Map.of())).containsExactly(Map.entry(RING,
                                                                                                             Set.of(Life.life(N, BOOT))));
    }

    @Test
    void projectAllCommanded_deadHead_commandsNothingAndPromotesNoOne() {
        assertThat(RingDrainQueue.projectAllCommanded(QUEUE, Set.of(Life.life(N, BOOT)), Map.of())).isEmpty();
    }

    @Test
    void projectAllCommanded_armedFence_commandsNothing() {
        var fence = Map.of(RING, FenceRecord.fenceRecord(L2, BOOT, 0));

        assertThat(RingDrainQueue.projectAllCommanded(QUEUE, Set.of(), fence)).isEmpty();
    }

    @Test
    void projectAllCommanded_twoRings_commandsOneHeadInEach() {
        var records = Map.of(N, record(NodePhase.DRAINING, 3, BOOT, RING, 1), M, record(NodePhase.DRAINING, 3, OTHER_BOOT, OTHER_RING, 1));

        assertThat(RingDrainQueue.projectAllCommanded(records, Set.of(), Map.of())).isEqualTo(Map.of(RING,
                                                                                                      Set.of(Life.life(N, BOOT)),
                                                                                                      OTHER_RING,
                                                                                                      Set.of(Life.life(M, OTHER_BOOT))));
    }

    @Test
    void drainHead_ringWithoutDrainingMember_isAbsent() {
        assertThat(RingDrainQueue.drainHead(QUEUE, OTHER_RING)).isEqualTo(Option.none());
    }
}
