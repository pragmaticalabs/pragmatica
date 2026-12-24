// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.cli.cluster;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.stream.Collectors;

import org.pragmatica.aether.cli.ExitCode;
import org.pragmatica.aether.cli.OutputFormatter;
import org.pragmatica.json.JsonMapper;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Verify;
import org.pragmatica.lang.utils.Causes;

import picocli.CommandLine;
import picocli.CommandLine.Command;
import picocli.CommandLine.Mixin;
import picocli.CommandLine.Parameters;
import tools.jackson.databind.JsonNode;

import static org.pragmatica.aether.management.route.ManagementRoute.CLUSTER_CONFIG_APPLY;
import static org.pragmatica.aether.management.route.ManagementRoute.CLUSTER_CONFIG_GET;
import static org.pragmatica.lang.Option.option;
import static org.pragmatica.lang.Result.success;


@Command(name = "apply", description = {"Apply cluster configuration changes (scale-only in this release)", "", "Applies scale changes only: a role's worker/core count going up or down. Rollout of other changes", "(adding, modifying or removing sources or roles) is not available in this release.", "", "With --cluster <name>, the file's [cluster] name is rewritten to <name> before it is applied,", "as 'aether cluster bootstrap --cluster' does, so a cluster bootstrapped under an override accepts its own TOML."})
@SuppressWarnings({"JBCT-RET-01", "JBCT-PAT-01", "JBCT-SEQ-01"})
class ClusterApplyCommand implements Callable<Integer> {
    private static final JsonMapper MAPPER = JsonMapper.defaultJsonMapper();

    @Parameters(index = "0", description = "Path to aether-cluster.toml config file")
    private Path configFile;

    @CommandLine.Option(names = "--dry-run", description = "Show what an apply would do; nothing is stored")
    private boolean dryRun;

    @CommandLine.Option(names = "--yes", description = "Skip confirmation prompt")
    private boolean skipConfirmation;

    @CommandLine.Option(names = "--full-check", description = "Run full network pre-flight checks before apply")
    private boolean fullCheck;

    @CommandLine.ParentCommand
    private ClusterCommand parent;

    @Mixin
    ClusterTargetMixin clusterTarget = new ClusterTargetMixin();

    @Override
    public Integer call() {
        return clusterTarget.applyOverrides()
                            .map(_ -> dispatch())
                            .fold(ClusterApplyCommand::onFailure, v -> v);
    }

    private int dispatch() {
        return readConfigFile().flatMap(this::executeApply)
                             .fold(ClusterApplyCommand::onFailure, v -> v);
    }

    private Result<String> readConfigFile() {
        return Result.lift(() -> Files.readString(configFile)).flatMap(raw -> withClusterNameOverride(raw,
                                                                                                      option(clusterTarget.clusterName())));
    }

    /// #1487 — `--cluster <name>` (from [ClusterTargetMixin]) both selects the target cluster and, mirroring
    /// `aether cluster bootstrap --cluster`, rewrites the TOML's `[cluster] name` to it before the config is sent
    /// (the only path). A cluster bootstrapped with `--cluster X`
    /// persists `X`; `cluster.name` is immutable, so applying the unmodified file (named `Y`) would otherwise be
    /// refused. Without `--cluster` (or with a blank one) the file is used unchanged.
    static Result<String> withClusterNameOverride(String rawToml, Option<String> override) {
        return override.filter(Verify.Is::notBlank)
                       .map(name -> ClusterNameToml.withClusterName(rawToml, name))
                       .or(success(rawToml));
    }

    private Result<Integer> executeApply(String tomlContent) {
        return fetchCurrentVersion().flatMap(version -> sendApplyRequest(tomlContent, version));
    }

    private Result<Long> fetchCurrentVersion() {
        return ClusterHttpClient.fetch(CLUSTER_CONFIG_GET)
                                .flatMap(MAPPER::readTree)
                                .map(node -> node.path("configVersion")
                                                 .asLong(0));
    }

    private Result<Integer> sendApplyRequest(String tomlContent, long expectedVersion) {
        return buildApplyJson(tomlContent, expectedVersion, dryRun).flatMap(jsonBody -> ClusterHttpClient.post(CLUSTER_CONFIG_APPLY,
                                                                                                               jsonBody))
                             .flatMap(this::printResult);
    }

    private Result<Integer> printResult(String json) {
        return MAPPER.readTree(json).map(response -> report(json, response));
    }

    /// #4480: what is printed is the outcome the server reports. A dry run the server did not confirm is a failure: a node
    /// that does not know the request field applies the config.
    private int report(String json, JsonNode response) {
        var outcome = response.path("outcome").asString("");
        var exit = OutputFormatter.printAction(json, parent.outputOptions(), describe(outcome, response));

        return exit == ExitCode.SUCCESS && dryRun && !wroteNothing(outcome)
               ? unconfirmedDryRun()
               : exit;
    }

    private static boolean wroteNothing(String outcome) {
        return outcome.equals("UNCHANGED") || outcome.equals("WOULD_STORE");
    }

    private static String describe(String outcome, JsonNode response) {
        return switch (outcome) {
            case "STORED" -> "Configuration stored as version " + response.path("configVersion").asLong() + ".";
            case "UNCHANGED" -> "Nothing to change: the stored configuration already matches. Nothing was stored.";
            case "WOULD_STORE" -> describeDryRun(response);
            default -> "The server did not report what it did.";
        };
    }

    private static String describeDryRun(JsonNode response) {
        var header = "Dry run: nothing was stored. A real apply would store version " + response.path("toVersion")
                                                                                                .asLong()
                   + ":";

        return response.path("plannedChanges")
                       .valueStream()
                       .map(change -> "  " + change.asString())
                       .collect(Collectors.joining(System.lineSeparator(),
                                                   header + System.lineSeparator(),
                                                   ""));
    }

    private static int unconfirmedDryRun() {
        System.err.println("Error: the server did not confirm a dry run; it may have stored the configuration.");

        return ExitCode.ERROR;
    }

    /// R-WIRE (TS PR0): serialised by `JsonMapper`, so the cluster stores exactly the text read from the file.
    private static Result<String> buildApplyJson(String tomlContent, long expectedVersion, boolean dryRun) {
        return MAPPER.writeAsString(Map.of("tomlContent",
                                           tomlContent,
                                           "expectedVersion",
                                           expectedVersion,
                                           "dryRun",
                                           dryRun));
    }

    private static int onFailure(Cause cause) {
        System.err.println("Error: " + cause.message());

        return ExitCode.ERROR;
    }
}
