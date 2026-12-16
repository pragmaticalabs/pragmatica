// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.slice;

import java.util.Map;

import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Test;
import org.pragmatica.config.ConfigurationProvider;
import org.pragmatica.config.source.MapConfigSource;

import static org.assertj.core.api.Assertions.assertThat;

/// #3800 (d4), Aether runtime: the signing secret never leaves the runtime. The node reads `AETHER_JWT_SECRET` for its
/// own authenticator (ConfigLoader.jwtSecret), but the node ConfigurationProvider is built with `withEnvironment("AETHER_")`
/// (Main.buildConfigProvider), which normalizes that variable to the key `jwt.secret`; the node composite is the base
/// of every slice composite (`SliceStore.layerSliceComposite`), and the slice composite is what `ctx.config()` and the
/// resource factories read. The environment itself cannot be injected into the test JVM, so the node provider here
/// carries the key the environment source produces (a MapConfigSource holding `jwt.secret`); everything past that point
/// is the production layering call.
///
/// The first test is the ENABLED tripwire asserting today's behaviour (the secret is readable through the slice
/// composite); the disabled one carries the invariant and is enabled by the lane that closes the leak.
class SliceCompositeJwtSecretTest {
    private static final String SECRET = "0123456789abcdef0123456789abcdef";

    private static ConfigurationProvider nodeProviderWithEnvironmentSecret() {
        var environment = MapConfigSource.mapConfigSource("environment", Map.of("jwt.secret", SECRET)).unwrap();

        return ConfigurationProvider.configurationProvider(environment);
    }

    private static ConfigurationProvider sliceComposite() {
        var intrinsic = ConfigurationProvider.builder().build();

        return SliceStore.layerSliceComposite(intrinsic, nodeProviderWithEnvironmentSecret());
    }

    @Test
    void tripwire_sliceComposite_servesTheNodeJwtSecretToApplicationCode_today() {
        assertThat(sliceComposite().getString("jwt.secret").or("")).as("slice composite key jwt.secret").isEqualTo(SECRET);
    }

    @Disabled("#3800 lane B: enable when the slice composite no longer carries the runtime's JWT secret")
    @Test
    void sliceComposite_neverServesTheJwtSecret() {
        assertThat(sliceComposite().getString("jwt.secret").isPresent()).as("slice composite key jwt.secret").isFalse();
    }
}
