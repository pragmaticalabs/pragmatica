// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.api.routes;

import java.lang.reflect.Proxy;
import java.time.Instant;
import java.util.List;

import org.pragmatica.aether.node.ManageableNode;
import org.pragmatica.aether.slice.RetentionPolicy;
import org.pragmatica.aether.slice.kvstore.AetherKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.StreamRegistryKey;
import org.pragmatica.aether.slice.kvstore.AetherValue.StreamRegistryValue;
import org.pragmatica.aether.slice.resource.ResourceAddress;
import org.pragmatica.aether.slice.stream.KvBackedStreamRegistry;
import org.pragmatica.aether.slice.stream.StreamNamespacesService;
import org.pragmatica.aether.slice.stream.StreamRegistryEntry;
import org.pragmatica.aether.slice.stream.SystemStreamBootstrap;
import org.pragmatica.aether.stream.StreamPartitionManager;
import org.pragmatica.cluster.node.ClusterNode;
import org.pragmatica.cluster.state.kvstore.KVCommand;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Result;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.fail;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.pragmatica.aether.stream.StreamPartitionManager.streamPartitionManager;

/// #4334: the catalog registration of a stream create can be refused as older than another node's newer registration of the same address.
/// The create then answers as a repeat create of the entry that is registered, and never writes over that entry.
class StreamCreateLateSubmissionTest {
    private static final ResourceAddress ADDRESS = ResourceAddress.resourceAddress("com.example.app:orders:1.0.0").unwrap();
    private static final AetherKey KEY = StreamRegistryKey.streamRegistryKey(ADDRESS);
    private static final NodeId OTHER = new NodeId("node-other");
    private static final StreamRegistryEntry REGISTERED = StreamRegistryEntry.operator(ADDRESS,
                                                                                       RetentionPolicy.retentionPolicy(77, 7_000_000, 70_000),
                                                                                       Instant.EPOCH);

    private final LateSubmissions late = new LateSubmissions();
    private final StreamPartitionManager manager = streamPartitionManager(Long.MAX_VALUE);

    @AfterEach
    void tearDown() {
        manager.close();
    }

    @Test
    void createStream_refusedByAnotherNodesNewerRegistration_answersExists_andLeavesItsEntry() {
        late.overtakenBy(registrationOfTheOtherNode());

        create(new StreamApiRoutes.CreateRequest(null)).onFailure(cause -> fail("The stream exists: " + cause.message()))
                                                       .onSuccess(response -> assertThat(response.status()).isEqualTo("exists"));
        assertThat(registered()).isEqualTo(REGISTERED);
        assertThat(late.writes).hasSize(1);
    }

    @Test
    void createStream_declaringAnotherRetentionThanTheNewerRegistration_isAConflict_andLeavesItsEntry() {
        late.overtakenBy(registrationOfTheOtherNode());

        create(new StreamApiRoutes.CreateRequest(Option.none(), Option.none(), Option.none(), Option.some(5L))).onSuccess(response -> fail("The retentions differ: " + response))
                                                                       .onFailure(cause -> assertThat(cause.message()).contains("refusing the differing retention"));
        assertThat(registered()).isEqualTo(REGISTERED);
    }

    /// A record that no node holds is what a deleted stream leaves behind, not a registration.
    @Test
    void createStream_refusedOverTheRecordOfADeletedStream_isSubmittedAgain() {
        late.overtakenBy(registrationOfTheOtherNode()[0]);

        create(new StreamApiRoutes.CreateRequest(null)).onFailure(cause -> fail("The address is free: " + cause.message()))
                                                       .onSuccess(response -> assertThat(response.status()).isEqualTo("created"));
        assertThat(late.writes).hasSize(2);
        assertThat(registered()).isNotEqualTo(REGISTERED);
    }

    @Test
    void createStream_refusedEveryTime_failsAfterThreeSubmissions() {
        late.alwaysOvertaken();

        assertThat(create(new StreamApiRoutes.CreateRequest(null)).fold(Cause::message, StreamApiRoutes.CreateResponse::status)).contains("was not applied");
        assertThat(late.writes).hasSize(3);
        assertThat(late.store.get(KEY).isEmpty()).isTrue();
    }

    private Result<StreamApiRoutes.CreateResponse> create(StreamApiRoutes.CreateRequest request) {
        var registry = KvBackedStreamRegistry.kvBackedStreamRegistry(cluster(), late.store);
        var namespaces = new StreamNamespacesService(registry, new SystemStreamBootstrap(registry));

        return StreamApiRoutes.streamApiRoutes(this::node, namespaces, null, null)
                              .createStream("com.example.app", "orders", "1.0.0", request);
    }

    private StreamRegistryEntry registered() {
        return late.held(KEY, StreamRegistryValue.class)
                   .entry();
    }

    @SuppressWarnings("unchecked")
    private static KVCommand<AetherKey>[] registrationOfTheOtherNode() {
        return KvBackedStreamRegistry.registerCommands(REGISTERED, OTHER, 1_000)
                                     .toArray(KVCommand[]::new);
    }

    @SuppressWarnings("unchecked")
    private ClusterNode<KVCommand<AetherKey>> cluster() {
        ClusterNode<KVCommand<AetherKey>> cluster = mock(ClusterNode.class);

        when(cluster.self()).thenReturn(LateSubmissions.SELF);
        when(cluster.<Object> apply(anyList())).thenAnswer(invocation -> late.apply((List<KVCommand<AetherKey>>) invocation.getArgument(0)));

        return cluster;
    }

    private ManageableNode node() {
        return (ManageableNode) Proxy.newProxyInstance(ManageableNode.class.getClassLoader(),
                                                       new Class[]{ManageableNode.class},
                                                       (_, method, _) -> switch (method.getName()) {
                                                           case "streamPartitionManager" -> manager;
                                                           case "kvStore" -> late.store;
                                                           default -> throw new UnsupportedOperationException(method.getName());
                                                       });
    }
}
