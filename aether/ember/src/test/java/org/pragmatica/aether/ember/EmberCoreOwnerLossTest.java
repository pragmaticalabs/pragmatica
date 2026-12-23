// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.ember;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;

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
import static org.pragmatica.testing.PollUntil.pollUntil;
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
    private static final Duration OWNING_LEADER_BOUND = Duration.ofSeconds(90);
    private static final Duration REWRITE_BOUND = Duration.ofSeconds(90);
    private static final Duration POLL_INTERVAL = Duration.ofMillis(250);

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
        var report = pollUntil(this::snapshot, Snapshot::leaderOwnsEveryRecord, OWNING_LEADER_BOUND, POLL_INTERVAL);

        return report.assertMet("a leader that also owns the core partition")
                     .finalValue()
                     .leader()
                     .unwrap();
    }

    private void awaitEveryRecordNamesALiveNode(String deadId) {
        var what = "every surviving node's core record names a live node after " + deadId + " was killed";
        var report = pollUntil(this::snapshot,
                               snapshot -> snapshot.everyRecordNamesALiveNode(deadId),
                               REWRITE_BOUND,
                               POLL_INTERVAL).assertMet(what);

        System.out.println(report.describe(what));
    }

    private Snapshot snapshot() {
        var nodes = cluster.allNodes();

        return new Snapshot(cluster.currentLeader(),
                            nodes.stream().map(node -> node.self()
                                                           .id()).toList(),
                            nodes.stream().map(EmberCoreOwnerLossTest::committedOwner).toList());
    }

    private static Option<String> committedOwner(AetherNode node) {
        return node.kvStore()
                   .getTyped(DhtPartitionOwnershipKey.dhtPartitionOwnershipKey("core"),
                             DhtPartitionOwnershipValue.class)
                   .filter(value -> value.ownerEpoch()
                                         .mintable()
                                         .isSuccess())
                   .map(value -> value.ownerNodeId()
                                      .id());
    }

    /// One look at the running nodes: `committedOwners` holds, per node of `live`, the owner its record names.
    private record Snapshot(Option<String> leader, List<String> live, List<Option<String>> committedOwners) {
        boolean leaderOwnsEveryRecord() {
            return leader.isPresent() && committedOwners.stream()
                                                        .allMatch(leader::equals);
        }

        boolean everyRecordNamesALiveNode(String deadId) {
            return ! live.contains(deadId) && committedOwners.stream()
                                                             .allMatch(owner -> owner.filter(live::contains)
                                                                                     .isPresent());
        }
    }
}
