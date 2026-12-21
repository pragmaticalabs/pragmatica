// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.ember;

import java.util.Map;
import java.util.Set;
import java.util.function.BooleanSupplier;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import org.pragmatica.aether.node.AetherNode;
import org.pragmatica.aether.slice.kvstore.AetherKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.NodeRecordKey;
import org.pragmatica.aether.slice.kvstore.AetherValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.NodeRecordValue;
import org.pragmatica.aether.slice.kvstore.BootToken;
import org.pragmatica.aether.slice.kvstore.NodePhase;
import org.pragmatica.aether.slice.kvstore.NodeRecordRole;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.io.TimeSpan;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import static org.pragmatica.aether.ember.EmberCluster.emberCluster;
import static org.pragmatica.lang.Option.none;
import static org.pragmatica.lang.Option.some;
import static org.assertj.core.api.Assertions.assertThat;

/// C-W1-GENESIS (#4268), lane L7-0 acceptance through the production entry point: a fresh core cluster, with no hand-seeded membership
/// record, commits one `ACTIVE` voter record per member of the installed Rabia epoch-0 roster, and nothing else, so the committed leader
/// (a roster member) satisfies `leaderReady()` (`LeaderReady == leader \in CommittedVoters(rec)`). The roster reaches the leader's
/// cluster FSM through `SeamPoller` from `RabiaNode.voterConfiguration()`, and the boot tokens through `AdmissionSeam`/`BootTokens`.
@PortBudget
class EmberMembershipGenesisTest {
    private static final int NODES = 3;
    private static final int MGMT_OFFSET = 40;
    private static final int APP_HTTP_OFFSET = 80;
    private static final EmberTestPorts.Block PORTS = new EmberTestPorts.Block(EmberTestPorts.POOL_FIRST,
                                                                                EmberTestPorts.POOL_LAST,
                                                                                EmberTestPorts.POOL_STEP,
                                                                                NODES,
                                                                                MGMT_OFFSET,
                                                                                APP_HTTP_OFFSET);
    private static final TimeSpan START_BOUND = TimeSpan.timeSpan(120).seconds();
    private static final TimeSpan STOP_BOUND = TimeSpan.timeSpan(60).seconds();
    private static final long POLL_INTERVAL_MS = 250L;
    /// 90 s: the activation attempt, a seams refresh (5 s) or the 30 s tick each retry genesis; three ticks is the margin.
    private static final int GENESIS_POLLS = 360;

    private Option<EmberCluster> cluster = none();

    @AfterEach
    void tearDown() {
        cluster.onPresent(EmberMembershipGenesisTest::stopWithinBound);
    }

    @Test
    @Timeout(300)
    void freshCoreCluster_commitsActiveVoterRecordsForExactlyTheEpochZeroRoster() {
        var running = EmberTestPorts.startedCluster(PORTS,
                                                    basePort -> emberCluster(NODES,
                                                                             basePort,
                                                                             basePort + MGMT_OFFSET,
                                                                             basePort + APP_HTTP_OFFSET,
                                                                             "genesis"),
                                                    START_BOUND);

        cluster = some(running);
        var genesisSeen = poll(() -> genesisCommittedOnEveryNode(running));

        assertThat(genesisSeen).as("every node's KV holds an ACTIVE voter record for exactly the installed roster within %d polls of %d ms: %s",
                                   GENESIS_POLLS,
                                   POLL_INTERVAL_MS,
                                   describe(running))
                               .isTrue();

        var roster = rosterOf(running.allNodes().getFirst());

        assertThat(running.allNodes()).allSatisfy(node -> assertThat(node.voterReconfigurationStatus()
                                                                         .installedEpoch()).as("the roster is Rabia's epoch 0 on %s",
                                                                                               node.self())
                                                                                           .isEqualTo(some(0L)));
        assertThat(roster).as("the roster is the full core set (GenesisMode full)")
                          .hasSize(NODES);
        var rosterIds = roster.stream()
                              .map(NodeId::id)
                              .collect(Collectors.toUnmodifiableSet());

        assertThat(running.currentLeader()
                          .map(rosterIds::contains)).as("leaderReady(): the committed leader is a committed voter")
                                                    .isEqualTo(some(true));
        assertThat(records(running.allNodes().getFirst()).entrySet()).allSatisfy(entry -> assertThat(entry.getValue()).as("the genesis row of %s",
                                                                                                                         entry.getKey())
                                                                                                                     .satisfies(EmberMembershipGenesisTest::isGenesisRow));
    }

    private static void isGenesisRow(NodeRecordValue value) {
        assertThat(value.recordEpoch()).isEqualTo(1L);
        assertThat(value.phase()).isEqualTo(NodePhase.ACTIVE);
        assertThat(value.role()).isEqualTo(NodeRecordRole.CORE);
        assertThat(value.bootToken()
                        .map(BootToken::value)
                        .filter(token -> token != 0L)
                        .isPresent()).as("a live boot token")
                                     .isTrue();
        assertThat(value.communityId()).isEqualTo(none());
        assertThat(value.storageId()).isEqualTo(none());
        assertThat(value.placement()).isEqualTo(none());
        assertThat(value.drain()).isEqualTo(none());
        assertThat(value.drainOutcome()).isEqualTo(none());
        assertThat(value.replacedBy()).isEqualTo(none());
        assertThat(value.freedAtMs()).isEqualTo(none());
    }

    private static boolean genesisCommittedOnEveryNode(EmberCluster running) {
        return running.allNodes()
                      .stream()
                      .allMatch(EmberMembershipGenesisTest::holdsGenesis);
    }

    private static boolean holdsGenesis(AetherNode node) {
        var roster = rosterOf(node);

        return roster.size() == NODES && records(node).keySet()
                                                      .equals(roster) && records(node).values()
                                                                                      .stream()
                                                                                      .allMatch(value -> value.phase() == NodePhase.ACTIVE);
    }

    /// The installed Rabia roster this node reports (`AetherNode.coreNodeIds()` is `installedVoterIds` on a core).
    private static Set<NodeId> rosterOf(AetherNode node) {
        return Set.copyOf(node.coreNodeIds());
    }

    private static Map<NodeId, NodeRecordValue> records(AetherNode node) {
        return node.kvStore()
                   .snapshot()
                   .entrySet()
                   .stream()
                   .filter(entry -> entry.getKey() instanceof NodeRecordKey)
                   .filter(entry -> entry.getValue() instanceof NodeRecordValue)
                   .collect(Collectors.toUnmodifiableMap(entry -> nodeOf(entry.getKey()),
                                                         entry -> (NodeRecordValue) entry.getValue()));
    }

    private static NodeId nodeOf(AetherKey key) {
        return ((NodeRecordKey) key).nodeId();
    }

    private static String describe(EmberCluster running) {
        return running.allNodes()
                      .stream()
                      .map(node -> node.self()
                                       .id() + " roster=" + rosterOf(node) + " records=" + records(node).keySet())
                      .collect(Collectors.joining("; "));
    }

    private static boolean poll(BooleanSupplier condition) {
        return IntStream.range(0, GENESIS_POLLS)
                        .mapToObj(_ -> condition.getAsBoolean() || sleptFalse())
                        .anyMatch(Boolean::booleanValue);
    }

    private static boolean sleptFalse() {
        try {
            Thread.sleep(POLL_INTERVAL_MS);
        } catch (InterruptedException e) {
            Thread.currentThread()
                  .interrupt();
        }
        return false;
    }

    private static void stopWithinBound(EmberCluster running) {
        var outcome = running.stop()
                             .await(STOP_BOUND)
                             .fold(Cause::message, _ -> "stopped");

        assertThat(outcome).describedAs("cluster stop must complete within %s", STOP_BOUND)
                           .isEqualTo("stopped");
    }
}
