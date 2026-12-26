// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.cli.cluster;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.function.BiFunction;

import org.pragmatica.aether.cli.CliJson;
import org.pragmatica.aether.cli.ExitCode;
import org.pragmatica.aether.cli.OutputFormatter;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Result;

import picocli.CommandLine;
import picocli.CommandLine.Command;
import picocli.CommandLine.Mixin;
import picocli.CommandLine.Option;
import picocli.CommandLine.Parameters;
import tools.jackson.databind.JsonNode;

import static org.pragmatica.aether.management.route.ManagementRoute.NODE_MACHINE_DELETE;


/// Deletes the machine of ONE node that is no longer a member. The leader refuses (the provider is not asked) while the node is a member, shows life or has
/// an open drain; `--confirm-data-loss` confirms and overrides none of that. Exit codes: 0 deleted, or asked and not shown gone yet (the output says
/// which), 3 no machine on record for the node, 1 any other refusal or failure, `ExitCode.USAGE` when `--confirm-data-loss` is missing.
@Command(name = "delete-machine", description = "Delete the machine of a node that is no longer a member of the cluster")
@SuppressWarnings({"JBCT-RET-01", "JBCT-PAT-01"})
class ClusterDeleteMachineCommand implements Callable<Integer> {
    private static final int HTTP_NOT_FOUND = 404;
    private static final String DELETED = "DELETED";
    /// The request seam (node id, JSON request body) -> response body; tests replace it, the default is the management route.
    static BiFunction<String, String, Result<String>> requester = ClusterDeleteMachineCommand::request;

    @Parameters(index = "0", description = "Node ID whose machine to delete")
    private String nodeId;

    @Option(names = "--confirm-data-loss", description = "Confirm that the disk of the machine is deleted with it (required; it overrides no refusal)")
    private boolean confirmDataLoss;

    @CommandLine.ParentCommand
    private ClusterCommand parent;

    @Mixin
    ClusterTargetMixin clusterTarget = new ClusterTargetMixin();

    @Override
    public Integer call() {
        if (!confirmDataLoss) {
            System.err.println("Error: --confirm-data-loss is required: the disk of the machine is deleted with it");

            return ExitCode.USAGE;
        }

        return clusterTarget.applyOverrides()
                            .flatMap(_ -> body())
                            .flatMap(body -> requester.apply(nodeId, body))
                            .flatMap(CliJson.mapper()::readTree)
                            .fold(this::onFailure, this::onAnswered);
    }

    /// The request body the route reads as `DeleteRequest(confirmDataLoss)`; the key is the route's contract.
    static Result<String> body() {
        var fields = new LinkedHashMap<String, Object>();

        fields.put("confirmDataLoss", true);

        return CliJson.mapper().writeAsString(fields);
    }

    private static Result<String> request(String node, String body) {
        return ClusterHttpClient.post(NODE_MACHINE_DELETE, List.of(node), body);
    }

    private int onAnswered(JsonNode answer) {
        System.out.printf(DELETED.equals(answer.path("state").asText(""))
                          ? "Deleted the machine of node %s%n"
                          : "Asked the provider to delete the machine of node %s; it does not show it gone yet. Repeat the command to finish%n",
                          nodeId);

        return ExitCode.SUCCESS;
    }

    private int onFailure(Cause cause) {
        var notFound = cause instanceof ClusterHttpClient.HttpError.ApiError api && api.statusCode() == HTTP_NOT_FOUND;

        return notFound
               ? OutputFormatter.printNotFound(cause.message(), parent.outputOptions())
               : OutputFormatter.printError(cause, parent.outputOptions());
    }
}
