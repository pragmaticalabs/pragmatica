// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.cli.cluster;

import java.util.concurrent.Callable;

import org.pragmatica.aether.cli.CliJson;
import org.pragmatica.aether.cli.ExitCode;
import org.pragmatica.aether.cli.OutputFormatter;
import org.pragmatica.lang.Cause;

import picocli.CommandLine;
import picocli.CommandLine.Command;
import picocli.CommandLine.Mixin;

import static org.pragmatica.aether.management.route.ManagementRoute.UPGRADE_STATUS;


@Command(name = "upgrade-status", description = "Show the rolling upgrade run: state, progress, the node being replaced, why it is paused")
@SuppressWarnings("JBCT-RET-01")
class ClusterUpgradeStatusCommand implements Callable<Integer> {
    @CommandLine.ParentCommand
    private ClusterCommand parent;

    @Mixin
    ClusterTargetMixin clusterTarget = new ClusterTargetMixin();

    @Override
    public Integer call() {
        return clusterTarget.applyOverrides()
                            .flatMap(_ -> ClusterHttpClient.fetch(UPGRADE_STATUS))
                            .fold(ClusterUpgradeStatusCommand::onFailure, this::onSuccess);
    }

    private int onSuccess(String json) {
        // On stderr, so a script that parses the answer on stdout reads the same JSON as before.
        CliJson.mapper().readTree(json).option().flatMap(UpgradeRunWait::warning).onPresent(System.err::println);

        return OutputFormatter.printQuery(json, parent.outputOptions());
    }

    private static int onFailure(Cause cause) {
        System.err.println("Error: " + cause.message());

        return ExitCode.ERROR;
    }
}
