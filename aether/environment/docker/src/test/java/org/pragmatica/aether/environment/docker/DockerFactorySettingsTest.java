// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.environment.docker;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import org.pragmatica.aether.config.ConfigLoader;
import org.pragmatica.aether.environment.CloudConfig;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Result;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.fail;

/// #4548: a setting that is present and cannot be read refuses the integration, naming the key or the variable and never the value.
class DockerFactorySettingsTest {
    private static final String PASTED = "pasted-secret";
    private static final String SHIPPED_CONFIG = "aether/docker/aether-node/aether.toml";
    private static final String MANAGEMENT_VARIABLE = "AETHER_MGMT_PORT_BASE";
    private static final String APP_VARIABLE = "AETHER_APP_PORT_BASE";

    @Test
    void unreadablePorts_areRefused() {
        assertRefused(build(Map.of("management_port_base", PASTED), Map.of()), "[cloud.compute] management_port_base", "a whole number");
        assertRefused(build(Map.of("app_port_base", PASTED), Map.of()), "[cloud.compute] app_port_base", "a whole number");
        assertRefused(build(Map.of("cluster_port", PASTED), Map.of()), "[cloud.compute] cluster_port", "a whole number");
    }

    @Test
    void anUnreadableHostPortFlag_isRefused() {
        assertRefused(build(Map.of("expose_host_ports", PASTED), Map.of()), "[cloud.compute] expose_host_ports", "true or false");
        assertThat(built(build(Map.of("expose_host_ports", "TRUE"), Map.of())).exposeHostPorts()).isTrue();
        assertThat(built(build(Map.of("expose_host_ports", "false"), Map.of())).exposeHostPorts()).isFalse();
    }

    @Test
    void anUnreadableVariable_isRefused_namingTheVariable() {
        assertRefused(build(Map.of("management_port_base", "9000"), Map.of(MANAGEMENT_VARIABLE, PASTED)), MANAGEMENT_VARIABLE, "a whole number");
        assertRefused(build(Map.of("app_port_base", "9100"), Map.of(APP_VARIABLE, PASTED)), APP_VARIABLE, "a whole number");
    }

    @Test
    void aReadableVariable_winsOverTheKey_andABlankOneDoesNot() {
        var keys = Map.of("management_port_base", "9000", "app_port_base", "9100");

        assertPorts(built(build(keys, Map.of(MANAGEMENT_VARIABLE, "5160", APP_VARIABLE, "8079"))), 5160, 8079);
        assertPorts(built(build(keys, Map.of(MANAGEMENT_VARIABLE, " ", APP_VARIABLE, ""))), 9000, 9100);
    }

    @Test
    void anUntouchedReferenceToAnUnsetVariable_countsAsNotSet_onlyForThePortBases() {
        assertPorts(built(build(Map.of("management_port_base", "${env:SOME_PORT}", "app_port_base", "${env:OTHER_PORT}"), Map.of())), 5150, 8070);

        assertRefused(build(Map.of("cluster_port", "${env:SOME_PORT}"), Map.of()), "[cloud.compute] cluster_port");
        assertRefused(build(Map.of("expose_host_ports", "${env:SOME_FLAG}"), Map.of()), "[cloud.compute] expose_host_ports");
    }

    @Test
    void anyOtherReferenceText_isRefused_inThePortBases() {
        assertRefused(build(Map.of("management_port_base", "${env:SOME_PORT}"), Map.of("SOME_PORT", PASTED)), "[cloud.compute] management_port_base");

        for (var text : List.of("${env:}", "${env:SOME_PORT", "${env:SOME_PORT}0", "${env:A}${env:B}", "${secrets:SOME_PORT}", "$SOME_PORT")) {
            assertRefused(build(Map.of("management_port_base", text), Map.of()), "[cloud.compute] management_port_base");
            assertRefused(build(Map.of("app_port_base", text), Map.of()), "[cloud.compute] app_port_base");
        }
    }

    @Test
    void absentAndBlankSettings_keepTheirDefaults() {
        var blank = Map.of("management_port_base", "", "app_port_base", " ", "cluster_port", "", "expose_host_ports", " ");

        for (var compute : List.of(Map.<String, String> of(), blank)) {
            var config = built(build(compute, Map.of()));

            assertPorts(config, 5150, 8070);
            assertThat(config.clusterPort()).isEqualTo(6000);
            assertThat(config.exposeHostPorts()).isFalse();
        }
    }

    /// The shipped image refers to both variables and must start without them.
    @Test
    void theShippedConfig_withBothVariablesUnset_getsTheDefaultPorts() {
        assertThat(System.getenv(MANAGEMENT_VARIABLE)).as("this test needs " + MANAGEMENT_VARIABLE + " unset").isNull();
        assertThat(System.getenv(APP_VARIABLE)).as("this test needs " + APP_VARIABLE + " unset").isNull();

        var cloud = shippedCloudConfig();

        assertThat(cloud.compute()).containsEntry("management_port_base", "${env:" + MANAGEMENT_VARIABLE + "}")
                                   .containsEntry("app_port_base", "${env:" + APP_VARIABLE + "}");
        assertPorts(built(DockerEnvironmentIntegrationFactory.buildDockerConfig(cloud)), 5150, 8070);
    }

    private static CloudConfig shippedCloudConfig() {
        return ConfigLoader.load(shippedConfigPath())
                           .onFailure(cause -> fail("the shipped node config did not load: " + cause.message()))
                           .unwrap()
                           .cloud()
                           .unwrap();
    }

    private static Path shippedConfigPath() {
        for (var current = Path.of("").toAbsolutePath(); current != null; current = current.getParent()) {
            if (Files.isRegularFile(current.resolve(SHIPPED_CONFIG))) {
                return current.resolve(SHIPPED_CONFIG);
            }
        }

        throw new AssertionError("repository root not found above " + Path.of("").toAbsolutePath());
    }

    private static Result<DockerConfig> build(Map<String, String> compute, Map<String, String> environment) {
        return DockerEnvironmentIntegrationFactory.buildDockerConfig(new CloudConfig("docker", Map.of(), compute, Map.of(), Map.of(), Map.of(), Map.of()),
                                                                     name -> Option.option(environment.get(name)));
    }

    private static DockerConfig built(Result<DockerConfig> result) {
        return result.onFailure(cause -> fail(cause.message())).unwrap();
    }

    private static void assertPorts(DockerConfig config, int managementPortBase, int appPortBase) {
        assertThat(config.managementPortBase()).isEqualTo(managementPortBase);
        assertThat(config.appPortBase()).isEqualTo(appPortBase);
    }

    private static void assertRefused(Result<DockerConfig> result, String... expected) {
        result.onSuccess(_ -> fail("expected a refusal naming " + String.join(", ", expected)))
              .onFailure(cause -> assertThat(cause.message()).contains(expected).doesNotContain(PASTED, "${", "$SOME"));
    }
}
