// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.node;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import org.pragmatica.cluster.metrics.ClusterSyncMessage.ClusterSyncPing;
import org.pragmatica.cluster.metrics.DirectoryVersion;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.drain.AcceptId;
import org.pragmatica.consensus.drain.DrainView;
import org.pragmatica.consensus.drain.OpenDrain;
import org.pragmatica.consensus.drain.Origin;
import org.pragmatica.lang.Option;


/// The leader's authority ping that commands one drain, as production stamps it since #3980 D1: `drainNodes` is the ledger head alone and the
/// ping's own view is headed by it (a receiver acts only on the head of the view it receives).
///
/// The head's `processToken` is 0 (unknown) here, which the receiver never refuses (INV-P'): these fixtures drive what happens AFTER a drain is commanded, and a
/// fixed nonzero token would name a boot other than the booted node's own random one. The process-identity compare against the node's REAL boot token is pinned
/// by `NodeDrainPortIdentityBootTest#collectorOfTheBootedNode_...`.
interface DrainPings {
    long UNKNOWN_TOKEN = 0L;

    static ClusterSyncPing commandingHead(NodeId sender, NodeId head) {
        var entry = OpenDrain.openDrain(head, AcceptId.acceptId(UUID.randomUUID()), UNKNOWN_TOKEN, Origin.OPERATOR, true, Option.none(), 1L);

        return new ClusterSyncPing(sender,
                                   Map.of(),
                                   1L,
                                   0L,
                                   0L,
                                   0L,
                                   Set.of(),
                                   Set.of(head),
                                   Map.of(),
                                   Set.of(),
                                   true,
                                   true,
                                   DirectoryVersion.NONE,
                                   Option.none(),
                                   Option.some(DrainView.drainView(1L, List.of(entry), List.of())));
    }

    record unused() implements DrainPings {}
}
