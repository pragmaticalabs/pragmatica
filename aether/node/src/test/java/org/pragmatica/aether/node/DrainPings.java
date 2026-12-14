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
import org.pragmatica.consensus.net.BootTokens;
import org.pragmatica.lang.Option;

import static org.assertj.core.api.Assertions.assertThat;


/// The leader's authority ping that commands one drain, as production stamps it since #3980 D1: `drainNodes` is the ledger head alone and the
/// ping's own view is headed by it (a receiver acts only on the head of the view it receives). The head's `processToken` is the booted node's REAL boot
/// token ([#bootTokenOf]): the receiver compares it with its own (INV-P'), so a fixture that names another boot would not be drained.
interface DrainPings {
    /// The boot token of the node booted while `capture` was open, as the production assembly holds it (the token registry's own).
    static long bootTokenOf(AssemblyObserver.Capture capture) {
        var token = capture.quorumLoss()
                           .inputs()
                           .swimHealthDetector()
                           .bootTokens()
                           .map(BootTokens::self)
                           .or(0L);

        assertThat(token).as("instrument: the booted node's boot token is known and non-zero").isNotZero();
        return token;
    }

    static ClusterSyncPing commandingHead(NodeId sender, NodeId head, long bootToken) {
        var entry = openHead(head, bootToken, true);

        return new ClusterSyncPing(sender,
                                   Map.of(),
                                   1L,
                                   0L,
                                   0L,
                                   0L,
                                   Set.of(),
                                   Map.of(head, bootToken),
                                   Map.of(),
                                   Set.of(),
                                   true,
                                   true,
                                   DirectoryVersion.NONE,
                                   Option.none(),
                                   Option.some(DrainView.drainView(1L, List.of(entry), List.of())));
    }

    static OpenDrain openHead(NodeId target, long processToken, boolean started) {
        return OpenDrain.openDrain(target, AcceptId.acceptId(UUID.randomUUID()), processToken, Origin.OPERATOR, started, Option.none(), 1L);
    }

    record unused() implements DrainPings {}
}
