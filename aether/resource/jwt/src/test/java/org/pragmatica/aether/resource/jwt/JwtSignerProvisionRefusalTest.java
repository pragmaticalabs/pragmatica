// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.resource.jwt;

import org.junit.jupiter.api.Test;
import org.pragmatica.aether.config.JwtConfig;
import org.pragmatica.aether.http.security.SecurityError;
import org.pragmatica.aether.resource.token.JwtSigner;
import org.pragmatica.lang.Result;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.fail;
import static org.pragmatica.aether.resource.jwt.JwtFixtures.SECRET;

/// #3800 E2: provision refuses with a SecurityError that names the signing refusal when the runtime holds no signing
/// secret (JWKS mode, HS256 without a secret, a sub-minimum secret, no extension because JWT is disabled or absent);
/// it never returns a signer that fails later.
class JwtSignerProvisionRefusalTest {
    private static void assertRefusedBySecurityError(Result<JwtSigner> result) {
        result.onSuccess(_ -> fail("provision must refuse, never return a signer that throws later"))
              .onFailure(cause -> {
                  assertThat(cause).as("the refusal is a SecurityError, not a plain cause").isInstanceOf(SecurityError.class);
                  assertThat(cause.message()).as("the refusal names signing").contains("sign").doesNotContain(SECRET);
              });
    }

    private static Result<JwtSigner> provisionedFrom(JwtConfig config) {
        return JwtFixtures.provision(JwtFixtures.stampedFrom(config));
    }

    @Test
    void jwksMode_isRefused() {
        assertRefusedBySecurityError(provisionedFrom(JwtFixtures.jwks()));
    }

    @Test
    void hs256WithoutSecret_isRefused() {
        assertRefusedBySecurityError(provisionedFrom(JwtFixtures.hs256WithoutSecret()));
    }

    @Test
    void secretShorterThanTheMinimum_isRefused() {
        assertRefusedBySecurityError(provisionedFrom(JwtFixtures.hs256ShortSecret()));
    }

    @Test
    void noExtensionStamped_jwtDisabledOrAbsent_isRefused() {
        assertRefusedBySecurityError(JwtFixtures.provision(JwtFixtures.unstamped()));
    }

    /// Positive control: the same call with a signing secret succeeds, so the refusals above are about the config.
    @Test
    void hs256WithSecret_provisionsASigner() {
        provisionedFrom(JwtFixtures.hs256(SECRET)).onFailure(cause -> fail("a runtime holding a secret must provision: " + cause.message()));
    }
}
