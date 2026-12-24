// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.api.routes;

import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.pragmatica.aether.management.route.ManagementRoute;
import org.pragmatica.aether.node.ManageableNode;
import org.pragmatica.aether.node.StorageFactory.StorageSetup;
import org.pragmatica.aether.slice.kvstore.AetherKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.StorageStatusKey;
import org.pragmatica.aether.slice.kvstore.AetherValue.StorageStatusValue;
import org.pragmatica.cluster.state.kvstore.KVCommand;
import org.pragmatica.http.routing.RequestContext;
import org.pragmatica.storage.DemotionManager;
import org.pragmatica.storage.MemoryTier;
import org.pragmatica.storage.MetadataStore;
import org.pragmatica.storage.ReadinessState;
import org.pragmatica.storage.SnapshotManager;
import org.pragmatica.storage.StorageGarbageCollector;
import org.pragmatica.storage.StorageInstance;
import org.pragmatica.storage.StorageReadinessGate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.fail;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/// #4334: every cluster read of the storage status publishes this node's rows first. Red when a read answers a failure because the rows of
/// another read of the same node are newer, or when it answers without a row of this node.
class StorageRoutesLateSubmissionTest {
    private static final String INSTANCE = "artifacts";

    private final LateSubmissions cluster = new LateSubmissions();

    @Test
    void aReadOvertakenByAnotherRead_answersFromTheNewerRow_withoutWritingAgain() {
        cluster.overtakenBy(statusRow());

        assertThat(listedInstances()).containsExactly(INSTANCE);
        assertThat(cluster.writes).as("the refused submission only").hasSize(1);
    }

    @Test
    void aReadOvertakenWithNoRowLeft_publishesAgain() {
        cluster.overtakenBy();

        assertThat(listedInstances()).containsExactly(INSTANCE);
        assertThat(cluster.writes).as("the refused submission and a new one").hasSize(2);
    }

    private List<String> listedInstances() {
        var response = StorageRoutes.storageRoutes(this::node)
                                    .routes()
                                    .filter(route -> route.name()
                                                          .equals(ManagementRoute.CLUSTER_STORAGE_LIST.name()))
                                    .findFirst()
                                    .orElseThrow()
                                    .handler()
                                    .handle(mock(RequestContext.class))
                                    .await()
                                    .fold(cause -> fail(cause.message()), StorageRoutes.ClusterStorageListResponse.class::cast);

        return response.instances()
                       .stream()
                       .map(StorageRoutes.ClusterStorageInstanceSummary::name)
                       .toList();
    }

    private ManageableNode node() {
        var node = cluster.node();
        var setup = setup();

        when(node.storageSetups()).thenReturn(Map.of(INSTANCE, setup));

        return node;
    }

    private static StorageSetup setup() {
        return new StorageSetup(INSTANCE,
                                StorageInstance.storageInstance(INSTANCE, List.of(MemoryTier.memoryTier(1024L))),
                                mock(SnapshotManager.class),
                                StorageReadinessGate.storageReadinessGate(),
                                MetadataStore.inMemoryMetadataStore(INSTANCE),
                                mock(DemotionManager.class),
                                mock(StorageGarbageCollector.class));
    }

    private static KVCommand<AetherKey> statusRow() {
        return new KVCommand.Put<>(StorageStatusKey.storageStatusKey(LateSubmissions.SELF, INSTANCE),
                                   StorageStatusValue.storageStatusValue(INSTANCE, List.of(), ReadinessState.LOADING_SNAPSHOT.name(), false, false, 1L, 1L, 0L));
    }
}
