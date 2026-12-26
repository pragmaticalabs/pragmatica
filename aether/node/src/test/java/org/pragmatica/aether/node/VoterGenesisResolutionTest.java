// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.node;

import org.junit.jupiter.api.Test;
import org.pragmatica.aether.node.assembly.TopologyAssembly;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.rabia.ClusterConfig;
import org.pragmatica.consensus.rabia.VoterConfiguration;

import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/// #1526 genesis at the node boundary: loud failure on malformed `cluster.genesis_voters`, and the
/// worker wait-and-retry. Core genesis view agreement is pinned in the consensus module
/// (`GenesisViewAgreementSimulationTest`, `RabiaReorderedDeliveryTest`).
class VoterGenesisResolutionTest {
    private static final NodeId A = new NodeId("a");
    private static final NodeId B = new NodeId("b");
    private static final NodeId C = new NodeId("c");
    private static final List<NodeId> GENESIS_IDS = List.of(A, B, C);
    private static final VoterConfiguration GENESIS = new VoterConfiguration(0, new ClusterConfig(GENESIS_IDS));

    @Test void parseGenesisVoters_blankId_failsBootLoudly() {
        for (var malformed : List.of("a,,c", "a, ,c", "", "a,b,")) {
            var result = AetherNode.parseGenesisVoters(malformed);

            assertThat(result.isFailure()).as(malformed).isTrue();
            result.onFailure(cause -> assertThat(cause).isEqualTo(AetherNode.VoterBootstrapError.MALFORMED_GENESIS_VOTERS));
        }
        assertThat(AetherNode.parseGenesisVoters("c,b,a").unwrap()).isEqualTo(GENESIS);
    }

    /// A configured core outside a fresh genesis roster keeps core admission intent, so it can be voted in.
    @Test void bootstrapIdentities_includeConfiguredCoresOutsideTheVoterHistory() {
        assertThat(TopologyAssembly.bootstrapIdentities(Set.of(A, B, C), Set.of(A, B))).containsExactlyInAnyOrder(A, B, C);
        assertThat(TopologyAssembly.bootstrapIdentities(Set.of(A), Set.of(A, B))).containsExactlyInAnyOrder(A, B);
    }
}
