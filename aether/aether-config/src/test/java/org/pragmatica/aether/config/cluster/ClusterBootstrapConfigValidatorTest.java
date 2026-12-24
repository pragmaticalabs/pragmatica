// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.

package org.pragmatica.aether.config.cluster;

import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.pragmatica.config.toml.TomlDocument;
import org.pragmatica.lang.Option;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.pragmatica.aether.config.cluster.ClusterBootstrapConfig.clusterBootstrapConfig;
import static org.pragmatica.aether.config.cluster.ClusterBootstrapConfigValidator.validate;
import static org.pragmatica.aether.config.cluster.ClusterBootstrapConfigValidator.warnings;
import static org.pragmatica.aether.config.cluster.ClusterIdentity.clusterIdentity;
import static org.pragmatica.aether.config.cluster.CoreTopology.coreTopology;
import static org.pragmatica.aether.config.cluster.CoreTopology.defaultCoreTopology;
import static org.pragmatica.aether.config.cluster.FirewallRule.firewallRule;
import static org.pragmatica.aether.config.cluster.InfrastructureConfig.infrastructureConfig;
import static org.pragmatica.aether.config.cluster.OperationsConfig.defaultOperationsConfig;
import static org.pragmatica.aether.config.cluster.OperationsConfig.operationsConfig;
import static org.pragmatica.aether.config.cluster.PortMapping.portMapping;
import static org.pragmatica.aether.config.cluster.RoleSubTable.roleSubTable;
import static org.pragmatica.aether.config.cluster.RuntimeProfile.runtimeProfile;
import static org.pragmatica.aether.config.cluster.SourceProfile.sourceProfile;
import static org.pragmatica.aether.environment.SourceName.sourceNameOrDefault;
import static org.pragmatica.lang.Option.none;
import static org.pragmatica.lang.Option.some;
import static org.pragmatica.lang.io.TimeSpan.timeSpan;


class ClusterBootstrapConfigValidatorTest {

    private static ClusterBootstrapConfig validForgeConfig() {
        var coreRole = roleSubTable(some(3), none(), none(), "ember");
        var source = sourceProfile(sourceNameOrDefault("local"), SourceType.FORGE, none(), none(), none(), none(),
                                   none(), none(), none(), LoadBalancerMode.ELECTED, List.of(),
                                   none(), Map.of(), Map.of(NodeRole.CORE, coreRole), List.of());

        return clusterBootstrapConfig(clusterIdentity("dev-local", "1.0.0").unwrap(),
                                      defaultCoreTopology(), Map.of("local", source), Map.of(),
                                      infrastructureConfig(), defaultOperationsConfig(), java.util.Map.of());
    }

    private static ClusterBootstrapConfig validCloudConfig() {
        var runtime = runtimeProfile(RuntimeType.CONTAINER, some("aether:latest"), none());
        var coreRole = roleSubTable(some(3), none(), some("cx41"), "prod");
        var workerRole = roleSubTable(some(2), none(), some("cx31"), "prod");
        var source = sourceProfile(sourceNameOrDefault("hetzner-eu"), SourceType.CLOUD, some(CloudProviderName.HETZNER),
                                   some("key"), some("eu-central"), none(), none(), none(), none(),
                                   LoadBalancerMode.EXTERNAL, List.of("10.0.0.1"), none(), Map.of(),
                                   Map.of(NodeRole.CORE, coreRole, NodeRole.WORKER, workerRole), List.of());

        return clusterBootstrapConfig(clusterIdentity("production", "1.0.0").unwrap(),
                                      defaultCoreTopology(), Map.of("hetzner-eu", source),
                                      Map.of("prod", runtime),
                                      infrastructureConfig(), defaultOperationsConfig(), java.util.Map.of());
    }

    /// #2059: an aws source carries its credential keys under `node_config.cloud.credentials` — the scalar
    /// `credentials` cannot be several keys. Other providers in these fixtures are expected to fail on other rules.
    private static Option<TomlDocument> awsCredentials(CloudProviderName provider) {
        return provider == CloudProviderName.AWS
               ? some(new TomlDocument(Map.of("cloud.credentials", Map.of("access_key_id", "a", "secret_access_key", "s")), Map.of()))
               : none();
    }

    private static ClusterBootstrapConfig cloudConfigWithFirewall(CloudProviderName provider) {
        var runtime = runtimeProfile(RuntimeType.CONTAINER, some("aether:latest"), none());
        var coreRole = roleSubTable(some(3), none(), some("cx41"), "prod");
        var rules = List.of(firewallRule(8070, "tcp", "0.0.0.0/0", none()));
        var source = sourceProfile(sourceNameOrDefault("cloud-src"), SourceType.CLOUD, some(provider),
                                   some("key"), some("eu-central"), none(), none(), none(), none(),
                                   LoadBalancerMode.EXTERNAL, List.of("10.0.0.1"), none(), Map.of(),
                                   Map.of(NodeRole.CORE, coreRole), rules, awsCredentials(provider));

        return clusterBootstrapConfig(clusterIdentity("production", "1.0.0").unwrap(),
                                      defaultCoreTopology(), Map.of("cloud-src", source),
                                      Map.of("prod", runtime),
                                      infrastructureConfig(), defaultOperationsConfig(), java.util.Map.of());
    }

    private static ClusterBootstrapConfig cloudConfigWithManagement(String securityMode, String cidr) {
        return cloudConfigWithManagementOverlay(Map.of("app-http", Map.<String, Object>of("security_mode", securityMode)), cidr);
    }

    /// An overlay with an explicit `[app-http]` mode and/or `[management]` table (#962). Either mode may be absent.
    private static ClusterBootstrapConfig cloudConfigWithModes(Option<String> appMode, Option<String> managementMode, String cidr) {
        var overlay = new java.util.HashMap<String, Map<String, Object>>();

        appMode.onPresent(mode -> overlay.put("app-http", Map.<String, Object>of("security_mode", mode)));
        managementMode.onPresent(mode -> overlay.put("management", Map.<String, Object>of("security_mode", mode)));
        return cloudConfigWithManagementOverlay(overlay, cidr);
    }

    private static ClusterBootstrapConfig cloudConfigWithManagementOverlay(Map<String, Map<String, Object>> tables, String cidr) {
        var runtime = runtimeProfile(RuntimeType.CONTAINER, some("aether:latest"), none());
        var coreRole = roleSubTable(some(3), none(), some("cx41"), "prod");
        var rules = List.of(firewallRule(22, "tcp", "10.0.0.0/8", none()),
                            firewallRule(8080, "tcp", cidr, none()));
        var overlay = new TomlDocument(tables);
        var source = sourceProfile(sourceNameOrDefault("cloud-src"), SourceType.CLOUD, some(CloudProviderName.HETZNER),
                                   some("key"), some("eu-central"), none(), none(), none(), none(),
                                   LoadBalancerMode.EXTERNAL, List.of("10.0.0.1"), none(), Map.of(),
                                   Map.of(NodeRole.CORE, coreRole), rules, some(overlay));

        return clusterBootstrapConfig(clusterIdentity("production", "1.0.0").unwrap(),
                                      defaultCoreTopology(), Map.of("cloud-src", source),
                                      Map.of("prod", runtime),
                                      infrastructureConfig(), defaultOperationsConfig(), java.util.Map.of());
    }

    private static ClusterBootstrapConfig cloudConfigWithOverlay(Map<String, Object> appHttp) {
        return cloudConfigWithOverlaySections(Map.of("app-http", appHttp));
    }

    private static ClusterBootstrapConfig cloudConfigWithOverlaySections(Map<String, Map<String, Object>> sections) {
        var runtime = runtimeProfile(RuntimeType.CONTAINER, some("aether:latest"), none());
        var coreRole = roleSubTable(some(3), none(), some("cx41"), "prod");
        var overlay = new TomlDocument(sections);
        var source = sourceProfile(sourceNameOrDefault("cloud-src"), SourceType.CLOUD, some(CloudProviderName.HETZNER),
                                   some("key"), some("eu-central"), none(), none(), none(), none(),
                                   LoadBalancerMode.EXTERNAL, List.of("10.0.0.1"), none(), Map.of(),
                                   Map.of(NodeRole.CORE, coreRole), List.of(), some(overlay));

        return clusterBootstrapConfig(clusterIdentity("production", "1.0.0").unwrap(),
                                      defaultCoreTopology(), Map.of("cloud-src", source),
                                      Map.of("prod", runtime),
                                      infrastructureConfig(), defaultOperationsConfig(), java.util.Map.of());
    }

    private static ClusterBootstrapConfig cloudConfigWithPublicManagement(String securityMode) {
        return cloudConfigWithManagement(securityMode, "0.0.0.0/0");
    }

    private static ClusterBootstrapConfig cloudConfigWithScopedManagement(String securityMode) {
        return cloudConfigWithManagement(securityMode, "203.0.113.0/24");
    }

    private static ClusterBootstrapConfig cloudConfigWithSpot(CloudProviderName provider) {
        var runtime = runtimeProfile(RuntimeType.CONTAINER, some("aether:latest"), none());
        var coreRole = roleSubTable(some(3), none(), some("cx41"), "prod");
        var spotRole = roleSubTable(some(2), none(), some("cx31"), "prod");
        var source = sourceProfile(sourceNameOrDefault("cloud-src"), SourceType.CLOUD, some(provider),
                                   some("key"), some("eu-central"), none(), none(), none(), none(),
                                   LoadBalancerMode.EXTERNAL, List.of("10.0.0.1"), none(), Map.of(),
                                   Map.of(NodeRole.CORE, coreRole, NodeRole.SPOT, spotRole), List.of(), awsCredentials(provider));

        return clusterBootstrapConfig(clusterIdentity("production", "1.0.0").unwrap(),
                                      defaultCoreTopology(), Map.of("cloud-src", source),
                                      Map.of("prod", runtime),
                                      infrastructureConfig(), defaultOperationsConfig(), java.util.Map.of());
    }

    private static ClusterBootstrapConfig cloudConfigNamed(CloudProviderName provider, String cluster) {
        return cloudConfigNamed(provider, cluster, "cloud-src");
    }

    private static ClusterBootstrapConfig cloudConfigNamed(CloudProviderName provider, String cluster, String sourceName) {
        var runtime = runtimeProfile(RuntimeType.CONTAINER, some("aether:latest"), none());
        var coreRole = roleSubTable(some(3), none(), some("cx41"), "prod");
        var source = sourceProfile(sourceNameOrDefault(sourceName), SourceType.CLOUD, some(provider),
                                   some("key"), some("eu-central"), none(), none(), none(), none(),
                                   LoadBalancerMode.EXTERNAL, List.of("10.0.0.1"), none(), Map.of(),
                                   Map.of(NodeRole.CORE, coreRole), List.of(), awsCredentials(provider));

        return clusterBootstrapConfig(clusterIdentity(cluster, "1.0.0").unwrap(),
                                      defaultCoreTopology(), Map.of(sourceName, source),
                                      Map.of("prod", runtime),
                                      infrastructureConfig(), defaultOperationsConfig(), java.util.Map.of());
    }

    /// A Docker core and a Hetzner worker pool in one cluster: the worker pool is budgeted with the cloud shape (the shape a worker replacement is
    /// minted in, by the source of the node being replaced), whatever backs the core.
    private static ClusterBootstrapConfig dockerCoreHetznerWorker(String cluster) {
        var dockerRuntime = runtimeProfile(RuntimeType.DOCKER, some("aether:latest"), none());
        var cloudRuntime = runtimeProfile(RuntimeType.CONTAINER, some("aether:latest"), none());
        var docker = sourceProfile(sourceNameOrDefault("local"), SourceType.DOCKER, none(), none(), none(), none(), none(), none(), none(),
                                   LoadBalancerMode.EXTERNAL, List.of(), none(), Map.of(),
                                   Map.of(NodeRole.CORE, roleSubTable(some(3), none(), none(), "dock")), List.of(), none());
        var hetzner = sourceProfile(sourceNameOrDefault("hz"), SourceType.CLOUD, some(CloudProviderName.HETZNER),
                                    some("key"), some("eu-central"), none(), none(), none(), none(),
                                    LoadBalancerMode.EXTERNAL, List.of("10.0.0.1"), none(), Map.of(),
                                    Map.of(NodeRole.WORKER, roleSubTable(some(2), none(), some("cx41"), "prod")), List.of(), none());

        return clusterBootstrapConfig(clusterIdentity(cluster, "1.0.0").unwrap(),
                                      defaultCoreTopology(), Map.of("local", docker, "hz", hetzner),
                                      Map.of("prod", cloudRuntime, "dock", dockerRuntime),
                                      infrastructureConfig(), defaultOperationsConfig(), java.util.Map.of());
    }

    /// G1-a: a Hetzner server is named `<cluster>-<node id>`, at most 63 characters, so a cluster name over 24 characters cannot name
    /// the servers of its own minted ids. Refused at validation, never truncated.
    @Nested
    class ServerNameFit {
        @Test
        void validate_hetznerClusterNameOverTheLongestFit_returnsPf36NamingTheLimit() {
            validate(cloudConfigNamed(CloudProviderName.HETZNER, "a".repeat(25)))
                .onSuccess(v -> Assertions.fail("Expected failure"))
                .onFailure(cause -> assertThat(cause.message()).contains("PF-36").contains("(25 characters)").contains("is 64 characters, over the limit of 63")
                                                              .contains("allows is 24 characters"));
        }

        @Test
        void validate_hetznerClusterNameAtTheLongestFit_succeeds() {
            validate(cloudConfigNamed(CloudProviderName.HETZNER, "a".repeat(24)))
                .onFailure(cause -> Assertions.fail(cause.message()));
        }

        /// The budget is computed from the configuration: cluster + 1 + the longest id the pool can be given. With a 3-character cluster the
        /// minted core id is 42 characters, and a 39-character source name makes the bootstrap/CTM id 59 (`<source>-core-r<9>-<3>`): 3+1+59 = 63.
        @Test
        void validate_theComputedNameIsExactly63Characters_succeeds() {
            validate(cloudConfigNamed(CloudProviderName.HETZNER, "abc", "s".repeat(39)))
                .onFailure(cause -> Assertions.fail(cause.message()));
        }

        @Test
        void validate_theComputedNameIs64Characters_returnsPf36WithTheNumbers() {
            validate(cloudConfigNamed(CloudProviderName.HETZNER, "abc", "s".repeat(40)))
                .onSuccess(v -> Assertions.fail("Expected failure"))
                .onFailure(cause -> assertThat(cause.message()).contains("PF-36")
                                                              .contains("(3 characters)")
                                                              .contains("is 60 characters")
                                                              .contains("is 64 characters, over the limit of 63"));
        }

        @Test
        void validate_productionEu_passes_atAComputedTotalOf52() {
            validate(cloudConfigNamed(CloudProviderName.HETZNER, "production-eu"))
                .onFailure(cause -> Assertions.fail(cause.message()));
        }

        @Test
        void validate_dockerCoreWithAHetznerWorkerPool_budgetsTheWorkerPoolWithTheCloudShape() {
            validate(dockerCoreHetznerWorker("production-eu")).onFailure(cause -> Assertions.fail(cause.message()));
            validate(dockerCoreHetznerWorker("a".repeat(24))).onFailure(cause -> Assertions.fail(cause.message()));
            validate(dockerCoreHetznerWorker("a".repeat(25)))
                .onSuccess(v -> Assertions.fail("the Hetzner worker pool must still be budgeted when the core is Docker"))
                .onFailure(cause -> assertThat(cause.message()).contains("PF-36").contains("source 'hz'").contains("role 'worker'"));
        }

        @Test
        void validate_longClusterNameOnAnotherProvider_isNotLimited() {
            validate(cloudConfigNamed(CloudProviderName.AWS, "a".repeat(24)))
                .onFailure(cause -> Assertions.fail(cause.message()));
        }
    }

    @Nested
    class HappyPath {

        @Test
        void validate_validForgeConfig_succeeds() {
            validate(validForgeConfig())
                .onFailure(cause -> Assertions.fail(cause.message()))
                .onSuccess(config -> assertThat(config.cluster().name().value()).isEqualTo("dev-local"));
        }

        @Test
        void validate_validCloudConfig_succeeds() {
            validate(validCloudConfig())
                .onFailure(cause -> Assertions.fail(cause.message()))
                .onSuccess(config -> assertThat(config.cluster().name().value()).isEqualTo("production"));
        }
    }

    @Nested
    class ClusterLevel {

        @Test
        void clusterIdentity_invalidClusterName_returnsFailure() {
            // CL-01 is now enforced at construction (parse-don't-validate); the factory rejects
            // invalid names before they can reach the validator.
            clusterIdentity("INVALID_NAME!", "1.0.0")
                .onSuccess(v -> Assertions.fail("Expected failure"))
                .onFailure(cause -> assertThat(cause.message()).contains("INVALID_NAME!"));
        }

        @Test
        void validate_invalidVersion_returnsError() {
            validate(configWithVersion("not-semver"))
                .onSuccess(v -> Assertions.fail("Expected failure"))
                .onFailure(cause -> assertThat(cause.message()).contains("CL-02"));
        }

        // #585: CL-02 rejected valid semver pre-release/build-metadata versions, including the
        // project's own "1.0.0-rc3"/"1.0.0-rc4" strings — an operator pasting the real Aether
        // version into `[cluster] version` got refused at bootstrap VALIDATE.
        @Test
        void validate_semverPreReleaseVersion_succeeds() {
            validate(configWithVersion("1.0.0-rc3"))
                .onFailure(cause -> Assertions.fail(cause.message()));
            validate(configWithVersion("1.0.0-rc4"))
                .onFailure(cause -> Assertions.fail(cause.message()));
        }

        @Test
        void validate_semverPreReleaseWithBuildMetadata_succeeds() {
            validate(configWithVersion("1.0.0-rc4+meta"))
                .onFailure(cause -> Assertions.fail(cause.message()));
        }

        @Test
        void validate_semverDottedPreReleaseIdentifiers_succeeds() {
            validate(configWithVersion("1.0.0-alpha.1"))
                .onFailure(cause -> Assertions.fail(cause.message()));
        }

        @Test
        void validate_semverTrailingDashNoIdentifier_returnsError() {
            validate(configWithVersion("1.0.0-"))
                .onSuccess(v -> Assertions.fail("Expected failure"))
                .onFailure(cause -> assertThat(cause.message()).contains("CL-02"));
        }

        @Test
        void validate_semverLeadingZeroInPreReleaseNumericIdentifier_returnsError() {
            validate(configWithVersion("1.0.0-01"))
                .onSuccess(v -> Assertions.fail("Expected failure"))
                .onFailure(cause -> assertThat(cause.message()).contains("CL-02"));
        }

        @Test
        void validate_semverInvalidCharacterInPreRelease_returnsError() {
            validate(configWithVersion("1.0.0-rc_4"))
                .onSuccess(v -> Assertions.fail("Expected failure"))
                .onFailure(cause -> assertThat(cause.message()).contains("CL-02"));
        }

        private static ClusterBootstrapConfig configWithVersion(String version) {
            return clusterBootstrapConfig(clusterIdentity("test", version).unwrap(),
                                          defaultCoreTopology(), validForgeConfig().sources(),
                                          Map.of(), infrastructureConfig(),
                                          defaultOperationsConfig(), java.util.Map.of());
        }

        @Test
        void validate_evenCoreCount_returnsError() {
            var coreRole = roleSubTable(some(4), none(), none(), "ember");
            var source = sourceProfile(sourceNameOrDefault("local"), SourceType.FORGE, none(), none(), none(), none(),
                                       none(), none(), none(), LoadBalancerMode.ELECTED, List.of(),
                                       none(), Map.of(), Map.of(NodeRole.CORE, coreRole), List.of());
            var config = clusterBootstrapConfig(clusterIdentity("test", "1.0.0").unwrap(),
                                                defaultCoreTopology(), Map.of("local", source), Map.of(),
                                                infrastructureConfig(),
                                                defaultOperationsConfig(), java.util.Map.of());
            validate(config)
                .onSuccess(v -> Assertions.fail("Expected failure"))
                .onFailure(cause -> assertThat(cause.message()).contains("CL-04").contains("odd"));
        }

        @Test
        void validate_coreCountTooSmall_returnsError() {
            var coreRole = roleSubTable(some(1), none(), none(), "ember");
            var source = sourceProfile(sourceNameOrDefault("local"), SourceType.FORGE, none(), none(), none(), none(),
                                       none(), none(), none(), LoadBalancerMode.ELECTED, List.of(),
                                       none(), Map.of(), Map.of(NodeRole.CORE, coreRole), List.of());
            var config = clusterBootstrapConfig(clusterIdentity("test", "1.0.0").unwrap(),
                                                defaultCoreTopology(), Map.of("local", source), Map.of(),
                                                infrastructureConfig(),
                                                defaultOperationsConfig(), java.util.Map.of());
            validate(config)
                .onSuccess(v -> Assertions.fail("Expected failure"))
                .onFailure(cause -> assertThat(cause.message()).contains("CL-04").contains(">= 3"));
        }

        @Test
        void validate_noCoreSubTable_returnsError() {
            var workerRole = roleSubTable(some(3), none(), none(), "ember");
            var source = sourceProfile(sourceNameOrDefault("local"), SourceType.FORGE, none(), none(), none(), none(),
                                       none(), none(), none(), LoadBalancerMode.ELECTED, List.of(),
                                       none(), Map.of(), Map.of(NodeRole.WORKER, workerRole), List.of());
            var config = clusterBootstrapConfig(clusterIdentity("test", "1.0.0").unwrap(),
                                                defaultCoreTopology(), Map.of("local", source), Map.of(),
                                                infrastructureConfig(),
                                                defaultOperationsConfig(), java.util.Map.of());
            validate(config)
                .onSuccess(v -> Assertions.fail("Expected failure"))
                .onFailure(cause -> assertThat(cause.message()).contains("CL-07"));
        }

        /// CL-08 second half (#296 review SF-1): node ids are `<source>-<role>-<index>`, so a source
        /// name that dash-prefixes another would let two sources claim one node. Refused at load.
        @Test
        void validate_sourceNameIsDashPrefixOfAnother_returnsCl08NamingBoth() {
            var coreRole = roleSubTable(some(3), none(), none(), "ember");
            var eu = sourceProfile(sourceNameOrDefault("eu"), SourceType.FORGE, none(), none(), none(), none(),
                                   none(), none(), none(), LoadBalancerMode.ELECTED, List.of(),
                                   none(), Map.of(), Map.of(NodeRole.CORE, coreRole), List.of());
            var eu1 = sourceProfile(sourceNameOrDefault("eu-1"), SourceType.FORGE, none(), none(), none(), none(),
                                    none(), none(), none(), LoadBalancerMode.ELECTED, List.of(),
                                    none(), Map.of(), Map.of(NodeRole.CORE, coreRole), List.of());
            var config = clusterBootstrapConfig(clusterIdentity("test", "1.0.0").unwrap(),
                                                defaultCoreTopology(), Map.of("eu", eu, "eu-1", eu1), Map.of(),
                                                infrastructureConfig(),
                                                defaultOperationsConfig(), java.util.Map.of());
            validate(config)
                .onSuccess(v -> Assertions.fail("Expected failure"))
                .onFailure(cause -> assertThat(cause.message()).contains("CL-08")
                                                              .contains("'eu' is a prefix of source 'eu-1'"));
        }

        @Test
        void validate_distinctNonPrefixSourceNames_pass() {
            var coreRole = roleSubTable(some(3), none(), none(), "ember");
            var eu = sourceProfile(sourceNameOrDefault("eu"), SourceType.FORGE, none(), none(), none(), none(),
                                   none(), none(), none(), LoadBalancerMode.ELECTED, List.of(),
                                   none(), Map.of(), Map.of(NodeRole.CORE, coreRole), List.of());
            var us = sourceProfile(sourceNameOrDefault("us"), SourceType.FORGE, none(), none(), none(), none(),
                                   none(), none(), none(), LoadBalancerMode.ELECTED, List.of(),
                                   none(), Map.of(), Map.of(NodeRole.CORE, coreRole), List.of());
            var config = clusterBootstrapConfig(clusterIdentity("test", "1.0.0").unwrap(),
                                                defaultCoreTopology(), Map.of("eu", eu, "us", us), Map.of(),
                                                infrastructureConfig(),
                                                defaultOperationsConfig(), java.util.Map.of());
            validate(config).onFailure(cause -> assertThat(cause.message()).doesNotContain("CL-08"));
        }

        @Test
        void validate_portsNotDistinct_returnsError() {
            var ports = portMapping(8080, 8080, 8070, 8190);
            var ops = operationsConfig(defaultOperationsConfig().autoHeal(), defaultOperationsConfig().tls(),
                                       defaultOperationsConfig().timeouts(), ports);
            var config = clusterBootstrapConfig(clusterIdentity("test", "1.0.0").unwrap(),
                                                defaultCoreTopology(), validForgeConfig().sources(),
                                                Map.of(), infrastructureConfig(), ops, java.util.Map.of());
            validate(config)
                .onSuccess(v -> Assertions.fail("Expected failure"))
                .onFailure(cause -> assertThat(cause.message()).contains("CL-11").contains("conflicts"));
        }

        @Test
        void validate_portOutOfRange_returnsError() {
            var ports = portMapping(0, 8080, 8070, 8190);
            var ops = operationsConfig(defaultOperationsConfig().autoHeal(), defaultOperationsConfig().tls(),
                                       defaultOperationsConfig().timeouts(), ports);
            var config = clusterBootstrapConfig(clusterIdentity("test", "1.0.0").unwrap(),
                                                defaultCoreTopology(), validForgeConfig().sources(),
                                                Map.of(), infrastructureConfig(), ops, java.util.Map.of());
            validate(config)
                .onSuccess(v -> Assertions.fail("Expected failure"))
                .onFailure(cause -> assertThat(cause.message()).contains("CL-11").contains("out of range"));
        }

        @Test
        void validate_autoHealDisabled_returnsPf25() {
            // Positive control for enabled=true already exists: HappyPath.validate_validForgeConfig_succeeds
            // uses defaultOperationsConfig(), which defaults autoHeal to enabled=true and must not trip PF-25.
            var autoHeal = AutoHealSpec.autoHealSpec(false);
            var ops = operationsConfig(autoHeal, defaultOperationsConfig().tls(),
                                       defaultOperationsConfig().timeouts(), defaultOperationsConfig().ports());
            var config = clusterBootstrapConfig(clusterIdentity("test", "1.0.0").unwrap(),
                                                defaultCoreTopology(), validForgeConfig().sources(),
                                                Map.of(), infrastructureConfig(), ops, java.util.Map.of());
            validate(config)
                .onSuccess(v -> Assertions.fail("Expected failure"))
                .onFailure(cause -> assertThat(cause.message()).contains("PF-25").contains("auto-heal disable"));
        }
    }

    @Nested
    class CoreTopologyChecks {

        @Test
        void validate_maxUnavailableTooHigh_returnsError() {
            var topology = coreTopology(none(), none(), 3);
            var config = clusterBootstrapConfig(clusterIdentity("test", "1.0.0").unwrap(),
                                                topology, validForgeConfig().sources(), Map.of(),
                                                infrastructureConfig(),
                                                defaultOperationsConfig(), java.util.Map.of());
            validate(config)
                .onSuccess(v -> Assertions.fail("Expected failure"))
                .onFailure(cause -> assertThat(cause.message()).contains("REQ-3.3.7"));
        }
    }

    @Nested
    class PerSource {

        @Test
        void validate_spotOnSshSource_returnsError() {
            var coreRole = roleSubTable(none(), some(List.of("h1", "h2", "h3")), none(), "ember");
            var spotRole = roleSubTable(none(), some(List.of("h4")), none(), "ember");
            var source = sourceProfile(sourceNameOrDefault("ssh-src"), SourceType.SSH, none(), none(), none(), none(),
                                       some("root"), some("/key"), some(22), LoadBalancerMode.NONE, List.of(),
                                       none(), Map.of(),
                                       Map.of(NodeRole.CORE, coreRole, NodeRole.SPOT, spotRole), List.of());
            var config = clusterBootstrapConfig(clusterIdentity("test", "1.0.0").unwrap(),
                                                defaultCoreTopology(), Map.of("ssh-src", source), Map.of(),
                                                infrastructureConfig(),
                                                defaultOperationsConfig(), java.util.Map.of());
            validate(config)
                .onSuccess(v -> Assertions.fail("Expected failure"))
                .onFailure(cause -> assertThat(cause.message()).contains("PF-15"));
        }

        @Test
        void validate_spotOnForgeSource_returnsError() {
            var coreRole = roleSubTable(some(3), none(), none(), "ember");
            var spotRole = roleSubTable(some(1), none(), none(), "ember");
            var source = sourceProfile(sourceNameOrDefault("local"), SourceType.FORGE, none(), none(), none(), none(),
                                       none(), none(), none(), LoadBalancerMode.ELECTED, List.of(),
                                       none(), Map.of(),
                                       Map.of(NodeRole.CORE, coreRole, NodeRole.SPOT, spotRole), List.of());
            var config = clusterBootstrapConfig(clusterIdentity("test", "1.0.0").unwrap(),
                                                defaultCoreTopology(), Map.of("local", source), Map.of(),
                                                infrastructureConfig(),
                                                defaultOperationsConfig(), java.util.Map.of());
            validate(config)
                .onSuccess(v -> Assertions.fail("Expected failure"))
                .onFailure(cause -> assertThat(cause.message()).contains("PF-15"));
        }

        @Test
        void validate_spotOnAwsSource_succeeds() {
            // W10: AWS has a real spot arm (createFrom attaches EC2 InstanceMarketOptions), so a
            // [source.aws.spot] sub-table is the one provider allowed to carry spot today.
            validate(cloudConfigWithSpot(CloudProviderName.AWS))
                .onFailure(cause -> Assertions.fail(cause.message()))
                .onSuccess(config -> assertThat(config.cluster().name().value()).isEqualTo("production"));
        }

        @Test
        void validate_spotOnHetznerSource_returnsPf16() {
            validate(cloudConfigWithSpot(CloudProviderName.HETZNER))
                .onSuccess(v -> Assertions.fail("Expected failure"))
                .onFailure(cause -> assertThat(cause.message()).contains("PF-16")
                                                              .contains("hetzner")
                                                              .contains("does not support spot"));
        }

        @Test
        void validate_spotOnGcpSource_returnsPf16() {
            validate(cloudConfigWithSpot(CloudProviderName.GCP))
                .onSuccess(v -> Assertions.fail("Expected failure"))
                .onFailure(cause -> assertThat(cause.message()).contains("PF-16")
                                                              .contains("gcp")
                                                              .contains("provisioningModel=SPOT"));
        }

        @Test
        void validate_spotOnAzureSource_returnsPf16() {
            validate(cloudConfigWithSpot(CloudProviderName.AZURE))
                .onSuccess(v -> Assertions.fail("Expected failure"))
                .onFailure(cause -> assertThat(cause.message()).contains("PF-16")
                                                              .contains("azure")
                                                              .contains("priority=Spot"));
        }

        /// #574 — `allow_ingress` on a provider with no ingress arm used to parse, validate and diff
        /// cleanly while never being applied. On GCP/Azure that fails CLOSED (their default rules deny
        /// inbound), so rejecting is about honesty rather than exposure; Hetzner, where the same gap
        /// fails OPEN, is why the rejection exists at all.
        ///
        /// **AWS is no longer in that set** (#463): its `openIngress` landed, so `allow_ingress` on an
        /// AWS source is now honoured — security groups are created, tagged `(aether-cluster,
        /// aether-source)`, attached at instance-create and reclaimed by `cluster destroy`. Rejecting it
        /// would refuse a configuration the runtime now implements.
        @Test
        void validate_allowIngressOnAwsSource_isAccepted_sinceAwsManagesIngress() {
            validate(cloudConfigWithFirewall(CloudProviderName.AWS))
                .onFailure(cause -> Assertions.fail("AWS ingress is implemented; PF-23 must not reject it: "
                                                    + cause.message()));
        }

        @Test
        void validate_allowIngressOnGcpSource_returnsPf19() {
            validate(cloudConfigWithFirewall(CloudProviderName.GCP))
                .onSuccess(v -> Assertions.fail("Expected failure"))
                .onFailure(cause -> assertThat(cause.message()).contains("PF-23").contains("gcp"));
        }

        @Test
        void validate_allowIngressOnAzureSource_returnsPf19() {
            validate(cloudConfigWithFirewall(CloudProviderName.AZURE))
                .onSuccess(v -> Assertions.fail("Expected failure"))
                .onFailure(cause -> assertThat(cause.message()).contains("PF-23").contains("azure"));
        }

        /// An SSH host's firewall is the operator's; Aether has no API to manage it, so the block
        /// would be silently inert. Refuse rather than pretend.
        @Test
        void validate_allowIngressOnSshSource_returnsPf23() {
            var coreRole = roleSubTable(none(), some(List.of("h1", "h2", "h3")), none(), "ember");
            var rules = List.of(firewallRule(8070, "tcp", "0.0.0.0/0", none()));
            var source = sourceProfile(sourceNameOrDefault("ssh-src"), SourceType.SSH, none(), none(), none(), none(),
                                       some("root"), some("/key"), some(22), LoadBalancerMode.NONE,
                                       List.of(), none(), Map.of(),
                                       Map.of(NodeRole.CORE, coreRole), rules);
            var config = clusterBootstrapConfig(clusterIdentity("production", "1.0.0").unwrap(),
                                                defaultCoreTopology(), Map.of("ssh-src", source), Map.of(),
                                                infrastructureConfig(), defaultOperationsConfig(), java.util.Map.of());

            validate(config)
                .onSuccess(v -> Assertions.fail("Expected failure"))
                .onFailure(cause -> assertThat(cause.message()).contains("PF-23")
                                                              .contains("no cloud ingress API"));
        }

        /// Live 2026-08-05: three nodes provisioned fine, then DEPLOY_RUNTIME died with
        /// "SSH preflight failed: 3 host(s) unreachable after 300s" — because the firewall was
        /// working and port 22 was not declared. Warn before the operator burns 5 minutes and 3 VMs.
        @Test
        void warnings_firewallWithoutSshPort_warnsAboutDeployLockout() {
            assertThat(warnings(cloudConfigWithFirewall(CloudProviderName.HETZNER)))
                .anySatisfy(warning -> assertThat(warning).contains("port 22")
                                                          .contains("DEPLOY_RUNTIME"));
        }

        /// The readiness gate polls the management API on the node's PUBLIC address, so a firewall
        /// that omits it fails bootstrap on nodes that booted perfectly (live 2026-08-05).
        @Test
        void warnings_firewallWithoutManagementPort_warnsAboutReadinessGate() {
            assertThat(warnings(cloudConfigWithFirewall(CloudProviderName.HETZNER)))
                .anySatisfy(warning -> assertThat(warning).contains("8080")
                                                          .contains("management API"));
        }

        @Test
        void warnings_firewallWithBootstrapPorts_doesNotWarn() {
            var runtime = runtimeProfile(RuntimeType.CONTAINER, some("aether:latest"), none());
            var coreRole = roleSubTable(some(3), none(), some("cx41"), "prod");
            var rules = List.of(firewallRule(22, "tcp", "10.0.0.0/8", none()),
                                firewallRule(8080, "tcp", "10.0.0.0/8", none()),
                                firewallRule(8070, "tcp", "0.0.0.0/0", none()));
            var source = sourceProfile(sourceNameOrDefault("cloud-src"), SourceType.CLOUD, some(CloudProviderName.HETZNER),
                                       some("key"), some("eu-central"), none(), none(), none(), none(),
                                       LoadBalancerMode.EXTERNAL, List.of("10.0.0.1"), none(), Map.of(),
                                       Map.of(NodeRole.CORE, coreRole), rules);
            var config = clusterBootstrapConfig(clusterIdentity("production", "1.0.0").unwrap(),
                                                defaultCoreTopology(), Map.of("cloud-src", source),
                                                Map.of("prod", runtime),
                                                infrastructureConfig(), defaultOperationsConfig(), java.util.Map.of());

            assertThat(warnings(config)).noneSatisfy(warning -> assertThat(warning).contains("port 22"))
                                        .noneSatisfy(warning -> assertThat(warning).contains("port 8080"));
        }

        /// PF-24. Either half alone is a defensible operator choice; the pair is unauthenticated
        /// remote control of the cluster. Reachable by following the documented cloud example, which
        /// sets security_mode="none" to get past bootstrap's own config write.
        @Test
        void validate_publicManagementPortWithSecurityDisabled_returnsPf24() {
            validate(cloudConfigWithPublicManagement("none"))
                .onSuccess(v -> Assertions.fail("Expected failure"))
                .onFailure(cause -> assertThat(cause.message()).contains("PF-24")
                                                              .contains("unauthenticated management API"));
        }

        /// PF-34 (#909): a jwt source with no jwks_url would provision nodes that all refuse to boot.
        @Test
        void validate_jwtWithoutJwks_returnsPf34() {
            validate(cloudConfigWithOverlay(Map.<String, Object>of("security_mode", "jwt", "enabled", "true")))
                .onSuccess(v -> Assertions.fail("Expected failure"))
                .onFailure(cause -> assertThat(cause.message()).contains("PF-34").contains("jwks_url"));
        }

        @Test
        void validate_jwtWithJwks_succeeds() {
            validate(cloudConfigWithOverlay(Map.<String, Object>of("security_mode", "jwt", "enabled", "true",
                                                   "jwks_url", "https://auth.example.com/jwks.json")))
                .onFailure(cause -> assertThat(cause.message()).doesNotContain("PF-34"));
        }

        /// Only the jwt mode needs a jwks_url: an enabled app-http under another mode without one is not PF-34.
        @Test
        void validate_nonJwtModeWithoutJwks_isNotPf34() {
            validate(cloudConfigWithOverlay(Map.<String, Object>of("security_mode", "api_key", "enabled", "true")))
                .onFailure(cause -> assertThat(cause.message()).doesNotContain("PF-34"));
        }

        /// A blank jwks_url verifies nothing either.
        @Test
        void validate_jwtWithBlankJwks_returnsPf34() {
            validate(cloudConfigWithOverlay(Map.<String, Object>of("security_mode", "jwt", "enabled", "true", "jwks_url", "   ")))
                .onSuccess(v -> Assertions.fail("Expected failure"))
                .onFailure(cause -> assertThat(cause.message()).contains("PF-34"));
        }

        /// F1: the global default sets `[app-http] enabled = true`, so an overlay that only says `security_mode = "jwt"` IS an enabled server. Judged
        /// on the raw overlay it slipped through.
        @Test
        void validate_jwtWithoutJwksOnTheDefaultEnabledShape_isRefused() {
            validate(cloudConfigWithOverlay(Map.<String, Object>of("security_mode", "jwt")))
                .onSuccess(v -> Assertions.fail("Expected failure"))
                .onFailure(cause -> assertThat(cause.message()).contains("PF-34").contains("jwks_url"));
        }

        @Test
        void validate_jwtWithoutJwksOnExplicitlyDisabledAppHttp_isNotRefused() {
            validate(cloudConfigWithOverlay(Map.<String, Object>of("security_mode", "jwt", "enabled", "false")))
                .onFailure(cause -> assertThat(cause.message()).doesNotContain("PF-34"));
        }

        /// F3 (P3): an overlay that sets no security_mode is not a jwt server, whatever else it says.
        @Test
        void validate_overlayWithoutSecurityMode_isNotPf34() {
            validate(cloudConfigWithOverlay(Map.<String, Object>of("enabled", "true")))
                .onFailure(cause -> assertThat(cause.message()).doesNotContain("PF-34"));
        }

        /// F2: PF-34 applies the same URL predicate config load does.
        @Test
        void validate_jwtWithAnUnusableJwksUrl_returnsPf34() {
            for (var bad : List.of("   ", "/relative/jwks.json", "http://auth.example.com/jwks.json", "ftp://auth.example.com/jwks.json", "https://", "ht tp://x")) {
                validate(cloudConfigWithOverlay(Map.<String, Object>of("security_mode", "jwt", "jwks_url", bad)))
                    .onSuccess(v -> Assertions.fail("Expected failure for '" + bad + "'"))
                    .onFailure(cause -> assertThat(cause.message()).as(bad).contains("PF-34").contains("jwks_url"));
            }
        }

        /// C5b (#1455): the node does not trim `enabled`, so `" true "` is not a boolean and the node REFUSES it (it used to boot with the
        /// server silently disabled). PF-35 refuses it too: bootstrap and node give the same verdict, and the verdict is "refused".
        @Test
        void validate_paddedEnabled_agreesWithTheNode() {
            validate(cloudConfigWithOverlay(Map.<String, Object>of("security_mode", "jwt", "enabled", " true ")))
                .onSuccess(v -> Assertions.fail("Expected PF-35 for a padded enabled"))
                .onFailure(cause -> assertThat(cause.message()).contains("PF-35")
                                                               .contains("app-http.enabled: expected boolean")
                                                               .doesNotContain(" true ")
                                                               .doesNotContain("PF-34"));
            assertThat(org.pragmatica.aether.config.ConfigLoader.loadFromString("[cluster]\nenvironment = \"docker\"\nnodes = 3\n\n[app-http]\nenabled = \" true \"\nsecurity_mode = \"jwt\"\n").isFailure())
                .as("the node refuses the padded-enabled file").isTrue();
            validate(cloudConfigWithOverlay(Map.<String, Object>of("security_mode", "jwt", "enabled", "false")))
                .onFailure(cause -> assertThat(cause.message()).doesNotContain("PF-35"));
        }

        /// PF-35 is general (#1455): the node's own loader judges the composed node_config, so every key the node refuses is refused
        /// before provisioning, not only `[app-http] enabled`.
        @Test
        void validate_anyNodeConfigTheNodeRefuses_returnsPf35NamingTheKey() {
            var refused = List.of(
                Map.<String, Map<String, Object>>of("cluster", Map.<String, Object>of("tls", "yes")),
                Map.<String, Map<String, Object>>of("app-http", Map.<String, Object>of("protocol", "h2")),
                Map.<String, Map<String, Object>>of("timeouts.invocation", Map.<String, Object>of("timeout", "fast")),
                Map.<String, Map<String, Object>>of("cluster", Map.<String, Object>of("nodes", "many")));
            var keys = List.of("cluster.tls", "app-http.protocol", "timeouts.invocation.timeout", "cluster.nodes");

            for (var i = 0; i < refused.size(); i++) {
                var key = keys.get(i);

                validate(cloudConfigWithOverlaySections(refused.get(i)))
                    .onSuccess(v -> Assertions.fail("Expected PF-35 for " + key))
                    .onFailure(cause -> assertThat(cause.message()).as(key).contains("PF-35").contains(key));
            }
        }

        /// The name of an `app-http.api-keys.<key>` section is the key itself, so PF-35 names the section without it.
        @Test
        void validate_wrongTypedApiKeyEntry_namesTheSectionWithoutTheKey() {
            validate(cloudConfigWithOverlaySections(Map.<String, Map<String, Object>>of("app-http.api-keys.planted-secret-key",
                                                                                         Map.<String, Object>of("roles", "planted-role"))))
                .onSuccess(v -> Assertions.fail("Expected PF-35"))
                .onFailure(cause -> assertThat(cause.message()).contains("PF-35")
                                                               .contains("app-http.api-keys.<redacted>.roles: expected")
                                                               .doesNotContain("planted-"));
        }

        /// PF-35 runs the node's full load path, not only its parse: values the node refuses at its VALIDATION step are refused too.
        @Test
        void validate_nodeConfigTheNodeRefusesAtValidation_returnsPf35() {
            validate(cloudConfigWithOverlaySections(Map.<String, Map<String, Object>>of("cluster", Map.<String, Object>of("tls", true),
                                                                                         "tls", Map.<String, Object>of("auto_generate", false))))
                .onSuccess(v -> Assertions.fail("Expected PF-35 for auto_generate = false without certificates"))
                .onFailure(cause -> assertThat(cause.message()).contains("PF-35").contains("cert"));
            validate(cloudConfigWithOverlaySections(Map.<String, Map<String, Object>>of("slice", Map.<String, Object>of("artifact_archive_retention", "forever"))))
                .onSuccess(v -> Assertions.fail("Expected PF-35 for an unparseable archive retention"))
                .onFailure(cause -> assertThat(cause.message()).contains("PF-35").contains("retention"));
        }

        /// #2272's PF-24 and this change's PF-35 compose: PF-35's node load path includes the loader's own security-mode refusal, so an
        /// unsupported security_mode is reported by PF-24 AND (as the node would report it) by PF-35, while a wrong-typed value alone is
        /// PF-35 only. The node stops at its first refusal (the security mode, before the type gate), so PF-35 names that one.
        @Test
        void validate_pf24AndPf35Compose() {
            validate(cloudConfigWithOverlaySections(Map.<String, Map<String, Object>>of("app-http", Map.<String, Object>of("security_mode", "bogus-mode"),
                                                                                         "cluster", Map.<String, Object>of("tls", "yes"))))
                .onSuccess(v -> Assertions.fail("Expected PF-24 and PF-35"))
                .onFailure(cause -> assertThat(cause.message()).contains("PF-24").contains("PF-35").contains("bogus-mode"));
            validate(cloudConfigWithOverlaySections(Map.<String, Map<String, Object>>of("cluster", Map.<String, Object>of("tls", "yes"))))
                .onSuccess(v -> Assertions.fail("Expected PF-35"))
                .onFailure(cause -> assertThat(cause.message()).contains("PF-35").contains("cluster.tls").doesNotContain("PF-24"));
        }

        @Test
        void validate_nodeSideTlsPaths_areNotRefusedAgainstTheOperatorFilesystem() {
            validate(cloudConfigWithOverlaySections(Map.<String, Map<String, Object>>of("cluster", Map.<String, Object>of("tls", true),
                                                                                         "tls", Map.<String, Object>of("auto_generate", false,
                                                                                                                       "cert_path", "/etc/aether/tls/node.pem",
                                                                                                                       "key_path", "/etc/aether/tls/node-key.pem",
                                                                                                                       "ca_path", "/etc/aether/tls/ca.pem"))))
                .onFailure(cause -> assertThat(cause.message()).doesNotContain("PF-35").doesNotContain("not found"));
        }

        @Test
        void validate_nodeConfigTheNodeAccepts_isNotPf35() {
            validate(cloudConfigWithOverlaySections(Map.<String, Map<String, Object>>of("cluster", Map.<String, Object>of("tls", true),
                                                                                         "app-http", Map.<String, Object>of("protocol", "h1", "enabled", "TRUE"))))
                .onFailure(cause -> assertThat(cause.message()).doesNotContain("PF-35"));
        }

        /// C5: a padded or odd-cased security_mode is the SAME mode at PF-34 and at the node: both refuse a jwt server with no jwks_url.
        @Test
        void validate_paddedAndUpperCasedJwtMode_isRefusedLikeTheNode() {
            for (var mode : List.of("  jwt ", "JWT")) {
                validate(cloudConfigWithOverlay(Map.<String, Object>of("security_mode", mode, "enabled", "true")))
                    .onSuccess(v -> Assertions.fail("Expected failure for '" + mode + "'"))
                    .onFailure(cause -> assertThat(cause.message()).as(mode).contains("PF-34"));
                assertThat(org.pragmatica.aether.config.ConfigLoader.loadFromString("[cluster]\nenvironment = \"docker\"\nnodes = 3\n\n[app-http]\nenabled = \"true\"\nsecurity_mode = \"" + mode + "\"\n").isFailure())
                    .as("the node refuses '" + mode + "' too").isTrue();
            }
        }

        /// N1 in PF-34: a padded URL is accepted (the node loads it trimmed).
        @Test
        void validate_jwtWithAPaddedJwksUrl_isNotPf34() {
            validate(cloudConfigWithOverlay(Map.<String, Object>of("security_mode", "jwt", "jwks_url", "  https://auth.example.com/jwks.json ")))
                .onFailure(cause -> assertThat(cause.message()).doesNotContain("PF-34"));
        }

        /// C10/A6: the exact operator-facing wording and the URL cause text.
        @Test
        void validate_pf34Messages_arePinned() {
            validate(cloudConfigWithOverlay(Map.<String, Object>of("security_mode", "jwt")))
                .onFailure(cause -> assertThat(cause.message())
                    .contains("PF-34: Source 'cloud-src' sets [app-http] security_mode = \"jwt\" but jwks_url is missing. Every node would refuse to start")
                    .contains("jwks_url is required (issuer/audience optional)"));
            validate(cloudConfigWithOverlay(Map.<String, Object>of("security_mode", "jwt", "jwks_url", "http://auth.example.com/jwks.json")))
                .onFailure(cause -> assertThat(cause.message())
                    .contains("PF-34: Source 'cloud-src' sets [app-http] security_mode = \"jwt\" but jwks_url 'http://auth.example.com/jwks.json' must use https"));
        }

        @Test
        void validate_jwtWithHttpsOrLoopbackHttpJwks_isNotPf34() {
            for (var good : List.of("https://auth.example.com/jwks.json", "http://localhost:8080/jwks.json", "http://127.0.0.1/jwks.json", "http://[::1]:9000/jwks.json")) {
                validate(cloudConfigWithOverlay(Map.<String, Object>of("security_mode", "jwt", "jwks_url", good)))
                    .onFailure(cause -> assertThat(cause.message()).as(good).doesNotContain("PF-34"));
            }
        }

        @Test
        void validate_publicManagementPortWithAuthEnabled_succeeds() {
            validate(cloudConfigWithPublicManagement("api_key"))
                .onFailure(cause -> assertThat(cause.message()).doesNotContain("PF-24"));
        }

        /// PF-24 judges the EFFECTIVE management mode (#962), never the app plane's mode alone. Each helper call
        /// is `validate` on a source whose management port is open to 0.0.0.0/0 unless stated.
        private static boolean refusedAsPf24(ClusterBootstrapConfig config) {
            return validate(config).fold(cause -> cause.message().contains("PF-24"), _ -> false);
        }

        @Test
        void validate_managementNoneWhileAppHttpIsApiKey_returnsPf24() {
            assertThat(refusedAsPf24(cloudConfigWithModes(some("api-key"), some("none"), "0.0.0.0/0"))).isTrue();
        }

        @Test
        void validate_managementApiKeyWhileAppHttpIsNone_isNotPf24() {
            assertThat(refusedAsPf24(cloudConfigWithModes(some("none"), some("api-key"), "0.0.0.0/0"))).isFalse();
        }

        @Test
        void validate_managementAbsent_inheritsAppHttpNone_returnsPf24() {
            assertThat(refusedAsPf24(cloudConfigWithModes(some("none"), none(), "0.0.0.0/0"))).isTrue();
        }

        @Test
        void validate_managementAbsent_inheritsAppHttpApiKey_isNotPf24() {
            assertThat(refusedAsPf24(cloudConfigWithModes(some("api-key"), none(), "0.0.0.0/0"))).isFalse();
        }

        @Test
        void validate_managementNoneWithNoAppHttpMode_returnsPf24() {
            assertThat(refusedAsPf24(cloudConfigWithModes(none(), some("none"), "0.0.0.0/0"))).isTrue();
        }

        @Test
        void validate_managementNoneIsReadLikeTheNode_paddedAndOddCased() {
            assertThat(refusedAsPf24(cloudConfigWithModes(some("api-key"), some("  None "), "0.0.0.0/0"))).isTrue();
        }

        /// A management value no node can honour is REFUSED here, before any server is provisioned, in the loader's words (key, value,
        /// allowed values); it is not read as closed and passed on to fail at boot.
        private static String refusalOf(ClusterBootstrapConfig config) {
            return validate(config).fold(cause -> cause.message(), _ -> "");
        }

        @Test
        void validate_managementJwt_isRefusedAtBootstrap_namingKeyValueAndAllowedValues() {
            assertThat(refusalOf(cloudConfigWithModes(some("none"), some("jwt"), "203.0.113.0/24")))
                .contains("PF-24")
                .contains("[management] security_mode = \"jwt\"")
                .contains("the management plane has no JWT mode")
                .contains("Allowed values: none, api-key");
        }

        @Test
        void validate_managementTypo_isRefusedAtBootstrap() {
            assertThat(refusalOf(cloudConfigWithModes(some("api-key"), some("nnone"), "203.0.113.0/24")))
                .contains("PF-24")
                .contains("[management] security_mode = \"nnone\"")
                .contains("is not a security mode")
                .contains("Allowed values: none, api-key");
        }

        @Test
        void validate_appHttpTypo_isRefusedAtBootstrap() {
            assertThat(refusalOf(cloudConfigWithModes(some("nnone"), none(), "203.0.113.0/24")))
                .contains("PF-24")
                .contains("[app-http] security_mode = \"nnone\"")
                .contains("Allowed values: none, api-key, jwt");
        }

        /// Control: supported modes (including the accepted spellings) raise no such refusal.
        @Test
        void validate_supportedModes_areNotRefusedAsUnsupported() {
            assertThat(refusalOf(cloudConfigWithModes(some("API_KEY"), some(" None "), "203.0.113.0/24"))).doesNotContain("Allowed values");
            assertThat(refusalOf(cloudConfigWithModes(some("api-key"), some("api-key"), "203.0.113.0/24"))).doesNotContain("Allowed values");
        }

        @Test
        void validate_managementNoneOnAScopedPort_isNotPf24() {
            assertThat(refusedAsPf24(cloudConfigWithModes(some("api-key"), some("none"), "203.0.113.0/24"))).isFalse();
        }

        @Test
        void validate_scopedManagementPortWithSecurityDisabled_succeeds() {
            validate(cloudConfigWithScopedManagement("none"))
                .onFailure(cause -> assertThat(cause.message()).doesNotContain("PF-24"));
        }

        @Test
        void validate_allowIngressOnHetznerSource_succeeds() {
            validate(cloudConfigWithFirewall(CloudProviderName.HETZNER))
                .onFailure(cause -> Assertions.fail(cause.message()))
                .onSuccess(config -> assertThat(config.cluster().name().value()).isEqualTo("production"));
        }

        /// #1049 — the runtime reads `replacement_ceiling` only from a cloud source; on any other
        /// source type the value would parse and never be read, so it is refused (PF-26).
        @Test
        void validate_replacementCeilingOnForgeSource_returnsPf26() {
            var coreRole = roleSubTable(some(3), none(), none(), "ember");
            var source = sourceProfile(sourceNameOrDefault("local"), SourceType.FORGE, none(), none(), none(), none(),
                                       List.of(), none(), none(), none(), LoadBalancerMode.ELECTED, List.of(),
                                       none(), Map.of(), Map.of(NodeRole.CORE, coreRole), List.of(), none(),
                                       some(timeSpan(5).minutes()));
            var config = clusterBootstrapConfig(clusterIdentity("dev-local", "1.0.0").unwrap(),
                                                defaultCoreTopology(), Map.of("local", source), Map.of(),
                                                infrastructureConfig(),
                                                defaultOperationsConfig(), java.util.Map.of());

            validate(config)
                .onSuccess(v -> Assertions.fail("Expected PF-26 for a ceiling no runtime path reads"))
                .onFailure(cause -> assertThat(cause.message()).contains("PF-26")
                                                              .contains("replacement_ceiling"));
        }

        /// Control for the PF-26 case above: the same key on a cloud source is read, so it is accepted.
        @Test
        void validate_replacementCeilingOnCloudSource_accepted() {
            var runtime = runtimeProfile(RuntimeType.CONTAINER, some("aether:latest"), none());
            var coreRole = roleSubTable(some(3), none(), some("cx41"), "prod");
            var source = sourceProfile(sourceNameOrDefault("hetzner-eu"), SourceType.CLOUD, some(CloudProviderName.HETZNER),
                                       some("key"), some("eu-central"), none(), List.of(), none(), none(), none(),
                                       LoadBalancerMode.EXTERNAL, List.of("10.0.0.1"), none(), Map.of(),
                                       Map.of(NodeRole.CORE, coreRole), List.of(), none(),
                                       some(timeSpan(5).minutes()));
            var config = clusterBootstrapConfig(clusterIdentity("production", "1.0.0").unwrap(),
                                                defaultCoreTopology(), Map.of("hetzner-eu", source),
                                                Map.of("prod", runtime),
                                                infrastructureConfig(), defaultOperationsConfig(), java.util.Map.of());

            validate(config)
                .onFailure(cause -> assertThat(cause.message()).doesNotContain("PF-26"));
        }

        @Test
        void validate_electedLbOnSsh_returnsError() {            var coreRole = roleSubTable(none(), some(List.of("h1", "h2", "h3")), none(), "ember");
            var source = sourceProfile(sourceNameOrDefault("ssh-src"), SourceType.SSH, none(), none(), none(), none(),
                                       some("root"), some("/key"), some(22), LoadBalancerMode.ELECTED,
                                       List.of(), none(), Map.of(),
                                       Map.of(NodeRole.CORE, coreRole), List.of());
            var config = clusterBootstrapConfig(clusterIdentity("test", "1.0.0").unwrap(),
                                                defaultCoreTopology(), Map.of("ssh-src", source), Map.of(),
                                                infrastructureConfig(),
                                                defaultOperationsConfig(), java.util.Map.of());
            validate(config)
                .onSuccess(v -> Assertions.fail("Expected failure"))
                .onFailure(cause -> assertThat(cause.message()).contains("PF-17"));
        }

        @Test
        void validate_sshWithCountInsteadOfHosts_returnsError() {
            var coreRole = roleSubTable(some(3), none(), none(), "ember");
            var source = sourceProfile(sourceNameOrDefault("ssh-src"), SourceType.SSH, none(), none(), none(), none(),
                                       some("root"), some("/key"), some(22), LoadBalancerMode.NONE,
                                       List.of(), none(), Map.of(),
                                       Map.of(NodeRole.CORE, coreRole), List.of());
            var config = clusterBootstrapConfig(clusterIdentity("test", "1.0.0").unwrap(),
                                                defaultCoreTopology(), Map.of("ssh-src", source), Map.of(),
                                                infrastructureConfig(),
                                                defaultOperationsConfig(), java.util.Map.of());
            validate(config)
                .onSuccess(v -> Assertions.fail("Expected failure"))
                .onFailure(cause -> assertThat(cause.message()).contains("PF-10"));
        }

        @Test
        void validate_cloudWithHostsInsteadOfCount_returnsError() {
            var runtime = runtimeProfile(RuntimeType.CONTAINER, some("aether:latest"), none());
            var coreRole = roleSubTable(none(), some(List.of("h1", "h2", "h3")),
                                        some("cx41"), "prod");
            var source = sourceProfile(sourceNameOrDefault("cloud-src"), SourceType.CLOUD, some(CloudProviderName.HETZNER),
                                       some("key"), some("eu"), none(), none(), none(), none(),
                                       LoadBalancerMode.EXTERNAL, List.of(), none(), Map.of(),
                                       Map.of(NodeRole.CORE, coreRole), List.of());
            var config = clusterBootstrapConfig(clusterIdentity("test", "1.0.0").unwrap(),
                                                defaultCoreTopology(), Map.of("cloud-src", source),
                                                Map.of("prod", runtime),
                                                infrastructureConfig(),
                                                defaultOperationsConfig(), java.util.Map.of());
            validate(config)
                .onSuccess(v -> Assertions.fail("Expected failure"))
                .onFailure(cause -> assertThat(cause.message()).contains("PF-11"));
        }

        @Test
        void validate_invalidFirewallPort_returnsError() {
            var rule = firewallRule(0, "tcp", "10.0.0.0/8", none());
            var coreRole = roleSubTable(some(3), none(), none(), "ember");
            var source = sourceProfile(sourceNameOrDefault("local"), SourceType.FORGE, none(), none(), none(), none(),
                                       none(), none(), none(), LoadBalancerMode.ELECTED, List.of(),
                                       none(), Map.of(), Map.of(NodeRole.CORE, coreRole), List.of(rule));
            var config = clusterBootstrapConfig(clusterIdentity("test", "1.0.0").unwrap(),
                                                defaultCoreTopology(), Map.of("local", source), Map.of(),
                                                infrastructureConfig(),
                                                defaultOperationsConfig(), java.util.Map.of());
            validate(config)
                .onSuccess(v -> Assertions.fail("Expected failure"))
                .onFailure(cause -> assertThat(cause.message()).contains("PF-18").contains("invalid port"));
        }

        @Test
        void validate_invalidFirewallProtocol_returnsError() {
            var rule = firewallRule(443, "icmp", "10.0.0.0/8", none());
            var coreRole = roleSubTable(some(3), none(), none(), "ember");
            var source = sourceProfile(sourceNameOrDefault("local"), SourceType.FORGE, none(), none(), none(), none(),
                                       none(), none(), none(), LoadBalancerMode.ELECTED, List.of(),
                                       none(), Map.of(), Map.of(NodeRole.CORE, coreRole), List.of(rule));
            var config = clusterBootstrapConfig(clusterIdentity("test", "1.0.0").unwrap(),
                                                defaultCoreTopology(), Map.of("local", source), Map.of(),
                                                infrastructureConfig(),
                                                defaultOperationsConfig(), java.util.Map.of());
            validate(config)
                .onSuccess(v -> Assertions.fail("Expected failure"))
                .onFailure(cause -> assertThat(cause.message()).contains("PF-18").contains("invalid protocol"));
        }

        @Test
        void validate_forgeWithNonEmberRuntime_returnsError() {
            var runtime = runtimeProfile(RuntimeType.JVM, none(), none());
            var coreRole = roleSubTable(some(3), none(), none(), "jvm-rt");
            var source = sourceProfile(sourceNameOrDefault("local"), SourceType.FORGE, none(), none(), none(), none(),
                                       none(), none(), none(), LoadBalancerMode.ELECTED, List.of(),
                                       none(), Map.of(), Map.of(NodeRole.CORE, coreRole), List.of());
            var config = clusterBootstrapConfig(clusterIdentity("test", "1.0.0").unwrap(),
                                                defaultCoreTopology(), Map.of("local", source),
                                                Map.of("jvm-rt", runtime),
                                                infrastructureConfig(),
                                                defaultOperationsConfig(), java.util.Map.of());
            validate(config)
                .onSuccess(v -> Assertions.fail("Expected failure"))
                .onFailure(cause -> assertThat(cause.message()).contains("PF-19"));
        }

        /// #1090 review SF-2: a JVM/EMBER runtime on an SSH source used to pass validation and be
        /// refused only at DEPLOY_RUNTIME — after every other source had already provisioned. The
        /// deploy phase can launch only a container over SSH, so PF-22 says so at config load.
        @Test
        void validate_sshWithJvmRuntime_returnsError() {
            validate(sshConfigWithRuntime("jvm-rt", runtimeProfile(RuntimeType.JVM, none(), none())))
                .onSuccess(v -> Assertions.fail("Expected PF-22: a JVM runtime cannot be launched over SSH"))
                .onFailure(cause -> assertThat(cause.message()).contains("PF-22").contains("jvm-rt"));
        }

        @Test
        void validate_sshWithEmberRuntime_returnsError() {
            validate(sshConfigWithRuntime("ember-rt", runtimeProfile(RuntimeType.EMBER, none(), none())))
                .onSuccess(v -> Assertions.fail("Expected PF-22: an EMBER runtime cannot be launched over SSH"))
                .onFailure(cause -> assertThat(cause.message()).contains("PF-22").contains("ember-rt"));
        }

        /// Control for the two above: the container runtime is what the SSH path launches.
        @Test
        void validate_sshWithContainerRuntime_isAccepted() {
            var runtime = runtimeProfile(RuntimeType.CONTAINER, some("ghcr.io/pragmaticalabs/aether-node:1.0.0"),
                                         none());
            validate(sshConfigWithRuntime("ctr", runtime))
                .onFailure(cause -> assertThat(cause.message()).doesNotContain("PF-22"));
        }

        private static ClusterBootstrapConfig sshConfigWithRuntime(String runtimeName, RuntimeProfile runtime) {
            var coreRole = roleSubTable(none(), some(List.of("h1", "h2", "h3")), none(), runtimeName);
            var source = sourceProfile(sourceNameOrDefault("ssh-src"), SourceType.SSH, none(), none(), none(), none(),
                                       some("root"), some("/key"), some(22), LoadBalancerMode.NONE,
                                       List.of(), none(), Map.of(),
                                       Map.of(NodeRole.CORE, coreRole), List.of());
            return clusterBootstrapConfig(clusterIdentity("test", "1.0.0").unwrap(),
                                          defaultCoreTopology(), Map.of("ssh-src", source),
                                          Map.of(runtimeName, runtime),
                                          infrastructureConfig(),
                                          defaultOperationsConfig(), java.util.Map.of());
        }

        /// #1090 review SF-3: PF-09 catches a host listed twice INSIDE one SSH source; a host listed
        /// by two SSH sources was deployed twice, the second `docker run` replacing the first. One
        /// host runs one node — refuse it at config load, naming both sources.
        @Test
        void validate_sameHostInTwoSshSources_returnsError() {
            validate(twoSshSources(List.of("10.0.0.1", "10.0.0.2", "10.0.0.3"), List.of("10.0.0.1")))
                .onSuccess(v -> Assertions.fail("Expected PF-27: host 10.0.0.1 is declared by both SSH sources"))
                .onFailure(cause -> assertThat(cause.message()).contains("PF-27")
                                                               .contains("10.0.0.1")
                                                               .contains("'dc'")
                                                               .contains("'lab'"));
        }

        @Test
        void validate_distinctHostsAcrossSshSources_isAccepted() {
            validate(twoSshSources(List.of("10.0.0.1", "10.0.0.2", "10.0.0.3"), List.of("10.0.1.1")))
                .onFailure(cause -> assertThat(cause.message()).doesNotContain("PF-27"));
        }

        private static ClusterBootstrapConfig twoSshSources(List<String> dcHosts, List<String> labHosts) {
            var runtime = runtimeProfile(RuntimeType.CONTAINER, some("ghcr.io/pragmaticalabs/aether-node:1.0.0"),
                                         none());
            return clusterBootstrapConfig(clusterIdentity("test", "1.0.0").unwrap(),
                                          defaultCoreTopology(),
                                          Map.of("dc", sshSource("dc", NodeRole.CORE, dcHosts),
                                                 "lab", sshSource("lab", NodeRole.WORKER, labHosts)),
                                          Map.of("ctr", runtime),
                                          infrastructureConfig(),
                                          defaultOperationsConfig(), java.util.Map.of());
        }

        private static SourceProfile sshSource(String name, NodeRole role, List<String> hosts) {
            return sourceProfile(sourceNameOrDefault(name), SourceType.SSH, none(), none(), none(), none(),
                                 some("root"), some("/key"), some(22), LoadBalancerMode.NONE,
                                 List.of(), none(), Map.of(),
                                 Map.of(role, roleSubTable(none(), some(hosts), none(), "ctr")), List.of());
        }

        @Test
        void validate_dockerWithNonDockerRuntime_returnsError() {
            var runtime = runtimeProfile(RuntimeType.JVM, none(), none());
            var coreRole = roleSubTable(some(3), none(), none(), "jvm-rt");
            var source = sourceProfile(sourceNameOrDefault("local"), SourceType.DOCKER, none(), none(), none(), none(),
                                       none(), none(), none(), LoadBalancerMode.NONE, List.of(),
                                       none(), Map.of(), Map.of(NodeRole.CORE, coreRole), List.of());
            var config = clusterBootstrapConfig(clusterIdentity("test", "1.0.0").unwrap(),
                                                defaultCoreTopology(), Map.of("local", source),
                                                Map.of("jvm-rt", runtime),
                                                infrastructureConfig(),
                                                defaultOperationsConfig(), java.util.Map.of());
            validate(config)
                .onSuccess(v -> Assertions.fail("Expected failure"))
                .onFailure(cause -> assertThat(cause.message()).contains("PF-20"));
        }
    }

    @Nested
    class Warnings {

        @Test
        void warnings_singleSourceCoreMajority_returnsWarning() {
            var result = warnings(validForgeConfig());

            assertThat(result).anyMatch(w -> w.contains("CL-13"));
        }
    }

    /// #1019 — the consensus maximum at the BOOTSTRAP validator.
    ///
    /// Round 1 bounded the consensus tier at `aether cluster init` alone. The round-1 review (S2)
    /// showed what that left: this validator ACCEPTED a hand-written config with a derived core count
    /// of 11, and `[cluster.core] max = 15` besides — so the operator route the ticket itself calls a
    /// working alternative ("writing the config directly … DOES provision five core nodes") had no
    /// ceiling at all. The cap is now a property of the config, not of one command that writes configs.
    ///
    /// Both ends are asserted per rule rather than by "validate fails": `validateDerivedCoreCount` and
    /// `validateCoreMax` are separate checks that this class would otherwise conflate, and a config
    /// with an over-cap derived count also trips REQ-3.3.3 if `max` is left at the default.
    @Nested
    class ConsensusTierMaximum {

        private static ClusterBootstrapConfig configWithCoreCount(int count) {
            var coreRole = roleSubTable(some(count), none(), none(), "ember");
            var source = sourceProfile(sourceNameOrDefault("local"), SourceType.FORGE, none(), none(), none(), none(),
                                       none(), none(), none(), LoadBalancerMode.ELECTED, List.of(),
                                       none(), Map.of(), Map.of(NodeRole.CORE, coreRole), List.of());

            return clusterBootstrapConfig(clusterIdentity("dev-local", "1.0.0").unwrap(),
                                          defaultCoreTopology(), Map.of("local", source), Map.of(),
                                          infrastructureConfig(), defaultOperationsConfig(), java.util.Map.of());
        }

        private static ClusterBootstrapConfig configWithCoreMax(int max) {
            var coreRole = roleSubTable(some(5), none(), none(), "ember");
            var source = sourceProfile(sourceNameOrDefault("local"), SourceType.FORGE, none(), none(), none(), none(),
                                       none(), none(), none(), LoadBalancerMode.ELECTED, List.of(),
                                       none(), Map.of(), Map.of(NodeRole.CORE, coreRole), List.of());

            return clusterBootstrapConfig(clusterIdentity("dev-local", "1.0.0").unwrap(),
                                          coreTopology(some(5), some(max), 1), Map.of("local", source), Map.of(),
                                          infrastructureConfig(), defaultOperationsConfig(), java.util.Map.of());
        }

        private static String messageOf(ClusterBootstrapConfig config) {
            return validate(config).fold(cause -> cause.message(), _ -> "");
        }

        @Test
        void validate_fails_whenDerivedCoreCountExceedsTheMaximum() {
            assertThat(validate(configWithCoreCount(11)).isFailure()).isTrue();
            assertThat(messageOf(configWithCoreCount(11))).contains("CL-04")
                                                          .contains("must be <= 9");
        }

        /// The boundary, both sides. Without this, a cap set one too low or one too high still passes
        /// the test above.
        @Test
        void validate_succeeds_atTheMaximumAndFailsJustAbove() {
            assertThat(validate(configWithCoreCount(9)).isSuccess()).isTrue();
            assertThat(validate(configWithCoreCount(11)).isFailure()).isTrue();
        }

        /// The STRUCTURAL floor stays at 3 here — an existing 3-node cluster must still re-bootstrap.
        /// This is deliberately NOT `CoreWorkerSplit`'s supported minimum of 5, and pinning it stops a
        /// later reader "harmonising" the two.
        @Test
        void validate_succeeds_atTheStructuralFloorOfThree() {
            assertThat(validate(configWithCoreCount(3)).isSuccess()).isTrue();
        }

        @Test
        void validate_fails_whenCoreMaxExceedsTheMaximum() {
            assertThat(validate(configWithCoreMax(15)).isFailure()).isTrue();
            assertThat(messageOf(configWithCoreMax(15))).contains("REQ-3.3.3")
                                                        .contains("must be <= 9");
        }

        @Test
        void validate_succeeds_whenCoreMaxIsAtTheMaximum() {
            assertThat(validate(configWithCoreMax(9)).isSuccess()).isTrue();
        }
    }
}
