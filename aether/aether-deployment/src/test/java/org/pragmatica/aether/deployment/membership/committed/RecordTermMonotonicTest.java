// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.membership.committed;

import java.util.List;

import io.netty.buffer.ByteBuf;
import org.junit.jupiter.api.Test;
import org.pragmatica.cluster.state.kvstore.KVCommand;
import org.pragmatica.cluster.state.kvstore.KVStore;
import org.pragmatica.cluster.state.kvstore.LeaderKey;
import org.pragmatica.cluster.state.kvstore.LeaderValue;
import org.pragmatica.cluster.state.kvstore.StructuredKey;
import org.pragmatica.lang.Option;
import org.pragmatica.messaging.MessageRouter;
import org.pragmatica.serialization.Deserializer;
import org.pragmatica.serialization.Serializer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.pragmatica.aether.deployment.membership.committed.Fixture.BOOT;
import static org.pragmatica.aether.deployment.membership.committed.Fixture.L1;
import static org.pragmatica.aether.deployment.membership.committed.Fixture.L2;
import static org.pragmatica.aether.deployment.membership.committed.Fixture.RING;

/// RecordTermMonotonic (the model's `StaleStagedCommit`): a record write staged by a leader that has since been replaced
/// never lands over a record a later leader committed. The ONE enforcer is the existing `LeaderTransaction` LEADER
/// refusal (`KVStore.leaderRefusal`): a transaction whose leader is not the committed `LeaderKey` is refused whole. The
/// model's `LeaderStageTx`, `LeaderCommitStagedTx` and `LeaderDropStaleStagedTx` are NO-CODE for that reason.
class RecordTermMonotonicTest {
    private record RecordKey(String node) implements StructuredKey {}

    private static final RecordKey KEY = new RecordKey("n");
    private static final LeaderValue TERM_ONE = LeaderValue.leaderValue(L1, 1);
    private static final LeaderValue TERM_TWO = LeaderValue.leaderValue(L2, 2);

    private final KVStore<StructuredKey, Object> store = new KVStore<>(MessageRouter.mutable(), new Serializer() {
        @Override
        public <T> void write(ByteBuf buffer, T value) {}
    }, new Deserializer() {
        @Override
        public <T> T read(ByteBuf buffer) {
            return null;
        }
    });

    @Test
    void leaderTransaction_stagedByAReplacedLeader_isRefusedAndTheLaterTermStands() {
        var admitted = NodeRecord.admitted(BOOT, RING, 1);
        var activeAtTermTwo = admitted.activated(2);
        var staleAtTermOne = admitted.activated(1);

        put(LeaderKey.INSTANCE, TERM_ONE);
        assertThat(commit("admit", TERM_ONE, Option.none(), admitted).accepted()).as("control: the leader's own write lands").isTrue();
        put(LeaderKey.INSTANCE, TERM_TWO);
        assertThat(commit("activate", TERM_TWO, Option.some(admitted), activeAtTermTwo).accepted()).isTrue();

        var stale = commit("staged-at-term-one", TERM_ONE, Option.some(admitted), staleAtTermOne);

        assertThat(stale.accepted()).isFalse();
        assertThat(stale.refusal()).isEqualTo(Option.some(KVCommand.Refusal.refusal(KVCommand.RefusalKind.LEADER, Option.none())));
        assertThat(store.get(KEY)
                        .map(NodeRecord.class::cast)
                        .map(NodeRecord::term)).isEqualTo(Option.some(2L));
    }

    private void put(StructuredKey key, Object value) {
        store.process(store.createBatch(List.of(new KVCommand.Put<>(key, value))));
    }

    private KVCommand.TransactionResult commit(String id, LeaderValue leader, Option<Object> expected, NodeRecord record) {
        var mutation = new KVCommand.Mutation<StructuredKey, Object>(KEY, expected, Option.some(record));
        var transaction = new KVCommand.LeaderTransaction<StructuredKey, Object>(KEY, id, leader, List.of(), List.of(mutation));

        return (KVCommand.TransactionResult) store.process(store.createBatch(List.of(transaction)))
                                                  .getFirst();
    }
}
