// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.wiring;

import java.util.List;

import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Test;
import org.pragmatica.aether.deployment.cluster.fsm2.ClusterInput;
import org.pragmatica.aether.slice.kvstore.AetherKey.NodeDepartureKey;
import org.pragmatica.cluster.state.kvstore.KVCommand;

import static org.assertj.core.api.Assertions.assertThat;
import static org.pragmatica.aether.deployment.wiring.MembershipSliceRebuildTest.active;
import static org.pragmatica.aether.deployment.wiring.MembershipSliceRebuildTest.commit;
import static org.pragmatica.aether.deployment.wiring.WiringFixtures.SELF;
import static org.pragmatica.lang.Option.none;
import static org.pragmatica.lang.Option.some;

/// Lane L5a part 2, item 5: the legacy membership rows are still written beside the committed node records. Until lane L12a retires them,
/// a legacy departure commits its `NodeDepartureKey` row through the production assembly, whatever the membership slice holds.
class LegacyMembershipRowsStillWrittenTripwireTest {
    /// ENABLED tripwire: asserts today's behaviour. When it fails, the legacy departure row was retired: flip it in L12a.
    @Test
    void productionAssembly_legacyDeparture_stillWritesItsNodeDepartureRow() {
        try (var rig = departedCore2()) {
            assertThat(departureRowsOf(rig)).as("flip in L12a")
                                           .isNotEmpty();
        }
    }

    /// The real assertion, for L12a: a departure is recorded by the committed node record alone.
    @Disabled("L12a: enable when the legacy NodeDepartureKey rows are retired; the tripwire above flips in the same change")
    @Test
    void productionAssembly_legacyDeparture_writesNoNodeDepartureRow() {
        try (var rig = departedCore2()) {
            assertThat(departureRowsOf(rig)).isEmpty();
        }
    }

    private static ClusterRig departedCore2() {
        var rig = new ClusterRig();

        commit(rig, SELF, none(), some(active(7L)));
        rig.activate();
        rig.interpreter.deliver(new ClusterInput.NodeRemoved(ClusterRig.CORE_2));
        rig.settle();
        rig.interpreter.deliver(new ClusterInput.Flush());
        rig.settle();

        return rig;
    }

    private static List<KVCommand.LeaderTransaction<?, ?>> departureRowsOf(ClusterRig rig) {
        return rig.cluster.applied.stream()
                                  .flatMap(List::stream)
                                  .filter(KVCommand.LeaderTransaction.class::isInstance)
                                  .<KVCommand.LeaderTransaction<?, ?>> map(KVCommand.LeaderTransaction.class::cast)
                                  .filter(LegacyMembershipRowsStillWrittenTripwireTest::writesDepartureRowOfCore2)
                                  .toList();
    }

    private static boolean writesDepartureRowOfCore2(KVCommand.LeaderTransaction<?, ?> transaction) {
        return transaction.mutations()
                          .stream()
                          .anyMatch(mutation -> mutation.key()
                                                        .equals(NodeDepartureKey.nodeDepartureKey(ClusterRig.CORE_2)));
    }
}
