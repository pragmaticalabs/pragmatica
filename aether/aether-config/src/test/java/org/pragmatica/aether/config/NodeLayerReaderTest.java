// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.config;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.stream.Stream;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;
import org.pragmatica.aether.config.NodeLayerModel.Entry;
import org.pragmatica.lang.Cause;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.DynamicTest.dynamicTest;

/// #3922 — black box: every live key of [NodeLayerModel] has a reader. The document with the key set to value A and the
/// document with the key set to value B go through `ConfigLoader.loadFromString`; if some reader consumes the key the two
/// outcomes differ (a different `AetherConfig`, or a typed refusal), so identical outcomes mean a registered key that
/// nothing reads. Each such key is a failing dynamic test named `registered key with no consumer`.
///
/// The load runs against an empty environment, so `AETHER_*` variables of the host cannot feed or mask a key. A second
/// load of the A document must equal the first, else the outcomes are not comparable and the test says so instead of
/// reporting a consumer.
///
/// Limits (marked guesses): a key whose A and B values are both refused with the same message looks unread; the pairs
/// below are chosen valid where the loader's own text names the valid values, generic otherwise. A key the test cannot
/// vary stays visible as a red test to be settled with a pair, not hidden.
class NodeLayerReaderTest {
    /// Live keys no `ConfigLoader` read site consumes, each with the reason; they are skipped, not passed.
    private static final Map<String, String> NOT_READ_BY_LOADER = Map.of("jwt|",
                                                                         "a key-less section: the @Jwt resource names it and binds nothing from it",
                                                                         "cluster|name",
                                                                         "written by BootstrapOverlayGenerator for tooling and diagnostics; no ConfigLoader read site",
                                                                         "cluster|genesis_voters",
                                                                         "read through ConfigurationProvider at AetherNode.configuredGenesis (AetherNode:4426), not by ConfigLoader",
                                                                         "cloud.sources.*|provider",
                                                                         "read by SourceCloudBindings.read from the node's ConfigurationProvider (SourceComputeRegistry:186) and from the TOML document (ClusterTopologyManagerRecord:2341), not by ConfigLoader",
                                                                         "storage|chunk_size_bytes",
                                                                         "bound into ContentStoreConfig by the content store resource through the config service, not by ConfigLoader",
                                                                         "storage|write_window",
                                                                         "bound into ContentStoreConfig by the content store resource through the config service, not by ConfigLoader",
                                                                         "storage|read_ahead",
                                                                         "bound into ContentStoreConfig by the content store resource through the config service, not by ConfigLoader",
                                                                         "storage|compression",
                                                                         "bound into ContentStoreConfig by the content store resource through the config service, not by ConfigLoader",
                                                                         "storage|namespace",
                                                                         "bound into ContentStoreConfig by the content store resource through the config service, not by ConfigLoader");

    /// A and B as TOML literals; where the kind has no generic pair (TOKEN, RAW) or the loader validates values, the pair
    /// is named here, keyed by `scope|key`. TOKEN and RAW keys without an entry fall back to the model sample and a
    /// value no token set accepts.
    private static final Map<String, List<String>> PAIRS = Map.ofEntries(Map.entry("cluster|environment",
                                                                                   List.of("\"docker\"", "\"local\"")),
                                                                         Map.entry("cluster.ports|management_protocol",
                                                                                   List.of("\"h1\"", "\"h3\"")),
                                                                         Map.entry("app-http|protocol",
                                                                                   List.of("\"h1\"", "\"h3\"")),
                                                                         Map.entry("app-http|api_versioning_detection",
                                                                                   List.of("\"path\"", "\"header\"")),
                                                                         Map.entry("app-http|security_mode",
                                                                                   List.of("\"none\"", "\"api-key\"")),
                                                                         Map.entry("management|security_mode",
                                                                                   List.of("\"none\"", "\"api-key\"")),
                                                                         Map.entry("durable-entity|read-linearization",
                                                                                   List.of("\"no-op-round\"",
                                                                                           "\"lease\"")),
                                                                         Map.entry("backup|enabled",
                                                                                   List.of("true", "false")),
                                                                         Map.entry("backup|restore",
                                                                                   List.of("\"auto\"", "\"fresh\"")),
                                                                         Map.entry("backup|path",
                                                                                   List.of("\"/tmp/a\"", "\"/tmp/b\"")),
                                                                         Map.entry("storage.*|anchor_retention",
                                                                                   List.of("2", "3")),
                                                                         Map.entry("storage.*|prefetch_max_in_flight",
                                                                                   List.of("1", "2")),
                                                                         Map.entry("storage.*|max_block_bytes",
                                                                                   List.of("1", "2")),
                                                                         Map.entry("storage.*.shared|kind",
                                                                                   List.of("\"dht\"", "\"s3\"")),
                                                                         Map.entry("storage.*.shared|credentials",
                                                                                   List.of("\"env\"", "\"instance\"")),
                                                                         Map.entry("slice|repositories",
                                                                                   List.of("[\"local\"]", "[\"builtin\"]")),
                                                                         Map.entry("slice|artifact_archive_retention",
                                                                                   List.of("\"7d\"", "\"36h\"")));

    /// The keys an S3 shared tier needs besides the one under test, so a changed value is read instead of refused as missing.
    private static final List<String> S3_PREREQUISITES = List.of("endpoint", "region", "bucket", "credentials");

    @TestFactory
    Stream<DynamicTest> everyLiveKey_isConsumedByAReader() {
        return NodeLayerModel.liveKeys()
                             .stream()
                             .map(entry -> dynamicTest(label(entry), () -> assertConsumed(entry)));
    }

    @Test
    void allowlist_namesOnlyLiveModelKeys() {
        var live = NodeLayerModel.liveKeys()
                                 .stream()
                                 .map(NodeLayerReaderTest::id)
                                 .toList();

        assertThat(live).containsAll(NOT_READ_BY_LOADER.keySet());
    }

    private static void assertConsumed(Entry entry) {
        var skipReason = NOT_READ_BY_LOADER.get(id(entry));

        Assumptions.assumeTrue(skipReason == null, () -> "not read by ConfigLoader: " + skipReason);

        var values = valuesOf(entry);
        var first = outcome(document(entry, values.get(0)));
        var again = outcome(document(entry, values.get(0)));
        var second = outcome(document(entry, values.get(1)));

        assertThat(Objects.equals(first, again)).as("%s",
                                                    "outcomes of " + label(entry)
                                                    + " are not comparable: the same document loads differently twice")
                                                .isTrue();
        assertThat(Objects.equals(first, second)).as("%s",
                                                     "registered key with no consumer: " + label(entry) + " = "
                                                     + values.get(0) + " and = " + values.get(1) + " load identically ("
                                                     + describe(first) + ")")
                                                 .isFalse();
    }

    private static List<String> valuesOf(Entry entry) {
        return PAIRS.getOrDefault(id(entry), genericPair(entry));
    }

    private static List<String> genericPair(Entry entry) {
        return switch (entry.kind()) {
            case STRING -> List.of("\"alpha\"", "\"beta\"");
            case INT -> List.of("3", "5");
            case LONG -> List.of("11", "22");
            case DOUBLE -> List.of("0.25", "0.75");
            case BOOL -> List.of("true", "false");
            case STRING_LIST -> List.of("[\"a\"]", "[\"b\"]");
            case TIME_SPAN -> List.of("\"11s\"", "\"22s\"");
            case DATA_SIZE -> List.of("\"1MB\"", "\"2MB\"");
            case TOKEN, RAW, NONE -> List.of(entry.sample(), "\"zzz\"");
        };
    }

    /// The `[app-http]` keys `ConfigLoader.buildJwtConfig` reads: it runs only when `jwks_url` is present.
    private static final List<String> JWT_KEYS = List.of("issuer",
                                                         "audience",
                                                         "role_claim",
                                                         "jwks_cache_ttl_seconds",
                                                         "clock_skew_seconds",
                                                         "auth_schemes");

    /// Both `[app-http.tls]` keys are read together (`parseAppTls` yields a TLS identity only when both are present).
    private static final List<String> TLS_KEYS = List.of("cert_path", "key_path");

    /// The context that makes the loader read the key under test: sections before the key's own (`before`), keys of its
    /// own section it needs (`context`), sections after it (`after`). Both documents of a pair carry the same context.
    private static String document(Entry entry, String value) {
        return before(entry) + "[" + entry.concreteScope() + "]\n" + context(entry) + entry.key() + " = " + value + "\n"
               + after(entry);
    }

    /// `[kubernetes]` is read only when the environment is KUBERNETES (`populateKubernetesConfig`); docker is the default.
    private static String before(Entry entry) {
        return entry.scope().equals("kubernetes")
               ? "[cluster]\nenvironment = \"kubernetes\"\n\n"
               : "";
    }

    /// `[storage.encryption]` is valid only with a non-empty keyring holding the active key
    /// (`StorageEncryptionConfigValidator`); both keys the `active_key_id` pair names are present, so each value is read.
    private static String after(Entry entry) {
        return entry.scope().equals("storage.encryption")
               ? "\n[storage.encryption.keys]\nalpha = \"${secrets:a}\"\nbeta = \"${secrets:b}\"\n"
               : "";
    }

    private static String context(Entry entry) {
        return switch (entry.scope()) {
            case "storage.*.shared" -> s3Context(entry);
            case "backup" -> entry.key()
                                  .equals("enabled")
                             ? ""
                             : "enabled = true\n";
            case "app-http" -> JWT_KEYS.contains(entry.key())
                               ? "jwks_url = \"https://keys.example/jwks\"\n"
                               : "";
            case "app-http.tls" -> otherTlsKey(entry);
            case "storage.encryption" -> entry.key()
                                              .equals("active_key_id")
                                         ? ""
                                         : "active_key_id = \"alpha\"\n";
            default -> "";
        };
    }

    private static String otherTlsKey(Entry entry) {
        return TLS_KEYS.stream()
                       .filter(key -> !key.equals(entry.key()))
                       .map(key -> key + " = \"x\"\n")
                       .reduce("", String::concat);
    }

    private static String s3Context(Entry entry) {
        return entry.key()
                    .equals("kind")
               ? prerequisites(entry)
               : "kind = \"s3\"\n" + prerequisites(entry);
    }

    private static String prerequisites(Entry entry) {
        return S3_PREREQUISITES.stream()
                               .filter(key -> !key.equals(entry.key()))
                               .map(key -> key + " = " + (key.equals("credentials")
                                                          ? "\"env\""
                                                          : "\"x\"") + "\n")
                               .reduce("", String::concat);
    }

    /// The `AetherConfig` of a successful load, the refusal text of a failed one, or the exception text of a throw.
    private static Object outcome(String toml) {
        try {
            return ConfigLoader.loadFromString(toml, _ -> null)
                               .<Object> fold(Cause::message, config -> config);
        } catch (RuntimeException e) {
            return "THREW " + e;
        }
    }

    private static String describe(Object outcome) {
        return outcome instanceof String text
               ? "refused: " + text
               : "loaded";
    }

    private static String id(Entry entry) {
        return entry.scope() + "|" + entry.key();
    }

    private static String label(Entry entry) {
        return "[" + entry.concreteScope() + "] " + entry.key();
    }
}
