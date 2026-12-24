// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.

package org.pragmatica.aether.http.security;

import org.junit.jupiter.api.Test;
import org.pragmatica.aether.config.ApiKeyEntry;
import org.pragmatica.aether.http.handler.HttpRequestContext;
import org.pragmatica.aether.http.handler.security.AuthorizationRole;
import org.pragmatica.aether.http.handler.security.Role;
import org.pragmatica.aether.http.handler.security.SecurityContext;
import org.pragmatica.aether.http.handler.security.SecurityPolicy;
import org.pragmatica.lang.Option;

import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.fail;

class ApiKeySecurityValidatorTest {
    private static final String VALID_KEY = "test-api-key-12345";
    private static final String INVALID_KEY = "invalid-key-67890";
    private static final Set<String> VALID_KEYS = Set.of(VALID_KEY, "another-valid-key");

    @Test
    void validate_allowsAnonymousAccess_forPublicRoute() {
        var validator = HttpAuthenticator.apiKeyValidator(VALID_KEYS);
        var request = createRequest(Map.of());

        validator.validate(request, SecurityPolicy.publicRoute())
                 .onFailureRun(() -> fail("Expected success"))
                 .onSuccess(context -> {
                     assertThat(context.isAuthenticated()).isFalse();
                     assertThat(context.principal().isAnonymous()).isTrue();
                 });
    }

    @Test
    void validate_succeeds_forValidApiKey() {
        var validator = HttpAuthenticator.apiKeyValidator(VALID_KEYS);
        var request = createRequest(Map.of("X-API-Key", List.of(VALID_KEY)));

        validator.validate(request, SecurityPolicy.apiKeyRequired())
                 .onFailureRun(() -> fail("Expected success"))
                 .onSuccess(context -> {
                     assertThat(context.isAuthenticated()).isTrue();
                     assertThat(context.principal().isApiKey()).isTrue();
                     assertThat(context.principal().value()).startsWith("api-key:key-");
                 });
    }

    @Test
    void validate_fails_forInvalidApiKey() {
        var validator = HttpAuthenticator.apiKeyValidator(VALID_KEYS);
        var request = createRequest(Map.of("X-API-Key", List.of(INVALID_KEY)));

        validator.validate(request, SecurityPolicy.apiKeyRequired())
                 .onSuccessRun(() -> fail("Expected failure"))
                 .onFailure(cause -> {
                     assertThat(cause).isInstanceOf(SecurityError.InvalidCredentials.class);
                     assertThat(cause.message()).contains("Invalid API key");
                 });
    }

    @Test
    void validate_fails_forMissingApiKey() {
        var validator = HttpAuthenticator.apiKeyValidator(VALID_KEYS);
        var request = createRequest(Map.of());

        validator.validate(request, SecurityPolicy.apiKeyRequired())
                 .onSuccessRun(() -> fail("Expected failure"))
                 .onFailure(cause -> {
                     assertThat(cause).isInstanceOf(SecurityError.MissingCredentials.class);
                     assertThat(cause.message()).contains("X-API-Key");
                 });
    }

    @Test
    void validate_succeeds_forCaseInsensitiveHeader() {
        var validator = HttpAuthenticator.apiKeyValidator(VALID_KEYS);
        var request = createRequest(Map.of("x-api-key", List.of(VALID_KEY)));

        validator.validate(request, SecurityPolicy.apiKeyRequired())
                 .onFailureRun(() -> fail("Expected success"))
                 .onSuccess(context -> {
                     assertThat(context.isAuthenticated()).isTrue();
                 });
    }

    @Test
    void validate_succeeds_forNamedKeyEntry() {
        var entries = Map.of(
            VALID_KEY, ApiKeyEntry.apiKeyEntry("my-service", Set.of("admin", "service"))
        );
        var validator = HttpAuthenticator.apiKeyValidator(entries);
        var request = createRequest(Map.of("X-API-Key", List.of(VALID_KEY)));

        validator.validate(request, SecurityPolicy.apiKeyRequired())
                 .onFailureRun(() -> fail("Expected success"))
                 .onSuccess(context -> {
                     assertThat(context.isAuthenticated()).isTrue();
                     assertThat(context.principal().isApiKey()).isTrue();
                     assertThat(context.principal().value()).isEqualTo("api-key:my-service");
                     assertThat(context.hasRole(Role.ADMIN)).isTrue();
                     assertThat(context.hasRole(Role.SERVICE)).isTrue();
                 });
    }

    @Test
    void validate_sameKeyAlwaysProducesSameResult() {
        var validator = HttpAuthenticator.apiKeyValidator(VALID_KEYS);
        var request1 = createRequest(Map.of("X-API-Key", List.of(VALID_KEY)));
        var request2 = createRequest(Map.of("X-API-Key", List.of(VALID_KEY)));

        var result1 = validator.validate(request1, SecurityPolicy.apiKeyRequired());
        var result2 = validator.validate(request2, SecurityPolicy.apiKeyRequired());

        result1.onFailureRun(() -> fail("Expected success for request1"))
               .onSuccess(ctx1 ->
                   result2.onFailureRun(() -> fail("Expected success for request2"))
                          .onSuccess(ctx2 -> {
                              assertThat(ctx1.principal().value()).isEqualTo(ctx2.principal().value());
                              assertThat(ctx1.roles()).isEqualTo(ctx2.roles());
                          }));
    }

    @Test
    void validate_differentKeysProduceDifferentSecurityContexts() {
        var key1 = "first-key-value";
        var key2 = "second-key-value";
        var entries = Map.of(
            key1, ApiKeyEntry.apiKeyEntry("first-svc", Set.of("admin")),
            key2, ApiKeyEntry.apiKeyEntry("second-svc", Set.of("service"))
        );
        var validator = HttpAuthenticator.apiKeyValidator(entries);

        var request1 = createRequest(Map.of("X-API-Key", List.of(key1)));
        var request2 = createRequest(Map.of("X-API-Key", List.of(key2)));

        var result1 = validator.validate(request1, SecurityPolicy.apiKeyRequired());
        var result2 = validator.validate(request2, SecurityPolicy.apiKeyRequired());

        result1.onFailureRun(() -> fail("Expected success for key1"))
               .onSuccess(ctx1 ->
                   result2.onFailureRun(() -> fail("Expected success for key2"))
                          .onSuccess(ctx2 -> {
                              assertThat(ctx1.principal().value()).isNotEqualTo(ctx2.principal().value());
                              assertThat(ctx1.principal().value()).isEqualTo("api-key:first-svc");
                              assertThat(ctx2.principal().value()).isEqualTo("api-key:second-svc");
                          }));
    }

    @Test
    void validate_succeeds_forAuthenticatedPolicy_withValidApiKey() {
        var validator = HttpAuthenticator.apiKeyValidator(VALID_KEYS);
        var request = createRequest(Map.of("X-API-Key", List.of(VALID_KEY)));

        validator.validate(request, SecurityPolicy.authenticated())
                 .onFailureRun(() -> fail("Expected success"))
                 .onSuccess(context -> {
                     assertThat(context.isAuthenticated()).isTrue();
                     assertThat(context.principal().isApiKey()).isTrue();
                 });
    }

    @Test
    void validate_fails_forAuthenticatedPolicy_withMissingApiKey() {
        var validator = HttpAuthenticator.apiKeyValidator(VALID_KEYS);
        var request = createRequest(Map.of());

        validator.validate(request, SecurityPolicy.authenticated())
                 .onSuccessRun(() -> fail("Expected failure"))
                 .onFailure(cause -> assertThat(cause).isInstanceOf(SecurityError.MissingCredentials.class));
    }

    @Test
    void validate_succeeds_forRoleRequiredPolicy_withValidApiKey() {
        var validator = HttpAuthenticator.apiKeyValidator(VALID_KEYS);
        var request = createRequest(Map.of("X-API-Key", List.of(VALID_KEY)));

        validator.validate(request, SecurityPolicy.roleRequired("admin"))
                 .onFailureRun(() -> fail("Expected success"))
                 .onSuccess(context -> {
                     assertThat(context.isAuthenticated()).isTrue();
                     assertThat(context.principal().isApiKey()).isTrue();
                 });
    }

    @Test
    void validate_fails_forRoleRequiredPolicy_withMissingApiKey() {
        var validator = HttpAuthenticator.apiKeyValidator(VALID_KEYS);
        var request = createRequest(Map.of());

        validator.validate(request, SecurityPolicy.roleRequired("admin"))
                 .onSuccessRun(() -> fail("Expected failure"))
                 .onFailure(cause -> assertThat(cause).isInstanceOf(SecurityError.MissingCredentials.class));
    }

    @Test
    void validate_denies_forBearerTokenPolicy_thisNodeCannotEnforceIt() {
        // #866 review G1. This arm used to return SUCCESS with an anonymous, unauthenticated context
        // and no credential inspected — the old test asserted exactly that ("wrong validator type
        // passes through", isAuthenticated() == false) and so blessed a total authentication bypass.
        //
        // BEARER_TOKEN is unreachable from routes.toml (RouteSecurityLevel parses only
        // public/authenticated/role/unspecified) and unreachable from globalSecurityPolicy(), which
        // can only produce the policy matching the mode. Its ONE producer is an operator security
        // override. So under security_mode = "api-key" an operator overriding a route to
        // "bearer_token" — which reads as a lock-down, and which the routes listing then reports as
        // BEARER_TOKEN — served the route to anyone. Denying is the honest outcome: this node cannot
        // enforce what was asked for.
        var validator = HttpAuthenticator.apiKeyValidator(VALID_KEYS);
        var request = createRequest(Map.of());

        validator.validate(request, SecurityPolicy.bearerTokenRequired())
                 .onSuccessRun(() -> fail("Expected failure — a policy this node cannot enforce must deny, not grant"))
                 .onFailure(cause -> assertThat(cause).isInstanceOf(SecurityError.MissingCredentials.class));
    }

    @Test
    void validate_denies_forBearerTokenPolicy_evenWithAValidApiKeyPresented() {
        // The bypass did not depend on the caller being anonymous: a valid API key is still not a
        // bearer token, so presenting one must not satisfy a BEARER_TOKEN policy either.
        var validator = HttpAuthenticator.apiKeyValidator(VALID_KEYS);
        var request = createRequest(Map.of("X-API-Key", List.of(VALID_KEY)));

        validator.validate(request, SecurityPolicy.bearerTokenRequired())
                 .onSuccessRun(() -> fail("Expected failure — an API key does not satisfy a BEARER_TOKEN policy"))
                 .onFailure(cause -> assertThat(cause).isInstanceOf(SecurityError.MissingCredentials.class));
    }

    @Test
    void validate_denies_forUnspecifiedPolicy() {
        // #763/#772 review: Unspecified is a codegen-only sentinel that AppHttpServer resolves to a
        // concrete policy before dispatch — it should never reach a validator directly. Pre-fix, the
        // exhaustiveness-only `default` arm granted access unconditionally for it; it must deny.
        var validator = HttpAuthenticator.apiKeyValidator(VALID_KEYS);
        var request = createRequest(Map.of("X-API-Key", List.of(VALID_KEY)));

        validator.validate(request, SecurityPolicy.unspecified())
                 .onSuccessRun(() -> fail("Expected failure — unresolved policy must deny, not grant"))
                 .onFailure(cause -> assertThat(cause).isInstanceOf(SecurityError.MissingCredentials.class));
    }

    @Test
    void authenticate_mintsGrant_forAdminAuthorizationRoleKey() {
        assertThat(grantFor(ApiKeyEntry.apiKeyEntry("admin-svc", Set.of("service"), "ADMIN")).isPresent())
            .as("an ADMIN authorization role mints, whatever the roles").isTrue();
    }

    @Test
    void authenticate_mintsNone_forOperatorKey() {
        assertThat(grantFor(ApiKeyEntry.apiKeyEntry("operator-svc", Set.of("service"), "OPERATOR")).isPresent())
            .as("an OPERATOR key mints no grant").isFalse();
    }

    @Test
    void authenticate_mintsNone_forOperatorKeyCarryingAdminRole() {
        assertThat(grantFor(ApiKeyEntry.apiKeyEntry("operator-svc", Set.of("admin"), "OPERATOR")).isPresent())
            .as("roles() never mints: only the authorization role does").isFalse();
    }

    @Test
    void validate_matchesAuthenticateContext_forAdminKey() {
        var validator = HttpAuthenticator.apiKeyValidator(Map.of(
            VALID_KEY, ApiKeyEntry.apiKeyEntry("admin-svc", Set.of("service"), "ADMIN")));
        var request = createRequest(Map.of("X-API-Key", List.of(VALID_KEY)));

        assertThat(validator.validate(request, SecurityPolicy.authenticated()).map(SecurityContext::authorizationRole)
                            .or(AuthorizationRole.VIEWER))
            .isEqualTo(AuthorizationRole.ADMIN);
    }

    @Test
    void authenticate_mintsNone_onAnonymousPaths_whileAnAdminKeyIsConfigured() {
        var validator = HttpAuthenticator.apiKeyValidator(Map.of(
            VALID_KEY, ApiKeyEntry.apiKeyEntry("admin-svc", Set.of("service"), "ADMIN")));
        var anonymous = createRequest(Map.of());

        assertThat(validator.authenticate(anonymous, SecurityPolicy.publicRoute()).map(Authenticated::mintedGrant).or(Option.none()).isPresent())
            .as("the Public path is anonymous: it mints no grant").isFalse();
        assertThat(validator.authenticate(anonymous, SecurityPolicy.optional()).map(Authenticated::mintedGrant).or(Option.none()).isPresent())
            .as("the OptionalAuth path with no key is anonymous: it mints no grant").isFalse();
    }

    private Option<AdminGrant> grantFor(ApiKeyEntry entry) {
        var validator = HttpAuthenticator.apiKeyValidator(Map.of(VALID_KEY, entry));
        var request = createRequest(Map.of("X-API-Key", List.of(VALID_KEY)));

        return validator.authenticate(request, SecurityPolicy.authenticated())
                        .onFailureRun(() -> fail("Expected success"))
                        .map(Authenticated::mintedGrant)
                        .or(Option.none());
    }

    private HttpRequestContext createRequest(Map<String, List<String>> headers) {
        return HttpRequestContext.httpRequestContext("/test",
                                                     "GET",
                                                     Map.of(),
                                                     headers,
                                                     new byte[0],
                                                     "test-request-id");
    }
}
