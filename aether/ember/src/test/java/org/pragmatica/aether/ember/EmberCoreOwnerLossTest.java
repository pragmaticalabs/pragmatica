// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.ember;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

import org.pragmatica.aether.node.AetherNode;
import org.pragmatica.aether.slice.kvstore.AetherKey.DhtPartitionOwnershipKey;
import org.pragmatica.aether.slice.kvstore.AetherValue.DhtPartitionOwnershipValue;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.io.TimeSpan;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import static org.pragmatica.aether.ember.EmberCluster.emberCluster;
import static org.assertj.core.api.Assertions.assertThat;


/// #1655 — the node that is both the DHT core owner and the leader dies, and the committed `core` ownership record must
/// come to name a live node.
///
/// Bound: SWIM probes one peer per second and holds it in SUSPECT for 10 s scaled by `max(1, ln(N + 1))` (about 18 s at
/// five nodes), membership departs the node after the 15 s split timeout, and the leader rewrites the record on that
/// decision. That is under 40 s; 90 s leaves room for the leader election and a loaded host.
@PortBudget
class EmberCoreOwnerLossTest {
    private static final int CLUSTER_SIZE = 5;
    private static final int SLOTS = 2 * CLUSTER_SIZE;
    private static final int MGMT_OFFSET = 40;
    private static final int APP_HTTP_OFFSET = 80;

    private static final EmberTestPorts.Block PORTS = new EmberTestPorts.Block(EmberTestPorts.POOL_FIRST,
                                                                               EmberTestPorts.POOL_LAST,
                                                                               EmberTestPorts.POOL_STEP,
                                                                               SLOTS,
                                                                               MGMT_OFFSET,
                                                                               APP_HTTP_OFFSET);

    private static final TimeSpan START_BOUND = TimeSpan.timeSpan(180).seconds();
    private static final TimeSpan STOP_BOUND = TimeSpan.timeSpan(60).seconds();
    private static final long OWNING_LEADER_BOUND_MS = 90_000L;
    private static final long REWRITE_BOUND_MS = 90_000L;
    private static final long POLL_MS = 500L;

    @TempDir
    Path dataDir;

    private EmberCluster cluster;

    @AfterEach
    void tearDown() {
        if (cluster != null) {
            assertThat(cluster.stop().await(STOP_BOUND).fold(Cause::message, _ -> "stopped")).isEqualTo("stopped");
        }
    }

    @Test
    @Timeout(600)
    void leaderThatOwnsTheCorePartition_dies_committedRecordNamesALiveNode() {
        cluster = EmberTestPorts.startedCluster(PORTS, this::fiveNodes, START_BOUND);
        var leaderId = awaitLeaderOwningTheCorePartition();

        assertThat(cluster.killNode(leaderId).await(STOP_BOUND).fold(Cause::message, _ -> "killed")).as("kill owner-leader %s",
                                                                                                        leaderId)
                  .isEqualTo("killed");
        awaitEveryRecordNamesALiveNode(leaderId);
    }

    private EmberCluster fiveNodes(int basePort) {
        var built = emberCluster(CLUSTER_SIZE, basePort, basePort + MGMT_OFFSET, basePort + APP_HTTP_OFFSET, "coreloss");

        built.withDataBaseDir(dataDir);

        return built;
    }

    /// The precondition of the case: every node holds a committed (not provisional) record naming the current leader.
    private String awaitLeaderOwningTheCorePartition() {
        var deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(OWNING_LEADER_BOUND_MS);

        while (System.nanoTime() < deadline) {
            var leader = cluster.currentLeader();

            if (leader.filter(this::everyNodeRecordsAsCommittedOwner).isPresent()) {
                return leader.unwrap();
            }

            sleepQuietly();
        }

        throw new AssertionError("no leader that also owns the core partition: " + view());
    }

    private boolean everyNodeRecordsAsCommittedOwner(String leaderId) {
        return cluster.allNodes()
                      .stream()
                      .allMatch(node -> record(node).filter(value -> value.ownerEpoch()
                                                                          .mintable()
                                                                          .isSuccess())
                                              .filter(value -> value.ownerNodeId()
                                                                    .id()
                                                                    .equals(leaderId))
                                              .isPresent());
    }

    private void awaitEveryRecordNamesALiveNode(String deadId) {
        var killedAt = System.nanoTime();
        var deadline = killedAt + TimeUnit.MILLISECONDS.toNanos(REWRITE_BOUND_MS);
        var trace = new ArrayList<String>();
        var last = "";

        while (System.nanoTime() < deadline) {
            var current = view();

            if (!current.equals(last)) {
                trace.add(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - killedAt) + " ms: " + current);
                last = current;
            }

            if (everyRecordNamesALiveNode(deadId)) {
                System.out.println("core ownership after killing " + deadId + ": " + trace);

                return;
            }

            sleepQuietly();
        }

        throw new AssertionError("the core record still does not name a live node " + REWRITE_BOUND_MS
                                + " ms after the owner-leader " + deadId
                                + " was killed: " + trace);
    }

    private boolean everyRecordNamesALiveNode(String deadId) {
        var live = liveIds();

        return ! live.contains(deadId) && cluster.allNodes()
                                                 .stream()
                                                 .allMatch(node -> record(node).filter(value -> live.contains(value.ownerNodeId()
                                                                                                                   .id()))
                                                                         .isPresent());
    }

    private List<String> liveIds() {
        return cluster.allNodes()
                      .stream()
                      .map(node -> node.self()
                                       .id())
                      .toList();
    }

    private String view() {
        return "leader=" + cluster.currentLeader()
                                  .or("none")
             + " " + cluster.allNodes()
                            .stream()
                            .map(EmberCoreOwnerLossTest::viewOf)
                            .sorted()
                            .collect(Collectors.joining(", "));
    }

    private static String viewOf(AetherNode node) {
        var owner = record(node).map(value -> value.ownerNodeId()
                                                   .id() + "@" + value.ownershipTerm()).or("absent");
        var peers = node.connectedPeerIds().stream().map(peer -> peer.id()).sorted().toList();

        return node.self()
                   .id() + "{owner=" + owner + " peers=" + peers + "}";
    }

    private static Option<DhtPartitionOwnershipValue> record(AetherNode node) {
        return node.kvStore()
                   .getTyped(DhtPartitionOwnershipKey.dhtPartitionOwnershipKey("core"),
                             DhtPartitionOwnershipValue.class);
    }

    private static void sleepQuietly() {
        try {
            Thread.sleep(POLL_MS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();

            throw new AssertionError("interrupted while polling", e);
        }
    }
}
