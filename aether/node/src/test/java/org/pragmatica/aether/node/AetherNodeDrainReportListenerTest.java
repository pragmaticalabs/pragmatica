// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.node;

import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.pragmatica.aether.deployment.membership.fsm.MembershipFsm;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.aether.node.assembly.DrainAssembly;

import static org.assertj.core.api.Assertions.assertThat;

/// #688: the DRAINING pong is the only production signal that a node is draining, and before this
/// pin it reached only the membership FSM (#1054's acknowledgement). The leader-side eviction loop
/// (`ClusterDeploymentState.startDrainEviction`) had no production entry — its `NodeDraining`
/// decision arm is never emitted. `DrainAssembly.drainReportListener` is what the pong fan is wired
/// with; this pins that it forwards the report to the eviction target (the new half) as well as the FSM.
class AetherNodeDrainReportListenerTest {
    @Test
    void drainReport_reachesTheEvictionTarget_andTheMembershipFsm() {
        var draining = NodeId.nodeId("drainee").unwrap();
        var reportedToEviction = new ArrayList<NodeId>();
        var fsm = MembershipFsm.membershipFsm();

        DrainAssembly.drainReportListener(fsm, _ -> {}, reportedToEviction::add).accept(draining);

        assertThat(reportedToEviction).as("#688: the report must start the leader-side eviction through its target")
                                      .containsExactly(draining);
        assertThat(fsm.memberDescriptor(draining).isPresent()).as("control: the FSM half is unchanged — a pong for "
                                                                  + "an id it has never observed creates no tracking")
                                                              .isFalse();
    }
}
