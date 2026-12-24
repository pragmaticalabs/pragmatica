// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.cli.cluster;

import java.util.concurrent.Callable;
import java.util.function.Supplier;

import org.pragmatica.aether.cli.ExitCode;
import org.pragmatica.aether.cli.OutputFormatter;
import org.pragmatica.aether.config.cluster.ClusterUpgradeToml;
import org.pragmatica.aether.environment.ClusterName;
import org.pragmatica.json.JsonMapper;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Contract;
import org.pragmatica.lang.Result;

import picocli.CommandLine;
import picocli.CommandLine.Command;
import picocli.CommandLine.Mixin;
import picocli.CommandLine.Option;
import tools.jackson.databind.JsonNode;

import static org.pragmatica.aether.management.route.ManagementRoute.CLUSTER_CONFIG_GET;
import static org.pragmatica.aether.management.route.ManagementRoute.CLUSTER_TOPOLOGY;
import static org.pragmatica.aether.management.route.ManagementRoute.CLUSTER_UPGRADE;
import static org.pragmatica.aether.management.route.ManagementRoute.UPGRADE_STATUS;


@Command(name = "upgrade", description = "Upgrade cluster to a target version: every node is replaced, one at a time, by a node running it (see also upgrade-status, upgrade-pause, upgrade-resume, upgrade-abort)")
@SuppressWarnings({"JBCT-RET-01", "JBCT-PAT-01", "JBCT-SEQ-01"})
class ClusterUpgradeCommand implements Callable<Integer> {
    private static final JsonMapper MAPPER = JsonMapper.defaultJsonMapper();
    private static final String ATTACHED = "ATTACHED";
    private static final String ATTACHED_PAUSED = "ATTACHED_PAUSED";

    @Option(names = "--version", required = true, description = "Target version (e.g., 0.26.0)")
    private String targetVersion;

    @Option(names = "--wait", description = "Wait until the rolling upgrade run ends (exit 0 completed; 1 aborted or paused, 2 timed out)")
    private boolean wait;

    @Option(names = "--wait-timeout-minutes", description = "With --wait: how long to wait (default 180)", defaultValue = "180")
    private long waitTimeoutMinutes;

    @CommandLine.ParentCommand
    private ClusterCommand parent;

    @Mixin
    ClusterTargetMixin clusterTarget = new ClusterTargetMixin();

    @Override
    public Integer call() {
        return clusterTarget.applyOverrides()
                            .flatMap(_ -> validateVersion())
                            .flatMap(this::fetchCurrentConfig)
                            .flatMap(this::initiateUpgrade)
                            .fold(ClusterUpgradeCommand::onFailure, this::onInitiated);
    }

    private Result<String> validateVersion() {
        return validate(targetVersion);
    }

    /// Package-private so a test pins which versions the command accepts (#1543 F2: SemVer with a pre-release, as our own releases are).
    static Result<String> validate(String version) {
        if (!ClusterUpgradeToml.isUpgradeVersion(version)) {
            return new UpgradeError.InvalidVersion(version).result();
        }

        return Result.success(version);
    }

    private Result<JsonNode> fetchCurrentConfig(String version) {
        return ClusterHttpClient.fetch(CLUSTER_CONFIG_GET).flatMap(MAPPER::readTree);
    }

    /// A target equal to the stored version does not mean there is nothing to do: a refused start leaves the version stored with no run,
    /// and a node may have been left behind. Only the server knows what is owed, so the request always goes to it (#3454).
    Result<String> initiateUpgrade(JsonNode config) {
        var posted = ClusterHttpClient.post(CLUSTER_UPGRADE,
                                            buildUpgradeJson(targetVersion,
                                                             config.path("configVersion").asLong(0)));

        return targetVersion.equals(config.path("version").asText("unknown"))
               ? posted.mapError(this::asAlreadyAtVersion)
               : posted;
    }

    /// The server's "already at version" refusal is the no-op answer. The CLI cannot depend on `aether/node`, so the wording is spelled
    /// twice; `ClusterConfigRoutesUpgradeFenceTest` pins the server's.
    private Cause asAlreadyAtVersion(Cause refusal) {
        var wording = "already at version " + targetVersion;

        return refusal instanceof ClusterHttpClient.HttpError.ApiError error && error.statusCode() == 409 && error.body()
                                                                                                                  .contains(wording)
               ? new UpgradeError.AlreadyAtVersion(targetVersion)
               : refusal;
    }

    /// Field names here MUST match `ManagementApiResponses.UpgradeRequest`; the CLI cannot depend on
    /// `aether/node`, so the contract is spelled twice and `ClusterUpgradeCommandTest` /
    /// `UpgradeRequestContractTest` pin the two spellings to the same names. `expectedVersion` is the
    /// `configVersion` read from the same `GET /cluster/config` that supplied the current version (#1424).
    static String buildUpgradeJson(String targetVersion, long expectedVersion) {
        return "{\"targetVersion\":\"" + targetVersion + "\",\"expectedVersion\":" + expectedVersion + "}";
    }

    private int onInitiated(String json) {
        var status = answeredStatus(json);
        var printed = OutputFormatter.printAction(json, parent.outputOptions(), actionMessage(status));

        if (!wait && ATTACHED_PAUSED.equals(status)) {
            System.err.println("The upgrade run is paused and this command did not resume it: see `aether cluster upgrade-status` for the reason, then `aether cluster upgrade-resume` (or `upgrade-abort`).");
        }

        return wait && printed == ExitCode.SUCCESS
               ? awaitRun()
               : printed;
    }

    /// `ATTACHED` and `ATTACHED_PAUSED` are the server's words for a run that was already live; `ClusterConfigRoutesUpgradeRunTest` pins them.
    private static String answeredStatus(String json) {
        return MAPPER.readTree(json)
                     .map(answer -> answer.path("status")
                                          .asText(""))
                     .or("");
    }

    private String actionMessage(String status) {
        return ATTACHED.equals(status) || ATTACHED_PAUSED.equals(status)
               ? "Attached to the upgrade run to " + targetVersion + " that is already live."
               : "Upgrade initiated.";
    }

    private int awaitRun() {
        return awaitRun(waitTimeoutMinutes * 60_000L);
    }

    /// Package-private so a test drives the real wiring (endpoint in force, topology, failover) with a short bound.
    int awaitRun(long boundMs) {
        var outcome = UpgradeRunWait.await(statusPoll(),
                                           System::currentTimeMillis,
                                           ClusterUpgradeCommand::sleep,
                                           boundMs,
                                           5_000L,
                                           System.out::println);

        return exitFor(outcome);
    }

    /// The run replaces every node, the one polled included, so the poll follows the live membership once the endpoint stops
    /// answering (#1543 F2). The credential stays what the endpoint in force had: the candidates are the cluster's own members.
    private static Supplier<Result<String>> statusPoll() {
        var override = ClusterHttpClient.ENDPOINT_OVERRIDE.get();
        var fromContext = ClusterHttpClient.ENDPOINT_FROM_CONTEXT.get() || override == null || override.isBlank();

        // The cluster this run belongs to, as the endpoint in force names it; unnamed or unanswered, no member is followed.
        var cluster = DestroyRequests.servedName()
                                     .flatMap(ClusterName::clusterName);

        return ClusterHttpClient.resolveEndpoint().<Supplier<Result<String>>> fold(_ -> () -> ClusterHttpClient.fetch(UPGRADE_STATUS),
                                                                                   primary -> UpgradeStatusPoll.upgradeStatusPoll(primary,
                                                                                                                                  () -> ClusterHttpClient.fetch(UPGRADE_STATUS),
                                                                                                                                  () -> ClusterHttpClient.fetch(CLUSTER_TOPOLOGY),
                                                                                                                                  () -> cluster.flatMap(DestroyRequests::requireServes),
                                                                                                                                  endpoint -> switchEndpoint(endpoint,
                                                                                                                                                             fromContext),
                                                                                                                                  System.out::println));
    }

    @Contract
    private static void switchEndpoint(String endpoint, boolean fromContext) {
        ClusterHttpClient.setEndpointOverride(endpoint);
        ClusterHttpClient.ENDPOINT_FROM_CONTEXT.set(fromContext);
    }

    static int exitFor(UpgradeRunWait outcome) {
        return switch (outcome) {
            case UpgradeRunWait.Completed completed -> {
                if (completed.unseen().isEmpty()) {
                    System.out.println("Upgrade to " + completed.targetVersion() + " completed: every node in the leader's view reports it.");
                } else {
                    System.err.println(UpgradeRunWait.unseenWarning(completed));
                }

                yield ExitCode.SUCCESS;
            }
            case UpgradeRunWait.Aborted aborted -> {
                System.err.println("Upgrade aborted: " + aborted.reason());
                yield ExitCode.ERROR;
            }
            case UpgradeRunWait.Paused paused -> {
                System.err.println("Upgrade paused, it needs an operator: " + paused.reason() + "\nFix the cause, then `aether cluster upgrade-resume` (or `upgrade-abort`).");
                yield ExitCode.ERROR;
            }
            case UpgradeRunWait.NoRun _ -> {
                System.err.println("Error: the cluster reports no upgrade run.");
                yield ExitCode.ERROR;
            }
            case UpgradeRunWait.TimedOut timedOut -> {
                System.err.println("Timed out waiting for the upgrade (last seen: " + timedOut.lastSeen() + "). The run continues on the cluster: `aether cluster upgrade-status`.");
                yield ExitCode.TIMEOUT;
            }
        };
    }

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static int onFailure(Cause cause) {
        if (cause instanceof UpgradeError.AlreadyAtVersion alreadyAt) {
            System.out.printf("Already at version %s. No upgrade needed.%n", alreadyAt.version());

            return ExitCode.SUCCESS;
        }

        System.err.println("Error: " + cause.message());

        return ExitCode.ERROR;
    }

    sealed interface UpgradeError extends Cause {
        record InvalidVersion(String version) implements UpgradeError {
            @Override
            public String message() {
                return "Invalid version format: " + version
                     + " (expected SemVer MAJOR.MINOR.PATCH with an optional pre-release, e.g. 1.0.0 or 1.0.0-rc5)";
            }
        }

        record AlreadyAtVersion(String version) implements UpgradeError {
            @Override
            public String message() {
                return "Already at version " + version;
            }
        }
    }
}
