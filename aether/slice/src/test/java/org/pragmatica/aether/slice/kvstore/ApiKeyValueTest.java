// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.slice.kvstore;

import org.pragmatica.aether.slice.kvstore.AetherValue.ApiKeyValue;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;


/// The end of a key record: it is computed from `expiresAt`, `revokedAt` and the grace period, and a revocation takes
/// the earlier of the record's end and the requested one.
class ApiKeyValueTest {
    private static final long HOUR = 3_600_000L;
    private static final long NEVER = -1L;

    private final long now = System.currentTimeMillis();

    @Test
    void printedForm_leavesTheHashOut_andTheRecordKeepsIt() {
        var key = ApiKeyValue.apiKeyValue("key-1", "planted-hash", 1L, 2L, "ACTIVE", 3L, 4L, "ADMIN");

        assertThat(key.toString()).isEqualTo("ApiKeyValue[keyId=key-1, createdAt=1, expiresAt=2, status=ACTIVE, revokedAt=3,"
                                             + " gracePeriodMs=4, authorizationRole=ADMIN]");
        assertThat(key.keyHash()).isEqualTo("planted-hash");
    }

    @Test
    void isValidForAuth_activeWithoutExpiry_isTrue() {
        assertThat(active(NEVER).isValidForAuth()).isTrue();
    }

    @Test
    void isValidForAuth_activeBeforeExpiry_isTrue() {
        assertThat(active(now + HOUR).isValidForAuth()).isTrue();
    }

    @Test
    void isValidForAuth_activePastExpiry_isFalse() {
        assertThat(active(now - HOUR).isValidForAuth()).isFalse();
    }

    @Test
    void isValidForAuth_graceRunningPastExpiry_isFalse() {
        var key = revoked(now - HOUR, now - 2 * HOUR, 10 * HOUR);

        assertThat(key.isInGracePeriod()).isFalse();
        assertThat(key.isValidForAuth()).isFalse();
    }

    @Test
    void isValidForAuth_graceEndingAtTheLargestTime_isTrue() {
        assertThat(revoked(NEVER, now - HOUR, Long.MAX_VALUE - (now - HOUR)).isValidForAuth()).isTrue();
    }

    @Test
    void isValidForAuth_graceOverflowingTheEnd_isFalse() {
        assertThat(revoked(NEVER, now - HOUR, Long.MAX_VALUE - (now - HOUR) + 1).isValidForAuth()).isFalse();
        assertThat(revoked(NEVER, now - HOUR, Long.MAX_VALUE).isValidForAuth()).isFalse();
    }

    @Test
    void isValidForAuth_largeGracePastExpiry_isFalse() {
        assertThat(revoked(now - HOUR, now - 2 * HOUR, Long.MAX_VALUE - now).isValidForAuth()).isFalse();
    }

    /// The record may come from a node whose clock runs ahead of this one.
    @Test
    void isValidForAuth_revokedWithoutGraceAtALaterClock_isFalse() {
        assertThat(revoked(NEVER, now + HOUR, 0L).isValidForAuth()).isFalse();
    }

    /// No writer makes such a record; a restored backup can hold one.
    @Test
    void isValidForAuth_revokedWithoutRevocationTime_isFalse() {
        assertThat(revoked(NEVER, -1L, Long.MAX_VALUE).isValidForAuth()).isFalse();
    }

    @Test
    void withRevoked_activeWithoutExpiry_staysValidForTheGrace() {
        var revoked = active(NEVER).withRevoked(HOUR);

        assertThat(revoked.isRevoked()).isTrue();
        assertThat(revoked.isInGracePeriod()).isTrue();
        assertThat(revoked.isValidForAuth()).isTrue();
        assertThat(revoked.gracePeriodMs()).isEqualTo(HOUR);
    }

    @Test
    void withRevoked_immediate_isNotValid() {
        assertThat(active(NEVER).withRevoked(0L).isValidForAuth()).isFalse();
    }

    @Test
    void withRevoked_afterExpiry_isNotValid() {
        assertThat(active(now - HOUR).withRevoked(HOUR).isValidForAuth()).isFalse();
    }

    @Test
    void withRevoked_afterExpiredStatus_isNotValid() {
        assertThat(active(now - HOUR).withExpired().withRevoked(HOUR).isValidForAuth()).isFalse();
        assertThat(active(NEVER).withExpired().withRevoked(HOUR).isValidForAuth()).isFalse();
    }

    @Test
    void withRevoked_afterGraceEnd_isNotValid() {
        assertThat(revoked(NEVER, now - 2 * HOUR, HOUR).withRevoked(HOUR).isValidForAuth()).isFalse();
    }

    @Test
    void withRevoked_afterImmediateRevocation_isNotValid() {
        assertThat(active(NEVER).withRevoked(0L).withRevoked(HOUR).isValidForAuth()).isFalse();
    }

    @Test
    void withRevoked_secondWithLongerGrace_keepsTheEarlierEnd() {
        var first = revoked(NEVER, now - HOUR, 2 * HOUR);
        var second = first.withRevoked(10 * HOUR);

        assertThat(second.isValidForAuth()).isTrue();
        assertThat(second.revokedAt()).isEqualTo(first.revokedAt());
        assertThat(endOf(second)).isEqualTo(endOf(first));
    }

    @Test
    void withRevoked_secondWithShorterGrace_bringsTheEndCloser() {
        var first = revoked(NEVER, now - HOUR, 10 * HOUR);
        var second = first.withRevoked(HOUR);

        assertThat(second.isValidForAuth()).isTrue();
        assertThat(endOf(second)).isBetween(now + HOUR, System.currentTimeMillis() + HOUR);
    }

    @Test
    void withRevoked_secondImmediate_isNotValid() {
        assertThat(revoked(NEVER, now - HOUR, 10 * HOUR).withRevoked(0L).isValidForAuth()).isFalse();
    }

    @Test
    void withRevoked_graceReachingPastExpiry_endsAtExpiry() {
        var revoked = active(now + HOUR).withRevoked(10 * HOUR);

        assertThat(revoked.isValidForAuth()).isTrue();
        assertThat(endOf(revoked)).isEqualTo(now + HOUR);
    }

    @Test
    void withRevoked_unboundedGrace_staysValidWithoutOverflow() {
        var revoked = active(NEVER).withRevoked(Long.MAX_VALUE);

        assertThat(revoked.isValidForAuth()).isTrue();
        assertThat(endOf(revoked)).isPositive();
    }

    @Test
    void withExpired_duringGrace_isNotValid() {
        assertThat(active(NEVER).withRevoked(HOUR).withExpired().isValidForAuth()).isFalse();
    }

    private ApiKeyValue active(long expiresAt) {
        return key(expiresAt, "ACTIVE", NEVER, 0L);
    }

    private ApiKeyValue revoked(long expiresAt, long revokedAt, long gracePeriodMs) {
        return key(expiresAt, "REVOKED", revokedAt, gracePeriodMs);
    }

    private ApiKeyValue key(long expiresAt, String status, long revokedAt, long gracePeriodMs) {
        return ApiKeyValue.apiKeyValue("key-1",
                                       "hash",
                                       now - 24 * HOUR,
                                       expiresAt,
                                       status,
                                       revokedAt,
                                       gracePeriodMs,
                                       "VIEWER");
    }

    private static long endOf(ApiKeyValue key) {
        return key.revokedAt() + key.gracePeriodMs();
    }
}
