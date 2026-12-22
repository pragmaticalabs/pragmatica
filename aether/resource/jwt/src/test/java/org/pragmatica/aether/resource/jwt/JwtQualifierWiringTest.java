// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.resource.jwt;

import java.util.ServiceLoader;

import org.junit.jupiter.api.Test;
import org.pragmatica.aether.resource.ResourceFactory;
import org.pragmatica.aether.resource.token.Jwt;
import org.pragmatica.aether.resource.token.JwtSigner;
import org.pragmatica.aether.slice.annotation.ResourceQualifier;

import static org.assertj.core.api.Assertions.assertThat;

/// #3800: how `@Jwt` reaches the provider, the way `@Http` and `@Sql` do: the qualifier names the resource type, and a
/// ServiceLoader-registered factory provides it. Guard of the wiring, green at the skeleton.
class JwtQualifierWiringTest {
    @Test
    void qualifier_namesTheSignerType() {
        var qualifier = Jwt.class.getAnnotation(ResourceQualifier.class);

        assertThat(qualifier).isNotNull();
        assertThat(qualifier.type()).isEqualTo(JwtSigner.class);
    }

    @Test
    void factory_isDiscoverableByServiceLoader_forTheSignerType() {
        var providers = ServiceLoader.load(ResourceFactory.class).stream()
                                     .map(ServiceLoader.Provider::get)
                                     .filter(factory -> factory.resourceType() == JwtSigner.class)
                                     .toList();

        assertThat(providers).hasSize(1);
        assertThat(providers.getFirst()).isInstanceOf(JwtSignerFactory.class);
    }
}
