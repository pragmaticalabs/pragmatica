// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.terra.launcher;

import java.nio.file.Path;
import java.util.Map;

import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.pragmatica.aether.slice.ConfigFacade;
import org.pragmatica.config.ConfigurationProvider;

import static org.assertj.core.api.Assertions.assertThat;

/// #3800 (d): the signing secret never leaves the runtime. The runtime reads `TERRA_JWT__SECRET` (key `jwt.secret`) for
/// its own authenticator, but the same deployment layer is part of EVERY slice's ConfigurationProvider
/// (TerraConfiguration.slice), which application code reads through `ctx.config()` and resource factories through the
/// stamped ConfigurationProvider extension. The first test is the ENABLED tripwire asserting today's behaviour (the
/// secret is readable); the disabled one carries the invariant and is enabled by the lane that closes the leak.
class TerraSliceConfigSecretTest {
    private static final String SECRET = "0123456789abcdef0123456789abcdef";

    @TempDir
    Path directory;

    private ConfigurationProvider sliceConfigurationWithDeploymentSecret() {
        var environment = TerraConfiguration.environment(Map.of("TERRA_JWT__SECRET", SECRET)).unwrap();
        var deployment = new TerraConfiguration.Deployment(ConfigurationProvider.builder().withSource(environment).build(),
                                                           ConfigurationProvider.builder().build());

        return TerraConfiguration.slice(directory, new ConfigFactoryFixture(), deployment).unwrap();
    }

    @Test
    void tripwire_sliceConfiguration_servesTheDeploymentJwtSecretToApplicationCode_today() {
        var slice = sliceConfigurationWithDeploymentSecret();

        assertThat(slice.getString("jwt.secret").or("")).as("provider key").isEqualTo(SECRET);
        assertThat(ConfigFacade.configFacade("test:config:1", slice).getString("jwt", "secret").or("")).as("ctx.config() facade").isEqualTo(SECRET);
    }

    @Disabled("#3800 lane B: enable when the slice configuration no longer carries the runtime's JWT secret")
    @Test
    void sliceConfiguration_neverServesTheJwtSecret() {
        var slice = sliceConfigurationWithDeploymentSecret();

        assertThat(slice.getString("jwt.secret").isPresent()).as("provider key").isFalse();
        assertThat(ConfigFacade.configFacade("test:config:1", slice).getString("jwt", "secret").isPresent()).as("ctx.config() facade").isFalse();
    }
}
