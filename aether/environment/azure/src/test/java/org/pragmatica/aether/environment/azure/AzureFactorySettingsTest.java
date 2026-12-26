// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.environment.azure;

import java.util.List;
import java.util.Map;

import org.pragmatica.aether.environment.CloudConfig;
import org.pragmatica.aether.environment.EnvironmentIntegration;
import org.pragmatica.lang.Result;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.fail;

/// #4548: a setting that is present and cannot be read refuses the integration, naming the key and never the value.
class AzureFactorySettingsTest {
    private static final String PASTED = "pasted-secret";
    private static final Map<String, String> CREDENTIALS = Map.of("tenant_id", "t", "client_id", "c", "client_secret", "s",
                                                                  "subscription_id", "sub", "resource_group", "rg", "location", "eastus");
    private static final Map<String, String> BALANCER = Map.of("load_balancer_name", "lb", "backend_pool_name", "pool", "vnet_id", "vnet");

    @Test
    void aPartlySetBalancer_isRefused_namingTheMissingKeys() {
        assertRefused(create(Map.of("load_balancer_name", PASTED), Map.of()), "[cloud.load_balancer]", "missing: backend_pool_name, vnet_id");
        assertRefused(create(Map.of("backend_pool_name", PASTED, "vnet_id", PASTED), Map.of()), "[cloud.load_balancer]", "missing: load_balancer_name");
        assertRefused(create(Map.of("load_balancer_name", PASTED, "backend_pool_name", PASTED, "vnet_id", " "), Map.of()), "[cloud.load_balancer]", "missing: vnet_id");
    }

    @Test
    void readableSettings_giveABalancer() {
        assertThat(created(create(BALANCER, Map.of("poll_interval_ms", "15000", "cluster_name", "prod"))).loadBalancer().isPresent()).isTrue();
    }

    @Test
    void unreadableDiscoverySettings_areRefused() {
        assertRefused(create(Map.of(), Map.of("poll_interval_ms", PASTED)), "[cloud.discovery] poll_interval_ms", "a whole number");
        assertRefused(create(Map.of(), Map.of("cluster_name", "Pasted-secret")), "[cloud.discovery] cluster_name", "a lowercase letter");
        assertRefused(create(Map.of(), Map.of("poll_interval_ms", "${env:PASTED_SECRET_UNSET}")), "[cloud.discovery] poll_interval_ms");
    }

    @Test
    void absentAndBlankSettings_keepTheirDefaults() {
        for (var integration : List.of(created(create(Map.of(), Map.of())), created(create(Map.of("load_balancer_name", "", "vnet_id", " "), Map.of("poll_interval_ms", "", "cluster_name", " "))))) {
            assertThat(integration.loadBalancer().isPresent()).isFalse();
            assertThat(integration.discovery().isPresent()).isFalse();
        }
    }

    @Test
    void aReadableClusterName_givesDiscovery() {
        assertThat(created(create(Map.of(), Map.of("cluster_name", "prod", "poll_interval_ms", "15000"))).discovery().isPresent()).isTrue();
    }

    @Test
    void thePollInterval_isReadFromTheKey_andIsThirtySecondsWithoutIt() {
        assertThat(pollInterval(Map.of())).isEqualTo(30_000L);
        assertThat(pollInterval(Map.of("poll_interval_ms", " "))).isEqualTo(30_000L);
        assertThat(pollInterval(Map.of("poll_interval_ms", "15000"))).isEqualTo(15_000L);
    }

    private static long pollInterval(Map<String, String> discovery) {
        return AzureEnvironmentIntegrationFactory.buildEnvironmentConfig(config(Map.of(), discovery))
                                                 .onFailure(cause -> fail(cause.message()))
                                                 .unwrap()
                                                 .discoveryPollIntervalMs();
    }

    private static CloudConfig config(Map<String, String> balancer, Map<String, String> discovery) {
        return new CloudConfig("azure", CREDENTIALS, Map.of(), balancer, discovery, Map.of(), Map.of());
    }

    private static Result<EnvironmentIntegration> create(Map<String, String> balancer, Map<String, String> discovery) {
        return new AzureEnvironmentIntegrationFactory().create(config(balancer, discovery));
    }

    private static EnvironmentIntegration created(Result<EnvironmentIntegration> result) {
        return result.onFailure(cause -> fail(cause.message())).unwrap();
    }

    private static void assertRefused(Result<EnvironmentIntegration> result, String... expected) {
        result.onSuccess(_ -> fail("expected a refusal naming " + String.join(", ", expected)))
              .onFailure(cause -> assertThat(cause.message()).contains(expected).doesNotContainIgnoringCase("pasted"));
    }
}
