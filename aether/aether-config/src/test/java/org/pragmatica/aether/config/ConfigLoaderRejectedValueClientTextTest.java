// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.config;

import java.util.Map;

import org.pragmatica.config.toml.TomlParser;
import org.pragmatica.lang.Cause;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;


/// C-2108-2: no text sent to a client derives from a Throwable's message. The preflight verdict
/// (`ConfigLoader.checkNodeDocument`) is what the management API returns for a node config the node would refuse; a
/// value the assembly rejects by throwing must reach the log through `message()` and never the client through
/// `clientMessage()`.
class ConfigLoaderRejectedValueClientTextTest {
    private static final String SENTINEL = "SENTINEL-6f1c";
    private static final String BACKUP_ENABLED = """
        [cluster]
        environment = "docker"
        nodes = 3

        [backup]
        enabled = true
        path = "/data/backups"
        """;

    @Test
    void checkNodeDocument_throwableRejectedValue_clientMessageNamesNoValue() {
        var doc = TomlParser.parse(BACKUP_ENABLED).unwrap();
        var result = ConfigLoader.checkNodeDocument(doc, Map.of("AETHER_BACKUP_ENABLED", SENTINEL)::get, ConfigLoader.PREFLIGHT_FILESYSTEM);

        assertThat(result.fold(Cause::message, _ -> "")).describedAs("log text keeps the value").contains(SENTINEL);
        assertThat(result.fold(Cause::clientMessage, _ -> "")).describedAs("client text names no value").doesNotContain(SENTINEL);
    }

    @Test
    void checkNodeDocument_layerRefusal_clientMessageNamesSectionAndKey() {
        var doc = TomlParser.parse("[cluster]\nbogus = 1\n").unwrap();
        var result = ConfigLoader.checkNodeDocument(doc, _ -> null, ConfigLoader.PREFLIGHT_FILESYSTEM);
        var clientText = result.fold(Cause::clientMessage, _ -> "");

        assertThat(clientText).startsWith("Invalid configuration: Config layer ").contains("cluster").contains("bogus");
    }
}
