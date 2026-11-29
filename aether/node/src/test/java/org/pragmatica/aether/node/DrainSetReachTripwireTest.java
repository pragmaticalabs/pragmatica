// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.node;

import java.util.Set;

import org.junit.jupiter.api.Test;
import org.pragmatica.aether.node.health.HierarchyPeerPolicy;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.lang.Option;

import static org.assertj.core.api.Assertions.assertThat;

/// #3413 P10a, G11 (do workers receive the ping's view?): the two halves of today's reach rule that sit outside the collector,
/// pinned so that P10b cannot change who is pinged without these turning red. The ping the leader sends to a non-core peer is
/// pinned beside the dispatch, in `DrainCommandPlumbingTest` (aether-metrics). The facts are in
/// `oss/internal/s56/facts-i3413-p10a.md`, section G11.
///
/// Today a core pings its hierarchy's direct peers (cores and governors) and, beyond them, exactly the peers the leader's
/// registry has commanded to drain. So an ordinary worker receives the leader's ping only while it is itself a drain target,
/// and then it receives the whole global set. A worker that is not a target never sees the set from a core.
class DrainSetReachTripwireTest {
    private static final NodeId SELF = new NodeId("core-0");
    private static final Set<NodeId> CORES = Set.of(SELF, new NodeId("core-1"), new NodeId("core-2"));
    private static final NodeId GOVERNOR = new NodeId("governor-1");
    private static final NodeId WORKER = new NodeId("worker-1");

    /// A core's hierarchy view pings the other cores and the governors, not an ordinary worker (HPP:134-137, coreView).
    @Test
    void coreHierarchy_pingsCoresAndGovernors_notAnOrdinaryWorker() {
        var policy = HierarchyPeerPolicy.hierarchyPeerPolicy(SELF, false);

        policy.refresh(CORES, Set.of(GOVERNOR), Set.of(), Option.none(), Option.none(), CORES);

        assertThat(policy.shouldPing(new NodeId("core-1"))).as("a core peer").isTrue();
        assertThat(policy.shouldPing(GOVERNOR)).as("a governor").isTrue();
        assertThat(policy.shouldPing(WORKER)).as("an ordinary worker: only a drain command reaches it").isFalse();
    }

    /// The registry widens the eligibility: a peer the leader has commanded is pinged even when the hierarchy would not ping it
    /// (MA:719). This is the one path by which a worker target receives the drain set. The pin matches the source text of the
    /// assembly exactly once, like `ClusterSyncWiringTest`: it pins that the expression is present, not that it works. That a bystander
    /// peer is never pinged is pinned at behaviour level by `MemberPingRecipientTripwireTest` (the predicate of an assembled node).
    @Test
    void assembly_pingsACommandedPeerEvenWhenTheHierarchyDoesNotPingIt() {
        assertThat(AssemblySource.stripped()).containsOnlyOnce("metricsScheduler.setPingTargetEligibility(peer->hierarchyPeerPolicy.shouldPing(peer)||drainCommandRegistry.isDrainRequested(peer)||");
    }
}
