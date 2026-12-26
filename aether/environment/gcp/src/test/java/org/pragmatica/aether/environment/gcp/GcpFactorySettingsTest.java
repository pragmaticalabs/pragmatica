// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.environment.gcp;

import java.util.List;
import java.util.Map;

import org.pragmatica.aether.environment.CloudConfig;
import org.pragmatica.aether.environment.EnvironmentIntegration;
import org.pragmatica.lang.Result;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.fail;

/// #4548: a setting that is present and cannot be read refuses the integration, naming the key and never the value.
class GcpFactorySettingsTest {
    private static final String PASTED = "pasted-secret";
    private static final Map<String, String> CREDENTIALS = Map.of("project_id", "p", "zone", "z", "service_account_email", "a@b", "private_key_pem", "pem");

    @Test
    void anUnreadableEndpointPort_isRefused() {
        assertRefused(create(Map.of(), Map.of("neg_name", "neg", "port", PASTED), Map.of()), "[cloud.load_balancer] port", "a whole number");
    }

    @Test
    void aPartlySetEndpointGroup_isRefused_namingTheMissingKey() {
        assertRefused(create(Map.of(), Map.of("neg_name", PASTED), Map.of()), "[cloud.load_balancer]", "missing: port");
        assertRefused(create(Map.of(), Map.of("port", "8090"), Map.of()), "[cloud.load_balancer]", "missing: neg_name");
    }

    @Test
    void aCompleteEndpointGroup_givesABalancer() {
        assertThat(created(create(Map.of(), Map.of("neg_name", "neg", "port", "8090"), Map.of())).loadBalancer().isPresent()).isTrue();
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
        return new GcpEnvironmentIntegrationFactory().create(new CloudConfig("gcp", CREDENTIALS, compute, balancer, discovery, Map.of(), Map.of()));
    }

    private static EnvironmentIntegration created(Result<EnvironmentIntegration> result) {
        return result.onFailure(cause -> fail(cause.message())).unwrap();
    }

    private static void assertRefused(Result<EnvironmentIntegration> result, String... expected) {
        result.onSuccess(_ -> fail("expected a refusal naming " + String.join(", ", expected)))
              .onFailure(cause -> assertThat(cause.message()).contains(expected).doesNotContainIgnoringCase(PASTED));
    }
}
