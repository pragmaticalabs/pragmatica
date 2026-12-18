// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.http.security;

import java.time.Clock;

import org.pragmatica.aether.config.JwtConfig;
import org.pragmatica.aether.resource.token.JwtSigner;
import org.pragmatica.lang.Result;


/// The only way to obtain a [JwtSigner] (#2895): it is built from the SAME [JwtConfig] the verifier reads, and refuses
/// JWKS mode and a missing secret. A secret shorter than [org.pragmatica.aether.config.JwtSecret#MIN_BYTES] is refused
/// here too, since a `JwtSecret`'s own constructor is public and cannot enforce it. Every failure is a [SecurityError],
/// the vocabulary the verifier uses. The interface and its claims live in `resource-api`, the slice-facing surface
/// (ruling C-4040-1); the factory stays here because it needs [JwtSigning] and [JwtConfig].
public final class JwtSigners {
    private JwtSigners() {}

    /// A signer on the system clock; see [#jwtSigner(JwtConfig, Clock)].
    public static Result<JwtSigner> jwtSigner(JwtConfig config) {
        return jwtSigner(config, Clock.systemUTC());
    }

    /// A signer for an HS256-mode config that carries its secret, or a [SecurityError]: signing under JWKS mode, or
    /// without a secret, is refused here instead of producing a token nothing would accept.
    public static Result<JwtSigner> jwtSigner(JwtConfig config, Clock clock) {
        return JwtSigning.requireHs256(config)
                         .flatMap(_ -> config.sharedSecret()
                                             .toResult(JwtSigning.NO_SECRET))
                         .flatMap(JwtSigning::requireLongEnough)
                         .map(secret -> claims -> JwtSigning.sign(config, secret, clock, claims));
    }
}
