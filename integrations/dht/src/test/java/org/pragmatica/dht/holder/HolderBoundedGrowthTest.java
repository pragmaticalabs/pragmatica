// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.dht.holder;

import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.dht.holder.HolderError.CollectNotEnabled;
import org.pragmatica.dht.holder.HolderFixtures.Node;
import org.pragmatica.lang.Unit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.pragmatica.dht.api.DelSeq.delSeq;
import static org.pragmatica.dht.holder.HolderFixtures.A;
import static org.pragmatica.dht.holder.HolderFixtures.B;
import static org.pragmatica.dht.holder.HolderFixtures.C;
import static org.pragmatica.dht.holder.HolderFixtures.assertRefused;
import static org.pragmatica.dht.holder.HolderFixtures.deleteOf;
import static org.pragmatica.dht.holder.HolderFixtures.digestFrom;
import static org.pragmatica.dht.holder.HolderFixtures.ds;
import static org.pragmatica.dht.holder.HolderFixtures.gs;
import static org.pragmatica.dht.holder.HolderFixtures.succeeded;
import static org.pragmatica.dht.holder.HolderFixtures.view;
import static org.pragmatica.dht.holder.StorageMutation.Collect.collect;

/// C9 (C-D9B-2 G7): neither `peerPrefixes` nor `delLogStamps` grows without bound. A view change prunes the peer prefixes
/// to the write view plus this holder, and a collection rebases the delete stamps at the floor. Safe by DP:451 and DP:377
/// (C-D9B-DP480): a pruned prefix is read by no guard, and a re-added peer starts at NO_PREFIX, which only delays the
/// collection until that peer reports.
class HolderBoundedGrowthTest {
    private static final Set<NodeId> ABC = Set.of(A, B, C);

    private static Unit report(Node node, NodeId peer, long ringEpoch, long delIdx) {
        succeeded(node.apply(digestFrom(peer, ringEpoch, delIdx, Map.of())));

        return Unit.unit();
    }

    @Test
    void viewRemovingAPeer_prunesItsPrefix_andAReAddedPeerStartsAtNoPrefix_andCollectionWaitsUntilItReports() {
        var a = Node.node(A, view(1, 3, ABC));

        succeeded(a.apply(deleteOf(1, "x", 1)));
        report(a, B, 1, 1);
        report(a, C, 1, 1);
        succeeded(a.holder().applyRingView(view(2, 3, Set.of(A, B))));

        assertThat(a.state().peerPrefixes().keySet()).as("C left the write view").containsExactlyInAnyOrder(A, B);

        succeeded(a.holder().applyRingView(view(3, 3, ABC)));

        assertThat(a.state().peerPrefix(C)).as("a re-added peer starts at NO_PREFIX").isEqualTo(delSeq(0, 0));
        assertRefused(a.apply(collect(ds(1))), CollectNotEnabled.class);

        report(a, C, 3, 1);

        assertThat(succeeded(a.apply(collect(ds(1))))).isEqualTo(StorageOutcome.Collected.collected(ds(1)));
    }

    @Test
    void delLogStamps_holdOnlyTheUncollectedDeletes_andCollectionAfterARebaseStillReadsTheirStamps() {
        var a = Node.node(A, view(1, 3, ABC));

        for (var i = 1; i <= 5; i++) {
            succeeded(a.apply(deleteOf(i, "d" + i, 1)));
        }

        report(a, B, 1, 5);
        report(a, C, 1, 5);
        succeeded(a.apply(collect(ds(3))));

        assertThat(a.state().delLogStamps()).as("the stamps of deletes 4 and 5 only").containsExactly(gs(1), gs(1));

        succeeded(a.apply(deleteOf(6, "d6", 2)));
        report(a, B, 1, 6);
        report(a, C, 1, 6);
        succeeded(a.apply(collect(ds(6))));

        assertThat(a.state().delLogStamps()).as("everything collected").isEmpty();
        assertThat(a.state().collectedGcStamp().unwrap()).as("the highest collected stamp, read after the rebase")
                                                        .isEqualTo(gs(2));
    }
}
