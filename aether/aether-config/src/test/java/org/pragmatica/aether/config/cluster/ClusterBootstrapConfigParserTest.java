// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.

package org.pragmatica.aether.config.cluster;

import org.apache.logging.log4j.Level;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.pragmatica.lang.Option;
import org.pragmatica.testlogging.LogCapture;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;


class ClusterBootstrapConfigParserTest {

    @Nested
    class FormatVersionGate {

        @Test
        void parse_currentConfigVersion_succeeds() {
            ClusterBootstrapConfigParser.parse(forgeToml("config_version = \"1.0.0\"\n"))
                .onFailure(cause -> Assertions.fail(cause.message()))
                .onSuccess(config -> assertThat(config.cluster()).isNotNull());
        }

        @Test
        void parse_absentConfigVersion_failsNamedReBootstrap() {
            ClusterBootstrapConfigParser.parse(forgeToml(""))
                .onSuccess(config -> Assertions.fail("Expected failure"))
                .onFailure(cause -> assertThat(cause.message()).contains("no config_version")
                                                              .contains("re-bootstrap"));
        }

        @Test
        void parse_olderConfigVersion_failsReBootstrap() {
            ClusterBootstrapConfigParser.parse(forgeToml("config_version = \"0.9.0\"\n"))
                .onSuccess(config -> Assertions.fail("Expected failure"))
                .onFailure(cause -> assertThat(cause.message()).contains("0.9.0")
                                                              .contains("re-bootstrap"));
        }

        @Test
        void parse_newerConfigVersion_failsRestoreFromPreUpgrade() {
            ClusterBootstrapConfigParser.parse(forgeToml("config_version = \"2.0.0\"\n"))
                .onSuccess(config -> Assertions.fail("Expected failure"))
                .onFailure(cause -> assertThat(cause.message()).contains("2.0.0")
                                                              .contains("NEWER")
                                                              .contains("restore"));
        }

        @Test
        void parse_badVersionWithBrokenTemplate_failsWithVersionNotTemplateError() {
            // #480: the config_version gate runs BEFORE template-inheritance resolution, so an
            // old-format config with a broken template surfaces the Q1 re-bootstrap message rather
            // than a "not found" template-resolution error (the cleaner operator diagnostic).
            var toml = """
                config_version = "0.9.0"

                [cluster]
                name = "dev-local"
                version = "1.0.0"

                [source.local]
                type = "forge"
                inherit = "nonexistent"

                [source.local.core]
                count = 3
                """;

            ClusterBootstrapConfigParser.parse(toml)
                .onSuccess(config -> Assertions.fail("Expected failure"))
                .onFailure(cause -> assertThat(cause.message()).contains("re-bootstrap")
                                                              .doesNotContain("not found"));
        }

        private static String forgeToml(String versionLine) {
            return versionLine + """

                [cluster]
                name = "dev-local"
                version = "1.0.0"

                [source.local]
                type = "forge"

                [source.local.core]
                count = 3
                """;
        }
    }

    @Nested
    class HappyPath {

        @Test
        void parse_minimalForge_parsesCorrectly() {
            var toml = """
                config_version = "1.0.0"

                [cluster]
                name = "dev-local"
                version = "1.0.0"

                [source.local]
                type = "forge"

                [source.local.core]
                count = 3
                """;

            ClusterBootstrapConfigParser.parse(toml)
                .onFailure(cause -> Assertions.fail(cause.message()))
                .onSuccess(config -> {
                    assertThat(config.cluster().name().value()).isEqualTo("dev-local");
                    assertThat(config.cluster().version()).isEqualTo("1.0.0");
                    assertThat(config.sources()).containsKey("local");

                    var source = config.sources().get("local");
                    assertThat(source.type()).isEqualTo(SourceType.FORGE);
                    assertThat(source.loadBalancer()).isEqualTo(LoadBalancerMode.ELECTED);
                    assertThat(source.roles()).containsKey(NodeRole.CORE);
                    assertThat(source.roles().get(NodeRole.CORE).count()).isEqualTo(Option.some(3));
                    assertThat(source.roles().get(NodeRole.CORE).runtimeRef()).isEqualTo("ember");
                });
        }

        @Test
        void parse_singleCloud_parsesAllFields() {
            var toml = """
                config_version = "1.0.0"

                [cluster]
                name = "production"
                version = "1.0.0"

                [source.hetzner-eu]
                type = "cloud"
                provider = "hetzner"
                credentials = "${secrets:hetzner-api-key}"
                region = "eu-central"
                zone = "fsn1-dc14"
                load_balancer = "external"
                load_balancer_ips = ["10.0.0.1", "10.0.0.2"]
                load_balancer_endpoint = "lb.example.com"

                [source.hetzner-eu.core]
                count = 5
                instance_type = "cx41"
                image = "snapshot-174523891"
                runtime = "prod-container"

                [source.hetzner-eu.worker]
                count = 3
                instance_type = "cx31"
                runtime = "prod-container"

                [runtime.prod-container]
                type = "container"
                image = "ghcr.io/pragmaticalabs/aether-node:1.0.0"
                jvm_args = "-Xmx2g"
                """;

            ClusterBootstrapConfigParser.parse(toml)
                .onFailure(cause -> Assertions.fail(cause.message()))
                .onSuccess(config -> {
                    assertThat(config.cluster().name().value()).isEqualTo("production");

                    var source = config.sources().get("hetzner-eu");
                    assertThat(source.type()).isEqualTo(SourceType.CLOUD);
                    assertThat(source.provider()).isEqualTo(Option.some(CloudProviderName.HETZNER));
                    assertThat(source.credentials()).isEqualTo(Option.some("${secrets:hetzner-api-key}"));
                    assertThat(source.region()).isEqualTo(Option.some("eu-central"));
                    assertThat(source.zone()).isEqualTo(Option.some("fsn1-dc14"));
                    assertThat(source.loadBalancer()).isEqualTo(LoadBalancerMode.EXTERNAL);
                    assertThat(source.loadBalancerIps()).containsExactly("10.0.0.1", "10.0.0.2");
                    assertThat(source.loadBalancerEndpoint()).isEqualTo(Option.some("lb.example.com"));
                    assertThat(source.roles()).containsKey(NodeRole.CORE);
                    assertThat(source.roles()).containsKey(NodeRole.WORKER);
                    assertThat(source.roles().get(NodeRole.CORE).instanceType()).isEqualTo(Option.some("cx41"));
                    assertThat(source.roles().get(NodeRole.CORE).image()).isEqualTo(Option.some("snapshot-174523891"));
                    assertThat(source.roles().get(NodeRole.WORKER).image()).isEqualTo(Option.empty());
                    assertThat(source.roles().get(NodeRole.CORE).runtimeRef()).isEqualTo("prod-container");
                    assertThat(source.roles().get(NodeRole.WORKER).count()).isEqualTo(Option.some(3));

                    var runtime = config.runtimes().get("prod-container");
                    assertThat(runtime.type()).isEqualTo(RuntimeType.CONTAINER);
                    assertThat(runtime.image()).isEqualTo(Option.some("ghcr.io/pragmaticalabs/aether-node:1.0.0"));
                    assertThat(runtime.jvmArgs()).isEqualTo(Option.some("-Xmx2g"));
                });
        }

        @Test
        void parse_sshSource_parsesHostsAndSshConfig() {
            var toml = """
                config_version = "1.0.0"

                [cluster]
                name = "staging"
                version = "1.0.0"

                [source.bare-metal]
                type = "ssh"
                user = "deploy"
                key = "~/.ssh/id_ed25519"
                ssh_port = 2222

                [source.bare-metal.core]
                hosts = ["10.0.1.1", "10.0.1.2", "10.0.1.3"]
                runtime = "jvm-runtime"

                [runtime.jvm-runtime]
                type = "jvm"
                jvm_args = "-Xmx4g"
                """;

            ClusterBootstrapConfigParser.parse(toml)
                .onFailure(cause -> Assertions.fail(cause.message()))
                .onSuccess(config -> {
                    var source = config.sources().get("bare-metal");
                    assertThat(source.type()).isEqualTo(SourceType.SSH);
                    assertThat(source.user()).isEqualTo(Option.some("deploy"));
                    assertThat(source.key()).isEqualTo(Option.some("~/.ssh/id_ed25519"));
                    assertThat(source.sshPort()).isEqualTo(Option.some(2222));
                    assertThat(source.loadBalancer()).isEqualTo(LoadBalancerMode.NONE);

                    var coreRole = source.roles().get(NodeRole.CORE);
                    assertThat(coreRole.hosts().or(List.of())).containsExactly("10.0.1.1", "10.0.1.2", "10.0.1.3");
                    assertThat(coreRole.runtimeRef()).isEqualTo("jvm-runtime");
                });
        }

        @Test
        void parse_infrastructureSshAuthorizedKeys_parsesContents() {
            var toml = """
                config_version = "1.0.0"

                [cluster]
                name = "staging"
                version = "1.0.0"

                [source.eu-1]
                type = "cloud"
                provider = "hetzner"

                [source.eu-1.core]
                count = 3

                [infrastructure.ssh]
                public_key_file = "~/.ssh/id_ed25519.pub"
                authorized_keys = ["ssh-ed25519 AAAAC3Nz operator@host", "ssh-rsa AAAAB3Nz ci@runner"]
                """;

            ClusterBootstrapConfigParser.parse(toml)
                .onFailure(cause -> Assertions.fail(cause.message()))
                .onSuccess(config -> {
                    var ssh = config.infrastructure().ssh();
                    assertThat(ssh.isPresent()).isTrue();
                    assertThat(ssh.or(SshDeploymentConfig.empty()).publicKeyFiles())
                        .containsExactly("~/.ssh/id_ed25519.pub");
                    assertThat(ssh.or(SshDeploymentConfig.empty()).authorizedKeys())
                        .containsExactly("ssh-ed25519 AAAAC3Nz operator@host", "ssh-rsa AAAAB3Nz ci@runner");
                });
        }

        @Test
        void parse_infrastructureSshWithoutAuthorizedKeys_yieldsEmptyAuthorizedKeys() {
            var toml = """
                config_version = "1.0.0"

                [cluster]
                name = "staging"
                version = "1.0.0"

                [source.eu-1]
                type = "cloud"
                provider = "hetzner"

                [source.eu-1.core]
                count = 3

                [infrastructure.ssh]
                public_key_file = "~/.ssh/id_ed25519.pub"
                """;

            ClusterBootstrapConfigParser.parse(toml)
                .onFailure(cause -> Assertions.fail(cause.message()))
                .onSuccess(config -> {
                    var ssh = config.infrastructure().ssh();
                    assertThat(ssh.isPresent()).isTrue();
                    assertThat(ssh.or(SshDeploymentConfig.empty()).authorizedKeys()).isEmpty();
                });
        }

        @Test
        void parse_dockerSource_parsesCorrectly() {
            var toml = """
                config_version = "1.0.0"

                [cluster]
                name = "test-local"
                version = "1.0.0"

                [source.docker-local]
                type = "docker"

                [source.docker-local.core]
                count = 3
                """;

            ClusterBootstrapConfigParser.parse(toml)
                .onFailure(cause -> Assertions.fail(cause.message()))
                .onSuccess(config -> {
                    var source = config.sources().get("docker-local");
                    assertThat(source.type()).isEqualTo(SourceType.DOCKER);
                    assertThat(source.loadBalancer()).isEqualTo(LoadBalancerMode.NONE);
                    assertThat(source.roles().get(NodeRole.CORE).runtimeRef()).isEqualTo("docker");
                });
        }

        @Test
        void parse_multipleRuntimes_parsesAll() {
            var toml = """
                config_version = "1.0.0"

                [cluster]
                name = "multi-rt"
                version = "1.0.0"

                [source.local]
                type = "forge"

                [source.local.core]
                count = 3

                [runtime.ember]
                type = "ember"

                [runtime.container-prod]
                type = "container"
                image = "ghcr.io/pragmaticalabs/aether-node:1.0.0"

                [runtime.jvm-dev]
                type = "jvm"
                jvm_args = "-Xmx1g -ea"
                """;

            ClusterBootstrapConfigParser.parse(toml)
                .onFailure(cause -> Assertions.fail(cause.message()))
                .onSuccess(config -> {
                    assertThat(config.runtimes()).hasSize(3);
                    assertThat(config.runtimes()).containsKey("ember");
                    assertThat(config.runtimes()).containsKey("container-prod");
                    assertThat(config.runtimes()).containsKey("jvm-dev");
                    assertThat(config.runtimes().get("ember").type()).isEqualTo(RuntimeType.EMBER);
                    assertThat(config.runtimes().get("container-prod").type()).isEqualTo(RuntimeType.CONTAINER);
                    assertThat(config.runtimes().get("jvm-dev").jvmArgs()).isEqualTo(Option.some("-Xmx1g -ea"));
                });
        }

        /// #4548: the section vanished, so with an implicit runtime name its image and jar settings were ignored.
        @Test
        void parseSubmitted_runtimeTypeMisspelt_refusesNamingSectionAndKey() {
            ClusterBootstrapConfigParser.parseSubmitted(forgeWithRuntime("default", "type = \"dokcer\"\nimage = \"registry/node:1\""))
                .onSuccess(config -> Assertions.fail("accepted with runtimes " + config.runtimes().keySet()))
                .onFailure(cause -> assertThat(cause.message()).contains("runtime.default.type")
                                                               .contains("Invalid runtime type")
                                                               .contains("dokcer"))
                .onFailure(cause -> assertThat(cause.clientMessage()).contains("runtime.default.type")
                                                                     .doesNotContain("dokcer"));
        }

        @Test
        void parseSubmitted_runtimeTypeMissing_refusesNamingSectionAndKey() {
            ClusterBootstrapConfigParser.parseSubmitted(forgeWithRuntime("default", "image = \"registry/node:1\""))
                .onSuccess(config -> Assertions.fail("accepted with runtimes " + config.runtimes().keySet()))
                .onFailure(cause -> assertThat(cause.message()).contains("Missing required field: runtime.default.type"));
        }

        /// A cluster may have committed such a text before it was refused, so reading it back must not fail. The server reads it on
        /// every pass: one line, not one per read. The section names are used by this test only, because the line is written once per JVM.
        @Test
        void parseStored_runtimeTypeMisspelt_leavesSectionOutAndWarnsOnce() {
            var stored = forgeWithRuntime("stored-misspelt", "type = \"dokcer\"\nimage = \"registry/node:1\"");

            try (var capture = LogCapture.capture(ClusterBootstrapConfigParser.class, Level.WARN, false)) {
                assertRuntimeLeftOut(stored);
                assertRuntimeLeftOut(stored);

                assertThat(capture.messages(Level.WARN)).singleElement()
                                                        .asString()
                                                        .contains("runtime.stored-misspelt")
                                                        .doesNotContain("dokcer")
                                                        .doesNotContain("registry/node:1");
            }
        }

        @Test
        void parseStored_runtimeTypeMissing_leavesSectionOutAndWarns() {
            try (var capture = LogCapture.capture(ClusterBootstrapConfigParser.class, Level.WARN, false)) {
                assertRuntimeLeftOut(forgeWithRuntime("stored-untyped", "image = \"registry/node:1\""));

                assertThat(capture.messages(Level.WARN)).singleElement()
                                                        .asString()
                                                        .contains("runtime.stored-untyped")
                                                        .doesNotContain("registry/node:1");
            }
        }

        private static void assertRuntimeLeftOut(String stored) {
            ClusterBootstrapConfigParser.parseStored(stored)
                                        .onFailure(cause -> Assertions.fail(cause.message()))
                                        .onSuccess(config -> assertThat(config.runtimes()).isEmpty());
        }

        private static String forgeWithRuntime(String name, String runtimeLines) {
            return """
                config_version = "1.0.0"

                [cluster]
                name = "rt"
                version = "1.0.0"

                [source.local]
                type = "forge"

                [source.local.core]
                count = 3

                [runtime.%s]
                %s
                """.formatted(name, runtimeLines);
        }

        @Test
        void parse_databaseDotNotation_parsesCorrectly() {
            var toml = """
                config_version = "1.0.0"

                [cluster]
                name = "db-test"
                version = "1.0.0"

                [source.cloud-eu]
                type = "cloud"
                provider = "hetzner"
                databases.default = "postgres://db1.example.com:5432/aether"
                databases.analytics = "postgres://db2.example.com:5432/analytics"

                [source.cloud-eu.core]
                count = 3
                instance_type = "cx41"
                """;

            ClusterBootstrapConfigParser.parse(toml)
                .onFailure(cause -> Assertions.fail(cause.message()))
                .onSuccess(config -> {
                    var source = config.sources().get("cloud-eu");
                    assertThat(source.databases()).hasSize(2);
                    assertThat(source.databases().get("default")).isEqualTo("postgres://db1.example.com:5432/aether");
                    assertThat(source.databases().get("analytics")).isEqualTo("postgres://db2.example.com:5432/analytics");
                });
        }

        @Test
        void parse_firewallRules_parsesInlineTables() {
            var toml = """
                config_version = "1.0.0"

                [cluster]
                name = "fw-test"
                version = "1.0.0"

                [source.prod]
                type = "cloud"
                provider = "hetzner"

                [source.prod.core]
                count = 3
                instance_type = "cx41"

                [source.prod.firewall]
                allow_ingress = [
                    { port = 8070, protocol = "tcp", source_cidr = "0.0.0.0/0", description = "app HTTP" },
                    { port = 8090, protocol = "tcp", source_cidr = "10.0.0.0/8" },
                ]
                """;

            ClusterBootstrapConfigParser.parse(toml)
                .onFailure(cause -> Assertions.fail(cause.message()))
                .onSuccess(config -> {
                    var rules = config.sources().get("prod").firewallRules();
                    assertThat(rules).hasSize(2);
                    assertThat(rules.get(0).port()).isEqualTo(8070);
                    assertThat(rules.get(0).protocol()).isEqualTo("tcp");
                    assertThat(rules.get(0).sourceCidr()).isEqualTo("0.0.0.0/0");
                    assertThat(rules.get(0).description()).isEqualTo(Option.some("app HTTP"));
                    assertThat(rules.get(1).port()).isEqualTo(8090);
                    assertThat(rules.get(1).sourceCidr()).isEqualTo("10.0.0.0/8");
                    assertThat(rules.get(1).description()).isEqualTo(Option.none());
                });
        }

        @Test
        void parse_operationsDefaults_appliedCorrectly() {
            var toml = """
                config_version = "1.0.0"

                [cluster]
                name = "defaults-test"
                version = "1.0.0"

                [source.local]
                type = "forge"

                [source.local.core]
                count = 3
                """;

            ClusterBootstrapConfigParser.parse(toml)
                .onFailure(cause -> Assertions.fail(cause.message()))
                .onSuccess(config -> {
                    var ops = config.operations();
                    assertThat(ops.autoHeal().enabled()).isTrue();
                    assertThat(ops.tls().autoGenerate()).isTrue();
                    assertThat(ops.timeouts().healthCheck()).isEqualTo("300s");
                    assertThat(ops.timeouts().quorumFormation()).isEqualTo("600s");
                    assertThat(ops.ports().cluster()).isEqualTo(8090);
                    assertThat(ops.ports().management()).isEqualTo(8080);
                    assertThat(ops.ports().appHttp()).isEqualTo(8070);
                    assertThat(ops.ports().swim()).isEqualTo(8190);
                });
        }
    }

    /// #693: `[infrastructure.networking] type`, `[operations.tls] cert_ttl` and `[operations.timeouts] drain`
    /// were parsed into record components nothing read, and are gone. A file that still carries them keeps
    /// loading (they change nothing, as before) and its live neighbours keep their values.
    @Nested
    class RemovedDeadKeys {

        @Test
        void parse_removedDeadKeys_loadsAndKeepsLiveNeighbours() {
            var toml = """
                config_version = "1.0.0"

                [cluster]
                name = "legacy-keys"
                version = "1.0.0"

                [source.local]
                type = "forge"

                [source.local.core]
                count = 3

                [infrastructure.networking]
                type = "manual"

                [operations.tls]
                auto_generate = false
                cert_ttl = "24h"

                [operations.timeouts]
                health_check = "42s"
                drain = "7s"
                """;

            ClusterBootstrapConfigParser.parse(toml)
                .onFailure(cause -> Assertions.fail(cause.message()))
                .onSuccess(config -> {
                    assertThat(config.operations().tls().autoGenerate()).isFalse();
                    assertThat(config.operations().timeouts().healthCheck()).isEqualTo("42s");
                    assertThat(config.operations().timeouts().quorumFormation()).isEqualTo("600s");
                });
        }
    }

    /// #675: `[operations.auto_heal]` tunables beyond `enabled` were parsed into `AutoHealSpec` and
    /// never reached a node — the runtime builds its `AutoHealConfig` from defaults plus
    /// `[cluster] max_nodes`. A key that changes nothing is refused loudly (PF-26), like PF-25.
    @Nested
    class AutoHealTunablesRefused {
        private static final String[] REMOVED_KEYS = {"retry_interval = \"60s\"",
                                                      "startup_cooldown = \"15s\"",
                                                      "stale_observation_ttl = \"30s\"",
                                                      "quic_miss_promotion_threshold = 10",
                                                      "provisioning_timeout = \"60s\"",
                                                      "provision_stability_window = \"30s\"",
                                                      "decommissioned_retention = \"24h\"",
                                                      "swim_hints_ttl = \"15s\""};

        @Test
        void parse_autoHealTunable_isRefused_namingTheKey() {
            for (var assignment : REMOVED_KEYS) {
                var key = assignment.substring(0, assignment.indexOf(' '));
                var toml = """
                    config_version = "1.0.0"

                    [cluster]
                    name = "tunables"
                    version = "1.0.0"

                    [source.local]
                    type = "forge"

                    [source.local.core]
                    count = 3

                    [operations.auto_heal]
                    enabled = true
                    """ + assignment + "\n";

                ClusterBootstrapConfigParser.parse(toml)
                    .onSuccess(_ -> Assertions.fail("a tunable nothing reads must be refused: " + key))
                    .onFailure(cause -> assertThat(cause.message()).as(key)
                                                                   .contains("PF-26")
                                                                   .contains(key)
                                                                   .contains("#675"));
            }
        }

        /// Round 2: a file with N stale keys is reported in ONE bootstrap attempt, and each key that named
        /// a timing the runtime reads is pointed at the node-config key that sets it now.
        @Test
        void parse_autoHealTunables_areAllNamed_withTheirNodeKeys() {
            var toml = """
                config_version = "1.0.0"

                [cluster]
                name = "tunables"
                version = "1.0.0"

                [source.local]
                type = "forge"

                [source.local.core]
                count = 3

                [operations.auto_heal]
                enabled = true
                swim_hints_ttl = "15s"
                provisioning_timeout = "60s"
                retry_interval = "60s"
                """;

            ClusterBootstrapConfigParser.parse(toml)
                .onSuccess(_ -> Assertions.fail("stale tunables must be refused"))
                .onFailure(cause -> assertThat(cause.message())
                    .contains("PF-26")
                    .contains("swim_hints_ttl", "provisioning_timeout", "retry_interval")
                    .contains("never took effect")
                    .contains("provisioning_timeout -> [timeouts.scaling] auto_heal_provisioning_timeout")
                    .contains("swim_hints_ttl -> [timeouts.scaling] auto_heal_swim_hints_ttl")
                    .contains("node_config.timeouts.scaling")
                    .doesNotContain("retry_interval ->"));
        }

        @Test
        void parse_autoHealEnabledOnly_stillParses() {
            var toml = """
                config_version = "1.0.0"

                [cluster]
                name = "enabled-only"
                version = "1.0.0"

                [source.local]
                type = "forge"

                [source.local.core]
                count = 3

                [operations.auto_heal]
                enabled = true
                """;

            ClusterBootstrapConfigParser.parse(toml)
                .onFailure(cause -> Assertions.fail(cause.message()))
                .onSuccess(config -> assertThat(config.operations().autoHeal().enabled()).isTrue());
        }
    }

    @Nested
    class RuntimeDefaults {

        @Test
        void parse_forgeDefaultsEmber_runtimeNotSpecified() {
            var toml = """
                config_version = "1.0.0"

                [cluster]
                name = "forge-rt"
                version = "1.0.0"

                [source.local]
                type = "forge"

                [source.local.core]
                count = 3
                """;

            ClusterBootstrapConfigParser.parse(toml)
                .onFailure(cause -> Assertions.fail(cause.message()))
                .onSuccess(config -> {
                    var coreRole = config.sources().get("local").roles().get(NodeRole.CORE);
                    assertThat(coreRole.runtimeRef()).isEqualTo("ember");
                });
        }

        @Test
        void parse_dockerDefaultsDocker_runtimeNotSpecified() {
            var toml = """
                config_version = "1.0.0"

                [cluster]
                name = "docker-rt"
                version = "1.0.0"

                [source.local]
                type = "docker"

                [source.local.core]
                count = 3
                """;

            ClusterBootstrapConfigParser.parse(toml)
                .onFailure(cause -> Assertions.fail(cause.message()))
                .onSuccess(config -> {
                    var coreRole = config.sources().get("local").roles().get(NodeRole.CORE);
                    assertThat(coreRole.runtimeRef()).isEqualTo("docker");
                });
        }
    }

    @Nested
    class ErrorCases {

        @Test
        void parse_missingConfigVersion_returnsError() {
            var toml = """
                [cluster]
                name = "test"
                version = "1.0.0"
                """;

            ClusterBootstrapConfigParser.parse(toml)
                .onSuccess(_ -> Assertions.fail("Expected failure for missing config_version"));
        }

        @Test
        void parse_wrongConfigVersion_returnsError() {
            var toml = """
                config_version = "2.0.0"

                [cluster]
                name = "test"
                version = "1.0.0"
                """;

            ClusterBootstrapConfigParser.parse(toml)
                .onSuccess(_ -> Assertions.fail("Expected failure for wrong config_version"))
                .onFailure(cause -> assertThat(cause.message()).contains("NEWER").contains("restore"));
        }

        @Test
        void parse_missingClusterName_returnsError() {
            var toml = """
                config_version = "1.0.0"

                [cluster]
                version = "1.0.0"
                """;

            ClusterBootstrapConfigParser.parse(toml)
                .onSuccess(_ -> Assertions.fail("Expected failure for missing cluster.name"))
                .onFailure(cause -> assertThat(cause.message()).contains("cluster.name"));
        }
    }

    /// S7 — a source's `provider` is optional (forge / ssh / docker have none) but a present-but-invalid
    /// value must fail loudly, not silently resolve to `Option.empty()`. Absent → ok/empty; valid →
    /// resolved; invalid → parse failure naming the bad value and the valid provider names.
    @Nested
    class ProviderValidation {
        private static final String CLOUD_WITH_PROVIDER = """
            config_version = "1.0.0"

            [cluster]
            name = "production"
            version = "1.0.0"

            [source.hetzner-eu]
            type = "cloud"
            provider = "%s"
            credentials = "${secrets:hetzner-api-key}"
            region = "eu-central"

            [source.hetzner-eu.core]
            count = 3
            instance_type = "cx41"
            runtime = "prod-container"

            [runtime.prod-container]
            type = "container"
            image = "ghcr.io/pragmaticalabs/aether-node:1.0.0"
            """;

        @Test
        void parse_validProvider_resolvesProvider() {
            ClusterBootstrapConfigParser.parse(CLOUD_WITH_PROVIDER.formatted("hetzner"))
                .onFailure(cause -> Assertions.fail(cause.message()))
                .onSuccess(config -> assertThat(config.sources().get("hetzner-eu").provider())
                    .isEqualTo(Option.some(CloudProviderName.HETZNER)));
        }

        @Test
        void parse_invalidProvider_failsNamingBadValueAndValidNames() {
            ClusterBootstrapConfigParser.parse(CLOUD_WITH_PROVIDER.formatted("hetnzer"))
                .onSuccess(config -> Assertions.fail("Expected a parse failure for a typo'd provider, not a silent drop"))
                .onFailure(cause -> assertThat(cause.message())
                    .contains("hetnzer")
                    .contains("hetzner")
                    .contains("aws"));
        }

        @Test
        void parse_absentProvider_succeedsWithEmptyProvider() {
            var toml = """
                config_version = "1.0.0"

                [cluster]
                name = "dev-local"
                version = "1.0.0"

                [source.local]
                type = "forge"

                [source.local.core]
                count = 3
                """;

            ClusterBootstrapConfigParser.parse(toml)
                .onFailure(cause -> Assertions.fail(cause.message()))
                .onSuccess(config -> assertThat(config.sources().get("local").provider())
                    .isEqualTo(Option.empty()));
        }
    }

    /// #1049 — `replacement_ceiling` bounds how long an auto-heal replacement may stay in-flight while
    /// its provider still reports it booting. Absent → the ten-minute default; a present value that is
    /// not a positive duration fails loudly rather than silently falling back.
    @Nested
    class ReplacementCeiling {
        private static final String CLOUD_WITH_CEILING = """
            config_version = "1.0.0"

            [cluster]
            name = "production"
            version = "1.0.0"

            [source.hetzner-eu]
            type = "cloud"
            provider = "hetzner"
            region = "eu-central"
            %s

            [source.hetzner-eu.core]
            count = 3
            instance_type = "cx41"
            runtime = "prod-container"

            [runtime.prod-container]
            type = "container"
            image = "ghcr.io/pragmaticalabs/aether-node:1.0.0"
            """;

        @Test
        void parse_replacementCeiling_parsesDuration() {
            ClusterBootstrapConfigParser.parse(CLOUD_WITH_CEILING.formatted("replacement_ceiling = \"7m\""))
                .onFailure(cause -> Assertions.fail(cause.message()))
                .onSuccess(config -> assertThat(config.sources().get("hetzner-eu").effectiveReplacementCeiling().millis())
                    .isEqualTo(7 * 60 * 1000L));
        }

        @Test
        void parse_absentReplacementCeiling_usesTenMinuteDefault() {
            ClusterBootstrapConfigParser.parse(CLOUD_WITH_CEILING.formatted(""))
                .onFailure(cause -> Assertions.fail(cause.message()))
                .onSuccess(config -> assertThat(config.sources().get("hetzner-eu").effectiveReplacementCeiling().millis())
                    .isEqualTo(10 * 60 * 1000L));
        }

        @Test
        void parse_invalidReplacementCeiling_failsNamingBadValue() {
            ClusterBootstrapConfigParser.parse(CLOUD_WITH_CEILING.formatted("replacement_ceiling = \"ten minutes\""))
                .onSuccess(config -> Assertions.fail("Expected a parse failure, not a silent fallback to the default"))
                .onFailure(cause -> assertThat(cause.message())
                    .contains("replacement_ceiling")
                    .contains("ten minutes"));
        }

        @Test
        void parse_zeroReplacementCeiling_failsAsNonPositive() {
            ClusterBootstrapConfigParser.parse(CLOUD_WITH_CEILING.formatted("replacement_ceiling = \"0s\""))
                .onSuccess(config -> Assertions.fail("A zero ceiling would re-dispatch every replacement at once"))
                .onFailure(cause -> assertThat(cause.message())
                    .contains("replacement_ceiling")
                    .contains("positive"));
        }

        /// #1049 round 3 (S4) — a ceiling that cannot exceed the 3m first-listing floor plus the 2m join
        /// allowance is refused at load, not clamped: `30s` is below the measured 50–63s mint-to-join, and the
        /// leader evicts past the ceiling whatever the provider reports. Five minutes exactly cannot exceed it.
        @Test
        void parse_replacementCeilingNotAboveFloorPlusJoinAllowance_failsNamingTheMinimum() {
            List.of("30s", "4m", "5m")
                .forEach(value -> ClusterBootstrapConfigParser.parse(CLOUD_WITH_CEILING.formatted("replacement_ceiling = \"" + value + "\""))
                                                              .onSuccess(config -> Assertions.fail("Expected " + value + " to be refused, not accepted"))
                                                              .onFailure(cause -> assertThat(cause.message())
                                                                  .contains("replacement_ceiling")
                                                                  .contains("must exceed 5m")
                                                                  .contains(value)));
        }
    }

    /// `[cluster.core] max_unavailable` is refused in a submitted document and tolerated in a stored one.
    @Nested
    class RemovedMaxUnavailableKey {
        private static final String WITH_KEY = """
            config_version = "1.0.0"

            [cluster]
            name = "prod"
            version = "1.0.0"

            [cluster.core]
            max_unavailable = 1

            [source.forge]
            type = "forge"

            [source.forge.core]
            count = 3
            """;

        @Test
        void parseSubmitted_withTheKey_refusesNamingTheLine() {
            ClusterBootstrapConfigParser.parseSubmitted(WITH_KEY)
                                        .onSuccess(_ -> Assertions.fail("Expected refusal"))
                                        .onFailure(cause -> assertThat(cause.message()).contains("PF-26",
                                                                                                 "[cluster.core] max_unavailable",
                                                                                                 "Delete the max_unavailable line"));
        }

        @Test
        void parse_storedDocumentWithTheKey_succeeds() {
            ClusterBootstrapConfigParser.parse(WITH_KEY).onFailure(cause -> Assertions.fail(cause.message()));
        }

        @Test
        void parseSubmitted_withoutTheKey_succeeds() {
            ClusterBootstrapConfigParser.parseSubmitted(WITH_KEY.replace("max_unavailable = 1\n", "")).onFailure(cause -> Assertions.fail(cause.message()));
        }
    }
}
