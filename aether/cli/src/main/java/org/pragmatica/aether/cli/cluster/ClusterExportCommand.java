// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.cli.cluster;

import java.time.Instant;
import java.util.concurrent.Callable;

import org.pragmatica.aether.cli.CliJson;
import org.pragmatica.aether.cli.ExitCode;
import org.pragmatica.aether.cli.OutputFormat;
import org.pragmatica.aether.cli.OutputFormatter;
import org.pragmatica.aether.cli.OutputOptions;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Contract;
import org.pragmatica.lang.Functions.Fn1;
import org.pragmatica.lang.utils.Causes;

import picocli.CommandLine;
import picocli.CommandLine.Command;
import picocli.CommandLine.Mixin;
import picocli.CommandLine.Option;
import tools.jackson.databind.JsonNode;

import static org.pragmatica.aether.management.route.ManagementRoute.CLUSTER_CONFIG_TEXT_GET;
import static org.pragmatica.aether.management.route.ManagementRoute.CLUSTER_STATUS;


@Command(name = "export", description = "Export cluster configuration, needs an ADMIN key (default: TOML body; --format json emits the JSON envelope)")
@SuppressWarnings("JBCT-RET-01")
class ClusterExportCommand implements Callable<Integer> {
    @Option(names = "--with-status", description = "Include runtime state as comments (TOML output only)")
    private boolean withStatus;

    @CommandLine.ParentCommand
    private ClusterCommand parent;

    @Mixin
    ClusterTargetMixin clusterTarget = new ClusterTargetMixin();

    @Override
    public Integer call() {
        return clusterTarget.applyOverrides()
                            .flatMap(_ -> ClusterHttpClient.fetch(CLUSTER_CONFIG_TEXT_GET))
                            .mapError(ClusterExportCommand::namingTheMissingRole)
                            .fold(ClusterExportCommand::onFailure, this::dispatchByFormat);
    }

    /// Format dispatcher — `--format json` (or `--field <path>`) routes the raw response
    /// through `OutputFormatter.printQuery` so the JSON envelope (with `tomlContent`,
    /// `clusterName`, `configVersion`, `coreCount`) is emitted unchanged. Any other format
    /// preserves the legacy behaviour of emitting the embedded TOML body.
    private int dispatchByFormat(String response) {
        return shouldEmitTomlBody(parent.outputOptions())
               ? renderTomlBody(response, withStatus)
               : OutputFormatter.printQuery(response, parent.outputOptions());
    }

    /// Visible for testing — predicate isolating the format routing decision.
    static boolean shouldEmitTomlBody(OutputOptions options) {
        return options.format() == OutputFormat.TABLE;
    }

    /// Visible for testing — renders the embedded TOML body (with optional
    /// status header) without touching network state.
    static int renderTomlBody(String response, boolean withStatus) {
        return CliJson.mapper()
                      .readTree(response)
                      .fold(ClusterExportCommand::onFailure,
                            root -> onSuccess(root, withStatus));
    }

    private static int onSuccess(JsonNode root, boolean withStatus) {
        var tomlContent = root.path("tomlContent").asText("");

        if (withStatus) {
            printStatusHeader(root);
        }

        System.out.println(tomlContent);

        return ExitCode.SUCCESS;
    }

    private static void printStatusHeader(JsonNode root) {
        var clusterName = root.path("clusterName").asText("unknown");
        var configVersion = root.path("configVersion").asText("?");
        var coreCount = root.path("coreCount").asText("?");

        System.out.printf("# --- Exported from cluster \"%s\" at %s ---%n", clusterName, Instant.now());
        System.out.printf("# Config version: %s%n", configVersion);
        System.out.printf("# Core count: %s%n", coreCount);
        enrichWithLiveStatus();
        System.out.println();
    }

    @Contract
    private static void enrichWithLiveStatus() {
        ClusterHttpClient.fetch(CLUSTER_STATUS)
                         .flatMap(CliJson.mapper()::readTree)
                         .onSuccess(ClusterExportCommand::printLiveStatusComments)
                         .onFailure(cause -> System.out.println(liveStatusUnavailable(cause)));
    }

    /// Visible for testing: one comment line whatever the cause holds, because the output is read back as TOML.
    static String liveStatusUnavailable(Cause cause) {
        return "# Live status unavailable: " + cause.message()
                                                    .replaceAll("\\R", " ");
    }

    private static void printLiveStatusComments(JsonNode status) {
        var actualCount = status.path("actualCoreCount").asText("?");
        var desiredCount = status.path("desiredCoreCount").asText("?");
        var leader = status.path("leaderId").asText("none");
        var certExpires = status.path("certificateExpiresAt").asText("N/A");

        System.out.printf("# Actual core nodes: %s/%s%n", actualCount, desiredCount);
        System.out.printf("# Leader: %s%n", leader);
        System.out.printf("# Certificate expires: %s%n", certExpires);
    }

    /// Visible for testing — a refused key (401 or 403) is reported as the role the command needs.
    static Cause namingTheMissingRole(Cause cause) {
        return cause instanceof ClusterHttpClient.HttpError.ApiError error && (error.statusCode() == 401 || error.statusCode() == 403)
               ? ExportError.AdminKeyNeeded.adminKeyNeeded(cause)
               : cause;
    }

    sealed interface ExportError extends Cause {
        @SuppressWarnings("JBCT-CAUSE-04")
        record AdminKeyNeeded(Cause origin, String message) implements ExportError, Cause.Wrapped {
            static final Fn1<AdminKeyNeeded, Cause> FACTORY = Causes.forOneValue("the configuration text needs an ADMIN key",
                                                                                 AdminKeyNeeded::new);

            static AdminKeyNeeded adminKeyNeeded(Cause origin) {
                return FACTORY.apply(origin);
            }
        }
    }

    private static int onFailure(Cause cause) {
        System.err.println("Error: " + cause.message());

        return ExitCode.ERROR;
    }
}
