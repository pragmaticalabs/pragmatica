// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.http.adapter;

import java.time.Duration;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.pragmatica.aether.http.handler.HttpRequestContext;
import org.pragmatica.aether.http.handler.HttpResponseData;
import org.pragmatica.aether.resource.token.JwtClaims;
import org.pragmatica.http.HttpError;
import org.pragmatica.http.ProblemDetailJson;
import org.pragmatica.http.routing.Route;
import org.pragmatica.json.JsonMapper;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Result;

import static org.assertj.core.api.Assertions.assertThat;
import static org.pragmatica.lang.io.TimeSpan.timeSpan;

/// Ruling C-4040-2: a slice route that fails with the cause of an invalid [JwtClaims] answers what the same refusal
/// answered when it was a `SecurityError.InvalidCredentials`: 401, `application/problem+json`, the `type` `security-error.invalid-credentials` derived for it, and
/// the refusal's fixed client text as `detail`. Failing input: the claims cause answering 500 (it was not
/// `HttpStatusAware`). Every row builds the cause through the real [JwtClaims#jwtClaims], so the test names no
/// `resource-api` cause type.
class SliceRouterJwtClaimsErrorTest {
    private static final String INVALID_CREDENTIALS_TYPE = "urn:pragmatica:problem:security-error.invalid-credentials";
    private static final Duration MINUTE = Duration.ofMinutes(1);
    private static final String LIFETIME_TEXT = "JWT lifetime must be positive and at most PT87600H";
    private static final String RESERVED_TEXT = "JWT extra claims may not set registered claims";

    @Test
    void blankSubject_is401_withItsFixedText() {
        assertRefusal(JwtClaims.jwtClaims(" ", MINUTE, Map.of()), "JWT subject is blank");
    }

    @Test
    void lifetimeOutOfRange_is401_withItsFixedText() {
        assertRefusal(JwtClaims.jwtClaims("u", Duration.ZERO, Map.of()), LIFETIME_TEXT);
    }

    @Test
    void reservedClaim_is401_withItsFixedText_andNeverTheCallersValue() {
        assertRefusal(JwtClaims.jwtClaims("u", MINUTE, Map.of("exp", "caller-supplied-value")), RESERVED_TEXT);
    }

    @Test
    void severalFailures_are401_withEveryFixedText() {
        assertRefusal(JwtClaims.jwtClaims(" ", Duration.ZERO, Map.of("exp", 1L)),
                      "Composite:\n  JWT subject is blank\n  " + LIFETIME_TEXT + "\n  " + RESERVED_TEXT);
    }

    private static void assertRefusal(Result<JwtClaims> claims, String text) {
        var cause = claims.fold(c -> c, _ -> (Cause) null);

        assertThat(cause).as("the claims must be refused").isNotNull();

        var response = send(Route.<String> get("/thing").withoutParameters().to(_ -> cause.<String> promise()).asJson());
        var problem = ProblemDetailJson.CODEC.decode(response.body()).unwrap();

        assertThat(response.statusCode()).isEqualTo(401);
        assertThat(response.headers().getOrDefault("Content-Type", "<none>")).startsWith("application/problem+json");
        assertThat(problem.status()).isEqualTo(401);
        assertThat(problem.type()).as("the type InvalidCredentials derived, not a jwt-claims-error one").isEqualTo(INVALID_CREDENTIALS_TYPE);
        assertThat(problem.detail().or("")).isEqualTo(text).isEqualTo(HttpError.clientMessage(cause));
    }

    private static HttpResponseData send(Route<?> route) {
        var router = SliceRouter.sliceRouter(route, ErrorMapper.defaultMapper(), JsonMapper.defaultJsonMapper());

        return router.handle(HttpRequestContext.httpRequestContext("/thing", "GET", Map.of(), Map.of(), "req_test"))
                     .await(timeSpan(5).seconds())
                     .unwrap();
    }
}
