// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.terra.launcher;

import java.util.List;
import org.pragmatica.aether.resource.token.JwtSigner;
import org.pragmatica.lang.Promise;
import org.pragmatica.terra.TerraContext;
import org.pragmatica.terra.TerraFactory;

/// #3800: a slice that asks for the application's JwtSigner exactly as generated code does for `@Jwt`:
/// `ctx.resources().provide(JwtSigner.class, "jwt")`.
public final class JwtSliceFixture implements TerraFactory<JwtSliceFixture.Slice> {
    public record Slice(JwtSigner signer) {}

    public String artifact() { return "test:jwt:1"; }
    public Class<Slice> sliceType() { return Slice.class; }
    public List<Class<?>> dependencies() { return List.of(); }
    public Promise<Slice> create(TerraContext context) { return context.resources().provide(JwtSigner.class, "jwt").map(Slice::new); }
}
