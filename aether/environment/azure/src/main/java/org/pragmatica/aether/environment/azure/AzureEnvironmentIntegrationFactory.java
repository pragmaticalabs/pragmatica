// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.environment.azure;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.pragmatica.aether.environment.ClusterName;
import org.pragmatica.aether.environment.CloudConfig;
import org.pragmatica.aether.environment.CloudSection;
import org.pragmatica.aether.environment.EnvironmentError;
import org.pragmatica.aether.environment.EnvironmentIntegration;
import org.pragmatica.aether.environment.EnvironmentIntegrationFactory;
import org.pragmatica.cloud.azure.AzureConfig;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Verify;

import static org.pragmatica.aether.environment.azure.AzureEnvironmentConfig.azureEnvironmentConfig;


public record AzureEnvironmentIntegrationFactory() implements EnvironmentIntegrationFactory {
    @Override
    public String providerName() {
        return "azure";
    }

    @Override
    public Result<EnvironmentIntegration> create(CloudConfig config) {
        return buildEnvironmentConfig(config).flatMap(AzureEnvironmentIntegration::azureEnvironmentIntegration)
                                     .map(EnvironmentIntegration.class::cast);
    }

    private static Result<AzureEnvironmentConfig> buildEnvironmentConfig(CloudConfig config) {
        return validateCredentials(config.credentials()).flatMap(creds -> buildFromValidated(creds, config));
    }

    private static Result<Map<String, String>> validateCredentials(Map<String, String> creds) {
        var missing = new ArrayList<String>();

        if (blank(creds.get("tenant_id"))) {
            missing.add("AZURE_TENANT_ID");
        }

        if (blank(creds.get("client_id"))) {
            missing.add("AZURE_CLIENT_ID");
        }

        if (blank(creds.get("client_secret"))) {
            missing.add("AZURE_CLIENT_SECRET");
        }

        if (blank(creds.get("subscription_id"))) {
            missing.add("AZURE_SUBSCRIPTION_ID");
        }

        if (blank(creds.get("resource_group"))) {
            missing.add("AZURE_RESOURCE_GROUP");
        }

        if (blank(creds.get("location"))) {
            missing.add("AZURE_LOCATION");
        }

        if (!missing.isEmpty()) {
            return Result.failure(EnvironmentError.CredentialsMissing.credentialsMissing("azure", missing).unwrap());
        }

        return Result.success(creds);
    }

    private static boolean blank(String value) {
        return ! Verify.Is.present(value);
    }

    private static Result<AzureEnvironmentConfig> buildFromValidated(Map<String, String> creds, CloudConfig config) {
        var compute = config.compute();
        var azureConfig = AzureConfig.azureConfig(creds.get("tenant_id"),
                                                  creds.get("client_id"),
                                                  creds.get("client_secret"),
                                                  creds.get("subscription_id"),
                                                  creds.get("resource_group"),
                                                  creds.get("location"));

        return azureEnvironmentConfig(azureConfig,
                                      compute.getOrDefault("vm_size", ""),
                                      compute.getOrDefault("image", ""),
                                      compute.getOrDefault("admin_username", ""),
                                      compute.getOrDefault("ssh_public_key", ""),
                                      compute.getOrDefault("vnet_subnet_id", ""),
                                      compute.getOrDefault("user_data", "")).flatMap(envConfig -> applyLoadBalancer(envConfig,
                                                                                                                    CloudSection.loadBalancer(config)))
                                     .flatMap(envConfig -> applyDiscovery(envConfig,
                                                                          CloudSection.discovery(config)))
                                     .map(envConfig -> applyCertificatePrefix(envConfig,
                                                                              config.security()));
    }

    private static Result<AzureEnvironmentConfig> applyLoadBalancer(AzureEnvironmentConfig envConfig,
                                                                    CloudSection balancer) {
        return balancer.allOrNone(List.of("load_balancer_name", "backend_pool_name", "vnet_id"))
                       .flatMap(_ -> withBalancer(envConfig, balancer));
    }

    private static Result<AzureEnvironmentConfig> withBalancer(AzureEnvironmentConfig envConfig,
                                                               CloudSection balancer) {
        return Option.all(balancer.text("load_balancer_name"),
                          balancer.text("backend_pool_name"),
                          balancer.text("vnet_id"))
                     .map(AzureEnvironmentConfig.AzureLbConfig::azureLbConfig)
                     .fold(() -> Result.success(envConfig),
                           lbConfig -> lbConfig.map(config -> withLoadBalancer(envConfig, config)));
    }

    private static Result<AzureEnvironmentConfig> applyDiscovery(AzureEnvironmentConfig envConfig,
                                                                 CloudSection discovery) {
        return Result.all(discovery.clusterName(),
                          discovery.longValue("poll_interval_ms"))
                     .map((clusterName, pollInterval) -> withDiscovery(envConfig, clusterName, pollInterval));
    }

    private static AzureEnvironmentConfig withDiscovery(AzureEnvironmentConfig envConfig,
                                                        Option<ClusterName> clusterName,
                                                        Option<Long> pollInterval) {
        var named = clusterName.map(envConfig::withDiscovery).or(envConfig);

        return pollInterval.map(named::withDiscoveryPollInterval)
                           .or(named);
    }

    private static AzureEnvironmentConfig applyCertificatePrefix(AzureEnvironmentConfig envConfig,
                                                                 Map<String, String> securityMap) {
        var prefix = securityMap.getOrDefault("certificate_secret_prefix", "");

        return prefix.isEmpty()
               ? envConfig
               : envConfig.withCertificateSecretPrefix(prefix);
    }

    private static AzureEnvironmentConfig withLoadBalancer(AzureEnvironmentConfig envConfig,
                                                           AzureEnvironmentConfig.AzureLbConfig lbConfig) {
        return new AzureEnvironmentConfig(envConfig.azureConfig(),
                                          envConfig.vmSize(),
                                          envConfig.image(),
                                          envConfig.adminUsername(),
                                          envConfig.sshPublicKey(),
                                          envConfig.vnetSubnetId(),
                                          envConfig.userData(),
                                          Option.some(lbConfig),
                                          envConfig.clusterName(),
                                          envConfig.selfVmName(),
                                          envConfig.discoveryPollIntervalMs(),
                                          envConfig.certificateSecretPrefix());
    }
}
