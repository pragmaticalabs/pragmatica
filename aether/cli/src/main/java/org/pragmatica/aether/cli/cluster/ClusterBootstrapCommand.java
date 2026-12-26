// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.cli.cluster;

import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.function.Function;
import java.util.regex.Pattern;

import org.pragmatica.aether.cli.CliJson;
import org.pragmatica.aether.cli.UnreadableFile;
import org.pragmatica.aether.environment.ClusterName;
import org.pragmatica.aether.cli.ExitCode;
import org.pragmatica.aether.config.cluster.ClusterBootstrapConfig;
import org.pragmatica.aether.config.cluster.ClusterBootstrapConfigParser;
import org.pragmatica.aether.config.cluster.ClusterConfigError;
import org.pragmatica.aether.config.cluster.NodeRole;
import org.pragmatica.aether.config.cluster.RoleSubTable;
import org.pragmatica.aether.config.cluster.SourceProfile;
import org.pragmatica.aether.management.route.ManagementRoute;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Verify;

import picocli.CommandLine;
import picocli.CommandLine.Command;
import picocli.CommandLine.Parameters;

import static org.pragmatica.lang.Option.option;
import static org.pragmatica.lang.Result.success;


@Command(name = "bootstrap", description = {"Bootstrap a new cluster from config file.", "", "Required when the cluster has no static seed members (cluster.static=0) and the cloud", "minimum is at least the quorum size (cloud.min >= quorum): with no static seeds the", "nodes cannot self-form a quorum, so an explicit operator-driven bootstrap is required."})
@SuppressWarnings({"JBCT-RET-01", "JBCT-PAT-01", "JBCT-SEQ-01"})
class ClusterBootstrapCommand implements Callable<Integer> {
    private static final int POLL_INTERVAL_MS = 2000;
    private static final String READY_PHASE = "CONVERGED";
    private static final String CLUSTER_PHASE_FIELD = "state";
    private static final String UNKNOWN = "UNKNOWN";

    @Parameters(index = "0", description = "Path to aether-cluster.toml config file")
    private Path configFile;

    @CommandLine.Option(names = "--yes", description = "Skip confirmation prompt")
    private boolean skipConfirmation;

    @CommandLine.Option(names = "--resume", description = "Resume a failed bootstrap")
    private boolean resume;

    @CommandLine.Option(names = "--full-check", description = "Run full network pre-flight checks before bootstrap")
    private boolean fullCheck;

    @CommandLine.Option(names = "--wait", description = "Wait for cluster to become healthy after bootstrap")
    private boolean waitForCompletion;

    @CommandLine.Option(names = "--timeout", description = "Timeout in seconds for EACH wait stage of --wait: node health, quorum formation and the final cluster"
                                                         + " status. When omitted, node health and quorum formation use [operations.timeouts] from the config"
                                                         + " and the final status wait uses 300.", defaultValue = "300")
    private int timeoutSeconds;

    @CommandLine.Spec
    private CommandLine.Model.CommandSpec spec;

    /// Raw picocli-bound text, deliberately NOT a [ClusterName]: picocli assigns it before any Aether
    /// code runs, and `ClusterBootstrapConfig.withClusterName` re-parses it through `ClusterIdentity`.
    @CommandLine.Option(names = "--cluster", description = "Override [cluster].name from the TOML (CLI > TOML > default)")
    private String clusterNameOverride;

    @CommandLine.Option(names = "--ssh-public-key", description = "Path to operator SSH public key (e.g. ~/.ssh/id_ed25519.pub). "
                                                                + "Overrides [infrastructure.ssh].public_key_file in TOML and the AETHER_SSH_KEY env fallback. "
                                                                + "Required for cloud sources to be SSH-reachable.")
    private String sshPublicKeyPath;

    @CommandLine.Option(names = "--keep-on-failure", description = "Skip automatic cleanup of provisioned VMs and SSH keys when bootstrap fails. "
                                                                 + "Symmetric with 'aether cluster destroy --keep-resources'. "
                                                                 + "Use to preserve resources for SSH-inspection diagnosis; clean up later with "
                                                                 + "'aether cluster destroy --cluster <name> --yes'.")
    private boolean keepOnFailure;

    @CommandLine.ParentCommand
    private ClusterCommand parent;

    @Override
    public Integer call() {
        if (!isOverrideAcceptable()) {
            System.err.println("Invalid --cluster value: '" + clusterNameOverride
                              + "': must match ^[a-z]([a-z0-9-]{0,61}[a-z0-9])?$");

            return ExitCode.USAGE;
        }

        return parseConfig().flatMap(this::applyClusterNameOverride)
                          .flatMap(this::confirmAndBootstrap)
                          .fold(ClusterBootstrapCommand::onFailure, this::onSuccess);
    }

    private boolean isOverrideAcceptable() {
        if (clusterNameOverride == null || clusterNameOverride.isBlank()) {
            return true;
        }

        return ClusterName.PATTERN.matcher(clusterNameOverride).matches();
    }

    private Result<ParsedConfig> applyClusterNameOverride(ParsedConfig parsed) {
        return applyClusterNameOverride(parsed, option(clusterNameOverride));
    }

    /// #1487 — the override reaches BOTH the parsed config and the raw TOML. The raw TOML is what formation
    /// POSTs to `/api/v1/cluster/config` and what CTM later reads the cluster name from, so overriding only
    /// the parsed config left every replacement labelled with the TOML's name. A blank override is absent.
    static Result<ParsedConfig> applyClusterNameOverride(ParsedConfig parsed, Option<String> override) {
        return override.filter(Verify.Is::notBlank)
                       .map(name -> withClusterName(parsed, name))
                       .or(success(parsed));
    }

    private static Result<ParsedConfig> withClusterName(ParsedConfig parsed, String name) {
        return Result.all(parsed.config().withClusterName(name),
                          ClusterNameToml.withClusterName(parsed.rawToml(),
                                                          name))
                     .map(ParsedConfig::new);
    }

    private Result<ParsedConfig> parseConfig() {
        System.out.printf("Reading config from %s...%n", configFile);

        return readFileContent(configFile).flatMap(raw -> parseFromRaw(raw, configFile));
    }

    private static Result<ParsedConfig> parseFromRaw(String raw, Path source) {
        return ConfigReferenceResolver.resolveAll(raw)
                                      .flatMap(ClusterBootstrapConfigParser::parseSubmitted)
                                      .map(config -> new ParsedConfig(config, raw));
    }

    @SuppressWarnings("JBCT-EX-01")
    private static Result<String> readFileContent(Path path) {
        return Result.lift(e -> readFailed(path, e), () -> Files.readString(path));
    }

    /// `detail` names the file and why; the client text names the file only (#2108).
    static ClusterConfigError readFailed(Path path, Throwable failure) {
        return new ClusterConfigError.ParseFailed(UnreadableFile.unreadableFile(path, failure).message(),
                                                  "Failed to read file: " + path);
    }

    private Result<ClusterBootstrapOrchestrator.BootstrapResult> confirmAndBootstrap(ParsedConfig parsed) {
        var config = parsed.config();

        printPlan(config);
        if (!skipConfirmation && !confirmBootstrap(config.cluster().name())) {
            System.out.println("Aborted.");

            return AbortedError.INSTANCE.result();
        }

        return SshKeyResolver.resolveOrFailIfCloud(config, option(sshPublicKeyPath)).flatMap(keys -> invokeBootstrap(parsed,
                                                                                                                     keys));
    }

    private Result<ClusterBootstrapOrchestrator.BootstrapResult> invokeBootstrap(ParsedConfig parsed,
                                                                                 List<SshPublicKey> keys) {
        BootstrapWaitCap.seconds = timeoutGiven()
                                   ? option(timeoutSeconds)
                                   : Option.none();
        try {
            return bootstrapInvoker.invoke(parsed.config(), resume, fullCheck, keys, keepOnFailure, parsed.rawToml());
        } finally {
            BootstrapWaitCap.seconds = Option.none();
        }
    }

    /// Test seam: the orchestrator call, so a test can see exactly which config is handed over (and therefore hashed).
    @FunctionalInterface
    interface BootstrapInvoker {
        Result<ClusterBootstrapOrchestrator.BootstrapResult> invoke(ClusterBootstrapConfig config,
                                                                    boolean resume,
                                                                    boolean fullCheck,
                                                                    List<SshPublicKey> keys,
                                                                    boolean keepOnFailure,
                                                                    String rawToml);
    }

    static volatile BootstrapInvoker bootstrapInvoker = ClusterBootstrapOrchestrator::bootstrap;

    /// `--timeout` given explicitly on a `--wait` bootstrap bounds the formation waits too, not only the final status poll: an operator reads
    /// `--wait --timeout 60` as "give up after 60 seconds", and the formation waits otherwise ran on the config's own 300 s / 600 s. It is a RUNTIME
    /// cap ([BootstrapWaitCap]) and never enters the config: the config is hashed, and a resume with a
    /// different `--timeout` must still match the stored hash.
    boolean timeoutGiven() {
        return waitForCompletion
               && spec != null
               && spec.commandLine()
                      .getParseResult()
                      .hasMatchedOption("--timeout");
    }

    record ParsedConfig(ClusterBootstrapConfig config, String rawToml) {}

    private static void printPlan(ClusterBootstrapConfig config) {
        var cluster = config.cluster();
        var ports = config.operations().ports();

        System.out.println();
        System.out.println("Bootstrap plan:");
        System.out.printf("  Cluster:     %s%n", cluster.name());
        System.out.printf("  Version:     %s%n", cluster.version());
        System.out.printf("  Sources:     %d%n",
                          config.sources().size());
        config.sources().forEach(ClusterBootstrapCommand::printSourceEntry);
        System.out.printf("  Core nodes:  %d (derived)%n", config.derivedCoreCount());
        System.out.printf("  Ports:       cluster=%d, mgmt=%d, app=%d%n",
                          ports.cluster(),
                          ports.management(),
                          ports.appHttp());
        System.out.println();
    }

    private static void printSourceEntry(String name, SourceProfile source) {
        System.out.printf("    %s (%s)%n",
                          name,
                          source.type().value());
        source.roles().forEach(ClusterBootstrapCommand::printRoleEntry);
    }

    private static void printRoleEntry(NodeRole role, RoleSubTable sub) {
        var size = sub.count().or(0) + sub.hosts().map(List::size).or(0);

        System.out.printf("      %s: %d nodes%n", role.value(), size);
    }

    private static boolean confirmBootstrap(ClusterName clusterName) {
        System.out.printf("This will provision cloud instances for cluster '%s'.%n", clusterName);

        return new org.pragmatica.aether.cli.Prompt().confirm("Continue?", false);
    }

    private int onSuccess(ClusterBootstrapOrchestrator.BootstrapResult result) {
        System.out.println("Step 12/12: Done.");
        if (waitForCompletion) {
            return pollUntilHealthy(result);
        }

        return ExitCode.SUCCESS;
    }

    private int pollUntilHealthy(ClusterBootstrapOrchestrator.BootstrapResult result) {
        applyEndpointOverride(result);
        applyApiKeyOverride(result);

        return waitForClusterPhase(ClusterBootstrapCommand::fetchStatusJson,
                                   timeoutSeconds,
                                   POLL_INTERVAL_MS,
                                   System.out,
                                   System.err);
    }

    private static void applyEndpointOverride(ClusterBootstrapOrchestrator.BootstrapResult result) {
        if (result.endpoint() == null || result.endpoint().isBlank()) {
            return;
        }

        ClusterHttpClient.setEndpointOverride(result.endpoint());
    }

    private static void applyApiKeyOverride(ClusterBootstrapOrchestrator.BootstrapResult result) {
        if (result.apiKey() == null || result.apiKey().isBlank()) {
            return;
        }

        ApiKey.apiKey("the bootstrap",
                      result.apiKey())
              .onSuccess(ClusterHttpClient::setApiKeyOverride)
              .onFailure(cause -> System.err.println("Warning: " + cause.message()));
    }

    @SuppressWarnings("JBCT-SEQ-01")
    static int waitForClusterPhase(Function<ManagementRoute, Result<String>> fetcher,
                                   int timeoutSec,
                                   int pollIntervalMs,
                                   PrintStream out,
                                   PrintStream err) {
        out.printf("Waiting for cluster to become healthy (timeout: %ds)...%n", timeoutSec);
        var deadline = System.currentTimeMillis() + (long) timeoutSec * 1000;

        while (System.currentTimeMillis() < deadline) {
            var phase = queryClusterPhase(fetcher);

            if (isReady(phase)) {
                out.println("Cluster is healthy.");

                return ExitCode.SUCCESS;
            }

            out.printf("  Current status: %s%n", phase);
            sleepQuietly(pollIntervalMs);
        }

        err.printf("Timeout: cluster did not become healthy within %ds.%n", timeoutSec);

        return ExitCode.TIMEOUT;
    }

    static boolean isReady(String phase) {
        return READY_PHASE.equalsIgnoreCase(phase);
    }

    static String queryClusterPhase(Function<ManagementRoute, Result<String>> fetcher) {
        return fetcher.apply(ManagementRoute.CLUSTER_STATUS)
                      .flatMap(CliJson.mapper()::readTree)
                      .map(node -> node.path(CLUSTER_PHASE_FIELD)
                                       .asText(UNKNOWN))
                      .or(UNKNOWN);
    }

    private static Result<String> fetchStatusJson(ManagementRoute route) {
        return ClusterHttpClient.fetch(route);
    }

    @SuppressWarnings("JBCT-EX-01")
    private static void sleepQuietly(int intervalMs) {
        try {
            Thread.sleep(intervalMs);
        } catch (InterruptedException _) {
            Thread.currentThread().interrupt();
        }
    }

    /// #521 — an aborted bootstrap exits NON-zero: cancelled (#3942). Exiting 0 told every wrapper script that a cluster had
    /// been provisioned when nothing had been, and it is indistinguishable from success in CI: the
    /// interactive `Continue? [y/N]` prompt reads EOF in a non-interactive shell, so the abort is exactly
    /// the case a script is most likely to hit and least likely to notice.
    private static int onFailure(Cause cause) {
        if (cause instanceof AbortedError) {
            return ExitCode.CANCELLED;
        }

        System.err.println("Error: " + cause.message());
        if (cause instanceof ClusterBootstrapOrchestrator.BootstrapError.BootstrapFailedWithOrphans) {
            return ExitCode.CLEANUP_FAILED;
        }

        return ExitCode.ERROR;
    }

    private enum AbortedError implements Cause {
        INSTANCE;
        @Override
        public String message() {
            return "Bootstrap aborted by user.";
        }
    }
}
