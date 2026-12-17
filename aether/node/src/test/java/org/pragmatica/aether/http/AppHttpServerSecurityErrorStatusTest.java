// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.

package org.pragmatica.aether.http;

import org.junit.jupiter.api.Test;
import org.pragmatica.aether.http.security.SecurityError;
import org.pragmatica.http.HttpStatus;
import org.pragmatica.http.ProblemType;

import static org.assertj.core.api.Assertions.assertThat;

/// #2926: the app-HTTP status and client text of EVERY [SecurityError] case. Direct and forwarded refusals share this
/// one mapping. 401 = unauthenticated, 403 = authenticated but lacking a role; the text never says which check failed.
class AppHttpServerSecurityErrorStatusTest {
    @Test
    void everyPresentedButRefusedCredential_is401_andTheTextHidesWhichCheckFailed() {
        var refused = new SecurityError[] {SecurityError.INVALID_API_KEY,
                                           SecurityError.MALFORMED_TOKEN,
                                           new SecurityError.SignatureInvalid("sig detail"),
                                           new SecurityError.IssuerMismatch("iss detail"),
                                           new SecurityError.AudienceMismatch("aud detail"),
                                           new SecurityError.KeyNotFound("kid detail")};

        for (var cause : refused) {
            var mapped = AppHttpServerAdapter.mapSecurityError(cause);

            assertThat(mapped.status()).as(cause.toString()).isEqualTo(HttpStatus.UNAUTHORIZED);
            assertThat(mapped.clientMessage()).as(cause.toString()).doesNotContain("detail");
        }
    }

    /// #2791: the problem `type` is derived from the cause the client text is taken from, so it hides the check as the text
    /// does: every refusal whose text says "Invalid token" (and the generic "Authentication failed" over a SecurityError)
    /// answers the one invalid-credentials type; an expired token, whose text says so, keeps its own.
    @Test
    void theProblemTypeHidesWhichCheckFailed_asTheTextDoes() {
        var hidden = new SecurityError[] {new SecurityError.SignatureInvalid("sig detail"),
                                          new SecurityError.IssuerMismatch("iss detail"),
                                          new SecurityError.AudienceMismatch("aud detail"),
                                          new SecurityError.KeyNotFound("kid detail"),
                                          new SecurityError.TokenNotYetValid("nbf detail")};

        for (var cause : hidden) {
            assertThat(ProblemType.of(AppHttpServerAdapter.mapSecurityError(cause).clientCause()))
                .as(cause.toString()).isEqualTo("urn:pragmatica:problem:security-error.invalid-credentials");
        }
        assertThat(ProblemType.of(AppHttpServerAdapter.mapSecurityError(new SecurityError.TokenExpired("x")).clientCause()))
            .isEqualTo("urn:pragmatica:problem:security-error.token-expired");
    }

    @Test
    void expiredToken_is401() {
        assertThat(AppHttpServerAdapter.mapSecurityError(new SecurityError.TokenExpired("x")).status()).isEqualTo(HttpStatus.UNAUTHORIZED);
    }

    @Test
    void missingCredentialsAndUnenforceablePolicies_are401() {
        for (var cause : new SecurityError[] {SecurityError.MISSING_API_KEY,
                                              SecurityError.MISSING_BEARER_TOKEN,
                                              SecurityError.NO_VALIDATOR_CONFIGURED,
                                              SecurityError.UNRESOLVED_POLICY,
                                              SecurityError.UNENFORCEABLE_POLICY}) {
            assertThat(AppHttpServerAdapter.mapSecurityError(cause).status()).as(cause.toString()).isEqualTo(HttpStatus.UNAUTHORIZED);
        }
    }

    @Test
    void authorizationDenials_are403() {
        assertThat(AppHttpServerAdapter.mapSecurityError(new SecurityError.InsufficientRole("role 'admin' required")).status()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(AppHttpServerAdapter.mapSecurityError(new SecurityError.AccessDenied("x")).status()).isEqualTo(HttpStatus.FORBIDDEN);
    }

    /// #2926 (CTO ruling): a key-fetch failure is the SERVER failing -- 503, and no challenge to re-authenticate.
    @Test
    void jwksFetchFailure_isAServerSideFailure_503WithoutAChallengeError() {
        var mapped = AppHttpServerAdapter.mapSecurityError(new SecurityError.JwksFetchFailed("x"));

        assertThat(mapped.status()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
        assertThat(mapped.clientMessage()).doesNotContain("x").contains("temporarily unavailable");
        assertThat(SecurityError.challengeError(new SecurityError.JwksFetchFailed("x")).isEmpty()).isTrue();
    }
}
