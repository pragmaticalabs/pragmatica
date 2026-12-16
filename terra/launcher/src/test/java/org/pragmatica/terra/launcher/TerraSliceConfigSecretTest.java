// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.terra.launcher;

import java.nio.file.Path;
import java.util.Map;

import org.pragmatica.aether.slice.ConfigFacade;
import org.pragmatica.config.ConfigurationProvider;
import org.pragmatica.config.source.TomlConfigSource;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.assertj.core.api.Assertions.assertThat;


/// #3800 RULING C-3800-2, Terra runtime: no runtime-owned secret is readable through the slice's ConfigurationProvider
/// (`TerraConfiguration.slice`, the one place it is composed, and what `ctx.config()` and the resource factories read).
/// The runtime reads its own secrets from the deployment layer (`TERRA_*` environment, `-Dterra.*` properties). One test
/// per runtime-owned key; each sets the key by its own route, asserts the deployment layer does carry it (so an absence
/// below is the strip, not a mistyped key), and then asserts the slice provider and the `ctx.config()` facade over it hide
/// it. The controls pin what must stay: the app's own settings, from the environment and from resources.toml.
class TerraSliceConfigSecretTest {
    private static final String SECRET = "0123456789abcdef0123456789abcdef";

    @TempDir
    Path directory;

    private static ConfigurationProvider emptyProvider() {
        return ConfigurationProvider.builder().build();
    }

    private static ConfigurationProvider environmentProvider(String variable) {
        var environment = TerraConfiguration.environment(Map.of(variable, SECRET)).unwrap();

        return ConfigurationProvider.builder()
                                    .withSource(environment)
                                    .build();
    }

    private ConfigurationProvider slice(ConfigurationProvider dynamic, ConfigurationProvider resources) {
        return TerraConfiguration.slice(directory,
                                        new ConfigFactoryFixture(),
                                        new TerraConfiguration.Deployment(dynamic, resources))
                                 .unwrap();
    }

    private void assertEnvironmentKeyHidden(String variable, String key) {
        assertDeploymentKeyHidden(environmentProvider(variable), key);
    }

    private void assertDeploymentKeyHidden(ConfigurationProvider dynamic, String key) {
        var slice = slice(dynamic, emptyProvider());
        var segments = key.split("\\.", 2);

        assertThat(dynamic.getString(key).isPresent()).as("the deployment layer carries " + key).isTrue();
        assertThat(slice.getString(key).isPresent()).as("slice provider getString(" + key + ")").isFalse();
        assertThat(slice.keys()).as("slice provider keys").doesNotContain(key);
        assertThat(slice.asMap()).as("slice provider asMap").doesNotContainKey(key);
        assertThat(ConfigFacade.configFacade("test:config:1", slice).getString(segments[0], segments[1]).isPresent()).as("ctx.config() facade " + key)
                  .isFalse();
    }

    @Test
    void jwtSecret_environment() {
        assertEnvironmentKeyHidden("TERRA_JWT__SECRET", "jwt.secret");
    }

    @Test
    void jwtSecret_systemProperty() {
        var property = "terra.jwt.secret";

        System.setProperty(property, SECRET);
        try {
            assertDeploymentKeyHidden(ConfigurationProvider.builder().withSystemProperties("terra.").build(),
                                      "jwt.secret");
        } finally {
            System.clearProperty(property);
        }
    }

    @Test
    void apiKey_environment() {
        assertEnvironmentKeyHidden("TERRA_API_KEYS__OPS__KEY", "api_keys.ops.key");
    }

    @Test
    void httpTlsKey_environment() {
        assertEnvironmentKeyHidden("TERRA_HTTP__TLS_KEY", "http.tls_key");
    }

    @Test
    void authenticatorSettings_environment() {
        assertEnvironmentKeyHidden("TERRA_AUTHENTICATOR__TOKEN", "authenticator.token");
    }

    @Test
    void control_appSettingFromTheEnvironment_staysReadable() {
        var slice = slice(environmentProvider("TERRA_DATABASE__PASSWORD"), emptyProvider());

        assertThat(slice.getString("database.password").or("")).as("app-declared database.password").isEqualTo(SECRET);
        assertThat(ConfigFacade.configFacade("test:config:1", slice).getString("database", "password").or("")).as("ctx.config() facade")
                  .isEqualTo(SECRET);
    }

    @Test
    void control_appDeclaredSecretFromResourcesToml_staysReadable() {
        var resources = TomlConfigSource.tomlConfigSource("[database]\npassword = \"" + SECRET + "\"\n").unwrap();
        var slice = slice(emptyProvider(), ConfigurationProvider.configurationProvider(resources));

        assertThat(slice.getString("database.password").or("")).as("resources.toml database.password").isEqualTo(SECRET);
    }

    @Test
    void appDeclaredKeyWithARuntimeOwnedName_isTheResourcesTomlValueNotTheRuntimes() {
        var resources = TomlConfigSource.tomlConfigSource("[jwt]\nsecret = \"the-apps-own-value\"\n").unwrap();
        var slice = slice(environmentProvider("TERRA_JWT__SECRET"),
                          ConfigurationProvider.configurationProvider(resources));

        assertThat(slice.getString("jwt.secret").or("")).as("jwt.secret declared in resources.toml")
                  .isEqualTo("the-apps-own-value");
    }
}
