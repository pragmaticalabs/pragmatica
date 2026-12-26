// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.environment.aws;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

import org.pragmatica.aether.environment.ClusterName;
import org.pragmatica.aether.environment.CloudConfig;
import org.pragmatica.aether.environment.CloudSection;
import org.pragmatica.aether.environment.EnvironmentError;
import org.pragmatica.aether.environment.EnvironmentIntegration;
import org.pragmatica.aether.environment.EnvironmentIntegrationFactory;
import org.pragmatica.cloud.aws.AwsConfig;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Verify;

import static org.pragmatica.aether.environment.aws.AwsEnvironmentConfig.AwsLbConfig.awsLbConfig;
import static org.pragmatica.aether.environment.aws.AwsEnvironmentConfig.awsEnvironmentConfig;
import static org.pragmatica.lang.Option.option;


public record AwsEnvironmentIntegrationFactory() implements EnvironmentIntegrationFactory {
    @Override
    public String providerName() {
        return "aws";
    }

    @Override
    public Result<EnvironmentIntegration> create(CloudConfig config) {
        return buildEnvironmentConfig(config).flatMap(AwsEnvironmentIntegration::awsEnvironmentIntegration)
                                     .map(EnvironmentIntegration.class::cast);
    }

    private static Result<AwsEnvironmentConfig> buildEnvironmentConfig(CloudConfig config) {
        return validateCredentials(config.credentials()).flatMap(creds -> buildFromValidated(creds, config));
    }

    private static Result<Map<String, String>> validateCredentials(Map<String, String> creds) {
        var missing = new ArrayList<String>();

        if (blank(creds.get("access_key_id"))) {
            missing.add("AWS_ACCESS_KEY_ID");
        }

        if (blank(creds.get("secret_access_key"))) {
            missing.add("AWS_SECRET_ACCESS_KEY");
        }

        if (blank(creds.get("region"))) {
            missing.add("AWS_REGION");
        }

        if (!missing.isEmpty()) {
            return Result.failure(EnvironmentError.CredentialsMissing.credentialsMissing("aws", missing).unwrap());
        }

        return Result.success(creds);
    }

    private static boolean blank(String value) {
        return ! Verify.Is.present(value);
    }

    private static Result<AwsEnvironmentConfig> buildFromValidated(Map<String, String> creds, CloudConfig config) {
        var compute = config.compute();
        var awsConfig = AwsConfig.awsConfig(creds.get("access_key_id"),
                                            creds.get("secret_access_key"),
                                            creds.get("region"));

        return awsEnvironmentConfig(awsConfig,
                                    compute.getOrDefault("ami_id", ""),
                                    compute.getOrDefault("instance_type", ""),
                                    option(compute.get("key_name")),
                                    parseStringList(compute.getOrDefault("security_group_ids", "")),
                                    compute.getOrDefault("subnet_id", ""),
                                    compute.getOrDefault("user_data", "")).flatMap(envConfig -> applyLoadBalancer(envConfig,
                                                                                                                  CloudSection.loadBalancer(config)))
                                   .flatMap(envConfig -> applyDiscovery(envConfig,
                                                                        CloudSection.discovery(config)))
                                   .map(envConfig -> applyCertificatePrefix(envConfig,
                                                                            config.security()));
    }

    private static Result<AwsEnvironmentConfig> applyLoadBalancer(AwsEnvironmentConfig envConfig,
                                                                  CloudSection balancer) {
        return balancer.text("target_group_arn")
                       .fold(() -> Result.success(envConfig),
                             arn -> awsLbConfig(arn).map(lb -> withLoadBalancer(envConfig, lb)));
    }

    private static Result<AwsEnvironmentConfig> applyDiscovery(AwsEnvironmentConfig envConfig, CloudSection discovery) {
        return Result.all(discovery.clusterName(),
                          discovery.longValue("poll_interval_ms"))
                     .map((clusterName, pollInterval) -> withDiscovery(envConfig, clusterName, pollInterval));
    }

    private static AwsEnvironmentConfig withDiscovery(AwsEnvironmentConfig envConfig,
                                                      Option<ClusterName> clusterName,
                                                      Option<Long> pollInterval) {
        var named = clusterName.map(envConfig::withDiscovery).or(envConfig);

        return pollInterval.map(named::withDiscoveryPollInterval)
                           .or(named);
    }

    private static AwsEnvironmentConfig applyCertificatePrefix(AwsEnvironmentConfig envConfig,
                                                               Map<String, String> securityMap) {
        var prefix = securityMap.getOrDefault("certificate_secret_prefix", "");

        return prefix.isEmpty()
               ? envConfig
               : envConfig.withCertificateSecretPrefix(prefix);
    }

    private static AwsEnvironmentConfig withLoadBalancer(AwsEnvironmentConfig envConfig,
                                                         AwsEnvironmentConfig.AwsLbConfig lbConfig) {
        return new AwsEnvironmentConfig(envConfig.awsConfig(),
                                        envConfig.amiId(),
                                        envConfig.instanceType(),
                                        envConfig.keyName(),
                                        envConfig.securityGroupIds(),
                                        envConfig.subnetId(),
                                        envConfig.userData(),
                                        Option.some(lbConfig),
                                        envConfig.clusterName(),
                                        envConfig.discoveryPollIntervalMs(),
                                        envConfig.certificateSecretPrefix());
    }

    private static List<String> parseStringList(String value) {
        if (value.isEmpty()) {
            return List.of();
        }

        return Arrays.stream(value.split(","))
                     .map(String::trim)
                     .filter(s -> !s.isEmpty())
                     .toList();
    }
}
