// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.cli.cluster;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.IntStream;

import org.pragmatica.aether.cli.CliEnvironment;
import org.pragmatica.aether.cli.cluster.ClusterBootstrapOrchestrator.BootstrapContext;
import org.pragmatica.aether.cli.cluster.ClusterBootstrapOrchestrator.BootstrapError;
import org.pragmatica.aether.environment.ClusterSecretSource;
import org.pragmatica.aether.config.cluster.ClusterBootstrapConfig;
import org.pragmatica.aether.config.cluster.NodeRole;
import org.pragmatica.aether.config.cluster.NodeUserDataRenderer;
import org.pragmatica.aether.config.cluster.RoleSubTable;
import org.pragmatica.aether.config.cluster.RuntimeProfile;
import org.pragmatica.aether.config.cluster.RuntimeType;
import org.pragmatica.aether.config.cluster.SourceProfile;
import org.pragmatica.aether.config.cluster.SourceType;
import org.pragmatica.aether.config.cluster.SshConfig;
import org.pragmatica.aether.environment.ClusterName;
import org.pragmatica.aether.environment.ProvisionedNode;
import org.pragmatica.aether.environment.SourceName;
import org.pragmatica.config.toml.TomlDocument;
import org.pragmatica.config.toml.TomlWriter;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Contract;
import org.pragmatica.lang.Functions.Fn1;
import org.pragmatica.lang.Functions.Fn3;
import org.pragmatica.lang.Functions.Fn4;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.utils.Causes;

import static org.pragmatica.aether.cli.cluster.BootstrapPhase.DEPLOY_RUNTIME;
import static org.pragmatica.aether.environment.SourceName.sourceNameOrDefault;
import static org.pragmatica.lang.Result.success;


@SuppressWarnings({"JBCT-SEQ-01", "JBCT-UTIL-02"})
sealed interface BootstrapPhaseDeploy {
    record unused() implements BootstrapPhaseDeploy {}

    @SuppressWarnings("JBCT-PAT-01")
    static Result<BootstrapContext> execute(BootstrapContext ctx) {
        return execute(ctx, ClusterBootstrapOrchestrator::httpGet);
    }

    @SuppressWarnings("JBCT-PAT-01")
    static Result<BootstrapContext> execute(BootstrapContext ctx, Fn1<Result<String>, String> healthCheck) {
        return execute(ctx, healthCheck, RemoteCommandRunner::ssh, CliEnvironment::variableOrNull);
    }

    @SuppressWarnings("JBCT-PAT-01")
    static Result<BootstrapContext> execute(BootstrapContext ctx,
                                            Fn1<Result<String>, String> healthCheck,
                                            Fn3<Result<String>, String, String, SshConfig> sshExec,
                                            Fn1<String, String> envLookup) {
        return execute(ctx, healthCheck, sshExec, RemoteCommandRunner::scp, envLookup);
    }

    /// `scpExec(localPath, host, remotePath, sshConfig)` — the SSH source's config push, injectable
    /// like `sshExec` so `deploySshSource` is pinnable with captured commands (#1090).
    @SuppressWarnings("JBCT-PAT-01")
    static Result<BootstrapContext> execute(BootstrapContext ctx,
                                            Fn1<Result<String>, String> healthCheck,
                                            Fn3<Result<String>, String, String, SshConfig> sshExec,
                                            Fn4<Result<Unit>, String, String, String, SshConfig> scpExec,
                                            Fn1<String, String> envLookup) {
        ClusterBootstrapOrchestrator.logPhase(DEPLOY_RUNTIME,
                                              "Deploying runtime to %d node(s)",
                                              ctx.addresses().size());
        for (var entry : ctx.config().sources().entrySet()) {
            var sourceName = sourceNameOrDefault(entry.getKey());
            var source = entry.getValue();
            var deployResult = deploySource(ctx, source, sourceName, healthCheck, sshExec, scpExec, envLookup);

            if (deployResult.isFailure()) {
                return deployResult.map(_ -> ctx);
            }
        }

        return verifyForgeReachable(ctx).flatMap(_ -> withPersistedLedger(ctx));
    }

    /// #1543 — the started ledger is written to the state FILE as each node starts, but the phase-completion
    /// save writes this context's state, which would erase it. Carry the file's ledger into the context.
    ///
    /// Reads with the REFUSING read, not the swallowing `load`: a ledger that is present but unreadable
    /// (torn, or holding an entry this CLI does not know) would read as "no started nodes" here, and the
    /// phase-completion save would then write over it. The phase fails instead and the file is untouched.
    private static Result<BootstrapContext> withPersistedLedger(BootstrapContext ctx) {
        return BootstrapStatePersistence.read(ctx.config().cluster().name())
                                        .mapError(BootstrapStatePersistence::unreadable)
                                        .map(BootstrapPhaseDeploy::persistedStartedNodes)
                                        .map(persisted -> mergeStartedNodes(ctx, persisted));
    }

    private static List<String> persistedStartedNodes(Option<BootstrapState> state) {
        return state.map(BootstrapState::startedNodeIds)
                    .or(List.of());
    }

    private static BootstrapContext mergeStartedNodes(BootstrapContext ctx, List<String> persisted) {
        var merged = new ArrayList<>(ctx.state().startedNodeIds());

        persisted.stream().filter(id -> !merged.contains(id)).forEach(merged::add);

        return ctx.withState(ctx.state().withStartedNodeIds(merged));
    }

    @SuppressWarnings("JBCT-EX-01")
    private static Result<Unit> verifyForgeReachable(BootstrapContext ctx) {
        var hasForge = ctx.config().sources().values().stream().anyMatch(s -> s.type() == SourceType.FORGE);

        if (!hasForge) {
            return Result.unitResult();
        }

        var mgmtPort = ctx.config().operations().ports().management();
        var url = "http://127.0.0.1:" + mgmtPort + "/health/live";

        System.out.printf("  Verifying forge is reachable at %s%n", url);
        var deadline = System.currentTimeMillis() + 10_000;

        while (System.currentTimeMillis() < deadline) {
            if (ClusterBootstrapOrchestrator.httpGet(url).isSuccess()) {
                System.out.println("  Forge is reachable");

                return Result.unitResult();
            }

            ClusterBootstrapOrchestrator.sleepQuietly(1000);
        }

        return new BootstrapError.DeploymentFailed("forge",
                                                   "Forge source detected but not reachable at " + url
                                                  + ". Ensure 'aether forge' is running.").result();
    }

    @SuppressWarnings("JBCT-PAT-01")
    private static Result<Unit> deploySource(BootstrapContext ctx,
                                             SourceProfile source,
                                             SourceName sourceName,
                                             Fn1<Result<String>, String> healthCheck,
                                             Fn3<Result<String>, String, String, SshConfig> sshExec,
                                             Fn4<Result<Unit>, String, String, String, SshConfig> scpExec,
                                             Fn1<String, String> envLookup) {
        return switch (source.type()) {
            case CLOUD -> deployCloudSource(ctx,
                                            source,
                                            sourceName,
                                            healthCheck,
                                            sshExec,
                                            scpExec,
                                            envLookup,
                                            SSH_PREFLIGHT_TIMEOUT_MS,
                                            SSH_PREFLIGHT_POLL_MS);
            case SSH -> deploySshSource(ctx, source, sourceName, healthCheck, sshExec, scpExec, envLookup);
            case FORGE -> deployForgeSource(sourceName);
            case DOCKER -> deployDockerSource(sourceName);
        };
    }

    @SuppressWarnings("JBCT-EX-01")
    static Result<Unit> deployCloudSource(BootstrapContext ctx,
                                          SourceProfile source,
                                          SourceName sourceName,
                                          Fn1<Result<String>, String> healthCheck) {
        Fn3<Result<String>, String, String, SshConfig> noopSsh = (host, command, config) -> Result.success("");
        Fn1<String, String> noopEnv = name -> SshKeyResolver.AETHER_SSH_KEY_ENV.equals(name)
                                              ? "/dev/null"
                                              : null;

        return deployCloudSource(ctx, source, sourceName, healthCheck, noopSsh, noopEnv);
    }

    @SuppressWarnings("JBCT-EX-01")
    static Result<Unit> deployCloudSource(BootstrapContext ctx,
                                          SourceProfile source,
                                          SourceName sourceName,
                                          Fn1<Result<String>, String> healthCheck,
                                          Fn3<Result<String>, String, String, SshConfig> sshExec,
                                          Fn1<String, String> envLookup) {
        return deployCloudSource(ctx,
                                 source,
                                 sourceName,
                                 healthCheck,
                                 sshExec,
                                 envLookup,
                                 SSH_PREFLIGHT_TIMEOUT_MS,
                                 SSH_PREFLIGHT_POLL_MS);
    }

    /// Test seam: the secret push is a no-op, so tests that pin the launch command need no scp.
    /// Production reaches [#deployCloudSource] with the real scp through [#execute].
    private static Result<Unit> noScp(String localPath, String host, String remotePath, SshConfig config) {
        return Result.unitResult();
    }

    @SuppressWarnings("JBCT-EX-01")
    static Result<Unit> deployCloudSource(BootstrapContext ctx,
                                          SourceProfile source,
                                          SourceName sourceName,
                                          Fn1<Result<String>, String> healthCheck,
                                          Fn3<Result<String>, String, String, SshConfig> sshExec,
                                          Fn1<String, String> envLookup,
                                          long preflightTimeoutMs,
                                          long preflightPollMs) {
        return deployCloudSource(ctx,
                                 source,
                                 sourceName,
                                 healthCheck,
                                 sshExec,
                                 BootstrapPhaseDeploy::noScp,
                                 envLookup,
                                 preflightTimeoutMs,
                                 preflightPollMs);
    }

    @SuppressWarnings("JBCT-EX-01")
    static Result<Unit> deployCloudSource(BootstrapContext ctx,
                                          SourceProfile source,
                                          SourceName sourceName,
                                          Fn1<Result<String>, String> healthCheck,
                                          Fn3<Result<String>, String, String, SshConfig> sshExec,
                                          Fn4<Result<Unit>, String, String, String, SshConfig> scpExec,
                                          Fn1<String, String> envLookup,
                                          long preflightTimeoutMs,
                                          long preflightPollMs) {
        // #296: attribution is exact on the id's source segment, so an id that does not parse would
        // belong to NO source and be skipped silently by every source's launch. That is an invariant
        // violation of this CLI's own minting, refused by name rather than dropped.
        var unparseable = ctx.nodes()
                             .stream()
                             .filter(n -> BootstrapPhaseProvision.parseNodeId(n.nodeId()).isEmpty())
                             .findFirst();

        if (unparseable.isPresent()) {
            return new BootstrapError.DeploymentFailed(unparseable.get().nodeId(),
                                                       "node id does not encode <source>-<core|worker|spot>-<index>, so it belongs to no source").result();
        }

        var sourceNodes = collectSourceNodes(ctx, sourceName);

        if (sourceNodes.isEmpty()) {
            System.out.printf("  [%s/cloud] No nodes to wait for%n", sourceName);

            return Result.unitResult();
        }
        // RFC-0017 stage 4 — discovery-based self-assembly. Cores discover their peers via the
        // provider API (label lookup) and workers were baked core seeds at create, so there is
        // nothing to push: no SSH preflight, no re-launch, and readiness is observed via the
        // provider API (C4) instead of polling each node's management port — which a firewalled
        // management port used to fail on HEALTHY nodes.
        if (discoveryAssembly(ctx.config())) {
            System.out.printf("  [%s/cloud] Discovery-based assembly: no SSH push; observing formation via provider labels%n",
                              sourceName);

            return awaitFormationViaLabels(ctx, source, sourceName);
        }

        var startResult = startNodesWithFinalPeers(ctx,
                                                   source,
                                                   sourceName,
                                                   sourceNodes,
                                                   healthCheck,
                                                   sshExec,
                                                   scpExec,
                                                   envLookup,
                                                   preflightTimeoutMs,
                                                   preflightPollMs);

        if (startResult.isFailure()) {
            return startResult;
        }

        var mgmtPort = ctx.config().operations().ports().management();
        var scheme = ctx.config().operations().tls().autoGenerate()
                     ? "https"
                     : "http";
        var timeoutMs = ClusterBootstrapOrchestrator.parseDurationMs(ctx.config().operations().timeouts().healthCheck());

        System.out.printf("  [%s/cloud] Waiting for %d node(s) to become healthy (timeout: %ds)%n",
                          sourceName,
                          sourceNodes.size(),
                          timeoutMs / 1000);

        return waitForCloudInit(sourceNodes, mgmtPort, scheme, timeoutMs, healthCheck, sourceName);
    }

    /// Discovery-based assembly engages when EXACTLY ONE source carries cores and it is a CLOUD
    /// source. Multi-core-source clusters keep the legacy SSH push: `discoverPeers` sees only its
    /// own provider account, so cores spread across providers cannot find each other by label —
    /// a structural limit of provider-native discovery, recorded in RFC-0017.
    static boolean discoveryAssembly(ClusterBootstrapConfig config) {
        var coreSources = config.sources().values().stream().filter(source -> coreCount(source) > 0).toList();

        return coreSources.size() == 1 && coreSources.getFirst()
                                                     .type() == SourceType.CLOUD;
    }

    // #1965: a core source declares its members by `count` (cloud) or by an SSH `hosts=[...]` list, never
    // both; counting `count` alone made a hosts-declared core source invisible to the discovery gate.
    private static int coreCount(SourceProfile source) {
        return Option.option(source.roles().get(NodeRole.CORE))
                     .map(BootstrapPhaseDeploy::roleSize)
                     .or(0);
    }

    private static int roleSize(RoleSubTable role) {
        return role.count()
                   .or(0) + role.hosts()
                                .map(List::size)
                                .or(0);
    }

    /// C4 — readiness without inbound ports: poll the provider API for instances carrying
    /// `aether-formed=true`, the label each core merges onto itself AFTER cluster formation
    /// succeeds (`AetherNode.tagMatchingInstance`). Counting those labels counts FORMED cores,
    /// through the same API bootstrap used to create the VMs — no SSH, no management port.
    @SuppressWarnings("JBCT-EX-01")
    private static Result<Unit> awaitFormationViaLabels(BootstrapContext ctx,
                                                        SourceProfile source,
                                                        SourceName sourceName) {
        var clusterName = ctx.config().cluster().name();

        return ProviderResolver.resolveCloudCompute(source).flatMap(compute -> pollFormedLabels(filter -> compute.listInstances(filter)
                                                                                                                 .await()
                                                                                                                 .map(List::size),
                                                                                                ctx.config()
                                                                                                   .derivedCoreCount(),
                                                                                                clusterName,
                                                                                                sourceName,
                                                                                                ClusterBootstrapOrchestrator.parseDurationMs(ctx.config()
                                                                                                                                                .operations()
                                                                                                                                                .timeouts()
                                                                                                                                                .healthCheck()),
                                                                                                FORMED_LABEL_POLL_MS));
    }

    long FORMED_LABEL_POLL_MS = 5_000;

    @SuppressWarnings("JBCT-EX-01")
    static Result<Unit> pollFormedLabels(Fn1<Result<Integer>, Map<String, String>> formedCounter,
                                         int expected,
                                         ClusterName clusterName,
                                         SourceName sourceName,
                                         long timeoutMs,
                                         long pollMs) {
        var filter = Map.of("aether-cluster", clusterName.value(), "aether-formed", "true");
        var deadline = System.currentTimeMillis() + timeoutMs;
        var formed = 0;

        System.out.printf("  [%s/cloud] Waiting for %d core(s) to report formation via labels (timeout: %ds)%n",
                          sourceName,
                          expected,
                          timeoutMs / 1000);
        while (System.currentTimeMillis() < deadline) {
            formed = formedCounter.apply(filter)
                                  .onFailure(cause -> System.out.printf("  [%s/cloud] label poll failed: %s%n",
                                                                        sourceName,
                                                                        cause.message()))
                                  .or(formed);
            if (formed >= expected) {
                System.out.printf("  [%s/cloud] All %d core(s) formed%n", sourceName, expected);

                return Result.unitResult();
            }

            ClusterBootstrapOrchestrator.sleepQuietly(pollMs);
            if (Thread.currentThread().isInterrupted()) {
                break;
            }
        }

        return new BootstrapError.VmSurfaceFailure(new BootstrapError.DeploymentFailed(sourceName.value(),
                                                                                       "Only " + formed
                                                                                      + " of " + expected
                                                                                      + " cores reported formation (aether-formed label) within " + timeoutMs / 1000
                                                                                      + "s. Nodes self-assemble via discovery; check that the aether-cluster/aether-node-id labels exist on all core VMs"
                                                                                      + " and that [cloud.discovery] cluster_name reached the node config."),
                                                   "the cloud-init logs").result();
    }

    @SuppressWarnings("JBCT-EX-01")
    private static Result<Unit> startNodesWithFinalPeers(BootstrapContext ctx,
                                                         SourceProfile source,
                                                         SourceName sourceName,
                                                         List<ProvisionedNode> sourceNodes,
                                                         Fn1<Result<String>, String> healthCheck,
                                                         Fn3<Result<String>, String, String, SshConfig> sshExec,
                                                         Fn4<Result<Unit>, String, String, String, SshConfig> scpExec,
                                                         Fn1<String, String> envLookup,
                                                         long preflightTimeoutMs,
                                                         long preflightPollMs) {
        var sshConfigResult = buildCloudSshConfig(source, envLookup);

        if (sshConfigResult.isFailure()) {
            return sshConfigResult.map(_ -> Unit.unit());
        }

        var sshConfig = sshConfigResult.unwrap();
        var preflight = waitForSshReachable(sourceNodes,
                                            sshConfig,
                                            sourceName,
                                            sshExec,
                                            preflightTimeoutMs,
                                            preflightPollMs);

        if (preflight.isFailure()) {
            return preflight;
        }

        var peers = String.join(",", buildThreePartPeers(ctx));
        var clusterPort = ctx.config().operations().ports().cluster();
        var managementPort = ctx.config().operations().ports().management();
        var clusterSecret = ctx.clusterSecret();
        var clusterName = ctx.config().cluster().name();
        var isJvm = isJvmRuntime(ctx, source);
        var backupPath = source.nodeConfig().flatMap(NodeUserDataRenderer::backupPath);
        var runtimeLabel = isJvm
                           ? "JVMs"
                           : "containers";

        System.out.printf("  [%s/cloud] Starting aether-node %s (first and only start) on %d host(s) with finalized PEERS=%s%n",
                          sourceName,
                          runtimeLabel,
                          sourceNodes.size(),
                          peers);
        for (var node : sourceNodes) {
            var skip = alreadyStartedAndHealthy(ctx, node, healthCheck);

            if (skip.isFailure()) {
                return skip.map(_ -> Unit.unit());
            }

            if (skip.unwrap()) {
                continue;
            }

            var roleResult = BootstrapPhaseProvision.nodeRole(node.nodeId(), sourceName);

            if (roleResult.isFailure()) {
                return new BootstrapError.DeploymentFailed(node.publicIp(), roleResult.fold(Cause::message, _ -> "")).result();
            }

            var role = roleResult.unwrap();
            var secretPush = pushClusterSecret(node.nodeId(),
                                               node.publicIp(),
                                               isJvm,
                                               clusterSecret,
                                               envLookup,
                                               sshConfig,
                                               scpExec);

            if (secretPush.isFailure()) {
                return new BootstrapError.DeploymentFailed(node.publicIp(),
                                                           "Failed to deliver the cluster secret: " + secretPush.fold(Cause::message,
                                                                                                                      _ -> "")).result();
            }

            var command = isJvm
                          ? buildJvmStartCommand(node.nodeId(),
                                                 role,
                                                 sourceName,
                                                 source.knownZone(),
                                                 clusterPort,
                                                 managementPort,
                                                 peers,
                                                 clusterName,
                                                 envLookup,
                                                 backupPath)
                          : buildStartCommand(resolveContainerImage(ctx, source),
                                              clusterName,
                                              node.nodeId(),
                                              role,
                                              sourceName,
                                              source.knownZone(),
                                              clusterPort,
                                              managementPort,
                                              peers,
                                              envLookup,
                                              backupPath);
            var result = sshExec.apply(node.publicIp(), command, sshConfig);

            if (result.isFailure()) {
                return startFailure(node, failureReason(isJvm, result), result).result();
            }

            recordStarted(ctx, node);
        }

        var doneLabel = isJvm
                        ? "JVM(s)"
                        : "container(s)";

        System.out.printf("  [%s/cloud] All %d %s started with finalized PEERS%n",
                          sourceName,
                          sourceNodes.size(),
                          doneLabel);

        return Result.unitResult();
    }

    private static String failureReason(boolean isJvm, Result<String> result) {
        var prefix = isJvm
                     ? "Failed to start aether-node JVM with finalized PEERS: "
                     : "Failed to start aether-node container with finalized PEERS: ";

        return prefix + result.fold(c -> c.message(), v -> v);
    }

    /// #1543 — printed by the start guard when the host already holds an `aether-node` (container
    /// present in any state, or the unit active/failed). Matching it in the ssh output is what turns
    /// "the guard refused" into a typed [BootstrapError.NodeAlreadyStarted], not a generic failure.
    /// #1543 — DURABLE "this node id has been started" signal for the JVM path. `ActiveEnterTimestamp` is
    /// in-memory systemd state and is lost on a host reboot, so the start command also writes this file BEFORE
    /// starting the unit and the guard refuses when it exists. Written first on purpose: a crash between the
    /// write and the start fails closed (refuse) rather than open (relaunch).
    String JVM_STARTED_MARKER = NodeUserDataRenderer.JVM_ENV_DIR + "/node.started";
    String ALREADY_PRESENT_MARKER = "AETHER_NODE_ALREADY_PRESENT";
    int ALREADY_PRESENT_EXIT = 17;

    /// A node id is launched ONCE (#1543): the first start is the only start. `--resume` consults the
    /// persisted per-node started ledger — a started node that answers its health check is skipped
    /// (`true`), a started node that does not is refused by name rather than relaunched under the same
    /// id (`NodeAlreadyStarted`), and a node never started proceeds (`false`).
    static Result<Boolean> alreadyStartedAndHealthy(BootstrapContext ctx,
                                                    ProvisionedNode node,
                                                    Fn1<Result<String>, String> healthCheck) {
        if (!ctx.state().startedNodeIds().contains(node.nodeId())) {
            return Result.success(false);
        }

        var mgmtPort = ctx.config().operations().ports().management();
        var scheme = ctx.config().operations().tls().autoGenerate()
                     ? "https"
                     : "http";

        if (isHealthy(node, mgmtPort, scheme, healthCheck)) {
            System.out.printf("  [%s] already started and healthy — skipping (a node id is launched once)%n",
                              node.nodeId());

            return Result.success(true);
        }

        return new BootstrapError.NodeAlreadyStarted(node.nodeId(),
                                                     "an earlier run started it and it is not answering " + scheme
                                                    + "://" + node.publicIp()
                                                    + ":" + mgmtPort
                                                    + "/health/live").result();
    }

    /// Records the start in the persisted ledger the moment it succeeded, so a failure on a LATER node
    /// still leaves this one recorded. A ledger that cannot be written is a WARN, not an abort: the node
    /// is already running, and failing here would not un-start it.
    @Contract
    private static void recordStarted(BootstrapContext ctx, ProvisionedNode node) {
        var _ = BootstrapStatePersistence.appendStartedNode(ctx.config().cluster().name(),
                                                            node.nodeId())
                                         .onFailure(cause -> System.err.printf("  WARN: node %s was started but NOT recorded in the bootstrap ledger — %s."
                                                                              + " A later --resume cannot tell it was started; do not re-run bootstrap against this cluster.%n",
                                                                               node.nodeId(),
                                                                               cause.message()));
    }

    private static Cause startFailure(ProvisionedNode node, String reason, Result<String> result) {
        return result.fold(cause -> classifyStartFailure(node, reason, cause),
                           _ -> new BootstrapError.DeploymentFailed(node.publicIp(), reason));
    }

    private static Cause classifyStartFailure(ProvisionedNode node, String reason, Cause cause) {
        return cause.message()
                    .contains(ALREADY_PRESENT_MARKER)
               ? new BootstrapError.NodeAlreadyStarted(node.nodeId(),
                                                       "an aether-node already exists on " + node.publicIp()
                                                      + " (" + reason
                                                      + ")")
               : new BootstrapError.DeploymentFailed(node.publicIp(), reason);
    }

    static boolean isJvmRuntime(BootstrapContext ctx, SourceProfile source) {
        return resolveRuntimeProfile(ctx, source).map(p -> p.type() == RuntimeType.JVM)
                                    .or(false);
    }

    long SSH_PREFLIGHT_TIMEOUT_MS = 300_000;
    long SSH_PREFLIGHT_POLL_MS = 5_000;

    @SuppressWarnings("JBCT-EX-01")
    static Result<Unit> waitForSshReachable(List<ProvisionedNode> nodes,
                                            SshConfig sshConfig,
                                            SourceName sourceName,
                                            Fn3<Result<String>, String, String, SshConfig> sshExec) {
        return waitForSshReachable(nodes,
                                   sshConfig,
                                   sourceName,
                                   sshExec,
                                   SSH_PREFLIGHT_TIMEOUT_MS,
                                   SSH_PREFLIGHT_POLL_MS);
    }

    @SuppressWarnings("JBCT-EX-01")
    static Result<Unit> waitForSshReachable(List<ProvisionedNode> nodes,
                                            SshConfig sshConfig,
                                            SourceName sourceName,
                                            Fn3<Result<String>, String, String, SshConfig> sshExec,
                                            long timeoutMs,
                                            long pollIntervalMs) {
        if (nodes.isEmpty()) {
            return Result.unitResult();
        }

        System.out.printf("  [%s/cloud] Waiting up to %ds for SSH to become reachable on %d host(s)%n",
                          sourceName,
                          timeoutMs / 1000,
                          nodes.size());
        var deadline = System.currentTimeMillis() + timeoutMs;
        var unreachable = new ArrayList<>(nodes);

        while (System.currentTimeMillis() < deadline && !unreachable.isEmpty()) {
            unreachable.removeIf(node -> sshExec.apply(node.publicIp(),
                                                       "cloud-init status --wait",
                                                       sshConfig)
                                                .isSuccess());
            if (unreachable.isEmpty()) {
                break;
            }

            ClusterBootstrapOrchestrator.sleepQuietly(pollIntervalMs);
        }

        if (!unreachable.isEmpty()) {
            var ips = unreachable.stream().map(ProvisionedNode::publicIp).toList();

            return new BootstrapError.DeploymentFailed(sourceName.value(),
                                                       "SSH preflight failed: " + unreachable.size()
                                                      + " host(s) unreachable after " + (timeoutMs / 1000)
                                                      + "s. Unreachable IPs: " + String.join(", ", ips)).result();
        }

        System.out.printf("  [%s/cloud] SSH reachable on all %d host(s)%n", sourceName, nodes.size());

        return Result.unitResult();
    }

    static String buildStartCommand(String image,
                                    ClusterName clusterName,
                                    String nodeId,
                                    NodeRole role,
                                    SourceName source,
                                    Option<String> zone,
                                    int clusterPort,
                                    int managementPort,
                                    String peers) {
        return buildStartCommand(image,
                                 clusterName,
                                 nodeId,
                                 role,
                                 source,
                                 zone,
                                 clusterPort,
                                 managementPort,
                                 peers,
                                 CliEnvironment::variableOrNull);
    }

    /// Start the container, ONCE, with the finalized PEERS (#1543). The cloud-init script of a
    /// multi-core-source cluster only installs, so this is the node's FIRST start — never a re-launch.
    /// The guard in front refuses a host that already holds an `aether-node` container in ANY state:
    /// relaunching it would be a same-NodeId restart, which membership refuses (terminal removal), so the
    /// old `docker rm -f aether-node || true` that made a re-run "idempotent" is gone. CRITICAL: this start
    /// creates the container that actually runs, so it MUST carry the SAME host-env-derived identity allow-list
    /// the install-only cloud-init would otherwise have emitted ([UserDataTemplate#emitIdentityEnv]) — otherwise
    /// AETHER_INSECURE_DEV_MODE and the rest of [ClusterIdentityEnv#IDENTITY_VARS] silently drop,
    /// the C2 security gate fails, and the health poll never succeeds. AETHER_CLUSTER_SECRET is
    /// delivered as a file bind-mounted read-only and named by `AETHER_CLUSTER_SECRET_FILE` (#828) — never inlined, never in
    /// the container's environment — and EXCLUDED from
    /// the allow-list pass (`none()` ref) so it never appears twice. `envLookup` is injectable for unit testing.
    ///
    /// #296 — `role` is the node's OWN role, threaded from its id: the `aether-role` label is what
    /// operators filter tiers by, and the `AETHER_ROLE` the identity pass emits from the same value
    /// is the SWIM role label, the only worker classifier. A literal `core` here did not merely
    /// mislabel a non-core node, it reclassified it.
    static String buildStartCommand(String image,
                                    ClusterName clusterName,
                                    String nodeId,
                                    NodeRole role,
                                    SourceName source,
                                    Option<String> zone,
                                    int clusterPort,
                                    int managementPort,
                                    String peers,
                                    Fn1<String, String> envLookup) {
        return buildStartCommand(image,
                                 clusterName,
                                 nodeId,
                                 role,
                                 source,
                                 zone,
                                 clusterPort,
                                 managementPort,
                                 peers,
                                 envLookup,
                                 Option.none());
    }

    /// The same start with the node's `[backup] path` (#1968): the first start is the container that actually runs, so it must carry
    /// the backup volume the install-only cloud-init cannot give it. The host directory `/opt/aether/backups` is created (0750, uid
    /// 1000, the in-container `aether` user) and bind-mounted at the path, so the repository outlives the container.
    static String buildStartCommand(String image,
                                    ClusterName clusterName,
                                    String nodeId,
                                    NodeRole role,
                                    SourceName source,
                                    Option<String> zone,
                                    int clusterPort,
                                    int managementPort,
                                    String peers,
                                    Fn1<String, String> envLookup,
                                    Option<String> backupPath) {
        return "( if docker ps -a --format '{{.Names}}' | grep -qx aether-node; then echo " + ALREADY_PRESENT_MARKER
             + " >&2; exit " + ALREADY_PRESENT_EXIT
             + "; fi" + backupPath.map(_ -> " && install -d -m 0750 -o 1000 -g 1000 " + NodeUserDataRenderer.BACKUP_HOST_DIRECTORY)
                                  .or("") + containerInstalls(envLookup)
             + " && docker run -d --name aether-node --restart no --network host"
             + " -l aether-cluster=" + clusterName.value()
             + " -l aether-node-id=" + nodeId
             + " -l aether-role=" + role.value()
             + " -v /opt/aether/config/aether.toml:/app/aether.toml:ro" + backupPath.map(path -> " -v " + NodeUserDataRenderer.BACKUP_HOST_DIRECTORY
                                                                                                + ":" + path)
                                                                                    .or("")
             + " -e NODE_ID=\"" + nodeId
             + "\""
             + " -e CLUSTER_PORT=\"" + clusterPort
             + "\""
             + " -e MANAGEMENT_PORT=\"" + managementPort
             + "\""
             + " -e PEERS=\"" + peers
             + "\"" + containerMounts(envLookup) + identityEnvFlags(clusterName, role, source, zone, envLookup)
             + " " + image
             + " ); rc=$?; rm -f " + stagedFiles()
             + "; exit $rc";
    }

    /// Single-line `-e VAR="value"` fragment for the cluster-identity allow-list (minus
    /// AETHER_CLUSTER_SECRET, emitted explicitly by the caller). Mirrors the cloud-init start's
    /// emission so the start keeps full env parity. Empty when no allow-list var is present
    /// (prod-safe: unset host env → nothing emitted).
    private static String identityEnvFlags(ClusterName clusterName,
                                           NodeRole role,
                                           SourceName source,
                                           Option<String> zone,
                                           Fn1<String, String> envLookup) {
        var sb = new StringBuilder();

        UserDataTemplate.emitIdentityEnv((name, value) -> appendRestartEnvFlag(sb, name, value),
                                         clusterName,
                                         role,
                                         source,
                                         zone,
                                         Option.empty(),
                                         envLookup);

        return sb.toString();
    }

    private static Unit appendRestartEnvFlag(StringBuilder sb, String name, String value) {
        sb.append(" -e ").append(name).append("=\"").append(value).append("\"");

        return Unit.unit();
    }

    /// #828 — how the cluster secret travels. It is scp'd (0600) to a STAGED path, and the launch command installs it (0400,
    /// the node's user) at its final host path — which the container bind-mounts read-only — only AFTER the already-present
    /// guard passes, so a refused start never overwrites the secret of the node already running there. The staged copy is
    /// removed by the same line on every exit; the installed file is KEPT (a container start re-resolves the bind source).
    /// The secret therefore appears in no ssh command line (remote `ps`, shell history) and not in `docker inspect`.
    static String CONTAINER_SECRET_STAGED = stagedPath(ClusterSecretSource.SECRET_ENV, false);
    static String JVM_SECRET_STAGED = stagedPath(ClusterSecretSource.SECRET_ENV, true);

    /// Where a credential's pushed copy waits until the launch line installs it (#828): next to its final path.
    static String stagedPath(String plainVar, boolean jvm) {
        return (jvm
                ? ClusterSecretSource.jvmFile(plainVar)
                : ClusterSecretSource.hostFile(plainVar)) + ".staged";
    }

    /// The variables the launch delivers by file: the cluster secret, and each credential the operator's environment sets (as a
    /// value or as a `_FILE`). The API keys have the same exposure as the secret (a container env var shows in `docker inspect`),
    /// so they take the same route. Decided from the lookup alone, so the builder (pure) and the push (which can fail) agree.
    static List<String> deliveredFiles(Fn1<String, String> envLookup) {
        var all = new ArrayList<String>();

        all.add(ClusterSecretSource.SECRET_ENV);
        ClusterSecretSource.CREDENTIAL_ENVS.stream()
                                           .filter(name -> isSet(envLookup, name) || isSet(envLookup,
                                                                                           ClusterSecretSource.fileVar(name)))
                                           .forEach(all::add);

        return all;
    }

    private static boolean isSet(Fn1<String, String> envLookup, String name) {
        return Option.option(envLookup.apply(name))
                     .filter(value -> !value.isBlank())
                     .isPresent();
    }

    private static String containerInstalls(Fn1<String, String> envLookup) {
        return deliveredFiles(envLookup).stream()
                             .map(name -> " && install -m 0400 -o 1000 -g 1000 " + stagedPath(name, false)
                                         + " " + ClusterSecretSource.hostFile(name))
                             .collect(java.util.stream.Collectors.joining());
    }

    private static String containerMounts(Fn1<String, String> envLookup) {
        return deliveredFiles(envLookup).stream()
                             .map(name -> " --mount type=bind,src=" + ClusterSecretSource.hostFile(name)
                                         + ",dst=" + ClusterSecretSource.containerMount(name)
                                         + ",readonly -e " + ClusterSecretSource.fileVar(name)
                                         + "=\"" + ClusterSecretSource.containerMount(name)
                                         + "\"")
                             .collect(java.util.stream.Collectors.joining());
    }

    private static String jvmInstalls(Fn1<String, String> envLookup) {
        return deliveredFiles(envLookup).stream()
                             .map(name -> " && install -m 0400 " + stagedPath(name, true)
                                         + " " + ClusterSecretSource.jvmFile(name))
                             .collect(java.util.stream.Collectors.joining());
    }

    private static String jvmFileVars(Fn1<String, String> envLookup) {
        return deliveredFiles(envLookup).stream()
                             .map(name -> " '" + ClusterSecretSource.fileVar(name)
                                         + "=" + ClusterSecretSource.jvmFile(name)
                                         + "'")
                             .collect(java.util.stream.Collectors.joining());
    }

    /// Every staged copy the launch could have been given, removed on every exit (`rm -f` of an absent one is harmless).
    private static String stagedFiles() {
        return ClusterSecretSource.FILE_DELIVERED_ENVS.stream()
                                                      .flatMap(name -> java.util.stream.Stream.of(stagedPath(name, false),
                                                                                                  stagedPath(name, true)))
                                                      .collect(java.util.stream.Collectors.joining(" "));
    }

    static String JVM_JAR_PATH = "/opt/aether/aether-node.jar";

    static String buildJvmStartCommand(String nodeId,
                                       NodeRole role,
                                       SourceName source,
                                       Option<String> zone,
                                       int clusterPort,
                                       int managementPort,
                                       String peers,
                                       ClusterName clusterName) {
        return buildJvmStartCommand(nodeId,
                                    role,
                                    source,
                                    zone,
                                    clusterPort,
                                    managementPort,
                                    peers,
                                    clusterName,
                                    CliEnvironment::variableOrNull);
    }

    /// JVM start, ONCE, with finalized PEERS (#1543). Same env-parity requirement as the container path
    /// ([#buildStartCommand]): the cluster-identity allow-list (minus AETHER_CLUSTER_SECRET,
    /// written explicitly) is written into the env file so the JVM carries the identity + dev-mode
    /// posture the install-only cloud-init would have set. `envLookup` is injectable for unit testing.
    /// The unit is only STARTED here, never restarted: the guard refuses a unit that is active, failed, or has EVER been
    /// active (`ActiveEnterTimestamp` set — a cleanly exited unit is `inactive`, which the first two checks miss),
    /// i.e. one that has already run under this node id. The unit FILE cannot be the test: install-only cloud-init
    /// writes it before the first start.
    ///
    /// #1021 — this rewrites the node's systemd env file and starts the unit. It used to
    /// `pkill -f '^java -jar /opt/aether/aether-node.jar'` and re-launch a bare `nohup java`, which
    /// had two defects beyond the missing supervisor:
    ///  - **It matched processes by command line.** The anchor `^java -jar <jar>` was added because
    ///    an unanchored pattern matched the SSH session's own argv, which carries the same string —
    ///    the shape of hazard that keeps recurring here. `systemctl restart` names the unit; nothing
    ///    is pattern-matched.
    ///  - **It left the running node OUTSIDE the unit.** With the unit installed at boot, a `pkill`
    ///    would take the unit to `failed` (`Restart=no` — correctly, it must not come back) while the
    ///    re-launched `nohup` process ran beside it, so `systemctl status aether-node` would report
    ///    `failed` for a node that was serving. Wiring the unit in without changing this would have
    ///    manufactured exactly the false signal #1021 exists to remove.
    ///
    /// The env file is rewritten whole rather than appended to, so a re-run cannot leave two
    /// AETHER_PEERS lines with the stale one last. `0600` is re-applied on every write: the file
    /// carries AETHER_CLUSTER_SECRET.
    static String buildJvmStartCommand(String nodeId,
                                       NodeRole role,
                                       SourceName source,
                                       Option<String> zone,
                                       int clusterPort,
                                       int managementPort,
                                       String peers,
                                       ClusterName clusterName,
                                       Fn1<String, String> envLookup) {
        return buildJvmStartCommand(nodeId,
                                    role,
                                    source,
                                    zone,
                                    clusterPort,
                                    managementPort,
                                    peers,
                                    clusterName,
                                    envLookup,
                                    Option.none());
    }

    /// The same start with the node's `[backup] path` (#1968): a JVM node writes the host path directly, so the directory is created
    /// (idempotently) before the unit starts.
    static String buildJvmStartCommand(String nodeId,
                                       NodeRole role,
                                       SourceName source,
                                       Option<String> zone,
                                       int clusterPort,
                                       int managementPort,
                                       String peers,
                                       ClusterName clusterName,
                                       Fn1<String, String> envLookup,
                                       Option<String> backupPath) {
        return "( if systemctl is-active --quiet " + NodeUserDataRenderer.JVM_UNIT_NAME
             + " || systemctl is-failed --quiet " + NodeUserDataRenderer.JVM_UNIT_NAME
             + " || [ -n \"$(systemctl show -p ActiveEnterTimestamp --value " + NodeUserDataRenderer.JVM_UNIT_NAME
             + ")\" ]"
             + " || [ -e " + JVM_STARTED_MARKER
             + " ]"
             + "; then echo " + ALREADY_PRESENT_MARKER
             + " >&2; exit " + ALREADY_PRESENT_EXIT
             + "; fi" + backupPath.map(path -> " && install -d -m 0750 " + path)
                                  .or("")
             + " && install -d -m 0755 " + NodeUserDataRenderer.JVM_ENV_DIR + jvmInstalls(envLookup)
             + " && touch " + NodeUserDataRenderer.JVM_ENV_FILE_PATH
             + " && chmod 600 " + NodeUserDataRenderer.JVM_ENV_FILE_PATH
             + " && { printf '%s\\n'" + jvmFileVars(envLookup) + identityEnvAssignments(clusterName,
                                                                                        role,
                                                                                        source,
                                                                                        zone,
                                                                                        envLookup)
             + " 'AETHER_NODE_ID=" + nodeId
             + "'"
             + " 'AETHER_CLUSTER_PORT=" + clusterPort
             + "'"
             + " 'AETHER_MANAGEMENT_PORT=" + managementPort
             + "'"
             + " 'AETHER_PEERS=" + peers
             + "'"
             + "; } > " + NodeUserDataRenderer.JVM_ENV_FILE_PATH
             + " && touch " + JVM_STARTED_MARKER
             + " && systemctl start " + NodeUserDataRenderer.JVM_UNIT_NAME
             + " ); rc=$?; rm -f " + stagedFiles()
             + "; exit $rc";
    }

    /// Space-prefixed `'VAR=value'` printf operands for the cluster-identity allow-list (minus
    /// AETHER_CLUSTER_SECRET, written explicitly by the caller), one env-file line each.
    private static String identityEnvAssignments(ClusterName clusterName,
                                                 NodeRole role,
                                                 SourceName source,
                                                 Option<String> zone,
                                                 Fn1<String, String> envLookup) {
        var sb = new StringBuilder();

        UserDataTemplate.emitIdentityEnv((name, value) -> appendJvmEnvAssignment(sb, name, value),
                                         clusterName,
                                         role,
                                         source,
                                         zone,
                                         Option.empty(),
                                         envLookup);

        return sb.toString();
    }

    private static Unit appendJvmEnvAssignment(StringBuilder sb, String name, String value) {
        sb.append(" '").append(name).append('=').append(value).append('\'');

        return Unit.unit();
    }

    static String resolveContainerImage(BootstrapContext ctx, SourceProfile source) {
        return resolveRuntimeProfile(ctx, source).flatMap(profile -> NodeUserDataRenderer.pinnedImage(profile,
                                                                                                      clusterVersion(ctx)))
                                    .or(derivedImage(ctx));
    }

    private static String clusterVersion(BootstrapContext ctx) {
        return ctx.config()
                  .cluster()
                  .version();
    }

    private static String derivedImage(BootstrapContext ctx) {
        return "ghcr.io/pragmaticalabs/aether-node:" + ctx.config()
                                                          .cluster()
                                                          .version();
    }

    private static Option<RuntimeProfile> resolveRuntimeProfile(BootstrapContext ctx, SourceProfile source) {
        var roleTable = Option.option(source.roles().get(NodeRole.CORE));

        return roleTable.map(rt -> rt.runtimeRef())
                        .flatMap(ref -> Option.option(ctx.config().runtimes().get(ref)));
    }

    @SuppressWarnings("JBCT-EX-01")
    private static Result<SshConfig> buildCloudSshConfig(SourceProfile source, Fn1<String, String> envLookup) {
        var user = source.user().or("root");
        var port = source.sshPort().or(22);
        var keyFromSource = source.key().filter(s -> !s.isBlank());

        if (keyFromSource.isPresent()) {
            return Result.success(SshConfig.sshConfig(user, keyFromSource.unwrap(), port));
        }

        var envKey = envLookup.apply(SshKeyResolver.AETHER_SSH_KEY_ENV);

        if (envKey == null || envKey.isBlank()) {
            return new BootstrapError.DeploymentFailed("cloud",
                                                       "Cannot SSH-back to cloud nodes: no private key configured. "
                                                      + "Set " + SshKeyResolver.AETHER_SSH_KEY_ENV
                                                      + " env var, or [sources.<name>] key = \"<path>\" in TOML.").result();
        }

        return Result.success(SshConfig.sshConfig(user, envKey, port));
    }

    private static List<ProvisionedNode> collectSourceNodes(BootstrapContext ctx, SourceName sourceName) {
        return ctx.nodes()
                  .stream()
                  .filter(n -> BootstrapPhaseProvision.belongsTo(n.nodeId(),
                                                                 sourceName))
                  .toList();
    }

    @SuppressWarnings("JBCT-EX-01")
    private static Result<Unit> waitForCloudInit(List<ProvisionedNode> nodes,
                                                 int mgmtPort,
                                                 String scheme,
                                                 long timeoutMs,
                                                 Fn1<Result<String>, String> healthCheck,
                                                 SourceName sourceName) {
        var deadline = System.currentTimeMillis() + timeoutMs;
        var unreachable = new ArrayList<>(nodes);

        while (System.currentTimeMillis() < deadline && !unreachable.isEmpty()) {
            unreachable.removeIf(node -> isHealthy(node, mgmtPort, scheme, healthCheck));
            if (unreachable.isEmpty()) {
                break;
            }

            ClusterBootstrapOrchestrator.sleepQuietly(ClusterBootstrapOrchestrator.POLL_INTERVAL_MS);
        }

        if (!unreachable.isEmpty()) {
            var ips = unreachable.stream().map(ProvisionedNode::publicIp).toList();
            // This gate polls the management API on each node's PUBLIC address; it does not inspect
            // cloud-init. Naming only cloud-init sent a 2026-08-05 live investigation to the wrong
            // place: the nodes had booted fine and the port was simply firewalled off.
            return new BootstrapError.VmSurfaceFailure(new BootstrapError.DeploymentFailed(sourceName.value(),
                                                                                           unreachable.size()
                                                                                          + " node(s) never answered the management"
                                                                                          + " API on port " + mgmtPort
                                                                                          + ". Unreachable IPs: " + String.join(", ",
                                                                                                                                ips)
                                                                                          + ". Most likely: ingress does not permit " + mgmtPort
                                                                                          + "/tcp from this host (a declared [source.<name>.firewall]"
                                                                                          + " is deny-by-default and Aether never opens the management"
                                                                                          + " port itself), or the runtime failed to start."),
                                                       "/var/log/cloud-init-output.log and the aether-node service").result();
        }

        System.out.printf("  [%s/cloud] All nodes reported healthy%n", sourceName);

        return Result.unitResult();
    }

    private static boolean isHealthy(ProvisionedNode node,
                                     int mgmtPort,
                                     String scheme,
                                     Fn1<Result<String>, String> healthCheck) {
        var url = scheme + "://" + node.publicIp() + ":" + mgmtPort + "/health/live";

        return healthCheck.apply(url)
                          .isSuccess();
    }

    private static Result<Unit> deployDockerSource(SourceName sourceName) {
        System.out.printf("  [%s/docker] Containers already started during provisioning%n", sourceName);

        return Result.unitResult();
    }

    private static Result<Unit> deployForgeSource(SourceName sourceName) {
        System.out.printf("  [%s/forge] Ember cluster managed by forge binary — skipping runtime deploy%n", sourceName);
        System.out.println("  Ensure 'aether forge' is running before cluster formation begins");

        return Result.unitResult();
    }

    /// #1090 — the SSH source's launch, brought level with the cloud start it used to be a
    /// hand-rolled copy of: only THIS source's hosts (exact id attribution, not every `ssh` node
    /// in the context), each with its OWN role (label + `AETHER_ROLE`, else the node classifies
    /// itself as CORE), the image the runtime profile resolves to (never `:latest`), and the
    /// [ClusterIdentityEnv#IDENTITY_VARS] env names the cloud path forwards from the operator's
    /// host env. The container is the only runtime this path can launch: the validator refuses a
    /// JVM or Ember profile on an SSH source at config load (PF-22, before anything provisions),
    /// and this path refuses it by name again rather than silently run it as a container —
    /// installing a JVM unit over SSH is the cloud-init script's job and has no SSH equivalent yet.
    @SuppressWarnings({"JBCT-PAT-01", "JBCT-EX-01"})
    static Result<Unit> deploySshSource(BootstrapContext ctx,
                                        SourceProfile source,
                                        SourceName sourceName,
                                        Fn3<Result<String>, String, String, SshConfig> sshExec,
                                        Fn4<Result<Unit>, String, String, String, SshConfig> scpExec,
                                        Fn1<String, String> envLookup) {
        return deploySshSource(ctx, source, sourceName, _ -> NO_HEALTH_CHECK.result(), sshExec, scpExec, envLookup);
    }

    Cause NO_HEALTH_CHECK = Causes.cause("no health check supplied");

    /// #1543 — the SSH source STARTS each node once: no `docker rm -f`, and a host that already runs an
    /// `aether-node` is refused with a typed error. `healthCheck` is consulted only for a node the
    /// persisted ledger says an earlier run started (`--resume`).
    @SuppressWarnings({"JBCT-PAT-01", "JBCT-EX-01"})
    static Result<Unit> deploySshSource(BootstrapContext ctx,
                                        SourceProfile source,
                                        SourceName sourceName,
                                        Fn1<Result<String>, String> healthCheck,
                                        Fn3<Result<String>, String, String, SshConfig> sshExec,
                                        Fn4<Result<Unit>, String, String, String, SshConfig> scpExec,
                                        Fn1<String, String> envLookup) {
        var sshConfig = buildSshConfig(source);
        var clusterName = ctx.config().cluster().name();
        var peersValue = String.join(",", buildThreePartPeers(ctx));
        var clusterSecret = ctx.clusterSecret();
        var clusterPort = ctx.config().operations().ports().cluster();
        var managementPort = ctx.config().operations().ports().management();
        var nodeIndex = 0;

        for (var node : ctx.nodes()) {
            if (!node.serverId().equals("ssh") || !BootstrapPhaseProvision.belongsTo(node.nodeId(), sourceName)) {
                nodeIndex++;
                continue;
            }

            var skip = alreadyStartedAndHealthy(ctx, node, healthCheck);

            if (skip.isFailure()) {
                return skip.map(_ -> Unit.unit());
            }

            if (skip.unwrap()) {
                nodeIndex++;
                continue;
            }

            var index = nodeIndex;
            var result = BootstrapPhaseProvision.nodeRole(node.nodeId(),
                                                          sourceName)
                                                .flatMap(role -> sshContainerImage(ctx,
                                                                                   source,
                                                                                   role,
                                                                                   node.nodeId()).flatMap(image -> NodeConfigBuilder.compose(ctx,
                                                                                                                                             source,
                                                                                                                                             index,
                                                                                                                                             role,
                                                                                                                                             Option.empty(),
                                                                                                                                             Option.some(clusterSecret))
                                                                                                                                    .flatMap(doc -> deploySshNode(node,
                                                                                                                                                                  TomlWriter.toToml(doc),
                                                                                                                                                                  sshConfig,
                                                                                                                                                                  buildSshStartCommand(image,
                                                                                                                                                                                       clusterName,
                                                                                                                                                                                       node.nodeId(),
                                                                                                                                                                                       role,
                                                                                                                                                                                       sourceName,
                                                                                                                                                                                       source.knownZone(),
                                                                                                                                                                                       clusterPort,
                                                                                                                                                                                       managementPort,
                                                                                                                                                                                       peersValue,
                                                                                                                                                                                       envLookup,
                                                                                                                                                                                       NodeUserDataRenderer.backupPath(doc)),
                                                                                                                                                                  clusterSecret,
                                                                                                                                                                  envLookup,
                                                                                                                                                                  sshExec,
                                                                                                                                                                  scpExec))));

            if (result.isFailure()) {
                return result.fold(cause -> classifyStartFailure(node, cause.message(), cause).result(),
                                   Result::success);
            }

            recordStarted(ctx, node);
            nodeIndex++;
        }

        System.out.printf("  [%s/ssh] Deployed runtime to SSH nodes%n", sourceName);

        return Result.unitResult();
    }

    /// The image for THIS role's runtime profile — the same resolution the cloud path makes, per
    /// role rather than for CORE only, and refusing a non-container runtime instead of ignoring it.
    private static Result<String> sshContainerImage(BootstrapContext ctx,
                                                    SourceProfile source,
                                                    NodeRole role,
                                                    String nodeId) {
        var runtimeRef = Option.option(source.roles().get(role)).map(RoleSubTable::runtimeRef);
        var profile = runtimeRef.flatMap(ref -> Option.option(ctx.config().runtimes().get(ref)));
        var type = profile.map(RuntimeProfile::type).or(RuntimeType.CONTAINER);

        if (type != RuntimeType.CONTAINER) {
            return new BootstrapError.DeploymentFailed(nodeId,
                                                       "SSH source '" + sourceNameOf(source)
                                                      + "' declares runtime '" + runtimeRef.or("?")
                                                      + "' of type " + type
                                                      + "; only CONTAINER can be launched over SSH in this release (#1090)").result();
        }

        return Result.success(profile.flatMap(p -> NodeUserDataRenderer.pinnedImage(p,
                                                                                    clusterVersion(ctx)))
                                     .or(derivedImage(ctx)));
    }

    private static String sourceNameOf(SourceProfile source) {
        return source.name()
                     .value();
    }

    /// One launch line, built from the SAME builder the cloud start uses ([#buildStartCommand]),
    /// so role label, `AETHER_ROLE`, node id, identity allow-list and image are threaded once. The
    /// prefix creates the config dir (the scp before it needs it) and pulls the resolved image; the
    /// builder's guard REFUSES a host that already holds an `aether-node` — a re-run is never an
    /// "idempotent" relaunch (#1543), because that would be a same-NodeId restart.
    static String buildSshStartCommand(String image,
                                       ClusterName clusterName,
                                       String nodeId,
                                       NodeRole role,
                                       SourceName source,
                                       Option<String> zone,
                                       int clusterPort,
                                       int managementPort,
                                       String peers,
                                       Fn1<String, String> envLookup,
                                       Option<String> backupPath) {
        return "mkdir -p /opt/aether/config && docker pull " + image
             + " && " + buildStartCommand(image,
                                          clusterName,
                                          nodeId,
                                          role,
                                          source,
                                          zone,
                                          clusterPort,
                                          managementPort,
                                          peers,
                                          envLookup,
                                          backupPath);
    }

    @SuppressWarnings("JBCT-EX-01")
    private static Result<Unit> deploySshNode(ProvisionedNode node,
                                              String nodeConfig,
                                              SshConfig sshConfig,
                                              String startCommand,
                                              String clusterSecret,
                                              Fn1<String, String> envLookup,
                                              Fn3<Result<String>, String, String, SshConfig> sshExec,
                                              Fn4<Result<Unit>, String, String, String, SshConfig> scpExec) {
        // The config dir must exist before the scp lands in it; the launch line recreates it harmlessly.
        return sshExec.apply(node.publicIp(),
                             "mkdir -p /opt/aether/config",
                             sshConfig)
                      .flatMap(_ -> writeNodeConfigToTemp(node.nodeId(),
                                                          nodeConfig))
                      .flatMap(tempPath -> scpExec.apply(tempPath.toString(),
                                                         node.publicIp(),
                                                         "/opt/aether/config/aether.toml",
                                                         sshConfig))
                      .flatMap(_ -> pushClusterSecret(node.nodeId(),
                                                      node.publicIp(),
                                                      false,
                                                      clusterSecret,
                                                      envLookup,
                                                      sshConfig,
                                                      scpExec))
                      .flatMap(_ -> sshExec.apply(node.publicIp(),
                                                  startCommand,
                                                  sshConfig))
                      .mapToUnit();
    }

    /// Pushes the cluster secret and each credential the operator's environment sets (the raw values) to their STAGED paths,
    /// each a `0600` file via the injected scp (#828); the CLI-host temp copies are created owner-only and deleted afterwards. A
    /// value with a line break is refused rather than truncated, and so are a conflicting, unreadable or empty `NAME_FILE`.
    @SuppressWarnings("JBCT-EX-01")
    static Result<Unit> pushClusterSecret(String nodeId,
                                          String host,
                                          boolean jvm,
                                          String clusterSecret,
                                          Fn1<String, String> envLookup,
                                          SshConfig sshConfig,
                                          Fn4<Result<Unit>, String, String, String, SshConfig> scpExec) {
        var pushes = new java.util.LinkedHashMap<String, String>();

        pushes.put(ClusterSecretSource.SECRET_ENV, clusterSecret);
        for (var name : deliveredFiles(envLookup).stream()
                                      .filter(n -> !n.equals(ClusterSecretSource.SECRET_ENV))
                                      .toList()) {
            var resolved = ClusterSecretSource.resolve(envLookup, name);

            if (resolved.isFailure()) {
                return new BootstrapError.DeploymentFailed(nodeId, resolved.fold(Cause::message, _ -> "")).result();
            }

            resolved.unwrap().onPresent(value -> pushes.put(name, value));
        }

        if (pushes.values().stream().anyMatch(v -> v.indexOf('\n') >= 0 || v.indexOf('\r') >= 0)) {
            return new BootstrapError.DeploymentFailed(nodeId,
                                                       "a credential contains a line break; it cannot be delivered as a file").result();
        }

        Result<Unit> result = Result.unitResult();

        for (var entry : pushes.entrySet()) {
            result = result.flatMap(_ -> pushFile(nodeId,
                                                  host,
                                                  stagedPath(entry.getKey(), jvm),
                                                  entry.getValue(),
                                                  sshConfig,
                                                  scpExec));
        }

        return result;
    }

    private static Result<Unit> pushFile(String nodeId,
                                         String host,
                                         String remotePath,
                                         String content,
                                         SshConfig sshConfig,
                                         Fn4<Result<Unit>, String, String, String, SshConfig> scpExec) {
        return writeNodeConfigToTemp(nodeId, content).flatMap(tempPath -> {
            var pushed = scpExec.apply(tempPath.toString(), host, remotePath, sshConfig);

            Result.lift(e -> tempConfigFailure(nodeId, e.getMessage()), () -> Files.deleteIfExists(tempPath));

            return pushed;
        });
    }

    private static Result<Path> writeNodeConfigToTemp(String nodeId, String content) {
        // #287: the temp aether.toml carries cluster_secret before it is scp'd to the node — create
        // it owner-only (0600) on the CLI host.
        return Result.lift(e -> tempConfigFailure(nodeId,
                                                  e.getMessage()),
                           () -> Files.createTempFile("aether-" + nodeId, ".toml"))
                     .flatMap(tempFile -> SecureFiles.writeSecure(tempFile, content)
                                                     .map(_ -> tempFile)
                                                     .mapError(cause -> tempConfigFailure(nodeId,
                                                                                          cause.message())));
    }

    private static BootstrapError.DeploymentFailed tempConfigFailure(String nodeId, String message) {
        return new BootstrapError.DeploymentFailed(nodeId, "Failed to write temp config: " + message);
    }

    private static SshConfig buildSshConfig(SourceProfile source) {
        var user = source.user().or("root");
        var keyPath = source.key().or("~/.ssh/id_rsa");
        var port = source.sshPort().or(22);

        return SshConfig.sshConfig(user, keyPath, port);
    }

    static List<String> buildThreePartPeers(BootstrapContext ctx) {
        var nodes = ctx.nodes();
        var addresses = ctx.addresses();
        var clusterPort = ctx.config().operations().ports().cluster();
        var size = Math.min(nodes.size(), addresses.size());

        return IntStream.range(0, size)
                        .mapToObj(i -> nodes.get(i)
                                            .nodeId() + ":" + addresses.get(i)
                                                                       .publicIp() + ":" + clusterPort)
                        .toList();
    }

    static Result<TomlDocument> composeNodeConfig(BootstrapContext ctx,
                                                  SourceProfile source,
                                                  int nodeIndex,
                                                  NodeRole role,
                                                  Option<String> dockerGid,
                                                  Option<String> clusterSecret) {
        return NodeConfigBuilder.compose(ctx, source, nodeIndex, role, dockerGid, clusterSecret);
    }
}
