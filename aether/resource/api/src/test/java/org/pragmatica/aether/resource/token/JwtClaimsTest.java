// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.

package org.pragmatica.aether.resource.token;

import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.pragmatica.http.HttpStatus;
import org.pragmatica.http.HttpStatusAware;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Result;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// #2895 claims construction as it reaches a slice (ruling C-4040-1): every refusal is a [JwtClaimsError] (this API
/// has no dependency on the runtime's security module), the lifetime bound holds, and the client text of every
/// refusal is fixed (ruling C-2108-1), never carrying a caller-supplied claim name.
class JwtClaimsTest {
    private static final Duration MINUTE = Duration.ofMinutes(1);

    private static Cause failureOf(Result<?> result) {
        return result.fold(c -> c, _ -> (Cause) null);
    }

    private static void assertRefused(Result<?> result, Class<? extends JwtClaimsError> type, String text) {
        var cause = failureOf(result);

        assertThat(cause).isInstanceOf(type);
        assertThat(cause.message()).contains(text);
    }

    @Test
    void everyReservedClaim_isRefusedInExtras_asReservedClaims() {
        assertThat(JwtClaims.RESERVED).containsExactlyInAnyOrder("iss", "aud", "sub", "iat", "exp", "nbf");
        JwtClaims.RESERVED.forEach(name -> assertRefused(JwtClaims.jwtClaims("u", MINUTE, Map.of(name, "x")),
                                                         JwtClaimsError.ReservedClaims.class, name));
    }

    @Test
    void claimsFailures_areTypedClaimsErrors() {
        assertRefused(JwtClaims.jwtClaims(" ", MINUTE, Map.of()), JwtClaimsError.BlankSubject.class, "subject");
        assertRefused(JwtClaims.jwtClaims("u", Duration.ZERO, Map.of()), JwtClaimsError.LifetimeOutOfRange.class, "lifetime");
        assertRefused(JwtClaims.jwtClaims("u", MINUTE.negated(), Map.of()), JwtClaimsError.LifetimeOutOfRange.class, "lifetime");
    }

    @Test
    void hugeLifetime_isRefusedAtClaimsConstruction_andTheBoundItselfIsAccepted() {
        assertRefused(JwtClaims.jwtClaims("u", Duration.ofSeconds(Long.MAX_VALUE), Map.of()),
                      JwtClaimsError.LifetimeOutOfRange.class, "lifetime");
        assertRefused(JwtClaims.jwtClaims("u", JwtClaims.MAX_LIFETIME.plusSeconds(1), Map.of()),
                      JwtClaimsError.LifetimeOutOfRange.class, "lifetime");
        assertThat(JwtClaims.jwtClaims("u", JwtClaims.MAX_LIFETIME, Map.of()).isSuccess()).isTrue();
    }

    @Test
    void severalFailures_arriveAsOneClaimsError_namingEveryCheck() {
        var cause = failureOf(JwtClaims.jwtClaims(" ", Duration.ZERO, Map.of("exp", 1L)));

        assertThat(cause).isInstanceOf(JwtClaimsError.Several.class);
        assertThat(cause.message()).contains("subject", "lifetime", "exp");
    }

    @Test
    void clientText_isFixedPerFailureClass_andNeverCarriesTheCallersClaimNames() {
        var reserved = failureOf(JwtClaims.jwtClaims("u", MINUTE, Map.of("exp", "caller-supplied-value")));

        assertThat(reserved.clientMessage()).isEqualTo("JWT extra claims may not set registered claims");
        assertThat(failureOf(JwtClaims.jwtClaims(" ", MINUTE, Map.of())).clientMessage()).isEqualTo("JWT subject is blank");
        assertThat(failureOf(JwtClaims.jwtClaims("u", Duration.ZERO, Map.of())).clientMessage())
            .isEqualTo("JWT lifetime must be positive and at most PT87600H");
    }

    @Test
    void everyRefusal_declaresTheHttp401TheInvalidCredentialsItReplacedAnswered() {
        var refusals = List.of(failureOf(JwtClaims.jwtClaims(" ", MINUTE, Map.of())),
                               failureOf(JwtClaims.jwtClaims("u", Duration.ZERO, Map.of())),
                               failureOf(JwtClaims.jwtClaims("u", MINUTE, Map.of("exp", 1L))),
                               failureOf(JwtClaims.jwtClaims(" ", Duration.ZERO, Map.of("exp", 1L))));

        assertThat(refusals).allSatisfy(cause -> assertThat(cause).isInstanceOf(HttpStatusAware.class));
        assertThat(refusals).allSatisfy(cause -> assertThat(((HttpStatusAware) cause).httpStatus()).isEqualTo(HttpStatus.UNAUTHORIZED));
    }

    @Test
    void claims_copyTheCallersMap_andExposeAnUnmodifiableOne() {
        var source = new HashMap<String, Object>(Map.of("a", "1"));
        var claims = JwtClaims.jwtClaims("u", MINUTE, source).unwrap();

        source.put("b", "2");

        assertThat(claims.extra()).containsOnlyKeys("a");
        assertThatThrownBy(() -> claims.extra().put("c", "3"))
                                       .isInstanceOf(UnsupportedOperationException.class);
    }
}
