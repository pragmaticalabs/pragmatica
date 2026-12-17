// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.node;

import java.nio.file.Path;
import java.util.Map;
import java.util.stream.Stream;

import org.pragmatica.aether.environment.EnvironmentIntegration;
import org.pragmatica.config.ConfigService;
import org.pragmatica.config.ConfigurationProvider;
import org.pragmatica.config.source.EnvironmentConfigSource;
import org.pragmatica.config.source.TomlConfigSource;
import org.pragmatica.lang.Option;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import static org.pragmatica.lang.io.TimeSpan.timeSpan;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.fail;


/// #3800 RULING C-3800-3: the node-wide `ConfigService.instance()` singleton, which slice code reaches statically and
/// the runtime's own resource factories use as their no-composite fallback, is installed by the real boot path
/// (`SliceRuntimeAssembly`) and must not serve any runtime-owned (AETHER) key. The node is booted ONCE over a provider
/// that carries every AETHER key by its own route (the `AETHER_*` environment through the real `EnvironmentConfigSource`,
/// or node.toml text through the real `TomlConfigSource`); each key then gets one assertion that the provider carries it
/// (so an absence below is the hiding, not a mistyped key) and that the singleton returns empty. The controls pin what
/// stays readable: an app-declared key through the singleton, and the runtime's own provider, untouched.
class AetherNodeRuntimeSecretSingletonBootTest {
    private static final String SECRET = "0123456789abcdef0123456789abcdef";

    private static final Map<String, String> ENVIRONMENT = Map.ofEntries(Map.entry("AETHER_JWT_SECRET", SECRET),
                                                                         Map.entry("AETHER_JWT_SECRET_FILE", SECRET),
                                                                         Map.entry("AETHER_CLUSTER_SECRET", SECRET),
                                                                         Map.entry("AETHER_CLUSTER_SECRET_FILE", SECRET),
                                                                         Map.entry("AETHER_API_KEY", SECRET),
                                                                         Map.entry("AETHER_API_KEY_FILE", SECRET),
                                                                         Map.entry("AETHER_API_KEYS", SECRET),
                                                                         Map.entry("AETHER_API_KEYS_FILE", SECRET),
                                                                         Map.entry("AETHER_SECRET_STORAGE_KEY1", SECRET),
                                                                         Map.entry("AETHER_DATABASE_PASSWORD", SECRET));

    private static final String NODE_TOML = """
        [tls]
        cluster_secret = "%1$s"
        key_path = "/etc/aether/node.key"
        [app-http]
        api_keys = ["%1$s"]
        [app-http.api-keys.%1$s]
        name = "ops"
        [cloud.credentials]
        api_token = "%1$s"
        access_key_id = "%1$s"
        secret_access_key = "%1$s"
        private_key_pem = "%1$s"
        client_secret = "%1$s"
        [cloud.secrets]
        token = "%1$s"
        [storage.encryption.keys]
        k1 = "%1$s"
        [storage.content.shared]
        credentials = "%1$s"
        [endpoints.primary]
        password = "%1$s"
        """.formatted(SECRET);

    @TempDir
    static Path tempDir;

    private static AetherNode node;
    private static ConfigurationProvider nodeProvider;

    @BeforeAll
    static void bootNode() {
        var environment = EnvironmentConfigSource.environmentConfigSource("AETHER_", 100, ENVIRONMENT);

        nodeProvider = ConfigurationProvider.builder()
                                            .withSource(environment)
                                            .withSource(TomlConfigSource.tomlConfigSource(NODE_TOML).unwrap())
                                            .build();
        node = boot(nodeProvider);
    }

    @AfterAll
    static void stopNode() {
        if (node != null) {
            node.stop().await(timeSpan(10).seconds()).onFailure(_ -> {});
        }

        ConfigService.clear();
    }

    private static AetherNode boot(ConfigurationProvider configProvider) {
        var environment = Option.some(EnvironmentIntegration.environmentIntegration(Option.none(),
                                                                                    Option.none(),
                                                                                    Option.none()));
        var config = AetherNodeContentStorageWarnBootTest.minimalConfig(environment,
                                                                        Option.none(),
                                                                        configProvider,
                                                                        tempDir);

        return AetherNode.aetherNode(config,
                                     () -> {})
                         .onFailure(cause -> fail("boot must succeed: " + cause.message()))
                         .unwrap();
    }

    static Stream<String> aetherKeys() {
        return Stream.of("jwt.secret",
                         "jwt.secret.file",
                         "cluster.secret",
                         "cluster.secret.file",
                         "api.key",
                         "api.key.file",
                         "api.keys",
                         "api.keys.file",
                         "secret.storage.key1",
                         "tls.cluster_secret",
                         "tls.key_path",
                         "app-http.api_keys",
                         "app-http.api-keys." + SECRET + ".name",
                         "cloud.credentials.api_token",
                         "cloud.credentials.access_key_id",
                         "cloud.credentials.secret_access_key",
                         "cloud.credentials.private_key_pem",
                         "cloud.credentials.client_secret",
                         "cloud.secrets.token",
                         "storage.encryption.keys.k1",
                         "storage.content.shared.credentials",
                         "endpoints.primary.password");
    }

    private static ConfigService singleton() {
        return ConfigService.instance().fold(() -> fail("the real boot path installs the node-wide ConfigService singleton"),
                                             service -> service);
    }

    @ParameterizedTest(name = "slice-side ConfigService.instance().getString({0}) is empty")
    @MethodSource("aetherKeys")
    void aetherKey_isNotServedByTheNodeWideSingleton(String key) {
        assertThat(nodeProvider.getString(key).isPresent()).as("the node provider carries " + key).isTrue();
        assertThat(singleton().getString(key).isPresent()).as("ConfigService.instance().getString(" + key + ")")
                  .isFalse();
    }

    @Test
    void control_appDeclaredKeyFromTheOperatorEnvironment_staysReadableThroughTheSingleton() {
        assertThat(singleton().getString("database.password").or("")).as("operator-supplied database.password")
                  .isEqualTo(SECRET);
    }
}
