// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.resource.jwt;

import org.pragmatica.aether.http.security.JwtSignerSource;
import org.pragmatica.aether.http.security.SecurityError;
import org.pragmatica.aether.resource.ResourceFactory;
import org.pragmatica.aether.resource.token.JwtSigner;
import org.pragmatica.aether.slice.ProvisioningContext;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Result;


/// Provisions the application's [JwtSigner] from the [JwtSignerSource] the runtime stamps (#3800). The signing
/// authority is the runtime's: the factory reads no configuration, and the application receives a signer, never the key.
/// A runtime that holds no signing secret (JWKS mode, no secret, JWT disabled, nothing stamped) is refused with a
/// named [SecurityError] at provision time, never a signer that fails on its first use.
public final class JwtSignerFactory implements ResourceFactory<JwtSigner, JwtSignerConfig> {
    private static final Cause NOT_STAMPED = new SecurityError.KeyNotFound("JWT signing is unavailable: the runtime stamped no signing source"
                                                                          + " (JWT authentication is not configured with an HS256 secret)");

    @Override
    public Class<JwtSigner> resourceType() {
        return JwtSigner.class;
    }

    @Override
    public Class<JwtSignerConfig> configType() {
        return JwtSignerConfig.class;
    }

    @Override
    public Option<SectionBinder<JwtSignerConfig>> sectionBinder() {
        return Option.some((_, _, _) -> Result.success(JwtSignerConfig.jwtSignerConfig()));
    }

    @Override
    public Promise<JwtSigner> provision(JwtSignerConfig config) {
        return NOT_STAMPED.promise();
    }

    @Override
    public Promise<JwtSigner> provision(JwtSignerConfig config, ProvisioningContext context) {
        return context.extension(JwtSignerSource.class)
                      .mapError(_ -> NOT_STAMPED)
                      .flatMap(JwtSignerSource::signer)
                      .async();
    }
}
