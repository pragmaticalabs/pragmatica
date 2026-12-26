// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.api.routes;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.pragmatica.aether.api.OperationalEvent;
import org.pragmatica.aether.node.ManageableNode;
import org.pragmatica.aether.slice.kvstore.AetherKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.ApiKeyAuditKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.ApiKeyKey;
import org.pragmatica.aether.slice.kvstore.AetherValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.ApiKeyAuditValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.ApiKeyValue;
import org.pragmatica.cluster.state.kvstore.KVCommand;
import org.pragmatica.cluster.state.kvstore.KVCommand.Put;
import org.pragmatica.cluster.state.kvstore.KVStore;
import org.pragmatica.http.HttpStatus;
import org.pragmatica.http.HttpStatusAware;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.NullReturn;
import org.pragmatica.lang.utils.Causes;
import org.pragmatica.messaging.MessageRouter;
import org.pragmatica.serialization.Deserializer;
import org.pragmatica.serialization.Serializer;

import io.netty.buffer.ByteBuf;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.fail;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;


/// Writes of an API key record that another write beat: the node's `apply` commits the competing write first, so the
/// route has read a state that no longer holds.
class ApiKeyWriteConflictTest {
    private static final String KEY_ID = "ops";
    private static final long HOUR = 3_600_000L;

    private final List<Runnable> competing = new ArrayList<>();
    private KVStore<AetherKey, AetherValue> kvStore;
    private ApiKeyRoutes routes;
    private ManageableNode node;
    private boolean loseNextAnswer;
    private boolean refuseWrites;

    @BeforeEach
    void setUp() {
        kvStore = new KVStore<>(MessageRouter.mutable(), stubSerializer(), stubDeserializer());
        node = mock(ManageableNode.class);

        when(node.kvStore()).thenReturn(kvStore);
        when(node.isLeader()).thenReturn(true);
        when(node.<Object> apply(anyList())).thenAnswer(invocation -> commit(invocation.getArgument(0)));
        routes = ApiKeyRoutes.apiKeyRoutes(() -> node, Map::of);
    }

    @AfterEach
    void tearDown() {
        routes.stop();
    }

    @Test
    void create_overARevokedKey_answersConflictAndChangesNothing() {
        var revoked = active(-1).withRevoked(0);

        store(revoked);
        assertConflict(routes.handleCreateKey(createRequest("new-hash")));
        assertThat(committed()).isEqualTo(revoked);
        assertThat(audits()).isEmpty();
    }

    @Test
    void create_overAnActiveKey_answersConflictAndChangesNothing() {
        var existing = active(-1);

        store(existing);
        assertConflict(routes.handleCreateKey(createRequest("new-hash")));
        assertThat(committed()).isEqualTo(existing);
        assertThat(audits()).isEmpty();
    }

    @Test
    void create_ofANewId_storesTheKeyAndItsAudit() {
        routes.handleCreateKey(createRequest("new-hash"))
              .await()
              .onFailure(cause -> fail("creating a new key failed: " + cause.message()));
        assertThat(committed().keyHash()).isEqualTo("new-hash");
        assertThat(audits()).containsExactly("CREATED");
    }

    @Test
    void revoke_withGraceLosingToImmediate_answersWhatHolds() {
        store(active(-1));
        var immediate = active(-1).withRevoked(0);

        competing.add(() -> store(immediate));
        routes.handleRevokeKey(KEY_ID,
                               new ApiKeyRoutes.RevokeKeyRequest(false, HOUR, Option.some("test")))
              .await()
              .onFailure(cause -> fail("revocation failed: " + cause.message()))
              .onSuccess(response -> assertThat(response.toString()).contains("status=REVOKED", "gracePeriodMs=0"));
        assertThat(committed()).isEqualTo(immediate);
        assertThat(audits()).isEmpty();
    }

    @Test
    void revoke_losingToTheExpiry_answersExpired() {
        var key = active(System.currentTimeMillis() + HOUR);

        store(key);
        competing.add(() -> store(key.withExpired()));
        routes.handleRevokeKey(KEY_ID,
                               new ApiKeyRoutes.RevokeKeyRequest(false, HOUR, Option.some("test")))
              .await()
              .onFailure(cause -> fail("revocation failed: " + cause.message()))
              .onSuccess(response -> assertThat(response.toString()).contains("status=EXPIRED"));
        assertThat(committed()).isEqualTo(key.withExpired());
        assertThat(audits()).isEmpty();
    }

    @Test
    void revoke_ofAnActiveKey_storesTheRevocationAndItsAudit() {
        store(active(-1));
        routes.handleRevokeKey(KEY_ID,
                               new ApiKeyRoutes.RevokeKeyRequest(true, 0L, Option.some("test")))
              .await()
              .onFailure(cause -> fail("revocation failed: " + cause.message()));
        assertThat(committed().status()).isEqualTo("REVOKED");
        assertThat(audits()).containsExactly("REVOKED");
    }

    @Test
    void sweep_losingToARevocation_keepsItAndRecordsNoExpiry() {
        var lapsed = active(System.currentTimeMillis() - 1);
        var revoked = lapsed.withRevoked(0);

        store(lapsed);
        competing.add(() -> store(revoked));
        routes.sweepExpiredKeys();
        assertThat(committed()).isEqualTo(revoked);
        assertThat(audits()).isEmpty();
    }

    /// A resent create: the first one was committed and its answer lost, as on a timeout or a leader change.
    @Test
    void create_resentAfterALostAnswer_succeedsAndWritesNothingMore() {
        loseNextAnswer = true;
        routes.handleCreateKey(createRequest("new-hash"))
              .await()
              .onSuccess(response -> fail("the first answer was to be lost: " + response));
        var first = committed();

        awaitClockPast(first.createdAt());
        routes.handleCreateKey(createRequest("new-hash"))
              .await()
              .onFailure(cause -> fail("the resent create failed: " + cause.message()))
              .onSuccess(response -> assertThat(response.toString()).contains("status=ACTIVE"));
        assertThat(committed()).isEqualTo(first);
        assertThat(audits()).containsExactly("CREATED");
    }

    @Test
    void create_ofTheSameHashWithAnotherRole_answersConflictAndChangesNothing() {
        var existing = active(-1);

        store(existing);
        assertConflict(routes.handleCreateKey(new ApiKeyRoutes.CreateKeyRequest(KEY_ID,
                                                                                "hash",
                                                                                0L,
                                                                                Option.some("CREATED"),
                                                                                Option.some("test"),
                                                                                Option.some("ADMIN"))));
        assertThat(committed()).isEqualTo(existing);
        assertThat(audits()).isEmpty();
    }

    @Test
    void create_ofTheSameRevokedCredential_answersConflict() {
        var revoked = active(-1).withRevoked(0);

        store(revoked);
        assertConflict(routes.handleCreateKey(createRequest("hash")));
        assertThat(committed()).isEqualTo(revoked);
        assertThat(audits()).isEmpty();
    }

    @Test
    void create_thatWrites_emitsExactlyOneEvent() {
        routes.handleCreateKey(createRequest("new-hash"))
              .await()
              .onFailure(cause -> fail("creating a new key failed: " + cause.message()));
        verify(node).route(any(OperationalEvent.ConfigChanged.class));
    }

    /// The second create is answered from the held record: nothing is written, so nothing is announced.
    @Test
    void create_resent_emitsNoSecondEvent() {
        routes.handleCreateKey(createRequest("new-hash"))
              .await()
              .onFailure(cause -> fail("creating a new key failed: " + cause.message()));
        awaitClockPast(committed().createdAt());
        routes.handleCreateKey(createRequest("new-hash"))
              .await()
              .onFailure(cause -> fail("the resent create failed: " + cause.message()));
        verify(node).route(any(OperationalEvent.ConfigChanged.class));
    }

    @Test
    void revoke_losingToAnotherWrite_emitsNoEvent() {
        store(active(-1));
        competing.add(() -> store(active(-1).withRevoked(0)));
        routes.handleRevokeKey(KEY_ID,
                               new ApiKeyRoutes.RevokeKeyRequest(false, HOUR, Option.some("test")))
              .await()
              .onFailure(cause -> fail("revocation failed: " + cause.message()));
        verify(node, never()).route(any());
    }

    /// A key that still reads as active was not ended, whatever refused the write.
    @Test
    void revoke_refusedWhileTheKeyStaysActive_answersConflict() {
        var existing = active(-1);

        store(existing);
        refuseWrites = true;
        assertConflict(routes.handleRevokeKey(KEY_ID, new ApiKeyRoutes.RevokeKeyRequest(true, 0L, Option.some("test"))));
        assertThat(committed()).isEqualTo(existing);
    }

    /// A key past its expiry gets no grace, whatever was asked for: the answer is what was stored.
    @Test
    void revoke_answersTheStoredGrace() {
        store(active(System.currentTimeMillis() - 1));
        routes.handleRevokeKey(KEY_ID,
                               new ApiKeyRoutes.RevokeKeyRequest(false, HOUR, Option.some("test")))
              .await()
              .onFailure(cause -> fail("revocation failed: " + cause.message()))
              .onSuccess(response -> assertThat(response.toString()).contains("gracePeriodMs=0"));
        assertThat(committed().gracePeriodMs()).isZero();
    }

    private Promise<List<Object>> commit(List<KVCommand<AetherKey>> commands) {
        competing.forEach(Runnable::run);
        competing.clear();
        if (refuseWrites) {
            return Promise.success(List.of());
        }

        var results = kvStore.process(kvStore.createBatch(commands));

        if (loseNextAnswer) {
            loseNextAnswer = false;

            return Causes.cause("answer lost").promise();
        }

        return Promise.success(results);
    }

    /// A record takes its creation time from the clock in milliseconds: a create repeated within the same one builds the
    /// stored record again and counts as a write, not as a resend (#4633).
    private static void awaitClockPast(long millis) {
        while (System.currentTimeMillis() <= millis) {
            Thread.onSpinWait();
        }
    }

    private static void assertConflict(Promise<Object> answer) {
        answer.await()
              .onSuccess(response -> fail("the write was accepted: " + response))
              .onFailure(cause -> assertThat(((HttpStatusAware) cause).httpStatus()).isEqualTo(HttpStatus.CONFLICT));
    }

    private static ApiKeyRoutes.CreateKeyRequest createRequest(String hash) {
        return new ApiKeyRoutes.CreateKeyRequest(KEY_ID, hash, 0L, Option.some("CREATED"), Option.some("test"), Option.some("VIEWER"));
    }

    private static ApiKeyValue active(long expiresAt) {
        return ApiKeyValue.apiKeyValue(KEY_ID, "hash", 1L, expiresAt, "ACTIVE", -1L, 0L, "VIEWER");
    }

    private void store(ApiKeyValue value) {
        AetherKey key = ApiKeyKey.apiKeyKey(KEY_ID);

        kvStore.process(kvStore.createBatch(List.of(new Put<AetherKey, AetherValue>(key, value))));
    }

    private ApiKeyValue committed() {
        return (ApiKeyValue) kvStore.get(ApiKeyKey.apiKeyKey(KEY_ID))
                                    .unwrap();
    }

    private List<String> audits() {
        var actions = new ArrayList<String>();

        kvStore.forEach(ApiKeyAuditKey.class,
                        ApiKeyAuditValue.class,
                        (_, value) -> actions.add(value.action()));

        return actions;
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
