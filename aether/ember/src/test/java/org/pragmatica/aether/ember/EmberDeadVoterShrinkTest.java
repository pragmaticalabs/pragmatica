// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.ember;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import org.pragmatica.aether.deployment.cluster.HierarchyStateWriter;
import org.pragmatica.aether.node.AetherNode;
import org.pragmatica.aether.slice.kvstore.AetherKey;
import org.pragmatica.cluster.state.kvstore.KVCommand;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.io.TimeSpan;
import org.pragmatica.testing.PollUntil;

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
        PollUntil.pollUntil(() -> cluster.currentLeader().isPresent(), Boolean::booleanValue, Duration.ofSeconds(90)).assertMet("a leader is elected");

        disableAutoHeal();

        var leaderId = cluster.currentLeader().unwrap();
        var killed = cluster.allNodes().stream().map(node -> node.self().id()).filter(id -> !id.equals(leaderId)).limit(2).toList();

        killed.forEach(id -> assertThat(cluster.blackhole(id).await(STOP_BOUND).isSuccess()).as("%s dies", id).isTrue());

        var survivors = cluster.allNodes().stream().filter(node -> !killed.contains(node.self().id())).toList();
        var survivorIds = survivors.stream().map(node -> node.self().id()).collect(Collectors.toUnmodifiableSet());

        PollUntil.pollUntil(() -> rosters(survivors), rosters -> rosters.values().stream().allMatch(survivorIds::equals), Duration.ofSeconds(240))
                 .assertMet("every survivor installs the 3 live voters " + survivorIds);

        var writer = survivors.stream().filter(AetherNode::isLeader).findFirst().orElse(survivors.getFirst());
        var committed = writer.<Object>apply(List.of(new KVCommand.Noop<AetherKey>(AetherKey.StreamPartitionOwnershipKey.streamPartitionOwnershipKey("dvs",
                                                                                                                                                  0))))
                              .await(TimeSpan.timeSpan(30).seconds());

        assertThat(committed.isSuccess()).as("3 live voters of 3: a write after the shrink commits; " + committed).isTrue();
    }

    /// The leader is re-resolved on each attempt: a claimant seconds old can answer INACTIVE until its topology manager activates, and a leader replaced
    /// meanwhile is not the node to ask (#4244).
    private void disableAutoHeal() {
        assertThat(AutoHealToggle.disable(this::disableOnCurrentLeader, SAVE_BOUND, REPLICATION_BUDGET_MS)).as("auto-heal off: no spare core is provisioned")
                                                                                                           .isEqualTo(AutoHealToggle.DISABLED);
        PollUntil.pollUntil(() -> cluster.allNodes().stream().allMatch(EmberDeadVoterShrinkTest::autoHealDisabled),
                            Boolean::booleanValue,
                            Duration.ofMillis(REPLICATION_BUDGET_MS))
                 .assertMet("every node reads auto-heal disabled");
    }

    private Promise<Boolean> disableOnCurrentLeader() {
        return cluster.allNodes()
                      .stream()
                      .filter(AetherNode::isLeader)
                      .findFirst()
                      .map(node -> node.clusterTopologyManager()
                                       .fold(() -> HierarchyStateWriter.Refusal.INACTIVE.<Boolean>promise(),
                                             ctm -> ctm.setAutoHealEnabled(false, "O-1219-R no spare core")))
                      .orElseGet(() -> HierarchyStateWriter.Refusal.INACTIVE.<Boolean>promise());
    }

    private static boolean autoHealDisabled(AetherNode node) {
        return node.clusterTopologyManager().map(ctm -> !ctm.isAutoHealEnabled()).or(false);
    }

    private static Map<String, Set<String>> rosters(List<AetherNode> nodes) {
        return nodes.stream().collect(Collectors.toUnmodifiableMap(node -> node.self().id(), node -> ids(EmberNodeReplacementTest.installedVoters(node))));
    }

    private static Set<String> ids(Set<NodeId> nodes) {
        return nodes.stream().map(NodeId::id).collect(Collectors.toUnmodifiableSet());
    }
}
