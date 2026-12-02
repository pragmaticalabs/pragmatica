// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.

package org.pragmatica.aether.environment.hetzner;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.pragmatica.aether.environment.CloudProviderSupport;
import org.pragmatica.aether.environment.ClusterName;
import org.pragmatica.aether.environment.EnvironmentError;
import org.pragmatica.aether.environment.FirewallId;
import org.pragmatica.aether.environment.FirewallName;
import org.pragmatica.aether.environment.InstanceId;
import org.pragmatica.aether.environment.InstanceStatus;
import org.pragmatica.aether.environment.InstanceType;
import org.pragmatica.aether.environment.MarketOptions;
import org.pragmatica.aether.environment.NodeGroupConfig;
import org.pragmatica.aether.environment.OperationId;
import org.pragmatica.aether.environment.PlacementHint;
import org.pragmatica.aether.environment.ProvisionContext;
import org.pragmatica.aether.environment.ProvisionRequest;
import org.pragmatica.aether.environment.ProvisionSpec;
import org.pragmatica.aether.environment.SourceName;
import org.pragmatica.cloud.hetzner.HetznerClient;
import org.pragmatica.cloud.hetzner.HetznerError;
import org.pragmatica.cloud.hetzner.api.Firewall;
import org.pragmatica.cloud.hetzner.api.FloatingIp;
import org.pragmatica.cloud.hetzner.api.LoadBalancer;
import org.pragmatica.cloud.hetzner.api.Network;
import org.pragmatica.cloud.hetzner.api.Server;
import org.pragmatica.cloud.hetzner.api.Server.CreateServerRequest;
import org.pragmatica.cloud.hetzner.api.SshKey;
import org.pragmatica.json.JsonMapper;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Unit;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Predicate;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.fail;
import static org.pragmatica.aether.environment.ClusterName.clusterName;
import static org.pragmatica.aether.environment.ClusterName.maybeClusterName;
import static org.assertj.core.api.Assertions.assertThat;
import static org.pragmatica.aether.environment.SourceName.sourceNameOrDefault;
import static org.pragmatica.cloud.hetzner.HetznerConfig.hetznerConfig;

class HetznerComputeProviderTest {

    private static final HetznerEnvironmentConfig CONFIG = HetznerEnvironmentConfig.hetznerEnvironmentConfig(
        hetznerConfig("test-token"),
        "cx22", "ubuntu-24.04", "fsn1",
        List.of(1L, 2L), List.of(10L), List.of(5L),
        "#!/bin/bash\necho hello").unwrap();

    private static HetznerEnvironmentConfig configWith(String serverType, List<Long> sshKeyIds) {
        return HetznerEnvironmentConfig.hetznerEnvironmentConfig(
            hetznerConfig("test-token"),
            serverType, "ubuntu-24.04", "fsn1",
            sshKeyIds, List.of(10L), List.of(5L),
            "#!/bin/bash\necho hello").unwrap();
    }

    private static HetznerEnvironmentConfig configWithRegion(String region) {
        return HetznerEnvironmentConfig.hetznerEnvironmentConfig(
            hetznerConfig("test-token"),
            "cx22", "ubuntu-24.04", region,
            List.of(1L, 2L), List.of(10L), List.of(5L),
            "#!/bin/bash\necho hello").unwrap();
    }

    private static HetznerEnvironmentConfig configWithImage(String image) {
        return HetznerEnvironmentConfig.hetznerEnvironmentConfig(
            hetznerConfig("test-token"),
            "cx22", image, "fsn1",
            List.of(1L, 2L), List.of(10L), List.of(5L),
            "#!/bin/bash\necho hello").unwrap();
    }

    private TestHetznerClient testClient;
    private HetznerComputeProvider provider;

    /// [ComputeProvider#provision(InstanceType)] is a convenience seed whose context carries NO
    /// cluster name, so under RFC-0017 C2 it is refused unless the provider config supplies one.
    /// Tests exercising provisioning mechanics (image, instance info) use this; the refusal itself
    /// is covered by ClusterLabelPreconditionTests.
    private HetznerComputeProvider seededProvider() {
        return HetznerComputeProvider.hetznerComputeProvider(testClient, CONFIG.withDiscovery(clusterName("test-cluster").unwrap()))
                                     .unwrap();
    }

    @BeforeEach
    void setUp() {
        testClient = new TestHetznerClient();
        provider = HetznerComputeProvider.hetznerComputeProvider(testClient, CONFIG).unwrap();
    }

    @Test
    void observedZone_usesNativeLocationNotLabels() {
        var server = new Server(1, "test", "running", serverType(), image(), null, null,
                                Map.of("zone", "claimed"), new Server.Location("hel1"));
        assertThat(HetznerComputeProvider.toInstanceInfo(server).observedZone().unwrap()).isEqualTo("hel1");
    }

    @Nested
    class ProvisionTests {

        @Test
        void provision_success_returnsInstanceInfo() {
            testClient.createServerResponse = Promise.success(runningServer(42, "aether-test"));
            testClient.getServerResponse = Promise.success(runningServer(42, "aether-test"));

            seededProvider().provision(InstanceType.ON_DEMAND)
                            .await()
                            .onFailure(cause -> assertThat(cause).isNull())
                            .onSuccess(HetznerComputeProviderTest::assertProvisionedInstanceInfo);
            assertThat(testClient.lastGetServerId).isEqualTo(42);
        }

        /// #1111: createServer succeeds, then the server reports `off` (boot crash). The server EXISTS and bills, so the cause that leaves
        /// `createFrom` must say so (typed), not read as a plain rejection.
        @Test
        void provision_serverCrashesDuringBoot_failsWithTheTypedReadinessTimeout() {
            testClient.createServerResponse = Promise.success(runningServer(42, "aether-test"));
            testClient.getServerResponse = Promise.success(new Server(42, "aether-test", "off", serverType(), image(),
                                                                       publicNet("1.2.3.4"), List.of(), Map.of(), null));

            seededProvider().provision(InstanceType.ON_DEMAND)
                            .await()
                            .onSuccess(info -> assertThat(info).as("expected readiness failure, not a phantom success").isNull())
                            .onFailure(cause -> assertThat(cause).as("#1111: the readiness timeout reaches the caller typed (the instance EXISTS), never flattened into a provision failure").isInstanceOf(EnvironmentError.ProvisionReadinessTimeout.class));
        }

        @Test
        void provision_failure_mapsToEnvironmentError() {
            testClient.createServerResponse = new HetznerError.ApiError(500, "server_error", "Internal error").promise();

            provider.provision(InstanceType.ON_DEMAND)
                    .await()
                    .onSuccess(info -> assertThat(info).isNull())
                    .onFailure(HetznerComputeProviderTest::assertProvisionFailedError);
        }

        @Test
        void provision_capacityUnavailable_mapsToCapacityUnavailableWithAttemptedZone() {
            // Hetzner placement-capacity signal: 412 with code "resource_unavailable"
            // ("error during placement"). Must surface as the RETRYABLE CapacityUnavailable
            // carrying the attempted zone so the bootstrap can rotate to the next zone.
            testClient.createServerResponse =
                new HetznerError.ApiError(412, "resource_unavailable", "error during placement").promise();
            var context = ProvisionContext.provisionContext(maybeClusterName("cluster-x"),
                                                             "core",
                                                             sourceNameOrDefault("eu-1"),
                                                             ProvisionContext.PROVISIONED_BY_BOOTSTRAP);
            var spec = ProvisionSpec.provisionSpec(InstanceType.ON_DEMAND, "cx22", "core", context)
                                    .unwrap()
                                    .withPlacement(PlacementHint.zoneHint("nbg1"));

            provider.provision(spec)
                    .await()
                    .onSuccess(info -> assertThat(info).isNull())
                    .onFailure(HetznerComputeProviderTest::assertCapacityUnavailableInNbg1);
        }

        /// The measured 2026-09-10 incident: Hetzner refuses a RETIRED server type with a body that
        /// names neither the type nor the location. The provider must thread both onto the failure,
        /// otherwise the operator sees only "unsupported location for server type" and has no way to
        /// tell which of the two to change.
        ///
        /// `zz-sentinel-server-type-99` is a value no Hetzner catalogue contains, so this passes only
        /// if the requested type is genuinely threaded through rather than matched incidentally.
        @Test
        void provision_unsupportedLocationForServerType_namesRequestedTypeAndLocation() {
            testClient.createServerResponse =
                new HetznerError.ApiError(422, "invalid_input", "unsupported location for server type").promise();
            var context = ProvisionContext.provisionContext(maybeClusterName("cluster-x"),
                                                             "core",
                                                             sourceNameOrDefault("eu-1"),
                                                             ProvisionContext.PROVISIONED_BY_BOOTSTRAP);
            var spec = ProvisionSpec.provisionSpec(InstanceType.ON_DEMAND, "zz-sentinel-server-type-99", "core", context)
                                    .unwrap()
                                    .withPlacement(PlacementHint.zoneHint("hel1"));

            provider.provision(spec)
                    .await()
                    .onSuccess(info -> assertThat(info).isNull())
                    .onFailure(HetznerComputeProviderTest::assertProvisionFailedNamesSentinelTypeInHel1);
        }

        @Test
        void provision_nonCapacityApiError_mapsToProvisionFailed() {
            // A 412 with a DIFFERENT code (or any other status) is NOT a capacity signal —
            // it must stay ProvisionFailed (non-retryable), so rotation does not waste attempts.
            testClient.createServerResponse =
                new HetznerError.ApiError(412, "uniqueness_error", "server name taken").promise();

            provider.provision(InstanceType.ON_DEMAND)
                    .await()
                    .onSuccess(info -> assertThat(info).isNull())
                    .onFailure(HetznerComputeProviderTest::assertProvisionFailedError);
        }

        @Test
        void provision_contextWithNodeId_setsAetherNodeIdLabelOnServer() {
            testClient.createServerResponse = Promise.success(runningServer(42, "aether-test"));
            var context = ProvisionContext.provisionContext(maybeClusterName("cluster-x"),
                                                              "core",
                                                              sourceNameOrDefault("eu-1"),
                                                              ProvisionContext.PROVISIONED_BY_CTM)
                                                       .withNodeId("aether-core-node-test123");
            var spec = ProvisionSpec.provisionSpec(InstanceType.ON_DEMAND, "cx22", "core", context).unwrap();

            provider.provision(spec).await().onFailure(cause -> assertThat(cause).isNull());

            assertThat(testClient.lastCreateServerRequest).isNotNull();
            assertThat(testClient.lastCreateServerRequest.labels())
                    .containsEntry(HetznerComputeProvider.NODE_ID_LABEL, "aether-core-node-test123")
                    .containsEntry("aether-cluster", "cluster-x")
                    .containsEntry("aether-role", "core")
                    .containsEntry("aether-source", "eu-1");
        }

        @Test
        void listInstances_withDottedNodeIdTag_translatesToHetznerLabel() {
            testClient.listServersResponse = Promise.success(List.of(
                serverWithLabels(7, "matched", Map.of(HetznerComputeProvider.NODE_ID_LABEL, "aether-core-node-x"))));

            provider.listInstances(Map.of(HetznerComputeProvider.UPPER_LAYER_NODE_ID_TAG, "aether-core-node-x"))
                    .await()
                    .onFailure(cause -> assertThat(cause).isNull())
                    .onSuccess(instances -> assertThat(instances).hasSize(1));

            assertThat(testClient.lastLabelSelector)
                    .as("upper-layer dotted aether.node-id translated to native hyphenated form")
                    .isEqualTo("aether-node-id=aether-core-node-x");
        }
    }

    @Nested
    class ProfileInheritanceTests {

        @Test
        void provision_specConcreteInstanceType_usedAsServerType() {
            testClient.createServerResponse = Promise.success(runningServer(42, "aether-test"));

            provider.provision(ctmSpec("ccx23")).await().onFailure(cause -> assertThat(cause).isNull());

            assertThat(testClient.lastCreateServerRequest.serverType()).isEqualTo("ccx23");
        }

        @Test
        void provision_specDefaultSentinel_fallsBackToConfigServerType() {
            testClient.createServerResponse = Promise.success(runningServer(42, "aether-test"));

            provider.provision(ctmSpec("default")).await().onFailure(cause -> assertThat(cause).isNull());

            assertThat(testClient.lastCreateServerRequest.serverType()).isEqualTo("cx22");
        }

        /// #992: a blank region never reaches the wire as `"location":""`. `cluster init` demands a region,
        /// but a config written any other way (by hand, templated, an older CLI) reaches the provider too, and
        /// Hetzner is the one provider whose placement is not already a required credential. Refused before
        /// any Hetzner call, so no server lands in a location nobody named.
        @Test
        void provision_blankRegion_failsBeforeCreateServer() {
            var regionlessProvider = HetznerComputeProvider.hetznerComputeProvider(testClient, configWithRegion(""))
                                                           .unwrap();

            var result = regionlessProvider.provision(ctmSpec("default")).await();

            assertThat(result.isFailure()).as("a blank region must refuse the provision: %s", result).isTrue();
            result.onFailure(cause -> assertThat(cause.message()).contains("region"));
            assertThat(testClient.lastCreateServerRequest)
                    .as("#992: the create-server call must never be sent with an empty location")
                    .isNull();
        }

        @Test
        void provision_noServerTypeResolvable_failsLoudWithoutHardcodedDefault() {
            var typelessProvider = HetznerComputeProvider.hetznerComputeProvider(testClient,
                                                                                configWith("", List.of(1L, 2L))).unwrap();

            typelessProvider.provision(ctmSpec("default"))
                            .await()
                            .onSuccess(info -> assertThat(info).isNull())
                            .onFailure(HetznerComputeProviderTest::assertProvisionFailedError);

            assertThat(testClient.lastCreateServerRequest)
                    .as("provision must fail before createServer — no cx33 fallback")
                    .isNull();
        }

        @Test
        void provision_configHasSshKeyIds_usedWithoutLookup() {
            testClient.createServerResponse = Promise.success(runningServer(42, "aether-test"));

            provider.provision(ctmSpec("cx22")).await().onFailure(cause -> assertThat(cause).isNull());

            assertThat(testClient.lastCreateServerRequest.sshKeys()).containsExactly(1L, 2L);
            assertThat(testClient.listSshKeysCalled)
                    .as("config already carries ssh_key_ids — no provider-side lookup")
                    .isFalse();
        }

        @Test
        void provision_emptyConfigSshKeyIds_looksUpBootstrapPrefixedKeys() {
            var keylessProvider = HetznerComputeProvider.hetznerComputeProvider(testClient,
                                                                               configWith("cx22", List.of())).unwrap();
            testClient.createServerResponse = Promise.success(runningServer(42, "aether-test"));
            // RFC-0016 W3 §3.3 — the lookup now matches the CLUSTER-SCOPED prefix
            // `aether-bootstrap-<cluster>` (ctmSpec context cluster = "cluster-x"), never the old
            // account-wide bare `aether-bootstrap`. Key 7 is scoped to this cluster and matches; the
            // laptop key does not. Same INTENT: empty config ids -> name-prefix lookup finds the
            // cluster's keys.
            testClient.listSshKeysResponse = Promise.success(List.of(
                new SshKey(7, "aether-bootstrap-cluster-x-op", "aa:bb", "ssh-ed25519 AAAA"),
                new SshKey(9, "someones-laptop", "cc:dd", "ssh-ed25519 BBBB")));

            keylessProvider.provision(ctmSpec("cx22")).await().onFailure(cause -> assertThat(cause).isNull());

            assertThat(testClient.listSshKeysCalled).isTrue();
            assertThat(testClient.lastCreateServerRequest.sshKeys())
                    .as("only this cluster's aether-bootstrap-<cluster>-prefixed keys are attached")
                    .containsExactly(7L);
        }

        @Test
        void provision_emptyConfigSshKeyIdsAndNoBootstrapKeys_createsWithoutSshKeys() {
            var keylessProvider = HetznerComputeProvider.hetznerComputeProvider(testClient,
                                                                               configWith("cx22", List.of())).unwrap();
            testClient.createServerResponse = Promise.success(runningServer(42, "aether-test"));
            testClient.listSshKeysResponse = Promise.success(List.of(
                new SshKey(9, "someones-laptop", "cc:dd", "ssh-ed25519 BBBB")));

            keylessProvider.provision(ctmSpec("cx22")).await().onFailure(cause -> assertThat(cause).isNull());

            assertThat(testClient.lastCreateServerRequest.sshKeys()).isEmpty();
        }

        @Test
        void provision_emptyConfigSshKeyIds_ignoresOtherClustersBootstrapKeys() {
            // RFC-0016 W3 §3.3 — account-wide bare-prefix guessing is DELETED: a key scoped to a
            // DIFFERENT cluster (`aether-bootstrap-other-cluster-*`) must NOT be attached when
            // provisioning for "cluster-x". Only this cluster's own scoped key (id 7) matches.
            var keylessProvider = HetznerComputeProvider.hetznerComputeProvider(testClient,
                                                                               configWith("cx22", List.of())).unwrap();
            testClient.createServerResponse = Promise.success(runningServer(42, "aether-test"));
            testClient.listSshKeysResponse = Promise.success(List.of(
                new SshKey(7, "aether-bootstrap-cluster-x-op", "aa:bb", "ssh-ed25519 AAAA"),
                new SshKey(8, "aether-bootstrap-other-cluster-op", "ee:ff", "ssh-ed25519 CCCC")));

            keylessProvider.provision(ctmSpec("cx22")).await().onFailure(cause -> assertThat(cause).isNull());

            assertThat(testClient.lastCreateServerRequest.sshKeys())
                    .as("a leader resolves ONLY its own cluster's scoped keys, never another cluster's")
                    .containsExactly(7L);
        }

        @Test
        void provision_emptyConfigSshKeyIds_prodDoesNotMatchProductionKeys() {
            // #444 — delimiter-boundary matching (`prefix + "-"`): provisioning for cluster "prod"
            // (prefix `aether-bootstrap-prod`) must NOT attach "production"'s keys. Under the old bare
            // `startsWith` this collided ("aether-bootstrap-production-op".startsWith("aether-bootstrap-prod"));
            // requiring the trailing '-' fixes non-delimiter string-prefix pairs like prod/production.
            var keylessProvider = HetznerComputeProvider.hetznerComputeProvider(testClient,
                                                                               configWith("cx22", List.of())).unwrap();
            testClient.createServerResponse = Promise.success(runningServer(42, "aether-test"));
            testClient.listSshKeysResponse = Promise.success(List.of(
                new SshKey(7, "aether-bootstrap-prod-op", "aa:bb", "ssh-ed25519 AAAA"),
                new SshKey(8, "aether-bootstrap-production-op", "ee:ff", "ssh-ed25519 CCCC")));
            var context = ProvisionContext.provisionContext(maybeClusterName("prod"), "core", sourceNameOrDefault("eu-1"), ProvisionContext.PROVISIONED_BY_CTM)
                                          .withNodeId("aether-core-node-prod");
            var spec = ProvisionSpec.provisionSpec(InstanceType.ON_DEMAND, "cx22", "core", context).unwrap();

            keylessProvider.provision(spec).await().onFailure(cause -> assertThat(cause).isNull());

            assertThat(testClient.lastCreateServerRequest.sshKeys())
                    .as("cluster 'prod' matches only 'aether-bootstrap-prod-*', never 'production'")
                    .containsExactly(7L);
        }

        @Test
        void createServerPayload_serializesServerTypeSshKeysAndLabels() {
            testClient.createServerResponse = Promise.success(runningServer(42, "aether-test"));

            provider.provision(ctmSpec("ccx23")).await().onFailure(cause -> assertThat(cause).isNull());

            var json = JsonMapper.defaultJsonMapper().writeAsString(testClient.lastCreateServerRequest).unwrap();

            assertThat(json)
                    .contains("\"server_type\":\"ccx23\"")
                    .contains("\"ssh_keys\":[1,2]")
                    .contains("\"labels\":")
                    .contains("aether-cluster")
                    .contains("aether-node-id");
        }

        @Test
        void provision_bootstrapSeedWithConfigImage_usedAsCreateServerImage() {
            // #459 — the spec-level [source...] image lands in config.image() (threaded by
            // ProviderResolver for seeds); the bootstrap seed provision must carry it to the create
            // request instead of the hardcoded default.
            testClient.createServerResponse = Promise.success(runningServer(42, "aether-test"));

            seededProvider().provision(InstanceType.ON_DEMAND)
                            .await()
                            .onFailure(cause -> assertThat(cause).isNull());

            assertThat(testClient.lastCreateServerRequest.image()).isEqualTo("ubuntu-24.04");
        }

        @Test
        void provision_ctmReplacementWithConfigImage_usedAsCreateServerImage() {
            // #459 — a CTM auto-heal replacement resolves the image from the leader's node
            // [cloud.compute] image (config.image()), so the replacement boots the same snapshot.
            testClient.createServerResponse = Promise.success(runningServer(42, "aether-test"));

            provider.provision(ctmSpec("cx22")).await().onFailure(cause -> assertThat(cause).isNull());

            assertThat(testClient.lastCreateServerRequest.image()).isEqualTo("ubuntu-24.04");
        }

        @Test
        void provision_noImageResolvable_fallsBackToLoudHardcodedDefault() {
            // #459 — unlike server_type (which fails loud), an unresolved image keeps the SAFE stock
            // default so the VM still boots; the fallback is made LOUD via a WARN (not asserted here)
            // so an operator who intended a snapshot sees the stock image was used.
            var imagelessProvider = HetznerComputeProvider.hetznerComputeProvider(testClient,
                                                                                  configWithImage("")).unwrap();
            testClient.createServerResponse = Promise.success(runningServer(42, "aether-test"));

            imagelessProvider.provision(ctmSpec("cx22")).await().onFailure(cause -> assertThat(cause).isNull());

            assertThat(testClient.lastCreateServerRequest.image()).isEqualTo("ubuntu-22.04");
        }

        private ProvisionSpec ctmSpec(String instanceSize) {
            var context = ProvisionContext.provisionContext(maybeClusterName("cluster-x"),
                                                            "core",
                                                            sourceNameOrDefault("eu-1"),
                                                            ProvisionContext.PROVISIONED_BY_CTM)
                                          .withNodeId("aether-core-node-test123");

            return ProvisionSpec.provisionSpec(InstanceType.ON_DEMAND, instanceSize, "core", context).unwrap();
        }
    }

    @Nested
    class CreateFromTests {

        @Test
        void createFrom_carriesAllResolvedFields_toCreateServerRequest() {
            // The resolved ProvisionRequest is total: createFrom consumes instanceSize/image/zone/
            // userData verbatim (no provider-side re-derivation) and stamps the context labels.
            testClient.createServerResponse = Promise.success(runningServer(42, "aether-test"));
            var context = ProvisionContext.forBootstrap(clusterName("prod-cluster").unwrap(), "core", sourceNameOrDefault("eu-1"), "eu-1-core-0");
            var request = new ProvisionRequest(InstanceType.ON_DEMAND,
                                               "ccx23",
                                               "snapshot-42",
                                               "nbg1",
                                               Option.some("#!/bin/bash\necho boot"),
                                               MarketOptions.ON_DEMAND,
                                               context);

            provider.createFrom(request).await().onFailure(cause -> assertThat(cause).isNull());

            var sent = testClient.lastCreateServerRequest;
            assertThat(sent.serverType()).isEqualTo("ccx23");
            assertThat(sent.image()).isEqualTo("snapshot-42");
            assertThat(sent.location()).isEqualTo("nbg1");
            assertThat(sent.userData()).isEqualTo("#!/bin/bash\necho boot");
            assertThat(sent.labels())
                    .containsEntry("aether-cluster", "prod-cluster")
                    .containsEntry("aether-role", "core")
                    .containsEntry(HetznerComputeProvider.NODE_ID_LABEL, "eu-1-core-0");
        }

        @Test
        void createFrom_absentUserData_sentAsEmptyString() {
            testClient.createServerResponse = Promise.success(runningServer(42, "aether-test"));
            var context = ProvisionContext.forBootstrap(clusterName("prod").unwrap(), "core", sourceNameOrDefault("eu-1"), "n0");
            var request = new ProvisionRequest(InstanceType.ON_DEMAND, "cx22", "ubuntu-24.04", "fsn1",
                                               Option.empty(), MarketOptions.ON_DEMAND, context);

            provider.createFrom(request).await().onFailure(cause -> assertThat(cause).isNull());

            assertThat(testClient.lastCreateServerRequest.userData()).isEmpty();
        }

        @Test
        void createFrom_spotRequest_rejectedLoudBeforeCreate() {
            // Hetzner has no spot product; a SPOT request (unreachable behind PF-16) must fail loud
            // rather than silently provision an on-demand server — no createServer call is issued.
            var context = ProvisionContext.forBootstrap(clusterName("prod").unwrap(), "spot", sourceNameOrDefault("eu-1"), "n0");
            var request = new ProvisionRequest(InstanceType.SPOT, "cx22", "ubuntu-24.04", "fsn1",
                                               Option.empty(), MarketOptions.spot(), context);

            provider.createFrom(request)
                    .await()
                    .onSuccess(info -> assertThat(info).isNull())
                    .onFailure(HetznerComputeProviderTest::assertProvisionFailedError);

            assertThat(testClient.lastCreateServerRequest)
                    .as("spot request must fail before createServer")
                    .isNull();
        }
    }

    /// G1-a (P-G1 A2/A3): Hetzner refuses a second server with an existing name, atomically, so the name is the
    /// provider-side deduplication key. It is the node id, lower case (names are case-sensitive, A4), and the
    /// `aether.op` label carries the same value for lookup.
    @Nested
    class OperationNamingTests {
        private static final String OPERATION_LABEL = "aether.op";


        @Test
        void createFrom_namesTheServerWithTheNodeId() {
            testClient.createServerResponse = Promise.success(runningServer(42, "aether-test"));

            provider.createFrom(requestFor("aether-prod-node-01jabcdefghjkmnpqrstvwxyz0")).await()
                    .onFailure(cause -> assertThat(cause).isNull());

            assertThat(testClient.lastCreateServerRequest.name()).isEqualTo("prod-aether-prod-node-01jabcdefghjkmnpqrstvwxyz0");
            assertThat(testClient.lastCreateServerRequest.labels()).containsEntry(HetznerComputeProvider.NODE_ID_LABEL, "aether-prod-node-01jabcdefghjkmnpqrstvwxyz0");
        }

        @Test
        void createFrom_stampsTheOperationLabelBesideTheNodeIdLabel() {
            testClient.createServerResponse = Promise.success(runningServer(42, "aether-test"));

            provider.createFrom(requestFor("eu-1-core-0")).await().onFailure(cause -> assertThat(cause).isNull());

            assertThat(testClient.lastCreateServerRequest.labels())
                    .containsEntry(OPERATION_LABEL, "prod-eu-1-core-0")
                    .containsEntry(HetznerComputeProvider.NODE_ID_LABEL, "eu-1-core-0");
        }

        @Test
        void provision_withoutANodeId_namesTheServerWithTheIdItLabelsTheNode() {
            testClient.createServerResponse = Promise.success(runningServer(42, "aether-test"));
            var context = ProvisionContext.provisionContext(maybeClusterName("prod"), "core", sourceNameOrDefault("eu-1"),
                                                            ProvisionContext.PROVISIONED_BY_CTM);
            var spec = ProvisionSpec.provisionSpec(InstanceType.ON_DEMAND, "cx22", "core", context).unwrap();

            provider.provision(spec).await().onFailure(cause -> assertThat(cause).isNull());

            var sent = testClient.lastCreateServerRequest;
            assertThat(sent.name())
                    .isEqualTo("prod-" + sent.labels().get(HetznerComputeProvider.NODE_ID_LABEL))
                    .isEqualTo(sent.labels().get(OPERATION_LABEL))
                    .matches("[a-z0-9-]{1,63}");
        }

        @Test
        void honoursOperationId_isDeclared_soTheBoundaryHandsOneOver() {
            assertThat(provider.honoursOperationId()).isTrue();
        }

        @Test
        void createFrom_requestOperationId_namesTheServerOverTheContextNodeId() {
            testClient.createServerResponse = Promise.success(runningServer(42, "aether-test"));

            provider.createFrom(withOperation(requestFor("eu-1-core-0"), "op-1")).await()
                    .onFailure(cause -> assertThat(cause).isNull());

            assertThat(testClient.lastCreateServerRequest.name()).isEqualTo("op-1");
            assertThat(testClient.lastCreateServerRequest.labels())
                    .containsEntry(OPERATION_LABEL, "op-1")
                    .containsEntry(HetznerComputeProvider.NODE_ID_LABEL, "eu-1-core-0");
        }

        @Test
        void createFrom_uniquenessError_serverOfOurClusterButAnotherNodeId_isNameHeldByOther() {
            testClient.createServerResponse = nameTaken();
            testClient.listServersResponse = Promise.success(List.of(serverNamed(79, "prod-eu-1-core-0", "prod", "someone-else")));

            provider.createFrom(requestFor("eu-1-core-0"))
                    .await()
                    .onSuccess(info -> assertThat(info).isNull())
                    .onFailure(cause -> assertThat(cause).isInstanceOf(EnvironmentError.NameHeldByOther.class));
        }

        @Test
        void createFrom_nodeIdWithUpperCase_isRefusedBeforeAnyCreate() {
            // Names are case-sensitive (P-G1 A4): an upper-case twin of a lower-case name is a different server, so it must not be created.
            provider.createFrom(requestFor("Node-1"))
                    .await()
                    .onSuccess(info -> assertThat(info).isNull())
                    .onFailure(HetznerComputeProviderTest::assertProvisionFailedError);

            assertThat(testClient.createServerCalls).isZero();
        }

        @Test
        void createFrom_nodeIdLongerThanAServerName_isRefusedBeforeAnyCreate() {
            provider.createFrom(requestFor("a".repeat(64)))
                    .await()
                    .onSuccess(info -> assertThat(info).isNull())
                    .onFailure(HetznerComputeProviderTest::assertProvisionFailedError);

            assertThat(testClient.createServerCalls).isZero();
        }

        @Test
        void createFrom_uniquenessError_serverCarryingOurLabels_isAlreadyExistsAndNothingIsCreatedAgain() {
            testClient.createServerResponse = nameTaken();
            testClient.listServersResponse = Promise.success(List.of(serverNamed(77, "prod-eu-1-core-0", "prod", "eu-1-core-0")));

            provider.createFrom(requestFor("eu-1-core-0"))
                    .await()
                    .onSuccess(info -> assertThat(info).isNull())
                    .onFailure(cause -> assertAlreadyExists(cause, "77"));

            assertThat(testClient.createServerCalls).isEqualTo(1);
        }

        @Test
        void createFrom_uniquenessError_looksTheHolderUpByExactName() {
            testClient.createServerResponse = nameTaken();
            testClient.listServersResponse = Promise.success(List.of(serverNamed(80, "prod-eu-1-core-1", "prod", "eu-1-core-1"),
                                                                     serverNamed(77, "prod-eu-1-core-0", "prod", "eu-1-core-0")));

            provider.createFrom(requestFor("eu-1-core-0"))
                    .await()
                    .onSuccess(info -> assertThat(info).isNull())
                    .onFailure(cause -> assertAlreadyExists(cause, "77"));
        }

        @Test
        void createFrom_uniquenessError_serverOfAnotherCluster_isNameHeldByOtherAndNeverAdopted() {
            testClient.createServerResponse = nameTaken();
            testClient.listServersResponse = Promise.success(List.of(serverNamed(78, "prod-eu-1-core-0", "other-cluster", "eu-1-core-0")));

            provider.createFrom(requestFor("eu-1-core-0"))
                    .await()
                    .onSuccess(info -> assertThat(info).isNull())
                    .onFailure(cause -> assertThat(cause).isInstanceOfSatisfying(EnvironmentError.NameHeldByOther.class,
                                                                                 held -> assertThat(held.holder().value()).isEqualTo("78")));

            assertThat(testClient.createServerCalls).isEqualTo(1);
        }

        @Test
        void createFrom_uniquenessError_nameNotListed_isAFailedCreateNotAnAdoption() {
            // The visibility lag (P-G1 A6): the name is taken but the listing does not show it yet. Nothing is adopted and nothing is created again.
            testClient.createServerResponse = nameTaken();
            testClient.listServersResponse = Promise.success(List.of());

            provider.createFrom(requestFor("eu-1-core-0"))
                    .await()
                    .onSuccess(info -> assertThat(info).isNull())
                    .onFailure(HetznerComputeProviderTest::assertProvisionFailedError);

            assertThat(testClient.createServerCalls).isEqualTo(1);
        }

        @Test
        void createFrom_otherConflict_isNotTakenForAnExistingServer() {
            testClient.createServerResponse = new HetznerError.ApiError(409, "conflict", "resource is locked").promise();
            testClient.listServersResponse = Promise.success(List.of(serverNamed(77, "prod-eu-1-core-0", "prod", "eu-1-core-0")));

            provider.createFrom(requestFor("eu-1-core-0"))
                    .await()
                    .onSuccess(info -> assertThat(info).isNull())
                    .onFailure(HetznerComputeProviderTest::assertProvisionFailedError);
        }

        @Test
        void createFrom_serverError_isAFailedCreate_neverAnExistingServer() {
            testClient.createServerResponse = new HetznerError.ApiError(500, "server_error", "boom").promise();
            testClient.listServersResponse = Promise.success(List.of(serverNamed(77, "prod-eu-1-core-0", "prod", "eu-1-core-0")));

            provider.createFrom(requestFor("eu-1-core-0"))
                    .await()
                    .onSuccess(info -> assertThat(info).isNull())
                    .onFailure(HetznerComputeProviderTest::assertProvisionFailedError);

            assertThat(testClient.createServerCalls).isEqualTo(1);
        }

        private static ProvisionRequest withOperation(ProvisionRequest request, String operation) {
            return new ProvisionRequest(request.market(), request.instanceSize(), request.image(), request.zone(), request.userData(),
                                        request.marketOptions(), request.context(),
                                        Option.some(OperationId.operationId(operation).unwrap()));
        }

        private static Promise<Server> nameTaken() {
            return new HetznerError.ApiError(409, "uniqueness_error", "server name is already used").promise();
        }

        private static Server serverNamed(long id, String name, String cluster, String nodeId) {
            return new Server(id, name, "initializing", serverType(), image(), publicNet("5.6.7.8"), List.of(),
                              Map.of("aether-cluster", cluster, HetznerComputeProvider.NODE_ID_LABEL, nodeId), null);
        }

        private static void assertAlreadyExists(Cause cause, String serverId) {
            assertThat(cause).isInstanceOfSatisfying(EnvironmentError.AlreadyExists.class,
                                                     existing -> assertThat(existing.existing().id().value()).isEqualTo(serverId));
        }

        private ProvisionRequest requestFor(String nodeId) {
            var context = ProvisionContext.forBootstrap(clusterName("prod").unwrap(), "core", sourceNameOrDefault("eu-1"), nodeId);

            return new ProvisionRequest(InstanceType.ON_DEMAND, "cx22", "ubuntu-24.04", "fsn1",
                                        Option.empty(), MarketOptions.ON_DEMAND, context);
        }
    }

    @Nested
    class LabelWiringTests {

        @Test
        void bootstrapContext_stampsRealClusterAndRole() {
            testClient.createServerResponse = Promise.success(runningServer(42, "aether-test"));
            var context = ProvisionContext.forBootstrap(clusterName("prod-cluster").unwrap(), "core", sourceNameOrDefault("eu-1"), "eu-1-core-0");
            var spec = ProvisionSpec.provisionSpec(InstanceType.ON_DEMAND, "cx22", "core", context).unwrap();

            provider.provision(spec).await().onFailure(cause -> assertThat(cause).isNull());

            assertThat(testClient.lastCreateServerRequest.labels())
                    .containsEntry("aether-cluster", "prod-cluster")
                    .containsEntry("aether-role", "core")
                    .containsEntry(HetznerComputeProvider.NODE_ID_LABEL, "eu-1-core-0");
        }

        @Test
        void replacementContext_stampsRealClusterAndRole() {
            testClient.createServerResponse = Promise.success(runningServer(42, "aether-test"));
            var context = ProvisionContext.forReplacement(maybeClusterName("prod-cluster"), "core", "node-abc", "peers", 5);
            var spec = ProvisionSpec.provisionSpec(InstanceType.ON_DEMAND, "cx22", "core", context).unwrap();

            provider.provision(spec).await().onFailure(cause -> assertThat(cause).isNull());

            assertThat(testClient.lastCreateServerRequest.labels())
                    .containsEntry("aether-cluster", "prod-cluster")
                    .containsEntry("aether-role", "core")
                    .containsEntry(HetznerComputeProvider.NODE_ID_LABEL, "node-abc");
        }

        @Test
        void waveNodeGroupWithClusterTag_stampsRealCluster() {
            // 11 characters: the longest cluster name whose minted ids still name a Hetzner server (<cluster>-<nodeId>, 63 characters)
            // #442 v2b — WaveExecutor now threads the real cluster name into the group tags; this
            // proves that input reaches the VM label via CloudProviderSupport.toContext → provider.
            testClient.createServerResponse = Promise.success(runningServer(42, "aether-test"));
            var group = NodeGroupConfig.nodeGroupConfig(sourceNameOrDefault("eu-1"), "core", 1, "cx22", "fsn1",
                                                        Map.of("aether-cluster", "prodcluster",
                                                               "aether-source", "eu-1",
                                                               "aether-role", "core"));

            CloudProviderSupport.provisionVia(provider, group).await().onFailure(cause -> assertThat(cause).isNull());

            assertThat(testClient.lastCreateServerRequest.labels())
                    .containsEntry("aether-cluster", "prodcluster")
                    .containsEntry("aether-role", "core");
        }

        @Test
        void emptyClusterContext_fallsBackToConfigDiscoveryName() {
            // On a RUNNING node the provider config carries the cluster name (from [cloud.discovery]
            // cluster_name), so even an empty-tag context resolves a real name rather than "unknown".
            // This is why the wave gap is latent in production and surfaces only when the config name
            // is also absent (e.g. an older jar) — the label is never left blank.
            var configWithName = CONFIG.withDiscovery(clusterName("prod-cluster").unwrap());
            var providerWithName = HetznerComputeProvider.hetznerComputeProvider(testClient, configWithName).unwrap();
            testClient.createServerResponse = Promise.success(runningServer(42, "aether-test"));
            var group = NodeGroupConfig.nodeGroupConfig(sourceNameOrDefault("eu-1"), "core", 1, "cx22", "fsn1", Map.of());

            CloudProviderSupport.provisionVia(providerWithName, group).await().onFailure(cause -> assertThat(cause).isNull());

            assertThat(testClient.lastCreateServerRequest.labels().get("aether-cluster"))
                    .as("empty context resolves the config discovery name, never left as 'unknown'")
                    .isNotEqualTo("unknown");
        }

        /// Supersedes the former `invalidClusterName_sanitizedToHetznerConstraints`. That test drove a
        /// context built from `"my cluster!"` and asserted the label sanitizer coerced it to
        /// `my-cluster` — a name that no longer round-trips with the `aether-cluster=<name>` selector
        /// destroy sweeps use. `ClusterName` removes the input: an out-of-alphabet name cannot reach a
        /// context at all, so the label is stamped BYTE-EXACT and the coercion is unreachable. Both
        /// halves are asserted here, because the guarantee is only worth as much as the rejection.
        @Test
        void clusterNameOutsideHetznerAlphabet_isUnrepresentable_soTheLabelIsStampedByteExact() {
            clusterName("my cluster!").onSuccess(name -> fail("'my cluster!' must not parse: " + name));
            testClient.createServerResponse = Promise.success(runningServer(42, "aether-test"));
            var context = ProvisionContext.forBootstrap(clusterName("my-cluster").unwrap(), "core", sourceNameOrDefault("eu-1"), "eu-1-core-0");
            var spec = ProvisionSpec.provisionSpec(InstanceType.ON_DEMAND, "cx22", "core", context).unwrap();

            provider.provision(spec).await().onFailure(cause -> assertThat(cause).isNull());

            assertThat(testClient.lastCreateServerRequest.labels())
                    .containsEntry("aether-cluster", "my-cluster");
        }
    }

    @Nested
    class TerminateTests {

        @Test
        void terminate_success_returnsUnit() {
            testClient.deleteServerResponse = Promise.success(Unit.unit());

            provider.terminate(new InstanceId("42"))
                    .await()
                    .onFailure(cause -> assertThat(cause).isNull())
                    .onSuccess(unit -> assertThat(unit).isNotNull());

            assertThat(testClient.lastDeletedServerId).isEqualTo(42L);
        }

        @Test
        void terminate_failure_mapsToEnvironmentError() {
            testClient.deleteServerResponse = new HetznerError.ApiError(500, "server_error", "Internal").promise();

            provider.terminate(new InstanceId("99"))
                    .await()
                    .onSuccess(unit -> assertThat(unit).isNull())
                    .onFailure(HetznerComputeProviderTest::assertTerminateFailedError);
        }

        /// A 404 on delete means the server is ALREADY GONE — the outcome terminate was asked for.
        /// Distinguishing it lets teardown be idempotent, so a destroy that failed for any other
        /// reason can succeed on retry instead of re-reporting "termination failed" forever.
        @Test
        void terminate_whenServerAlreadyGone_mapsToInstanceNotFound() {
            testClient.deleteServerResponse = new HetznerError.ApiError(404, "not_found", "Not found").promise();

            provider.terminate(new InstanceId("99"))
                    .await()
                    .onSuccess(unit -> assertThat(unit).isNull())
                    .onFailure(cause -> assertThat(cause).isInstanceOf(EnvironmentError.InstanceNotFound.class));
        }
    }

    @Nested
    class ListInstancesTests {

        @Test
        void listInstances_success_returnsMappedList() {
            testClient.listServersResponse = Promise.success(List.of(
                runningServer(1, "server-1"),
                initializingServer(2, "server-2")));

            provider.listInstances()
                    .await()
                    .onFailure(cause -> assertThat(cause).isNull())
                    .onSuccess(HetznerComputeProviderTest::assertTwoInstanceList);
        }

        @Test
        void listInstances_empty_returnsEmptyList() {
            testClient.listServersResponse = Promise.success(List.of());

            provider.listInstances()
                    .await()
                    .onFailure(cause -> assertThat(cause).isNull())
                    .onSuccess(instances -> assertThat(instances).isEmpty());
        }

        @Test
        void listInstances_failure_mapsToEnvironmentError() {
            testClient.listServersResponse = new HetznerError.ApiError(500, "server_error", "Fail").promise();

            provider.listInstances()
                    .await()
                    .onSuccess(list -> assertThat(list).isNull())
                    .onFailure(HetznerComputeProviderTest::assertListInstancesFailedError);
        }

        @Test
        void listInstances_withTagFilter_usesLabelSelector() {
            testClient.listServersResponse = Promise.success(List.of(
                serverWithLabels(1, "server-1", Map.of("env", "prod"))));

            provider.listInstances(Map.of("env", "prod"))
                    .await()
                    .onFailure(cause -> assertThat(cause).isNull())
                    .onSuccess(instances -> assertThat(instances).hasSize(1));

            assertThat(testClient.lastLabelSelector).isEqualTo("env=prod");
        }
    }

    /// Selector injection and the empty selector (v-2496 G1): nothing odd reaches Hetzner's query.
    @Nested
    class LabelSelectorTests {

        @Test
        void listInstances_emptyFilter_isTheUnfilteredList_andSendsNoLabelSelector() {
            testClient.listServersResponse = Promise.success(List.of(serverWithLabels(1, "server-1", Map.of("env", "prod"))));
            testClient.lastLabelSelector = "untouched";

            provider.listInstances(Map.of())
                    .await()
                    .onFailure(cause -> assertThat(cause).isNull())
                    .onSuccess(instances -> assertThat(instances).hasSize(1));

            assertThat(testClient.lastLabelSelector).as("the selector-less call was used").isEqualTo("untouched");
        }

        @Test
        void listInstances_refusesAnEntryThatRewritesTheQuery_beforeAnyRequest() {
            testClient.listServersResponse = Promise.success(List.of(serverWithLabels(1, "server-1", Map.of())));

            for (var hostile : List.of(Map.entry("aether-node-id", "x,aether-cluster!=zzz"),
                                       Map.entry("aether-node-id", "x,!aether-apply"),
                                       Map.entry("aether-node-id", "x in (a,b)"),
                                       Map.entry("aether-node-id", ""),
                                       Map.entry("aether-node-id", "has space"),
                                       Map.entry("aether-node-id", "a".repeat(64)),
                                       Map.entry("key,injected", "v"),
                                       Map.entry("key=1", "v"),
                                       Map.entry("", "v"))) {
                testClient.lastLabelSelector = null;

                provider.listInstances(Map.of(hostile.getKey(), hostile.getValue()))
                        .await()
                        .onSuccess(list -> org.junit.jupiter.api.Assertions.fail("must refuse " + hostile))
                        .onFailure(HetznerComputeProviderTest::assertListInstancesFailedError);

                assertThat(testClient.lastLabelSelector).as("no request for " + hostile).isNull();
            }
        }

        @Test
        void listInstances_validEntries_areJoinedAsBefore() {
            testClient.listServersResponse = Promise.success(List.of());

            provider.listInstances(Map.of("aether-cluster", "prod-cluster", "aether-apply", "0123456789abcdefghijklmnop")).await();

            assertThat(testClient.lastLabelSelector).contains("aether-cluster=prod-cluster").contains("aether-apply=0123456789abcdefghijklmnop").contains(",");
        }
    }

    @Nested
    class ApplyTagsTests {

        @Test
        void applyTags_success_updatesLabels() {
            testClient.updateLabelsResponse = Promise.success(Unit.unit());
            var tags = Map.of("env", "prod", "team", "aether");

            provider.applyTags(new InstanceId("42"), tags)
                    .await()
                    .onFailure(cause -> assertThat(cause).isNull())
                    .onSuccess(unit -> assertThat(unit).isNotNull());

            assertThat(testClient.lastUpdateLabelsServerId).isEqualTo(42L);
            assertThat(testClient.lastUpdateLabels).isEqualTo(tags);
        }

        @Test
        void applyTags_mergesWithExistingLabels_preservingClusterRoleSource() {
            // #442 v2b — the node self-stamps ONLY aether-node-id at join
            // (AetherNode.tagMatchingInstance). Hetzner replaces the whole label map, so applyTags
            // MUST merge (read-modify-write) or it wipes the create-stamped cluster/role/source down
            // to just node-id — the exact field symptom. Config-independent: the base set is read
            // from the VM's existing labels, so this also proves the replacement-of-replacement chain.
            testClient.getServerResponse = Promise.success(serverWithLabels(42, "n",
                Map.of("aether-cluster", "cloud-test-b",
                       "aether-role", "core",
                       "aether-source", "hetzner-eu",
                       "aether-node-id", "old-id")));
            testClient.updateLabelsResponse = Promise.success(Unit.unit());

            provider.applyTags(new InstanceId("42"), Map.of("aether-node-id", "new-id"))
                    .await()
                    .onFailure(cause -> assertThat(cause).isNull());

            assertThat(testClient.lastUpdateLabels)
                    .as("applyTags MERGES: all four labels survive; node-id is updated, not sole")
                    .containsEntry("aether-cluster", "cloud-test-b")
                    .containsEntry("aether-role", "core")
                    .containsEntry("aether-source", "hetzner-eu")
                    .containsEntry("aether-node-id", "new-id");
        }
    }

    @Nested
    class InstanceStatusTests {

        @Test
        void instanceStatus_success_returnsInstanceInfo() {
            testClient.getServerResponse = Promise.success(runningServer(42, "my-server"));

            provider.instanceStatus(new InstanceId("42"))
                    .await()
                    .onFailure(cause -> assertThat(cause).isNull())
                    .onSuccess(HetznerComputeProviderTest::assertRunningInstance42);

            assertThat(testClient.lastGetServerId).isEqualTo(42L);
        }

        /// #3413 P8b hop 1: a 404 on the status lookup is an ANSWER (the server is gone), not a failure.
        /// Keyed on the status, so the code string is irrelevant: both arms below are 404.
        @Test
        void instanceStatus_notFound404_mapsToInstanceNotFound() {
            testClient.getServerResponse = new HetznerError.ApiError(404, "not_found", "Not found").promise();

            provider.instanceStatus(new InstanceId("999"))
                    .await()
                    .onSuccess(info -> assertThat(info).isNull())
                    .onFailure(cause -> assertInstanceNotFound(cause, "999"));
        }

        @Test
        void instanceStatus_notFound404WithAnyCode_mapsToInstanceNotFound() {
            testClient.getServerResponse = new HetznerError.ApiError(404, "anything", "Not found").promise();

            provider.instanceStatus(new InstanceId("999"))
                    .await()
                    .onSuccess(info -> assertThat(info).isNull())
                    .onFailure(cause -> assertInstanceNotFound(cause, "999"));
        }

        @Test
        void instanceStatus_serverError500_staysProvisionFailed() {
            testClient.getServerResponse = new HetznerError.ApiError(500, "server_error", "boom").promise();

            provider.instanceStatus(new InstanceId("999"))
                    .await()
                    .onSuccess(info -> assertThat(info).isNull())
                    .onFailure(HetznerComputeProviderTest::assertProvisionFailedError);
        }

        @Test
        void instanceStatus_forbidden403_staysProvisionFailed() {
            testClient.getServerResponse = new HetznerError.ApiError(403, "forbidden", "no access").promise();

            provider.instanceStatus(new InstanceId("999"))
                    .await()
                    .onSuccess(info -> assertThat(info).isNull())
                    .onFailure(HetznerComputeProviderTest::assertProvisionFailedError);
        }
    }

    @Nested
    class StatusMappingTests {

        @Test
        void mapStatus_initializing_returnsProvisioning() {
            assertThat(HetznerComputeProvider.mapStatus("initializing")).isEqualTo(InstanceStatus.PROVISIONING);
        }

        @Test
        void mapStatus_starting_returnsProvisioning() {
            assertThat(HetznerComputeProvider.mapStatus("starting")).isEqualTo(InstanceStatus.PROVISIONING);
        }

        @Test
        void mapStatus_running_returnsRunning() {
            assertThat(HetznerComputeProvider.mapStatus("running")).isEqualTo(InstanceStatus.RUNNING);
        }

        @Test
        void mapStatus_stopping_returnsStopping() {
            assertThat(HetznerComputeProvider.mapStatus("stopping")).isEqualTo(InstanceStatus.STOPPING);
        }

        @Test
        void mapStatus_off_returnsStopping() {
            assertThat(HetznerComputeProvider.mapStatus("off")).isEqualTo(InstanceStatus.STOPPING);
        }

        @Test
        void mapStatus_deleting_returnsStopping() {
            assertThat(HetznerComputeProvider.mapStatus("deleting")).isEqualTo(InstanceStatus.STOPPING);
        }

        /// #1049 — exhaustive over Hetzner Cloud's documented `server.status` enum (API reference, Servers:
        /// running, initializing, starting, stopping, off, deleting, migrating, rebuilding, unknown), plus one
        /// undocumented value. `unknown` and anything unrecognised must never read as stopping or terminated.
        @Test
        void mapStatus_everyDocumentedStatus_andAnUnrecognisedOne_mapExhaustively() {
            var expected = Map.ofEntries(Map.entry("running", InstanceStatus.RUNNING),
                                         Map.entry("initializing", InstanceStatus.PROVISIONING),
                                         Map.entry("starting", InstanceStatus.PROVISIONING),
                                         Map.entry("stopping", InstanceStatus.STOPPING),
                                         Map.entry("off", InstanceStatus.STOPPING),
                                         Map.entry("deleting", InstanceStatus.STOPPING),
                                         Map.entry("migrating", InstanceStatus.PROVISIONING),
                                         Map.entry("rebuilding", InstanceStatus.PROVISIONING),
                                         Map.entry("unknown", InstanceStatus.UNKNOWN),
                                         Map.entry("a-status-hetzner-adds-later", InstanceStatus.UNKNOWN));

            assertThat(expected).hasSize(10);
            expected.forEach((status, mapped) -> assertThat(HetznerComputeProvider.mapStatus(status)).as(status).isEqualTo(mapped));
        }
    }

    @Nested
    class AddressCollectionTests {

        @Test
        void collectAddresses_withPublicAndPrivate_returnsBoth() {
            var server = serverWithAddresses("1.2.3.4", List.of("10.0.0.1", "10.0.0.2"));
            var addresses = HetznerComputeProvider.collectAddresses(server);

            assertThat(addresses).containsExactly("1.2.3.4", "10.0.0.1", "10.0.0.2");
        }

        @Test
        void collectAddresses_publicOnly_returnsPublic() {
            var server = serverWithAddresses("1.2.3.4", List.of());
            var addresses = HetznerComputeProvider.collectAddresses(server);

            assertThat(addresses).containsExactly("1.2.3.4");
        }

        @Test
        void collectAddresses_noAddresses_returnsEmpty() {
            var server = new Server(1, "test", "running", serverType(), image(), null, null, Map.of(), null);
            var addresses = HetznerComputeProvider.collectAddresses(server);

            assertThat(addresses).isEmpty();
        }
    }

    @Nested
    class LabelMappingTests {

        @Test
        void toInstanceInfo_mapsLabels() {
            var labels = Map.of("env", "prod", "aether-cluster", "test");
            var server = serverWithLabels(1, "test", labels);
            var info = HetznerComputeProvider.toInstanceInfo(server);

            assertThat(info.tags()).isEqualTo(labels);
        }

        @Test
        void toInstanceInfo_nullLabels_returnsEmptyMap() {
            var server = new Server(1, "test", "running", serverType(), image(),
                                    publicNet("1.2.3.4"), List.of(), null, null);
            var info = HetznerComputeProvider.toInstanceInfo(server);

            assertThat(info.tags()).isEmpty();
        }

        @Test
        void toLabelSelector_formatsCorrectly() {
            var tags = Map.of("key1", "val1");
            var selector = HetznerComputeProvider.toLabelSelector(tags);

            assertThat(selector).isEqualTo("key1=val1");
        }

        @Test
        void toLabelSelector_emptyMap_returnsEmptyString() {
            assertThat(HetznerComputeProvider.toLabelSelector(Map.of())).isEmpty();
        }
    }

    @Nested
    class EnvironmentIntegrationTests {

        @Test
        void compute_returnsProvider() {
            var integration = HetznerEnvironmentIntegration.hetznerEnvironmentIntegration(testClient, CONFIG).unwrap();

            assertThat(integration.compute().isPresent()).isTrue();
        }

        @Test
        void secrets_returnsEnvProvider() {
            var integration = HetznerEnvironmentIntegration.hetznerEnvironmentIntegration(testClient, CONFIG).unwrap();

            assertThat(integration.secrets().isPresent()).isTrue();
        }

        @Test
        void discovery_presentWhenClusterNameSet() {
            var configWithDiscovery = CONFIG.withDiscovery(clusterName("my-cluster").unwrap());
            var integration = HetznerEnvironmentIntegration.hetznerEnvironmentIntegration(testClient, configWithDiscovery).unwrap();

            assertThat(integration.discovery().isPresent()).isTrue();
        }

        @Test
        void discovery_emptyWhenNoClusterName() {
            var integration = HetznerEnvironmentIntegration.hetznerEnvironmentIntegration(testClient, CONFIG).unwrap();

            assertThat(integration.discovery().isPresent()).isFalse();
        }
    }

    // --- Assertion helpers ---

    private static void assertProvisionedInstanceInfo(org.pragmatica.aether.environment.InstanceInfo info) {
        assertThat(info.id().value()).isEqualTo("42");
        assertThat(info.status()).isEqualTo(InstanceStatus.RUNNING);
        assertThat(info.addresses()).contains("1.2.3.4");
        assertThat(info.type()).isEqualTo(InstanceType.ON_DEMAND);
    }

    private static void assertRunningInstance42(org.pragmatica.aether.environment.InstanceInfo info) {
        assertThat(info.id().value()).isEqualTo("42");
        assertThat(info.status()).isEqualTo(InstanceStatus.RUNNING);
    }

    private static void assertInstanceNotFound(Cause cause, String expectedId) {
        assertThat(cause).isInstanceOf(EnvironmentError.InstanceNotFound.class);
        assertThat(((EnvironmentError.InstanceNotFound) cause).instanceId().value()).isEqualTo(expectedId);
    }

    private static void assertProvisionFailedError(Cause cause) {
        assertThat(cause).isInstanceOf(EnvironmentError.ProvisionFailed.class);
    }

    private static void assertProvisionFailedNamesSentinelTypeInHel1(Cause cause) {
        assertThat(cause).isInstanceOf(EnvironmentError.ProvisionFailed.class);
        assertThat(cause.message()).contains("unsupported location for server type")
                                   .contains("zz-sentinel-server-type-99")
                                   .contains("hel1");
    }

    private static void assertCapacityUnavailableInNbg1(Cause cause) {
        assertThat(cause).isInstanceOf(EnvironmentError.CapacityUnavailable.class);
        assertThat(((EnvironmentError.CapacityUnavailable) cause).zone()).isEqualTo("nbg1");
    }

    private static void assertTerminateFailedError(Cause cause) {
        assertThat(cause).isInstanceOf(EnvironmentError.TerminateFailed.class);
    }

    private static void assertListInstancesFailedError(Cause cause) {
        assertThat(cause).isInstanceOf(EnvironmentError.ListInstancesFailed.class);
    }

    private static void assertTwoInstanceList(java.util.List<org.pragmatica.aether.environment.InstanceInfo> instances) {
        assertThat(instances).hasSize(2);
        assertThat(instances.get(0).id().value()).isEqualTo("1");
        assertThat(instances.get(0).status()).isEqualTo(InstanceStatus.RUNNING);
        assertThat(instances.get(1).id().value()).isEqualTo("2");
        assertThat(instances.get(1).status()).isEqualTo(InstanceStatus.PROVISIONING);
    }

    // --- Server factory helpers ---

    private static Server runningServer(long id, String name) {
        return new Server(id, name, "running", serverType(), image(),
                          publicNet("1.2.3.4"), List.of(), Map.of(), null);
    }

    private static Server initializingServer(long id, String name) {
        return new Server(id, name, "initializing", serverType(), image(),
                          publicNet("5.6.7.8"), List.of(), Map.of(), null);
    }

    private static Server serverWithAddresses(String publicIp, List<String> privateIps) {
        var privateNets = privateIps.stream()
                                    .map(ip -> new Server.PrivateNet(1L, ip))
                                    .toList();
        return new Server(1, "test", "running", serverType(), image(),
                          publicNet(publicIp), privateNets, Map.of(), null);
    }

    private static Server serverWithLabels(long id, String name, Map<String, String> labels) {
        return new Server(id, name, "running", serverType(), image(),
                          publicNet("1.2.3.4"), List.of(), labels, null);
    }

    private static Server.ServerType serverType() {
        return new Server.ServerType(1, "cx22", "CX22", 2, 4.0, 40);
    }

    private static Server.Image image() {
        return new Server.Image(1, "ubuntu-24.04", "Ubuntu 24.04", "ubuntu");
    }

    private static Server.PublicNet publicNet(String ipv4) {
        return new Server.PublicNet(new Server.Ipv4(ipv4), new Server.Ipv6("2001:db8::1"));
    }

    /// Test stub for HetznerClient that returns canned responses and captures arguments.
    static final class TestHetznerClient implements HetznerClient {
        Promise<Server> createServerResponse = Promise.success(runningServer(1, "default"));
        Promise<Unit> deleteServerResponse = Promise.success(Unit.unit());
        Promise<Server> getServerResponse = Promise.success(runningServer(1, "default"));
        Promise<List<Server>> listServersResponse = Promise.success(List.of());
        Promise<Unit> rebootServerResponse = Promise.success(Unit.unit());
        Promise<Unit> updateLabelsResponse = Promise.success(Unit.unit());
        Promise<List<SshKey>> listSshKeysResponse = Promise.success(List.of());
        Promise<List<Firewall>> listFirewallsResponse = Promise.success(List.of());
        Promise<List<Firewall>> listAllFirewallsResponse = Promise.success(List.of());
        Promise<Firewall> createFirewallResponse = Promise.success(new Firewall(77,
                                                                                "fw",
                                                                                List.of(),
                                                                                Map.of()));

        String lastFirewallSelector;
        /// Selector-keyed overrides so a test can make the source-scoped lookup and the
        /// cluster-scoped fallback answer DIFFERENTLY — the two-call disambiguation in
        /// `resolveFirewallIds` is exactly the behaviour a single canned response cannot express.
        final Map<String, Promise<List<Firewall>>> firewallsBySelector = new HashMap<>();
        final List<String> firewallSelectors = new ArrayList<>();
        Firewall.CreateFirewallRequest lastCreateFirewallRequest;
        long lastSetRulesFirewallId;
        List<Firewall.Rule> lastSetRules;
        long lastDeletedFirewallId;
        int createFirewallCalls;
        int setFirewallRulesCalls;
        int deleteFirewallCalls;

        long lastDeletedServerId;
        long lastGetServerId;
        long lastRebootServerId;
        long lastUpdateLabelsServerId;
        Map<String, String> lastUpdateLabels;
        String lastLabelSelector;
        CreateServerRequest lastCreateServerRequest;
        int createServerCalls;
        boolean listSshKeysCalled;

        @Override
        public Promise<Server> createServer(CreateServerRequest request) {
            lastCreateServerRequest = request;
            createServerCalls++;
            return createServerResponse;
        }

        @Override
        public Promise<Unit> deleteServer(long serverId) {
            lastDeletedServerId = serverId;
            return deleteServerResponse;
        }

        @Override
        public Promise<Server> getServer(long serverId) {
            lastGetServerId = serverId;
            return getServerResponse;
        }

        @Override
        public Promise<List<Server>> listServers() {
            return listServersResponse;
        }

        @Override
        public Promise<List<Server>> listServers(String labelSelector) {
            lastLabelSelector = labelSelector;
            return listServersResponse;
        }

        @Override
        public Promise<Unit> updateServerLabels(long serverId, Map<String, String> labels) {
            lastUpdateLabelsServerId = serverId;
            lastUpdateLabels = labels;
            return updateLabelsResponse;
        }

        @Override
        public Promise<Unit> rebootServer(long serverId) {
            lastRebootServerId = serverId;
            return rebootServerResponse;
        }

        @Override
        public Promise<SshKey> createSshKey(SshKey.CreateSshKeyRequest request) {
            return Promise.success(new SshKey(1, "test-key", "aa:bb:cc", "ssh-ed25519 AAAA"));
        }

        @Override
        public Promise<Unit> deleteSshKey(long sshKeyId) {
            return Promise.success(Unit.unit());
        }

        @Override
        public Promise<List<SshKey>> listSshKeys() {
            listSshKeysCalled = true;
            return listSshKeysResponse;
        }

        @Override
        public Promise<List<Network>> listNetworks() {
            return Promise.success(List.of());
        }

        @Override
        public Promise<Network> getNetwork(long networkId) {
            return Promise.success(new Network(networkId, "test-net", "10.0.0.0/8", List.of()));
        }

        @Override
        public Promise<List<Firewall>> listFirewalls() {
            return listAllFirewallsResponse;
        }

        @Override
        public Promise<List<Firewall>> listFirewalls(String labelSelector) {
            lastFirewallSelector = labelSelector;
            firewallSelectors.add(labelSelector);

            return firewallsBySelector.getOrDefault(labelSelector, listFirewallsResponse);
        }

        @Override
        public Promise<Firewall> createFirewall(Firewall.CreateFirewallRequest request) {
            lastCreateFirewallRequest = request;
            createFirewallCalls++;
            return createFirewallResponse;
        }

        @Override
        public Promise<Unit> setFirewallRules(long firewallId, List<Firewall.Rule> rules) {
            lastSetRulesFirewallId = firewallId;
            lastSetRules = rules;
            setFirewallRulesCalls++;
            return Promise.success(Unit.unit());
        }

        @Override
        public Promise<Unit> deleteFirewall(long firewallId) {
            lastDeletedFirewallId = firewallId;
            deleteFirewallCalls++;
            return Promise.success(Unit.unit());
        }

        @Override
        public Promise<Unit> removeFirewallFromResources(long firewallId, long serverId) {
            return Promise.success(Unit.unit());
        }

        @Override
        public Promise<Unit> applyFirewall(long firewallId, long serverId) {
            return Promise.success(Unit.unit());
        }

        @Override
        public Promise<LoadBalancer> createLoadBalancer(LoadBalancer.CreateLoadBalancerRequest request) {
            return Promise.success(new LoadBalancer(1, "test-lb",
                                                    new LoadBalancer.LbType(1, "lb11", "LB11"),
                                                    new LoadBalancer.Algorithm("round_robin"),
                                                    List.of()));
        }

        @Override
        public Promise<Unit> deleteLoadBalancer(long loadBalancerId) {
            return Promise.success(Unit.unit());
        }

        @Override
        public Promise<List<LoadBalancer>> listLoadBalancers() {
            return Promise.success(List.of());
        }

        @Override
        public Promise<Unit> addTarget(long loadBalancerId, long serverId) {
            return Promise.success(Unit.unit());
        }

        @Override
        public Promise<Unit> removeTarget(long loadBalancerId, long serverId) {
            return Promise.success(Unit.unit());
        }

        @Override
        public Promise<Unit> addIpTarget(long loadBalancerId, String ip) {
            return Promise.success(Unit.unit());
        }

        @Override
        public Promise<Unit> removeIpTarget(long loadBalancerId, String ip) {
            return Promise.success(Unit.unit());
        }

        @Override
        public Promise<LoadBalancer> getLoadBalancer(long loadBalancerId) {
            return Promise.success(new LoadBalancer(loadBalancerId, "test-lb",
                                                    new LoadBalancer.LbType(1, "lb11", "LB11"),
                                                    new LoadBalancer.Algorithm("round_robin"),
                                                    List.of()));
        }

        @Override
        public Promise<List<FloatingIp>> listFloatingIps() {
            return Promise.success(List.of());
        }

        @Override
        public Promise<FloatingIp> getFloatingIp(long floatingIpId) {
            return Promise.success(new FloatingIp(floatingIpId, "1.2.3.4", "ipv4", null, new FloatingIp.Location("fsn1", "Falkenstein", "DE"), Map.of()));
        }

        @Override
        public Promise<Unit> assignFloatingIp(long floatingIpId, long serverId) {
            return Promise.success(Unit.unit());
        }
    }

    /// REQ-5.1.8.4. The risk here is not "does a rule appear" but "can this ever touch a firewall
    /// Aether did not create, drop a rule it did not own, or leave an unreclaimable resource behind"
    /// — the 2026-08-03 test-pg incident (#572) is what the last one costs.
    /// RFC-0017 C2 / #579. A server labelled `aether-cluster=unknown` is invisible to every scoped
    /// cleanup path, so it leaks as a billable orphan. Refusing to create it is the only cheap moment.
    @Nested
    class ClusterLabelPreconditionTests {

        @Test
        void createFrom_whenNoClusterNameResolves_refusesToCreateServer() {
            var context = ProvisionContext.provisionContext(maybeClusterName(""), "core", SourceName.DEFAULT, ProvisionContext.PROVISIONED_BY_BOOTSTRAP);
            var spec = ProvisionSpec.provisionSpec(InstanceType.ON_DEMAND, "cx22", "core", context).unwrap();

            provider.provision(spec)
                    .await()
                    .onSuccess(info -> assertThat(info).isNull())
                    .onFailure(cause -> assertThat(cause.message()).contains("no aether-cluster label")
                                                                  .contains("Refusing to provision"));

            assertThat(testClient.lastCreateServerRequest)
                    .as("no server may be created when its cluster cannot be identified")
                    .isNull();
        }

        @Test
        void createFrom_whenClusterNamePresent_stampsItAndCreates() {
            var context = ProvisionContext.provisionContext(maybeClusterName("prod-eu"), "core", SourceName.DEFAULT, ProvisionContext.PROVISIONED_BY_BOOTSTRAP);
            var spec = ProvisionSpec.provisionSpec(InstanceType.ON_DEMAND, "cx22", "core", context).unwrap();

            provider.provision(spec)
                    .await()
                    .onFailure(cause -> assertThat(cause).isNull());

            assertThat(testClient.lastCreateServerRequest.labels()).containsEntry("aether-cluster", "prod-eu");
        }
    }

    /// #444 residual — a CTM auto-heal replacement is built from a `SourceProfile`, which persists
    /// firewall RULES but never the created firewall's ID, so `config.firewallIds()` is empty on
    /// that path and every replacement used to be created with NO firewall association. A Hetzner
    /// server without one accepts ALL inbound traffic.
    ///
    /// The resolution is by label, and the interesting half is what happens when it finds nothing:
    /// "this source manages no ingress" (create — its bootstrap peers are equally open) and "a
    /// firewall exists but this source name did not select it" (refuse — its peers ARE firewalled)
    /// are indistinguishable from the source-scoped lookup alone, and are separated by a
    /// cluster-scoped second look.
    /// `disposeIngress` is the teardown counterpart of `openIngress`: `cluster destroy` hands back the
    /// id recorded in `bootstrap-state.json` and expects the resource gone. The id is provider-opaque by
    /// design (AWS uses `sg-…`, Azure an ARM path), and Hetzner's API takes a number — so the conversion
    /// happens HERE, at the provider edge, and refuses rather than guessing.
    @Nested
    class DisposeIngressTests {

        @Test
        void disposeIngress_numericId_deletesThatFirewall() {
            provider.disposeIngress(FirewallId.firewallId("77").unwrap())
                    .await()
                    .onFailure(cause -> assertThat(cause).isNull());

            assertThat(testClient.lastDeletedFirewallId).isEqualTo(77L);
        }

        @Test
        void disposeIngress_nonNumericId_refusesAndDeletesNothing() {
            // An `sg-…` id under the hetzner provider means the ledger was written by something that is
            // not this provider. Substituting a guessed number would delete whatever resource happens to
            // hold it — on a shared account, somebody else's firewall.
            provider.disposeIngress(FirewallId.firewallId("sg-0abc123def").unwrap())
                    .await()
                    .onSuccess(unit -> assertThat(unit).isNull())
                    .onFailure(cause -> assertThat(cause.message()).contains("not numeric")
                                                                   .contains("sg-0abc123def")
                                                                   .contains("Refusing to guess"));

            assertThat(testClient.deleteFirewallCalls)
                .as("no delete may be attempted for an id this provider cannot interpret")
                .isZero();
        }
    }

    @Nested
    class FirewallAssociationTests {
        private static final ClusterName CLUSTER = clusterName("prod-eu").unwrap();
        private static final SourceName SOURCE = sourceNameOrDefault("hetzner-eu");
        private static final String SOURCE_SELECTOR = "aether-cluster=prod-eu,aether-source=hetzner-eu";
        private static final String CLUSTER_SELECTOR = "aether-cluster=prod-eu";

        /// Empty `firewallIds` is the CTM auto-heal shape — the bootstrap path is the one that
        /// carries them.
        private HetznerComputeProvider replacementProvider() {
            var config = HetznerEnvironmentConfig.hetznerEnvironmentConfig(hetznerConfig("test-token"),
                                                                            "cx22",
                                                                            "ubuntu-24.04",
                                                                            "fsn1",
                                                                            List.of(1L),
                                                                            List.of(10L),
                                                                            List.of(),
                                                                            "").unwrap();

            return HetznerComputeProvider.hetznerComputeProvider(testClient, config).unwrap();
        }

        private ProvisionRequest replacementRequest(SourceName sourceName) {
            return replacementRequestFor(CLUSTER, sourceName, "node-01");
        }

        private static ProvisionRequest replacementRequestFor(ClusterName cluster, SourceName sourceName, String nodeId) {
            return new ProvisionRequest(InstanceType.ON_DEMAND,
                                        "cx22",
                                        "ubuntu-24.04",
                                        "fsn1",
                                        Option.empty(),
                                        MarketOptions.ON_DEMAND,
                                        ProvisionContext.forReplacement(Option.some(cluster),
                                                                        "core",
                                                                        sourceName,
                                                                        nodeId,
                                                                        "node-00:10.0.0.1:8090",
                                                                        3));
        }

        private static Firewall firewall(long id) {
            return new Firewall(id, "aether-prod-eu-hetzner-eu", List.of(), Map.of());
        }

        /// An Aether ingress firewall as `createIngressFirewall` labels it: cluster AND source.
        private static Firewall ingressFirewall(long id, String source) {
            return new Firewall(id,
                                "aether-prod-eu-" + source,
                                List.of(),
                                Map.of("aether-cluster", "prod-eu", "aether-source", source));
        }

        /// A firewall carrying only the cluster label — not an ingress firewall (a harness partition
        /// firewall, #1500, or one an operator labelled by hand).
        private static Firewall clusterLabelledFirewall(long id) {
            return new Firewall(id, "partition-prod-eu", List.of(), Map.of("aether-cluster", "prod-eu"));
        }

        /// An Aether-created firewall (name from `FirewallName.forSource`) whose `aether-source` label was removed.
        private static Firewall strippedAetherFirewall(long id) {
            return new Firewall(id, "aether-prod-eu-hetzner-eu", List.of(), Map.of("aether-cluster", "prod-eu"));
        }

        /// An ingress firewall recognised by its `aether-source` label alone: the name was edited away from the
        /// `aether-<cluster>-` prefix.
        private static Firewall renamedLabelledFirewall(long id) {
            return new Firewall(id,
                                "renamed-by-operator",
                                List.of(),
                                Map.of("aether-cluster", "prod-eu", "aether-source", "hetzner-eu"));
        }

        private static Firewall namedClusterLabelledFirewall(long id, String name) {
            return new Firewall(id, name, List.of(), Map.of("aether-cluster", "prod-eu"));
        }

        @Test
        void createFrom_whenConfigCarriesFirewallIds_usesThemWithoutLookup() {
            // The bootstrap path is unchanged: ProviderResolver already threaded the just-created
            // ids in, and they must win outright — no lookup, no chance of resolving differently.
            provider.createFrom(replacementRequest(SOURCE)).await().onFailure(cause -> assertThat(cause).isNull());

            assertThat(testClient.lastCreateServerRequest.firewalls()).extracting(CreateServerRequest.FirewallRef::firewall)
                                                                     .containsExactly(5L);
            assertThat(testClient.firewallSelectors).as("configured ids must short-circuit the lookup entirely")
                                                   .isEmpty();
        }

        @Test
        void createFrom_whenSourceFirewallResolves_attachesItToCreate() {
            // The defect itself: this is the association that was silently absent on every
            // CTM-provisioned replacement.
            testClient.firewallsBySelector.put(SOURCE_SELECTOR, Promise.success(List.of(firewall(91))));

            replacementProvider().createFrom(replacementRequest(SOURCE))
                                 .await()
                                 .onFailure(cause -> assertThat(cause).isNull());

            assertThat(testClient.lastCreateServerRequest.firewalls()).extracting(CreateServerRequest.FirewallRef::firewall)
                                                                     .containsExactly(91L);
        }

        @Test
        void createFrom_whenClusterManagesNoIngress_createsUnfirewalled() {
            // PF-23 explicitly endorses "manage ingress via your own security groups", so a source
            // with no `allow_ingress` has no firewall by design. Its bootstrap nodes are equally
            // unfirewalled — refusing here would kill auto-heal for a supported configuration and
            // buy no security at all.
            testClient.firewallsBySelector.put(SOURCE_SELECTOR, Promise.success(List.of()));
            testClient.firewallsBySelector.put(CLUSTER_SELECTOR, Promise.success(List.of()));

            replacementProvider().createFrom(replacementRequest(SOURCE))
                                 .await()
                                 .onFailure(cause -> assertThat(cause).isNull());

            assertThat(testClient.lastCreateServerRequest).isNotNull();
            assertThat(testClient.lastCreateServerRequest.firewalls()).isEmpty();
            assertThat(testClient.firewallSelectors).as("the cluster-scoped second look is what proves ingress is unmanaged")
                                                   .containsExactly(SOURCE_SELECTOR, CLUSTER_SELECTOR);
        }

        @Test
        void createFrom_whenClusterHasFirewallsButNoneForSource_refusesToCreate() {
            // The source name -> "default" degradation: a firewall for this cluster
            // exists, this provision just failed to select it. Its peers ARE firewalled, so
            // creating the server would produce exactly the publicly-reachable node #444 is about.
            testClient.firewallsBySelector.put("aether-cluster=prod-eu,aether-source=default",
                                               Promise.success(List.of()));
            testClient.firewallsBySelector.put(CLUSTER_SELECTOR, Promise.success(List.of(ingressFirewall(91, "hetzner-eu"))));

            replacementProvider().createFrom(replacementRequest(ProvisionContext.DEFAULT_SOURCE_NAME))
                                 .await()
                                 .onSuccess(info -> assertThat(info).isNull())
                                 .onFailure(cause -> assertThat(cause.message()).contains("Refusing to provision")
                                                                                .contains("accept ALL inbound"));

            assertThat(testClient.lastCreateServerRequest).as("no server may be created less firewalled than its peers")
                                                          .isNull();
        }

        /// #1503: a firewall that carries the cluster label but no source label is not an ingress firewall,
        /// so it is no evidence that the source selector missed one. Counting it made every replacement fail
        /// closed and disabled auto-heal for the whole cluster (the harness's partition firewalls, #1500).
        @Test
        void createFrom_whenClusterHasOnlyNonIngressFirewalls_createsUnfirewalled() {
            testClient.firewallsBySelector.put(SOURCE_SELECTOR, Promise.success(List.of()));
            testClient.firewallsBySelector.put(CLUSTER_SELECTOR, Promise.success(List.of(clusterLabelledFirewall(92))));

            replacementProvider().createFrom(replacementRequest(SOURCE))
                                 .await()
                                 .onFailure(cause -> assertThat(cause).as("#1503: a non-ingress firewall must not block auto-heal")
                                                                      .isNull());

            assertThat(testClient.lastCreateServerRequest).isNotNull();
            assertThat(testClient.lastCreateServerRequest.firewalls()).isEmpty();
        }

        /// #1503 control: a genuine selector miss still fails closed when non-ingress firewalls sit beside it.
        @Test
        void createFrom_whenIngressFirewallOfAnotherSourceExistsBesideNonIngress_refusesToCreate() {
            testClient.firewallsBySelector.put("aether-cluster=prod-eu,aether-source=default",
                                               Promise.success(List.of()));
            testClient.firewallsBySelector.put(CLUSTER_SELECTOR,
                                               Promise.success(List.of(clusterLabelledFirewall(92),
                                                                       ingressFirewall(91, "hetzner-eu"))));

            replacementProvider().createFrom(replacementRequest(ProvisionContext.DEFAULT_SOURCE_NAME))
                                 .await()
                                 .onSuccess(info -> assertThat(info).isNull())
                                 .onFailure(cause -> assertThat(cause.message()).contains("has 1 Aether-managed firewall(s)"));

            assertThat(testClient.lastCreateServerRequest).isNull();
        }

        /// #1714: an Aether-created firewall (named by [FirewallName#forSource]) that lost its `aether-source`
        /// label to external tampering is still Aether-managed, so the selector miss must fail closed rather
        /// than create a server with no firewall while its peers are firewalled.
        @Test
        void createFrom_whenAetherFirewallLostSourceLabel_refusesToCreate() {
            testClient.firewallsBySelector.put(SOURCE_SELECTOR, Promise.success(List.of()));
            testClient.firewallsBySelector.put(CLUSTER_SELECTOR, Promise.success(List.of(strippedAetherFirewall(93))));

            replacementProvider().createFrom(replacementRequest(SOURCE))
                                 .await()
                                 .onSuccess(info -> assertThat(info).isNull())
                                 .onFailure(cause -> assertThat(cause.message()).contains("Refusing to provision")
                                                                                .contains("has 1 Aether-managed firewall(s)"));

            assertThat(testClient.lastCreateServerRequest).as("#1714: no server without a firewall when an Aether firewall exists")
                                                          .isNull();
        }

        /// #1714 (label arm): the `aether-source` label alone is evidence, whatever the name says.
        @Test
        void createFrom_whenAetherFirewallRenamedButSourceLabelled_refusesToCreate() {
            testClient.firewallsBySelector.put(SOURCE_SELECTOR, Promise.success(List.of()));
            testClient.firewallsBySelector.put(CLUSTER_SELECTOR, Promise.success(List.of(renamedLabelledFirewall(94))));

            replacementProvider().createFrom(replacementRequest(SOURCE))
                                 .await()
                                 .onSuccess(info -> assertThat(info).isNull())
                                 .onFailure(cause -> assertThat(cause.message()).contains("has 1 Aether-managed firewall(s)"));

            assertThat(testClient.lastCreateServerRequest).isNull();
        }

        /// #1714: the name arm matches only this cluster's `aether-<cluster>-` prefix; firewalls named for another
        /// cluster (`aether-other-...`) or one sharing the cluster as a bare prefix (`aether-prod-eux`) are no evidence.
        @Test
        void createFrom_whenOnlyOtherClusterNamedFirewallsExist_createsUnfirewalled() {
            testClient.firewallsBySelector.put(SOURCE_SELECTOR, Promise.success(List.of()));
            testClient.firewallsBySelector.put(CLUSTER_SELECTOR,
                                               Promise.success(List.of(namedClusterLabelledFirewall(95, "aether-other-hetzner-eu"),
                                                                       namedClusterLabelledFirewall(96, "aether-prod-eux"))));

            replacementProvider().createFrom(replacementRequest(SOURCE))
                                 .await()
                                 .onFailure(cause -> assertThat(cause).as("other-cluster names must not block auto-heal")
                                                                      .isNull());

            assertThat(testClient.lastCreateServerRequest).isNotNull();
            assertThat(testClient.lastCreateServerRequest.firewalls()).isEmpty();
        }

        /// #1714: a firewall with no name and no source label is not evidence (null name must not match).
        @Test
        void createFrom_whenFirewallHasNoNameAndNoSourceLabel_createsUnfirewalled() {
            testClient.firewallsBySelector.put(SOURCE_SELECTOR, Promise.success(List.of()));
            testClient.firewallsBySelector.put(CLUSTER_SELECTOR,
                                               Promise.success(List.of(namedClusterLabelledFirewall(97, null))));

            replacementProvider().createFrom(replacementRequest(SOURCE))
                                 .await()
                                 .onFailure(cause -> assertThat(cause).as("a nameless non-ingress firewall must not block auto-heal")
                                                                      .isNull());

            assertThat(testClient.lastCreateServerRequest).isNotNull();
        }

        /// #3292 (label-loss arm): an Aether firewall that lost its `aether-cluster` label is invisible to every
        /// label selector, so the provision must find it by NAME in the unselected listing and fail closed.
        @Test
        void createFrom_whenAetherFirewallLostClusterLabel_refusesToCreate() {
            testClient.firewallsBySelector.put(SOURCE_SELECTOR, Promise.success(List.of()));
            testClient.firewallsBySelector.put(CLUSTER_SELECTOR, Promise.success(List.of()));
            testClient.listAllFirewallsResponse = Promise.success(List.of(new Firewall(98,
                                                                                       "aether-prod-eu-hetzner-eu",
                                                                                       List.of(),
                                                                                       Map.of())));

            replacementProvider().createFrom(replacementRequest(SOURCE))
                                 .await()
                                 .onSuccess(info -> assertThat(info).isNull())
                                 .onFailure(cause -> assertThat(cause.message()).contains("Refusing to provision")
                                                                                .contains("carries no cluster label"));

            assertThat(testClient.lastCreateServerRequest).as("#3292: no server without a firewall when an Aether firewall exists")
                                                          .isNull();
        }

        /// #3292 control: unlabelled firewalls that are not named for this cluster, and firewalls of ANOTHER cluster
        /// (label present, name sharing the prefix), are no evidence.
        @Test
        void createFrom_whenUnselectedFirewallsAreNotThisClusters_createsUnfirewalled() {
            testClient.firewallsBySelector.put(SOURCE_SELECTOR, Promise.success(List.of()));
            testClient.firewallsBySelector.put(CLUSTER_SELECTOR, Promise.success(List.of()));
            testClient.listAllFirewallsResponse = Promise.success(List.of(new Firewall(98, "unrelated", List.of(), Map.of()),
                                                                          new Firewall(99,
                                                                                       "aether-prod-eu-west-x",
                                                                                       List.of(),
                                                                                       Map.of("aether-cluster", "prod-eu-west"))));

            replacementProvider().createFrom(replacementRequest(SOURCE))
                                 .await()
                                 .onFailure(cause -> assertThat(cause).as("other clusters' firewalls must not block auto-heal")
                                                                      .isNull());

            assertThat(testClient.lastCreateServerRequest).isNotNull();
            assertThat(testClient.lastCreateServerRequest.firewalls()).isEmpty();
        }

        /// #3292: the unselected listing failing is unknown state, not a safe one.
        @Test
        void createFrom_whenUnselectedFirewallListingFails_refusesToCreate() {
            testClient.firewallsBySelector.put(SOURCE_SELECTOR, Promise.success(List.of()));
            testClient.firewallsBySelector.put(CLUSTER_SELECTOR, Promise.success(List.of()));
            testClient.listAllFirewallsResponse = new HetznerError.ApiError(503, "unavailable", "service unavailable").promise();

            replacementProvider().createFrom(replacementRequest(SOURCE))
                                 .await()
                                 .onSuccess(info -> assertThat(info).isNull())
                                 .onFailure(cause -> assertThat(cause.message()).contains("UNKNOWN firewall state"));

            assertThat(testClient.lastCreateServerRequest).isNull();
        }

        /// #3292 (long-name arm): for a cluster name of 56+ characters `aether-<cluster>-` is longer than the 63
        /// characters a firewall name keeps, so the name of the real firewall cannot contain the full prefix.
        @Test
        void createFrom_whenClusterNameIsLong_andFirewallLostSourceLabel_refusesToCreate() {
            var longCluster = clusterName("c".repeat(56)).unwrap();

            assertThat(refusesWhenSourceLabelLost(longCluster)).as("#3292: long cluster name must not defeat the name arm")
                                                               .isTrue();
        }

        /// #3292: the cluster-label-lost arm and the source-label-lost arm both match by name, so BOTH are swept over
        /// every cluster-name length a replacement can reach the firewall check with, in two shapes. Without a request
        /// operation id the id `<cluster>-<nodeId>` must fit 63 characters, so with the one-character node id used here
        /// that is 1..61 (62 and 63 are refused before any firewall lookup); a request carrying its own id skips that
        /// bound, and 62-63 are pinned on that path by the `operationIdPath` cases below (#3434). `FirewallNameTest`
        /// sweeps all 1..63 on the name match itself. Length 55 is the one where
        /// `aether-<cluster>-` is exactly 63 characters and the cut leaves a trailing hyphen to trim: a hand-built
        /// prefix missed it and a duplicate firewall-less node was provisioned.
        @Test
        void createFrom_acrossEveryClusterNameLength_refusesWhenClusterLabelLost() {
            assertThat(lengthsNotRefused(this::refusesWhenClusterLabelLost)).as("cluster-name lengths provisioned unfirewalled")
                                                                            .isEmpty();
        }

        @Test
        void createFrom_acrossEveryClusterNameLength_refusesWhenSourceLabelLost() {
            assertThat(lengthsNotRefused(this::refusesWhenSourceLabelLost)).as("cluster-name lengths provisioned unfirewalled")
                                                                           .isEmpty();
        }

        /// #3292: the cut at 63 lands on a hyphen here (`aether-` + 55 `c` + `-x`: the 63rd character is the hyphen),
        /// so the derived name is `aether-ccc...c` and ends without it. A prefix keeping the hyphen never matches.
        @Test
        void createFrom_whenTheCutExposesTrailingHyphen_refusesWhenClusterLabelLost() {
            var cluster = clusterName("c".repeat(55) + "-x").unwrap();

            assertThat(FirewallName.forSource(cluster, SOURCE).value()).doesNotEndWith("-");
            assertThat(refusesWhenClusterLabelLost(cluster)).as("trailing-hyphen trim").isTrue();
        }

        /// #3292: clusters sharing a name prefix (`prod` and `prod-eu`) share the name prefix too. An unlabelled
        /// `aether-prod-eu-...` firewall therefore refuses cluster `prod` — an OVER-refusal that names a firewall
        /// to restore or remove, never an adoption: nothing is attached to anything.
        @Test
        void createFrom_whenOtherClustersUnlabelledFirewallSharesThePrefix_refusesRatherThanAdopts() {
            var prod = clusterName("prod").unwrap();
            testClient.firewallsBySelector.put("aether-cluster=prod,aether-source=hetzner-eu", Promise.success(List.of()));
            testClient.firewallsBySelector.put("aether-cluster=prod", Promise.success(List.of()));
            testClient.listAllFirewallsResponse = Promise.success(List.of(new Firewall(97,
                                                                                       "aether-prod-eu-hetzner-eu",
                                                                                       List.of(),
                                                                                       Map.of())));

            replacementProvider().createFrom(replacementRequestFor(prod, SOURCE, "node-01"))
                                 .await()
                                 .onSuccess(info -> assertThat(info).isNull())
                                 .onFailure(cause -> assertThat(cause.message()).contains("carries no cluster label"));

            assertThat(testClient.lastCreateServerRequest).isNull();
        }

        /// 63 minus the `-` and the one-character node id of the sweep.
        private static final int MAX_REACHABLE_CLUSTER_LENGTH = FirewallName.MAX_LENGTH - 2;

        private List<Integer> lengthsNotRefused(Predicate<ClusterName> refuses) {
            return IntStream.rangeClosed(1, MAX_REACHABLE_CLUSTER_LENGTH)
                                             .boxed()
                                             .filter(length -> !refuses.test(plainCluster(length)) || !refuses.test(hyphenatedCluster(length)))
                                             .toList();
        }

        private static ClusterName plainCluster(int length) {
            return clusterName("c".repeat(length)).unwrap();
        }

        /// `c-c-c-…z`: hyphens at every second position, so the 63-character cut often lands on one.
        private static ClusterName hyphenatedCluster(int length) {
            return clusterName(length == 1
                               ? "c"
                               : "c-".repeat(length).substring(0, length - 1) + "z").unwrap();
        }

        private boolean refusesWhenClusterLabelLost(ClusterName cluster) {
            var name = FirewallName.forSource(cluster, SOURCE).value();

            return refuses(cluster, "carries no cluster label", List.of(), List.of(new Firewall(98, name, List.of(), Map.of())));
        }

        private boolean refusesWhenSourceLabelLost(ClusterName cluster) {
            var name = FirewallName.forSource(cluster, SOURCE).value();
            var stripped = new Firewall(94, name, List.of(), Map.of("aether-cluster", cluster.value()));

            return refuses(cluster, "has 1 Aether-managed firewall(s)", List.of(stripped), List.of());
        }

        /// Refused FOR THE FIREWALL: the failure must carry `reason`, so a provision that fails earlier for an
        /// unrelated cause (a name bound, say) cannot pass as a refusal.
        private boolean refuses(ClusterName cluster, String reason, List<Firewall> clusterSelected, List<Firewall> unselected) {
            return refuses(replacementRequestFor(cluster, SOURCE, "n"), cluster, reason, clusterSelected, unselected);
        }

        private boolean refuses(ProvisionRequest request,
                                ClusterName cluster,
                                String reason,
                                List<Firewall> clusterSelected,
                                List<Firewall> unselected) {
            var selector = "aether-cluster=" + cluster.value();
            testClient.lastCreateServerRequest = null;
            testClient.firewallsBySelector.put(selector + ",aether-source=hetzner-eu", Promise.success(List.of()));
            testClient.firewallsBySelector.put(selector, Promise.success(clusterSelected));
            testClient.listAllFirewallsResponse = Promise.success(unselected);

            return replacementProvider().createFrom(request)
                                        .await()
                                        .fold(cause -> cause.message().contains(reason),
                                              info -> false)
                   && testClient.lastCreateServerRequest == null;
        }

        /// #3434: a request carrying its own operation id skips the `<cluster>-<nodeId>` bound
        /// (`HetznerComputeProvider#operationIdOf`), so cluster names of 62 and 63 characters DO reach the firewall check
        /// there, the lengths the sweep above cannot reach. Entry `createFrom` -> `createLabelled` -> `operationIdOf`
        /// (the request's id, no bound) -> `createAndConfirm` -> `buildCreateRequest` -> `resolveFirewallIds` ->
        /// `unmanagedOrMissed` / `unmanagedOrUnlabelled` -> `hasAetherName` -> `FirewallName.isDerivedFor`.
        /// Same outcome as `FirewallNameTest`'s match: refused, in both arms and both name shapes.
        @Test
        void createFrom_operationIdPath_atClusterNameLengths62And63_refusesWhenClusterLabelLost() {
            assertThat(operationIdLengthsNotRefused(this::refusesWithOperationIdWhenClusterLabelLost))
                    .as("operation-id cluster-name lengths provisioned unfirewalled")
                    .isEmpty();
        }

        @Test
        void createFrom_operationIdPath_atClusterNameLengths62And63_refusesWhenSourceLabelLost() {
            assertThat(operationIdLengthsNotRefused(this::refusesWithOperationIdWhenSourceLabelLost))
                    .as("operation-id cluster-name lengths provisioned unfirewalled")
                    .isEmpty();
        }

        /// Control: at the same lengths and operation id, with NO firewall for the cluster the create goes through, so
        /// the refusals above come from the firewall check and not from a bound on the operation-id path.
        @Test
        void createFrom_operationIdPath_atClusterNameLengths62And63_createsWhenNoFirewallExists() {
            testClient.createServerResponse = Promise.success(runningServer(42, "aether-test"));

            assertThat(List.of(62, 63)).allSatisfy(length -> {
                var cluster = plainCluster(length);
                testClient.lastCreateServerRequest = null;
                testClient.firewallsBySelector.put("aether-cluster=" + cluster.value() + ",aether-source=hetzner-eu",
                                                   Promise.success(List.of()));
                testClient.firewallsBySelector.put("aether-cluster=" + cluster.value(), Promise.success(List.of()));
                testClient.listAllFirewallsResponse = Promise.success(List.of());

                assertThat(replacementProvider().createFrom(operationIdRequest(cluster)).await().isSuccess())
                        .as("length " + length).isTrue();
                assertThat(testClient.lastCreateServerRequest).as("length " + length).isNotNull();
            });
        }

        private static final List<Integer> OPERATION_ID_ONLY_LENGTHS = List.of(MAX_REACHABLE_CLUSTER_LENGTH + 1,
                                                                               MAX_REACHABLE_CLUSTER_LENGTH + 2);

        private List<Integer> operationIdLengthsNotRefused(Predicate<ClusterName> refuses) {
            return OPERATION_ID_ONLY_LENGTHS.stream()
                                            .filter(length -> !refuses.test(plainCluster(length)) || !refuses.test(hyphenatedCluster(length)))
                                            .toList();
        }

        private static ProvisionRequest operationIdRequest(ClusterName cluster) {
            var request = replacementRequestFor(cluster, SOURCE, "n");

            return new ProvisionRequest(request.market(), request.instanceSize(), request.image(), request.zone(), request.userData(),
                                        request.marketOptions(), request.context(),
                                        Option.some(OperationId.operationId("op-3434").unwrap()));
        }

        private boolean refusesWithOperationIdWhenClusterLabelLost(ClusterName cluster) {
            var name = FirewallName.forSource(cluster, SOURCE).value();

            return refuses(operationIdRequest(cluster),
                           cluster,
                           "carries no cluster label",
                           List.of(),
                           List.of(new Firewall(98, name, List.of(), Map.of())));
        }

        private boolean refusesWithOperationIdWhenSourceLabelLost(ClusterName cluster) {
            var name = FirewallName.forSource(cluster, SOURCE).value();
            var stripped = new Firewall(94, name, List.of(), Map.of("aether-cluster", cluster.value()));

            return refuses(operationIdRequest(cluster), cluster, "has 1 Aether-managed firewall(s)", List.of(stripped), List.of());
        }

        @Test
        void createFrom_whenFirewallLookupFails_refusesToCreate() {
            // Unknown firewall state is not evidence of a safe one. Fail rather than proceed.
            testClient.firewallsBySelector.put(SOURCE_SELECTOR,
                                               new HetznerError.ApiError(503, "unavailable", "service unavailable").promise());

            replacementProvider().createFrom(replacementRequest(SOURCE))
                                 .await()
                                 .onSuccess(info -> assertThat(info).isNull())
                                 .onFailure(cause -> assertThat(cause.message()).contains("Refusing to provision")
                                                                                .contains("UNKNOWN firewall state"));

            assertThat(testClient.lastCreateServerRequest).isNull();
        }
    }

    @Nested
    class OpenIngressTests {
        private static final ClusterName CLUSTER = clusterName("prod-eu").unwrap();
        private static final SourceName SOURCE = sourceNameOrDefault("hetzner-eu");

        private HetznerComputeProvider ingressProvider;

        @BeforeEach
        void setUpIngress() {
            ingressProvider = HetznerComputeProvider.hetznerComputeProvider(testClient,
                                                                            CONFIG.withDiscovery(CLUSTER))
                                                    .unwrap();
        }

        private static Firewall.Rule rule(int port, String protocol, String cidr) {
            return Firewall.Rule.inbound(port, protocol, cidr, "existing");
        }

        private static Firewall firewallWith(Firewall.Rule... rules) {
            return new Firewall(77, "aether-prod-eu-hetzner-eu", List.of(rules), Map.of());
        }

        @Test
        void openIngress_whenNoFirewallExists_createsFirewallLabelledForCleanup() {
            ingressProvider.openIngress(SOURCE, 8070, "tcp", "0.0.0.0/0", "app_http")
                           .await()
                           .onFailure(cause -> assertThat(cause).isNull())
                           .onSuccess(handle -> assertThat(handle.providerResourceId()).isEqualTo("77"));

            assertThat(testClient.createFirewallCalls).isEqualTo(1);
            // Without BOTH labels the firewall is invisible to tools/cloud-reaper.sh and leaks.
            assertThat(testClient.lastCreateFirewallRequest.labels()).containsEntry("aether-cluster", CLUSTER.value())
                                                                     .containsEntry("aether-source", SOURCE.value());
            assertThat(testClient.lastCreateFirewallRequest.rules()).singleElement()
                                                                     .satisfies(created -> {
                                                                         assertThat(created.direction()).isEqualTo("in");
                                                                         assertThat(created.port()).isEqualTo("8070");
                                                                         assertThat(created.protocol()).isEqualTo("tcp");
                                                                         assertThat(created.sourceIps()).containsExactly("0.0.0.0/0");
                                                                     });
        }

        @Test
        void openIngress_scopesLookupToBothClusterAndSource() {
            ingressProvider.openIngress(SOURCE, 8070, "tcp", "0.0.0.0/0", "app_http").await();

            assertThat(testClient.lastFirewallSelector).isEqualTo("aether-cluster=prod-eu,aether-source=hetzner-eu");
        }

        /// REQ-5.1.8.1 — "rules not listed are not touched". Hetzner has no add-one-rule action, so a
        /// patch that sent only the new rule would silently wipe every other rule on the firewall.
        @Test
        void openIngress_whenFirewallExists_sendsUnionOfRulesRatherThanReplacing() {
            var preexisting = rule(9000, "tcp", "10.0.0.0/8");

            testClient.listFirewallsResponse = Promise.success(List.of(firewallWith(preexisting)));

            ingressProvider.openIngress(SOURCE, 8070, "udp", "0.0.0.0/0", "app_http")
                           .await()
                           .onFailure(cause -> assertThat(cause).isNull())
                           .onSuccess(handle -> assertThat(handle.providerResourceId()).isEqualTo("77"));

            assertThat(testClient.createFirewallCalls).isZero();
            assertThat(testClient.lastSetRulesFirewallId).isEqualTo(77);
            assertThat(testClient.lastSetRules).hasSize(2)
                                                .anySatisfy(kept -> assertThat(kept.port()).isEqualTo("9000"))
                                                .anySatisfy(added -> assertThat(added.port()).isEqualTo("8070"));
        }

        /// A `"tcp+udp"` entry arrives as two calls, and bootstrap may be re-run. Neither may
        /// duplicate a rule nor issue a pointless write.
        @Test
        void openIngress_whenRuleAlreadyPresent_returnsSameHandleAndWritesNothing() {
            testClient.listFirewallsResponse = Promise.success(List.of(firewallWith(rule(8070, "tcp", "0.0.0.0/0"))));

            ingressProvider.openIngress(SOURCE, 8070, "tcp", "0.0.0.0/0", "app_http")
                           .await()
                           .onFailure(cause -> assertThat(cause).isNull())
                           .onSuccess(handle -> assertThat(handle.providerResourceId()).isEqualTo("77"));

            assertThat(testClient.createFirewallCalls).isZero();
            assertThat(testClient.setFirewallRulesCalls).isZero();
        }

        /// An unlabelled firewall cannot be reclaimed by any cleanup path. Refusing beats creating a
        /// resource that silently costs money forever.
        @Test
        void openIngress_whenClusterNameAbsent_refusesInsteadOfCreatingUnlabelledFirewall() {
            var noCluster = HetznerComputeProvider.hetznerComputeProvider(testClient, CONFIG).unwrap();

            noCluster.openIngress(SOURCE, 8070, "tcp", "0.0.0.0/0", "app_http")
                     .await()
                     .onSuccess(handle -> assertThat(handle).isNull())
                     .onFailure(cause -> assertThat(cause).isInstanceOf(EnvironmentError.OperationNotSupported.class));

            assertThat(testClient.createFirewallCalls).isZero();
        }

        @Test
        void closeIngress_whenLastRuleWithdrawn_deletesFirewall() {
            testClient.listFirewallsResponse = Promise.success(List.of(firewallWith(rule(8070, "tcp", "0.0.0.0/0"))));

            ingressProvider.closeIngress(SOURCE, 8070, "tcp", "0.0.0.0/0")
                           .await()
                           .onFailure(cause -> assertThat(cause).isNull());

            assertThat(testClient.deleteFirewallCalls).isEqualTo(1);
            assertThat(testClient.lastDeletedFirewallId).isEqualTo(77);
            assertThat(testClient.setFirewallRulesCalls).isZero();
        }

        @Test
        void closeIngress_whenOtherRulesRemain_keepsFirewallAndWritesRemainder() {
            testClient.listFirewallsResponse = Promise.success(List.of(firewallWith(rule(8070, "tcp", "0.0.0.0/0"),
                                                                                    rule(9000, "tcp", "10.0.0.0/8"))));

            ingressProvider.closeIngress(SOURCE, 8070, "tcp", "0.0.0.0/0")
                           .await()
                           .onFailure(cause -> assertThat(cause).isNull());

            assertThat(testClient.deleteFirewallCalls).isZero();
            assertThat(testClient.lastSetRules).singleElement()
                                                .satisfies(kept -> assertThat(kept.port()).isEqualTo("9000"));
        }

        @Test
        void closeIngress_whenRuleAbsent_writesNothing() {
            testClient.listFirewallsResponse = Promise.success(List.of(firewallWith(rule(9000, "tcp", "10.0.0.0/8"))));

            ingressProvider.closeIngress(SOURCE, 8070, "tcp", "0.0.0.0/0")
                           .await()
                           .onFailure(cause -> assertThat(cause).isNull());

            assertThat(testClient.deleteFirewallCalls).isZero();
            assertThat(testClient.setFirewallRulesCalls).isZero();
        }

        @Test
        void closeIngress_whenNoFirewallExists_succeedsWithoutWriting() {
            ingressProvider.closeIngress(SOURCE, 8070, "tcp", "0.0.0.0/0")
                           .await()
                           .onFailure(cause -> assertThat(cause).isNull());

            assertThat(testClient.deleteFirewallCalls).isZero();
            assertThat(testClient.setFirewallRulesCalls).isZero();
        }
    }
}
