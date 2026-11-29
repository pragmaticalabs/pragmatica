// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.node.backup;

import java.util.List;
import java.util.Map;

import org.pragmatica.aether.api.routes.ManagementStatus;
import org.pragmatica.aether.node.NodeCodecs;
import org.pragmatica.aether.slice.kvstore.AetherKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.BackupRestoreKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.ConfigKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.EntityCheckpointKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.GossipKeyRotationKey;
import org.pragmatica.aether.slice.kvstore.AetherValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.BackupRestoreOutcome;
import org.pragmatica.aether.slice.kvstore.AetherValue.BackupRestoreValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.ConfigValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.EntityFoldCheckpointValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.GossipKeyRotationValue;
import org.pragmatica.cluster.state.kvstore.KVCommand;
import org.pragmatica.cluster.state.kvstore.KVStore;
import org.pragmatica.cluster.state.kvstore.LeaderKey;
import org.pragmatica.cluster.state.kvstore.LeaderValue;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.http.HttpStatus;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.utils.Causes;
import org.pragmatica.messaging.MessageRouter;
import org.pragmatica.serialization.FrameworkCodecs;
import org.pragmatica.serialization.SliceCodec;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/// #1533 — the restore gate's admission rule on its own. The end-to-end pin (a node's submit path refuses
/// before the decision) is `EmberKvBackupRestoreTest`.
class RestoreGateTest {
    private static final SliceCodec NODE_CODEC = NodeCodecs.nodeCodecs(FrameworkCodecs.frameworkCodecs());
    private static final ConfigKey STATE_KEY = ConfigKey.forKey("state");
    private static final ConfigValue STATE_VALUE = ConfigValue.configValue("state", "v");

    private KVStore<AetherKey, AetherValue> kvStore;

    @BeforeEach
    void setUp() {
        kvStore = new KVStore<>(MessageRouter.mutable(), NODE_CODEC, NODE_CODEC);
    }

    @Test
    void admit_refusesClusterStateWrites_beforeTheDecision() {
        Cause refusal = RestoreGate.admit(kvStore, List.of(new KVCommand.Put<>(STATE_KEY, STATE_VALUE)))
                                   .fold(cause -> cause, _ -> Causes.cause("admitted"));

        assertThat(refusal).isInstanceOf(RestoreGate.RestorePending.class);
        assertThat(RestoreGate.admit(kvStore, List.of(new KVCommand.Remove<>(STATE_KEY))).isFailure()).isTrue();
        assertThat(RestoreGate.admit(kvStore, List.of(transaction("seeder:1"))).isFailure()).isTrue();
    }

    /// #2718: a write refused before the decision commits is a transient refusal. The management funnel must classify it
    /// (503, retryable), not fall through to the unclassified 500.
    @Test
    void restorePending_answersAClassified503_throughTheManagementFunnel() {
        Cause refusal = RestoreGate.admit(kvStore, List.of(new KVCommand.Put<>(STATE_KEY, STATE_VALUE)))
                                   .fold(cause -> cause, _ -> Causes.cause("admitted"));

        assertThat(ManagementStatus.classifiedStatus(refusal).isPresent()).as("RestorePending is classified, not a WARN-and-500 fallback").isTrue();
        assertThat(ManagementStatus.statusOf(refusal)).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
    }

    @Test
    void admit_letsRuntimeWritesAndTheRestoreItselfThrough() {
        assertThat(RestoreGate.admit(kvStore,
                                     List.of(new KVCommand.Put<>(GossipKeyRotationKey.gossipKeyRotationKey(),
                                                                 GossipKeyRotationValue.gossipKeyRotationValue(1, "k1")))).isSuccess()).isTrue();
        assertThat(RestoreGate.admit(kvStore, List.of(transaction(RestoreGate.RESTORE_TRANSACTION_PREFIX + "chunk:1"))).isSuccess()).isTrue();
    }

    /// The election writes `LeaderKey` through the same log under the `AetherKey` parameter; the gate must
    /// read it without a typed cast, or leader election would throw inside the submit path.
    @Test
    @SuppressWarnings({"unchecked", "rawtypes"})
    void admit_passesTheLeaderAtom_withoutACast() {
        List commands = List.of(new KVCommand.Put<>(LeaderKey.INSTANCE,
                                                    LeaderValue.leaderValue(NodeId.nodeId("node-1")
                                                                                  .unwrap(),
                                                                            1L)));

        assertThat(RestoreGate.admit(kvStore, commands)
                              .isSuccess()).isTrue();
    }

    @Test
    void theGate_staysClosedWhileARestoreIsInProgress_andOpensOnATerminalDecision() {
        decide(BackupRestoreOutcome.IN_PROGRESS);
        assertThat(RestoreGate.admit(kvStore, List.of(new KVCommand.Put<>(STATE_KEY, STATE_VALUE))).isFailure()).isTrue();

        decide(BackupRestoreOutcome.UNKNOWN);
        assertThat(RestoreGate.isOpen(kvStore)).as("an outcome this node cannot name keeps it closed").isFalse();

        for (var terminal : List.of(BackupRestoreOutcome.RESTORED,
                                    BackupRestoreOutcome.FRESH,
                                    BackupRestoreOutcome.SKIPPED_EXISTING_STATE,
                                    BackupRestoreOutcome.DISABLED,
                                    BackupRestoreOutcome.ABANDONED)) {
            decide(terminal);
            assertThat(RestoreGate.admit(kvStore, List.of(new KVCommand.Put<>(STATE_KEY, STATE_VALUE))).isSuccess()).as("%s opens the gate",
                                                                                                                       terminal)
                                                                                                                   .isTrue();
        }
    }

    /// #3885 Fgate (M6): a FencedWrite is gated like the equivalent LeaderTransaction, on EVERY put's key and not only `key()`
    /// (its first put's). The first put here is a runtime key the gate lets through; the SECOND is an entity checkpoint key,
    /// which is backed up. Mutation: gate only `key()`, or skip FencedWrite altogether (the first assertion then goes red).
    @Test
    void aFencedWrite_isGatedOnEveryPutKey() {
        var runtime = runtimePut();
        var entity = new KVCommand.Put<AetherKey, AetherValue>(EntityCheckpointKey.entityCheckpointKey("orders", 0),
                                                              EntityFoldCheckpointValue.entityFoldCheckpointValue(10L, "ab"));

        Cause refusal = RestoreGate.admit(kvStore, List.of(KVCommand.FencedWrite.fencedWrite(List.of(runtime, entity))))
                                   .fold(cause -> cause, _ -> Causes.cause("admitted"));

        assertThat(refusal).as("the second put's key is backed up").isInstanceOf(RestoreGate.RestorePending.class);
        assertThat(RestoreGate.admit(kvStore, List.of(KVCommand.FencedWrite.fencedWrite(List.of(runtime)))).isSuccess())
            .as("control: a FencedWrite of runtime keys only is admitted").isTrue();
    }

    /// F2 (mutant rg-only-last-put): the backed-up key sits in the MIDDLE of three puts, so neither the first put nor the last one finds it.
    @Test
    void aFencedWrite_isGatedOnAPutKeyInTheMiddle() {
        var entity = new KVCommand.Put<AetherKey, AetherValue>(EntityCheckpointKey.entityCheckpointKey("orders", 0),
                                                              EntityFoldCheckpointValue.entityFoldCheckpointValue(10L, "ab"));

        Cause refusal = RestoreGate.admit(kvStore, List.of(KVCommand.FencedWrite.fencedWrite(List.of(runtimePut(), entity, runtimePut()))))
                                   .fold(cause -> cause, _ -> Causes.cause("admitted"));

        assertThat(refusal).as("the middle put's key is backed up").isInstanceOf(RestoreGate.RestorePending.class);
    }

    private static KVCommand.Put<AetherKey, AetherValue> runtimePut() {
        return new KVCommand.Put<>(GossipKeyRotationKey.gossipKeyRotationKey(), GossipKeyRotationValue.gossipKeyRotationValue(1, "k1"));
    }

    /// #3303 RA-3b: the walk IN_PROGRESS, UNKNOWN, RESTORED, FRESH... is no row sequence of restore-authority r3.1 §2 (a bare
    /// `Put` of the authority is dropped), so each state gets its own store with the decision installed by snapshot.
    private void decide(BackupRestoreOutcome outcome) {
        var decision = BackupRestoreValue.decided(outcome);

        kvStore = new KVStore<>(MessageRouter.mutable(), NODE_CODEC, NODE_CODEC);
        assertThat(kvStore.restoreSnapshot(NODE_CODEC.canonical()
                                                     .encode(Map.of(BackupRestoreKey.backupRestoreKey(), decision)))
                          .isSuccess()).isTrue();
        assertThat(kvStore.get(BackupRestoreKey.backupRestoreKey())).isEqualTo(Option.some(decision));
    }

    private static KVCommand<AetherKey> transaction(String id) {
        return new KVCommand.LeaderTransaction<AetherKey, AetherValue>(STATE_KEY,
                                                                       id,
                                                                       LeaderValue.leaderValue(NodeId.nodeId("node-1")
                                                                                                     .unwrap(),
                                                                                               1L),
                                                                       List.of(),
                                                                       List.of(new KVCommand.Mutation<>(STATE_KEY,
                                                                                                        Option.none(),
                                                                                                        Option.some(STATE_VALUE))));
    }
}
