// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.config.cluster;

import java.util.List;

import org.pragmatica.aether.config.ConfigLoader;
import org.pragmatica.config.toml.TomlDocument;
import org.pragmatica.config.toml.TomlWriter;
import org.pragmatica.lang.Option;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/// #3922: every section the cluster composer writes into a node's TOML is registered in the node layer, so the TOML a
/// bootstrapped or replaced node is handed loads. The composition is the real one ([ReplacementNodeConfigComposer], then
/// [SourceCloudBindings#resolveOverlayFromConfig] for a cloud source, the CTM and CLI path) for every source type and role,
/// and the node load is [ConfigLoader#loadFromString].
class ComposedNodeTomlLoadsTest {
    private static final String HEAD = """
            config_version = "1.0.0"

            [cluster]
            name = "prod-cluster"
            version = "1.0.0"

            [operations.ports]
            cluster = 6000
            management = 5160
            app_http = 8070

            [runtime.containers]
            type = "container"

            [runtime.bare-metal]
            type = "jvm"

            """;

    private static final String CLOUD = """
            [source.eu-1]
            type = "cloud"
            provider = "hetzner"
            region = "eu-central"
            credentials = "hcloud-token"

            [source.eu-1.core]
            count = 5
            runtime = "containers"

            [source.eu-1.worker]
            count = 1
            runtime = "containers"
            """;

    private static final String TWO_CLOUD_SOURCES = """
            [source.eu-1]
            type = "cloud"
            provider = "hetzner"
            region = "eu-central"
            credentials = "hcloud-token"

            [source.eu-1.core]
            count = 3
            runtime = "containers"

            [source.eu-2]
            type = "cloud"
            provider = "hetzner"
            region = "eu-west"
            credentials = "hcloud-token"

            [source.eu-2.core]
            count = 2
            runtime = "bare-metal"
            """;

    private static final String SSH = """
            [source.bm]
            type = "ssh"
            user = "deploy"
            key = "~/.ssh/id_ed25519"
            ssh_port = 2222

            [source.bm.core]
            hosts = ["10.0.1.1", "10.0.1.2", "10.0.1.3"]
            runtime = "bare-metal"
            """;

    private static final String DOCKER = """
            [source.dev]
            type = "docker"

            [source.dev.core]
            count = 5
            runtime = "containers"
            """;

    private static final String FORGE = """
            [source.f]
            type = "forge"

            [source.f.core]
            count = 5
            runtime = "containers"
            """;

    @Test
    void theComposedNodeToml_ofEverySourceTypeAndRole_loads() {
        for (var clusterToml : List.of(CLOUD, TWO_CLOUD_SOURCES, SSH, DOCKER, FORGE)) {
            var config = ClusterBootstrapConfigParser.parse(HEAD + clusterToml).unwrap();

            for (var source : config.sources().values()) {
                for (var role : NodeRole.values()) {
                    assertLoads(config, source, role);
                }
            }
        }
    }

    private static void assertLoads(ClusterBootstrapConfig config, SourceProfile source, NodeRole role) {
        var composed = ReplacementNodeConfigComposer.compose(config, source, role, Option.some("secret"), List.of(1L, 2L)).unwrap();
        var label = source.name().value() + "/" + role;

        assertThat(load(composed)).as(label + " composed").isEmpty();
        assertThat(source.type() == SourceType.CLOUD
                   ? load(SourceCloudBindings.resolveOverlayFromConfig(composed, config, source.name(), role).unwrap())
                   : "").as(label + " with the provider binding resolved").isEmpty();
    }

    /// The refusal text of the node load, empty when it loads.
    private static String load(TomlDocument document) {
        return ConfigLoader.loadFromString(TomlWriter.toToml(document)).fold(cause -> cause.message(), _ -> "");
    }
}
