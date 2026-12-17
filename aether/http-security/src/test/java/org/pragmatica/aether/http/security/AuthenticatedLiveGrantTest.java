// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.

package org.pragmatica.aether.http.security;

import java.lang.reflect.Method;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;
import org.pragmatica.aether.config.ApiKeyEntry;
import org.pragmatica.aether.http.handler.HttpRequestContext;
import org.pragmatica.aether.http.handler.security.SecurityPolicy;
import org.pragmatica.aether.http.security.AdminGrant.RequestScope;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Result;

import static org.assertj.core.api.Assertions.assertThat;

/// #3907, RULING C-3907-1: a grant read from a held [Authenticated] after its request scope ended is refused, by the
/// accessor itself. [Authenticated#liveGrant()] is the only way to a grant that a route holding an `Authenticated` has.
class AuthenticatedLiveGrantTest {
    private static final String ADMIN_KEY = "admin-key-12345";
    private static final String OPERATOR_KEY = "operator-key-67890";
    private static final HttpAuthenticator VALIDATOR = HttpAuthenticator.apiKeyValidator(Map.of(
        ADMIN_KEY, ApiKeyEntry.apiKeyEntry("admin-svc", Set.of("service"), "ADMIN"),
        OPERATOR_KEY, ApiKeyEntry.apiKeyEntry("operator-svc", Set.of("service"), "OPERATOR")));

    @Test
    void liveGrant_heldAuthenticatedUsedAfterScopeEnded_isRefused() {
        var held = new AtomicReference<Authenticated>();

        RequestScope.requestScope().run(() -> held.set(authenticatedFor(ADMIN_KEY)));

        var refusedAsDead = held.get().liveGrant().fold(cause -> cause == SecurityError.DEAD_GRANT, _ -> false);

        assertThat(held.get().liveGrant().isFailure()).as("a grant read after its request ended is refused").isTrue();
        assertThat(refusedAsDead).as("the refusal is DEAD_GRANT").isTrue();
    }

    @Test
    void liveGrant_authenticatedMintedOutsideAnyScope_isRefused() {
        assertThat(authenticatedFor(ADMIN_KEY).liveGrant().isFailure()).as("a grant born outside a scope is dead").isTrue();
    }

    @Test
    void liveGrant_insideItsScope_returnsTheGrant() {
        var granted = new AtomicReference<Option<AdminGrant>>(Option.none());

        RequestScope.requestScope().run(() -> authenticatedFor(ADMIN_KEY).liveGrant().onSuccess(granted::set));

        assertThat(granted.get().isPresent()).as("a live grant is handed out inside its scope").isTrue();
    }

    /// The request scope is a ScopedValue: a plain thread does not inherit it, so a handler that resolves the grant after
    /// hopping executors is refused even while the request is still running (RULING C-3907-2).
    @Test
    void liveGrant_calledOffTheRequestThread_isRefusedEvenInsideTheScope() {
        var offThread = new AtomicReference<Result<Option<AdminGrant>>>();
        var onThread = new AtomicReference<Result<Option<AdminGrant>>>();

        RequestScope.requestScope().run(() -> {
            var authenticated = authenticatedFor(ADMIN_KEY);
            var worker = Thread.ofPlatform().unstarted(() -> offThread.set(authenticated.liveGrant()));

            onThread.set(authenticated.liveGrant());
            worker.start();
            joinQuietly(worker);
        });

        assertThat(onThread.get().isSuccess()).as("control: the same call on the request thread is served").isTrue();
        assertThat(offThread.get()).as("the off-thread call ran").isNotNull();
        var refusedAsDead = offThread.get().fold(cause -> cause == SecurityError.DEAD_GRANT, _ -> false);

        assertThat(refusedAsDead).as("off-thread is refused as DEAD_GRANT").isTrue();
    }

    @Test
    void deadGrant_clientMessageIsGenericAndTheMessageKeepsTheDetail() {
        assertThat(SecurityError.DEAD_GRANT.clientMessage()).isEqualTo("Internal error");
        assertThat(SecurityError.DEAD_GRANT.message()).contains("grant", "scope");
    }

    @Test
    void liveGrant_noGrantMinted_isNoneNotARefusal() {
        var held = new AtomicReference<Authenticated>();

        RequestScope.requestScope().run(() -> held.set(authenticatedFor(OPERATOR_KEY)));

        assertThat(held.get().liveGrant().map(Option::isPresent).or(true)).as("an OPERATOR request has no grant to refuse").isFalse();
    }

    /// The raw grant must not stay reachable beside the gated accessor: a route holding an `Authenticated` would skip
    /// the liveness check by reading it.
    @Test
    void authenticated_publicApi_exposesTheGrantOnlyThroughTheGatedAccessor() {
        var exposing = Arrays.stream(Authenticated.class.getMethods())
                             .filter(AuthenticatedLiveGrantTest::returnsGrant)
                             .map(Method::getName)
                             .toList();

        assertThat(exposing).as("public methods of Authenticated that return an AdminGrant").isEqualTo(List.of("liveGrant"));
    }

    private static void joinQuietly(Thread worker) {
        try {
            worker.join();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static boolean returnsGrant(Method method) {
        return method.getGenericReturnType().getTypeName().contains("AdminGrant");
    }

    private static Authenticated authenticatedFor(String key) {
        return VALIDATOR.authenticate(request(key), SecurityPolicy.authenticated()).unwrap();
    }

    private static HttpRequestContext request(String key) {
        return HttpRequestContext.httpRequestContext("/test", "GET", Map.of(), Map.of("X-API-Key", List.of(key)), new byte[0], "test-request-id");
    }
}
