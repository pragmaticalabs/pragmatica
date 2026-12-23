// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.ember;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.IntStream;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.pragmatica.aether.node.storage.StorageIdentityLock;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.net.NodeInfo;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.io.TimeSpan;

import static org.assertj.core.api.Assertions.assertThat;

/// #3923: a node holds its stream volume from its construction on, so every node Ember constructed is stopped before Ember forgets it,
/// and a node whose volume is refused leaves nothing behind. Otherwise the next start on the same directories is refused.
@PortBudget
class EmberStorageClaimRestartTest {
    private static final int CLUSTER_SIZE = 3;
    private static final int SLOTS = 2 * CLUSTER_SIZE;
    private static final int MGMT_OFFSET = 40;
    private static final int APP_HTTP_OFFSET = 80;
    private static final EmberTestPorts.Block PORTS = new EmberTestPorts.Block(EmberTestPorts.POOL_FIRST, EmberTestPorts.POOL_LAST, EmberTestPorts.POOL_STEP, SLOTS, MGMT_OFFSET, APP_HTTP_OFFSET);
    private static final TimeSpan START_BOUND = TimeSpan.timeSpan(120).seconds();
    private static final TimeSpan STOP_BOUND = TimeSpan.timeSpan(60).seconds();
    private static final String PREFIX = "claim";
    private static final String OTHER_HOLDER = "another-node";

    @TempDir
    Path dataDir;

    private EmberCluster cluster;

    @AfterEach
    void tearDown() {
        if (cluster != null) {
            assertThat(outcomeOf(cluster.stop(), STOP_BOUND)).isEqualTo("success");
        }
    }

    @Test
    @Timeout(400)
    void stop_releasesTheVolumeOfAHeldBackNode_soTheNextStartGetsIt() {
        cluster = EmberTestPorts.startedCluster(PORTS,
                                                basePort -> StreamTripwireSupport.threeNodes(basePort, PREFIX, dataDir),
                                                held -> held.start(Set.of(node(3))),
                                                EmberCluster::stop,
                                                START_BOUND);
        assertThat(holdersOf(List.of(node(3)))).as("a held-back node holds its volume although it never started").containsExactly("held");

        assertThat(outcomeOf(cluster.stop(), STOP_BOUND)).isEqualTo("success");

        assertThat(holdersOf(allInitialNodes())).as("every volume after the stop").containsExactly("free", "free", "free");
        assertThat(outcomeOf(cluster.start(), START_BOUND)).as("the next start on the same directories").isEqualTo("success");
        assertThat(cluster.allNodes()).hasSize(CLUSTER_SIZE);
    }

    @Test
    @Timeout(400)
    void start_refusedAVolume_failsThroughItsPromise_andStopsTheNodesItConstructed() {
        cluster = StreamTripwireSupport.threeNodes(EmberTestPorts.freeBase(PORTS), PREFIX, dataDir);
        var other = heldByAnother(node(3));

        assertThat(outcomeOf(cluster.start(Set.of(node(1))), START_BOUND)).as("the start's own failure").contains(OTHER_HOLDER);

        assertThat(cluster.allNodes()).isEmpty();
        assertThat(cluster.getNodeInfos()).isEmpty();
        assertThat(cluster.lastStartFailure().unwrap().toString()).as("the failure report names the refused node").contains(node(3));
        assertThat(holdersOf(List.of(node(1), node(2)))).as("the held-back and the started node gave their volumes up").containsExactly("free", "free");

        other.release();
        assertThat(outcomeOf(cluster.start(), START_BOUND)).as("the next start on the same directories").isEqualTo("success");
    }

    /// More refusals than the cluster has free slots: a refusal that kept its slot would exhaust the pool and change the answer.
    @Test
    @Timeout(400)
    void addNode_refusedItsVolume_failsThroughItsPromise_andLeavesNoPeerAndNoLostSlot() {
        cluster = EmberTestPorts.startedCluster(PORTS,
                                                basePort -> StreamTripwireSupport.threeNodes(basePort, PREFIX, dataDir),
                                                START_BOUND);
        var other = heldByAnother(node(4));

        for (int refusal = 1; refusal <= SLOTS - CLUSTER_SIZE + 1; refusal++) {
            assertThat(outcomeOf(cluster.addCoreNode(node(4)), START_BOUND)).as("refusal %d", refusal).contains(OTHER_HOLDER);
            assertThat(cluster.getNodeInfos().stream().map(NodeInfo::id).map(NodeId::id)).as("the peers after refusal %d", refusal)
                                                                                         .containsExactlyInAnyOrder(node(1), node(2), node(3));
            assertThat(keysOf("instanceTags")).as("instance tags after refusal %d", refusal).isNotEmpty().allMatch(id -> !node(4).equals(id));
        }

        other.release();
        assertThat(outcomeOf(cluster.addCoreNode(node(4)), START_BOUND)).as("the same node once its volume is free").isEqualTo("success");
        assertThat(cluster.allNodes()).hasSize(CLUSTER_SIZE + 1);
    }

    private static String node(int number) {
        return PREFIX + "-" + number;
    }

    private static List<String> allInitialNodes() {
        return IntStream.rangeClosed(1, CLUSTER_SIZE).mapToObj(EmberStorageClaimRestartTest::node).toList();
    }

    private StorageIdentityLock heldByAnother(String nodeId) {
        return claimed(nodeId).unwrap();
    }

    /// For each node's volume, whether another holder can take it now: "free" or "held". A taken probe is given back at once.
    private List<String> holdersOf(List<String> nodeIds) {
        return nodeIds.stream()
                      .map(this::claimed)
                      .map(claim -> claim.onSuccess(StorageIdentityLock::release).fold(_ -> "held", _ -> "free"))
                      .toList();
    }

    private Result<StorageIdentityLock> claimed(String nodeId) {
        return StorageIdentityLock.acquire(dataDir.resolve(nodeId).resolve("stream-segments"), OTHER_HOLDER);
    }

    /// The node ids in one of the cluster's private registries, read as `EmberSelfDrainSlotReleaseTest` does.
    private Set<?> keysOf(String registry) {
        try {
            var field = EmberCluster.class.getDeclaredField(registry);

            field.setAccessible(true);

            return ((Map<?, ?>) field.get(cluster)).keySet();
        } catch (ReflectiveOperationException e) {
            throw new AssertionError("cannot read " + registry, e);
        }
    }

    private static <T> String outcomeOf(Promise<T> promise, TimeSpan bound) {
        return promise.await(bound).fold(Cause::message, _ -> "success");
    }
}
