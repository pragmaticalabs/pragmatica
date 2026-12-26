// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.environment.hetzner;

import java.util.List;
import java.util.Map;

import org.pragmatica.aether.environment.CloudConfig;
import org.pragmatica.aether.environment.EnvironmentIntegration;
import org.pragmatica.lang.Result;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.fail;

/// #4548: a setting that is present and cannot be read refuses the integration, naming the key and never the value.
class HetznerFactorySettingsTest {
    private static final String PASTED = "pasted-secret";
    private static final Map<String, String> CREDENTIALS = Map.of("api_token", "t");

    @Test
    void anUnreadableIdList_isRefused_notThrown() {
        assertRefused(create(Map.of("ssh_key_ids", "11," + PASTED), Map.of(), Map.of()), "[cloud.compute] ssh_key_ids", "whole numbers separated by commas");
        assertRefused(create(Map.of("network_ids", PASTED), Map.of(), Map.of()), "[cloud.compute] network_ids");
        assertRefused(create(Map.of("firewall_ids", PASTED), Map.of(), Map.of()), "[cloud.compute] firewall_ids");
    }

    @Test
    void unreadableBalancerNumbers_areRefused_notThrown() {
        assertRefused(create(Map.of(), Map.of("load_balancer_id", PASTED, "destination_port", "8090"), Map.of()), "[cloud.load_balancer] load_balancer_id");
        assertRefused(create(Map.of(), Map.of("load_balancer_id", "7", "destination_port", PASTED), Map.of()), "[cloud.load_balancer] destination_port");
    }

    @Test
    void aPartlySetBalancer_isRefused_namingTheMissingKey() {
        assertRefused(create(Map.of(), Map.of("load_balancer_id", "7"), Map.of()), "[cloud.load_balancer]", "missing: destination_port");
        assertRefused(create(Map.of(), Map.of("destination_port", "8090"), Map.of()), "[cloud.load_balancer]", "missing: load_balancer_id");
    }

    @Test
    void readableSettings_giveABalancer() {
        assertThat(created(create(Map.of("ssh_key_ids", "11, 22"),
                                  Map.of("load_balancer_id", "7", "destination_port", "8090"),
                                  Map.of("poll_interval_ms", "15000"))).loadBalancer().isPresent()).isTrue();
    }

    @Test
    void unreadableDiscoverySettings_areRefused() {
        assertRefused(create(Map.of(), Map.of(), Map.of("poll_interval_ms", PASTED)), "[cloud.discovery] poll_interval_ms", "a whole number");
        assertRefused(create(Map.of(), Map.of(), Map.of("cluster_name", "Pasted-secret")), "[cloud.discovery] cluster_name", "a lowercase letter");
    }

    @Test
    void absentAndBlankSettings_keepTheirDefaults() {
        for (var integration : List.of(created(create(Map.of(), Map.of(), Map.of())), created(create(Map.of(), Map.of(), Map.of("poll_interval_ms", "", "cluster_name", " "))))) {
            assertThat(integration.loadBalancer().isPresent()).isFalse();
            assertThat(integration.discovery().isPresent()).isFalse();
        }
    }

    @Test
    void aReadableClusterName_givesDiscovery() {
        assertThat(created(create(Map.of(), Map.of(), Map.of("cluster_name", "prod", "poll_interval_ms", "15000"))).discovery().isPresent()).isTrue();
    }

    private static Result<EnvironmentIntegration> create(Map<String, String> compute, Map<String, String> balancer, Map<String, String> discovery) {
        return new HetznerEnvironmentIntegrationFactory().create(new CloudConfig("hetzner", CREDENTIALS, compute, balancer, discovery, Map.of(), Map.of()));
    }

    private static EnvironmentIntegration created(Result<EnvironmentIntegration> result) {
        return result.onFailure(cause -> fail(cause.message())).unwrap();
    }

    private static void assertRefused(Result<EnvironmentIntegration> result, String... expected) {
        result.onSuccess(_ -> fail("expected a refusal naming " + String.join(", ", expected)))
              .onFailure(cause -> assertThat(cause.message()).contains(expected).doesNotContainIgnoringCase(PASTED));
    }
}
