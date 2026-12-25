// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.config;

import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

import org.pragmatica.config.toml.PrintedKey;


/// The runtime-owned secret keys of one runtime: the credentials the runtime itself reads (its signing and cluster
/// secrets, API keys, cloud credentials, key material), as they appear in the runtime's configuration provider.
/// Application code never needs them, so the slice-visible provider of each runtime is composed with them hidden
/// (#3800, ruling C-3800-2). Secrets an application declares itself are not in these sets and stay readable.
///
/// A key is owned when it is one of the exact keys, starts with one of the prefixes, or matches one of the patterns.
/// Keys are provider keys: dotted and lowercase, as the TOML, environment and system-property sources produce them.
///
/// One class declares both runtimes' sets, so the list an auditor reads is in one place. Adding a secret the runtime
/// reads means adding it to its set here.
public final class RuntimeSecretKeys {
    /// What Aether reads as secrets from the node's provider (node.toml, `-Daether.*`, the `AETHER_*` environment):
    /// `ConfigLoader.jwtSecret` (`AETHER_JWT_SECRET`), `ClusterSecretSource` (`AETHER_CLUSTER_SECRET`, `AETHER_API_KEY`,
    /// `AETHER_API_KEYS`, each with its `_FILE` form), `ConfigLoader.tlsFromDocument`, `ConfigLoader.resolveApiKeys`,
    /// `ConfigLoader.applyCloudConfig`, the storage keyring and shared tier, and the declared endpoints. Also the `secret.`
    /// prefix: `AETHER_SECRET_<PATH>` is the backing store `EnvSecretsProvider` resolves every `${secrets:<path>}` from
    /// (`AETHER_SECRET_STORAGE_KEY1` backs `${secrets:storage/key1}`), and the node provider surfaces it as
    /// `secret.<path>`, so the material itself, not only the `storage.encryption.keys.` reference, must stay hidden.
    public static final RuntimeSecretKeys AETHER = runtimeSecretKeys(Set.of("jwt.secret",
                                                                            "jwt.secret.file",
                                                                            "cluster.secret",
                                                                            "cluster.secret.file",
                                                                            "api.key",
                                                                            "api.key.file",
                                                                            "api.keys",
                                                                            "api.keys.file",
                                                                            "tls.cluster_secret",
                                                                            "tls.key_path",
                                                                            "app-http.api_keys"),
                                                                     List.of("secret.",
                                                                             "app-http.api-keys.",
                                                                             "cloud.credentials.",
                                                                             "cloud.secrets.",
                                                                             "storage.encryption.keys."),
                                                                     List.of("storage\\.[^.]+\\.shared\\.credentials",
                                                                             "endpoints\\.[^.]+\\.password"));

    /// What Terra reads as secrets from the deployment layer (`TERRA_*` environment, `-Dterra.*`): `LaunchHttp`
    /// (`jwt.secret`, `api_keys.<name>.key`, `http.tls_key`) and the settings handed to the installed custom
    /// authenticator (`authenticator.*`).
    public static final RuntimeSecretKeys TERRA = runtimeSecretKeys(Set.of("jwt.secret", "http.tls_key"),
                                                                    List.of("authenticator."),
                                                                    List.of("api_keys\\.[^.]+\\.key"));

    private static final List<String> SECRET_WORDS = List.of("password", "secret", "key", "token");

    private final Set<String> exact;
    private final List<String> prefixes;
    private final List<Pattern> patterns;

    private RuntimeSecretKeys(Set<String> exact, List<String> prefixes, List<Pattern> patterns) {
        this.exact = exact;
        this.prefixes = prefixes;
        this.patterns = patterns;
    }

    /// Declare a set of runtime-owned secret keys.
    ///
    /// @param exact    Keys owned as written
    /// @param prefixes Key prefixes whose every key is owned
    /// @param patterns Regular expressions a whole owned key matches
    /// @return The declared set
    public static RuntimeSecretKeys runtimeSecretKeys(Set<String> exact, List<String> prefixes, List<String> patterns) {
        return new RuntimeSecretKeys(Set.copyOf(exact),
                                     List.copyOf(prefixes),
                                     patterns.stream().map(Pattern::compile).toList());
    }

    /// Whether the key is a runtime-owned secret.
    ///
    /// @param key Provider key
    /// @return `true` when the runtime owns the key
    public boolean owns(String key) {
        return exact.contains(key) || prefixes.stream()
                                              .anyMatch(key::startsWith) || patterns.stream()
                                                                                    .anyMatch(pattern -> pattern.matcher(key)
                                                                                                                .matches());
    }

    /// The printed form of the value of a key: `<redacted>` when a runtime owns the key as a secret, as a whole table of
    /// secrets, or the key stands at or under `api-keys`; the value itself for every other key.
    ///
    /// @param key   Provider key
    /// @param value Text to print for the key
    /// @return The text a message shows
    public static String printedValue(String key, String value) {
        return isSecret(key) || isSecret(key + ".")
               ? PrintedKey.REDACTED
               : value;
    }

    /// The value of a key as a configuration listing shows it: `<redacted>` when the key contains `password`, `secret`, `key`
    /// or `token` in any case, otherwise its printed form. A listing also carries the keys an application declares, which
    /// no runtime owns, so it needs both rules; every listing calls this one function.
    ///
    /// @param key   Provider key
    /// @param value Text to list for the key
    /// @return The text a listing shows
    public static String listedValue(String key, String value) {
        return isNamedLikeSecret(key.toLowerCase(Locale.ROOT))
               ? PrintedKey.REDACTED
               : printedValue(key, value);
    }

    private static boolean isNamedLikeSecret(String lowerCaseKey) {
        return SECRET_WORDS.stream().anyMatch(lowerCaseKey::contains);
    }

    private static boolean isSecret(String key) {
        return AETHER.owns(key) || TERRA.owns(key) || PrintedKey.holdsSecretNames(key) || !PrintedKey.printedKey(key).equals(key);
    }

    /// The provider without the runtime-owned secrets: what the slice-visible provider is composed from.
    ///
    /// @param provider Provider that carries the runtime's own configuration
    /// @return View of `provider` in which no owned key is present
    public ConfigurationProvider hiddenFrom(ConfigurationProvider provider) {
        return KeyHidingConfigProvider.keyHidingConfigProvider(this::owns, provider);
    }
}
