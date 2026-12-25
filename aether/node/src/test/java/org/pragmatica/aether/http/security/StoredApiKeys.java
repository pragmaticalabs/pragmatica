// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.http.security;

import java.util.List;
import java.util.Map;

import io.netty.buffer.ByteBuf;
import org.pragmatica.aether.config.ApiKeyEntry;
import org.pragmatica.aether.slice.kvstore.AetherKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.ApiKeyKey;
import org.pragmatica.aether.slice.kvstore.AetherValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.ApiKeyValue;
import org.pragmatica.cluster.state.kvstore.KVCommand;
import org.pragmatica.cluster.state.kvstore.KVStore;
import org.pragmatica.lang.Option;
import org.pragmatica.messaging.MessageRouter;
import org.pragmatica.serialization.Deserializer;
import org.pragmatica.serialization.Serializer;

import static org.assertj.core.api.Assertions.assertThat;

/// API-key records in a real [KVStore], written the way the cluster writes them, and the management validator over them.
public final class StoredApiKeys {
    private final KVStore<AetherKey, AetherValue> kvStore;

    private StoredApiKeys(MessageRouter router) {
        this.kvStore = new KVStore<>(router, stubSerializer(), stubDeserializer());
    }

    public static StoredApiKeys storedApiKeys(MessageRouter router) {
        return new StoredApiKeys(router);
    }

    public static StoredApiKeys storedApiKeys() {
        return storedApiKeys(MessageRouter.mutable());
    }

    public SecurityValidator validator(Map<String, ApiKeyEntry> configuredKeys) {
        return SecurityValidator.kvStoreAwareValidator(SecurityValidator.apiKeyValidator(configuredKeys), () -> kvStore);
    }

    public void putActive(String keyId, String rawKey) {
        put(keyId, active(keyId, rawKey));
    }

    /// Revoked now; the key stays usable for `graceMs`. A held record is revoked as the product revokes it, keeping its
    /// credential; with none held, `rawKey` is stored already revoked.
    public void putRevoked(String keyId, String rawKey, long graceMs) {
        var current = kvStore.get(ApiKeyKey.apiKeyKey(keyId))
                             .map(ApiKeyValue.class::cast)
                             .or(() -> active(keyId, rawKey));

        put(keyId, current.withRevoked(graceMs));
    }

    public void remove(String keyId) {
        AetherKey key = ApiKeyKey.apiKeyKey(keyId);

        apply(new KVCommand.Remove<>(key));
    }

    private static ApiKeyValue active(String keyId, String rawKey) {
        return ApiKeyValue.apiKeyValue(keyId,
                                       KvStoreApiKeyValidator.hashKey(rawKey),
                                       System.currentTimeMillis(),
                                       -1,
                                       "ACTIVE",
                                       -1,
                                       0,
                                       "VIEWER");
    }

    /// The store refuses a write without failing, so a fixture checks that its record is the one now held.
    private void put(String keyId, ApiKeyValue value) {
        AetherKey key = ApiKeyKey.apiKeyKey(keyId);

        apply(new KVCommand.Put<AetherKey, AetherValue>(key, value));
        assertThat(kvStore.get(key)).as("the store accepted the record for key id " + keyId)
                                    .isEqualTo(Option.some(value));
    }

    private void apply(KVCommand<AetherKey> command) {
        kvStore.process(kvStore.createBatch(List.of(command)));
    }

    private static Serializer stubSerializer() {
        return new Serializer() {
            @Override
            public <T> void write(ByteBuf byteBuf, T object) {}
        };
    }

    private static Deserializer stubDeserializer() {
        return new Deserializer() {
            @Override
            public <T> T read(ByteBuf byteBuf) {
                return null;
            }
        };
    }
}
