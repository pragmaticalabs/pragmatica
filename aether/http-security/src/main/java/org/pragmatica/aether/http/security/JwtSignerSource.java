// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.http.security;

import org.pragmatica.aether.config.JwtConfig;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.utils.Causes;


/// #3800 lane A SKELETON: what a runtime stamps into the [org.pragmatica.aether.slice.ProvisioningContext] for the
/// JwtSigner resource factory. It carries the means to obtain a signer and nothing else: no accessor returns the
/// [JwtConfig], its secret, or anything derived from them. A runtime builds it from the SAME [JwtConfig] its
/// authenticator is built from. Lane B replaces the stub: the source captures the config privately and [#signer]
/// answers [JwtSigner#jwtSigner].
public interface JwtSignerSource {
    /// The signer for the runtime's own verifier, or a SecurityError when the runtime holds no signing secret.
    Result<JwtSigner> signer();

    static JwtSignerSource jwtSignerSource(JwtConfig config) {
        return () -> Causes.cause("skeleton: not implemented").result();
    }
}
