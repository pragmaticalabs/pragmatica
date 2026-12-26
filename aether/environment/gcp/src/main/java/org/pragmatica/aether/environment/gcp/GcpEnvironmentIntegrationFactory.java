// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.environment.gcp;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.pragmatica.aether.environment.ClusterName;
import org.pragmatica.aether.environment.CloudConfig;
import org.pragmatica.aether.environment.CloudSection;
import org.pragmatica.aether.environment.EnvironmentError;
import org.pragmatica.aether.environment.EnvironmentIntegration;
import org.pragmatica.aether.environment.EnvironmentIntegrationFactory;
import org.pragmatica.cloud.gcp.GcpConfig;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Verify;

import static org.pragmatica.aether.environment.gcp.GcpEnvironmentConfig.gcpEnvironmentConfig;


public record GcpEnvironmentIntegrationFactory() implements EnvironmentIntegrationFactory {
    @Override
    public String providerName() {
        return "gcp";
    }

    @Override
    public Result<EnvironmentIntegration> create(CloudConfig config) {
        return buildEnvironmentConfig(config).flatMap(GcpEnvironmentIntegration::gcpEnvironmentIntegration)
                                     .map(EnvironmentIntegration.class::cast);
    }

    private static Result<GcpEnvironmentConfig> buildEnvironmentConfig(CloudConfig config) {
        return validateCredentials(config.credentials()).flatMap(creds -> buildFromValidated(creds, config));
    }

    private static Result<Map<String, String>> validateCredentials(Map<String, String> creds) {
        var missing = new ArrayList<String>();

        if (blank(creds.get("project_id"))) {
            missing.add("GCP_PROJECT_ID");
        }

        if (blank(creds.get("service_account_email"))) {
            missing.add("GCP_SERVICE_ACCOUNT_EMAIL");
        }

        if (blank(creds.get("private_key_pem"))) {
            missing.add("GCP_PRIVATE_KEY_PEM");
        }

        if (blank(creds.get("zone"))) {
            missing.add("GCP_ZONE");
        }

        if (!missing.isEmpty()) {
            return Result.failure(EnvironmentError.CredentialsMissing.credentialsMissing("gcp", missing).unwrap());
        }

        return Result.success(creds);
    }

    private static boolean blank(String value) {
        return ! Verify.Is.present(value);
    }

    private static Result<GcpEnvironmentConfig> buildFromValidated(Map<String, String> creds, CloudConfig config) {
        var compute = config.compute();
        var gcpConfig = GcpConfig.gcpConfig(creds.get("project_id"),
                                            creds.get("zone"),
                                            creds.get("service_account_email"),
                                            creds.get("private_key_pem"));

        return gcpEnvironmentConfig(gcpConfig,
                                    compute.getOrDefault("machine_type", ""),
                                    compute.getOrDefault("source_image", ""),
                                    compute.getOrDefault("network", ""),
                                    compute.getOrDefault("subnetwork", ""),
                                    compute.getOrDefault("user_data", "")).flatMap(envConfig -> applyLoadBalancer(envConfig,
                                                                                                                  CloudSection.loadBalancer(config)))
                                   .flatMap(envConfig -> applyDiscovery(envConfig,
                                                                        CloudSection.discovery(config)))
                                   .map(envConfig -> applyCertificatePrefix(envConfig,
                                                                            config.security()));
    }

    private static Result<GcpEnvironmentConfig> applyLoadBalancer(GcpEnvironmentConfig envConfig,
                                                                  CloudSection balancer) {
        return Result.all(balancer.allOrNone(List.of("neg_name", "port")),
                          balancer.intValue("port"))
                     .flatMap((_, port) -> withEndpointGroup(envConfig,
                                                             balancer.text("neg_name"),
                                                             port));
    }

    private static Result<GcpEnvironmentConfig> withEndpointGroup(GcpEnvironmentConfig envConfig,
                                                                  Option<String> negName,
                                                                  Option<Integer> port) {
        return Option.all(negName, port)
                     .map(GcpEnvironmentConfig.GcpNegConfig::gcpNegConfig)
                     .fold(() -> Result.success(envConfig),
                           neg -> neg.map(config -> withNetworkEndpointGroup(envConfig, config)));
    }

    private static Result<GcpEnvironmentConfig> applyDiscovery(GcpEnvironmentConfig envConfig, CloudSection discovery) {
        return Result.all(discovery.clusterName(),
                          discovery.longValue("poll_interval_ms"))
                     .map((clusterName, pollInterval) -> withDiscovery(envConfig, clusterName, pollInterval));
    }

    private static GcpEnvironmentConfig withDiscovery(GcpEnvironmentConfig envConfig,
                                                      Option<ClusterName> clusterName,
                                                      Option<Long> pollInterval) {
        var named = clusterName.map(envConfig::withDiscovery).or(envConfig);

        return pollInterval.map(named::withDiscoveryPollInterval)
                           .or(named);
    }

    private static GcpEnvironmentConfig applyCertificatePrefix(GcpEnvironmentConfig envConfig,
                                                               Map<String, String> securityMap) {
        var prefix = securityMap.getOrDefault("certificate_secret_prefix", "");

        return prefix.isEmpty()
               ? envConfig
               : envConfig.withCertificateSecretPrefix(prefix);
    }

    private static GcpEnvironmentConfig withNetworkEndpointGroup(GcpEnvironmentConfig envConfig,
                                                                 GcpEnvironmentConfig.GcpNegConfig negConfig) {
        return new GcpEnvironmentConfig(envConfig.gcpConfig(),
                                        envConfig.machineType(),
                                        envConfig.sourceImage(),
                                        envConfig.network(),
                                        envConfig.subnetwork(),
                                        envConfig.userData(),
                                        Option.some(negConfig),
                                        envConfig.clusterName(),
                                        envConfig.selfInstanceName(),
                                        envConfig.discoveryPollIntervalMs(),
                                        envConfig.certificateSecretPrefix());
    }
}
