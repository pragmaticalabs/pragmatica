// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.environment.hetzner;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.pragmatica.aether.environment.ClusterName;
import org.pragmatica.aether.environment.CloudConfig;
import org.pragmatica.aether.environment.CloudSection;
import org.pragmatica.aether.environment.EnvironmentError;
import org.pragmatica.aether.environment.EnvironmentIntegration;
import org.pragmatica.aether.environment.EnvironmentIntegrationFactory;
import org.pragmatica.cloud.hetzner.HetznerConfig;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Verify;

import static org.pragmatica.aether.environment.hetzner.HetznerEnvironmentConfig.hetznerEnvironmentConfig;


public record HetznerEnvironmentIntegrationFactory() implements EnvironmentIntegrationFactory {
    @Override
    public String providerName() {
        return "hetzner";
    }

    @Override
    public Result<EnvironmentIntegration> create(CloudConfig config) {
        return buildEnvironmentConfig(config).flatMap(HetznerEnvironmentIntegration::hetznerEnvironmentIntegration)
                                     .map(EnvironmentIntegration.class::cast);
    }

    // #442: no hardcoded instance-type default. An absent server_type stays empty ("unset") and is
    // resolved from the ProvisionSpec's per-role instance type — or fails loud — at provision time.
    // #459: image is symmetric — an absent image stays empty here and the provider resolves the loud
    // hardcoded default (with a WARN) at provision time, so the fallback is operator-visible.
    private static Result<HetznerEnvironmentConfig> buildEnvironmentConfig(CloudConfig config) {
        return validateCredentials(config.credentials()).flatMap(creds -> buildFromValidated(creds, config));
    }

    private static Result<Map<String, String>> validateCredentials(Map<String, String> creds) {
        var missing = new ArrayList<String>();

        if (blank(creds.get("api_token"))) {
            missing.add("HCLOUD_TOKEN");
        }

        if (!missing.isEmpty()) {
            return Result.failure(EnvironmentError.CredentialsMissing.credentialsMissing("hetzner", missing).unwrap());
        }

        return Result.success(creds);
    }

    private static boolean blank(String value) {
        return ! Verify.Is.present(value);
    }

    private static Result<HetznerEnvironmentConfig> buildFromValidated(Map<String, String> creds, CloudConfig config) {
        var compute = config.compute();
        var hetznerConfig = HetznerConfig.hetznerConfig(creds.get("api_token"));
        var ids = CloudSection.compute(config);

        return Result.all(ids.longList("ssh_key_ids"),
                          ids.longList("network_ids"),
                          ids.longList("firewall_ids"))
                     .flatMap((sshKeyIds, networkIds, firewallIds) -> hetznerEnvironmentConfig(hetznerConfig,
                                                                                               nonBlank(compute.get("server_type"),
                                                                                                        ""),
                                                                                               nonBlank(compute.get("image"),
                                                                                                        ""),
                                                                                               compute.getOrDefault("region",
                                                                                                                    ""),
                                                                                               sshKeyIds,
                                                                                               networkIds,
                                                                                               firewallIds,
                                                                                               compute.getOrDefault("user_data",
                                                                                                                    "")))
                     .flatMap(envConfig -> applyLoadBalancer(envConfig,
                                                             CloudSection.loadBalancer(config)))
                     .flatMap(envConfig -> applyDiscovery(envConfig,
                                                          CloudSection.discovery(config)));
    }

    private static Result<HetznerEnvironmentConfig> applyLoadBalancer(HetznerEnvironmentConfig envConfig,
                                                                      CloudSection balancer) {
        return Result.all(balancer.allOrNone(List.of("load_balancer_id", "destination_port")),
                          balancer.longValue("load_balancer_id"),
                          balancer.intValue("destination_port"))
                     .flatMap((_, id, port) -> withBalancer(envConfig, id, port));
    }

    private static Result<HetznerEnvironmentConfig> withBalancer(HetznerEnvironmentConfig envConfig,
                                                                 Option<Long> id,
                                                                 Option<Integer> port) {
        return Option.all(id, port)
                     .map(HetznerEnvironmentConfig.HetznerLbConfig::hetznerLbConfig)
                     .fold(() -> Result.success(envConfig),
                           balancer -> balancer.map(config -> withLoadBalancer(envConfig, config)));
    }

    private static Result<HetznerEnvironmentConfig> applyDiscovery(HetznerEnvironmentConfig envConfig,
                                                                   CloudSection discovery) {
        return Result.all(discovery.clusterName(),
                          discovery.longValue("poll_interval_ms"))
                     .map((clusterName, pollInterval) -> withDiscovery(envConfig, clusterName, pollInterval));
    }

    private static HetznerEnvironmentConfig withDiscovery(HetznerEnvironmentConfig envConfig,
                                                          Option<ClusterName> clusterName,
                                                          Option<Long> pollInterval) {
        var named = clusterName.map(envConfig::withDiscovery).or(envConfig);

        return pollInterval.map(named::withDiscoveryPollInterval)
                           .or(named);
    }

    private static HetznerEnvironmentConfig withLoadBalancer(HetznerEnvironmentConfig envConfig,
                                                             HetznerEnvironmentConfig.HetznerLbConfig lbConfig) {
        return new HetznerEnvironmentConfig(envConfig.hetznerConfig(),
                                            envConfig.serverType(),
                                            envConfig.image(),
                                            envConfig.region(),
                                            envConfig.sshKeyIds(),
                                            envConfig.networkIds(),
                                            envConfig.firewallIds(),
                                            envConfig.userData(),
                                            Option.some(lbConfig),
                                            envConfig.clusterName(),
                                            envConfig.selfServerId(),
                                            envConfig.discoveryPollIntervalMs());
    }

    private static String nonBlank(String value, String fallback) {
        return Verify.Is.present(value)
               ? value
               : fallback;
    }
}
