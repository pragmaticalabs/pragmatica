// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.resource.jwt;


/// #3800 lane A SKELETON: the factory reads no configuration; the signing authority is the runtime's, never the
/// application's. Present only because a resource factory has a config type.
public record JwtSignerConfig() {
    public static JwtSignerConfig jwtSignerConfig() {
        return new JwtSignerConfig();
    }
}
