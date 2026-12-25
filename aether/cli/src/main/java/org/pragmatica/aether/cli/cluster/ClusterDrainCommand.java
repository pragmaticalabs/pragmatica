// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.cli.cluster;

import java.util.List;
import java.util.concurrent.Callable;

import org.pragmatica.aether.cli.DestructiveAction;
import org.pragmatica.aether.cli.ExitCode;
import org.pragmatica.aether.cli.OutputFormatter;
import org.pragmatica.json.JsonMapper;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Result;

import picocli.CommandLine;
import picocli.CommandLine.Command;
import picocli.CommandLine.Mixin;
import picocli.CommandLine.Option;
import picocli.CommandLine.Parameters;
import tools.jackson.databind.JsonNode;

import static org.pragmatica.aether.management.route.ManagementRoute.NODE_DRAIN;
import static org.pragmatica.aether.management.route.ManagementRoute.NODE_LIFECYCLE_GET;


@Command(name = "drain", description = "Drain a node (evacuate slices)")
@SuppressWarnings({"JBCT-RET-01", "JBCT-PAT-01"})
class ClusterDrainCommand implements Callable<Integer> {
    private static final int POLL_INTERVAL_MS = 2000;
    private static final int DEFAULT_TIMEOUT_SECONDS = 120;
    private static final JsonMapper MAPPER = JsonMapper.defaultJsonMapper();

    @Parameters(index = "0", description = "Node ID to drain")
    private String nodeId;

    @Option(names = "--wait", description = "Wait for the drain to complete (membership commits the node's departure)")
    private boolean waitForCompletion;

    @Option(names = "--timeout", description = "Timeout in seconds when waiting (default: 120)")
    private int timeoutSeconds = DEFAULT_TIMEOUT_SECONDS;

    @Option(names = {"--yes", "--force"}, description = "Skip interactive confirmation")
    private boolean skipConfirmation;

    @Option(names = {"--override-floor"}, description = "Override the slice minAvailable floor: proceed even if a hosted slice would fall below it (the cluster raises an operator warning)")
    private boolean overrideFloor;

    @CommandLine.ParentCommand
    private ClusterCommand parent;

    @Mixin
    ClusterTargetMixin clusterTarget = new ClusterTargetMixin();

    @Override
    public Integer call() {
        if (!DestructiveAction.destructiveAction().confirm(skipConfirmation,
                                                           "This will drain node " + nodeId
                                                          + " (evacuate all its slices).")) {
            System.out.println("Aborted.");

            return ExitCode.CANCELLED;
        }

        return clusterTarget.applyOverrides()
                            .flatMap(_ -> ClusterHttpClient.post(NODE_DRAIN,
                                                                 List.of(nodeId),
                                                                 ClusterHttpClient.forceQuery(overrideFloor),
                                                                 "{}"))
                            .flatMap(MAPPER::readTree)
                            .fold(this::onDrainFailed, this::onDrainInitiated);
    }

    private int onDrainInitiated(JsonNode root) {
        var success = root.path("success").asBoolean(false);
        var state = root.path("state").asText("UNKNOWN");
        var message = root.path("message").asText("");

        if (!success) {
            return handleDrainRejection(state, message);
        }

        System.out.printf("Drain initiated for node %s (state: %s)%n", nodeId, state);
        if (waitForCompletion) {
            return pollUntilDrained();
        }

        return ExitCode.SUCCESS;
    }

    /// The wire names of the draining node-reported states: `DRAINING`, and `SETTLED` (a draining node whose
    /// departure push has settled). This module does not depend on the metrics module that owns the enum
    /// (`NodeReportedState`, `isDraining()`); `NodeReportedStateTest` pins the same literal set against the enum.
    static boolean isDrainingState(String state) {
        return state.contains("DRAINING") || state.equals("SETTLED");
    }

    private int handleDrainRejection(String state, String message) {
        if (isDrainingState(state)) {
            System.out.printf("Node already %s: %s%n", state, message);

            return waitForCompletion
                   ? pollUntilDrained()
                   : ExitCode.SUCCESS;
        }

        System.err.printf("Failed to drain: %s%n", message);

        return ExitCode.ERROR;
    }

    /// The routes refuse any node that is not READY with a 409, a draining one included. With `--wait` the node's own
    /// lifecycle state decides: a draining node is waited for like an accepted drain, anything else stays an error.
    private int onDrainFailed(Cause cause) {
        if (waitForCompletion && isConflict(cause) && isDrainingNow()) {
            System.out.printf("Node already draining: %s%n", cause.message());

            return pollUntilDrained();
        }

        return onFailure(cause);
    }

    private static boolean isConflict(Cause cause) {
        return cause instanceof ClusterHttpClient.HttpError.ApiError apiError && apiError.statusCode() == 409;
    }

    private boolean isDrainingNow() {
        return isDrainingState(describeState(ClusterHttpClient.fetch(NODE_LIFECYCLE_GET, List.of(nodeId))));
    }

    @SuppressWarnings("JBCT-SEQ-01")
    private int pollUntilDrained() {
        System.out.printf("Waiting for node %s to finish draining (timeout: %ds)...%n", nodeId, timeoutSeconds);
        var deadline = System.currentTimeMillis() + (long) timeoutSeconds * 1000;

        while (System.currentTimeMillis() < deadline) {
            var lifecycle = ClusterHttpClient.fetch(NODE_LIFECYCLE_GET, List.of(nodeId));

            if (DrainCompletion.isDeparted(lifecycle)) {
                System.out.printf("Node %s has departed (membership committed its departure).%n", nodeId);

                return ExitCode.SUCCESS;
            }

            System.out.printf("  Current state: %s%n", describeState(lifecycle));
            sleepQuietly();
        }

        System.err.printf("Timeout: node %s did not finish draining within %ds.%n", nodeId, timeoutSeconds);

        return ExitCode.TIMEOUT;
    }

    private static String describeState(Result<String> lifecycle) {
        return lifecycle.flatMap(MAPPER::readTree)
                        .map(ClusterDrainCommand::extractState)
                        .or("UNKNOWN");
    }

    private static String extractState(JsonNode node) {
        return node.path("state")
                   .asText("UNKNOWN");
    }

    @SuppressWarnings("JBCT-EX-01")
    private static void sleepQuietly() {
        try {
            Thread.sleep(POLL_INTERVAL_MS);
        } catch (InterruptedException _) {
            Thread.currentThread().interrupt();
        }
    }

    private int onFailure(Cause cause) {
        return OutputFormatter.printError(cause, parent.outputOptions());
    }
}
