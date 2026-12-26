// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.api.routes;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.stream.IntStream;

import org.pragmatica.aether.node.ManageableNode;
import org.pragmatica.aether.node.NodeCodecs;
import org.pragmatica.aether.slice.kvstore.AetherKey;
import org.pragmatica.aether.slice.kvstore.AetherValue;
import org.pragmatica.cluster.state.kvstore.KVCommand;
import org.pragmatica.cluster.state.kvstore.KVStore;
import org.pragmatica.cluster.state.kvstore.StaleSubmission;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.messaging.MessageRouter;
import org.pragmatica.serialization.FrameworkCodecs;
import org.pragmatica.serialization.SliceCodec;
import org.pragmatica.utility.ULID;

import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/// The write path of one node whose submissions can arrive late (#4334), over a real store: a submission that is overtaken is refused as older
/// than the newer write, which is committed first, and nothing of it is applied. Reads (`Get`) are never refused.
final class LateSubmissions {
    static final NodeId SELF = new NodeId("node-self");
    /// The codec of a node: a batch id hashes the encoded commands, so a stub that encodes nothing cannot make a batch.
    private static final SliceCodec NODE_CODEC = NodeCodecs.nodeCodecs(FrameworkCodecs.frameworkCodecs());

    final KVStore<AetherKey, AetherValue> store = new KVStore<>(MessageRouter.mutable(), NODE_CODEC, NODE_CODEC);
    /// Every submission that carries a write, refused ones included.
    final List<List<KVCommand<AetherKey>>> writes = new ArrayList<>();
    private final Deque<List<KVCommand<AetherKey>>> newer = new ArrayDeque<>();

    /// One more submission is refused; `commands` are the newer write that wins over it.
    @SafeVarargs
    final LateSubmissions overtakenBy(KVCommand<AetherKey>... commands) {
        newer.add(List.of(commands));

        return this;
    }

    /// Far more refusals than any bounded writer makes submissions.
    LateSubmissions alwaysOvertaken() {
        IntStream.range(0, 20)
                 .forEach(_ -> overtakenBy());

        return this;
    }

    List<Object> commit(List<KVCommand<AetherKey>> commands) {
        return store.process(store.createBatch(commands));
    }

    <V extends AetherValue> V held(AetherKey key, Class<V> type) {
        return store.get(key)
                    .map(type::cast)
                    .unwrap();
    }

    Promise<List<Object>> apply(List<KVCommand<AetherKey>> commands) {
        if (commands.getFirst() instanceof KVCommand.Get<?>) {
            return Promise.success(commit(commands));
        }

        writes.add(List.copyOf(commands));

        return Option.option(newer.poll())
                     .fold(() -> Promise.success(commit(commands)),
                           winner -> refused(commands, winner));
    }

    private Promise<List<Object>> refused(List<KVCommand<AetherKey>> late, List<KVCommand<AetherKey>> winner) {
        if (!winner.isEmpty()) {
            commit(winner);
        }

        return StaleSubmission.staleSubmission(late.getFirst().key(), ULID.NIL, 7).promise();
    }

    ManageableNode node() {
        var node = mock(ManageableNode.class);

        when(node.self()).thenReturn(SELF);
        when(node.kvStore()).thenReturn(store);
        when(node.<Object> apply(anyList())).thenAnswer(invocation -> apply(invocation.getArgument(0)));

        return node;
    }
}
