// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.cli.deploy;

import java.util.List;
import java.util.concurrent.Callable;

import org.pragmatica.aether.cli.AetherCli;
import org.pragmatica.aether.cli.ExitCode;
import org.pragmatica.aether.cli.OutputFormatter;
import org.pragmatica.aether.cli.OutputOptions;
import org.pragmatica.lang.Contract;

import picocli.CommandLine;
import picocli.CommandLine.Command;
import picocli.CommandLine.Parameters;

import static org.pragmatica.aether.management.route.ManagementRoute.BLUEPRINT_DEPLOY;
import static org.pragmatica.aether.management.route.ManagementRoute.DEPLOY_COMPLETE;
import static org.pragmatica.aether.management.route.ManagementRoute.DEPLOY_LIST;
import static org.pragmatica.aether.management.route.ManagementRoute.DEPLOY_PROMOTE;
import static org.pragmatica.aether.management.route.ManagementRoute.DEPLOY_ROLLBACK;
import static org.pragmatica.aether.management.route.ManagementRoute.DEPLOY_START;
import static org.pragmatica.aether.management.route.ManagementRoute.DEPLOY_STATUS;


@Command(name = "deploy", description = "Deploy and manage deployments", subcommands = {DeployCommand.ListCommand.class, DeployCommand.StatusCommand.class, DeployCommand.PromoteCommand.class, DeployCommand.RollbackCommand.class, DeployCommand.CompleteCommand.class})
@Contract
public class DeployCommand implements Callable<Integer> {
    @CommandLine.ParentCommand
    private AetherCli parent;

    @Parameters(index = "0", description = "Blueprint coordinates (group:artifact:version)", arity = "0..1")
    private String coordinates;

    @CommandLine.Option(names = "--canary", description = "Use canary deployment strategy")
    private boolean canary;

    @CommandLine.Option(names = "--blue-green", description = "Use blue-green deployment strategy")
    private boolean blueGreen;

    @CommandLine.Option(names = "--rolling", description = "Use rolling deployment strategy")
    private boolean rolling;

    @CommandLine.Option(names = "--traffic", description = "Canary stage percentage (1-100); no effect yet: rollouts do not split traffic", defaultValue = "5")
    private int trafficPercent;

    // Default mirrors SliceSpec.DEFAULT_INSTANCES (#1495); the server refuses fewer than 3.
    @CommandLine.Option(names = {"-n", "--instances"}, description = "Number of instances (at least 3)", defaultValue = "3")
    private int instances;

    @CommandLine.Option(names = "--error-rate", description = "Max error rate threshold (0.0-1.0); stored, not evaluated", defaultValue = "0.01")
    private double errorRate;

    @CommandLine.Option(names = "--latency", description = "Max latency threshold in ms; stored, not evaluated", defaultValue = "500")
    private long latencyMs;

    @CommandLine.Option(names = "--drain-timeout", description = "Blue-green drain timeout in ms; accepted, nothing acts on it", defaultValue = "30000")
    private long drainTimeoutMs;

    @CommandLine.Option(names = "--manual-approval", description = "No effect: every promote is manual")
    private boolean manualApproval;

    @CommandLine.Option(names = "--wait", description = "Wait for deployment to complete")
    private boolean waitForCompletion;

    @CommandLine.Option(names = "--timeout", description = "Wait timeout in seconds", defaultValue = "300")
    private int timeoutSeconds;

    @CommandLine.Option(names = "--force", description = "Accept re-applying schema versions an operator undid or baselined (refused with 409 otherwise); immediate deploys only")
    private boolean force;

    OutputOptions outputOptions() {
        return parent.outputOptions();
    }

    @Override
    public Integer call() {
        if (coordinates == null) {
            CommandLine.usage(this, System.out);

            return ExitCode.SUCCESS;
        }

        parent.announceEndpoint();
        if (canary) {
            return deployWithStrategy("CANARY", buildCanaryBody());
        }

        if (blueGreen) {
            return deployWithStrategy("BLUE_GREEN", buildBlueGreenBody());
        }

        if (rolling) {
            return deployWithStrategy("ROLLING", buildRollingBody());
        }

        return deployImmediate();
    }

    @SuppressWarnings("JBCT-SEQ-01")
    private int deployImmediate() {
        var body = "{\"artifact\":\"" + coordinates + "\"" + (force
                                                              ? ",\"force\":true"
                                                              : "") + "}";
        var response = parent.post(BLUEPRINT_DEPLOY, body);

        return OutputFormatter.printQuery(response, parent.outputOptions());
    }

    @SuppressWarnings("JBCT-SEQ-01")
    private int deployWithStrategy(String strategy, String strategyBody) {
        var body = "{\"blueprint\":\"" + coordinates + "\",\"strategy\":\"" + strategy + "\"," + strategyBody + "}";
        var response = parent.post(DEPLOY_START, body);

        return OutputFormatter.printQuery(response, parent.outputOptions());
    }

    private String buildCanaryBody() {
        return "\"instances\":" + instances
             + ",\"canary\":{\"stages\":[{\"trafficPercent\":" + trafficPercent
             + ",\"observationMinutes\":10}]},\"thresholds\":{\"maxErrorRate\":" + errorRate
             + ",\"maxLatencyMs\":" + latencyMs
             + "}";
    }

    private String buildBlueGreenBody() {
        return "\"instances\":" + instances
             + ",\"blueGreen\":{\"drainTimeoutMs\":" + drainTimeoutMs
             + "},\"thresholds\":{\"maxErrorRate\":" + errorRate
             + ",\"maxLatencyMs\":" + latencyMs
             + "}";
    }

    private String buildRollingBody() {
        return "\"instances\":" + instances
             + ",\"rolling\":{\"requireManualApproval\":" + manualApproval
             + "},\"thresholds\":{\"maxErrorRate\":" + errorRate
             + ",\"maxLatencyMs\":" + latencyMs
             + "}";
    }

    @Command(name = "list", description = "List active deployments")
    static class ListCommand implements Callable<Integer> {
        @CommandLine.ParentCommand
        private DeployCommand deployParent;

        @Override
        public Integer call() {
            var response = deployParent.parent.fetch(DEPLOY_LIST);

            return OutputFormatter.printQuery(response, deployParent.parent.outputOptions());
        }
    }

    @Command(name = "status", description = "Show deployment status")
    static class StatusCommand implements Callable<Integer> {
        @CommandLine.ParentCommand
        private DeployCommand deployParent;

        @Parameters(index = "0", description = "Deployment ID")
        private String deploymentId;

        @Override
        public Integer call() {
            var response = deployParent.parent.fetch(DEPLOY_STATUS, List.of(deploymentId));

            return OutputFormatter.printQuery(response, deployParent.parent.outputOptions());
        }
    }

    @Command(name = "promote", description = "Advance the recorded rollout stage (does not split or switch traffic)")
    static class PromoteCommand implements Callable<Integer> {
        @CommandLine.ParentCommand
        private DeployCommand deployParent;

        @Parameters(index = "0", description = "Deployment ID")
        private String deploymentId;

        @CommandLine.Option(names = "--traffic", description = "Ignored: promote follows the stages set at start")
        private Integer trafficPercent;

        @Override
        public Integer call() {
            var body = trafficPercent != null
                       ? "{\"trafficPercent\":" + trafficPercent + "}"
                       : "{}";
            var response = deployParent.parent.post(DEPLOY_PROMOTE, List.of(deploymentId), body);

            return OutputFormatter.printAction(response,
                                               deployParent.parent.outputOptions(),
                                               "Deployment " + deploymentId + " promoted");
        }
    }

    @Command(name = "rollback", description = "Rollback deployment")
    static class RollbackCommand implements Callable<Integer> {
        @CommandLine.ParentCommand
        private DeployCommand deployParent;

        @Parameters(index = "0", description = "Deployment ID")
        private String deploymentId;

        @Override
        public Integer call() {
            var response = deployParent.parent.post(DEPLOY_ROLLBACK, List.of(deploymentId), "{}");

            return OutputFormatter.printAction(response,
                                               deployParent.parent.outputOptions(),
                                               "Deployment " + deploymentId + " rolled back");
        }
    }

    @Command(name = "complete", description = "Finalize deployment")
    static class CompleteCommand implements Callable<Integer> {
        @CommandLine.ParentCommand
        private DeployCommand deployParent;

        @Parameters(index = "0", description = "Deployment ID")
        private String deploymentId;

        @Override
        public Integer call() {
            var response = deployParent.parent.post(DEPLOY_COMPLETE, List.of(deploymentId), "{}");

            return OutputFormatter.printAction(response,
                                               deployParent.parent.outputOptions(),
                                               "Deployment " + deploymentId + " completed");
        }
    }
}
