// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.node.assembly;

import java.util.List;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.pragmatica.aether.node.ReplicaIncarnationSource;
import org.pragmatica.aether.slice.generation.Epoch;
import org.pragmatica.aether.slice.kvstore.AetherKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.ActivationDirectiveKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.ClusterIncarnationKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.CommunityKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.GovernorAnnouncementKey;
import org.pragmatica.aether.slice.kvstore.AetherValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.ActivationDirectiveValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.ClusterIncarnationValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.CommunityValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.GovernorAnnouncementValue;
import org.pragmatica.aether.worker.governor.GovernorAuthority;
import org.pragmatica.aether.worker.governor.GovernorAuthorityMessage;
import org.pragmatica.cluster.node.ClusterNode;
import org.pragmatica.aether.slice.kvstore.ReplicaFilter;
import org.pragmatica.cluster.state.kvstore.CommitRing;
import org.pragmatica.cluster.state.kvstore.IncarnationTag;
import org.pragmatica.cluster.state.kvstore.KVCommand;
import org.pragmatica.cluster.state.kvstore.KVStore;
import org.pragmatica.cluster.state.kvstore.LeaderKey;
import org.pragmatica.cluster.state.kvstore.LeaderValue;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.net.ClusterNetwork;
import org.pragmatica.hlc.HlcClock;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.messaging.MessageRouter;
import org.pragmatica.serialization.Deserializer;
import org.pragmatica.serialization.Serializer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.pragmatica.lang.io.TimeSpan.timeSpan;

/// A nomination decided under another cluster incarnation writes nothing (#4334). The community term counts from the same start in every
/// cluster, so a request of a worker that outlived its cluster can name exactly the term the restored cluster holds.
class GovernorRequestIncarnationTest {
    private static final NodeId CORE = new NodeId("core");
    private static final NodeId WORKER = new NodeId("worker");
    private static final IncarnationTag FOREIGN = IncarnationTag.incarnationTag(1L, "old-id", "old-lineage");
    private static final IncarnationTag COMMITTED = IncarnationTag.incarnationTag(1L, "new-id", "new-lineage");
    private static final GovernorAnnouncementKey KEY = GovernorAnnouncementKey.forCommunity("c");

    private final KVStore<AetherKey, AetherValue> store = store();
    private final ClusterNetwork network = mock(ClusterNetwork.class);
    private final ClusterNode<KVCommand<AetherKey>> cluster = cluster();
    private final GovernorAuthority authority = GovernorAuthority.governorAuthority(CORE, cluster, store, () -> true, _ -> List.of(WORKER), _ -> true,
        () -> Epoch.ZERO, HlcClock.hlcClock(CORE), timeSpan(60).seconds(), 1);

    @BeforeEach
    @SuppressWarnings({"unchecked", "rawtypes"})
    void seedTheRestoredCluster() {
        store.process(store.createBatch((List) List.of(
            new KVCommand.Put<>(ClusterIncarnationKey.SINGLETON, ClusterIncarnationValue.genesis(COMMITTED.lineageId(), COMMITTED.incarnationId())),
            new KVCommand.Put<>(CommunityKey.communityKey("c"), CommunityValue.communityValue("", "WORKER", 1)),
            new KVCommand.Put<>(ActivationDirectiveKey.activationDirectiveKey(WORKER), ActivationDirectiveValue.worker("c", "")),
            new KVCommand.Put<>(LeaderKey.INSTANCE, new LeaderValue(CORE, 1)))));
        assertThat(store.incarnationTag()).as("control: the core holds the incarnation").isEqualTo(COMMITTED);
    }

    @Test
    void foreignTag_withAnEqualTerm_writesNothing_andIsAnsweredNone() {
        assertThat(answerTo(1L, 0L, FOREIGN).isEmpty()).isTrue();
        verify(cluster, never()).apply(anyList());
        assertThat(store.get(KEY).isEmpty()).isTrue();
    }

    /// The committed grant is not handed to the foreign worker either: it would take it for its own authority.
    @Test
    void foreignTag_withTheTermOfACommittedGrant_leavesItAsItIs_andIsAnsweredNone() {
        var granted = answerTo(1L, 0L, COMMITTED).unwrap();

        assertThat(answerTo(2L, granted.communityTerm(), FOREIGN).isEmpty()).isTrue();
        assertThat(store.getTyped(KEY, GovernorAnnouncementValue.class).unwrap()).isEqualTo(granted);
    }

    @Test
    void noTag_atACoreWithOne_writesNothing_andIsAnsweredNone() {
        assertThat(answerTo(1L, 0L, IncarnationTag.NONE).isEmpty()).isTrue();
        assertThat(store.get(KEY).isEmpty()).isTrue();
    }

    @Test
    void sameTag_isGranted() {
        assertThat(answerTo(1L, 0L, COMMITTED).unwrap().governorId()).isEqualTo(WORKER);
        assertThat(store.get(KEY).isPresent()).isTrue();
    }

    private Option<GovernorAnnouncementValue> answerTo(long requestId, long expectedTerm, IncarnationTag tag) {
        var request = new GovernorAuthorityMessage.Request(WORKER, "c", requestId, expectedTerm, tag, "host:9000", true);
        var answers = ArgumentCaptor.forClass(GovernorAuthorityMessage.Response.class);

        WorkerHierarchyAssembly.answerGovernorRequest(authority, request, CORE, network);
        verify(network, timeout(5_000).times((int) requestId)).send(eq(WORKER), answers.capture());
        assertThat(answers.getValue().requestId()).isEqualTo(requestId);

        return answers.getValue().authority();
    }

    @SuppressWarnings("unchecked")
    private ClusterNode<KVCommand<AetherKey>> cluster() {
        var node = (ClusterNode<KVCommand<AetherKey>>) mock(ClusterNode.class);

        when(node.self()).thenReturn(CORE);
        when(node.apply(anyList())).thenAnswer(call -> Promise.success(store.process(store.createBatch(call.getArgument(0)))));

        return node;
    }

    private static KVStore<AetherKey, AetherValue> store() {
        var serializer = mock(Serializer.class);

        when(serializer.encode(any())).thenReturn(new byte[0]);

        return new KVStore<>(MessageRouter.mutable(),
                             serializer,
                             mock(Deserializer.class),
                             ReplicaFilter.replicaFilter(),
                             ReplicaIncarnationSource.replicaIncarnationSource(),
                             CommitRing.DEFAULT_BUDGET_BYTES);
    }
}
