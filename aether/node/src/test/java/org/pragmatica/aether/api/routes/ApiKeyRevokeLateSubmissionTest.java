// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.api.routes;

import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.pragmatica.aether.api.routes.ApiKeyRoutes.RevokeKeyRequest;
import org.pragmatica.aether.slice.kvstore.AetherKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.ApiKeyKey;
import org.pragmatica.aether.slice.kvstore.AetherValue.ApiKeyValue;
import org.pragmatica.cluster.state.kvstore.DecidedWrite;
import org.pragmatica.cluster.state.kvstore.KVCommand;
import org.pragmatica.http.HttpStatus;
import org.pragmatica.http.HttpStatusAware;
import org.pragmatica.lang.Result;
import org.pragmatica.messaging.Message;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.fail;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.after;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

/// #4334: a revocation that arrives late is refused, and nothing of it is applied. Red when the refusal is the answer although the key can still
/// be revoked, or when the answer is a success the committed row does not show.
class ApiKeyRevokeLateSubmissionTest {
    private static final String KEY_ID = "key-1";
    private static final ApiKeyKey KEY = ApiKeyKey.apiKeyKey(KEY_ID);
    private static final ApiKeyValue ACTIVE = ApiKeyValue.apiKeyValue(KEY_ID, "hash-1", 0L, "ADMIN");
    private static final ApiKeyValue ROTATED = ApiKeyValue.apiKeyValue(KEY_ID, "hash-2", 0L, "ADMIN");
    private static final RevokeKeyRequest NOW = new RevokeKeyRequest(true, 0L, "test");

    private final LateSubmissions cluster = new LateSubmissions();
    private final ApiKeyRoutes routes = ApiKeyRoutes.apiKeyRoutes(cluster::node, Map::of);

    @BeforeEach
    void setUp() {
        cluster.commit(List.of(put(ACTIVE)));
    }

    @AfterEach
    void tearDown() {
        routes.stop();
    }

    @Test
    void aRevocationOvertakenByANewerKey_revokesTheNewerKey() {
        cluster.overtakenBy(put(ROTATED));

        revoke(NOW).onFailure(cause -> fail(cause.message()));

        assertThat(held().isRevoked()).as("success is only answered for a revoked row").isTrue();
        assertThat(held().keyHash()).as("the newer key is the one revoked").isEqualTo("hash-2");
    }

    @Test
    void aRevocationOvertakenByALongerGrace_endsTheKeyAsAsked() {
        cluster.overtakenBy(put(ACTIVE.withRevoked(3_600_000L)));

        revoke(NOW).onFailure(cause -> fail(cause.message()));

        assertThat(held().isValidForAuth()).as("an immediate revocation leaves no grace").isFalse();
    }

    @Test
    void aRevocationOvertakenByAnotherOneThatEndsNoLater_isDoneWithoutASecondWrite() {
        cluster.overtakenBy(put(ACTIVE.withRevoked(0L)));

        revoke(new RevokeKeyRequest(false, 60_000L, "test")).onFailure(cause -> fail(cause.message()));

        assertThat(cluster.writes).as("the refused submission only").hasSize(1);
        assertThat(held().isValidForAuth()).as("the key is not given a grace period it had lost").isFalse();
    }

    @Test
    void aRevocationOvertakenByTheExpiry_isReported_andTheExpiredKeyStays() {
        cluster.overtakenBy(put(ACTIVE.withExpired()));

        var result = revoke(new RevokeKeyRequest(false, 60_000L, "test"));

        assertThat(message(result)).contains("expired").contains("nothing was changed");
        assertThat(held().isValidForAuth()).as("a grace period must not make an expired key valid again").isFalse();
    }

    @Test
    void aRevocationOvertakenEveryTime_isAnErrorThatSaysNothingWasChanged() {
        cluster.alwaysOvertaken();

        var result = revoke(NOW);

        assertThat(message(result)).contains("NOT revoked").contains("changed nothing");
        result.onFailure(cause -> assertThat(((HttpStatusAware) cause).httpStatus()).isEqualTo(HttpStatus.CONFLICT));
        assertThat(held().isActive()).isTrue();
    }

    @Test
    void aRevocationThatCommittedNothing_emitsNoEvent() {
        cluster.alwaysOvertaken();
        var node = cluster.node();

        ApiKeyRoutes.apiKeyRoutes(() -> node, Map::of).handleRevokeKey(KEY_ID, NOW).await().onSuccess(response -> fail("answered as done: " + response));

        verify(node, after(500).never()).route(any(Message.class));
        assertThat(cluster.writes).as("one retry authority").hasSize(DecidedWrite.MAX_SUBMISSIONS);
    }

    @Test
    void aRevocationSomebodyElseCommitted_emitsNoSecondEvent() {
        cluster.overtakenBy(put(ACTIVE.withRevoked(0L)));
        var node = cluster.node();

        ApiKeyRoutes.apiKeyRoutes(() -> node, Map::of).handleRevokeKey(KEY_ID, NOW).await().onFailure(cause -> fail(cause.message()));

        verify(node, after(500).never()).route(any(Message.class));
    }

    @Test
    void aRevocationCommittedOnTheSecondSubmission_emitsOneEvent() {
        cluster.overtakenBy(put(ROTATED));
        var node = cluster.node();

        ApiKeyRoutes.apiKeyRoutes(() -> node, Map::of).handleRevokeKey(KEY_ID, NOW).await().onFailure(cause -> fail(cause.message()));

        verify(node, after(500).times(1)).route(any(Message.class));
    }

    private Result<Object> revoke(RevokeKeyRequest request) {
        return routes.handleRevokeKey(KEY_ID, request).await();
    }

    private ApiKeyValue held() {
        return cluster.held(KEY, ApiKeyValue.class);
    }

    private static String message(Result<Object> result) {
        return result.fold(cause -> cause.message(), response -> fail("answered as done: " + response));
    }

    private static KVCommand<AetherKey> put(ApiKeyValue value) {
        return new KVCommand.Put<>(KEY, value);
    }
}
