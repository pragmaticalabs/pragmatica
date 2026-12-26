// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.node.assembly;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.pragmatica.aether.deployment.membership.fsm.MembershipFsm;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.net.NodeInfo;
import org.pragmatica.dht.ConsistentHashRing;
import org.pragmatica.dht.DHTConfig;
import org.pragmatica.dht.DHTNode;
import org.pragmatica.dht.DHTTopologyListener;
import org.pragmatica.lang.io.TimeSpan;
import org.pragmatica.net.tcp.NodeAddress;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.pragmatica.dht.storage.MemoryStorageEngine.memoryStorageEngine;

/// #4457: what the DEPARTING edge does to the DHT ring depends on its cause. The real [MembershipFsm] drives the real
/// [DHTTopologyListener] through [MembershipAssembly#followDeparture], the call `membershipEdges` installs.
class DepartureCauseWiringTest {
    private static final NodeId SELF = new NodeId("core-self");
    private static final NodeId PEER = new NodeId("core-peer");
    private static final NodeId TARGET = new NodeId("core-target");
    private static final TimeSpan NEVER_IN_THIS_TEST = TimeSpan.timeSpan(60).seconds();
    private static final TimeSpan WITHDRAWN_SOON = TimeSpan.timeSpan(500).millis();

    private final ConsistentHashRing<NodeId> ring = ConsistentHashRing.consistentHashRing();
    private MembershipFsm membership;
    private DHTTopologyListener dht;

    @BeforeEach
    void seedMembersAndRing() {
        wire(MembershipFsm.membershipFsm());
    }

    private void wire(MembershipFsm fsm) {
        membership = fsm;
        List.of(SELF, PEER, TARGET).forEach(this::seed);
        dht = DHTTopologyListener.dhtTopologyListener(DHTNode.dhtNode(SELF, memoryStorageEngine(), ring, DHTConfig.DEFAULT));
        membership.onEnteredDeparting((node, cause) -> MembershipAssembly.followDeparture(dht, node, cause));
        membership.onDepartingRecovery(dht::onNodeRecovered);
    }

    @Test
    void drain_recordsTheDepartureAndKeepsTheNodeInTheRing() {
        membership.onDrainRequested(TARGET);

        assertThat(membership.memberStates()).containsEntry(TARGET, "Departing");
        assertThat(dht.isDeparting(TARGET)).as("its departure push is accepted").isTrue();
        assertThat(ring.nodes()).as("the leader keeps the replica set the other nodes use").contains(TARGET);
    }

    /// #4648: a sign of life does not undo an ordered drain, so the record stays with it.
    @Test
    void signOfLifeOfADrainingNode_keepsTheRecordAndTheRing() {
        membership.onDrainRequested(TARGET);
        membership.onSwimHealthy(TARGET, 2L);

        assertThat(membership.memberStates()).containsEntry(TARGET, "Departing");
        assertThat(dht.isDeparting(TARGET)).isTrue();
        assertThat(ring.nodes()).containsExactlyInAnyOrder(SELF, PEER, TARGET);
    }

    /// A drain its target never acknowledged is withdrawn when the departure timeout ends.
    @Test
    void withdrawnDrain_endsTheRecordAndLeavesTheRingAsItWas() {
        wire(MembershipFsm.membershipFsm(Long.MAX_VALUE, NEVER_IN_THIS_TEST, WITHDRAWN_SOON, NEVER_IN_THIS_TEST));

        membership.onDrainRequested(TARGET);
        assertThat(dht.isDeparting(TARGET)).as("instrument: the drain was recorded").isTrue();

        await().atMost(Duration.ofSeconds(10))
               .untilAsserted(() -> assertThat(membership.memberStates()).containsEntry(TARGET, "Member"));
        await().atMost(Duration.ofSeconds(10))
               .untilAsserted(() -> assertThat(dht.isDeparting(TARGET)).isFalse());
        assertThat(ring.nodes()).containsExactlyInAnyOrder(SELF, PEER, TARGET);
    }

    @Test
    void swimLeave_prunesTheRingAtOnce() {
        membership.onSwimDeparted(TARGET, 2L);

        assertThat(dht.isDeparting(TARGET)).isTrue();
        assertThat(ring.nodes()).containsExactlyInAnyOrder(SELF, PEER);
    }

    @Test
    void sustainedAbsence_prunesTheRingAtOnce() {
        membership.onSwimSuspect(TARGET, 2L);
        membership.onDownHysteresisMet(TARGET);

        assertThat(dht.isDeparting(TARGET)).isTrue();
        assertThat(ring.nodes()).containsExactlyInAnyOrder(SELF, PEER);
    }

    private void seed(NodeId node) {
        ring.addNode(node);
        membership.onMemberDescriptor(NodeInfo.nodeInfo(node,
                                                        NodeAddress.nodeAddress("localhost", 9100).unwrap(),
                                                        Map.of(NodeInfo.LABEL_ROLE, "core")));
        membership.seed(Set.of(node));
    }
}
