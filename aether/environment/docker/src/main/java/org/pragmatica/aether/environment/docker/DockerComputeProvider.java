// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.environment.docker;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

import org.pragmatica.aether.environment.ClusterName;
import org.pragmatica.aether.environment.ClusterSecretSource;
import org.pragmatica.aether.environment.ClusterIdentityEnv;
import org.pragmatica.aether.environment.ComputeProvider;
import org.pragmatica.aether.environment.EnvironmentError;
import org.pragmatica.aether.environment.InstanceId;
import org.pragmatica.aether.environment.InstanceInfo;
import org.pragmatica.aether.environment.InstanceStatus;
import org.pragmatica.aether.environment.InstanceType;
import org.pragmatica.aether.environment.ProviderDefaults;
import org.pragmatica.aether.environment.ProvisionContext;
import org.pragmatica.aether.environment.ProvisionRequest;
import org.pragmatica.aether.environment.ProvisionSpec;
import org.pragmatica.aether.environment.SourceName;
import org.pragmatica.aether.environment.ReadinessPolicy;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.Contract;
import org.pragmatica.lang.Functions.Fn1;
import org.pragmatica.utility.IdGenerator;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import static org.pragmatica.lang.Result.success;


@Contract
/// `hostEnv` is the provisioning host's environment, the one the identity and Docker-infra allow-lists are
/// forwarded from. It is injected so the rule that a node's OWN variables never come from it (#1650) is testable
/// against a host that HAS them, not only against a CI box that happens not to.
public record DockerComputeProvider(DockerCommandRunner runner, DockerConfig config, Fn1<String, String> hostEnv) implements ComputeProvider {
    private static final Logger log = LoggerFactory.getLogger(DockerComputeProvider.class);

    public static Result<DockerComputeProvider> dockerComputeProvider(DockerCommandRunner runner, DockerConfig config) {
        return dockerComputeProvider(runner, config, System::getenv);
    }

    public static Result<DockerComputeProvider> dockerComputeProvider(DockerCommandRunner runner,
                                                                      DockerConfig config,
                                                                      Fn1<String, String> hostEnv) {
        return success(new DockerComputeProvider(runner, config, hostEnv));
    }

    /// Makes sure the configured network exists before any container is started on it (#2131), creating it labelled with `clusterName` when absent.
    public Promise<DockerNetwork.Ensured> ensureNetwork(String clusterName) {
        return DockerNetwork.ensure(runner, config.networkName(), clusterName);
    }

    /// Removes the network named `networkName` (the one the LEDGER recorded, which can differ from the configured one today) if it carries
    /// `clusterName`'s label and is empty; see [DockerNetwork#removeIfOwnedAndEmpty].
    public Promise<DockerNetwork.Removal> removeNetworkIfOwnedAndEmpty(String networkName, String clusterName) {
        return DockerNetwork.removeIfOwnedAndEmpty(runner, networkName, clusterName);
    }

    @Override
    public Promise<InstanceInfo> provision(InstanceType instanceType) {
        var ctx = ProvisionContext.provisionContext(ClusterName.maybeClusterName("default"),
                                                    "core",
                                                    SourceName.DEFAULT,
                                                    ProvisionContext.PROVISIONED_BY_BOOTSTRAP);

        return provision(ProvisionSpec.provisionSpec(instanceType, "docker", "default", ctx).unwrap());
    }

    @Override
    public ProviderDefaults providerDefaults() {
        return ProviderDefaults.providerDefaults("docker", "", "", "", Option.empty(), false);
    }

    /// Docker is an unsized provider: it ignores the resolved instanceSize/zone and builds the container from the request
    /// context, booting the resolved image when the request carries one (#1543 F2) and the configured image otherwise. A SPOT request is rejected loud —
    /// Docker has no spot/preemptible concept and must never silently downgrade.
    @Override
    public Promise<InstanceInfo> createFrom(ProvisionRequest request) {
        if (request.market() instanceof InstanceType.Spot) {
            return SPOT_UNSUPPORTED.promise();
        }

        var unsupported = request.refuseOperationId("docker");

        if (unsupported.isPresent()) {
            return unsupported.unwrap()
                              .promise();
        }

        var preflight = preflightCheck(request);

        if (preflight.isPresent()) {
            return preflight.unwrap();
        }

        var identity = resolveIdentity(request);

        return provisionWithIdentity(request, identity).mapError(DockerComputeProvider::toProvisionError);
    }

    private static final Cause SPOT_UNSUPPORTED = EnvironmentError.provisionFailed(new RuntimeException("Docker has no spot/preemptible product; a SPOT request must not silently downgrade to on-demand"));

    /// Resolve the node identity used as both container name and NodeId. Honors a
    /// caller-supplied `ctx.nodeId()` when present (bootstrap supplies it), otherwise
    /// mints `aether-<cluster>-node-<ulid>` via [IdGenerator]. The cluster segment is
    /// sourced from [#resolveClusterName] (ProvisionContext.clusterName with an
    /// AETHER_CLUSTER_NAME env fallback) so CTM replacements carry the same
    /// `aether-<cluster>-` prefix as their compose-fixed siblings — the orphan sweeper
    /// and `docker kill` prefix-matching keep working.
    private String resolveIdentity(ProvisionRequest request) {
        var cluster = resolveClusterName(request.context(), hostEnv);

        return request.context()
                      .nodeId()
                      .or(() -> IdGenerator.generate(ProvisionContext.coreNodeNamePrefix(cluster)));
    }

    /// Where a provider-minted node finds each credential file (#828): `/tmp/aether-<slug>`, copied in owned by the image's
    /// `aether` user (uid/gid 1000), mode 0400, and named to the node by `<VAR>_FILE`.
    static final String SECRET_DIRECTORY = "/tmp";
    static final int NODE_UID = 1000;

    static String credentialFileName(String plainVar) {
        return "aether-" + ClusterSecretSource.slug(plainVar);
    }

    static String credentialPath(String plainVar) {
        return SECRET_DIRECTORY + "/" + credentialFileName(plainVar);
    }

    private Promise<InstanceInfo> provisionWithIdentity(ProvisionRequest request, String containerName) {
        return resolveCredentials().async()
                                 .flatMap(credentials -> launch(request, containerName, credentials))
                                 .map(containerId -> toProvisionedInfo(containerId, containerName, request))
                                 .flatMap(info -> confirmRunning(info,
                                                                 ReadinessPolicy.dockerDefault()))
                                 .onFailure(cause -> rollbackOnProvisionFailure(containerName, cause));
    }

    /// The credentials this node is minted with, by variable name, from the leader's environment (value or `_FILE`). The
    /// configured `apiKey` is authoritative for `AETHER_API_KEY`. A conflicting, unreadable or empty `_FILE` fails the provision.
    private Result<Map<String, String>> resolveCredentials() {
        var found = new java.util.LinkedHashMap<String, String>();

        for (var name : ClusterSecretSource.FILE_DELIVERED_ENVS) {
            var resolved = ClusterSecretSource.AETHER_API_KEY_ENV.equals(name) && !config.apiKey().isBlank()
                           ? Result.success(Option.some(config.apiKey()))
                           : ClusterSecretSource.resolve(hostEnv, name);

            if (resolved.isFailure()) {
                return resolved.map(_ -> found);
            }

            resolved.unwrap().onPresent(value -> found.put(name, value));
        }

        return Result.success(found);
    }

    /// bootstrap list (3-part `nodeId:host:port` entries) so the new container can join
    /// the existing consensus group. Without peers the container starts with `PEERS=`
    /// (empty), the JVM cold-boots in isolation (`quorate=false, leaderId=none`), and
    /// nginx upstream resolvers in front of the cluster may route real management
    /// traffic to it — returning empty `/api/nodes/lifecycle` snapshots and corrupting
    /// the test view of cluster state.
    ///
    /// Bootstrap-time provisioning (`provisionedBy=bootstrap`) is intentionally exempt
    /// — the first node legitimately has no peers and is responsible for forming the
    /// cluster. Future enhancement: also fail when `bootstrap` is observed after
    /// cluster formation (would require a "formed" signal threaded through here).
    private Option<Promise<InstanceInfo>> preflightCheck(ProvisionRequest request) {
        var ctx = request.context();

        if (!ProvisionContext.PROVISIONED_BY_CTM.equals(ctx.provisionedBy())) {
            return Option.empty();
        }

        if (!ctx.peers().or("").isEmpty()) {
            return Option.empty();
        }

        var message = "DockerComputeProvider.provision rejected: CTM auto-heal requires a non-empty PEERS bootstrap list, "
                    + "but the provided ProvisionContext.peers is absent or empty. Refusing to spawn an orphan container "
                    + "that would cold-boot in isolation and corrupt cluster management views. "
                    + "Caller (ClusterTopologyManager) should defer provisioning until at least one healthy peer is "
                    + "visible in the observed topology.";

        log.warn(message);

        return Option.some(EnvironmentError.provisionFailed(new IllegalStateException(message)).promise());
    }

    /// Rollback hook for partial provisions. When `docker run -d` fails after the container
    /// shell was created (typical for port-bind collisions: the container is in `Created` state
    /// but `docker run` exits non-zero), the orphaned shell stays in Docker's container table
    /// and leaks SWIM gossip into the cluster. Issue `docker rm -f <containerName>` against the
    /// pre-generated name so any partial leftover is evicted before we surface the original
    /// failure to the caller. If the container never reached Created (run aborted earlier),
    /// the rm fails harmlessly and we log a WARN so the gap is explicit, not silent.
    private void rollbackOnProvisionFailure(String containerName, Cause cause) {
        log.warn("Provision failed for container {} ({}); attempting rollback via docker rm -f",
                 containerName,
                 cause.message());
        runner.execute(buildForceRemoveCommand(containerName))
              .onFailure(rollbackCause -> log.warn("Rollback rm -f {} returned non-zero (likely no partial container existed): {}",
                                                   containerName,
                                                   rollbackCause.message()))
              .onSuccess(ignored -> log.info("Rollback removed partial container {}", containerName));
    }

    @Override
    public void resetProvisionerState(Option<ClusterName> clusterName) {
        clusterName.onPresent(this::pruneCtmContainers);
    }

    /// Absent cluster ⇒ no sweep, exactly as the historical blank-string guard did. A prune filtered
    /// on `label=aether.cluster=` with no value matches every CTM container in the daemon regardless
    /// of cluster, so there is no safe unscoped form of this command.
    private void pruneCtmContainers(ClusterName clusterName) {
        runner.execute(buildCtmPruneCommand(clusterName))
              .onFailure(cause -> log.warn("CTM sweep failed for cluster {}: {}",
                                           clusterName,
                                           cause.message()))
              .onSuccess(out -> logSweepOutput(clusterName, out));
    }

    private static void logSweepOutput(ClusterName clusterName, String out) {
        if (!out.isBlank()) {
            log.info("CTM sweep for cluster {}: {}", clusterName, out.strip());
        }
    }

    private static List<String> buildCtmPruneCommand(ClusterName clusterName) {
        return List.of("docker",
                       "container",
                       "prune",
                       "--force",
                       "--filter",
                       "label=aether.cluster=" + clusterName.value(),
                       "--filter",
                       "label=aether.provisioned-by=ctm");
    }

    private static List<String> buildForceRemoveCommand(String containerName) {
        return List.of("docker", "rm", "-f", containerName);
    }

    /// The Docker socket reaches EVERY container on the host, so this provider acts only on its own cluster's: `terminate` reads the
    /// target's `aether.cluster` label first and refuses, before any stop or rm, unless it equals this provider's cluster (an unlabelled
    /// container carries none and is refused too); `list` filters on that label. With no cluster known it does neither (#1543 F2).
    @Override
    public Promise<Unit> terminate(InstanceId instanceId) {
        return ownCluster().async(scopeUnknown(instanceId))
                         .flatMap(cluster -> runner.execute(buildClusterLabelCommand(instanceId))
                                                   .mapError(cause -> toTerminateError(instanceId, cause))
                                                   .flatMap(label -> terminateIfOwn(instanceId,
                                                                                    cluster,
                                                                                    label.strip())));
    }

    private Promise<Unit> terminateIfOwn(InstanceId instanceId, String cluster, String found) {
        if (!cluster.equals(found)) {
            return EnvironmentError.outOfClusterScope(instanceId, cluster, found).promise();
        }

        return runner.execute(buildStopCommand(instanceId))
                     .flatMap(ignored -> runner.execute(buildRemoveCommand(instanceId)))
                     .mapToUnit()
                     .mapError(cause -> toTerminateError(instanceId, cause));
    }

    @Override
    public Promise<List<InstanceInfo>> listInstances() {
        return listInstances(Map.of());
    }

    @Override
    public Promise<List<InstanceInfo>> listInstances(Map<String, String> tagFilter) {
        return ownCluster().async(LIST_SCOPE_UNKNOWN)
                         .flatMap(cluster -> runner.execute(buildFilteredListCommand(tagFilter, cluster))
                                                   .map(DockerComputeProvider::parseContainerList)
                                                   .map(instances -> onlyCluster(instances, cluster))
                                                   .mapError(DockerComputeProvider::toListInstancesError));
    }

    /// The daemon's `--filter` is the scope; this keeps the guarantee in the provider if a row of another cluster ever comes back.
    private static List<InstanceInfo> onlyCluster(List<InstanceInfo> instances, String cluster) {
        return instances.stream()
                        .filter(info -> cluster.equals(info.tags().get("aether.cluster")))
                        .toList();
    }

    /// The cluster this provider is scoped to: the configured one, else the host's `AETHER_CLUSTER_NAME`.
    private Option<String> ownCluster() {
        return Option.option(config.clusterName())
                     .filter(name -> !name.isBlank())
                     .orElse(() -> Option.option(hostEnv.apply("AETHER_CLUSTER_NAME")).filter(name -> !name.isBlank()));
    }

    private static Cause scopeUnknown(InstanceId instanceId) {
        return EnvironmentError.terminateFailed(instanceId,
                                                new IllegalStateException("no cluster scope known (neither the provider config nor AETHER_CLUSTER_NAME names one); "
                                                                         + "refusing to touch a container on a shared Docker host"));
    }

    private static final String NO_SUCH_CONTAINER = "No such container: ";

    private static final Cause LIST_SCOPE_UNKNOWN = EnvironmentError.listInstancesFailed(new IllegalStateException("no cluster scope known (neither the provider config nor AETHER_CLUSTER_NAME names one); "
                                                                                                                  + "refusing to list containers of a shared Docker host"));

    @Override
    public Promise<InstanceInfo> instanceStatus(InstanceId instanceId) {
        var command = buildInspectCommand(instanceId);

        return runner.execute(command)
                     .map(output -> parseInspectOutput(output, instanceId))
                     .mapError(cause -> toStatusError(instanceId, cause));
    }

    @Override
    public Promise<Unit> applyTags(InstanceId id, Map<String, String> tags) {
        return EnvironmentError.operationNotSupported("applyTags (Docker labels are immutable after creation)").promise();
    }

    /// Without credentials, the plain `docker run -d`. With them: `docker create`, the credential files copied in over stdin as a
    /// tar owned by the node user (mode 0400), then `docker start`. A bind mount would name a path on the daemon's host, which
    /// this process (usually itself a container holding the docker socket) cannot write; `docker cp` goes through the daemon.
    /// The values are on no argv and in no container env, and the files live in the container's own layer, so they die with
    /// the container and survive a restart of it.
    private Promise<String> launch(ProvisionRequest request, String containerName, Map<String, String> credentials) {
        return credentials.isEmpty()
               ? runner.execute(buildRunCommand(request, containerName, List.of()))
               : runner.execute(buildCreateCommand(request,
                                                   containerName,
                                                   List.copyOf(credentials.keySet())))
                       .flatMap(id -> copyCredentials(containerName, credentials).flatMap(_ -> runner.execute(List.of("docker",
                                                                                                                      "start",
                                                                                                                      containerName)))
                                                     .map(_ -> id));
    }

    private List<String> buildCreateCommand(ProvisionRequest request, String containerName, List<String> fileVars) {
        var command = new ArrayList<>(buildRunCommand(request, containerName, fileVars));

        command.set(1, "create");
        command.remove(2);

        return List.copyOf(command);
    }

    private Promise<String> copyCredentials(String containerName, Map<String, String> credentials) {
        var files = new java.util.LinkedHashMap<String, byte[]>();

        credentials.forEach((name, value) -> files.put(credentialFileName(name), value.getBytes(StandardCharsets.UTF_8)));

        return runner.execute(List.of("docker", "cp", "-", containerName + ":" + SECRET_DIRECTORY),
                              SingleFileTar.filesTar(files, 0400, NODE_UID, NODE_UID));
    }

    private List<String> buildRunCommand(ProvisionRequest request, String containerName, List<String> fileVars) {
        var ctx = request.context();
        var role = roleOrDefault(ctx);
        var cluster = clusterLabelValue(ctx, hostEnv);
        // NodeId == container name (the resolved identity: caller-supplied ctx.nodeId()
        // or a freshly-minted ULID id). Keeping them equal means `docker kill <nodeId>`
        // resolves to this exact container — no nodeId→container map needed.
        var nodeId = containerName;
        var peers = ctx.peers().or("");
        var coreMax = String.valueOf(ctx.coreMax());
        var provisionedBy = ctx.provisionedBy();
        var command = new ArrayList<>(List.of("docker",
                                              "run",
                                              "-d",
        // Explicit `--restart no` so a host running with a daemon-level
        // `--default-restart-policy` (Docker 28+) cannot silently auto-restart a
        // CTM-launched replacement — that would resurrect a terminally-removed
        // NodeId and violate the terminal-removal invariant.
                                              "--restart",
                                              "no",
                                              "--name",
                                              containerName,
                                              "--hostname",
                                              containerName,
                                              "--network",
                                              config.networkName(),
                                              "-v",
                                              config.socketPath() + ":" + config.socketPath(),
                                              "--label",
                                              "aether.cluster=" + cluster,
                                              "--label",
                                              "aether.role=" + role,
                                              "--label",
                                              "aether.node-id=" + nodeId,
                                              "--label",
                                              "aether.source=" + ctx.sourceName().value(),
                                              "--label",
                                              "aether.provisioned-by=ctm",
                                              "-e",
                                              "NODE_ID=" + nodeId,
                                              "-e",
                                              "AETHER_NODE_ID=" + nodeId,
                                              "-e",
        // Authoritative cluster name: emitted from the SAME source as the
        // `aether.cluster` label above (clusterLabelValue(ctx) →
        // ProvisionContext.clusterName, the KV-bootstrapped name) — NOT
        // forwarded verbatim from the leader's process env. The leader's
        // AETHER_CLUSTER_NAME can legitimately differ from the bootstrapped
        // cluster.name (e.g. compose label `b` vs bootstrap `integration-test`);
        // forwarding it verbatim made the replacement's env disagree with its
        // own label, and the boot guard (Main.verifyClusterLabelConsistency)
        // exited(1) → CTM retried forever → auto-heal storm. Mirrors
        // AETHER_NODE_ID above; the IDENTITY_VARS loop below dedupes via
        // alreadyEmitted().
                                              "AETHER_CLUSTER_NAME=" + cluster,
                                              "-e",
                                              "CLUSTER_PORT=" + config.clusterPort(),
                                              "-e",
                                              "MANAGEMENT_PORT=8080",
                                              "-e",
                                              "PEERS=" + peers,
                                              "-e",
                                              "CORE_MAX=" + coreMax));

        if (!provisionedBy.isEmpty()) {
            command.add("-e");
            command.add("AETHER_PROVISIONED_BY=" + provisionedBy);
        }
        // Wave 2 / W4 (cluster-topology-overhaul spec): the provisioned node's AETHER_ROLE is
        // AUTHORITATIVE from the caller's intent (roleOrDefault(ctx) — the SAME source as the
        // `aether.role` label above), NOT inherited from the provisioning host's process env.
        // Emitted BEFORE the IDENTITY_VARS loop so alreadyEmitted() dedupes the host-env
        // AETHER_ROLE out — a leader's own role can never leak onto a node it mints.
        command.add("-e");
        command.add("AETHER_ROLE=" + role);
        // #1650: the node's OWN source and zone, from the provision context and the placement this request
        // resolved to -- emitted BEFORE the IDENTITY_VARS loop so alreadyEmitted() dedupes the provisioning
        // host's AETHER_SOURCE/AETHER_ZONE out. Inherited, a leader's own source became every node it minted
        // (a node learns its source only from this variable), collapsing a multi-source cluster into one
        // community. A blank zone leaves AETHER_ZONE absent, as the placement label is.
        command.add("-e");
        command.add("AETHER_SOURCE=" + ctx.sourceName().value());
        addZoneEnv(command, request.zone());
        // Single source of truth: propagate the full cluster-identity allow-list
        // (AETHER_CLUSTER_NAME/SECRET/PROVISIONED_BY/API_KEY) then the Docker-infra
        // allow-list (AETHER_DOCKER_NETWORK/DOCKER_GID). A provider-minted replacement
        // has no compose env, so without this its identity goes dark one generation deep
        // (--group-add sees an unresolved ${env:DOCKER_GID}; the next replacement it mints
        // loses identity vars). Dedupe (alreadyEmitted) against vars already emitted above:
        // AETHER_CLUSTER_NAME (from clusterLabelValue(ctx) — authoritative, equals the label),
        // AETHER_PROVISIONED_BY (from ctx.provisionedBy()), AETHER_API_KEY (from config.apiKey()).
        // AETHER_CLUSTER_SECRET is deliberately NOT forwarded (#828): the value would sit on this process's docker argv and in the
        // container's env (`docker inspect`). It travels as a file, see [#launch].
        ClusterIdentityEnv.IDENTITY_VARS.stream()
                                        .filter(name -> !ClusterIdentityEnv.NODE_OWN_VARS.contains(name))
                                        .filter(name -> !ClusterSecretSource.FILE_DELIVERED_ENVS.contains(name))
                                        .forEach(name -> propagateEnvVar(command, name));
        ClusterIdentityEnv.DOCKER_INFRA_VARS.forEach(name -> propagateEnvVar(command, name));
        // #1968: the backup configuration is environment-driven for a Docker node (it has no node TOML of its own), so a
        // replacement inherits it from the provisioning host's environment, and gets a volume for the repository path.
        ClusterIdentityEnv.BACKUP_VARS.forEach(name -> emitBackupVar(command, name));
        addBackupVolume(command, containerName);
        // --- Dev-mode (ISOLATED — never part of IDENTITY_VARS) ---
        // Propagate AETHER_INSECURE_DEV_MODE only when present in env so an auto-healed
        // replacement inherits the dev-mode posture of its siblings (dev-gated routes
        // otherwise 503 on healed nodes). Kept standalone so dev-mode can never silently
        // ride the identity allow-list into a production deploy.
        propagateEnvVar(command, ClusterIdentityEnv.INSECURE_DEV_MODE);
        // Defense-in-depth: never pass an unresolved `${env:...}` literal to `--group-add`
        // (docker rejects it pre-start with exit 125). Treat it as absent.
        if (!config.dockerGid().isEmpty() && !config.dockerGid().startsWith("${env:")) {
            command.add("--group-add");
            command.add(config.dockerGid());
        }

        if (config.exposeHostPorts()) {
            // ULID-minted replacements have no numeric slot, so the old `base + slot`
            // deterministic host-port scheme no longer applies. Publish BOTH in-container
            // ports — management (8080) and app plane (8070) — to ephemeral host ports
            // (`-p 8080`, `-p 8070`); Docker picks free ones. Consumers (the integration
            // harness) discover them via `docker port <name> 8080/tcp` and
            // `docker port <name> 8070/tcp`. The app port MUST be published: once every
            // compose seed has been replaced by a provider-minted node, the app plane is
            // unreachable from the host unless these replacements map their app port.
            command.add("-p");
            command.add("8080");
            command.add("-p");
            command.add("8070");
        }

        addSpecLabels(command, ctx.extraTags());
        addPlacementLabels(command, request.zone());
        for (var name : fileVars) {
            command.add("-e");
            command.add(ClusterSecretSource.fileVar(name) + "=" + credentialPath(name));
        }

        command.add(imageFor(request));

        return List.copyOf(command);
    }

    /// #1543 F2: the image the request resolved (a docker source's runtime profile pin at the committed version) wins over the single
    /// configured image, which stays the answer for every request that carries none (bootstrap seed, no committed TOML).
    private String imageFor(ProvisionRequest request) {
        return request.image()
                      .isBlank()
               ? config.imageName()
               : request.image();
    }

    /// A per-node named volume for the backup repository, only when the backup is enabled with a path in the environment
    /// being forwarded. The repository is `<path>/kv-backup`; without a volume it lives in the container's writable layer and
    /// dies with the node, and a path the image does not own is root-owned and unwritable by the node user. The image owns
    /// `/data`, so a path under it mounts `/data` (the volume is initialised from the image's ownership); any other path
    /// is mounted as given. Per node, never shared: two nodes must not write one git working tree.
    private void addBackupVolume(ArrayList<String> command, String containerName) {
        var enabled = Boolean.parseBoolean(backupValue(ClusterIdentityEnv.BACKUP_ENABLED));
        var path = backupValue(ClusterIdentityEnv.BACKUP_PATH);

        if (!enabled || path.isBlank()) {
            return;
        }

        var target = path.startsWith("/data/") || path.equals("/data")
                     ? "/data"
                     : path;

        command.add("-v");
        command.add(containerName + "-backup:" + target);
    }

    /// The backup variable from the leader's EFFECTIVE `[backup]` (whatever its source) when one was handed in, else from the
    /// provisioning host's environment. Never a mix: a configured leader's backup is that whole section.
    private String backupValue(String name) {
        return config.backupEnv()
                     .isEmpty()
               ? Option.option(hostEnv.apply(name)).or("")
               : config.backupEnv()
                       .getOrDefault(name, "");
    }

    private void emitBackupVar(ArrayList<String> command, String name) {
        var value = backupValue(name);

        if (!value.isEmpty()) {
            command.add("-e");
            command.add(name + "=" + value);
        }
    }

    private void propagateEnvVar(ArrayList<String> command, String name) {
        if (alreadyEmitted(command, name)) {
            return;
        }

        var value = hostEnv.apply(name);

        if (value != null && !value.isEmpty()) {
            command.add("-e");
            command.add(name + "=" + value);
        }
    }

    /// True when `-e <name>=...` was already appended (e.g. AETHER_API_KEY from
    /// `config.apiKey()` or AETHER_PROVISIONED_BY from `ctx.provisionedBy()`), so the
    /// allow-list loop never double-emits a var that was set explicitly upstream.
    private static boolean alreadyEmitted(ArrayList<String> command, String name) {
        var prefix = name + "=";

        return command.stream()
                      .anyMatch(arg -> arg.startsWith(prefix));
    }

    private static void addSpecLabels(ArrayList<String> command, Map<String, String> tags) {
        tags.entrySet()
            .stream()
            .filter(DockerComputeProvider::isCustomLabel)
            .forEach(entry -> addLabelArgs(command, entry));
    }

    private static boolean isCustomLabel(Map.Entry<String, String> entry) {
        return ! entry.getKey()
                      .startsWith("aether.");
    }

    private static void addLabelArgs(ArrayList<String> command, Map.Entry<String, String> entry) {
        command.add("--label");
        command.add(entry.getKey() + "=" + entry.getValue());
    }

    private static void addZoneEnv(ArrayList<String> command, String zone) {
        if (!zone.isBlank()) {
            command.add("-e");
            command.add("AETHER_ZONE=" + zone);
        }
    }

    private static void addPlacementLabels(ArrayList<String> command, String zone) {
        if (!zone.isBlank()) {
            addPlacementLabel(command, "zone", zone);
        }
    }

    private static void addPlacementLabel(ArrayList<String> command, String key, String value) {
        command.add("--label");
        command.add("aether.placement." + key + "=" + value);
    }

    private static List<String> buildStopCommand(InstanceId instanceId) {
        return List.of("docker", "stop", instanceId.value());
    }

    private static List<String> buildRemoveCommand(InstanceId instanceId) {
        return List.of("docker", "rm", instanceId.value());
    }

    private static List<String> buildFilteredListCommand(Map<String, String> tagFilter, String cluster) {
        var command = new ArrayList<>(List.of("docker",
                                              "ps",
                                              "-a",
                                              "--no-trunc",
                                              "--filter",
                                              "label=aether.cluster=" + cluster));

        tagFilter.forEach((key, value) -> addFilterArgs(command, key, value));
        command.addAll(List.of("--format",
                               "{{.ID}}\t{{.Names}}\t{{.State}}\t{{.Label \"aether.cluster\"}}\t{{.Label \"aether.role\"}}\t{{.Label \"aether.node-id\"}}"));

        return List.copyOf(command);
    }

    /// The target's `aether.cluster` label, empty when it carries none; fails when the container does not exist.
    private static List<String> buildClusterLabelCommand(InstanceId instanceId) {
        return List.of("docker",
                       "inspect",
                       "--format",
                       "{{with index .Config.Labels \"aether.cluster\"}}{{.}}{{end}}",
                       instanceId.value());
    }

    private static void addFilterArgs(ArrayList<String> command, String key, String value) {
        command.add("--filter");
        command.add("label=" + key + "=" + value);
    }

    private static List<String> buildInspectCommand(InstanceId instanceId) {
        return List.of("docker",
                       "inspect",
                       "--type",
                       "container",
                       "--format",
                       "{{.State.Status}}\t{{.Name}}\t{{.Config.Hostname}}\t{{.Id}}\t"
                      + "{{with index .Config.Labels \"aether.cluster\"}}{{.}}{{end}}\t"
                      + "{{with index .Config.Labels \"aether.role\"}}{{.}}{{end}}\t"
                      + "{{with index .Config.Labels \"aether.node-id\"}}{{.}}{{end}}",
                       instanceId.value());
    }

    private InstanceInfo toProvisionedInfo(String containerId, String containerName, ProvisionRequest request) {
        // Provider-minted replacements are reached on the Docker overlay network at
        // the container's own ports (mgmt 8080, app 8070), addressed by container name
        // == NodeId. Host-mapped per-slot ports were a seed-only convenience; ULID
        // replacements carry no slot, so report the overlay-reachable form.
        var addresses = List.of(containerName + ":8080", containerName + ":8070");
        var tags = buildInstanceTags(request, containerName, hostEnv);
        // Created, not yet confirmed live: report PROVISIONING. confirmRunning() polls
        // `docker inspect` and re-stamps this to RUNNING only after the container actually
        // reaches `running`, or FAILS the provision if it never does (no phantom success).
        return new InstanceInfo(new InstanceId(containerId),
                                InstanceStatus.PROVISIONING,
                                addresses,
                                request.market(),
                                tags,
                                Option.some(containerName),
                                org.pragmatica.lang.Option.none());
    }

    /// Package-private so the cluster resolution on the tags path is testable: the returned `InstanceInfo` is re-stamped from `docker inspect`.
    static Map<String, String> buildInstanceTags(ProvisionRequest request,
                                                 String containerName,
                                                 Fn1<String, String> hostEnv) {
        var ctx = request.context();
        var role = roleOrDefault(ctx);
        var cluster = clusterLabelValue(ctx, hostEnv);
        // NodeId == container name (see buildRunCommand). Tags expose this to the
        // CTM bookkeeping layer so observed/desired reconciliation aligns with the
        // identity the container actually boots with.
        return Map.of("aether.cluster", cluster, "aether.role", role, "aether.node-id", containerName);
    }

    private static String roleOrDefault(ProvisionContext ctx) {
        return ctx.role()
                  .isEmpty()
               ? "core"
               : ctx.role();
    }

    /// Resolution chain: the provisioning context, then AETHER_CLUSTER_NAME — the fallback covers
    /// compose-only deployments that never ran `aether cluster bootstrap`, so a CTM-provisioned
    /// replacement still gets a matching `aether.cluster=<name>` label (the integration-test compose
    /// files set the env to `a` / `b` so cluster A/B replacements carry their siblings' label).
    /// Ends [Option#empty] with no cluster anywhere, mirroring the cloud providers rather than
    /// silently mislabeling the node `default`.
    ///
    /// #2149: the environment is the provider's injected `hostEnv`, like every other host read here, so a test (or an embedder)
    /// that supplies one is not at the mercy of the real process environment.
    private static Option<ClusterName> resolveClusterName(ProvisionContext ctx, Fn1<String, String> hostEnv) {
        return ctx.clusterName()
                  .orElse(() -> ClusterName.maybeClusterName(hostEnv.apply("AETHER_CLUSTER_NAME")));
    }

    /// The label/env rendering of [#resolveClusterName]. An unresolved cluster renders as the EMPTY
    /// string — byte-identical to the historical fall-through, so `aether.cluster=` and
    /// `AETHER_CLUSTER_NAME=` are emitted empty and the node-side boot gate
    /// (`Main.verifyClusterNamePresent`) still fails loud on them.
    private static String clusterLabelValue(ProvisionContext ctx, Fn1<String, String> hostEnv) {
        return resolveClusterName(ctx, hostEnv).map(ClusterName::value)
                                 .or("");
    }

    static List<InstanceInfo> parseContainerList(String output) {
        if (output.isEmpty()) {
            return List.of();
        }

        return Arrays.stream(output.split("\n"))
                     .filter(line -> !line.isBlank())
                     .map(DockerComputeProvider::parseContainerLine)
                     .toList();
    }

    static InstanceInfo parseContainerLine(String line) {
        var parts = line.split("\t", -1);
        var id = safePart(parts, 0);
        var name = safePart(parts, 1);
        var state = safePart(parts, 2);
        var cluster = safePart(parts, 3);
        var role = safePart(parts, 4);
        var nodeId = safePart(parts, 5);
        var tags = Map.of("aether.cluster", cluster, "aether.role", role, "aether.node-id", nodeId);

        return new InstanceInfo(new InstanceId(id),
                                mapDockerState(state),
                                List.of(),
                                InstanceType.ON_DEMAND,
                                tags,
                                nodeId.isEmpty()
                                ? Option.none()
                                : Option.some(nodeId),
                                org.pragmatica.lang.Option.none());
    }

    private static String safePart(String[] parts, int index) {
        return index < parts.length
               ? parts[index]
               : "";
    }

    static InstanceInfo parseInspectOutput(String output, InstanceId instanceId) {
        var parts = output.split("\t", -1);
        var state = safePart(parts, 0);
        var name = safePart(parts, 1).replaceFirst("^/", "");
        var nodeId = safePart(parts, 6);
        var tags = Map.of("aether.cluster",
                          safePart(parts, 4),
                          "aether.role",
                          safePart(parts, 5),
                          "aether.node-id",
                          nodeId);

        return new InstanceInfo(instanceId,
                                mapDockerState(state),
                                List.of(name),
                                InstanceType.ON_DEMAND,
                                tags,
                                nodeId.isEmpty()
                                ? Option.none()
                                : Option.some(nodeId),
                                Option.none());
    }

    /// Docker's documented `ContainerState.Status` values. Any value not listed here maps to
    /// [InstanceStatus#UNKNOWN] (#1049): reading it as terminated drops an auto-heal replacement that may
    /// still exist.
    static InstanceStatus mapDockerState(String dockerState) {
        return switch (dockerState) {
            case "created", "restarting" -> InstanceStatus.PROVISIONING;
            case "running" -> InstanceStatus.RUNNING;
            case "paused", "removing", "exited" -> InstanceStatus.STOPPING;
            case "dead" -> InstanceStatus.TERMINATED;
            default -> InstanceStatus.UNKNOWN;
        };
    }

    /// Deliberately does NOT carry a requested instance type / zone, unlike the four cloud
    /// providers. Docker has no instance-type catalogue to be retired from and no location to vary
    /// availability by — `instanceSize` here selects a local container shape, so naming it would
    /// point the operator at a catalogue that does not exist.
    private static EnvironmentError toProvisionError(Cause cause) {
        // #1111: the container EXISTS (it was created, then failed readiness): the typed cause reaches the caller, never flattened into a rejection.
        if (cause instanceof EnvironmentError.ProvisionReadinessTimeout timeout) {
            return timeout;
        }

        return EnvironmentError.provisionFailed(new RuntimeException(cause.message()));
    }

    /// #3413 P8d: `docker inspect --type container <id>` answers an absent container with `No such container: <id>` (exit 1), which is
    /// the daemon's answer, not a failure to ask, so it maps to [EnvironmentError.InstanceNotFound]; any other failure (daemon
    /// unreachable, permission) stays a [EnvironmentError.ProvisionFailed]. The text is [unverified: Docker CLI versions other than
    /// those DockerInstanceStatusDaemonTest records].
    private static EnvironmentError toStatusError(InstanceId instanceId, Cause cause) {
        if (cause.message().contains(NO_SUCH_CONTAINER + instanceId.value())) {
            return EnvironmentError.instanceNotFound(instanceId);
        }

        return toProvisionError(cause);
    }

    private static EnvironmentError toTerminateError(InstanceId instanceId, Cause cause) {
        return EnvironmentError.terminateFailed(instanceId, new RuntimeException(cause.message()));
    }

    private static EnvironmentError toListInstancesError(Cause cause) {
        return EnvironmentError.listInstancesFailed(new RuntimeException(cause.message()));
    }
}
