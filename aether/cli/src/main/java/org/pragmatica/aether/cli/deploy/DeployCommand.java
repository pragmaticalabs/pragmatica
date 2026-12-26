// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.cli.deploy;

import java.util.List;
import java.util.concurrent.Callable;

import org.pragmatica.aether.cli.AetherCli;
import org.pragmatica.aether.cli.DeploymentWait;
import org.pragmatica.aether.cli.ExitCode;
import org.pragmatica.aether.cli.OutputFormatter;
import org.pragmatica.aether.cli.OutputOptions;
import org.pragmatica.lang.Contract;
import org.pragmatica.lang.Option;

import picocli.CommandLine;
import picocli.CommandLine.Command;
import picocli.CommandLine.Parameters;

import static org.pragmatica.aether.management.route.ManagementRoute.BLUEPRINT_DEPLOY;
import static org.pragmatica.aether.management.route.ManagementRoute.BLUEPRINT_STATUS;
import static org.pragmatica.aether.management.route.ManagementRoute.DEPLOY_COMPLETE;
import static org.pragmatica.aether.management.route.ManagementRoute.DEPLOY_LIST;
import static org.pragmatica.aether.management.route.ManagementRoute.DEPLOY_PROMOTE;
import static org.pragmatica.aether.management.route.ManagementRoute.DEPLOY_ROLLBACK;
import static org.pragmatica.aether.management.route.ManagementRoute.DEPLOY_START;
import static org.pragmatica.aether.management.route.ManagementRoute.DEPLOY_STATUS;
import static org.pragmatica.lang.Option.none;
import static org.pragmatica.lang.Option.option;
import static org.pragmatica.lang.Option.some;


@Command(name = "deploy", description = "Deploy and manage deployments", subcommands = {DeployCommand.ListCommand.class, DeployCommand.StatusCommand.class, DeployCommand.PromoteCommand.class, DeployCommand.RollbackCommand.class, DeployCommand.CompleteCommand.class})
@Contract
public class DeployCommand implements Callable<Integer> {
    private static final int DEFAULT_WAIT_TIMEOUT_SECONDS = 300;
    private static final long WAIT_POLL_INTERVAL_MS = 1000;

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

    @CommandLine.Option(names = "--wait", description = "Wait until the deployment is reported complete: exit 1 if it is reported failed, 7 on timeout; immediate deploys only")
    private boolean waitForCompletion;

    @CommandLine.Option(names = "--timeout", description = "Seconds --wait waits (default 300); requires --wait")
    private Integer timeoutSeconds;

    @CommandLine.Option(names = "--force", description = "Accept re-applying schema versions an operator undid or baselined (refused with 409 otherwise); immediate deploys only")
    private boolean force;

    OutputOptions outputOptions() {
        return parent.outputOptions();
    }

    @Override
    public Integer call() {
        return waitRefusal().map(DeployCommand::refuse)
                          .or(this::deploy);
    }

    /// The wait options are checked before anything is sent.
    private Option<String> waitRefusal() {
        if (!waitForCompletion) {
            return option(timeoutSeconds).map(_ -> "--timeout requires --wait");
        }

        if (canary || blueGreen || rolling) {
            return some("--wait does not apply to --canary, --blue-green or --rolling: every promote is manual,"
                       + " so the rollout never completes on its own");
        }

        if (coordinates == null) {
            return some("--wait requires blueprint coordinates");
        }

        return option(timeoutSeconds).filter(seconds -> seconds <= 0)
                     .map(_ -> "--timeout must be a positive number of seconds");
    }

    private static int refuse(String reason) {
        System.err.println("Error: " + reason);

        return ExitCode.USAGE;
    }

    private int deploy() {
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
        var accepted = OutputFormatter.printQuery(response, parent.outputOptions());

        return accepted == ExitCode.SUCCESS && waitForCompletion
               ? awaitDeployment(response)
               : accepted;
    }

    private int awaitDeployment(String deployResponse) {
        return DeploymentWait.blueprintId(deployResponse)
                             .map(this::awaitBlueprint)
                             .or(DeployCommand::reportUnknownBlueprintId);
    }

    private int awaitBlueprint(String blueprintId) {
        var deadline = System.currentTimeMillis() + option(timeoutSeconds).or(DEFAULT_WAIT_TIMEOUT_SECONDS) * 1000L;

        return DeploymentWait.awaitOutcome(() -> parent.fetch(BLUEPRINT_STATUS, List.of(blueprintId)),
                                           deadline,
                                           WAIT_POLL_INTERVAL_MS);
    }

    private static int reportUnknownBlueprintId() {
        System.err.println("Cannot wait: deploy response did not report a blueprint id.");

        return ExitCode.ERROR;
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
            // The route reads no body, and the node refuses a member it does not declare (#4578), so none is sent.
            option(trafficPercent).onPresent(_ -> System.err.println("Warning: --traffic is ignored; promote follows the stages set at start."));
            var response = deployParent.parent.post(DEPLOY_PROMOTE, List.of(deploymentId), "{}");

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
