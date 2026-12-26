// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.environment.docker;

import java.util.Map;
import java.util.regex.Pattern;

import org.pragmatica.aether.environment.CloudConfig;
import org.pragmatica.aether.environment.CloudSection;
import org.pragmatica.aether.environment.EnvironmentIntegration;
import org.pragmatica.aether.environment.EnvironmentIntegrationFactory;
import org.pragmatica.lang.Functions.Fn1;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Verify;
import org.pragmatica.lang.parse.Number;

import static org.pragmatica.aether.environment.EnvironmentError.SettingUnreadable.settingUnreadable;
import static org.pragmatica.aether.environment.docker.DockerConfig.dockerConfig;
import static org.pragmatica.aether.environment.docker.DockerEnvironmentIntegration.dockerEnvironmentIntegration;


public record DockerEnvironmentIntegrationFactory() implements EnvironmentIntegrationFactory {
    private static final Pattern ENV_REFERENCE = Pattern.compile("\\$\\{env:([A-Za-z_][A-Za-z0-9_]*)}");

    @Override
    public String providerName() {
        return "docker";
    }

    @Override
    public Result<EnvironmentIntegration> create(CloudConfig config) {
        return buildDockerConfig(config).flatMap(DockerEnvironmentIntegration::dockerEnvironmentIntegration)
                                .map(EnvironmentIntegration.class::cast);
    }

    static Result<DockerConfig> buildDockerConfig(CloudConfig config) {
        return buildDockerConfig(config,
                                 name -> Option.option(System.getenv(name)));
    }

    /// `env` supplies the port-base variables; tests pass their own, because a process cannot change its environment.
    static Result<DockerConfig> buildDockerConfig(CloudConfig config, Fn1<Option<String>, String> env) {
        var compute = config.compute();
        var envNetwork = System.getenv("AETHER_DOCKER_NETWORK");
        var networkName = envNetwork != null && !envNetwork.isBlank()
                          ? envNetwork
                          : compute.getOrDefault("network_name", "aether-network");
        var refusal = Option.option(compute.get(org.pragmatica.aether.environment.ClusterIdentityEnv.BACKUP_PATH))
                            .filter(path -> !path.isBlank())
                            .flatMap(path -> org.pragmatica.aether.environment.BackupPathRule.refusal(path, true));

        if (refusal.isPresent()) {
            return org.pragmatica.aether.environment.EnvironmentError.operationNotSupported("[backup] path " + refusal.unwrap())
                                                                     .result();
        }

        var section = CloudSection.compute(config);

        return Result.all(portBase(section, "management_port_base", "AETHER_MGMT_PORT_BASE", env),
                          portBase(section, "app_port_base", "AETHER_APP_PORT_BASE", env),
                          section.intValue("cluster_port"),
                          section.flag("expose_host_ports"))
                     .flatMap((managementPortBase, appPortBase, clusterPort, exposeHostPorts) -> dockerConfig(compute.getOrDefault("image_name",
                                                                                                                                   "aether-node:local"),
                                                                                                              networkName,
                                                                                                              managementPortBase.or(5150),
                                                                                                              appPortBase.or(8070),
                                                                                                              clusterPort.or(6000),
                                                                                                              compute.getOrDefault("socket_path",
                                                                                                                                   "/var/run/docker.sock"),
                                                                                                              compute.getOrDefault("api_key",
                                                                                                                                   ""),
                                                                                                              compute.getOrDefault("docker_gid",
                                                                                                                                   ""),
                                                                                                              exposeHostPorts.or(false)))
                     .map(docker -> docker.withBackupEnv(backupEnvOf(compute))
                                          .withClusterName(clusterNameOf(compute)));
    }

    /// The cluster the provider is scoped to: `cluster_name` of the compute map (the CLI hands it in), else the host's
    /// `AETHER_CLUSTER_NAME` (a node always has it); blank when neither is set.
    private static String clusterNameOf(Map<String, String> compute) {
        return Option.option(compute.get("cluster_name"))
                     .filter(name -> !name.isBlank())
                     .orElse(() -> Option.option(System.getenv("AETHER_CLUSTER_NAME")).filter(name -> !name.isBlank()))
                     .or("");
    }

    /// The leader's effective `[backup]`, handed in as `AETHER_BACKUP_*` entries of the compute map (`Main` writes them).
    private static Map<String, String> backupEnvOf(Map<String, String> compute) {
        return compute.entrySet()
                      .stream()
                      .filter(entry -> org.pragmatica.aether.environment.ClusterIdentityEnv.BACKUP_VARS.contains(entry.getKey()))
                      .collect(java.util.stream.Collectors.toMap(Map.Entry::getKey, Map.Entry::getValue));
    }

    /// Resolve a port-base setting with the following precedence:
    /// 1. Direct env var (highest: it wins over the TOML field, which is then not read).
    /// 2. The number in the compute config map.
    /// 3. None, and the caller applies its default.
    ///
    /// This lets per-cluster docker-compose files set `AETHER_MGMT_PORT_BASE=5150`
    /// (cluster A) vs. `5160` (cluster B) without baking the value into the image's
    /// `aether.toml`, and without forcing every caller to rewrite the TOML overlay.
    private static Result<Option<Integer>> portBase(CloudSection compute,
                                                    String key,
                                                    String variable,
                                                    Fn1<Option<String>, String> env) {
        return env.apply(variable)
                  .filter(Verify.Is::present)
                  .fold(() -> configuredPortBase(compute, key, env),
                        text -> variablePortBase(variable, text));
    }

    private static Result<Option<Integer>> variablePortBase(String variable, String text) {
        return Number.parseInt(text)
                     .mapError(_ -> settingUnreadable(variable + " (environment variable)",
                                                      "a whole number"))
                     .map(Option::some);
    }

    /// The shipped image refers to both variables in its `aether.toml` and starts without them, so an untouched reference to
    /// an unset variable counts as not set here (#4548). Only the two port bases have this exception.
    private static Result<Option<Integer>> configuredPortBase(CloudSection compute,
                                                              String key,
                                                              Fn1<Option<String>, String> env) {
        return compute.text(key)
                      .filter(text -> refersToUnsetVariable(text, env))
                      .fold(() -> compute.intValue(key),
                            _ -> Result.success(Option.none()));
    }

    private static boolean refersToUnsetVariable(String text, Fn1<Option<String>, String> env) {
        var reference = ENV_REFERENCE.matcher(text);

        return reference.matches() && env.apply(reference.group(1))
                                         .filter(Verify.Is::present)
                                         .isEmpty();
    }
}
