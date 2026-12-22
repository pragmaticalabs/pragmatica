// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.

package org.pragmatica.aether.config;

import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class ConfigLoaderTest {

    /// #957 — `[alerts]`. Before this ticket NO `.toml` in the repo carried an `[alert...]` section and
    /// `AlertConfig` was not a component of `AetherConfig`, so webhook delivery was unreachable by any
    /// configuration and the #969 hysteresis margin had nowhere to live.
    @Test
    void loadFromString_parsesAlertsSection() {
        var toml = """
            [cluster]
            environment = "docker"
            nodes = 3

            [alerts]
            enabled = true
            hysteresis_margin = 0.10

            [alerts.webhook]
            enabled = true
            urls = ["https://example.invalid/hook"]
            retry_count = 5
            timeout = "9s"
            """;

        ConfigLoader.loadFromString(toml)
            .onFailure(cause -> Assertions.fail(cause.message()))
            .onSuccess(config -> config.alerts()
                                       .onEmpty(() -> Assertions.fail("[alerts] must populate AetherConfig.alerts()"))
                                       .onPresent(alerts -> {
                                           assertThat(alerts.hysteresisMargin()).isEqualTo(0.10);
                                           assertThat(alerts.webhook().enabled()).isTrue();
                                           assertThat(alerts.webhook().urls()).containsExactly("https://example.invalid/hook");
                                           assertThat(alerts.webhook().retryCount()).isEqualTo(5);
                                           assertThat(alerts.check().isSuccess()).isTrue();
                                       }));
    }

    /// #1302: the checkpoint-lag alert thresholds are read from `[alerts]`, and each defaults on its own
    /// when absent.
    @Test
    void loadFromString_alertsEntityCheckpointLag_readsBothKeys_andDefaultsEachWhenAbsent() {
        var both = """
            [cluster]
            environment = "docker"

            [alerts]
            entity_checkpoint_lag_warning = 2000
            entity_checkpoint_lag_critical = 4000
            """;
        var warningOnly = """
            [cluster]
            environment = "docker"

            [alerts]
            entity_checkpoint_lag_warning = 3000
            """;

        ConfigLoader.loadFromString(both)
            .onFailure(cause -> Assertions.fail(cause.message()))
            .onSuccess(config -> config.alerts()
                                       .onEmpty(() -> Assertions.fail("[alerts] must populate AetherConfig.alerts()"))
                                       .onPresent(alerts -> assertThat(alerts.entityCheckpointLag())
                                                                .isEqualTo(AlertConfig.EntityCheckpointLag.entityCheckpointLag(2000, 4000))));
        ConfigLoader.loadFromString(warningOnly)
            .onFailure(cause -> Assertions.fail(cause.message()))
            .onSuccess(config -> config.alerts()
                                       .onEmpty(() -> Assertions.fail("[alerts] must populate AetherConfig.alerts()"))
                                       .onPresent(alerts -> assertThat(alerts.entityCheckpointLag())
                                                                .isEqualTo(AlertConfig.EntityCheckpointLag.entityCheckpointLag(3000,
                                                                                                                             AlertConfig.EntityCheckpointLag.DEFAULT_CRITICAL))));
    }

    /// An `[alerts]` section that sets only the margin must NOT switch webhooks on. This is what keeps
    /// plumbing the config from enabling delivery by side effect — the operator opts in per section.
    @Test
    void loadFromString_alertsWithoutWebhookSection_leavesDeliveryDisabled() {
        var toml = """
            [cluster]
            environment = "docker"
            nodes = 3

            [alerts]
            hysteresis_margin = 0.02
            """;

        ConfigLoader.loadFromString(toml)
            .onFailure(cause -> Assertions.fail(cause.message()))
            .onSuccess(config -> config.alerts()
                                       .onEmpty(() -> Assertions.fail("[alerts] must populate AetherConfig.alerts()"))
                                       .onPresent(alerts -> {
                                           assertThat(alerts.hysteresisMargin()).isEqualTo(0.02);
                                           assertThat(alerts.webhook().enabled())
                                                   .describedAs("webhooks stay opt-in when no [alerts.webhook] section is given")
                                                   .isFalse();
                                           assertThat(alerts.webhook().urls()).isEmpty();
                                       }));
    }

    /// `[alerts.webhook]` written WITHOUT a bare `[alerts]` header — the natural thing an operator
    /// writes when all they want is a webhook.
    ///
    /// `TomlDocument.hasSection` is an exact key match, so `[alerts.webhook]` alone does not make
    /// `hasSection("alerts")` true. Keying the populate on the bare header therefore discarded this
    /// file's entire alert config **silently, with the boot gate never running** — no webhook, no
    /// error. A silent config trap inside the plumbing added to make configuration reachable.
    @Test
    void loadFromString_acceptsWebhookSubSectionWithoutABareAlertsHeader() {
        var toml = """
            [cluster]
            environment = "docker"
            nodes = 3

            [alerts.webhook]
            enabled = true
            urls = ["https://example.invalid/hook"]
            """;

        ConfigLoader.loadFromString(toml)
            .onFailure(cause -> Assertions.fail(cause.message()))
            .onSuccess(config -> config.alerts()
                                       .onEmpty(() -> Assertions.fail("[alerts.webhook] alone must still populate "
                                                                      + "AetherConfig.alerts() — otherwise the whole "
                                                                      + "section is silently discarded"))
                                       .onPresent(alerts -> {
                                           assertThat(alerts.webhook().enabled()).isTrue();
                                           assertThat(alerts.webhook().urls()).containsExactly("https://example.invalid/hook");
                                           assertThat(alerts.hysteresisMargin())
                                                   .describedAs("unstated margin falls back to the shipped default")
                                                   .isEqualTo(AlertConfig.DEFAULT_HYSTERESIS_MARGIN);
                                           assertThat(alerts.check().isSuccess())
                                                   .describedAs("and the boot gate runs on it")
                                                   .isTrue();
                                       }));
    }

    /// The same trap for the other sub-section, so a fix that special-cased only `webhook` is caught.
    @Test
    void loadFromString_acceptsEventsSubSectionWithoutABareAlertsHeader() {
        var toml = """
            [cluster]
            environment = "docker"
            nodes = 3

            [alerts.events]
            enabled = true
            """;

        ConfigLoader.loadFromString(toml)
            .onFailure(cause -> Assertions.fail(cause.message()))
            .onSuccess(config -> config.alerts()
                                       .onEmpty(() -> Assertions.fail("[alerts.events] alone must populate alerts()"))
                                       .onPresent(alerts -> assertThat(alerts.events().enabled()).isTrue()));
    }

    /// The control for both tests above: no `[alerts]` section leaves `alerts()` absent, and the node
    /// falls back to the shipped defaults rather than to a half-populated config.
    @Test
    void loadFromString_withoutAlertsSection_leavesAlertsAbsent() {
        var toml = """
            [cluster]
            environment = "docker"
            nodes = 3
            """;

        ConfigLoader.loadFromString(toml)
            .onFailure(cause -> Assertions.fail(cause.message()))
            .onSuccess(config -> assertThat(config.alerts().isEmpty()).isTrue());
    }

    @Test
    void loadFromString_parsesMinimalConfig() {
        var toml = """
            [cluster]
            environment = "docker"
            nodes = 5
            """;

        ConfigLoader.loadFromString(toml)
            .onFailure(cause -> Assertions.fail(cause.message()))
            .onSuccess(config -> {
                assertThat(config.environment()).isEqualTo(Environment.DOCKER);
                assertThat(config.cluster().nodes()).isEqualTo(5);
            });
    }

    @Test
    void loadFromString_defaultsReadLinearizationToNoOpRound_whenSectionAbsent() {
        var toml = """
            [cluster]
            environment = "docker"
            nodes = 5
            """;

        ConfigLoader.loadFromString(toml)
            .onFailure(cause -> Assertions.fail(cause.message()))
            .onSuccess(config -> assertThat(config.streaming().readLinearization()).isEqualTo(ReadLinearizationMode.NO_OP_ROUND));
    }

    @Test
    void loadFromString_parsesNoOpRoundReadLinearization() {
        var toml = """
            [cluster]
            environment = "docker"
            nodes = 5

            [durable-entity]
            read-linearization = "no-op-round"
            """;

        ConfigLoader.loadFromString(toml)
            .onFailure(cause -> Assertions.fail(cause.message()))
            .onSuccess(config -> assertThat(config.streaming().readLinearization()).isEqualTo(ReadLinearizationMode.NO_OP_ROUND));
    }

    @Test
    void loadFromString_rejectsLeaseReadLinearization_withNamedError() {
        var toml = """
            [cluster]
            environment = "docker"
            nodes = 5

            [durable-entity]
            read-linearization = "lease"
            """;

        ConfigLoader.loadFromString(toml)
            .onSuccess(config -> Assertions.fail("expected lease linearization to be rejected at parse"))
            .onFailure(cause -> assertThat(cause.message()).contains("lease linearization not implemented"));
    }

    @Test
    void loadFromString_rejectsUnknownReadLinearization() {
        var toml = """
            [cluster]
            environment = "docker"
            nodes = 5

            [durable-entity]
            read-linearization = "leader-lease"
            """;

        ConfigLoader.loadFromString(toml)
            .onSuccess(config -> Assertions.fail("expected unknown read-linearization to be rejected at parse"))
            .onFailure(cause -> assertThat(cause.message()).contains("unknown read-linearization"));
    }

    @Test
    void loadFromString_parsesFullConfig() {
        var toml = """
            [cluster]
            environment = "docker"
            nodes = 5
            tls = "true"

            [cluster.ports]
            management = 9080
            cluster = 9090

            [node]
            heap = "1g"
            gc = "g1"

            [docker]
            network = "custom-network"
            image = "custom-image:latest"
            """;

        ConfigLoader.loadFromString(toml)
            .onFailure(cause -> Assertions.fail(cause.message()))
            .onSuccess(config -> {
                assertThat(config.cluster().nodes()).isEqualTo(5);
                assertThat(config.cluster().tls()).isTrue();
                assertThat(config.cluster().ports().management()).isEqualTo(9080);
                assertThat(config.cluster().ports().cluster()).isEqualTo(9090);
                assertThat(config.node().heap()).isEqualTo("1g");
                assertThat(config.node().gc()).isEqualTo("g1");
                assertThat(config.docker().unwrap().network()).isEqualTo("custom-network");
                assertThat(config.docker().unwrap().image()).isEqualTo("custom-image:latest");
            });
    }

    @Test
    void loadFromString_usesDefaultsForMissingValues() {
        var toml = """
            [cluster]
            environment = "docker"
            """;

        ConfigLoader.loadFromString(toml)
            .onFailure(cause -> Assertions.fail(cause.message()))
            .onSuccess(config -> {
                // Should use Docker environment defaults
                assertThat(config.cluster().nodes()).isEqualTo(Environment.DOCKER.defaultNodes());
                assertThat(config.node().heap()).isEqualTo(Environment.DOCKER.defaultHeap());
                assertThat(config.cluster().ports().management()).isEqualTo(PortsConfig.DEFAULT_MANAGEMENT_PORT);
            });
    }

    @Test
    void loadFromString_parsesKubernetesConfig() {
        var toml = """
            [cluster]
            environment = "kubernetes"
            nodes = 5

            [kubernetes]
            namespace = "production"
            service_type = "LoadBalancer"
            storage_class = "ssd"
            """;

        ConfigLoader.loadFromString(toml)
            .onFailure(cause -> Assertions.fail(cause.message()))
            .onSuccess(config -> {
                assertThat(config.environment()).isEqualTo(Environment.KUBERNETES);
                assertThat(config.kubernetes().isPresent()).isTrue();
                assertThat(config.kubernetes().unwrap().namespace()).isEqualTo("production");
                assertThat(config.kubernetes().unwrap().serviceType()).isEqualTo("LoadBalancer");
                assertThat(config.kubernetes().unwrap().storageClass()).isEqualTo("ssd");
            });
    }

    @Test
    void loadFromString_parsesTlsConfigWithAutoGenerate() {
        var toml = """
            [cluster]
            environment = "docker"
            nodes = 5
            tls = "true"

            [tls]
            auto_generate = "true"
            """;

        ConfigLoader.loadFromString(toml)
            .onFailure(cause -> Assertions.fail(cause.message()))
            .onSuccess(config -> {
                assertThat(config.tlsEnabled()).isTrue();
                assertThat(config.tls().isPresent()).isTrue();
                assertThat(config.tls().unwrap().autoGenerate()).isTrue();
            });
    }

    @Test
    void loadFromString_parsesTlsConfigPaths() {
        // When auto_generate is false and paths are provided, validation will fail
        // if the files don't exist - so we test only that paths are parsed correctly
        var toml = """
            [cluster]
            environment = "docker"
            nodes = 5
            tls = "true"

            [tls]
            auto_generate = "false"
            cert_path = "/path/to/cert.pem"
            key_path = "/path/to/key.pem"
            ca_path = "/path/to/ca.pem"
            """;

        // This will fail validation because files don't exist,
        // but we verify the error message contains the parsed paths
        ConfigLoader.loadFromString(toml)
            .onSuccessRun(Assertions::fail)
            .onFailure(cause -> {
                var message = cause.message();
                assertThat(message).contains("/path/to/cert.pem");
                assertThat(message).contains("/path/to/key.pem");
                assertThat(message).contains("/path/to/ca.pem");
            });
    }

    @Test
    void loadFromString_fails_withInvalidToml() {
        var toml = "invalid [ toml";

        ConfigLoader.loadFromString(toml)
            .onSuccessRun(Assertions::fail);
    }

    @Test
    void loadFromString_fails_withInvalidNodeCount() {
        var toml = """
            [cluster]
            environment = "docker"
            nodes = 4
            """;

        ConfigLoader.loadFromString(toml)
            .onSuccessRun(Assertions::fail)
            .onFailure(cause -> assertThat(cause.message())
                .contains("which is even"));
    }

    @Test
    void fromEnvironment_returnsValidConfig() {
        var config = ConfigLoader.aetherConfig(Environment.DOCKER);

        ConfigValidator.validate(config)
            .onFailureRun(Assertions::fail);
    }

    @Test
    void parseDuration_parsesMilliseconds() {
        assertThat(ConfigLoader.parseDuration("500ms")).isEqualTo(Duration.ofMillis(500));
    }

    @Test
    void parseDuration_parsesSeconds() {
        assertThat(ConfigLoader.parseDuration("30s")).isEqualTo(Duration.ofSeconds(30));
    }

    @Test
    void parseDuration_parsesMinutes() {
        assertThat(ConfigLoader.parseDuration("5m")).isEqualTo(Duration.ofMinutes(5));
    }

    @Test
    void parseDuration_defaultsToSeconds() {
        assertThat(ConfigLoader.parseDuration("10")).isEqualTo(Duration.ofSeconds(10));
    }

    @Test
    void parseDuration_handlesBlankValue() {
        assertThat(ConfigLoader.parseDuration("")).isEqualTo(Duration.ofSeconds(1));
    }

    @Test
    void parseDuration_rejectsNull() {
        org.junit.jupiter.api.Assertions.assertThrows(NullPointerException.class,
            () -> ConfigLoader.parseDuration(null));
    }

    @Test
    void loadFromString_parsesDhtReplicationConfig() {
        var toml = """
            [cluster]
            environment = "docker"
            nodes = 3

            [dht.replication]
            cooldown_delay_ms = 5000
            cooldown_rate = 5000
            """;

        ConfigLoader.loadFromString(toml)
            .onFailure(cause -> Assertions.fail(cause.message()))
            .onSuccess(config -> {
                assertThat(config.dhtReplication().cooldownDelay().millis()).isEqualTo(5000);
                assertThat(config.dhtReplication().cooldownRate()).isEqualTo(5000);
            });
    }

    @Test
    void loadFromString_usesDefaultDhtReplicationConfig() {
        var toml = """
            [cluster]
            environment = "docker"
            nodes = 3
            """;

        ConfigLoader.loadFromString(toml)
            .onFailure(cause -> Assertions.fail(cause.message()))
            .onSuccess(config -> {
                assertThat(config.dhtReplication().cooldownDelay().millis()).isEqualTo(10_000);
                assertThat(config.dhtReplication().cooldownRate()).isEqualTo(10_000);
            });
    }

    /// #1777 track 1: the DHT's factors come from the cluster's committed `[replication]`; a node-local
    /// `target_rf` would be a second source of truth, so it is refused, naming where the setting lives now.
    @Test
    void loadFromString_targetRf_isRefusedNamingReplication() {
        var toml = """
            [cluster]
            environment = "docker"
            nodes = 3

            [dht.replication]
            target_rf = 5
            """;

        var message = ConfigLoader.loadFromString(toml)
                                  .fold(cause -> cause.message(), _ -> "loaded");

        assertThat(message).contains("target_rf").contains("[replication]");
    }

    /// C-DEL-1218 (#4096): the Rabia stall check is fixed by the protocol, so `phase_stall_check` is refused, not ignored.
    @Test
    void loadFromString_phaseStallCheck_isRefused() {
        var toml = """
            [cluster]
            environment = "docker"
            nodes = 3

            [timeouts.consensus]
            phase_stall_check = "500ms"
            """;

        var message = ConfigLoader.loadFromString(toml)
                                  .fold(cause -> cause.message(), _ -> "loaded");

        assertThat(message).contains("phase_stall_check").contains("removed");
    }

    /// C-DEL-1218 (#4096): the Rabia stall check is fixed by the protocol, so `git_persistence` is refused, not ignored.
    @Test
    void loadFromString_gitPersistence_isRefused() {
        var toml = """
            [cluster]
            environment = "docker"
            nodes = 3

            [timeouts.consensus]
            git_persistence = "30s"
            """;

        var message = ConfigLoader.loadFromString(toml)
                                  .fold(cause -> cause.message(), _ -> "loaded");

        assertThat(message).contains("git_persistence").contains("removed");
    }

    @Test
    void loadFromString_appliesCliOverrides() {
        var toml = """
            [cluster]
            environment = "docker"
            nodes = 3

            [node]
            heap = "256m"
            """;

        // This tests the override mechanism through loadWithOverrides
        // For now we test the direct loading
        ConfigLoader.loadFromString(toml)
            .onFailure(cause -> Assertions.fail(cause.message()))
            .onSuccess(config -> {
                assertThat(config.cluster().nodes()).isEqualTo(3);
                assertThat(config.node().heap()).isEqualTo("256m");
            });
    }

    @Test
    void loadFromString_parsesSliceConfigWithSingleRepository() {
        var toml = """
            [cluster]
            environment = "docker"
            nodes = 3

            [slice]
            repositories = ["builtin"]
            """;

        ConfigLoader.loadFromString(toml)
            .onFailure(cause -> Assertions.fail(cause.message()))
            .onSuccess(config -> {
                assertThat(config.slice().repositories()).hasSize(1);
                assertThat(config.slice().repositories().getFirst()).isInstanceOf(RepositoryType.Builtin.class);
            });
    }

    @Test
    void loadFromString_parsesSliceConfigWithMultipleRepositories() {
        var toml = """
            [cluster]
            environment = "docker"
            nodes = 3

            [slice]
            repositories = ["local", "builtin"]
            """;

        ConfigLoader.loadFromString(toml)
            .onFailure(cause -> Assertions.fail(cause.message()))
            .onSuccess(config -> {
                assertThat(config.slice().repositories()).hasSize(2);
                assertThat(config.slice().repositories().get(0)).isInstanceOf(RepositoryType.Local.class);
                assertThat(config.slice().repositories().get(1)).isInstanceOf(RepositoryType.Builtin.class);
            });
    }

    @Test
    void loadFromString_artifactArchiveRetention_defaultsToSevenDays_whenAbsent() {
        var toml = """
            [cluster]
            environment = "docker"
            nodes = 3

            [slice]
            repositories = ["builtin"]
            """;

        ConfigLoader.loadFromString(toml)
            .onFailure(cause -> Assertions.fail(cause.message()))
            .onSuccess(config -> assertThat(config.slice().artifactArchiveRetention().millis())
                .isEqualTo(7L * 24 * 60 * 60 * 1000));
    }

    @Test
    void loadFromString_artifactArchiveRetention_readsTheConfiguredPeriod_andKeepsTheRepositories() {
        var toml = """
            [cluster]
            environment = "docker"
            nodes = 3

            [slice]
            repositories = ["local", "builtin"]
            artifact_archive_retention = "30d"
            """;

        ConfigLoader.loadFromString(toml)
            .onFailure(cause -> Assertions.fail(cause.message()))
            .onSuccess(config -> {
                assertThat(config.slice().artifactArchiveRetention().millis()).isEqualTo(30L * 24 * 60 * 60 * 1000);
                assertThat(config.slice().repositories()).hasSize(2);
            });
    }

    @Test
    void loadFromString_artifactArchiveRetention_applies_withoutARepositoriesKey() {
        var toml = """
            [cluster]
            environment = "docker"
            nodes = 3

            [slice]
            artifact_archive_retention = "12h"
            """;

        ConfigLoader.loadFromString(toml)
            .onFailure(cause -> Assertions.fail(cause.message()))
            .onSuccess(config -> {
                assertThat(config.slice().artifactArchiveRetention().millis()).isEqualTo(12L * 60 * 60 * 1000);
                assertThat(config.slice().repositories().getFirst()).isInstanceOf(RepositoryType.Local.class);
            });
    }

    @Test
    void loadFromString_artifactMaxVersions_defaultsTo10000_readsTheConfiguredBound_andValidates() {
        var base = """
            [cluster]
            environment = "docker"
            nodes = 3

            [slice]
            """;

        ConfigLoader.loadFromString(base)
            .onFailure(cause -> Assertions.fail(cause.message()))
            .onSuccess(config -> assertThat(config.slice().artifactMaxVersions()).isEqualTo(10_000));
        ConfigLoader.loadFromString(base + "artifact_max_versions = 250\n")
            .onFailure(cause -> Assertions.fail(cause.message()))
            .onSuccess(config -> assertThat(config.slice().artifactMaxVersions()).isEqualTo(250));
        ConfigLoader.loadFromString(base + "artifact_max_versions = 0\n")
            .flatMap(ConfigValidator::validate)
            .onSuccessRun(Assertions::fail)
            .onFailure(cause -> assertThat(cause.message()).contains("artifact_max_versions"));
    }

    @Test
    void validate_rejectsAnUnparseableOrNonPositiveArtifactArchiveRetention() {
        for (var value : new String[]{"soon", "0s"}) {
            var toml = """
                [cluster]
                environment = "docker"
                nodes = 3

                [slice]
                artifact_archive_retention = "%s"
                """.formatted(value);

            ConfigLoader.loadFromString(toml)
                .flatMap(ConfigValidator::validate)
                .onSuccessRun(Assertions::fail)
                .onFailure(cause -> assertThat(cause.message()).as(value).contains("artifact_archive_retention"));
        }
    }

    @Test
    void loadFromString_parsesCoreMaxFromToml() {
        var toml = """
            [cluster]
            environment = "docker"
            nodes = 5
            core_max = 5
            """;

        ConfigLoader.loadFromString(toml)
            .onFailure(cause -> Assertions.fail(cause.message()))
            .onSuccess(config -> {
                assertThat(config.cluster().coreMax()).isEqualTo(5);
            });
    }

    @Test
    void loadFromString_defaultsCoreMaxToZero() {
        var toml = """
            [cluster]
            environment = "docker"
            nodes = 3
            """;

        ConfigLoader.loadFromString(toml)
            .onFailure(cause -> Assertions.fail(cause.message()))
            .onSuccess(config -> {
                assertThat(config.cluster().coreMax()).isEqualTo(0);
            });
    }

    @Test
    void loadFromString_usesDefaultSliceConfigWhenNotSpecified() {
        var toml = """
            [cluster]
            environment = "docker"
            nodes = 3
            """;

        ConfigLoader.loadFromString(toml)
            .onFailure(cause -> Assertions.fail(cause.message()))
            .onSuccess(config -> {
                assertThat(config.slice().repositories()).hasSize(1);
                assertThat(config.slice().repositories().getFirst()).isInstanceOf(RepositoryType.Local.class);
            });
    }

    // SPEC: §11.5 [streaming] section — custom values honored
    @Test
    void loadFromString_streamingSection_customValuesHonored() {
        var toml = """
            [cluster]
            environment = "docker"
            nodes = 3

            [streaming]
            publish_forward_timeout = "8s"
            read_forward_timeout = "500ms"
            max_read_response_bytes = "16MB"
            """;

        ConfigLoader.loadFromString(toml)
            .onFailure(cause -> Assertions.fail(cause.message()))
            .onSuccess(config -> {
                assertThat(config.streaming().publishForwardTimeout().millis()).isEqualTo(8000L);
                assertThat(config.streaming().readForwardTimeout().millis()).isEqualTo(500L);
                assertThat(config.streaming().maxReadResponseBytes()).isEqualTo(16L * 1024 * 1024);
            });
    }

    /// #1604: the streams disk-tier cap is a per-node knob; unset means "derive from the filesystem" (0).
    @Test
    void loadFromString_segmentDiskMaxBytes_parsedAsDataSize_andDefaultsToDerive() {
        var withCap = """
            [cluster]
            environment = "docker"
            nodes = 3

            [streaming]
            segment_disk_max_bytes = "8GB"
            """;
        var withoutCap = """
            [cluster]
            environment = "docker"
            nodes = 3

            [streaming]
            reshuffle_concurrency = 2
            """;

        ConfigLoader.loadFromString(withCap)
            .onFailure(cause -> Assertions.fail(cause.message()))
            .onSuccess(config -> assertThat(config.streaming().segmentDiskMaxBytes()).isEqualTo(8L * 1024 * 1024 * 1024));
        ConfigLoader.loadFromString(withoutCap)
            .onFailure(cause -> Assertions.fail(cause.message()))
            .onSuccess(config -> assertThat(config.streaming().segmentDiskMaxBytes())
                                     .isEqualTo(StreamingConfig.DERIVE_SEGMENT_DISK_MAX_BYTES));
    }

    /// #2258: the cap on this node's DHT bytes of `stream-segments` is a per-node knob; unset derives max(64 MiB, max heap / 4).
    @Test
    void loadFromString_dhtSegmentMaxBytes_parsedAsDataSize_andDefaultsToDeriveFromTheHeap() {
        var withCap = """
            [cluster]
            environment = "docker"
            nodes = 3

            [streaming]
            dht_segment_max_bytes = "256MB"
            """;
        var withoutCap = """
            [cluster]
            environment = "docker"
            nodes = 3

            [streaming]
            reshuffle_concurrency = 2
            """;

        ConfigLoader.loadFromString(withCap)
            .onFailure(cause -> Assertions.fail(cause.message()))
            .onSuccess(config -> assertThat(config.streaming().effectiveDhtSegmentMaxBytes(512L << 20)).isEqualTo(256L << 20));
        ConfigLoader.loadFromString(withoutCap)
            .onFailure(cause -> Assertions.fail(cause.message()))
            .onSuccess(config -> {
                assertThat(config.streaming().dhtSegmentMaxBytes()).isEqualTo(StreamingConfig.DERIVE_DHT_SEGMENT_MAX_BYTES);
                assertThat(config.streaming().effectiveDhtSegmentMaxBytes(512L << 20)).as("-Xmx512m: a quarter is 128 MiB").isEqualTo(128L << 20);
                assertThat(config.streaming().effectiveDhtSegmentMaxBytes(128L << 20)).as("the 64 MiB floor").isEqualTo(64L << 20);
            });
    }

    /// #1730: the ISR lag bound is configurable; unset keeps the 30 s default.
    @Test
    void loadFromString_isrLagMax_parsedAsDuration_andDefaultsTo30Seconds() {
        var withBound = """
            [cluster]
            environment = "docker"
            nodes = 3

            [streaming]
            isr_lag_max = "45s"
            """;
        var withoutBound = """
            [cluster]
            environment = "docker"
            nodes = 3

            [streaming]
            reshuffle_concurrency = 2
            """;

        ConfigLoader.loadFromString(withBound)
            .onFailure(cause -> Assertions.fail(cause.message()))
            .onSuccess(config -> assertThat(config.streaming().isrLagMax().millis()).isEqualTo(45_000L));
        ConfigLoader.loadFromString(withoutBound)
            .onFailure(cause -> Assertions.fail(cause.message()))
            .onSuccess(config -> assertThat(config.streaming().isrLagMax()).isEqualTo(StreamingConfig.DEFAULT_ISR_LAG_MAX));
    }

    /// #2201 C-02 (spec 4.2): the four run-forming sealer thresholds are `[streaming]` keys; unset, each keeps its default (all four
    /// are guesses, see the constants); a malformed value is refused by name, never defaulted (#1455).
    @Test
    void loadFromString_sealRunThresholds_parsed_defaultToTheGuesses_andAMalformedValueIsRefused() {
        var header = """
            [cluster]
            environment = "docker"
            nodes = 3

            [streaming]
            """;

        ConfigLoader.loadFromString(header + """
                                             seal_run_bytes = "2MB"
                                             seal_run_events = 100
                                             seal_run_age = "2s"
                                             seal_merge_bytes = "8MB"
                                             """)
            .onFailure(cause -> Assertions.fail(cause.message()))
            .onSuccess(config -> {
                assertThat(config.streaming().sealRunBytes()).isEqualTo(2L << 20);
                assertThat(config.streaming().sealRunEvents()).isEqualTo(100);
                assertThat(config.streaming().sealRunAge().millis()).isEqualTo(2_000L);
                assertThat(config.streaming().sealMergeBytes()).isEqualTo(8L << 20);
            });
        ConfigLoader.loadFromString(header + "reshuffle_concurrency = 2\n")
            .onFailure(cause -> Assertions.fail(cause.message()))
            .onSuccess(config -> {
                assertThat(config.streaming().sealRunBytes()).isEqualTo(StreamingConfig.DEFAULT_SEAL_RUN_BYTES);
                assertThat(config.streaming().sealRunEvents()).isEqualTo(StreamingConfig.DEFAULT_SEAL_RUN_EVENTS);
                assertThat(config.streaming().sealRunAge()).isEqualTo(StreamingConfig.DEFAULT_SEAL_RUN_AGE);
                assertThat(config.streaming().sealMergeBytes()).isEqualTo(StreamingConfig.DEFAULT_SEAL_MERGE_BYTES);
            });
        assertThat(StreamingConfig.DEFAULT_SEAL_RUN_BYTES).isEqualTo(1L << 20);
        assertThat(StreamingConfig.DEFAULT_SEAL_RUN_EVENTS).isEqualTo(4096);
        assertThat(StreamingConfig.DEFAULT_SEAL_RUN_AGE.millis()).isEqualTo(5_000L);
        assertThat(StreamingConfig.DEFAULT_SEAL_MERGE_BYTES).isEqualTo(4L << 20);
        for (var bad : List.of("seal_run_bytes = \"lots\"", "seal_run_events = \"many\"", "seal_run_age = \"soon\"", "seal_merge_bytes = \"big\"")) {
            assertThat(ConfigLoader.loadFromString(header + bad + "\n").isFailure()).as("%s is refused, never defaulted (#1455)", bad).isTrue();
        }
    }

    /// Know 73fd8d9759: `seal_merge_bytes` is bounded below 2 GiB (a merged block is one array), at 256 MiB; `seal_run_age` at one
    /// day, far below the overflow of the age timer's deadline. Each bound itself loads, and a value past it is refused at load by
    /// name. Red under "no bound" and under "the bound itself is refused".
    @Test
    void loadFromString_sealMergeBytesAndSealRunAge_areBounded_theBoundLoads_andAValuePastItIsRefused() {
        var header = """
            [cluster]
            environment = "docker"
            nodes = 3

            [streaming]
            """;

        ConfigLoader.loadFromString(header + "seal_merge_bytes = \"256MB\"\nseal_run_age = \"1d\"\n")
            .onFailure(cause -> Assertions.fail(cause.message()))
            .onSuccess(config -> {
                assertThat(config.streaming().sealMergeBytes()).isEqualTo(256L << 20);
                assertThat(config.streaming().sealRunAge().millis()).isEqualTo(86_400_000L);
            });
        for (var past : List.of("seal_merge_bytes = \"100GB\"", "seal_merge_bytes = \"257MB\"")) {
            ConfigLoader.loadFromString(header + past + "\n")
                .onSuccess(_ -> Assertions.fail(past + " must be refused"))
                .onFailure(cause -> assertThat(cause.message()).as(past).contains("streaming.seal_merge_bytes"));
        }
        for (var past : List.of("seal_run_age = \"2d\"", "seal_run_age = \"25h\"")) {
            ConfigLoader.loadFromString(header + past + "\n")
                .onSuccess(_ -> Assertions.fail(past + " must be refused"))
                .onFailure(cause -> assertThat(cause.message()).as(past).contains("streaming.seal_run_age"));
        }
    }

    /// NT-22 (#2201 C-03, spec 4.4 items 1 and 3): the off-heap stream memory budget and the sealer's pending-seal heap cap are
    /// `[streaming]` data sizes; unset, each is DERIVE (the node derives it at boot). Present but malformed, zero or negative
    /// refuses the load naming the key: there is no silent fallback (D-12), so `0` cannot be written to mean "derive". The four
    /// `seal_*` keys parse beside them.
    @Test
    void loadFromString_maxMemoryBytesAndSealPendingCapBytes_parsed_unsetDerives_andAMalformedOrNonPositiveValueIsRefused() {
        var header = """
            [cluster]
            environment = "docker"
            nodes = 3

            [streaming]
            """;

        ConfigLoader.loadFromString(header + """
                                             max_memory_bytes = "512MB"
                                             seal_pending_cap_bytes = 1048576
                                             seal_run_bytes = "2MB"
                                             seal_run_events = 100
                                             seal_run_age = "2s"
                                             seal_merge_bytes = "8MB"
                                             """)
            .onFailure(cause -> Assertions.fail(cause.message()))
            .onSuccess(config -> {
                assertThat(config.streaming().maxMemoryBytes()).isEqualTo(512L << 20);
                assertThat(config.streaming().sealPendingCapBytes()).isEqualTo(1L << 20);
                assertThat(config.streaming().sealRunBytes()).isEqualTo(2L << 20);
                assertThat(config.streaming().sealRunEvents()).isEqualTo(100);
                assertThat(config.streaming().sealRunAge().millis()).isEqualTo(2_000L);
                assertThat(config.streaming().sealMergeBytes()).isEqualTo(8L << 20);
            });
        ConfigLoader.loadFromString(header + "reshuffle_concurrency = 2\n")
            .onFailure(cause -> Assertions.fail(cause.message()))
            .onSuccess(config -> {
                assertThat(config.streaming().maxMemoryBytes()).isEqualTo(StreamingConfig.DERIVE_MAX_MEMORY_BYTES);
                assertThat(config.streaming().sealPendingCapBytes()).isEqualTo(StreamingConfig.DERIVE_SEAL_PENDING_CAP_BYTES);
            });
        for (var key : List.of("max_memory_bytes", "seal_pending_cap_bytes")) {
            for (var bad : List.of("\"lots\"", "\"12XB\"", "0", "\"0MB\"", "-1")) {
                ConfigLoader.loadFromString(header + key + " = " + bad + "\n")
                    .onSuccess(_ -> Assertions.fail(key + " = " + bad + " must be refused, never defaulted"))
                    .onFailure(cause -> assertThat(cause.message()).as("%s = %s", key, bad).contains(key));
            }
        }
    }

    /// #263: `replication_batch_max_events` / `replication_batch_max_delay` parse, default to the batcher's 100 events / 1 ms
    /// when unset, and a batch that can never fill or a window that is not positive is refused naming the key.
    @Test
    void loadFromString_replicationBatchKeys_parsed_unsetDefaults_andANonPositiveValueIsRefused() {
        var header = """
            [cluster]
            environment = "docker"
            nodes = 3

            [streaming]
            """;

        ConfigLoader.loadFromString(header + """
                                             replication_batch_max_events = 250
                                             replication_batch_max_delay = "3ms"
                                             """)
            .onFailure(cause -> Assertions.fail(cause.message()))
            .onSuccess(config -> {
                assertThat(config.streaming().replicationBatchMaxEvents()).isEqualTo(250);
                assertThat(config.streaming().replicationBatchMaxDelay().millis()).isEqualTo(3L);
            });
        ConfigLoader.loadFromString(header + "reshuffle_concurrency = 2\n")
            .onFailure(cause -> Assertions.fail(cause.message()))
            .onSuccess(config -> {
                assertThat(config.streaming().replicationBatchMaxEvents()).isEqualTo(100);
                assertThat(config.streaming().replicationBatchMaxDelay().millis()).isEqualTo(1L);
            });
        for (var bad : List.of("replication_batch_max_events = 0", "replication_batch_max_delay = \"0ms\"")) {
            var key = bad.substring(0, bad.indexOf(' '));

            ConfigLoader.loadFromString(header + bad + "\n")
                .onSuccess(_ -> Assertions.fail(bad + " must be refused"))
                .onFailure(cause -> assertThat(cause.message()).as(bad).contains(key));
        }
    }

    /// NT-22 (spec 4.4 items 2 and 3): the derived budget is one eighth of physical memory clamped to [128 MiB, 1 GiB] (a guess),
    /// and the derived pending cap is the smaller of the budget and 256 MiB (a guess), so raising the off-heap budget does not
    /// raise the sealer's heap exposure past 256 MiB. A configured cap is kept whatever the budget.
    @Test
    void derivedMemoryBudget_isAnEighthOfPhysicalMemoryClamped_andThePendingCapIsDecoupledFromIt() {
        assertThat(StreamingConfig.derivedMaxMemoryBytes(0L)).isEqualTo(128L << 20);
        assertThat(StreamingConfig.derivedMaxMemoryBytes(512L << 20)).as("an eighth is 64 MiB: the 128 MiB floor").isEqualTo(128L << 20);
        assertThat(StreamingConfig.derivedMaxMemoryBytes(4L << 30)).as("4 GiB: an eighth").isEqualTo(512L << 20);
        assertThat(StreamingConfig.derivedMaxMemoryBytes(5L << 30)).as("5 GiB: an eighth").isEqualTo(640L << 20);
        assertThat(StreamingConfig.derivedMaxMemoryBytes(8L << 30)).as("8 GiB: an eighth is the 1 GiB ceiling").isEqualTo(1L << 30);
        assertThat(StreamingConfig.derivedMaxMemoryBytes(64L << 30)).as("64 GiB: the 1 GiB ceiling").isEqualTo(1L << 30);

        var derived = StreamingConfig.streamingConfig();

        assertThat(derived.effectiveSealPendingCapBytes(128L << 20)).isEqualTo(128L << 20);
        assertThat(derived.effectiveSealPendingCapBytes(1L << 30)).as("decoupled: a 1 GiB budget caps the heap copies at 256 MiB").isEqualTo(256L << 20);
        assertThat(derived.withMemoryBudget(StreamingConfig.DERIVE_MAX_MEMORY_BYTES, 64L << 20).effectiveSealPendingCapBytes(1L << 30))
            .as("a configured cap is kept").isEqualTo(64L << 20);
    }

    /// #2080: the promotion escape bound is configurable, defaults to 120 s (a guess, see the default's doc) and may not be below the
    /// alarm bounds (two SWIM suspect windows, 20 s; the replica contest's 20 s source wait).
    @Test
    void loadFromString_promotionEscapeAfter_parsed_defaultsTo120Seconds_andIsNotAllowedBelowTheAlarm() {
        var header = """
            [cluster]
            environment = "docker"
            nodes = 3

            [streaming]
            """;

        ConfigLoader.loadFromString(header + "promotion_escape_after = \"45s\"\n")
            .onFailure(cause -> Assertions.fail(cause.message()))
            .onSuccess(config -> assertThat(config.streaming().promotionEscapeAfter().millis()).isEqualTo(45_000L));
        ConfigLoader.loadFromString(header + "reshuffle_concurrency = 2\n")
            .onFailure(cause -> Assertions.fail(cause.message()))
            .onSuccess(config -> assertThat(config.streaming().promotionEscapeAfter()).isEqualTo(StreamingConfig.DEFAULT_PROMOTION_ESCAPE_AFTER));
        assertThat(StreamingConfig.DEFAULT_PROMOTION_ESCAPE_AFTER.millis()).isEqualTo(120_000L);
        ConfigLoader.loadFromString(header + "promotion_escape_after = \"19s\"\n")
            .onSuccess(config -> Assertions.fail("19 s is below the 20 s alarm bound and must be refused"))
            .onFailure(cause -> assertThat(cause.message()).contains("promotion_escape_after"));
        ConfigLoader.loadFromString(header + "promotion_escape_after = \"20s\"\n")
            .onFailure(cause -> Assertions.fail("exactly the alarm bound is allowed: " + cause.message()));
    }

    /// #2084 F3: the validation floor is the LARGER of two swim suspect windows and the replica contest's source-wait bound; pinned with
    /// non-default values so neither term, nor a single suspect window, can stand in for the other. Mutations: alarm-only, contest-only and
    /// one-window floors each turn a case red.
    @Test
    void loadFromString_promotionEscapeAfter_floorIsTheLargerOfTheAlarmAndTheContestWait() {
        var suspect30 = """
            [cluster]
            environment = "docker"
            nodes = 3

            [timeouts.swim]
            suspect_timeout = "30s"

            [streaming]
            promotion_escape_after = "%s"
            """;
        var readTimeout10 = """
            [cluster]
            environment = "docker"
            nodes = 3

            [streaming]
            read_forward_timeout = "10s"
            promotion_escape_after = "%s"
            """;

        ConfigLoader.loadFromString(suspect30.formatted("59s"))
            .onSuccess(config -> Assertions.fail("two 30 s suspect windows give a 60 s floor; 59 s must be refused"))
            .onFailure(cause -> assertThat(cause.message()).contains("promotion_escape_after").contains("60000"));
        ConfigLoader.loadFromString(suspect30.formatted("60s")).onFailure(cause -> Assertions.fail("exactly the 60 s floor is allowed: " + cause.message()));
        ConfigLoader.loadFromString(readTimeout10.formatted("99s"))
            .onSuccess(config -> Assertions.fail("a 10 s read timeout gives a 100 s contest wait; 99 s must be refused"))
            .onFailure(cause -> assertThat(cause.message()).contains("promotion_escape_after").contains("100000"));
        ConfigLoader.loadFromString(readTimeout10.formatted("100s")).onFailure(cause -> Assertions.fail("exactly the 100 s floor is allowed: " + cause.message()));
    }

    // SPEC: §8.3 absence of [streaming] section → defaults
    @Test
    void loadFromString_streamingSectionAbsent_defaultsApplied() {
        var toml = """
            [cluster]
            environment = "docker"
            nodes = 3
            """;

        ConfigLoader.loadFromString(toml)
            .onFailure(cause -> Assertions.fail(cause.message()))
            .onSuccess(config -> {
                var defaults = StreamingConfig.streamingConfig();
                assertThat(config.streaming().publishForwardTimeout()).isEqualTo(defaults.publishForwardTimeout());
                assertThat(config.streaming().readForwardTimeout()).isEqualTo(defaults.readForwardTimeout());
                assertThat(config.streaming().maxReadResponseBytes()).isEqualTo(defaults.maxReadResponseBytes());
            });
    }

    // #634-3: the stream WAL's base directory as a first-class [storage.streams] key. Empty means
    // DERIVE the pre-#634-3 sibling path, so an absent key must change nothing for deployments that
    // never heard of it.
    @Test
    void loadFromString_parsesWalPath_whenStorageSectionDeclaresIt() {
        var toml = """
            [cluster]
            environment = "docker"
            nodes = 5

            [storage.streams]
            disk_path = "/data/aether/streams"
            wal_path = "/mnt/nvme/aether-wal"
            """;

        ConfigLoader.loadFromString(toml)
            .onFailure(cause -> Assertions.fail(cause.message()))
            .onSuccess(config -> assertWalPath(config, "/mnt/nvme/aether-wal", true));
    }

    @Test
    void loadFromString_walPathAbsent_derivesTheDefaultPath() {
        var toml = """
            [cluster]
            environment = "docker"
            nodes = 5

            [storage.streams]
            disk_path = "/data/aether/streams"
            """;

        ConfigLoader.loadFromString(toml)
            .onFailure(cause -> Assertions.fail(cause.message()))
            .onSuccess(config -> assertWalPath(config, "", false));
    }

    // A blank value is an operator saying nothing, not an operator asking for the filesystem root:
    // the value is carried through verbatim (so the loader is not silently dropping keys) yet reports
    // as non-explicit, which is what routes it back to the derived path.
    @Test
    void loadFromString_blankWalPath_derivesTheDefaultPath() {
        var toml = """
            [cluster]
            environment = "docker"
            nodes = 5

            [storage.streams]
            wal_path = "   "
            """;

        ConfigLoader.loadFromString(toml)
            .onFailure(cause -> Assertions.fail(cause.message()))
            .onSuccess(config -> assertWalPath(config, "   ", false));
    }

    // `[storage.<name>] promotion` is the kill switch for background tier promotion on that instance. Absent means ON,
    // so a deployment that never heard of the key promotes; a wrong-typed value is refused by name (#1455), not
    // defaulted.
    @Test
    void loadFromString_promotionKey_switchesPromotionOffForThatInstanceOnly() {
        var toml = """
            [cluster]
            environment = "docker"
            nodes = 5

            [storage.artifacts]
            promotion = false

            [storage.content]
            disk_path = "/data/aether/content"
            """;

        ConfigLoader.loadFromString(toml)
            .onFailure(cause -> Assertions.fail(cause.message()))
            .onSuccess(config -> {
                assertThat(config.storage().get("artifacts").promotion()).isFalse();
                assertThat(config.storage().get("content").promotion()).as("absent means on").isTrue();
            });
    }

    @Test
    void loadFromString_promotionKeyOfTheWrongType_isRefusedByName() {
        var toml = """
            [cluster]
            environment = "docker"
            nodes = 5

            [storage.artifacts]
            promotion = "yes"
            """;

        ConfigLoader.loadFromString(toml)
            .onSuccess(config -> Assertions.fail("a wrong-typed promotion value must not take the default"))
            .onFailure(cause -> assertThat(cause.message()).contains("promotion"));
    }

    // Cross-node block prefetching is ON for every instance unless an operator switches it off per instance.
    @Test
    void loadFromString_prefetchAbsent_isOn() {
        var toml = """
            [cluster]
            environment = "docker"
            nodes = 5

            [storage.artifacts]
            disk_path = "/data/aether/artifacts"
            """;

        ConfigLoader.loadFromString(toml)
            .onFailure(cause -> Assertions.fail(cause.message()))
            .onSuccess(config -> assertThat(config.storage().get("artifacts").prefetch()).isTrue());
    }

    @Test
    void loadFromString_prefetchFalse_switchesItOffForThatInstanceOnly() {
        var toml = """
            [cluster]
            environment = "docker"
            nodes = 5

            [storage.artifacts]
            prefetch = false

            [storage.content]
            disk_path = "/data/aether/content"
            """;

        ConfigLoader.loadFromString(toml)
            .onFailure(cause -> Assertions.fail(cause.message()))
            .onSuccess(config -> {
                assertThat(config.storage().get("artifacts").prefetch()).isFalse();
                assertThat(config.storage().get("content").prefetch()).isTrue();
            });
    }

    @Test
    void loadFromString_prefetchWrongType_isRefused() {
        var toml = """
            [cluster]
            environment = "docker"
            nodes = 5

            [storage.artifacts]
            prefetch = "sometimes"
            """;

        assertThat(ConfigLoader.loadFromString(toml).isFailure()).as("a wrong-typed value is refused, never defaulted (#1455)").isTrue();
    }

    @Test
    void loadFromString_prefetchMaxInFlightAbsent_isTheDefaultFour() {
        var toml = """
            [cluster]
            environment = "docker"
            nodes = 5

            [storage.artifacts]
            disk_path = "/data/aether/artifacts"
            """;

        ConfigLoader.loadFromString(toml)
            .onFailure(cause -> Assertions.fail(cause.message()))
            .onSuccess(config -> assertThat(config.storage().get("artifacts").prefetchMaxInFlight()).isEqualTo(4));
    }

    @Test
    void loadFromString_prefetchMaxInFlight_isReadPerInstance() {
        var toml = """
            [cluster]
            environment = "docker"
            nodes = 5

            [storage.artifacts]
            prefetch_max_in_flight = 9

            [storage.content]
            disk_path = "/data/aether/content"
            """;

        ConfigLoader.loadFromString(toml)
            .onFailure(cause -> Assertions.fail(cause.message()))
            .onSuccess(config -> {
                assertThat(config.storage().get("artifacts").prefetchMaxInFlight()).isEqualTo(9);
                assertThat(config.storage().get("content").prefetchMaxInFlight()).isEqualTo(4);
            });
    }

    @Test
    void loadFromString_prefetchMaxInFlightNotAPositiveInteger_isRefused() {
        for (var bad : new String[]{"0", "-3", "\"many\"", "2.5", "true"}) {
            var toml = """
                [cluster]
                environment = "docker"
                nodes = 5

                [storage.artifacts]
                prefetch_max_in_flight = %s
                """.formatted(bad);

            assertThat(ConfigLoader.loadFromString(toml).isFailure())
                .as("prefetch_max_in_flight = %s is refused, never defaulted (#1455)", bad)
                .isTrue();
        }
    }

    @Test
    void loadFromString_maxBlockBytesAbsent_isSixteenMiB() {
        var toml = """
            [cluster]
            environment = "docker"
            nodes = 5

            [storage.artifacts]
            disk_path = "/data/aether/artifacts"
            """;

        ConfigLoader.loadFromString(toml)
            .onFailure(cause -> Assertions.fail(cause.message()))
            .onSuccess(config -> assertThat(config.storage().get("artifacts").maxBlockBytes()).isEqualTo(16_777_216));
    }

    @Test
    void loadFromString_maxBlockBytes_isReadPerInstance() {
        var toml = """
            [cluster]
            environment = "docker"
            nodes = 5

            [storage.artifacts]
            max_block_bytes = 1048576

            [storage.content]
            disk_path = "/data/aether/content"
            """;

        ConfigLoader.loadFromString(toml)
            .onFailure(cause -> Assertions.fail(cause.message()))
            .onSuccess(config -> {
                assertThat(config.storage().get("artifacts").maxBlockBytes()).isEqualTo(1_048_576);
                assertThat(config.storage().get("content").maxBlockBytes()).isEqualTo(16_777_216);
            });
    }

    @Test
    void loadFromString_maxBlockBytesNotAPositiveInteger_isRefused() {
        for (var bad : new String[]{"0", "-3", "\"big\"", "2.5", "true"}) {
            var toml = """
                [cluster]
                environment = "docker"
                nodes = 5

                [storage.artifacts]
                max_block_bytes = %s
                """.formatted(bad);

            assertThat(ConfigLoader.loadFromString(toml).isFailure())
                .as("max_block_bytes = %s is refused, never defaulted (#1455)", bad)
                .isTrue();
        }
    }

    @Test
    void loadFromString_anchorRetention_isPerInstance_andDefaultsTo8() {
        var toml = """
            [cluster]
            environment = "docker"
            nodes = 5

            [storage.artifacts]
            anchor_retention = 3

            [storage.archive]
            anchor_retention = 2

            [storage.content]
            disk_path = "/data/aether/content"
            """;

        ConfigLoader.loadFromString(toml)
            .onFailure(cause -> Assertions.fail(cause.message()))
            .onSuccess(config -> {
                assertThat(config.storage().get("artifacts").anchorRetention()).isEqualTo(3);
                assertThat(config.storage().get("archive").anchorRetention()).as("the ruled minimum is accepted").isEqualTo(2);
                assertThat(config.storage().get("content").anchorRetention()).isEqualTo(8);
            });
    }

    @Test
    void loadFromString_anchorRetentionBelowTwoOrNotAnInteger_isRefused() {
        for (var bad : new String[]{"1", "0", "-2", "\"many\"", "2.5", "true"}) {
            var toml = """
                [cluster]
                environment = "docker"
                nodes = 5

                [storage.artifacts]
                anchor_retention = %s
                """.formatted(bad);

            assertThat(ConfigLoader.loadFromString(toml).isFailure())
                .as("anchor_retention = %s is refused, never defaulted (#1455)", bad)
                .isTrue();
        }
    }

    private static void assertWalPath(AetherConfig config, String expected, boolean explicit) {
        var storage = config.storage().get("streams");

        assertThat(storage).as("the [storage.streams] instance must be parsed at all").isNotNull();
        assertThat(storage.walPath()).isEqualTo(expected);
        assertThat(storage.hasExplicitWalPath()).isEqualTo(explicit);
    }

    /// #967. The app-HTTP listener must be able to carry an operator-supplied certificate. Reusing
    /// the cluster identity there presents `CN=<node-id>` signed by an internal CA that no public
    /// client trusts, so an operator has no way to serve real traffic over TLS.
    @Test
    void loadFromString_parsesAppHttpTlsSection() {
        var toml = """
                   [app-http]
                   enabled = true

                   [app-http.tls]
                   cert_path = "/etc/aether/app.crt"
                   key_path = "/etc/aether/app.key"
                   """;

        ConfigLoader.loadFromString(toml)
                    .onFailure(cause -> Assertions.fail(cause.message()))
                    .onSuccess(config -> {
                        var tls = config.appHttp().tls();

                        assertThat(tls.isPresent())
                                .describedAs("[app-http.tls] with both keys must produce an identity")
                                .isTrue();
                        tls.onPresent(appTls -> {
                            assertThat(appTls.certPath()).isEqualTo("/etc/aether/app.crt");
                            assertThat(appTls.keyPath()).isEqualTo("/etc/aether/app.key");
                        });
                    });
    }

    /// Control for the test above, and the case that decides the failure mode: half an identity is a
    /// configuration mistake. Falling back to the cluster certificate silently would hide it behind a
    /// listener that starts and then rejects every real client.
    @Test
    void loadFromString_appHttpTlsWithOnlyOneKey_yieldsNoIdentity() {
        var toml = """
                   [app-http]
                   enabled = true

                   [app-http.tls]
                   cert_path = "/etc/aether/app.crt"
                   """;

        ConfigLoader.loadFromString(toml)
                    .onFailure(cause -> Assertions.fail(cause.message()))
                    .onSuccess(config -> assertThat(config.appHttp().tls().isPresent())
                            .describedAs("cert_path without key_path must not yield a partial identity")
                            .isFalse());
    }

    @Test
    void loadFromString_withoutAppHttpTlsSection_yieldsNoIdentity() {
        var toml = """
                   [app-http]
                   enabled = true
                   """;

        ConfigLoader.loadFromString(toml)
                    .onFailure(cause -> Assertions.fail(cause.message()))
                    .onSuccess(config -> assertThat(config.appHttp().tls().isPresent()).isFalse());
    }

    /// #1019 round-1 review S1, corrected by #2052 — what a boot-time config validation failure DOES.
    ///
    /// It used to be discarded: `Main#loadConfigFile` applied `.option()` and the node booted on defaults, so this test pinned
    /// "a rejected config yields an EMPTY Option". That was true of the composition and false as a safety property, and it let a
    /// node boot without its TLS, port and secret settings. Since #2052 `Main#resolveConfig` keeps the failure and
    /// `Main#refuseConfig` exits 65; the process-level refusal is pinned by `MainConfigGivenBootTest` (a child JVM). What is
    /// observable from this module, and pinned here, is the half those depend on: a rejected config is a FAILURE result with a cause,
    /// not an empty value, so nothing downstream can mistake "config rejected" for "no config supplied".
    ///
    /// `nodes = 2` is below the structural floor and would be rejected by any floor this class might ever carry, so the test speaks
    /// about the failure, not about the value of the floor.
    @Test
    void load_validationFailure_isAFailureResultWithACause_notAnEmptyValue() {
        var rejected = """
            [cluster]
            environment = "docker"
            nodes = 2
            """;

        var result = ConfigLoader.loadFromString(rejected);

        assertThat(result.isFailure()).isTrue();
        result.onFailure(cause -> assertThat(cause.message()).isNotBlank());

        // Positive control: an accepted count loads, so the failure above is the rejection and not an always-failing loader.
        var accepted = """
            [cluster]
            environment = "docker"
            nodes = 3
            """;

        assertThat(ConfigLoader.loadFromString(accepted).isSuccess()).isTrue();
    }

    /// The dashboard's `dashboard_broadcast` timeout was removed with the dashboard (ruling C-3922-1: a dead key is refused,
    /// not tolerated). A config file that still carries it is refused with a message that names the section and the key and says
    /// it was removed in rc6; the same section without that key still applies `event_loop_probe`.
    /// Mutation: dropping the removed row (or tolerating the key) turns the first block red; refusing the whole section turns the
    /// second red.
    @Test
    void loadFromString_retiredDashboardBroadcastKey_isRefusedAndTheSectionWithoutItStillApplies() {
        var retired = """
            [cluster]
            environment = "docker"
            nodes = 3

            [timeouts.observability]
            dashboard_broadcast = "500ms"
            event_loop_probe = "50ms"
            """;
        var current = """
            [cluster]
            environment = "docker"
            nodes = 3

            [timeouts.observability]
            event_loop_probe = "50ms"
            """;

        ConfigLoader.loadFromString(retired)
            .onSuccess(_ -> Assertions.fail("a removed key must refuse the config"))
            .onFailure(cause -> assertThat(cause.message()).contains("timeouts.observability")
                                                           .contains("dashboard_broadcast")
                                                           .contains("removed in rc6"));
        ConfigLoader.loadFromString(current)
            .onFailure(cause -> Assertions.fail("the section without the removed key must load: " + cause.message()))
            .onSuccess(config -> assertThat(config.timeouts().observability().eventLoopProbe().millis()).isEqualTo(50L));
    }
}
