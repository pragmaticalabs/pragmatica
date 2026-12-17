// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.http.security;

import org.pragmatica.aether.config.JwtConfig;
import org.pragmatica.aether.resource.token.JwtSigner;
import org.pragmatica.lang.Result;


/// What a runtime stamps into the [org.pragmatica.aether.slice.ProvisioningContext] for the JwtSigner resource
/// factory (#3800). It carries the means to obtain a signer and nothing else: no accessor returns the [JwtConfig],
/// its secret, or anything derived from them, and it is a lambda over the config, so neither its `toString` nor
/// serialization can name the key. A runtime builds it from the SAME [JwtConfig] its authenticator is built from.
public interface JwtSignerSource {
    /// The signer for the runtime's own verifier, or a [SecurityError] when the runtime holds no signing secret
    /// (JWKS mode, no secret, or a secret below the minimum length).
    Result<JwtSigner> signer();

    static JwtSignerSource jwtSignerSource(JwtConfig config) {
        return () -> JwtSigners.jwtSigner(config);
    }
}
