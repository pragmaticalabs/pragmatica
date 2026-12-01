// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.node.assembly;


import java.util.concurrent.atomic.AtomicInteger;

import org.pragmatica.cluster.state.kvstore.LeaderValue;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.lang.Option;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/// #3413 P11a: the drain ledger's committed core authority is the committed LeaderKey naming THIS node, while this node's leader manager
/// holds the leadership AND consensus is active here (`AetherNode` passes `leaderManager()::isLeader` and `clusterNode::isActive`). Each of
/// the three is a row of its own: a key naming another node, a node that does not hold the leadership, a node whose consensus is not active.
class DrainCommittedAuthorityTest {
    private static final NodeId SELF = NodeId.nodeId("authority-self").unwrap();
    private static final NodeId OTHER = NodeId.nodeId("authority-other").unwrap();

    /// Red when: any one of the three conditions is dropped, or the key is not compared with this node.
    @Test
    void authority_holdsOnlyWhenTheKeyNamesSelf_theNodeLeads_andConsensusIsActive() {
        assertThat(authority(SELF, true, true).isPresent()).as("all three hold").isTrue();
        assertThat(authority(OTHER, true, true).isEmpty()).as("the key names another node").isTrue();
        assertThat(authority(SELF, false, true).isEmpty()).as("the leader manager does not hold the leadership").isTrue();
        assertThat(authority(SELF, true, false).isEmpty()).as("consensus is not active here").isTrue();
        assertThat(authority(OTHER, false, false).isEmpty()).as("none holds").isTrue();
    }

    @Test
    void authority_withNoCommittedKey_isNone_andReadsNeitherCondition() {
        var reads = new AtomicInteger();
        var authority = DrainAssembly.committedCoreAuthority(Option.none(), SELF, () -> countedTrue(reads), () -> countedTrue(reads));

        assertThat(authority.isEmpty()).as("no committed key, no authority").isTrue();
        assertThat(reads.get()).as("the conditions are read only while the key names this node").isZero();
    }

    private static boolean countedTrue(AtomicInteger reads) {
        reads.incrementAndGet();
        return true;
    }

    private static Option<LeaderValue> authority(NodeId keyNames, boolean leads, boolean active) {
        return DrainAssembly.committedCoreAuthority(Option.some(LeaderValue.leaderValue(keyNames, 1L)), SELF, () -> leads, () -> active);
    }
}
