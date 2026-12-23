// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.config;

import org.pragmatica.config.source.TomlConfigSource;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;


class KeyHidingConfigProviderTest {
    private static ConfigurationProvider provider() {
        // A file-backed (TOML) source: ConfigurationProvider#staticKeys() lists only those, so a map source would
        // make the staticKeys() assertion vacuous.
        var source = TomlConfigSource.tomlConfigSource("""
                                                       [jwt]
                                                       secret = "s3cret"

                                                       [server]
                                                       port = "8080"
                                                       """)
                                     .unwrap();

        return ConfigurationProvider.configurationProvider(source);
    }

    private static ConfigurationProvider hiding() {
        return KeyHidingConfigProvider.keyHidingConfigProvider("jwt.secret"::equals, provider());
    }

    @Test
    void hiddenKey_isAbsentFromEveryReadPath() {
        var view = hiding();

        assertThat(view.getString("jwt.secret").isPresent()).isFalse();
        assertThat(view.keys()).containsExactly("server.port");
        assertThat(view.staticKeys()).containsExactly("server.port");
        assertThat(view.asMap()).containsOnlyKeys("server.port");
        assertThat(view.getString("server.port").or("")).isEqualTo("8080");
    }

    @Test
    void sources_doNotHandOutTheHiddenKey() {
        var view = hiding();

        assertThat(view.sources()).isNotEmpty()
                  .allSatisfy(source -> assertThat(source.getString("jwt.secret").isPresent()).isFalse());
    }

    @Test
    void reload_keepsTheKeyHidden() {
        var reloaded = hiding().reload().unwrap();

        assertThat(reloaded.getString("jwt.secret").isPresent()).isFalse();
        assertThat(reloaded.keys()).doesNotContain("jwt.secret");
    }
}
