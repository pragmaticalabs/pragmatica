// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.

package org.pragmatica.aether.environment.docker;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.pragmatica.aether.environment.EnvironmentError;
import org.pragmatica.aether.environment.InstanceId;
import org.pragmatica.aether.environment.InstanceStatus;
import org.pragmatica.aether.environment.InstanceType;
import org.pragmatica.aether.environment.MarketOptions;
import org.pragmatica.aether.environment.PlacementHint;
import org.pragmatica.aether.environment.ProvisionContext;
import org.pragmatica.aether.environment.ProvisionRequest;
import org.pragmatica.aether.environment.ProvisionSpec;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Unit;

import java.util.ArrayList;
import java.util.LinkedList;
import java.util.List;
import java.util.Map;
import java.util.Queue;

import static org.pragmatica.aether.environment.ClusterName.clusterName;
import static org.pragmatica.aether.environment.ClusterName.maybeClusterName;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.fail;
import static org.pragmatica.aether.environment.SourceName.sourceNameOrDefault;

class DockerComputeProviderTest {

    private static final DockerConfig CONFIG = DockerConfig.dockerConfig().unwrap();
    // Docker 29.2.1 texts [unverified: other CLI versions, #3413 G18]; the real-daemon test records the version it ran against.
    private static final String NO_SUCH_CONTAINER = "Docker command failed (exit 1): []\nError response from daemon: No such container: gone";
    private static final String DAEMON_UNREACHABLE = "Docker command failed (exit 1): Cannot connect to the Docker daemon at unix:///var/run/docker.sock. Is the docker daemon running?";

    /// `docker inspect` output reporting a RUNNING container, as parsed by
    /// `parseInspectOutput`: `{{.State.Status}}\t{{.Name}}\t{{.Config.Hostname}}\t{{.Id}}`.
    /// confirmRunning() issues this read right after `docker run`, so provisioning tests
    /// must queue it to let infra-readiness confirmation pass.
    private static final String RUNNING_INSPECT = "running\t/aether-node\taether-node\tabc";

    private TestDockerCommandRunner testRunner;
    private DockerComputeProvider provider;

    @BeforeEach
    void setUp() {
        testRunner = new TestDockerCommandRunner();
        // The build machine may export the cluster secret; a test must state its environment, not inherit one (SF4).
        provider = DockerComputeProvider.dockerComputeProvider(testRunner, CONFIG, DockerComputeProviderTest::hostEnvWithoutSecret).unwrap();
    }

    @Nested
    class CreateFromTests {

        /// G1-a: Docker is handed no operation id by `provision` and refuses one it is handed anyway, typed, before any docker command.
        @Test
        void createFrom_operationId_refusedTypedBeforeDockerRun() {
            var context = ProvisionContext.forBootstrap(clusterName("c").unwrap(), "core", sourceNameOrDefault("s"), "n0");
            var request = new ProvisionRequest(InstanceType.ON_DEMAND, "docker", "", "",
                                               Option.empty(), MarketOptions.ON_DEMAND, context).named();

            provider.createFrom(request)
                    .await()
                    .onSuccess(info -> assertThat(info).isNull())
                    .onFailure(cause -> assertThat(cause).isInstanceOf(EnvironmentError.OperationIdUnsupported.class));

            assertThat(testRunner.allCommands).as("a refused operation id must not issue any docker command").isEmpty();
        }

        @Test
        void createFrom_spotRequest_rejectedLoudBeforeDockerRun() {
            // Docker has no spot concept; a SPOT request must fail loud, never issue a docker run.
            var context = ProvisionContext.forBootstrap(clusterName("c").unwrap(), "spot", sourceNameOrDefault("s"), "n0");
            var request = new ProvisionRequest(InstanceType.SPOT, "docker", "", "",
                                               Option.empty(), MarketOptions.spot(), context);

            provider.createFrom(request)
                    .await()
                    .onSuccess(info -> assertThat(info).isNull())
                    .onFailure(DockerComputeProviderTest::assertProvisionFailedError);

            assertThat(testRunner.allCommands).as("spot request must not issue any docker command").isEmpty();
        }
    }

    @Nested
    class ImageTests {

        @Test
        void provision_specCarriesAnImage_runsThatImageNotTheConfiguredOne() {
            testRunner.queuedResponses.add(Promise.success("container-id-img"));
            testRunner.queuedResponses.add(Promise.success(RUNNING_INSPECT));

            provider.provision(specWith(Option.some("registry/aether-node:1.1.0")))
                    .await()
                    .onFailure(cause -> fail("Expected success but got: " + cause.message()));

            assertThat(testRunner.allCommands.getFirst().getLast()).isEqualTo("registry/aether-node:1.1.0");
        }

        @Test
        void provision_specCarriesNoImage_runsTheConfiguredImage() {
            testRunner.queuedResponses.add(Promise.success("container-id-img"));
            testRunner.queuedResponses.add(Promise.success(RUNNING_INSPECT));

            provider.provision(specWith(Option.empty()))
                    .await()
                    .onFailure(cause -> fail("Expected success but got: " + cause.message()));

            assertThat(testRunner.allCommands.getFirst().getLast()).isEqualTo(CONFIG.imageName());
        }

        private ProvisionSpec specWith(Option<String> image) {
            var ctx = ProvisionContext.provisionContext(maybeClusterName("test-cluster"), "core", sourceNameOrDefault("default"),
                                                         ProvisionContext.PROVISIONED_BY_BOOTSTRAP);
            var spec = ProvisionSpec.provisionSpec(InstanceType.ON_DEMAND, "docker", "default", ctx).unwrap();

            return image.fold(() -> spec, spec::withImage);
        }
    }

    @Nested
    class BuildRunCommandTests {

        @Test
        void buildRunCommand_exposeHostPortsFalse_doesNotAddPortMapping() {
            testRunner.queuedResponses.add(Promise.success("container-id-0"));
            testRunner.queuedResponses.add(Promise.success(RUNNING_INSPECT));

            provider.provision(InstanceType.ON_DEMAND)
                    .await()
                    .onFailure(cause -> fail("Expected success but got: " + cause.message()));

            assertThat(testRunner.allCommands.getFirst()).doesNotContain("-p");
        }

        @Test
        void buildRunCommand_exposeHostPortsTrue_publishesEphemeralManagementAndAppPorts() {
            var exposingConfig = DockerConfig.dockerConfig("aether-node:local",
                                                            "aether-network",
                                                            5160,
                                                            8080,
                                                            6000,
                                                            "/var/run/docker.sock",
                                                            "",
                                                            "",
                                                            true)
                                              .unwrap();
            var exposingRunner = new TestDockerCommandRunner();
            exposingRunner.queuedResponses.add(Promise.success("container-id-0"));
            exposingRunner.queuedResponses.add(Promise.success(RUNNING_INSPECT));
            var exposingProvider = DockerComputeProvider.dockerComputeProvider(exposingRunner, exposingConfig, DockerComputeProviderTest::hostEnvWithoutSecret).unwrap();

            exposingProvider.provision(InstanceType.ON_DEMAND)
                            .await()
                            .onFailure(cause -> fail("Expected success but got: " + cause.message()));

            // KSUID-minted replacements have no numeric slot, so BOTH in-container ports —
            // management (8080) and app plane (8070) — are published to ephemeral host ports
            // (`-p 8080`, `-p 8070`) rather than `base + slot`. The app port MUST be present:
            // once every compose seed is replaced by a minted node, the app plane is only
            // host-reachable if these replacements map it.
            var command = exposingRunner.allCommands.getFirst();
            assertThat(command).containsSequence("-p", "8080");
            assertThat(command).containsSequence("-p", "8070");
            assertThat(command.stream().filter("-p"::equals).count()).isEqualTo(2);
        }

        @Test
        void buildRunCommand_exposeHostPortsFalse_publishesNeitherManagementNorAppPort() {
            testRunner.queuedResponses.add(Promise.success("container-id-0"));
            testRunner.queuedResponses.add(Promise.success(RUNNING_INSPECT));

            provider.provision(InstanceType.ON_DEMAND)
                    .await()
                    .onFailure(cause -> fail("Expected success but got: " + cause.message()));

            // exposeHostPorts=false → no `-p` at all, so neither the management (8080) nor
            // the app (8070) in-container port is mapped to a host port.
            var command = testRunner.allCommands.getFirst();
            assertThat(command).doesNotContain("-p");
            assertThat(command).doesNotContain("8080");
            assertThat(command).doesNotContain("8070");
        }

        @Test
        void buildRunCommand_twoProvisions_mintDistinctKsuidNames() {
            var exposingRunner = new TestDockerCommandRunner();
            var exposingProvider = DockerComputeProvider.dockerComputeProvider(exposingRunner, CONFIG, DockerComputeProviderTest::hostEnvWithoutSecret).unwrap();

            exposingRunner.queuedResponses.add(Promise.success("container-id-0"));
            exposingRunner.queuedResponses.add(Promise.success(RUNNING_INSPECT));
            exposingProvider.provision(InstanceType.ON_DEMAND).await();
            var firstName = nameArg(exposingRunner.allCommands.getFirst());

            exposingRunner.queuedResponses.add(Promise.success("container-id-1"));
            exposingRunner.queuedResponses.add(Promise.success(RUNNING_INSPECT));
            exposingProvider.provision(InstanceType.ON_DEMAND).await();
            var secondName = nameArg(exposingRunner.allCommands.get(2));

            // Each provision mints a fresh KSUID identity — no slot reuse, always distinct.
            assertThat(firstName).startsWith("aether-default-node-");
            assertThat(secondName).startsWith("aether-default-node-");
            assertThat(firstName).isNotEqualTo(secondName);
        }

        @Test
        void buildRunCommand_always_setsExplicitRestartNo() {
            testRunner.queuedResponses.add(Promise.success("container-id-0"));
            testRunner.queuedResponses.add(Promise.success(RUNNING_INSPECT));

            provider.provision(InstanceType.ON_DEMAND)
                    .await()
                    .onFailure(cause -> fail("Expected success but got: " + cause.message()));

            // Explicit `--restart no` guards against a daemon-level default-restart-policy
            // resurrecting a terminally-removed NodeId.
            assertThat(testRunner.allCommands.getFirst()).containsSequence("--restart", "no");
        }
    }

    @Nested
    class ProvisionTests {

        @Test
        void provision_success_returnsInstanceInfo() {
            testRunner.queuedResponses.add(Promise.success("abc123def456"));
            testRunner.queuedResponses.add(Promise.success(RUNNING_INSPECT));

            provider.provision(InstanceType.ON_DEMAND)
                    .await()
                    .onFailure(cause -> fail("Expected success but got: " + cause.message()))
                    .onSuccess(DockerComputeProviderTest::assertProvisionedInstance);
        }

        @Test
        void provision_withSpec_passesTagsToCommand() {
            testRunner.queuedResponses.add(Promise.success("container-id-1"));
            testRunner.queuedResponses.add(Promise.success(RUNNING_INSPECT + "\ttest-cluster\tworker\taether-node"));
            var ctx = ProvisionContext.provisionContext(maybeClusterName("test-cluster"), "worker", sourceNameOrDefault("default"),
                                                         ProvisionContext.PROVISIONED_BY_BOOTSTRAP);
            var spec = ProvisionSpec.provisionSpec(InstanceType.ON_DEMAND, "docker", "staging", ctx).unwrap();

            provider.provision(spec)
                    .await()
                    .onFailure(cause -> fail("Expected success but got: " + cause.message()))
                    .onSuccess(info -> assertThat(info.tags().get("aether.cluster")).isEqualTo("test-cluster"));

            assertThat(testRunner.allCommands.getFirst()).isNotEmpty();
            assertThat(testRunner.allCommands.getFirst()).contains("--network", "aether-network");
        }

        @Test
        void provision_failure_mapsToEnvironmentError() {
            testRunner.nextResponse = new DockerError.CommandExecutionFailed(new RuntimeException("connection refused")).promise();

            provider.provision(InstanceType.ON_DEMAND)
                    .await()
                    .onSuccess(info -> assertThat(info).isNull())
                    .onFailure(DockerComputeProviderTest::assertProvisionFailedError);
        }

        @Test
        void provision_containerNeverReachesRunning_failsWithReadinessTimeout() {
            // docker run succeeds, but inspect reports `exited` (boot crash). confirmRunning
            // must FAIL the provision (not phantom-succeed) and trigger a rollback rm -f.
            testRunner.queuedResponses.add(Promise.success("crashed-container-id"));
            testRunner.queuedResponses.add(Promise.success("exited\t/aether-node\taether-node\tcrashed-container-id"));
            testRunner.queuedResponses.add(Promise.success("removed"));

            provider.provision(InstanceType.ON_DEMAND)
                    .await()
                    .onSuccess(info -> fail("Expected readiness failure but got phantom success: " + info))
                    .onFailure(cause -> assertThat(cause).as("#1111: the readiness timeout reaches the caller typed (the instance EXISTS), never flattened into a provision failure").isInstanceOf(EnvironmentError.ProvisionReadinessTimeout.class));

            // run, inspect (exited), rollback rm -f.
            assertThat(testRunner.allCommands).hasSize(3);
            assertThat(testRunner.allCommands.get(1).getFirst()).isEqualTo("docker");
            assertThat(testRunner.allCommands.get(1)).contains("inspect");
            assertThat(testRunner.allCommands.get(2).subList(0, 3)).containsExactly("docker", "rm", "-f");
        }

        @Test
        void provisionFailure_dockerRunFails_rollbackInvokedByContainerName() {
            // Queue: 1) docker run fails (port bind), 2) docker rm -f succeeds (rollback).
            // No slot-probe is issued any more — the identity is minted in-process via KSUID.
            testRunner.queuedResponses.add(new DockerError.CommandExecutionFailed(
                new RuntimeException("driver failed programming external connectivity")).promise());
            testRunner.queuedResponses.add(Promise.success("removed-container-name"));

            provider.provision(InstanceType.ON_DEMAND)
                    .await()
                    .onSuccess(info -> fail("Expected provision failure but got: " + info));

            assertThat(testRunner.allCommands).hasSize(2);
            var rollbackCmd = testRunner.allCommands.get(1);
            assertThat(rollbackCmd.subList(0, 3)).containsExactly("docker", "rm", "-f");
            // The 4th arg is the KSUID-minted container name. provision(InstanceType)
            // uses ProvisionContext.provisionContext(maybeClusterName("default"), "core", sourceNameOrDefault("default"), ...),
            // so the name is `aether-default-node-<ksuid>`.
            assertThat(rollbackCmd.get(3)).startsWith("aether-default-node-");
        }

        @Test
        void provisionFailure_dockerRunAndRollbackBothFail_rollbackErrorLoggedNotPropagated() {
            // Queue: 1) run fails, 2) rollback fails. No slot-probe precedes these.
            testRunner.queuedResponses.add(new DockerError.CommandExecutionFailed(
                new RuntimeException("port bind failed")).promise());
            testRunner.queuedResponses.add(new DockerError.CommandExecutionFailed(
                new RuntimeException("no such container")).promise());

            provider.provision(InstanceType.ON_DEMAND)
                    .await()
                    .onSuccess(info -> fail("Expected provision failure"))
                    .onFailure(DockerComputeProviderTest::assertProvisionFailedError);

            assertThat(testRunner.allCommands).hasSize(2);
        }

        @Test
        void provisionSuccess_noRollbackInvoked() {
            testRunner.queuedResponses.add(Promise.success("container-id-success"));
            testRunner.queuedResponses.add(Promise.success(RUNNING_INSPECT));

            provider.provision(InstanceType.ON_DEMAND).await()
                    .onFailure(cause -> fail("Expected success but got: " + cause.message()));

            // `docker run` then readiness `docker inspect` (running) — no rollback. Two commands.
            assertThat(testRunner.allCommands).hasSize(2);
            assertThat(testRunner.allCommands.getFirst()).contains("run");
            assertThat(testRunner.allCommands.get(1)).contains("inspect");
        }
    }

    @Nested
    class ContainerNameTests {

        @Test
        void buildContainerName_mintsKsuidNameForCluster() {
            testRunner.queuedResponses.add(Promise.success("id-0"));
            testRunner.queuedResponses.add(Promise.success(RUNNING_INSPECT));
            var ctx = ProvisionContext.provisionContext(maybeClusterName("test-cluster"), "core", sourceNameOrDefault("default"),
                                                         ProvisionContext.PROVISIONED_BY_BOOTSTRAP);
            var spec = ProvisionSpec.provisionSpec(InstanceType.ON_DEMAND, "docker", "worker-pool", ctx).unwrap();

            provider.provision(spec).await()
                    .onFailure(cause -> fail("Expected success but got: " + cause.message()));

            // KSUID-minted identity: `aether-<cluster>-node-<ksuid>`. Cluster segment from
            // ProvisionContext.clusterName; the KSUID suffix is unique and k-sortable.
            var name = nameArg(testRunner.allCommands.getFirst());
            assertThat(name).startsWith("aether-test-cluster-node-");
            assertThat(name).isNotEqualTo("aether-test-cluster-node-");
        }

        @Test
        void buildContainerName_honorsCallerSuppliedNodeId() {
            testRunner.queuedResponses.add(Promise.success("id-0"));
            testRunner.queuedResponses.add(Promise.success(RUNNING_INSPECT));
            var ctx = ProvisionContext.provisionContext(maybeClusterName("test-cluster"), "core", sourceNameOrDefault("default"),
                                                         ProvisionContext.PROVISIONED_BY_BOOTSTRAP)
                                      .withNodeId("aether-test-cluster-node-1");
            var spec = ProvisionSpec.provisionSpec(InstanceType.ON_DEMAND, "docker", "worker-pool", ctx).unwrap();

            provider.provision(spec).await()
                    .onFailure(cause -> fail("Expected success but got: " + cause.message()));

            // Caller-supplied nodeId (bootstrap path) is used verbatim as the container name.
            assertThat(nameArg(testRunner.allCommands.getFirst())).isEqualTo("aether-test-cluster-node-1");
        }

        @Test
        void buildContainerName_defaultsClusterWhenAbsent() {
            testRunner.queuedResponses.add(Promise.success("id-0"));
            testRunner.queuedResponses.add(Promise.success(RUNNING_INSPECT));

            provider.provision(InstanceType.ON_DEMAND).await()
                    .onFailure(cause -> fail("Expected success but got: " + cause.message()));

            // provision(InstanceType) hardcodes cluster="default"; KSUID-minted name.
            assertThat(nameArg(testRunner.allCommands.getFirst())).startsWith("aether-default-node-");
        }
    }

    @Nested
    class IdentityEnvPropagationTests {

        @Test
        void buildRunCommand_neverEmitsTheApiKeyAsAnEnvArg_whateverTheHostHolds() {
            // #828: AETHER_API_KEY is a credential; it rides a file like the cluster secret, never `-e AETHER_API_KEY=...`.
            testRunner.queuedResponses.add(Promise.success("id-0"));
            testRunner.queuedResponses.add(Promise.success(RUNNING_INSPECT));

            provider.provision(InstanceType.ON_DEMAND).await()
                    .onFailure(cause -> fail("Expected success but got: " + cause.message()));

            var command = testRunner.allCommands.getFirst();
            assertThat(command.stream().filter(arg -> arg.startsWith("AETHER_API_KEY=") || arg.startsWith("AETHER_API_KEYS=")).count()).isZero();
        }

        @Test
        void buildRunCommand_emitsClusterNameFromContext_equalsLabel_notHostEnv() {
            // Regression: the aether.cluster LABEL derived from ProvisionContext.clusterName
            // while AETHER_CLUSTER_NAME rode the verbatim IDENTITY_VARS allow-list (the leader's
            // host env). When the two disagreed (compose label `b` vs bootstrap `integration-test`)
            // the node's boot guard (Main.verifyClusterLabelConsistency) exited(1) and CTM retried
            // forever → auto-heal storm. The env must come from the SAME ctx source as the label,
            // so it equals the label regardless of host env, and is emitted exactly once (dedupe).
            testRunner.queuedResponses.add(Promise.success("id-0"));
            testRunner.queuedResponses.add(Promise.success(RUNNING_INSPECT));
            var ctx = ProvisionContext.provisionContext(maybeClusterName("integration-test"), "core", sourceNameOrDefault("default"),
                                                         ProvisionContext.PROVISIONED_BY_BOOTSTRAP);
            var spec = ProvisionSpec.provisionSpec(InstanceType.ON_DEMAND, "docker", "worker-pool", ctx).unwrap();

            provider.provision(spec).await()
                    .onFailure(cause -> fail("Expected success but got: " + cause.message()));

            var command = testRunner.allCommands.getFirst();
            assertThat(command).contains("AETHER_CLUSTER_NAME=integration-test");
            assertThat(command).contains("aether.cluster=integration-test");
            var clusterNameCount = command.stream().filter(arg -> arg.startsWith("AETHER_CLUSTER_NAME=")).count();
            assertThat(clusterNameCount).isEqualTo(1);
        }

        @Test
        void buildRunCommand_emitsRoleFromContext_equalsLabel_notHostEnv() {
            // Wave 2 / W4 (cluster-topology-overhaul spec): AETHER_ROLE is AUTHORITATIVE from
            // ProvisionContext.role() — the SAME source as the aether.role label — and emitted
            // exactly once (the dedupe guard drops the IDENTITY_VARS host-env inherit). A
            // worker-intent provision yields role=worker end-to-end; the provisioning host's
            // own AETHER_ROLE can never leak onto a node it mints.
            testRunner.queuedResponses.add(Promise.success("id-0"));
            testRunner.queuedResponses.add(Promise.success(RUNNING_INSPECT));
            var ctx = ProvisionContext.provisionContext(maybeClusterName("test-cluster"), "worker", sourceNameOrDefault("default"),
                                                         ProvisionContext.PROVISIONED_BY_BOOTSTRAP);
            var spec = ProvisionSpec.provisionSpec(InstanceType.ON_DEMAND, "docker", "worker-pool", ctx).unwrap();

            provider.provision(spec).await()
                    .onFailure(cause -> fail("Expected success but got: " + cause.message()));

            var command = testRunner.allCommands.getFirst();
            assertThat(command).contains("AETHER_ROLE=worker");
            assertThat(command).contains("aether.role=worker");
            var roleCount = command.stream().filter(arg -> arg.startsWith("AETHER_ROLE=")).count();
            assertThat(roleCount).isEqualTo(1);
        }

        /// #1650: AETHER_SOURCE and AETHER_ZONE are the node's OWN -- its provision context's source and the zone
        /// this request resolved to -- emitted once, so the leader's own values (in its process env) never reach
        /// the node it mints. A node learns its source only from this variable.
        @Test
        void buildRunCommand_stampsTheContextSourceAndResolvedZone_exactlyOnce() {
            testRunner.queuedResponses.add(Promise.success("id-0"));
            testRunner.queuedResponses.add(Promise.success(RUNNING_INSPECT));
            var ctx = ProvisionContext.provisionContext(maybeClusterName("test-cluster"), "worker", sourceNameOrDefault("eu-west"),
                                                         ProvisionContext.PROVISIONED_BY_BOOTSTRAP);
            var spec = ProvisionSpec.provisionSpec(InstanceType.ON_DEMAND, "docker", "worker-pool", ctx)
                                    .unwrap()
                                    .withPlacement(PlacementHint.zoneHint("zone-b"));

            provider.provision(spec).await()
                    .onFailure(cause -> fail("Expected success but got: " + cause.message()));

            var command = testRunner.allCommands.getFirst();
            assertThat(command).contains("AETHER_SOURCE=eu-west", "AETHER_ZONE=zone-b");
            assertThat(command.stream().filter(arg -> arg.startsWith("AETHER_SOURCE=")).count()).isEqualTo(1);
            assertThat(command.stream().filter(arg -> arg.startsWith("AETHER_ZONE=")).count()).isEqualTo(1);
        }

        /// No resolved zone: AETHER_ZONE is absent, never filled from the provisioning host's env.
        @Test
        void buildRunCommand_noResolvedZone_emitsNoZone() {
            testRunner.queuedResponses.add(Promise.success("id-0"));
            testRunner.queuedResponses.add(Promise.success(RUNNING_INSPECT));
            var ctx = ProvisionContext.provisionContext(maybeClusterName("test-cluster"), "worker", sourceNameOrDefault("eu-west"),
                                                         ProvisionContext.PROVISIONED_BY_BOOTSTRAP);
            var spec = ProvisionSpec.provisionSpec(InstanceType.ON_DEMAND, "docker", "worker-pool", ctx).unwrap();

            provider.provision(spec).await()
                    .onFailure(cause -> fail("Expected success but got: " + cause.message()));

            var command = testRunner.allCommands.getFirst();
            assertThat(command).contains("AETHER_SOURCE=eu-west");
            assertThat(command).noneMatch(arg -> arg.startsWith("AETHER_ZONE="));
        }

        /// #1650 F3 (v1650 MF): the same claim against a provisioning host that DOES export its own source and
        /// zone, injected rather than read from the build machine's env -- so the host-env filter is exercised
        /// wherever the test runs. The allow-listed cluster secret still arrives from the host (positive control:
        /// the injected env is really consulted).
        @Test
        void buildRunCommand_hostExportsItsOwnSourceAndZone_nodeGetsNeither() {
            var hostEnv = Map.of("AETHER_SOURCE", "leader-source",
                                 "AETHER_ZONE", "leader-zone",
                                 "AETHER_CLUSTER_SECRET", "host-secret");
            var hostileProvider = DockerComputeProvider.dockerComputeProvider(testRunner, CONFIG, hostEnv::get).unwrap();
            testRunner.queuedResponses.add(Promise.success("id-0"));
            testRunner.queuedResponses.add(Promise.success(""));
            testRunner.queuedResponses.add(Promise.success(""));
            testRunner.queuedResponses.add(Promise.success(RUNNING_INSPECT));
            var ctx = ProvisionContext.provisionContext(maybeClusterName("test-cluster"), "worker", sourceNameOrDefault("eu-west"),
                                                         ProvisionContext.PROVISIONED_BY_BOOTSTRAP);
            var spec = ProvisionSpec.provisionSpec(InstanceType.ON_DEMAND, "docker", "worker-pool", ctx).unwrap();

            hostileProvider.provision(spec).await()
                           .onFailure(cause -> fail("Expected success but got: " + cause.message()));

            var command = testRunner.allCommands.getFirst();
            assertThat(command).as("CONTROL: the injected host env is consulted").contains("AETHER_CLUSTER_SECRET_FILE=" + DockerComputeProvider.credentialPath("AETHER_CLUSTER_SECRET"));
            assertThat(testRunner.allCommands.stream().flatMap(List::stream)).as("#828: the secret value is on no argv").noneMatch(arg -> arg.contains("host-secret"));
            assertThat(command.stream().filter(arg -> arg.startsWith("AETHER_SOURCE=")).toList()).containsExactly("AETHER_SOURCE=eu-west");
            assertThat(command).noneMatch(arg -> arg.startsWith("AETHER_ZONE="));
        }

        /// #1968: a replacement carries the same `[backup]` its siblings have. A Docker node has no TOML of its own, so the four
        /// `AETHER_BACKUP_*` variables are forwarded from the provisioning host, and the repository path gets a per-node volume.
        @Test
        void buildRunCommand_hostHasBackupEnv_replacementGetsTheSameBackupAndAVolume() {
            var command = replacementCommand(Map.of("AETHER_BACKUP_ENABLED", "true",
                                                    "AETHER_BACKUP_PATH", "/data/backups",
                                                    "AETHER_BACKUP_REMOTE", "git@backups.example.com:ops/c.git",
                                                    "AETHER_BACKUP_RESTORE", "auto"));

            assertThat(command).contains("AETHER_BACKUP_ENABLED=true",
                                         "AETHER_BACKUP_PATH=/data/backups",
                                         "AETHER_BACKUP_REMOTE=git@backups.example.com:ops/c.git",
                                         "AETHER_BACKUP_RESTORE=auto");
            var name = command.get(command.indexOf("--name") + 1);

            assertThat(command).as("the repository path lives on a per-node volume under the image-owned /data").contains(name + "-backup:/data");
        }

        /// #1968: a leader whose `[backup]` is in its TOML (nothing in its environment) hands its EFFECTIVE backup to the provider, and
        /// the replacement carries it. The handed-in section wins whole over the host environment (never a mix).
        @Test
        void buildRunCommand_tomlOnlyLeader_effectiveBackupReachesTheReplacement() {
            var effective = Map.of("AETHER_BACKUP_ENABLED", "true",
                                   "AETHER_BACKUP_PATH", "/data/backups",
                                   "AETHER_BACKUP_REMOTE", "git@backups.example.com:ops/c.git",
                                   "AETHER_BACKUP_RESTORE", "auto");
            var tomlOnly = DockerConfig.dockerConfig().unwrap().withBackupEnv(effective);
            var command = replacementCommand(tomlOnly, Map.of());

            assertThat(command).contains("AETHER_BACKUP_ENABLED=true",
                                         "AETHER_BACKUP_PATH=/data/backups",
                                         "AETHER_BACKUP_REMOTE=git@backups.example.com:ops/c.git",
                                         "AETHER_BACKUP_RESTORE=auto");
            assertThat(command).contains(command.get(command.indexOf("--name") + 1) + "-backup:/data");
            assertThat(replacementCommand(tomlOnly, Map.of("AETHER_BACKUP_PATH", "/elsewhere")))
                .as("the effective section wins whole over the host environment")
                .contains("AETHER_BACKUP_PATH=/data/backups")
                .doesNotContain("AETHER_BACKUP_PATH=/elsewhere");
        }

        /// The factory carries the compute map's `AETHER_BACKUP_*` entries (written by `Main` from the effective config) into the
        /// provider's config, and only those.
        @Test
        void factory_carriesTheEffectiveBackupEntriesOfTheComputeMap() {
            var compute = Map.of("AETHER_BACKUP_ENABLED", "true", "AETHER_BACKUP_PATH", "/data/backups", "image_name", "x:1");
            var cloud = new org.pragmatica.aether.environment.CloudConfig("docker", Map.of(), compute, Map.of(), Map.of(), Map.of(), Map.of());

            new DockerEnvironmentIntegrationFactory().create(cloud)
                                                     .onFailure(cause -> fail(cause.message()))
                                                     .onSuccess(env -> assertThat(((DockerComputeProvider) env.compute().unwrap()).config().backupEnv())
                                                         .containsOnly(Map.entry("AETHER_BACKUP_ENABLED", "true"), Map.entry("AETHER_BACKUP_PATH", "/data/backups")));
        }

        /// R1b: a backup path handed to the provider factory (the leader's effective `[backup]`, whatever its source) is refused with the
        /// same rule as the bootstrap TOML: absolute, and under /data because the repository lives on a root-owned-elsewhere named volume.
        @Test
        void factory_refusesABackupPathThatIsRelativeOrOutsideData_withTheRule() {
            for (var bad : new String[] {"relative/backups", "/var/aether/backups"}) {
                var cloud = new org.pragmatica.aether.environment.CloudConfig("docker", Map.of(), Map.of("AETHER_BACKUP_ENABLED", "true", "AETHER_BACKUP_PATH", bad),
                                                                              Map.of(), Map.of(), Map.of(), Map.of());
                var result = new DockerEnvironmentIntegrationFactory().create(cloud);

                assertThat(result.isFailure()).as("path " + bad).isTrue();
                result.onFailure(cause -> assertThat(cause.message()).contains("[backup] path", bad));
            }
        }

        @Test
        void factory_refusesABackupPathWithANul_insteadOfThrowing() {
            var cloud = new org.pragmatica.aether.environment.CloudConfig("docker", Map.of(), Map.of("AETHER_BACKUP_ENABLED", "true", "AETHER_BACKUP_PATH", "/data/b\0x"),
                                                                          Map.of(), Map.of(), Map.of(), Map.of());
            var result = new DockerEnvironmentIntegrationFactory().create(cloud);

            assertThat(result.isFailure()).isTrue();
        }

        @Test
        void factory_acceptsABackupPathUnderData_andNoPathAtAll() {
            for (var compute : List.of(Map.of("AETHER_BACKUP_ENABLED", "true", "AETHER_BACKUP_PATH", "/data/backups"), Map.<String, String>of())) {
                var cloud = new org.pragmatica.aether.environment.CloudConfig("docker", Map.of(), compute, Map.of(), Map.of(), Map.of(), Map.of());

                assertThat(new DockerEnvironmentIntegrationFactory().create(cloud).isSuccess()).as("compute " + compute).isTrue();
            }
        }

        @Test
        void buildRunCommand_backupPathOutsideData_isMountedWhereItPoints() {
            var command = replacementCommand(Map.of("AETHER_BACKUP_ENABLED", "true", "AETHER_BACKUP_PATH", "/var/aether/backups"));
            var name = command.get(command.indexOf("--name") + 1);

            assertThat(command).contains(name + "-backup:/var/aether/backups");
        }

        /// The control for both: no backup in the host environment means no backup variables and no backup volume, and a
        /// disabled one mounts nothing.
        @Test
        void buildRunCommand_noBackupInHostEnv_addsNoBackupVariablesOrVolume() {
            assertThat(replacementCommand(Map.of())).noneMatch(arg -> arg.startsWith("AETHER_BACKUP_") || arg.endsWith("-backup:/data"));
            assertThat(replacementCommand(Map.of("AETHER_BACKUP_ENABLED", "false", "AETHER_BACKUP_PATH", "/data/backups")))
                .noneMatch(arg -> arg.contains("-backup:"));
        }

        private List<String> replacementCommand(Map<String, String> hostEnv) {
            return replacementCommand(CONFIG, hostEnv);
        }

        private List<String> replacementCommand(DockerConfig dockerConfig, Map<String, String> hostEnv) {
            testRunner.allCommands.clear();
            var backupProvider = DockerComputeProvider.dockerComputeProvider(testRunner, dockerConfig, hostEnv::get).unwrap();
            testRunner.queuedResponses.add(Promise.success("id-0"));
            testRunner.queuedResponses.add(Promise.success(RUNNING_INSPECT));
            var ctx = ProvisionContext.provisionContext(maybeClusterName("test-cluster"), "core", sourceNameOrDefault("eu-west"),
                                                         ProvisionContext.PROVISIONED_BY_BOOTSTRAP);
            var spec = ProvisionSpec.provisionSpec(InstanceType.ON_DEMAND, "docker", "core-pool", ctx).unwrap();

            backupProvider.provision(spec).await().onFailure(cause -> fail("Expected success but got: " + cause.message()));

            return testRunner.allCommands.getFirst();
        }

        @Test
        void buildRunCommand_emptyCluster_noLongerYieldsDefault() {
            // ctx with an empty cluster name + bootstrap origin (passes preflight). The old
            // clusterOrDefault returned literal "default"; now it returns "" so the minted name
            // carries no "default" segment and the aether.cluster label is empty. coreNodeNamePrefix
            // is blank-defensive: an empty cluster collapses to the canonical "aether-node-" (single
            // dash) rather than the malformed "aether--node-" (empty segment between dashes).
            testRunner.queuedResponses.add(Promise.success("id-0"));
            testRunner.queuedResponses.add(Promise.success(RUNNING_INSPECT));
            var ctx = ProvisionContext.provisionContext(maybeClusterName(""), "core", sourceNameOrDefault("default"),
                                                         ProvisionContext.PROVISIONED_BY_BOOTSTRAP);
            var spec = ProvisionSpec.provisionSpec(InstanceType.ON_DEMAND, "docker", "default", ctx).unwrap();

            provider.provision(spec).await()
                    .onFailure(cause -> fail("Expected success but got: " + cause.message()))
                    .onSuccess(info -> assertThat(info.tags().get("aether.cluster")).isEqualTo(""));

            var command = testRunner.allCommands.getFirst();
            assertThat(command).contains("aether.cluster=");
            assertThat(command).doesNotContain("aether.cluster=default");
            var nameIdx = command.indexOf("--name");
            assertThat(command.get(nameIdx + 1)).startsWith("aether-node-");
            assertThat(command.get(nameIdx + 1)).doesNotStartWith("aether--node-");
        }

        @Test
        void buildRunCommand_allowListVarsPresent_whenSetInEnv() {
            // Real assertion when the integration harness exports these; a no-op skip
            // otherwise (System.getenv cannot be set in-process). Covers IDENTITY_VARS,
            // DOCKER_INFRA_VARS, and the isolated dev-mode flag.
            testRunner.queuedResponses.add(Promise.success("id-0"));
            testRunner.queuedResponses.add(Promise.success(RUNNING_INSPECT));

            provider.provision(InstanceType.ON_DEMAND).await()
                    .onFailure(cause -> fail("Expected success but got: " + cause.message()));

            var command = testRunner.allCommands.getFirst();
            assertThat(command).as("#828: the cluster secret is never forwarded as an env var").noneMatch(arg -> arg.startsWith("AETHER_CLUSTER_SECRET="));
            assertEnvPropagatedIfSet(command, "AETHER_DOCKER_NETWORK");
            assertEnvPropagatedIfSet(command, "DOCKER_GID");
            assertEnvPropagatedIfSet(command, "AETHER_INSECURE_DEV_MODE");
        }

        private void assertEnvPropagatedIfSet(List<String> command, String name) {
            var value = System.getenv(name);
            if (value != null && !value.isEmpty()) {
                assertThat(command).contains(name + "=" + value);
            }
        }
    }

    /// #828 — a provider-minted node gets the secret as a file copied in over stdin, never on any argv and never in the
    /// container's environment. The sentinel is a value no other field can contain; the positive control is that it DID reach
    /// the archive piped to `docker cp`.
    @Nested
    class SecretFileTests {
        private static final String SENTINEL = "sentinel-secret-7f3a9c";

        private ProvisionSpec spec() {
            var ctx = ProvisionContext.provisionContext(maybeClusterName("test-cluster"), "core", sourceNameOrDefault("eu-west"),
                                                         ProvisionContext.PROVISIONED_BY_BOOTSTRAP);

            return ProvisionSpec.provisionSpec(InstanceType.ON_DEMAND, "docker", "core-pool", ctx).unwrap();
        }

        private DockerComputeProvider providerWith(Map<String, String> env) {
            return DockerComputeProvider.dockerComputeProvider(testRunner, CONFIG, env::get).unwrap();
        }

        private String tarListing(byte[] archive) {
            try {
                var listing = new ProcessBuilder("tar", "-tvf", "-").redirectErrorStream(true).start();

                try (var in = listing.getOutputStream()) {
                    in.write(archive);
                }

                return new String(listing.getInputStream().readAllBytes());
            } catch (java.io.IOException e) {
                throw new AssertionError(e);
            }
        }

        private void queueSuccessfulCreateCopyStart() {
            testRunner.queuedResponses.add(Promise.success("id-0"));
            testRunner.queuedResponses.add(Promise.success(""));
            testRunner.queuedResponses.add(Promise.success(""));
            testRunner.queuedResponses.add(Promise.success(RUNNING_INSPECT));
        }

        private void assertSecretOnNoArgvButInTheArchive() {
            assertThat(testRunner.allCommands.stream().flatMap(List::stream)).as("the secret value is on no argv").noneMatch(arg -> arg.contains(SENTINEL));
            assertThat(testRunner.allCommands.stream().flatMap(List::stream)).as("and no env var carries it").noneMatch(arg -> arg.startsWith("AETHER_CLUSTER_SECRET="));
            assertThat(testRunner.stdins).hasSize(1);
            assertThat(new String(testRunner.stdins.getFirst(), java.nio.charset.StandardCharsets.UTF_8)).as("positive control: the sentinel reached the archive").contains(SENTINEL);
            assertThat(tarListing(testRunner.stdins.getFirst())).as("the archive entry is read-only and owned by the node user (uid/gid 1000)")
                                                                   .contains("-r--------").contains("1000").contains("aether-cluster-secret");
        }

        @Test
        void secretFromAFile_isCopiedInOverStdin_afterCreate_andBeforeStart() throws Exception {
            var secretFile = java.nio.file.Files.createTempFile("provider-secret-", ".txt");

            try {
                java.nio.file.Files.writeString(secretFile, SENTINEL + "\n");
                queueSuccessfulCreateCopyStart();

                providerWith(Map.of("AETHER_CLUSTER_SECRET_FILE", secretFile.toString())).provision(spec()).await()
                                                                                         .onFailure(cause -> fail("Expected success but got: " + cause.message()));

                var commands = testRunner.allCommands;

                assertThat(commands.get(0)).startsWith("docker", "create").doesNotContain("run").doesNotContain("-d")
                                           .contains("AETHER_CLUSTER_SECRET_FILE=" + DockerComputeProvider.credentialPath("AETHER_CLUSTER_SECRET"));
                assertThat(commands.get(1)).startsWith("docker", "cp", "-");
                assertThat(commands.get(1).getLast()).as("the copy target is the directory the _FILE variable points into")
                                                     .endsWith(":" + java.nio.file.Path.of(DockerComputeProvider.credentialPath("AETHER_CLUSTER_SECRET")).getParent());
                assertThat(commands.get(2)).startsWith("docker", "start");
                assertSecretOnNoArgvButInTheArchive();
            } finally {
                java.nio.file.Files.deleteIfExists(secretFile);
            }
        }

        @Test
        void secretFromThePlainEnvVar_alsoTravelsAsAFile_notAsAnEnvArg() {
            queueSuccessfulCreateCopyStart();

            providerWith(Map.of("AETHER_CLUSTER_SECRET", SENTINEL)).provision(spec()).await()
                                                                    .onFailure(cause -> fail("Expected success but got: " + cause.message()));

            assertThat(testRunner.allCommands.getFirst()).startsWith("docker", "create");
            assertSecretOnNoArgvButInTheArchive();
        }

        @Test
        void fileAndPlainVarThatDiffer_failProvisioning_beforeAnyDockerCommand() throws Exception {
            var secretFile = java.nio.file.Files.createTempFile("provider-secret-", ".txt");

            try {
                java.nio.file.Files.writeString(secretFile, SENTINEL);

                var result = providerWith(Map.of("AETHER_CLUSTER_SECRET_FILE", secretFile.toString(), "AETHER_CLUSTER_SECRET", "other")).provision(spec()).await();

                assertThat(result.isFailure()).isTrue();
                assertThat(testRunner.allCommands).as("a refused configuration launches nothing (only the rollback sweep may run)")
                                                  .noneMatch(command -> command.contains("run") || command.contains("create") || command.contains("cp"));
                assertThat(testRunner.stdins).isEmpty();
            } finally {
                java.nio.file.Files.deleteIfExists(secretFile);
            }
        }

        @Test
        void clusterSecretAndBothApiKeyVariables_allTravelAsFiles_noneOnArgvOrInTheEnv() {
            var secret = "sentinel-secret-7f3a9c";
            var keys = "sentinel-keys-5d2e81:ops:ADMIN";
            var key = "sentinel-key-9b4c70";
            queueSuccessfulCreateCopyStart();

            providerWith(Map.of("AETHER_CLUSTER_SECRET", secret, "AETHER_API_KEYS", keys, "AETHER_API_KEY", key)).provision(spec()).await()
                                                                                                                  .onFailure(cause -> fail("Expected success but got: " + cause.message()));

            var create = testRunner.allCommands.getFirst();

            assertThat(create).contains("AETHER_CLUSTER_SECRET_FILE=/tmp/aether-cluster-secret", "AETHER_API_KEYS_FILE=/tmp/aether-api-keys",
                                        "AETHER_API_KEY_FILE=/tmp/aether-api-key");
            assertThat(testRunner.allCommands.stream().flatMap(List::stream)).as("no sentinel on any argv")
                                                                              .noneMatch(arg -> arg.contains(secret) || arg.contains(keys) || arg.contains(key));
            assertThat(testRunner.allCommands.stream().flatMap(List::stream)).as("and no credential variable carries a value")
                                                                              .noneMatch(arg -> arg.startsWith("AETHER_API_KEY=") || arg.startsWith("AETHER_API_KEYS=")
                                                                                                || arg.startsWith("AETHER_CLUSTER_SECRET="));
            var archive = new String(testRunner.stdins.getFirst(), java.nio.charset.StandardCharsets.UTF_8);

            assertThat(archive).as("positive control: every sentinel reached the archive").contains(secret).contains(keys).contains(key);
            assertThat(tarListing(testRunner.stdins.getFirst())).contains("aether-cluster-secret", "aether-api-keys", "aether-api-key");
        }

        @Test
        void apiKeysFromAFile_areDelivered_andADifferingPlainVariableFailsProvisioning() throws Exception {
            var file = java.nio.file.Files.createTempFile("provider-keys-", ".txt");

            try {
                java.nio.file.Files.writeString(file, "sentinel-keys-5d2e81:ops:ADMIN\n");
                queueSuccessfulCreateCopyStart();

                providerWith(Map.of("AETHER_API_KEYS_FILE", file.toString())).provision(spec()).await().onFailure(cause -> fail("Expected success but got: " + cause.message()));
                assertThat(new String(testRunner.stdins.getFirst(), java.nio.charset.StandardCharsets.UTF_8)).contains("sentinel-keys-5d2e81:ops:ADMIN");

                var before = testRunner.allCommands.size();
                var conflict = providerWith(Map.of("AETHER_API_KEYS_FILE", file.toString(), "AETHER_API_KEYS", "other:x:y")).provision(spec()).await();

                assertThat(conflict.isFailure()).isTrue();
                assertThat(testRunner.allCommands.subList(before, testRunner.allCommands.size())).noneMatch(c -> c.contains("create") || c.contains("run"));
            } finally {
                java.nio.file.Files.deleteIfExists(file);
            }
        }

        @Test
        void theConfiguredApiKey_isTheAuthoritativeAetherApiKey_deliveredByFile() {
            var configured = DockerConfig.dockerConfig("aether-node:local", "aether-network", 5160, 8080, 6000, "/var/run/docker.sock", "sentinel-cfgkey-6e1f", "").unwrap();
            var configuredProvider = DockerComputeProvider.dockerComputeProvider(testRunner, configured, Map.of("AETHER_API_KEY", "sentinel-hostkey-0a9b")::get).unwrap();
            queueSuccessfulCreateCopyStart();

            configuredProvider.provision(spec()).await().onFailure(cause -> fail("Expected success but got: " + cause.message()));

            var archive = new String(testRunner.stdins.getFirst(), java.nio.charset.StandardCharsets.UTF_8);

            assertThat(archive).contains("sentinel-cfgkey-6e1f").doesNotContain("sentinel-hostkey-0a9b");
            assertThat(testRunner.allCommands.stream().flatMap(List::stream)).noneMatch(arg -> arg.contains("sentinel-cfgkey-6e1f") || arg.contains("sentinel-hostkey-0a9b"));
        }

        @Test
        void noSecretAnywhere_keepsThePlainDockerRun() {
            testRunner.queuedResponses.add(Promise.success("id-0"));
            testRunner.queuedResponses.add(Promise.success(RUNNING_INSPECT));

            providerWith(Map.of()).provision(spec()).await().onFailure(cause -> fail("Expected success but got: " + cause.message()));

            assertThat(testRunner.allCommands.getFirst()).startsWith("docker", "run", "-d");
            assertThat(testRunner.stdins).isEmpty();
        }
    }

    /// #1543 F2: the Docker socket reaches every container on the host, so the provider acts only on its OWN cluster's.
    @Nested
    class ClusterScopeTests {
        private static final String INSPECT = "inspect";

        private DockerComputeProvider scoped() {
            return DockerComputeProvider.dockerComputeProvider(testRunner, CONFIG.withClusterName("prod"), _ -> null).unwrap();
        }

        private DockerComputeProvider unscoped() {
            return DockerComputeProvider.dockerComputeProvider(testRunner, CONFIG, _ -> null).unwrap();
        }

        private void assertRefusal(org.pragmatica.lang.Cause cause, String... parts) {
            assertThat(cause).isInstanceOf(EnvironmentError.OutOfClusterScope.class);
            for (var part : parts) {
                assertThat(cause.message()).contains(part);
            }
        }

        private List<String> verbs() {
            return testRunner.allCommands.stream().map(command -> command.get(1)).toList();
        }

        @Test
        void terminate_ownClusterContainer_inspectsItsLabelThenStopsAndRemoves() {
            testRunner.queuedResponses.add(Promise.success("prod\n"));
            testRunner.queuedResponses.add(Promise.success("container-id"));
            testRunner.queuedResponses.add(Promise.success("container-id"));

            scoped().terminate(new InstanceId("container-id"))
                    .await()
                    .onFailure(cause -> fail("Expected success but got: " + cause.message()));

            assertThat(verbs()).containsExactly(INSPECT, "stop", "rm");
        }

        @Test
        void terminate_anotherClustersContainer_isRefused_andNothingIsStoppedOrRemoved() {
            testRunner.queuedResponses.add(Promise.success("other\n"));

            scoped().terminate(new InstanceId("their-node"))
                    .await()
                    .onSuccess(unit -> fail("a container of another cluster must not be terminated"))
                    .onFailure(cause -> assertRefusal(cause, "'other'", "'prod'"));

            assertThat(verbs()).as("only the label read ran: no stop, no rm").containsExactly(INSPECT);
        }

        @Test
        void terminate_unlabelledContainer_isRefused_andNothingIsStoppedOrRemoved() {
            testRunner.queuedResponses.add(Promise.success(""));

            scoped().terminate(new InstanceId("ticketing-cleanroom"))
                    .await()
                    .onSuccess(unit -> fail("a container with no aether.cluster label must not be terminated"))
                    .onFailure(cause -> assertRefusal(cause, "no aether cluster", "'prod'"));

            assertThat(verbs()).containsExactly(INSPECT);
        }

        @Test
        void terminate_unknownContainer_inspectFailure_mapsToTerminateFailed() {
            testRunner.queuedResponses.add(new DockerError.CommandExecutionFailed(new RuntimeException("no such object")).promise());

            scoped().terminate(new InstanceId("nonexistent"))
                    .await()
                    .onSuccess(unit -> assertThat(unit).isNull())
                    .onFailure(DockerComputeProviderTest::assertTerminateFailedError);

            assertThat(verbs()).containsExactly(INSPECT);
        }

        @Test
        void terminate_stopFailure_afterTheScopeCheck_mapsToTerminateFailed() {
            testRunner.queuedResponses.add(Promise.success("prod"));
            testRunner.queuedResponses.add(new DockerError.CommandExecutionFailed(new RuntimeException("cannot stop")).promise());

            scoped().terminate(new InstanceId("container-id"))
                    .await()
                    .onSuccess(unit -> assertThat(unit).isNull())
                    .onFailure(DockerComputeProviderTest::assertTerminateFailedError);
        }

        @Test
        void terminate_noClusterKnown_refusesWithoutRunningAnyDockerCommand() {
            unscoped().terminate(new InstanceId("container-id"))
                      .await()
                      .onSuccess(unit -> fail("an unscoped provider must not terminate"))
                      .onFailure(DockerComputeProviderTest::assertTerminateFailedError);

            assertThat(testRunner.allCommands).isEmpty();
        }

        @Test
        void terminate_scopeFromTheHostEnvironment_whenTheConfigNamesNone() {
            var fromEnv = DockerComputeProvider.dockerComputeProvider(testRunner, CONFIG, name -> "AETHER_CLUSTER_NAME".equals(name) ? "prod" : null).unwrap();
            testRunner.queuedResponses.add(Promise.success("other"));

            fromEnv.terminate(new InstanceId("their-node"))
                   .await()
                   .onFailure(cause -> assertThat(cause).isInstanceOf(EnvironmentError.OutOfClusterScope.class));

            assertThat(verbs()).containsExactly(INSPECT);
        }

        @Test
        void listInstances_alwaysFiltersOnTheOwnClustersLabel() {
            testRunner.nextResponse = Promise.success("");

            scoped().listInstances().await().onFailure(cause -> fail(cause.message()));

            assertThat(testRunner.lastCommand).containsSequence("--filter", "label=aether.cluster=prod");
            assertThat(testRunner.lastCommand).doesNotContain("label=aether.cluster");
        }

        /// Server ids are compared exactly by the apply ledger: the list asks for FULL container ids, the form `docker run -d` answers with.
        @Test
        void listInstances_asksForFullContainerIds() {
            testRunner.nextResponse = Promise.success("");

            scoped().listInstances().await().onFailure(cause -> fail(cause.message()));

            assertThat(testRunner.lastCommand).contains("--no-trunc");
        }

        @Test
        void listInstances_excludesContainersOfOtherClusters_evenIfTheDaemonReturnsThem() {
            testRunner.nextResponse = Promise.success("a1\tmine\trunning\tprod\tcore\tn1\nb2\ttheirs\trunning\tother\tcore\tn2\nc3\tstray\trunning\t\t\t");

            scoped().listInstances()
                    .await()
                    .onFailure(cause -> fail(cause.message()))
                    .onSuccess(instances -> assertThat(instances).extracting(info -> info.id().value()).containsExactly("a1"));
        }

        @Test
        void listInstances_noClusterKnown_failsWithoutRunningAnyDockerCommand() {
            unscoped().listInstances()
                      .await()
                      .onSuccess(list -> fail("an unscoped provider must not list the host's containers"))
                      .onFailure(DockerComputeProviderTest::assertListInstancesFailedError);

            assertThat(testRunner.allCommands).isEmpty();
        }
    }

    @Nested
    class ListInstancesTests {

        private DockerComputeProvider scoped() {
            return DockerComputeProvider.dockerComputeProvider(testRunner, CONFIG.withClusterName("default"), _ -> null).unwrap();
        }

        @Test
        void listInstances_success_returnsMappedList() {
            testRunner.nextResponse = Promise.success(
                "abc123\taether-default-node-0\trunning\tdefault\tcore\tnode-0\n" +
                "def456\taether-default-node-1\texited\tdefault\tworker\tnode-1");

            scoped().listInstances()
                    .await()
                    .onFailure(cause -> fail("Expected success but got: " + cause.message()))
                    .onSuccess(DockerComputeProviderTest::assertTwoInstanceList);
        }

        @Test
        void listInstances_empty_returnsEmptyList() {
            testRunner.nextResponse = Promise.success("");

            scoped().listInstances()
                    .await()
                    .onFailure(cause -> fail("Expected success but got: " + cause.message()))
                    .onSuccess(instances -> assertThat(instances).isEmpty());
        }

        @Test
        void listInstances_failure_mapsToEnvironmentError() {
            testRunner.nextResponse = new DockerError.CommandExecutionFailed(new RuntimeException("daemon not running")).promise();

            scoped().listInstances()
                    .await()
                    .onSuccess(list -> assertThat(list).isNull())
                    .onFailure(DockerComputeProviderTest::assertListInstancesFailedError);
        }

        @Test
        void listInstances_withTagFilter_addsItsFilterArgsToTheClusterScope() {
            testRunner.nextResponse = Promise.success("abc123\taether-node-0\trunning\tdefault\tcore\tnode-0");

            scoped().listInstances(Map.of("aether.role", "core"))
                    .await()
                    .onFailure(cause -> fail("Expected success but got: " + cause.message()))
                    .onSuccess(instances -> assertThat(instances).hasSize(1));

            assertThat(testRunner.lastCommand).containsSequence("--filter", "label=aether.cluster=default", "--filter", "label=aether.role=core");
        }
    }

    @Nested
    class InstanceStatusTests {

        @Test
        void instanceStatus_success_returnsInstanceInfo() {
            testRunner.nextResponse = Promise.success("running\t/aether-node-0\taether-node-0\tabc123");

            provider.instanceStatus(new InstanceId("abc123"))
                    .await()
                    .onFailure(cause -> fail("Expected success but got: " + cause.message()))
                    .onSuccess(info -> assertThat(info.status()).isEqualTo(InstanceStatus.RUNNING));
        }

        /// #3413 P8d hop 1 — a daemon that cannot be reached is a failure to ask, never an answer about the container.
        @Test
        void instanceStatus_daemonUnreachable_staysProvisionFailed() {
            testRunner.nextResponse = new DockerError.CommandExecutionFailed(new RuntimeException(DAEMON_UNREACHABLE)).promise();

            provider.instanceStatus(new InstanceId("missing"))
                    .await()
                    .onSuccess(info -> assertThat(info).isNull())
                    .onFailure(DockerComputeProviderTest::assertProvisionFailedError);
        }

        @Test
        void instanceStatus_otherFailure_staysProvisionFailed() {
            testRunner.nextResponse = new DockerError.CommandExecutionFailed(new RuntimeException("permission denied while trying to connect to the Docker daemon socket")).promise();

            provider.instanceStatus(new InstanceId("missing"))
                    .await()
                    .onSuccess(info -> assertThat(info).isNull())
                    .onFailure(DockerComputeProviderTest::assertProvisionFailedError);
        }

        /// TRIPWIRE: today the no-such-container text is flattened into ProvisionFailed. When #3413 P8d lands, delete this test and
        /// enable `instanceStatus_noSuchContainerText_isInstanceNotFound` beside it.
        @Test
        void instanceStatus_noSuchContainerText_tripwire_isProvisionFailedToday() {
            testRunner.nextResponse = new DockerError.CommandExecutionFailed(new RuntimeException(NO_SUCH_CONTAINER)).promise();

            provider.instanceStatus(new InstanceId("gone"))
                    .await()
                    .onSuccess(info -> assertThat(info).isNull())
                    .onFailure(DockerComputeProviderTest::assertProvisionFailedError);
        }

        @Disabled("#3413 P8d: enable with the toStatusError change; delete the tripwire beside it")
        @Test
        void instanceStatus_noSuchContainerText_isInstanceNotFound() {
            testRunner.nextResponse = new DockerError.CommandExecutionFailed(new RuntimeException(NO_SUCH_CONTAINER)).promise();

            provider.instanceStatus(new InstanceId("gone"))
                    .await()
                    .onSuccess(info -> assertThat(info).isNull())
                    .onFailure(cause -> assertThat(cause).isEqualTo(EnvironmentError.instanceNotFound(new InstanceId("gone"))));
        }

        /// The text of another container's absence does not answer for this id.
        @Test
        void instanceStatus_noSuchContainerTextForAnotherName_staysProvisionFailed() {
            testRunner.nextResponse = new DockerError.CommandExecutionFailed(new RuntimeException("Error response from daemon: No such container: other")).promise();

            provider.instanceStatus(new InstanceId("gone"))
                    .await()
                    .onSuccess(info -> assertThat(info).isNull())
                    .onFailure(DockerComputeProviderTest::assertProvisionFailedError);
        }

        /// TRIPWIRE: today the inspect command carries no `--type`, so a network named like the container answers it.
        /// When #3413 P8d lands, delete this test and enable `instanceStatus_inspectsContainersOnly` beside it.
        @Test
        void instanceStatus_inspectCommand_tripwire_hasNoTypeFilterToday() {
            testRunner.nextResponse = Promise.success("running\t/n\tn\tabc123");

            provider.instanceStatus(new InstanceId("n")).await();

            assertThat(testRunner.lastCommand).doesNotContain("--type");
        }

        @Disabled("#3413 P8d: enable with the buildInspectCommand change; delete the tripwire beside it")
        @Test
        void instanceStatus_inspectsContainersOnly() {
            testRunner.nextResponse = Promise.success("running\t/n\tn\tabc123");

            provider.instanceStatus(new InstanceId("n")).await();

            assertThat(testRunner.lastCommand).containsSubsequence("inspect", "--type", "container");
            assertThat(testRunner.lastCommand.getLast()).isEqualTo("n");
        }
    }

    @Nested
    class ApplyTagsTests {

        @Test
        void applyTags_returnsNotSupported() {
            provider.applyTags(new InstanceId("any"), Map.of("key", "value"))
                    .await()
                    .onSuccess(unit -> assertThat(unit).isNull())
                    .onFailure(cause -> assertThat(cause).isInstanceOf(EnvironmentError.OperationNotSupported.class));
        }
    }

    @Nested
    class StatusMappingTests {

        @Test
        void mapDockerState_created_returnsProvisioning() {
            assertThat(DockerComputeProvider.mapDockerState("created")).isEqualTo(InstanceStatus.PROVISIONING);
        }

        @Test
        void mapDockerState_restarting_returnsProvisioning() {
            assertThat(DockerComputeProvider.mapDockerState("restarting")).isEqualTo(InstanceStatus.PROVISIONING);
        }

        @Test
        void mapDockerState_running_returnsRunning() {
            assertThat(DockerComputeProvider.mapDockerState("running")).isEqualTo(InstanceStatus.RUNNING);
        }

        @Test
        void mapDockerState_exited_returnsStopping() {
            assertThat(DockerComputeProvider.mapDockerState("exited")).isEqualTo(InstanceStatus.STOPPING);
        }

        @Test
        void mapDockerState_paused_returnsStopping() {
            assertThat(DockerComputeProvider.mapDockerState("paused")).isEqualTo(InstanceStatus.STOPPING);
        }

        @Test
        void mapDockerState_dead_returnsTerminated() {
            assertThat(DockerComputeProvider.mapDockerState("dead")).isEqualTo(InstanceStatus.TERMINATED);
        }

        /// #1049 — exhaustive over Docker Engine's documented `ContainerState.Status` enum (API reference:
        /// created, running, paused, restarting, removing, exited, dead), plus one undocumented value, which
        /// must never read as terminated.
        @Test
        void mapDockerState_everyDocumentedState_andAnUnrecognisedOne_mapExhaustively() {
            var expected = Map.ofEntries(Map.entry("created", InstanceStatus.PROVISIONING),
                                                   Map.entry("running", InstanceStatus.RUNNING),
                                                   Map.entry("paused", InstanceStatus.STOPPING),
                                                   Map.entry("restarting", InstanceStatus.PROVISIONING),
                                                   Map.entry("removing", InstanceStatus.STOPPING),
                                                   Map.entry("exited", InstanceStatus.STOPPING),
                                                   Map.entry("dead", InstanceStatus.TERMINATED),
                                                   Map.entry("garbage", InstanceStatus.UNKNOWN));

            assertThat(expected).hasSize(8);
            expected.forEach((state, mapped) -> assertThat(DockerComputeProvider.mapDockerState(state)).as(state).isEqualTo(mapped));
        }
    }

    @Nested
    class ParseTests {

        @Test
        void parseContainerList_emptyString_returnsEmptyList() {
            assertThat(DockerComputeProvider.parseContainerList("")).isEmpty();
        }

        @Test
        void parseContainerList_singleLine_returnsSingleInstance() {
            var result = DockerComputeProvider.parseContainerList("abc\tnode-0\trunning\tcluster\tcore\tnode-id");

            assertThat(result).hasSize(1);
            assertThat(result.getFirst().id().value()).isEqualTo("abc");
            assertThat(result.getFirst().status()).isEqualTo(InstanceStatus.RUNNING);
        }

        @Test
        void parseInspectOutput_validOutput_returnsInstanceInfo() {
            var result = DockerComputeProvider.parseInspectOutput("running\t/aether-node-0\taether-node-0\tabc123\tobserved-cluster\tworker\taether-node-0",
                                                                  new InstanceId("abc123"));

            assertThat(result.status()).isEqualTo(InstanceStatus.RUNNING);
            assertThat(result.addresses()).contains("aether-node-0");
            assertThat(result.tags()).containsEntry("aether.cluster", "observed-cluster").containsEntry("aether.role", "worker");
            assertThat(result.nodeId().unwrap()).isEqualTo("aether-node-0");
        }
    }

    @Nested
    class EnvironmentIntegrationTests {

        @Test
        void compute_returnsProvider() {
            var integration = DockerEnvironmentIntegration.dockerEnvironmentIntegration(testRunner, CONFIG).unwrap();
            assertThat(integration.compute().isPresent()).isTrue();
        }

        @Test
        void secrets_returnsEmpty() {
            var integration = DockerEnvironmentIntegration.dockerEnvironmentIntegration(testRunner, CONFIG).unwrap();
            assertThat(integration.secrets().isPresent()).isFalse();
        }

        @Test
        void loadBalancer_returnsEmpty() {
            var integration = DockerEnvironmentIntegration.dockerEnvironmentIntegration(testRunner, CONFIG).unwrap();
            assertThat(integration.loadBalancer().isPresent()).isFalse();
        }

        @Test
        void discovery_returnsEmpty() {
            var integration = DockerEnvironmentIntegration.dockerEnvironmentIntegration(testRunner, CONFIG).unwrap();
            assertThat(integration.discovery().isPresent()).isFalse();
        }
    }

    @Nested
    class FactoryTests {

        @Test
        void providerName_returnsDocker() {
            var factory = new DockerEnvironmentIntegrationFactory();
            assertThat(factory.providerName()).isEqualTo("docker");
        }

        @Test
        void create_withDefaults_succeeds() {
            var config = new org.pragmatica.aether.environment.CloudConfig("docker", Map.of(), Map.of(),
                                                                            Map.of(), Map.of(), Map.of(), Map.of());
            var factory = new DockerEnvironmentIntegrationFactory();
            var result = factory.create(config);

            result.onFailure(cause -> fail("Expected success but got: " + cause.message()))
                  .onSuccess(env -> assertThat(env.compute().isPresent()).isTrue());
        }

        @Test
        void create_withCustomConfig_appliesValues() {
            var compute = Map.of("image_name", "my-image:latest",
                                 "network_name", "custom-net",
                                 "management_port_base", "9000",
                                 "app_port_base", "9100");
            var config = new org.pragmatica.aether.environment.CloudConfig("docker", Map.of(), compute,
                                                                            Map.of(), Map.of(), Map.of(), Map.of());
            var factory = new DockerEnvironmentIntegrationFactory();
            var result = factory.create(config);

            result.onFailure(cause -> fail("Expected success but got: " + cause.message()))
                  .onSuccess(env -> assertThat(env.compute().isPresent()).isTrue());
        }

        @Test
        void create_withUnresolvedEnvPlaceholder_fallsBackToDefaults() {
            // Simulates the case where ConfigLoader didn't substitute ${env:AETHER_MGMT_PORT_BASE}
            // (env var unset). Integer.parseInt on the literal placeholder fails, factory
            // must fall back to baked-in numeric defaults (5150 / 8070).
            var compute = Map.of("management_port_base", "${env:AETHER_MGMT_PORT_BASE}",
                                 "app_port_base", "${env:AETHER_APP_PORT_BASE}");
            var config = new org.pragmatica.aether.environment.CloudConfig("docker", Map.of(), compute,
                                                                            Map.of(), Map.of(), Map.of(), Map.of());
            var factory = new DockerEnvironmentIntegrationFactory();
            var result = factory.create(config);

            // Factory accepts the input (no failure), produces an integration with defaults.
            result.onFailure(cause -> fail("Expected success but got: " + cause.message()))
                  .onSuccess(env -> assertThat(env.compute().isPresent()).isTrue());
        }
    }

    // --- Assertion helpers ---

    /// Extract the value following `--name` in a captured `docker run` command.
    private static String nameArg(List<String> command) {
        var nameIdx = command.indexOf("--name");
        assertThat(nameIdx).isPositive();
        return command.get(nameIdx + 1);
    }

    private static void assertProvisionedInstance(org.pragmatica.aether.environment.InstanceInfo info) {
        assertThat(info.id().value()).isEqualTo("abc123def456");
        assertThat(info.status()).isEqualTo(InstanceStatus.RUNNING);
        assertThat(info.type()).isEqualTo(InstanceType.ON_DEMAND);
    }

    private static void assertProvisionFailedError(Cause cause) {
        assertThat(cause).isInstanceOf(EnvironmentError.ProvisionFailed.class);
    }

    private static void assertTerminateFailedError(Cause cause) {
        assertThat(cause).isInstanceOf(EnvironmentError.TerminateFailed.class);
    }

    private static void assertListInstancesFailedError(Cause cause) {
        assertThat(cause).isInstanceOf(EnvironmentError.ListInstancesFailed.class);
    }

    private static void assertTwoInstanceList(java.util.List<org.pragmatica.aether.environment.InstanceInfo> instances) {
        assertThat(instances).hasSize(2);
        assertThat(instances.get(0).id().value()).isEqualTo("abc123");
        assertThat(instances.get(0).status()).isEqualTo(InstanceStatus.RUNNING);
        assertThat(instances.get(1).id().value()).isEqualTo("def456");
        assertThat(instances.get(1).status()).isEqualTo(InstanceStatus.STOPPING);
    }

    /// Test stub for DockerCommandRunner that returns canned responses and captures arguments.
    private static String hostEnvWithoutSecret(String name) {
        // #2149: AETHER_CLUSTER_NAME is the cluster fallback; a machine that exports it must not change what these tests see.
        return "AETHER_CLUSTER_NAME".equals(name) || org.pragmatica.aether.environment.ClusterSecretSource.FILE_DELIVERED_ENVS.stream()
                                                                                        .anyMatch(var -> name.equals(var) || name.equals(var + "_FILE"))
               ? null
               : System.getenv(name);
    }

    static final class TestDockerCommandRunner implements DockerCommandRunner {
        List<byte[]> stdins = new ArrayList<>();

        @Override
        public Promise<String> execute(List<String> command, byte[] stdin) {
            stdins.add(stdin);

            return execute(command);
        }

        Promise<String> nextResponse = Promise.success("");
        List<String> lastCommand = List.of();
        List<List<String>> allCommands = new ArrayList<>();
        Queue<Promise<String>> queuedResponses = new LinkedList<>();

        @Override
        public Promise<String> execute(List<String> command) {
            lastCommand = command;
            allCommands.add(List.copyOf(command));
            if (!queuedResponses.isEmpty()) {
                return queuedResponses.poll();
            }
            return nextResponse;
        }
    }
}
