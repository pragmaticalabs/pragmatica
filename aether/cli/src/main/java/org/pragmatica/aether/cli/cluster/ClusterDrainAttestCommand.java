// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.cli.cluster;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.function.BiFunction;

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

import static org.pragmatica.aether.management.route.ManagementRoute.NODE_DRAIN_ATTEST;


/// #3413 E5 (owner question Q5): ends the RUNNING drain of ONE node on the operator's statement that the drain's own process runs nowhere. The cluster
/// refuses (nothing ended) while it shows that process live, or cannot tell which process the node runs (for example right after a leader change), and for
/// a node with no open drain. It cannot check the statement: if the process still runs, the next drain may overlap it, and the audit event
/// (`drain-attested`) is the record of who made it. Exit codes: 0 ended, 3 no open drain for the node, 1 any other refusal or failure, 64
/// (`ExitCode.USAGE`, as `cluster clear-unconfirmed` uses for its own argument check) when `--confirm-gone` is missing.
@Command(name = "drain-attest", description = "End the running drain of a node on your statement that the drain's own process runs nowhere")
@SuppressWarnings({"JBCT-RET-01", "JBCT-PAT-01"})
class ClusterDrainAttestCommand implements Callable<Integer> {
    private static final int HTTP_NOT_FOUND = 404;
    private static final JsonMapper MAPPER = JsonMapper.defaultJsonMapper();
    /// The request seam (node id, JSON request body) -> response body; tests replace it, the default is the management route.
    static BiFunction<String, String, Result<String>> requester = ClusterDrainAttestCommand::request;

    @Parameters(index = "0", description = "Node ID whose running drain to end")
    private String nodeId;

    @Option(names = "--confirm-gone", description = "State that the drain's own process of this node runs nowhere (required; the cluster cannot check it and records your name)")
    private boolean confirmGone;

    @CommandLine.ParentCommand
    private ClusterCommand parent;

    @Mixin
    ClusterTargetMixin clusterTarget = new ClusterTargetMixin();

    @Override
    public Integer call() {
        if (!confirmGone) {
            System.err.println("Error: --confirm-gone is required: it states that the drain's own process of the node runs nowhere");

            return ExitCode.USAGE;
        }

        return clusterTarget.applyOverrides()
                            .flatMap(_ -> body())
                            .flatMap(body -> requester.apply(nodeId, body))
                            .fold(this::onFailure, this::onAttested);
    }

    /// The request body the route reads as `AttestRequest(confirmGone)`; the key is the route's contract.
    static Result<String> body() {
        var fields = new LinkedHashMap<String, Object>();

        fields.put("confirmGone", true);

        return MAPPER.writeAsString(fields);
    }

    private static Result<String> request(String node, String body) {
        return ClusterHttpClient.post(NODE_DRAIN_ATTEST, List.of(node), body);
    }

    private int onAttested(String body) {
        System.out.printf("Ended the running drain of node %s on your statement that its process runs nowhere%n", nodeId);

        return ExitCode.SUCCESS;
    }

    private int onFailure(Cause cause) {
        var notFound = cause instanceof ClusterHttpClient.HttpError.ApiError api && api.statusCode() == HTTP_NOT_FOUND;

        return notFound
               ? OutputFormatter.printNotFound(cause.message(), parent.outputOptions())
               : OutputFormatter.printError(cause, parent.outputOptions());
    }
}
