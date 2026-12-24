// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.resource.jwt;

import java.time.Duration;
import java.util.List;
import java.util.Map;

import org.pragmatica.aether.config.AuthSchemes;
import org.pragmatica.aether.config.JwtConfig;
import org.pragmatica.aether.config.JwtKeyMode;
import org.pragmatica.aether.config.JwtSecret;
import org.pragmatica.aether.http.handler.HttpRequestContext;
import org.pragmatica.aether.http.handler.security.SecurityPolicy;
import org.pragmatica.aether.http.security.HttpAuthenticator;
import org.pragmatica.aether.http.security.JwtSignerSource;
import org.pragmatica.aether.resource.token.JwtClaims;
import org.pragmatica.aether.resource.token.JwtSigner;
import org.pragmatica.aether.slice.ProvisioningContext;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Result;

/// #3800 red-first fixtures. The one place the tests touch the factory's call shape, so lane B changes it here only.
final class JwtFixtures {
    static final String SECRET = "a-test-only-shared-secret-of-32-bytes!";
    static final String OTHER_SECRET = "a-different-shared-secret-of-32-bytes!";

    private JwtFixtures() {}

    static JwtConfig hs256(String secret) {
        return JwtConfig.jwtConfig("", Option.empty(), Option.empty(), "role", 3600, 30, AuthSchemes.DEFAULT,
                                   JwtKeyMode.HS256, Option.some(JwtSecret.jwtSecret(secret).unwrap()))
                        .unwrap();
    }

    static JwtConfig hs256WithoutSecret() {
        return JwtConfig.jwtConfig("", Option.empty(), Option.empty(), "role", 3600, 30, AuthSchemes.DEFAULT,
                                   JwtKeyMode.HS256, Option.empty())
                        .unwrap();
    }

    /// The only way to hold a sub-minimum secret: a [JwtSecret]'s canonical constructor is public.
    static JwtConfig hs256ShortSecret() {
        return JwtConfig.jwtConfig("", Option.empty(), Option.empty(), "role", 3600, 30, AuthSchemes.DEFAULT,
                                   JwtKeyMode.HS256, Option.some(new JwtSecret("short".getBytes())))
                        .unwrap();
    }

    static JwtConfig jwks() {
        return JwtConfig.jwtConfig("https://auth.example.com/.well-known/jwks.json").unwrap();
    }

    /// What a runtime stamps for `config`.
    static ProvisioningContext stampedFrom(JwtConfig config) {
        return ProvisioningContext.provisioningContext()
                                  .withExtension(JwtSignerSource.class, JwtSignerSource.jwtSignerSource(config));
    }

    static ProvisioningContext unstamped() {
        return ProvisioningContext.provisioningContext();
    }

    static Result<JwtSigner> provision(ProvisioningContext context) {
        return new JwtSignerFactory().provision(JwtSignerConfig.jwtSignerConfig(), context).await();
    }

    static String token(JwtSigner signer) {
        return signer.sign(JwtClaims.jwtClaims("user-7", Duration.ofMinutes(5), Map.of("role", "ADMIN")).unwrap()).unwrap();
    }

    static boolean accepts(JwtConfig runtimeConfig, String token) {
        var request = HttpRequestContext.httpRequestContext("/t", "GET", Map.of(),
                                                            Map.of("Authorization", List.of("Bearer " + token)),
                                                            new byte[0], "req");

        return HttpAuthenticator.jwtValidator(runtimeConfig).validate(request, SecurityPolicy.bearerTokenRequired()).isSuccess();
    }
}
