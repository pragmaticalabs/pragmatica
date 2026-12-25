/*
 *  Copyright (c) 2020-2025 Sergiy Yevtushenko.
 *
 *  Licensed under the Apache License, Version 2.0 (the "License");
 *  you may not use this file except in compliance with the License.
 *  You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 *  Unless required by applicable law or agreed to in writing, software
 *  distributed under the License is distributed on an "AS IS" BASIS,
 *  WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *  See the License for the specific language governing permissions and
 *  limitations under the License.
 */

package org.pragmatica.dht;

import org.junit.jupiter.api.Test;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.topology.MembershipDecision;
import org.pragmatica.hlc.HlcTimestamp;

import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.pragmatica.dht.ConsistentHashRing.consistentHashRing;
import static org.pragmatica.dht.DHTNode.dhtNode;
import static org.pragmatica.dht.DHTRebalancer.dhtRebalancer;
import static org.pragmatica.dht.storage.MemoryStorageEngine.memoryStorageEngine;

/// Verifies the seed-500 part-2 DEPARTING-edge ring prune ([`DHTTopologyListener#onNodeDeparting`]):
/// a node that left or stayed absent is pruned from the consistent-hash ring on entering the membership
/// DEPARTING state, ahead of the SWIM-driven `NodeRemoved` DEAD-edge, so its keys re-replicate to LIVE nodes.
/// The prune reuses the SAME ring-prune + rebalance as the DEAD edge and is strictly idempotent with it.
/// A commanded drain ([`DHTTopologyListener#onNodeDraining`]) is recorded only: the ring keeps the node until
/// the DEAD edge (#4457).
class DHTTopologyListenerDepartingTest {
    private static final NodeId LOCAL = new NodeId("local");
    private static final NodeId PEER_A = new NodeId("peer-a");
    private static final NodeId DEPARTING = new NodeId("departing");
    private static final NodeId WORKER = new NodeId("worker");

    private static byte[] key(String value) {
        return value.getBytes(StandardCharsets.UTF_8);
    }

    private static DHTNode threeNodeNode() {
        var ring = ConsistentHashRing.<NodeId>consistentHashRing();
        ring.addNode(LOCAL);
        ring.addNode(PEER_A);
        ring.addNode(DEPARTING);
        return dhtNode(LOCAL, memoryStorageEngine(), ring, DHTConfig.DEFAULT);
    }

    private static MembershipDecision.NodeRemoved nodeRemoved(NodeId nodeId) {
        return new MembershipDecision.NodeRemoved(nodeId, List.of(), 1L, HlcTimestamp.ZERO);
    }

    private static MembershipDecision.NodeJoined nodeJoined(NodeId nodeId) {
        return new MembershipDecision.NodeJoined(nodeId, List.of(), 1L, HlcTimestamp.ZERO);
    }

    /// The keys that hash onto the drainer in a 3-node, RF=3 ring: every key resolves to all three
    /// nodes, so the drainer is a replica of every key — proving the prune across the keyspace.
    private static boolean ringHoldsDepartingForAnyKey(DHTNode node) {
        for (int i = 0; i < 100; i++) {
            if (node.ring()
                    .nodesFor(key("k-" + i), 3)
                    .contains(DEPARTING)) {
                return true;
            }
        }
        return false;
    }

    @Test
    void onNodeDeparting_removesNodeFromRing_soNodesForNoLongerReturnsIt() {
        var node = threeNodeNode();
        var listener = DHTTopologyListener.dhtTopologyListener(node, dhtRebalancer(node, AcceptingNetwork.accepting((target, message) -> {}), DHTConfig.DEFAULT));
        assertThat(ringHoldsDepartingForAnyKey(node)).as("drainer is a replica before the prune").isTrue();

        listener.onNodeDeparting(DEPARTING);

        assertThat(node.ring().nodes()).doesNotContain(DEPARTING);
        assertThat(ringHoldsDepartingForAnyKey(node)).as("no key routes to the drainer after the prune").isFalse();
    }

    @Test
    void onNodeDeparting_leavesOtherNodesInRing_prunesOnlyTheDrainer() {
        var node = threeNodeNode();
        var listener = DHTTopologyListener.dhtTopologyListener(node, dhtRebalancer(node, AcceptingNetwork.accepting((target, message) -> {}), DHTConfig.DEFAULT));

        listener.onNodeDeparting(DEPARTING);

        assertThat(node.ring().nodes()).containsExactlyInAnyOrder(LOCAL, PEER_A);
    }

    @Test
    void onNodeDeparting_thenDeadEdgeForSameNode_isIdempotentNoOp() {
        var node = threeNodeNode();
        var listener = DHTTopologyListener.dhtTopologyListener(node, dhtRebalancer(node, AcceptingNetwork.accepting((target, message) -> {}), DHTConfig.DEFAULT));

        listener.onNodeDeparting(DEPARTING);
        var afterDeparting = node.ring().nodes();

        listener.onNodeRemoved(nodeRemoved(DEPARTING));

        assertThat(node.ring().nodes()).as("a later DEAD-edge prune for an already-departed node changes nothing")
                                       .isEqualTo(afterDeparting)
                                       .containsExactlyInAnyOrder(LOCAL, PEER_A);
    }

    @Test
    void onNodeDeparting_withoutRebalancer_stillPrunesRing() {
        var node = threeNodeNode();
        var listener = DHTTopologyListener.dhtTopologyListener(node);

        listener.onNodeDeparting(DEPARTING);

        assertThat(node.ring().nodes()).doesNotContain(DEPARTING);
    }

    @Test
    void onNodeRecovered_afterDepartingPrune_reAddsNodeToRing() {
        var node = threeNodeNode();
        var listener = DHTTopologyListener.dhtTopologyListener(node, dhtRebalancer(node, AcceptingNetwork.accepting((target, message) -> {}), DHTConfig.DEFAULT));

        listener.onNodeDeparting(DEPARTING);
        assertThat(node.ring().nodes()).as("pruned on DEPARTING").doesNotContain(DEPARTING);

        listener.onNodeRecovered(DEPARTING);

        assertThat(node.ring().nodes()).as("re-added on recovery — symmetry restored").containsExactlyInAnyOrder(LOCAL, PEER_A, DEPARTING);
        assertThat(ringHoldsDepartingForAnyKey(node)).as("the recovered node owns replicas again").isTrue();
    }

    @Test
    void onNodeRecovered_thenNodeJoinedForSameNode_isIdempotentNoOp() {
        var node = threeNodeNode();
        var listener = DHTTopologyListener.dhtTopologyListener(node, dhtRebalancer(node, AcceptingNetwork.accepting((target, message) -> {}), DHTConfig.DEFAULT));

        listener.onNodeDeparting(DEPARTING);
        listener.onNodeRecovered(DEPARTING);
        var afterRecovery = node.ring().nodes();

        listener.onNodeJoined(nodeJoined(DEPARTING));

        assertThat(node.ring().nodes()).as("a concurrent NodeJoined for an already-re-added node changes nothing")
                                       .isEqualTo(afterRecovery)
                                       .containsExactlyInAnyOrder(LOCAL, PEER_A, DEPARTING);
    }

    @Test
    void onNodeRecovered_alreadyPresent_isIdempotentNoOp() {
        var node = threeNodeNode();
        var listener = DHTTopologyListener.dhtTopologyListener(node);

        // DEPARTING is still in the ring (never pruned) — a stray recovery must not duplicate it.
        listener.onNodeRecovered(DEPARTING);

        assertThat(node.ring().nodes()).containsExactlyInAnyOrder(LOCAL, PEER_A, DEPARTING);
    }

    /// #3415: a node that was never on this ring (a worker) and goes DEPARTING then recovers leaves the ring unchanged. The
    /// recovery edge restores only what this listener pruned on the departing edge; a worker pruned nothing.
    @Test
    void onNodeRecovered_nonMemberDepartingThenRecovered_leavesRingUnchanged() {
        var node = threeNodeNode();
        var listener = DHTTopologyListener.dhtTopologyListener(node, dhtRebalancer(node, AcceptingNetwork.accepting((target, message) -> {}), DHTConfig.DEFAULT));

        listener.onNodeDeparting(WORKER);
        listener.onNodeRecovered(WORKER);

        assertThat(node.ring().nodes()).as("a worker's refuted drain must not put it on a core's ring")
                                       .containsExactlyInAnyOrder(LOCAL, PEER_A, DEPARTING);
    }

    /// #3415: a recovery with no departing edge seen here restores nothing, even for a node missing from the ring. The
    /// explicit path that puts a core member on the ring is its join: a member that reaches MEMBER for the first time
    /// through DEPARTING emits JOINED at the recovery (pinned in `MembershipFsmTest`), and `onNodeJoined` adds it.
    @Test
    void onNodeRecovered_withoutDepartingEdge_leavesRingUnchanged_joinAddsIt() {
        var ring = ConsistentHashRing.<NodeId>consistentHashRing();
        ring.addNode(LOCAL);
        ring.addNode(PEER_A);
        var node = dhtNode(LOCAL, memoryStorageEngine(), ring, DHTConfig.DEFAULT);
        var listener = DHTTopologyListener.dhtTopologyListener(node);

        listener.onNodeRecovered(DEPARTING);

        assertThat(node.ring().nodes()).as("nothing was pruned here, so the recovery restores nothing")
                                       .containsExactlyInAnyOrder(LOCAL, PEER_A);

        listener.onNodeJoined(nodeJoined(DEPARTING));

        assertThat(node.ring().nodes()).as("the join is the path that adds a member").containsExactlyInAnyOrder(LOCAL, PEER_A, DEPARTING);
    }

    /// #3415: a removal decision supersedes the departing prune: a later recovery of the same id does not resurrect it.
    /// (DEPARTING→DEAD→rejoin re-emits JOINED, so the join, not the recovery, puts a rejoined member back.)
    @Test
    void onNodeRecovered_afterPruneAndRemoval_leavesRingUnchanged() {
        var node = threeNodeNode();
        var listener = DHTTopologyListener.dhtTopologyListener(node);

        listener.onNodeDeparting(DEPARTING);
        listener.onNodeRemoved(nodeRemoved(DEPARTING));
        listener.onNodeRecovered(DEPARTING);

        assertThat(node.ring().nodes()).containsExactlyInAnyOrder(LOCAL, PEER_A);
    }

    /// #3415: the recovery edge consumes the pruned entry. After prune and recovery, a node lost from the ring by some
    /// other path and recovered again WITHOUT a new departing edge is not re-added; a full prune-die-recover cycle is.
    @Test
    void onNodeRecovered_secondRecoveryWithoutDepartingEdge_doesNotReAdd_fullCycleStillDoes() {
        var node = threeNodeNode();
        var listener = DHTTopologyListener.dhtTopologyListener(node);

        listener.onNodeDeparting(DEPARTING);
        listener.onNodeRecovered(DEPARTING);
        node.ring().removeNode(DEPARTING);
        listener.onNodeRecovered(DEPARTING);

        assertThat(node.ring().nodes()).as("the first recovery consumed the entry; no departing edge since")
                                       .containsExactlyInAnyOrder(LOCAL, PEER_A);

        node.ring().addNode(DEPARTING);
        listener.onNodeDeparting(DEPARTING);
        listener.onNodeRecovered(DEPARTING);

        assertThat(node.ring().nodes()).as("a complete departing-then-recovery cycle re-adds the node")
                                       .containsExactlyInAnyOrder(LOCAL, PEER_A, DEPARTING);
    }

    /// #1818 round 3: the listener remembers who entered DEPARTING, even after the DEAD edge prunes it — its
    /// departure push can land after the prune — and forgets it once it recovers or rejoins.
    @Test
    void isDeparting_fromTheDepartingEdge_throughRemoval_untilRecoveryOrRejoin() {
        var node = threeNodeNode();
        var listener = DHTTopologyListener.dhtTopologyListener(node);

        assertThat(listener.isDeparting(DEPARTING)).isFalse();

        listener.onNodeDeparting(DEPARTING);
        listener.onNodeRemoved(nodeRemoved(DEPARTING));

        assertThat(listener.isDeparting(DEPARTING)).as("still departing after the DEAD edge").isTrue();
        assertThat(listener.isDeparting(PEER_A)).isFalse();

        listener.onNodeRecovered(DEPARTING);

        assertThat(listener.isDeparting(DEPARTING)).as("a recovery ends the departure").isFalse();

        listener.onNodeDeparting(DEPARTING);
        listener.onNodeJoined(nodeJoined(DEPARTING));

        assertThat(listener.isDeparting(DEPARTING)).as("a rejoin ends the departure").isFalse();
    }

    /// #4457: the drained node still answers the other nodes, so the leader's ring keeps it until its removal.
    @Test
    void onNodeDraining_keepsTheNodeInTheRing_untilItIsRemoved() {
        var node = threeNodeNode();
        var listener = DHTTopologyListener.dhtTopologyListener(node);

        listener.onNodeDraining(DEPARTING);

        assertThat(node.ring().nodes()).as("a drain changes no ring").containsExactlyInAnyOrder(LOCAL, PEER_A, DEPARTING);
        assertThat(listener.isDeparting(DEPARTING)).as("its departure push is accepted").isTrue();

        listener.onNodeRemoved(nodeRemoved(DEPARTING));

        assertThat(node.ring().nodes()).as("the DEAD edge prunes it").containsExactlyInAnyOrder(LOCAL, PEER_A);
        assertThat(listener.isDeparting(DEPARTING)).as("a late push is still accepted").isTrue();
    }

    @Test
    void onNodeRecovered_afterDraining_endsTheRecord_ringUnchanged() {
        var node = threeNodeNode();
        var listener = DHTTopologyListener.dhtTopologyListener(node);

        listener.onNodeDraining(DEPARTING);
        listener.onNodeRecovered(DEPARTING);

        assertThat(listener.isDeparting(DEPARTING)).isFalse();
        assertThat(node.ring().nodes()).containsExactlyInAnyOrder(LOCAL, PEER_A, DEPARTING);
    }
}
