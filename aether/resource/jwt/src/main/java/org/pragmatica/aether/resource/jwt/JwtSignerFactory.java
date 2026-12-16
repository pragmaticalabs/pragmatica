// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.resource.jwt;

import org.pragmatica.aether.http.security.JwtSigner;
import org.pragmatica.aether.resource.ResourceFactory;
import org.pragmatica.aether.slice.ProvisioningContext;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.utils.Causes;


/// #3800 lane A SKELETON. Every provision answers a plain (non-security) failure, so the red-first tests fail on their
/// assertions, not on compilation. Lane B replaces [#provision] with: read the runtime-stamped extension, refuse with a
/// named SecurityError when it is absent or holds no signing secret, else hand the application its signer.
public final class JwtSignerFactory implements ResourceFactory<JwtSigner, JwtSignerConfig> {
    private static final Cause NOT_IMPLEMENTED = Causes.cause("skeleton: not implemented");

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
        return NOT_IMPLEMENTED.promise();
    }

    @Override
    public Promise<JwtSigner> provision(JwtSignerConfig config, ProvisioningContext context) {
        return NOT_IMPLEMENTED.promise();
    }
}
