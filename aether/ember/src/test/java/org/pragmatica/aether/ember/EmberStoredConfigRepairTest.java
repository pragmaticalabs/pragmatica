// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.ember;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.BooleanSupplier;

import org.pragmatica.aether.node.AetherNode;
import org.pragmatica.aether.slice.kvstore.AetherKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.ActivationDirectiveKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.ClusterConfigKey;
import org.pragmatica.aether.slice.kvstore.AetherValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.ActivationDirectiveValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.ClusterConfigValue;
import org.pragmatica.cluster.state.kvstore.KVCommand;
import org.pragmatica.cluster.state.kvstore.LeaderKey;
import org.pragmatica.cluster.state.kvstore.LeaderValue;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.net.NodeInfo;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.io.TimeSpan;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import static org.pragmatica.aether.ember.EmberCluster.emberCluster;
import static org.pragmatica.testing.PollUntil.pollUntil;
import static org.assertj.core.api.Assertions.assertThat;


/// #4398: a worker that joins while the stored cluster configuration cannot be read, and whose leader is gone before the repair, on a real
/// cluster. The pending join is the memory of the leader that saw it, so the FSM tests alone cannot tell whether the next leader learns of the
/// worker again: the node's admission probe is not part of them. Here it is.
///
/// Five cores, because two leaders are stopped and three voters have to remain. The first one is stopped so that the leader the worker joins
/// under has seen no readable text: it knows no community policy and gives no directive.
@PortBudget
class EmberStoredConfigRepairTest {
    private static final int CORES = 5;
    private static final int SLOTS = CORES + 3;
    private static final int MGMT_OFFSET = 40;
    private static final int APP_OFFSET = 80;

    private static final EmberTestPorts.Block PORTS = new EmberTestPorts.Block(EmberTestPorts.POOL_FIRST,
                                                                               EmberTestPorts.POOL_LAST,
                                                                               EmberTestPorts.POOL_STEP,
                                                                               SLOTS,
                                                                               MGMT_OFFSET,
                                                                               APP_OFFSET);

    private static final TimeSpan START_BOUND = TimeSpan.timeSpan(180).seconds();
    private static final TimeSpan STOP_BOUND = TimeSpan.timeSpan(60).seconds();
    private static final TimeSpan APPLY_BOUND = TimeSpan.timeSpan(30).seconds();
    private static final Duration WAIT_BOUND = Duration.ofSeconds(150);
    private static final Duration UNPLACED_WINDOW = Duration.ofSeconds(10);
    private static final Duration POLL_INTERVAL = Duration.ofMillis(250);
    private static final String BROKEN = "[cluster";

    private static final String READABLE = """
        config_version = "1.0.0"
        [cluster]
        name = "repair"
        version = "1.0.0"
        [source.eu]
        type = "forge"
        [source.eu.worker]
        count = 1
        [community_policy]
        viability_floor = 1
        allow_below_rf = true
        """;

    private EmberCluster cluster;

    @AfterEach
    void tearDown() {
        if (cluster != null) {
            cluster.stop().await(STOP_BOUND);
        }
    }

    /// Red when: a worker that joined under the earlier leader stays without a community after the repair, that is, no input brings its join
    /// to the leader that can place it.
    @Test
    @Timeout(900)
    void workerJoinedWhileTheConfigWasUnreadable_leaderChangesBeforeTheRepair_isPlacedAfterIt() {
        cluster = EmberTestPorts.startedCluster(PORTS,
                                                candidate -> {
                                                    var started = emberCluster(CORES,
                                                                               candidate,
                                                                               candidate + MGMT_OFFSET,
                                                                               candidate + APP_OFFSET,
                                                                               "scr");

                                                    started.withRaisedSwimTimeouts();

                                                    return started;
                                                },
                                                START_BOUND);
        await("a leader is elected and the core cap is committed",
              () -> cluster.currentLeader()
                           .isPresent() && committedConfig().isPresent());
        commitText(BROKEN);
        stopLeader();
        var worker = joinWorker();

        await("the leader counts the worker", () -> leaderCounts(worker));
        staysUnplaced("under the leader it joined", worker);
        stopLeader();
        await("the next leader counts the worker", () -> leaderCounts(worker));
        staysUnplaced("under the next leader, before the repair", worker);
        commitText(READABLE);
        await("the worker is placed after the repair", () -> communityOf(worker).isPresent());
        assertThat(communityOf(worker)).isEqualTo(Option.some("eu-w-0"));
    }

    private NodeId joinWorker() {
        var added = cluster.addNode(Map.of(NodeInfo.LABEL_ROLE, "worker", NodeInfo.LABEL_SOURCE, "eu"))
                           .await(START_BOUND);

        assertThat(added.isSuccess()).as("the worker starts").isTrue();

        return new NodeId(added.unwrap().id());
    }

    private void stopLeader() {
        var old = cluster.currentLeader().unwrap();

        assertThat(cluster.killNode(old).await(STOP_BOUND).isSuccess()).as("the leader %s stops", old).isTrue();
        await("another leader than " + old + " is in charge",
              () -> inCharge().filter(id -> !id.equals(old))
                            .isPresent());
    }

    /// The leader whose own store names it: only then does it accept a leader transaction.
    private Option<String> inCharge() {
        return cluster.currentLeader()
                      .filter(id -> cluster.getNode(id)
                                           .flatMap(node -> node.kvStore()
                                                                .getTyped(LeaderKey.INSTANCE, LeaderValue.class))
                                           .filter(value -> value.leader()
                                                                 .id()
                                                                 .equals(id))
                                           .isPresent());
    }

    private boolean leaderCounts(NodeId worker) {
        return cluster.currentLeader()
                      .flatMap(cluster::getNode)
                      .filter(node -> node.membershipFsm()
                                          .countedMembers()
                                          .contains(worker))
                      .isPresent();
    }

    private void staysUnplaced(String when, NodeId worker) {
        var report = pollUntil(() -> communityOf(worker), Option::isPresent, UNPLACED_WINDOW, POLL_INTERVAL);

        assertThat(report.met()).as("control: no community is known, %s: %s",
                                    when,
                                    report.describe("a community"))
                  .isFalse();
    }

    /// Writes the cluster config again as the leader does, with `toml` as its text and every other field as it was.
    private void commitText(String toml) {
        var before = committedConfig().unwrap();
        var value = new ClusterConfigValue(Option.some(toml),
                                           before.clusterName(),
                                           before.version(),
                                           before.desiredTopology(),
                                           before.coreMin(),
                                           before.coreMax(),
                                           before.deploymentType(),
                                           before.configVersion() + 1,
                                           System.currentTimeMillis());

        commit(leader(), ClusterConfigKey.CURRENT, Option.some(before), Option.some(value));
    }

    private void commit(AetherNode node,
                        AetherKey key,
                        Option<? extends AetherValue> expected,
                        Option<? extends AetherValue> replacement) {
        var id = UUID.randomUUID().toString();
        var authority = node.kvStore().getTyped(LeaderKey.INSTANCE, LeaderValue.class).unwrap();
        var transaction = new KVCommand.LeaderTransaction<AetherKey, AetherValue>(key,
                                                                                  id,
                                                                                  authority,
                                                                                  List.of(),
                                                                                  List.of(new KVCommand.Mutation<AetherKey, AetherValue>(key,
                                                                                                                                         expected.map(value -> (AetherValue) value),
                                                                                                                                         replacement.map(value -> (AetherValue) value))));
        var results = node.<Object> apply(List.of(transaction)).await(APPLY_BOUND).unwrap();

        assertThat(results).as("the leader transaction on %s is accepted",
                               key.asString())
                  .anyMatch(outcome -> outcome instanceof KVCommand.TransactionResult accepted
                                       && accepted.transactionId()
                                                  .equals(id)
                                       && accepted.accepted());
    }

    private Option<ClusterConfigValue> committedConfig() {
        return cluster.currentLeader()
                      .flatMap(cluster::getNode)
                      .flatMap(node -> node.kvStore()
                                           .getTyped(ClusterConfigKey.CURRENT, ClusterConfigValue.class));
    }

    private Option<String> communityOf(NodeId worker) {
        return leader().kvStore()
                     .getTyped(new ActivationDirectiveKey(worker),
                               ActivationDirectiveValue.class)
                     .map(ActivationDirectiveValue::communityId)
                     .filter(id -> !id.isBlank());
    }

    private AetherNode leader() {
        return cluster.currentLeader()
                      .flatMap(cluster::getNode)
                      .unwrap();
    }

    private static void await(String what, BooleanSupplier condition) {
        pollUntil(condition::getAsBoolean, Boolean::booleanValue, WAIT_BOUND, POLL_INTERVAL).assertMet(what);
    }
}
