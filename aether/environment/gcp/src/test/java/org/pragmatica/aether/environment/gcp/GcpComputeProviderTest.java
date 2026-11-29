// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.environment.gcp;

import java.util.List;
import java.util.Map;

import org.pragmatica.aether.environment.EnvironmentError;
import org.pragmatica.aether.environment.InstanceId;
import org.pragmatica.aether.environment.InstanceInfo;
import org.pragmatica.aether.environment.InstanceStatus;
import org.pragmatica.aether.environment.InstanceType;
import org.pragmatica.aether.environment.MarketOptions;
import org.pragmatica.aether.environment.ProvisionContext;
import org.pragmatica.aether.environment.ProvisionRequest;
import org.pragmatica.cloud.gcp.GcpError;
import org.pragmatica.cloud.gcp.api.Operation;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Unit;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import static org.pragmatica.aether.environment.ClusterName.clusterName;
import static org.pragmatica.aether.environment.SourceName.sourceNameOrDefault;
import static org.pragmatica.cloud.gcp.GcpConfig.gcpConfig;
import static org.assertj.core.api.Assertions.assertThat;


class GcpComputeProviderTest {
    private static final GcpEnvironmentConfig CONFIG = GcpEnvironmentConfig.gcpEnvironmentConfig(gcpConfig("test-project",
                                                                                                           "us-central1-a",
                                                                                                           "test@test.iam.gserviceaccount.com",
                                                                                                           "fake-key"),
                                                                                                 "e2-medium",
                                                                                                 "projects/debian-cloud/global/images/debian-12",
                                                                                                 "global/networks/default",
                                                                                                 "regions/us-central1/subnetworks/default",
                                                                                                 "#!/bin/bash\necho hello").unwrap();

    private TestGcpClient testClient;
    private GcpComputeProvider provider;

    @BeforeEach
    void setUp() {
        testClient = new TestGcpClient();
        provider = GcpComputeProvider.gcpComputeProvider(testClient, CONFIG).unwrap();
    }

    @Test
    void stableOperationUsesSameInstanceNameAndPollsTheRequestedZone() {
        var context = ProvisionContext.forBootstrap(clusterName("cluster").unwrap(),
                                                    "worker",
                                                    sourceNameOrDefault("west"),
                                                    "worker-42");
        var request = new ProvisionRequest(InstanceType.ON_DEMAND,
                                           "n2-standard-8",
                                           "image",
                                           "europe-west1-b",
                                           Option.none(),
                                           MarketOptions.ON_DEMAND,
                                           context);

        provider.createFrom(request).await();
        var firstName = testClient.lastInsertRequest.name();

        assertThat(testClient.lastGetInstanceName).isEqualTo("europe-west1-b/" + firstName);
        assertThat(testClient.lastInsertRequest.machineType()).isEqualTo("zones/europe-west1-b/machineTypes/n2-standard-8");
        provider.createFrom(request).await();
        assertThat(testClient.lastInsertRequest.name()).isEqualTo(firstName);
        assertThat(firstName).matches("[a-z]([-a-z0-9]*[a-z0-9])?");
    }

    @Nested
    class ProvisionTests {
        @Test
        void provision_success_returnsInstanceInfo() {
            testClient.getInstanceResponse = Promise.success(runningInstance("aether-test"));
            provider.provision(InstanceType.ON_DEMAND)
                    .await()
                    .onFailure(cause -> assertThat(cause).isNull())
                    .onSuccess(GcpComputeProviderTest::assertProvisionedInstanceInfo);
        }

        /// #1111: the insert succeeds, then the instance reports TERMINATED (boot crash): it EXISTS, so the typed readiness timeout leaves `createFrom`.
        @Test
        void provision_instanceCrashesDuringBoot_failsWithTheTypedReadinessTimeout() {
            testClient.getInstanceResponse = Promise.success(new org.pragmatica.cloud.gcp.api.Instance("aether-test",
                                                                                                         "TERMINATED",
                                                                                                         "us-central1-a",
                                                                                                         List.of(),
                                                                                                         Map.of()));
            provider.provision(InstanceType.ON_DEMAND)
                    .await()
                    .onSuccess(info -> assertThat(info).as("expected readiness failure, not a phantom success").isNull())
                    .onFailure(cause -> assertThat(cause).as("#1111: the readiness timeout reaches the caller typed (the instance EXISTS), never flattened into a provision failure").isInstanceOf(EnvironmentError.ProvisionReadinessTimeout.class));
        }

        /// SHOULD-FIX from adversarial review: the requested-spec threading added by this change was
        /// pinned for Hetzner and for NOBODY ELSE — reverting it here left 253 tests green. A
        /// mutation that leaves everything green means unpinned, not independent.
        ///
        /// Sentinel values no catalogue contains, so this can only pass if the request's own fields
        /// are threaded onto the failure rather than matched incidentally.
        @Test
        void createFrom_failure_messageNamesRequestedInstanceTypeAndZone() {
            testClient.insertInstanceResponse = new GcpError.ApiError(400, "INVALID_ARGUMENT", "Invalid machine type").promise();
            var request = new ProvisionRequest(InstanceType.ON_DEMAND,
                                               "zz-sentinel-size-99",
                                               "projects/x/global/images/aether-img",
                                               "zz-sentinel-zone-99",
                                               Option.empty(),
                                               MarketOptions.ON_DEMAND,
                                               ProvisionContext.forBootstrap(clusterName("c").unwrap(),
                                                                             "core",
                                                                             sourceNameOrDefault("s"),
                                                                             "n0"));

            provider.createFrom(request)
                    .await()
                    .onSuccess(info -> assertThat(info).isNull())
                    .onFailure(cause -> assertThat(cause.message()).contains("zz-sentinel-size-99")
                                                  .contains("zz-sentinel-zone-99"));
        }

        /// #1535: GCP answers a rejected insert with a 200 whose Operation carries an `error` member; it must fail
        /// the provision with that error, not wait for a readiness timeout on a VM that was never created.
        @Test
        void provision_operationReportsError_failsWithTheOperationsOwnError() {
            testClient.insertInstanceResponse = Promise.success(new Operation("op-9", "DONE", "", "insert", new Operation.OperationError(List.of(new Operation.Detail("QUOTA_EXCEEDED", "Quota 'CPUS' exceeded")))));
            provider.provision(InstanceType.ON_DEMAND)
                    .await()
                    .onSuccess(info -> assertThat(info).isNull())
                    .onFailure(cause -> assertThat(cause.message()).contains("QUOTA_EXCEEDED").contains("op-9"));
        }

        @Test
        void provision_failure_mapsToEnvironmentError() {
            testClient.insertInstanceResponse = new GcpError.ApiError(500, "INTERNAL", "Internal error").promise();
            provider.provision(InstanceType.ON_DEMAND)
                    .await()
                    .onSuccess(info -> assertThat(info).isNull())
                    .onFailure(GcpComputeProviderTest::assertProvisionFailedError);
        }
    }

    @Nested
    class CreateFromTests {
        @Test
        void createFrom_carriesResolvedInstanceSizeAndImage_toInsertRequest() {
            // The resolved ProvisionRequest is total: createFrom consumes instanceSize (machine type)
            // and image (boot-disk source image) verbatim — both were previously dropped for the
            // config defaults. This is the #442/#459 fix: GCP now honors the resolved fields.
            testClient.getInstanceResponse = Promise.success(runningInstance("aether-test"));
            var context = ProvisionContext.forBootstrap(clusterName("c").unwrap(),
                                                        "core",
                                                        sourceNameOrDefault("s"),
                                                        "n0");
            var request = new ProvisionRequest(InstanceType.ON_DEMAND,
                                               "n2-standard-8",
                                               "projects/x/global/images/aether-img",
                                               "",
                                               Option.empty(),
                                               MarketOptions.ON_DEMAND,
                                               context);

            provider.createFrom(request).await().onFailure(cause -> assertThat(cause).isNull());
            var sent = testClient.lastInsertRequest;

            assertThat(sent.machineType()).contains("n2-standard-8");
            assertThat(sent.disks().get(0).initializeParams().sourceImage()).isEqualTo("projects/x/global/images/aether-img");
        }

        /// G1-a: GCP has no server name that refuses a duplicate create, so an operation id it is handed is refused, typed, before any call.
        @Test
        void createFrom_operationId_refusedTypedBeforeAnyCall() {
            var context = ProvisionContext.forBootstrap(clusterName("c").unwrap(), "core", sourceNameOrDefault("s"), "n0");
            var request = new ProvisionRequest(InstanceType.ON_DEMAND, "n2-standard-8", "img", "",
                                               Option.empty(), MarketOptions.ON_DEMAND, context).named();

            provider.createFrom(request)
                    .await()
                    .onSuccess(info -> assertThat(info).isNull())
                    .onFailure(cause -> assertThat(cause).isInstanceOf(EnvironmentError.OperationIdUnsupported.class));
            assertThat(testClient.lastInsertRequest).as("a refused operation id must fail before insertInstance").isNull();
        }

        @Test
        void createFrom_spotRequest_rejectedLoud() {
            // GCP's InsertInstanceRequest has no provisioningModel/SPOT field, so a SPOT request must
            // fail loud rather than silently downgrade to on-demand — no insertInstance call issued.
            var context = ProvisionContext.forBootstrap(clusterName("c").unwrap(),
                                                        "spot",
                                                        sourceNameOrDefault("s"),
                                                        "n0");
            var request = new ProvisionRequest(InstanceType.SPOT,
                                               "n2-standard-8",
                                               "img",
                                               "",
                                               Option.empty(),
                                               MarketOptions.spot(),
                                               context);

            provider.createFrom(request)
                    .await()
                    .onSuccess(info -> assertThat(info).isNull())
                    .onFailure(GcpComputeProviderTest::assertProvisionFailedError);
            assertThat(testClient.lastInsertRequest).as("spot request must fail before insertInstance").isNull();
        }
    }

    @Nested
    class TerminateTests {
        @Test
        void terminate_success_returnsUnit() {
            testClient.deleteInstanceResponse = Promise.success(Unit.unit());
            provider.terminate(new InstanceId("us-central1-a/aether-test"))
                    .await()
                    .onFailure(cause -> assertThat(cause).isNull())
                    .onSuccess(unit -> assertThat(unit).isNotNull());
            assertThat(testClient.lastDeletedInstanceName).isEqualTo("us-central1-a/aether-test");
        }

        @Test
        void terminate_failure_mapsToEnvironmentError() {
            testClient.deleteInstanceResponse = new GcpError.ApiError(404, "NOT_FOUND", "Not found").promise();
            provider.terminate(new InstanceId("missing"))
                    .await()
                    .onSuccess(unit -> assertThat(unit).isNull())
                    .onFailure(GcpComputeProviderTest::assertTerminateFailedError);
        }
    }

    @Nested
    class ListInstancesTests {
        @Test
        void listInstances_success_returnsMappedList() {
            testClient.listInstancesResponse = Promise.success(List.of(runningInstance("server-1"),
                                                                       stagingInstance("server-2")));
            provider.listInstances()
                    .await()
                    .onFailure(cause -> assertThat(cause).isNull())
                    .onSuccess(GcpComputeProviderTest::assertTwoInstanceList);
        }

        @Test
        void listInstances_empty_returnsEmptyList() {
            testClient.listInstancesResponse = Promise.success(List.of());
            provider.listInstances()
                    .await()
                    .onFailure(cause -> assertThat(cause).isNull())
                    .onSuccess(instances -> assertThat(instances).isEmpty());
        }

        @Test
        void listInstances_failure_mapsToEnvironmentError() {
            testClient.listInstancesResponse = new GcpError.ApiError(500, "INTERNAL", "Fail").promise();
            provider.listInstances()
                    .await()
                    .onSuccess(list -> assertThat(list).isNull())
                    .onFailure(GcpComputeProviderTest::assertListInstancesFailedError);
        }

        @Test
        void listInstances_withTagFilter_usesLabelFilter() {
            testClient.listInstancesResponse = Promise.success(List.of(instanceWithLabels("server-1",
                                                                                          Map.of("env", "prod"))));
            provider.listInstances(Map.of("env", "prod"))
                    .await()
                    .onFailure(cause -> assertThat(cause).isNull())
                    .onSuccess(instances -> assertThat(instances).hasSize(1));
            assertThat(testClient.lastLabelFilter).isEqualTo("labels.env=prod");
        }
    }

    @Nested
    class ApplyTagsTests {
        @Test
        void applyTags_success_setsLabels() {
            var tags = Map.of("env", "prod", "team", "aether");

            provider.applyTags(new InstanceId("us-central1-a/aether-test"),
                               tags)
                    .await()
                    .onFailure(cause -> assertThat(cause).isNull())
                    .onSuccess(unit -> assertThat(unit).isNotNull());
            assertThat(testClient.lastSetLabelsInstanceName).isEqualTo("us-central1-a/aether-test");
            assertThat(testClient.lastSetLabels).isEqualTo(tags);
        }
    }

    @Nested
    class InstanceStatusTests {
        @Test
        void instanceStatus_success_returnsInstanceInfo() {
            testClient.getInstanceResponse = Promise.success(runningInstance("my-server"));
            provider.instanceStatus(new InstanceId("my-server"))
                    .await()
                    .onFailure(cause -> assertThat(cause).isNull())
                    .onSuccess(GcpComputeProviderTest::assertRunningInstance);
            assertThat(testClient.lastGetInstanceName).isEqualTo("my-server");
        }

        /// #3413 P8b hop 1: a 404 on the status lookup is an ANSWER (the instance is gone), not a failure.
        @Test
        void instanceStatus_notFound404_mapsToInstanceNotFound() {
            testClient.getInstanceResponse = new GcpError.ApiError(404, "NOT_FOUND", "Not found").promise();
            provider.instanceStatus(new InstanceId("missing"))
                    .await()
                    .onSuccess(info -> assertThat(info).isNull())
                    .onFailure(cause -> assertInstanceNotFound(cause, "missing"));
        }

        @Test
        void instanceStatus_notFound404WithAnyCode_mapsToInstanceNotFound() {
            testClient.getInstanceResponse = new GcpError.ApiError(404, "anything", "Not found").promise();
            provider.instanceStatus(new InstanceId("missing"))
                    .await()
                    .onSuccess(info -> assertThat(info).isNull())
                    .onFailure(cause -> assertInstanceNotFound(cause, "missing"));
        }

        @Test
        void instanceStatus_serverError500_staysProvisionFailed() {
            testClient.getInstanceResponse = new GcpError.ApiError(500, "INTERNAL", "boom").promise();
            provider.instanceStatus(new InstanceId("missing"))
                    .await()
                    .onSuccess(info -> assertThat(info).isNull())
                    .onFailure(GcpComputeProviderTest::assertProvisionFailedError);
        }

        @Test
        void instanceStatus_forbidden403_staysProvisionFailed() {
            testClient.getInstanceResponse = new GcpError.ApiError(403, "PERMISSION_DENIED", "no access").promise();
            provider.instanceStatus(new InstanceId("missing"))
                    .await()
                    .onSuccess(info -> assertThat(info).isNull())
                    .onFailure(GcpComputeProviderTest::assertProvisionFailedError);
        }
    }

    @Nested
    class StatusMappingTests {
        @Test
        void mapStatus_provisioning_returnsProvisioning() {
            assertThat(GcpComputeProvider.mapStatus("PROVISIONING")).isEqualTo(InstanceStatus.PROVISIONING);
        }

        @Test
        void mapStatus_staging_returnsProvisioning() {
            assertThat(GcpComputeProvider.mapStatus("STAGING")).isEqualTo(InstanceStatus.PROVISIONING);
        }

        @Test
        void mapStatus_running_returnsRunning() {
            assertThat(GcpComputeProvider.mapStatus("RUNNING")).isEqualTo(InstanceStatus.RUNNING);
        }

        @Test
        void mapStatus_stopping_returnsStopping() {
            assertThat(GcpComputeProvider.mapStatus("STOPPING")).isEqualTo(InstanceStatus.STOPPING);
        }

        @Test
        void mapStatus_terminated_returnsStopping() {
            assertThat(GcpComputeProvider.mapStatus("TERMINATED")).isEqualTo(InstanceStatus.STOPPING);
        }

        @Test
        void mapStatus_suspended_returnsStopping() {
            assertThat(GcpComputeProvider.mapStatus("SUSPENDED")).isEqualTo(InstanceStatus.STOPPING);
        }

        /// #1049 — exhaustive over Compute Engine's documented `Instance.Status` enum (v1 API reference:
        /// PROVISIONING, STAGING, RUNNING, STOPPING, SUSPENDING, SUSPENDED, REPAIRING, TERMINATED, PENDING,
        /// PENDING_STOP, STOPPED, DEPROVISIONING), plus one undocumented value. `REPAIRING` is an instance that
        /// still exists, so it and anything unrecognised must never read as stopping or terminated.
        @Test
        void mapStatus_everyDocumentedStatus_andAnUnrecognisedOne_mapExhaustively() {
            var expected = Map.ofEntries(Map.entry("PROVISIONING", InstanceStatus.PROVISIONING),
                                         Map.entry("STAGING", InstanceStatus.PROVISIONING),
                                         Map.entry("RUNNING", InstanceStatus.RUNNING),
                                         Map.entry("STOPPING", InstanceStatus.STOPPING),
                                         Map.entry("SUSPENDING", InstanceStatus.STOPPING),
                                         Map.entry("SUSPENDED", InstanceStatus.STOPPING),
                                         Map.entry("REPAIRING", InstanceStatus.UNKNOWN),
                                         Map.entry("TERMINATED", InstanceStatus.STOPPING),
                                         Map.entry("PENDING", InstanceStatus.PROVISIONING),
                                         Map.entry("PENDING_STOP", InstanceStatus.STOPPING),
                                         Map.entry("STOPPED", InstanceStatus.STOPPING),
                                         Map.entry("DEPROVISIONING", InstanceStatus.STOPPING),
                                         Map.entry("A_STATUS_GCP_ADDS_LATER", InstanceStatus.UNKNOWN));

            assertThat(expected).hasSize(13);
            expected.forEach((status, mapped) -> assertThat(GcpComputeProvider.mapStatus(status)).as(status)
                                                           .isEqualTo(mapped));
        }
    }

    @Nested
    class AddressCollectionTests {
        @Test
        void collectAddresses_withNetworkInterfaces_returnsIps() {
            var instance = instanceWithNetworkIps("10.0.0.1", "10.0.0.2");
            var addresses = GcpComputeProvider.collectAddresses(instance);

            assertThat(addresses).containsExactly("10.0.0.1", "10.0.0.2");
        }

        @Test
        void collectAddresses_noInterfaces_returnsEmpty() {
            var instance = instanceWithoutNetwork("test");
            var addresses = GcpComputeProvider.collectAddresses(instance);

            assertThat(addresses).isEmpty();
        }
    }

    @Nested
    class LabelFilterTests {
        @Test
        void toLabelFilter_singleEntry_formatsCorrectly() {
            assertThat(GcpComputeProvider.toLabelFilter(Map.of("key1", "val1"))).isEqualTo("labels.key1=val1");
        }

        @Test
        void toLabelFilter_emptyMap_returnsEmptyString() {
            assertThat(GcpComputeProvider.toLabelFilter(Map.of())).isEmpty();
        }

        /// #1049 — upper layers select a node's instance by the dotted `aether.node-id`, but this
        /// provider stamps the `aether-node-id` label. Untranslated, the filter matches nothing and an
        /// existing replacement reads as deleted to the auto-heal in-flight tracker.
        @Test
        void toLabelFilter_nodeIdTag_translatesToStampedLabelKey() {
            assertThat(GcpComputeProvider.toLabelFilter(Map.of("aether.node-id", "node-7"))).isEqualTo("labels.aether-node-id=node-7");
        }
    }

    @Nested
    class EnvironmentIntegrationTests {
        @Test
        void compute_returnsProvider() {
            var integration = GcpEnvironmentIntegration.gcpEnvironmentIntegration(testClient, CONFIG).unwrap();

            assertThat(integration.compute().isPresent()).isTrue();
        }

        @Test
        void secrets_returnsGcpProvider() {
            var integration = GcpEnvironmentIntegration.gcpEnvironmentIntegration(testClient, CONFIG).unwrap();

            assertThat(integration.secrets().isPresent()).isTrue();
        }

        @Test
        void discovery_presentWhenClusterNameSet() {
            var configWithDiscovery = CONFIG.withDiscovery(clusterName("my-cluster").unwrap());
            var integration = GcpEnvironmentIntegration.gcpEnvironmentIntegration(testClient, configWithDiscovery).unwrap();

            assertThat(integration.discovery().isPresent()).isTrue();
        }

        @Test
        void discovery_emptyWhenNoClusterName() {
            var integration = GcpEnvironmentIntegration.gcpEnvironmentIntegration(testClient, CONFIG).unwrap();

            assertThat(integration.discovery().isPresent()).isFalse();
        }
    }

    // --- Assertion helpers ---
    private static void assertProvisionedInstanceInfo(InstanceInfo info) {
        assertThat(info.id().value()).isEqualTo("us-central1-a/aether-test");
        assertThat(info.status()).isEqualTo(InstanceStatus.RUNNING);
        assertThat(info.addresses()).contains("10.0.0.1");
        assertThat(info.type()).isEqualTo(InstanceType.ON_DEMAND);
    }

    private static void assertRunningInstance(InstanceInfo info) {
        assertThat(info.status()).isEqualTo(InstanceStatus.RUNNING);
    }

    private static void assertInstanceNotFound(Cause cause, String expectedId) {
        assertThat(cause).isInstanceOf(EnvironmentError.InstanceNotFound.class);
        assertThat(((EnvironmentError.InstanceNotFound) cause).instanceId().value()).isEqualTo(expectedId);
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

    private static void assertTwoInstanceList(java.util.List<InstanceInfo> instances) {
        assertThat(instances).hasSize(2);
        assertThat(instances.get(0).id().value()).isEqualTo("us-central1-a/server-1");
        assertThat(instances.get(0).status()).isEqualTo(InstanceStatus.RUNNING);
        assertThat(instances.get(1).id().value()).isEqualTo("us-central1-a/server-2");
        assertThat(instances.get(1).status()).isEqualTo(InstanceStatus.PROVISIONING);
    }

    // --- Instance factory helpers ---
    static org.pragmatica.cloud.gcp.api.Instance runningInstance(String name) {
        return new org.pragmatica.cloud.gcp.api.Instance(name,
                                                         "RUNNING",
                                                         "us-central1-a",
                                                         List.of(new org.pragmatica.cloud.gcp.api.Instance.NetworkInterface("10.0.0.1",
                                                                                                                            "default")),
                                                         Map.of());
    }

    private static org.pragmatica.cloud.gcp.api.Instance stagingInstance(String name) {
        return new org.pragmatica.cloud.gcp.api.Instance(name,
                                                         "STAGING",
                                                         "us-central1-a",
                                                         List.of(new org.pragmatica.cloud.gcp.api.Instance.NetworkInterface("10.0.0.2",
                                                                                                                            "default")),
                                                         Map.of());
    }

    private static org.pragmatica.cloud.gcp.api.Instance instanceWithLabels(String name, Map<String, String> labels) {
        return new org.pragmatica.cloud.gcp.api.Instance(name,
                                                         "RUNNING",
                                                         "us-central1-a",
                                                         List.of(new org.pragmatica.cloud.gcp.api.Instance.NetworkInterface("10.0.0.1",
                                                                                                                            "default")),
                                                         labels);
    }

    private static org.pragmatica.cloud.gcp.api.Instance instanceWithNetworkIps(String... ips) {
        var interfaces = java.util.Arrays.stream(ips)
                                         .map(ip -> new org.pragmatica.cloud.gcp.api.Instance.NetworkInterface(ip,
                                                                                                               "default"))
                                         .toList();

        return new org.pragmatica.cloud.gcp.api.Instance("test", "RUNNING", "us-central1-a", interfaces, Map.of());
    }

    private static org.pragmatica.cloud.gcp.api.Instance instanceWithoutNetwork(String name) {
        return new org.pragmatica.cloud.gcp.api.Instance(name, "RUNNING", "us-central1-a", null, Map.of());
    }
}
