// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.node.deployment;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

import org.junit.jupiter.api.Test;
import org.pragmatica.aether.slice.kvstore.AetherKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.NodeRecordKey;
import org.pragmatica.aether.slice.kvstore.AetherValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.DeploymentEngine;
import org.pragmatica.aether.slice.kvstore.AetherValue.NodeRecordValue;
import org.pragmatica.aether.slice.kvstore.BootToken;
import org.pragmatica.aether.slice.kvstore.NodePhase;
import org.pragmatica.aether.slice.kvstore.NodeRecordRole;
import org.pragmatica.cluster.state.kvstore.IncarnationTag;
import org.pragmatica.cluster.state.kvstore.KVCommand;
import org.pragmatica.cluster.state.kvstore.KVNotificationRouter;
import org.pragmatica.cluster.state.kvstore.KVStore;
import org.pragmatica.cluster.state.kvstore.ReplicaEntry;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.lang.Option;
import org.pragmatica.messaging.MessageRouter;
import org.pragmatica.utility.warning.OperatorWarning;
import org.pragmatica.utility.warning.OperatorWarningCode;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.pragmatica.aether.node.deployment.Fsm2Harness.PEER;
import static org.pragmatica.aether.node.deployment.Fsm2Harness.SELF;


/// A core that applies its own departed record exits through the identity-refused exit, once, after one operator warning; a core whose
/// drain already runs does not. Driven through the production wiring factory and the KV routes it registers. Failing inputs: a departed
/// record by put, by snapshot replay and repeated; the same record during a drain; another node's departed record. The exit code and the
/// drain read `AetherNode` binds are pinned by `OwnDepartedHaltBootTest`.
class OwnDepartedHaltTest {
    private static final Duration BOUND = Duration.ofSeconds(10);
    private static final Duration QUIET = Duration.ofMillis(500);

    @Test
    void ownDepartedRecord_byPut_warnsThenExitsOnce() {
        try (var harness = routed()) {
            plant(harness, SELF, NodePhase.ACTIVE, 2L);
            assertStaysUp(harness);

            plant(harness, SELF, NodePhase.DEPARTED, 3L);
            awaitExit(harness);

            assertThat(removedWarnings(harness)).singleElement()
                      .satisfies(warning -> assertThat(warning.subject()).isEqualTo(SELF.id()))
                      .satisfies(warning -> assertThat(warning.message()).contains(SELF.id())
                                                      .contains("removed by the majority; start it under a fresh NodeId"));
        }
    }

    @Test
    void ownDepartedRecord_duringADrain_leavesTheExitToTheDrain() {
        try (var harness = routed()) {
            harness.draining.set(true);
            plant(harness, SELF, NodePhase.ACTIVE, 2L);
            plant(harness, SELF, NodePhase.DEPARTED, 3L);

            assertThat(appliedPhase(harness)).as("control: the departed record was applied")
                      .isEqualTo(Option.some("DEPARTED"));
            assertStaysUp(harness);
        }
    }

    @Test
    void repeatedDepartedRecords_exitOnce() {
        try (var harness = routed()) {
            plant(harness, SELF, NodePhase.DEPARTED, 3L);
            awaitExit(harness);

            plant(harness, SELF, NodePhase.DEPARTED, 3L);
            plant(harness, SELF, NodePhase.DEPARTED, 4L);
            plant(harness, SELF, NodePhase.TERMINATED, 5L);
            plant(harness, SELF, NodePhase.FREED, 6L);

            await().during(QUIET)
                   .atMost(BOUND)
                   .untilAsserted(() -> assertThat(harness.exits).containsExactly("exit"));
            assertThat(removedWarnings(harness)).hasSize(1);
        }
    }

    @Test
    void ownDepartedRecord_bySnapshotReplay_exits() {
        try (var harness = routed()) {
            harness.installing = Map.of(NodeRecordKey.nodeRecordKey(SELF), nodeRecord(NodePhase.DEPARTED, 7L));

            assertThat(harness.store.restoreCommittedSnapshot(new byte[0], 50L).isSuccess()).isTrue();
            harness.store.replayNotifications();

            awaitExit(harness);
        }
    }

    @Test
    void terminatedAndFreedRecords_exitToo() {
        for (var phase : List.of(NodePhase.TERMINATED, NodePhase.FREED)) {
            try (var harness = routed()) {
                plant(harness, SELF, phase, 3L);
                awaitExit(harness);
            }
        }
    }

    @Test
    void anotherNodesDepartedRecord_doesNotExit() {
        try (var harness = routed()) {
            plant(harness, PEER, NodePhase.DEPARTED, 3L);
            assertStaysUp(harness);

            plant(harness, SELF, NodePhase.DEPARTED, 3L);
            awaitExit(harness);
        }
    }

    private static void awaitExit(Fsm2Harness harness) {
        await().atMost(BOUND)
               .untilAsserted(() -> assertThat(harness.exits).containsExactly("exit"));
        await().atMost(BOUND)
               .untilAsserted(() -> assertThat(removedWarnings(harness)).hasSize(1));
    }

    private static void assertStaysUp(Fsm2Harness harness) {
        await().during(QUIET)
               .atMost(BOUND)
               .untilAsserted(() -> assertThat(harness.exits).isEmpty());
        assertThat(removedWarnings(harness)).isEmpty();
    }

    private static List<OperatorWarning> removedWarnings(Fsm2Harness harness) {
        return List.copyOf(harness.warnings)
                   .stream()
                   .filter(warning -> warning.code() == OperatorWarningCode.NODE_REMOVED_BY_MAJORITY)
                   .toList();
    }

    private static Option<String> appliedPhase(Fsm2Harness harness) {
        return harness.wiring.nodeSideHolder()
                             .flatMap(holder -> holder.nodeSide().applied().phase())
                             .map(Enum::name);
    }

    private static Fsm2Harness routed() {
        var harness = Fsm2Harness.production(DeploymentEngine.FSM2);
        var builder = KVNotificationRouter.<AetherKey, AetherValue> builder(AetherKey.class);

        harness.wiring.registerKv(builder);
        builder.build().asRouteEntries().forEach(entry -> register(harness, entry));

        return harness;
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private static void register(Fsm2Harness harness, MessageRouter.Entry<?> entry) {
        entry.entries().forEach(route -> harness.router.addRoute((Class) route.first(), (Consumer) route.last()));
    }

    /// A committed record as the leader's effect reaches the store (the path `DeploymentWiringNodeSideTest` plants it on).
    @SuppressWarnings({"unchecked", "rawtypes"})
    private static void plant(Fsm2Harness harness, NodeId node, NodePhase phase, long epoch) {
        var raw = (KVStore) harness.store;
        var revision = raw.committedRevision();

        raw.applyEffects(new ReplicaEntry(IncarnationTag.NONE,
                                          revision,
                                          revision,
                                          "plant",
                                          List.of(new KVCommand.Put(NodeRecordKey.nodeRecordKey(node), nodeRecord(phase, epoch)))));
    }

    private static NodeRecordValue nodeRecord(NodePhase phase, long epoch) {
        return NodeRecordValue.nodeRecordValue(epoch,
                                               phase,
                                               NodeRecordRole.CORE,
                                               Option.none(),
                                               Option.none(),
                                               Option.none(),
                                               Option.some(BootToken.bootToken(0xB1L)),
                                               Option.none(),
                                               Option.none(),
                                               Option.none(),
                                               0L,
                                               0,
                                               Option.none());
    }
}
