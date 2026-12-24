// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.slice;

import java.util.Map;

import org.pragmatica.config.ConfigurationProvider;
import org.pragmatica.config.IntrinsicConfigProvider;
import org.pragmatica.config.source.EnvironmentConfigSource;
import org.pragmatica.config.source.TomlConfigSource;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;


/// #3800 RULING C-3800-2, Aether runtime: no runtime-owned secret is readable through the slice composite
/// (`SliceStore.layerSliceComposite`, the one place the composite `ctx.config()` and the resource factories read is
/// composed). The node provider is what `Main.buildConfigProvider` builds: node.toml, `-Daether.*` properties and the
/// `AETHER_*` environment, normalized to dotted lowercase keys. One test per runtime-owned key; each sets the key by its
/// own route (the environment variable, or the node.toml key), asserts the NODE provider does carry it (so an absence
/// below is the strip, not a mistyped key), and then asserts the slice composite hides it from `getString`, `keys` and
/// `asMap`. The controls pin what must stay: app-declared secrets, from the slice's own resources.toml and from the
/// operator's environment.
class SliceCompositeRuntimeSecretTest {
    private static final String SECRET = "0123456789abcdef0123456789abcdef";

    private static ConfigurationProvider environmentProvider(String variable) {
        var environment = EnvironmentConfigSource.environmentConfigSource("AETHER_", 100, Map.of(variable, SECRET));

        return ConfigurationProvider.builder()
                                    .withSource(environment)
                                    .build();
    }

    private static ConfigurationProvider nodeTomlProvider(String content) {
        return ConfigurationProvider.configurationProvider(TomlConfigSource.tomlConfigSource(content).unwrap());
    }

    private static ConfigurationProvider sliceComposite(ConfigurationProvider nodeProvider) {
        return SliceStore.layerSliceComposite(IntrinsicConfigProvider.intrinsicConfigProvider("test:slice:1", Map.of()),
                                              nodeProvider);
    }

    private static void assertHidden(ConfigurationProvider nodeProvider, String key) {
        var slice = sliceComposite(nodeProvider);

        assertThat(nodeProvider.getString(key).isPresent()).as("the node provider carries " + key).isTrue();
        assertThat(slice.getString(key).isPresent()).as("slice composite getString(" + key + ")").isFalse();
        assertThat(slice.keys()).as("slice composite keys").doesNotContain(key);
        assertThat(slice.asMap()).as("slice composite asMap").doesNotContainKey(key);
    }

    private static void assertEnvironmentKeyHidden(String variable, String key) {
        assertHidden(environmentProvider(variable), key);
    }

    private static void assertNodeTomlKeyHidden(String content, String key) {
        assertHidden(nodeTomlProvider(content), key);
    }

    @Test
    void jwtSecret_environment() {
        assertEnvironmentKeyHidden("AETHER_JWT_SECRET", "jwt.secret");
    }

    @Test
    void jwtSecretFile_environment() {
        assertEnvironmentKeyHidden("AETHER_JWT_SECRET_FILE", "jwt.secret.file");
    }

    @Test
    void jwtSecret_systemProperty() {
        var property = "aether.jwt.secret";

        System.setProperty(property, SECRET);
        try {
            var provider = ConfigurationProvider.builder().withSystemProperties("aether.").build();

            assertHidden(provider, "jwt.secret");
        } finally {
            System.clearProperty(property);
        }
    }

    @Test
    void clusterSecret_environment() {
        assertEnvironmentKeyHidden("AETHER_CLUSTER_SECRET", "cluster.secret");
    }

    @Test
    void clusterSecretFile_environment() {
        assertEnvironmentKeyHidden("AETHER_CLUSTER_SECRET_FILE", "cluster.secret.file");
    }

    @Test
    void apiKey_environment() {
        assertEnvironmentKeyHidden("AETHER_API_KEY", "api.key");
    }

    @Test
    void apiKeyFile_environment() {
        assertEnvironmentKeyHidden("AETHER_API_KEY_FILE", "api.key.file");
    }

    @Test
    void apiKeys_environment() {
        assertEnvironmentKeyHidden("AETHER_API_KEYS", "api.keys");
    }

    @Test
    void apiKeysFile_environment() {
        assertEnvironmentKeyHidden("AETHER_API_KEYS_FILE", "api.keys.file");
    }

    @Test
    void secretsBackingStoreKey_environment() {
        assertEnvironmentKeyHidden("AETHER_SECRET_STORAGE_KEY1", "secret.storage.key1");
    }

    @Test
    void secretsBackingStoreKey_systemProperty() {
        var property = "aether.secret.storage.key1";

        System.setProperty(property, SECRET);
        try {
            var provider = ConfigurationProvider.builder().withSystemProperties("aether.").build();

            assertHidden(provider, "secret.storage.key1");
        } finally {
            System.clearProperty(property);
        }
    }

    @Test
    void tlsClusterSecret_nodeToml() {
        assertNodeTomlKeyHidden("[tls]\ncluster_secret = \"" + SECRET + "\"\n", "tls.cluster_secret");
    }

    @Test
    void tlsKeyPath_nodeToml() {
        assertNodeTomlKeyHidden("[tls]\nkey_path = \"/etc/aether/node.key\"\n", "tls.key_path");
    }

    @Test
    void appHttpApiKeyList_nodeToml() {
        assertNodeTomlKeyHidden("[app-http]\napi_keys = [\"" + SECRET + "\"]\n", "app-http.api_keys");
    }

    @Test
    void appHttpRichApiKey_nodeToml() {
        assertNodeTomlKeyHidden("[app-http.api-keys." + SECRET + "]\nname = \"ops\"\n",
                                "app-http.api-keys." + SECRET + ".name");
    }

    @Test
    void cloudCredentialsApiToken_nodeToml() {
        assertNodeTomlKeyHidden("[cloud.credentials]\napi_token = \"" + SECRET + "\"\n", "cloud.credentials.api_token");
    }

    @Test
    void cloudCredentialsAccessKeyId_nodeToml() {
        assertNodeTomlKeyHidden("[cloud.credentials]\naccess_key_id = \"" + SECRET + "\"\n",
                                "cloud.credentials.access_key_id");
    }

    @Test
    void cloudCredentialsSecretAccessKey_nodeToml() {
        assertNodeTomlKeyHidden("[cloud.credentials]\nsecret_access_key = \"" + SECRET + "\"\n",
                                "cloud.credentials.secret_access_key");
    }

    @Test
    void cloudCredentialsPrivateKeyPem_nodeToml() {
        assertNodeTomlKeyHidden("[cloud.credentials]\nprivate_key_pem = \"" + SECRET + "\"\n",
                                "cloud.credentials.private_key_pem");
    }

    @Test
    void cloudCredentialsClientSecret_nodeToml() {
        assertNodeTomlKeyHidden("[cloud.credentials]\nclient_secret = \"" + SECRET + "\"\n",
                                "cloud.credentials.client_secret");
    }

    @Test
    void cloudSecretsBackendSettings_nodeToml() {
        assertNodeTomlKeyHidden("[cloud.secrets]\ntoken = \"" + SECRET + "\"\n", "cloud.secrets.token");
    }

    @Test
    void storageEncryptionKey_nodeToml() {
        assertNodeTomlKeyHidden("[storage.encryption.keys]\nk1 = \"" + SECRET + "\"\n", "storage.encryption.keys.k1");
    }

    @Test
    void storageSharedTierCredentials_nodeToml() {
        assertNodeTomlKeyHidden("[storage.content.shared]\ncredentials = \"" + SECRET + "\"\n",
                                "storage.content.shared.credentials");
    }

    @Test
    void endpointPassword_nodeToml() {
        assertNodeTomlKeyHidden("[endpoints.primary]\npassword = \"" + SECRET + "\"\n", "endpoints.primary.password");
    }

    @Test
    void control_appDeclaredSecretFromTheSlicesOwnResourcesToml_staysReadable() {
        var intrinsic = IntrinsicConfigProvider.intrinsicConfigProvider("test:slice:1",
                                                                        Map.of("database.password", SECRET));
        var slice = SliceStore.layerSliceComposite(intrinsic, nodeTomlProvider("[node]\nname = \"n1\"\n"));

        assertThat(slice.getString("database.password").or("")).as("app-declared database.password").isEqualTo(SECRET);
    }

    @Test
    void appDeclaredKeyWithARuntimeOwnedName_isTheSlicesOwnValueNotTheRuntimes() {
        var intrinsic = IntrinsicConfigProvider.intrinsicConfigProvider("test:slice:1",
                                                                        Map.of("jwt.secret", "the-slices-own-value"));
        var slice = SliceStore.layerSliceComposite(intrinsic, environmentProvider("AETHER_JWT_SECRET"));

        assertThat(slice.getString("jwt.secret").or("")).as("jwt.secret declared by the slice")
                  .isEqualTo("the-slices-own-value");
    }

    @Test
    void control_appDeclaredSecretFromTheOperatorEnvironment_staysReadable() {
        var slice = sliceComposite(environmentProvider("AETHER_DATABASE_PASSWORD"));

        assertThat(slice.getString("database.password").or("")).as("operator-supplied database.password")
                  .isEqualTo(SECRET);
    }
}
