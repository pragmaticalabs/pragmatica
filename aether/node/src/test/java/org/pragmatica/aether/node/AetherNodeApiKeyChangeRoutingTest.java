// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.node;

import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;
import org.pragmatica.aether.api.ManagementServer;
import org.pragmatica.aether.http.security.StoredApiKeys;
import org.pragmatica.cluster.state.kvstore.KVStoreNotification;
import org.pragmatica.lang.Option;
import org.pragmatica.messaging.Message;
import org.pragmatica.messaging.MessageRouter;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;

/// Every write and every removal of an API-key record reaches the management server, over the node's own route entries
/// and a real KV store.
class AetherNodeApiKeyChangeRoutingTest {
    private static final String KEY_ID = "routed-key";
    private static final String KEY = "routed-key-value-1";

    private final AtomicInteger changes = new AtomicInteger();
    private final AtomicReference<Option<ManagementServer>> server = new AtomicReference<>(Option.none());
    private final StoredApiKeys keys = StoredApiKeys.storedApiKeys(router());

    @Test
    void aWrittenRecord_reachesTheManagementServer() {
        server.set(Option.some(countingServer()));

        keys.putActive(KEY_ID, KEY);

        assertThat(changes).hasValue(1);
    }

    @Test
    void aRemovedRecord_reachesTheManagementServer() {
        keys.putActive(KEY_ID, KEY);
        server.set(Option.some(countingServer()));

        keys.remove(KEY_ID);

        assertThat(changes).hasValue(1);
    }

    private ManagementServer countingServer() {
        var managementServer = mock(ManagementServer.class);

        doAnswer(_ -> changes.incrementAndGet()).when(managementServer).onApiKeyChange();

        return managementServer;
    }

    private MessageRouter router() {
        var router = MessageRouter.mutable();

        router.addRoute(KVStoreNotification.ValuePut.class, this::deliver);
        router.addRoute(KVStoreNotification.ValueRemove.class, this::deliver);

        return router;
    }

    private void deliver(Message message) {
        AetherNode.apiKeyChangeEntries(server)
                  .stream()
                  .filter(entry -> entry.type().isInstance(message))
                  .forEach(entry -> entry.asRouter().unwrap().route(message));
    }
}
