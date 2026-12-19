// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.ember;

import java.util.List;
import java.util.Set;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;
import java.util.stream.Collectors;

import org.pragmatica.aether.node.AetherNode;
import org.pragmatica.aether.slice.kvstore.AetherKey;
import org.pragmatica.cluster.state.kvstore.KVCommand;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.lang.io.TimeSpan;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import static org.assertj.core.api.Assertions.assertThat;
import static org.pragmatica.aether.ember.EmberCluster.emberCluster;

/// O-1219-R, C-RAB-R1 (2) must-fail, end to end: five cores, auto-heal off (no spare core can be provisioned), two
/// non-leader voters die abruptly. Once membership commits both deaths (the leader's drain ledger records their dead lives)
/// the core voter reconciler removes them one per command, with no replacement, down to three voters, all alive, and the
/// cluster keeps committing: a write after the shrink succeeds.
@PortBudget
class EmberDeadVoterShrinkTest {
    private static final int CLUSTER_SIZE = 5;
    private static final int SLOTS = 2 * CLUSTER_SIZE + 2;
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
    private static final TimeSpan SAVE_BOUND = TimeSpan.timeSpan(60).seconds();
    private static final long REPLICATION_BUDGET_MS = 30_000L;
    private EmberCluster cluster;

    @AfterEach
    void tearDown() {
        if (cluster != null) {
            cluster.stop().await(STOP_BOUND);
        }
    }

    @Test
    @Timeout(600)
    void twoDeadVotersAtFive_withNoSpareCore_shrinkToThreeLiveVoters_andTheClusterKeepsCommitting() {
        cluster = EmberTestPorts.startedCluster(PORTS,
                                                basePort -> emberCluster(CLUSTER_SIZE,
                                                                         basePort,
                                                                         basePort + MGMT_OFFSET,
                                                                         basePort + APP_HTTP_OFFSET,
                                                                         "dvs"),
                                                START_BOUND);
        awaitCondition("leader", 90_000L, () -> cluster.currentLeader().isPresent());
        var leaderId = cluster.currentLeader().unwrap();

        disableAutoHeal(leaderId);

        var killed = cluster.allNodes().stream().map(node -> node.self().id()).filter(id -> !id.equals(leaderId)).limit(2).toList();

        killed.forEach(id -> assertThat(cluster.blackhole(id).await(STOP_BOUND).isSuccess()).as("%s dies", id).isTrue());

        var survivors = cluster.allNodes().stream().filter(node -> !killed.contains(node.self().id())).toList();
        var survivorIds = survivors.stream().map(node -> node.self().id()).collect(Collectors.toUnmodifiableSet());

        awaitCondition(() -> "every survivor installs the 3 live voters " + survivorIds + "; rosters "
                             + survivors.stream().map(node -> node.self().id() + "=" + ids(EmberNodeReplacementTest.installedVoters(node))).toList(),
                       240_000L,
                       () -> survivors.stream().allMatch(node -> ids(EmberNodeReplacementTest.installedVoters(node)).equals(survivorIds)));

        var writer = survivors.stream().filter(AetherNode::isLeader).findFirst().orElse(survivors.getFirst());
        var committed = writer.<Object>apply(List.of(new KVCommand.Noop<AetherKey>(AetherKey.StreamPartitionOwnershipKey.streamPartitionOwnershipKey("dvs",
                                                                                                                                                  0))))
                              .await(TimeSpan.timeSpan(30).seconds());

        assertThat(committed.isSuccess()).as("3 live voters of 3: a write after the shrink commits; " + committed).isTrue();
    }

    private void disableAutoHeal(String leaderId) {
        var leader = cluster.allNodes().stream().filter(node -> node.self().id().equals(leaderId)).findFirst().orElseThrow();

        assertThat(leader.clusterTopologyManager()
                         .map(ctm -> AutoHealToggle.disable(() -> ctm.setAutoHealEnabled(false, "O-1219-R no spare core"), SAVE_BOUND, REPLICATION_BUDGET_MS))
                         .or("no cluster topology manager")).as("auto-heal off: no spare core is provisioned")
                                                            .isEqualTo(AutoHealToggle.DISABLED);
        awaitCondition("every node reads auto-heal disabled",
                       REPLICATION_BUDGET_MS,
                       () -> cluster.allNodes().stream().allMatch(node -> node.clusterTopologyManager().map(ctm -> !ctm.isAutoHealEnabled()).or(false)));
    }

    private static Set<String> ids(Set<NodeId> nodes) {
        return nodes.stream().map(NodeId::id).collect(Collectors.toUnmodifiableSet());
    }

    private static void awaitCondition(String what, long budgetMs, BooleanSupplier condition) {
        awaitCondition(() -> what, budgetMs, condition);
    }

    private static void awaitCondition(Supplier<String> what, long budgetMs, BooleanSupplier condition) {
        var deadline = System.currentTimeMillis() + budgetMs;

        while (System.currentTimeMillis() < deadline) {
            if (condition.getAsBoolean()) {
                return;
            }
            sleepQuietly(500L);
        }
        throw new AssertionError("timed out: " + what.get());
    }

    private static void sleepQuietly(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
