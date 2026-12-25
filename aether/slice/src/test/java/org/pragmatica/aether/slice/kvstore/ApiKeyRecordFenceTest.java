// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.slice.kvstore;

import java.util.List;

import org.pragmatica.aether.slice.kvstore.AetherKey.ApiKeyKey;
import org.pragmatica.aether.slice.kvstore.AetherValue.ApiKeyValue;
import org.pragmatica.cluster.state.kvstore.KVCommand;
import org.pragmatica.cluster.state.kvstore.KVCommand.Put;
import org.pragmatica.cluster.state.kvstore.KVStore;
import org.pragmatica.lang.NullReturn;
import org.pragmatica.messaging.MessageRouter;
import org.pragmatica.serialization.Deserializer;
import org.pragmatica.serialization.Serializer;

import io.netty.buffer.ByteBuf;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;


/// What the store lets replace the record of an API key: an end of validity never moves later, a revoked or expired
/// key never becomes active, and one record stays one credential.
class ApiKeyRecordFenceTest {
    private static final ApiKeyKey KEY = ApiKeyKey.apiKeyKey("ops");
    private static final long HOUR = 3_600_000L;
    private static final long NEVER = -1L;

    private final long now = System.currentTimeMillis();

    private final KVStore<AetherKey, AetherValue> store = new KVStore<>(MessageRouter.mutable(),
                                                                        stubSerializer(),
                                                                        stubDeserializer());

    @Test
    void put_newActiveKeyOverRevoked_isRefused() {
        assertRefused(immediate(), record("other-hash", now + 1, NEVER, "ACTIVE", NEVER, 0L));
    }

    @Test
    void put_sameCredentialActiveOverRevoked_isRefused() {
        assertRefused(immediate(), active(NEVER));
    }

    @Test
    void put_activeOverExpired_isRefused() {
        assertRefused(expired(), active(NEVER));
    }

    @Test
    void put_otherCredentialOverActive_isRefused() {
        assertRefused(active(NEVER), record("other-hash", now, NEVER, "ACTIVE", NEVER, 0L));
        assertRefused(active(NEVER), record("hash", now + 1, NEVER, "ACTIVE", NEVER, 0L));
        assertRefused(active(NEVER), ApiKeyValue.apiKeyValue("ops", "hash", now, NEVER, "ACTIVE", NEVER, 0L, "ADMIN"));
    }

    @Test
    void put_laterExpiry_isRefused() {
        assertRefused(active(now + HOUR), active(now + 2 * HOUR));
    }

    @Test
    void put_earlierExpiry_isStored() {
        assertStored(active(now + 2 * HOUR), active(now + HOUR));
    }

    @Test
    void put_graceOverImmediateRevocation_isRefused() {
        assertStored(active(NEVER), immediate());
        assertRefused(immediate(), graced());
    }

    @Test
    void put_immediateRevocationOverGrace_isStored() {
        assertStored(active(NEVER), graced());
        assertStored(graced(), immediate());
    }

    @Test
    void put_expiryOverRevoked_isRefused() {
        assertRefused(record("hash", now, now - 1, "REVOKED", now - HOUR, 0L),
                      record("hash", now, now - 1, "EXPIRED", NEVER, 0L));
    }

    @Test
    void put_revocationOfExpiredKey_isStoredOnlyWithoutGrace() {
        var revokedDead = record("hash", now, now - 1, "REVOKED", now, 0L);

        assertRefused(expired(), record("hash", now, now - 1, "REVOKED", now, HOUR));
        assertStored(expired(), revokedDead);
    }

    @Test
    void put_revokedRecordIntoAbsentKey_isStored() {
        put(graced());
        assertThat(committed()).isEqualTo(graced());
        assertThat(graced().restoreRefusal().isPresent()).isFalse();
    }

    private ApiKeyValue record(String hash, long createdAt, long expiresAt, String status, long revokedAt, long grace) {
        return ApiKeyValue.apiKeyValue("ops", hash, createdAt, expiresAt, status, revokedAt, grace, "VIEWER");
    }

    private ApiKeyValue active(long expiresAt) {
        return record("hash", now, expiresAt, "ACTIVE", NEVER, 0L);
    }

    private ApiKeyValue immediate() {
        return record("hash", now, NEVER, "REVOKED", now, 0L);
    }

    private ApiKeyValue graced() {
        return record("hash", now, NEVER, "REVOKED", now, HOUR);
    }

    private ApiKeyValue expired() {
        return record("hash", now, now - 1, "EXPIRED", NEVER, 0L);
    }

    private void assertRefused(ApiKeyValue committed, ApiKeyValue incoming) {
        seed(committed);
        put(incoming);
        assertThat(committed()).isEqualTo(committed);
    }

    private void assertStored(ApiKeyValue committed, ApiKeyValue incoming) {
        seed(committed);
        put(incoming);
        assertThat(committed()).isEqualTo(incoming);
    }

    /// Removes first, so a test can seed more than once.
    private void seed(ApiKeyValue value) {
        process(new KVCommand.Remove<AetherKey>(KEY));
        put(value);
        assertThat(committed()).isEqualTo(value);
    }

    private void put(ApiKeyValue value) {
        process(new Put<AetherKey, AetherValue>(KEY, value));
    }

    private void process(KVCommand<AetherKey> command) {
        store.process(store.createBatch(List.of(command)));
    }

    private AetherValue committed() {
        return store.get(KEY)
                    .unwrap();
    }

    private static Serializer stubSerializer() {
        return new Serializer() {
            @Override
            public <T> void write(ByteBuf byteBuf, T object) {}
        };
    }

    private static Deserializer stubDeserializer() {
        return new Deserializer() {
            @NullReturn
            @Override
            public <T> T read(ByteBuf byteBuf) {
                return null;
            }
        };
    }
}
