// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.cli.cluster;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.stream.Collectors;

import org.pragmatica.aether.cli.CliJson;
import org.pragmatica.aether.cli.ExitCode;
import org.pragmatica.aether.cli.OutputFormatter;
import org.pragmatica.aether.cli.UnreadableFile;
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
import static org.pragmatica.aether.management.route.ManagementRoute.CLUSTER_CONFIG_PREVIEW;
import static org.pragmatica.lang.Option.none;
import static org.pragmatica.lang.Option.option;
import static org.pragmatica.lang.Option.some;
import static org.pragmatica.lang.Result.success;


@Command(name = "apply", description = {"Apply cluster configuration changes (scale-only in this release)", "", "Applies scale changes only: a role's worker/core count going up or down. Rollout of other changes", "(adding, modifying or removing sources or roles) is not available in this release.", "", "With --cluster <name>, the file's [cluster] name is rewritten to <name> before it is applied,", "as 'aether cluster bootstrap --cluster' does, so a cluster bootstrapped under an override accepts its own TOML."})
@SuppressWarnings({"JBCT-RET-01", "JBCT-PAT-01", "JBCT-SEQ-01"})
class ClusterApplyCommand implements Callable<Integer> {
    @Parameters(index = "0", description = "Path to aether-cluster.toml config file")
    private Path configFile;

    @CommandLine.Option(names = "--dry-run", description = "Ask the server what applying the file would do; nothing is stored")
    private boolean dryRun;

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
        return Result.lift(failure -> UnreadableFile.unreadableFile(configFile, failure),
                           () -> Files.readString(configFile))
                     .flatMap(raw -> withClusterNameOverride(raw,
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
                                .flatMap(ClusterApplyCommand::versionOf)
                                .fold(ClusterApplyCommand::versionWhenNothingIsStored, Result::success);
    }

    private static Result<Long> versionOf(String json) {
        return CliJson.mapper()
                      .readTree(json)
                      .map(node -> node.path("configVersion")
                                       .asLong(0));
    }

    /// The read answers not-found while nothing is stored, and a first apply, or its dry run, goes out as version 0. The
    /// server refuses version 0 over a stored operator configuration. Every other failure ends the command.
    private static Result<Long> versionWhenNothingIsStored(Cause cause) {
        return switch (cause) {
            case ClusterHttpClient.HttpError.ApiError error when error.statusCode() == 404 -> success(0L);
            default -> cause.result();
        };
    }

    /// A dry run is the preview request (#4480) with the body an apply would send, so the server answers for that apply.
    private Result<Integer> sendApplyRequest(String tomlContent, long expectedVersion) {
        return buildApplyJson(tomlContent, expectedVersion).flatMap(this::postRequest)
                             .flatMap(this::printResult);
    }

    private Result<String> postRequest(String jsonBody) {
        return ClusterHttpClient.post(dryRun
                                      ? CLUSTER_CONFIG_PREVIEW
                                      : CLUSTER_CONFIG_APPLY,
                                      jsonBody);
    }

    private Result<Integer> printResult(String json) {
        return CliJson.mapper()
                      .readTree(json)
                      .map(response -> report(json, response));
    }

    private int report(String json, JsonNode response) {
        return describe(response).map(message -> OutputFormatter.printAction(json,
                                                                             parent.outputOptions(),
                                                                             message))
                       .or(() -> reportUnknown(json));
    }

    /// The message comes from the `outcome` the server answered with, never from the flags this command was run with.
    private static Option<String> describe(JsonNode response) {
        return switch (response.path("outcome")
                               .asString("")) {
            case "STORED" -> some("Configuration stored as version " + response.path("configVersion").asLong() + ".");
            case "UNCHANGED" -> some("Nothing to change: the server found no difference from the stored configuration. Nothing was stored.");
            case "WOULD_STORE" -> some(describePreview(response));
            default -> none();
        };
    }

    private static String describePreview(JsonNode response) {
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

    private static int reportUnknown(String json) {
        System.err.println("Error: the server did not report what it did: " + json);

        return ExitCode.ERROR;
    }

    /// R-WIRE (TS PR0): serialised by `JsonMapper`, so the cluster stores exactly the text read from the file.
    private static Result<String> buildApplyJson(String tomlContent, long expectedVersion) {
        return CliJson.mapper().writeAsString(Map.of("tomlContent", tomlContent, "expectedVersion", expectedVersion));
    }

    private static int onFailure(Cause cause) {
        System.err.println("Error: " + cause.message());

        return ExitCode.ERROR;
    }
}
