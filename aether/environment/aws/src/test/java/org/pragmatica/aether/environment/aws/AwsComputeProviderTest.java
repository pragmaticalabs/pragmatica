// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.

package org.pragmatica.aether.environment.aws;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.pragmatica.aether.environment.EnvironmentError;
import org.pragmatica.aether.environment.InstanceId;
import org.pragmatica.aether.environment.InstanceInfo;
import org.pragmatica.aether.environment.InstanceStatus;
import org.pragmatica.aether.environment.InstanceType;
import org.pragmatica.aether.environment.MarketOptions;
import org.pragmatica.aether.environment.ProvisionContext;
import org.pragmatica.aether.environment.ProvisionRequest;
import org.pragmatica.cloud.aws.AwsError;
import org.pragmatica.cloud.aws.api.Instance;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Unit;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.pragmatica.aether.environment.ClusterName.clusterName;
import static org.assertj.core.api.Assertions.assertThat;
import static org.pragmatica.aether.environment.SourceName.sourceNameOrDefault;
import static org.pragmatica.cloud.aws.AwsConfig.awsConfig;

class AwsComputeProviderTest {

    private static final AwsEnvironmentConfig CONFIG = AwsEnvironmentConfig.awsEnvironmentConfig(
        awsConfig("test-key", "test-secret", "us-east-1"),
        "ami-12345", "t3.medium",
        Option.some("my-key"),
        List.of("sg-123"),
        "subnet-abc",
        "#!/bin/bash\necho hello").unwrap();

    private TestAwsClient testClient;
    private AwsComputeProvider provider;

    @BeforeEach
    void setUp() {
        testClient = new TestAwsClient();
        provider = AwsComputeProvider.awsComputeProvider(testClient, CONFIG).unwrap();
    }

    @Test
    void observedZone_usesNativePlacement() {
        var instance = new Instance("i-1", "t3.medium", "ami-1", "10.0.0.1", "1.2.3.4",
                                    new Instance.InstanceState("running", 16), null,
                                    new Instance.Placement("eu-west-1b"));
        assertThat(AwsComputeProvider.toInstanceInfo(instance).observedZone().unwrap()).isEqualTo("eu-west-1b");
    }

    @Nested
    class ProvisionTests {

        @Test
        void provision_success_returnsInstanceInfo() {
            testClient.runInstancesResponse = Promise.success(
                TestAwsClient.runResponseWith(runningInstance("i-abc123")));
            // confirmRunning polls describeInstancesById(...) for infra readiness.
            testClient.describeResponse = Promise.success(
                TestAwsClient.describeResponseWith(List.of(runningInstance("i-abc123"))));

            provider.provision(InstanceType.ON_DEMAND)
                    .await()
                    .onFailure(cause -> assertThat(cause).isNull())
                    .onSuccess(AwsComputeProviderTest::assertProvisionedInstanceInfo);
        }

        @Test
        void provision_failure_mapsToEnvironmentError() {
            testClient.runInstancesResponse = new AwsError.ApiError(500, "InternalError", "Something broke").promise();

            provider.provision(InstanceType.ON_DEMAND)
                    .await()
                    .onSuccess(info -> assertThat(info).isNull())
                    .onFailure(AwsComputeProviderTest::assertProvisionFailedError);
        }

        @Test
        void provision_instanceNeverReachesRunning_failsWithReadinessTimeout() {
            // runInstances + createTags succeed, but the readiness poll observes a
            // terminated instance — confirmRunning must FAIL (no phantom success).
            testClient.runInstancesResponse = Promise.success(
                TestAwsClient.runResponseWith(runningInstance("i-doomed")));
            testClient.describeResponse = Promise.success(
                TestAwsClient.describeResponseWith(List.of(terminatedInstance("i-doomed"))));

            provider.provision(InstanceType.ON_DEMAND)
                    .await()
                    .onSuccess(info -> assertThat(info).as("expected readiness failure, not a phantom success").isNull())
                    .onFailure(cause -> assertThat(cause).as("#1111: the readiness timeout reaches the caller typed (the instance EXISTS), never flattened into a provision failure").isInstanceOf(EnvironmentError.ProvisionReadinessTimeout.class));
        }

        @Test
        void provisionFailure_runInstancesSucceedsButTaggingFails_rollbackTerminatesInstance() {
            // runInstances succeeds — we obtain instance i-rollback-me.
            testClient.runInstancesResponse = Promise.success(
                TestAwsClient.runResponseWith(runningInstance("i-rollback-me")));
            // createTags fails — must trigger terminateInstances rollback.
            testClient.createTagsResponse = new AwsError.ApiError(500, "InternalError", "tag service down").promise();

            provider.provision(InstanceType.ON_DEMAND)
                    .await()
                    .onSuccess(info -> assertThat(info).isNull())
                    .onFailure(AwsComputeProviderTest::assertProvisionFailedError);

            assertThat(testClient.lastTerminatedIds).containsExactly("i-rollback-me");
        }

        @Test
        void provisionSuccess_noTerminationCalled() {
            testClient.runInstancesResponse = Promise.success(
                TestAwsClient.runResponseWith(runningInstance("i-ok")));
            testClient.describeResponse = Promise.success(
                TestAwsClient.describeResponseWith(List.of(runningInstance("i-ok"))));

            provider.provision(InstanceType.ON_DEMAND).await()
                    .onFailure(cause -> assertThat(cause).isNull());

            assertThat(testClient.lastTerminatedIds).isNull();
        }
    }

    @Nested
    class CreateFromTests {

        @Test
        void createFrom_carriesResolvedImageAndInstanceType_toRunInstances() {
            // Previously AWS dropped the spec size/image for config.instanceType()/config.amiId();
            // createFrom now consumes the resolved request fields — AWS catches up to Hetzner.
            testClient.runInstancesResponse = Promise.success(TestAwsClient.runResponseWith(runningInstance("i-x")));
            testClient.describeResponse = Promise.success(
                TestAwsClient.describeResponseWith(List.of(runningInstance("i-x"))));

            provider.createFrom(onDemandRequest("ami-999", "c5.large"))
                    .await()
                    .onFailure(cause -> assertThat(cause).isNull());

            assertThat(testClient.lastRunInstancesRequest.imageId()).isEqualTo("ami-999");
            assertThat(testClient.lastRunInstancesRequest.instanceType()).isEqualTo("c5.large");
            assertThat(testClient.lastRunInstancesRequest.spotMarketOptions().isEmpty()).isTrue();
        }

        @Test
        void createFrom_spotMarket_attachesSpotMarketOptions() {
            testClient.runInstancesResponse = Promise.success(TestAwsClient.runResponseWith(runningInstance("i-spot")));
            testClient.describeResponse = Promise.success(
                TestAwsClient.describeResponseWith(List.of(runningInstance("i-spot"))));
            var request = new ProvisionRequest(InstanceType.SPOT, "c5.large", "ami-1", "",
                                               Option.empty(), MarketOptions.spot(),
                                               ProvisionContext.forBootstrap(clusterName("c").unwrap(), "spot", sourceNameOrDefault("s"), "n0"));

            provider.createFrom(request).await().onFailure(cause -> assertThat(cause).isNull());

            assertThat(testClient.lastRunInstancesRequest.spotMarketOptions().isPresent()).isTrue();
            assertThat(testClient.lastRunInstancesRequest.spotMarketOptions().map(o -> o.interruptionBehavior()).or("")).isEqualTo("terminate");
            assertThat(testClient.lastRunInstancesRequest.spotMarketOptions().map(o -> o.maxPrice().isEmpty()).or(false)).isTrue();
        }

        @Test
        void createFrom_insufficientCapacity_mapsToCapacityUnavailable() {
            testClient.runInstancesResponse =
                new AwsError.ApiError(500, "InsufficientInstanceCapacity", "no capacity in az").promise();

            provider.createFrom(onDemandRequest("ami-1", "c5.large"))
                    .await()
                    .onSuccess(info -> assertThat(info).isNull())
                    .onFailure(AwsComputeProviderTest::assertCapacityUnavailable);
        }

        @Test
        void createFrom_spotMaxPriceTooLow_mapsToProvisionFailed() {
            testClient.runInstancesResponse =
                new AwsError.ApiError(400, "SpotMaxPriceTooLow", "bid below market").promise();

            provider.createFrom(onDemandRequest("ami-1", "c5.large"))
                    .await()
                    .onSuccess(info -> assertThat(info).isNull())
                    .onFailure(AwsComputeProviderTest::assertProvisionFailedError);
        }

        /// SHOULD-FIX from adversarial review: the requested-spec threading added by this change was
        /// pinned for Hetzner and for NOBODY ELSE — reverting it here left 253 tests green. A
        /// mutation that leaves everything green means unpinned, not independent.
        ///
        /// Sentinel values no catalogue contains, so this can only pass if the request's own fields
        /// are threaded onto the failure rather than matched incidentally.
        @Test
        void createFrom_failure_messageNamesRequestedInstanceTypeAndZone() {
            testClient.runInstancesResponse =
                new AwsError.ApiError(400, "InvalidParameterValue", "Invalid instance type").promise();
            var request = new ProvisionRequest(InstanceType.ON_DEMAND, "zz-sentinel-size-99", "ami-1", "zz-sentinel-zone-99",
                                               Option.empty(), MarketOptions.ON_DEMAND,
                                               ProvisionContext.forBootstrap(clusterName("c").unwrap(), "core", sourceNameOrDefault("s"), "n0"));

            provider.createFrom(request)
                    .await()
                    .onSuccess(info -> assertThat(info).isNull())
                    .onFailure(cause -> assertThat(cause.message()).contains("zz-sentinel-size-99")
                                                                   .contains("zz-sentinel-zone-99"));
        }

        /// G1-a: AWS has no server name that refuses a duplicate create, so an operation id it is handed is refused, typed, before any call.
        @Test
        void createFrom_operationId_refusedTypedBeforeAnyCall() {
            provider.createFrom(onDemandRequest("ami-1", "c5.large").named())
                    .await()
                    .onSuccess(info -> assertThat(info).isNull())
                    .onFailure(cause -> assertThat(cause).isInstanceOf(EnvironmentError.OperationIdUnsupported.class));

            assertThat(testClient.lastRunInstancesRequest).isNull();
        }

        private ProvisionRequest onDemandRequest(String image, String instanceSize) {
            return new ProvisionRequest(InstanceType.ON_DEMAND, instanceSize, image, "",
                                        Option.empty(), MarketOptions.ON_DEMAND,
                                        ProvisionContext.forBootstrap(clusterName("c").unwrap(), "core", sourceNameOrDefault("s"), "n0"));
        }
    }

    @Nested
    class TerminateTests {

        @Test
        void terminate_success_returnsUnit() {
            provider.terminate(new InstanceId("i-abc123"))
                    .await()
                    .onFailure(cause -> assertThat(cause).isNull())
                    .onSuccess(unit -> assertThat(unit).isNotNull());

            assertThat(testClient.lastTerminatedIds).containsExactly("i-abc123");
        }

        @Test
        void terminate_failure_mapsToEnvironmentError() {
            testClient.terminateResponse = new AwsError.ApiError(404, "NotFound", "Instance not found").promise();

            provider.terminate(new InstanceId("i-missing"))
                    .await()
                    .onSuccess(unit -> assertThat(unit).isNull())
                    .onFailure(AwsComputeProviderTest::assertTerminateFailedError);
        }
    }

    /// #3413 P8c hop 1: an EC2 answer "no such instance" is an ANSWER about the instance, not a failure of the
    /// provider. EC2 documents the code `InvalidInstanceID.NotFound` for it [unverified: EC2 documentation; the
    /// HTTP status is 400, so the mapping keys on the code]; `InvalidInstanceID.Malformed` is a caller defect and
    /// stays a failure.
    @Nested
    class InstanceStatusTests {

        @Test
        void instanceStatus_emptyDescribeResponse_mapsToInstanceNotFound() {
            testClient.describeResponse = Promise.success(TestAwsClient.emptyDescribeResponse());

            provider.instanceStatus(new InstanceId("i-gone"))
                    .await()
                    .onSuccess(info -> assertThat(info).isNull())
                    .onFailure(cause -> assertInstanceNotFound(cause, "i-gone"));
        }

        @Test
        void instanceStatus_ec2NotFoundCode_mapsToInstanceNotFound() {
            testClient.describeResponse = new AwsError.ApiError(400, "InvalidInstanceID.NotFound", "The instance ID 'i-gone' does not exist").promise();

            provider.instanceStatus(new InstanceId("i-gone"))
                    .await()
                    .onSuccess(info -> assertThat(info).isNull())
                    .onFailure(cause -> assertInstanceNotFound(cause, "i-gone"));
        }

        @Test
        void instanceStatus_ec2MalformedCode_staysProvisionFailed() {
            testClient.describeResponse = new AwsError.ApiError(400, "InvalidInstanceID.Malformed", "Invalid id: \"gone\"").promise();

            provider.instanceStatus(new InstanceId("gone"))
                    .await()
                    .onSuccess(info -> assertThat(info).isNull())
                    .onFailure(AwsComputeProviderTest::assertProvisionFailedError);
        }

        @Test
        void instanceStatus_anotherBadRequestCode_staysProvisionFailed() {
            testClient.describeResponse = new AwsError.ApiError(400, "InvalidParameterValue", "bad value").promise();

            provider.instanceStatus(new InstanceId("i-gone"))
                    .await()
                    .onSuccess(info -> assertThat(info).isNull())
                    .onFailure(AwsComputeProviderTest::assertProvisionFailedError);
        }

        @Test
        void instanceStatus_serverError_staysProvisionFailed() {
            testClient.describeResponse = new AwsError.ApiError(500, "InternalError", "boom").promise();

            provider.instanceStatus(new InstanceId("i-gone"))
                    .await()
                    .onSuccess(info -> assertThat(info).isNull())
                    .onFailure(AwsComputeProviderTest::assertProvisionFailedError);
        }

        @Test
        void instanceStatus_existingInstance_returnsItsInfo() {
            testClient.describeResponse = Promise.success(TestAwsClient.describeResponseWith(List.of(runningInstance("i-here"))));

            provider.instanceStatus(new InstanceId("i-here"))
                    .await()
                    .onSuccess(info -> assertThat(info.status()).isEqualTo(InstanceStatus.RUNNING))
                    .onFailure(cause -> assertThat(cause).isNull());
        }

        private static void assertInstanceNotFound(Cause cause, String expectedId) {
            assertThat(cause).isInstanceOf(EnvironmentError.InstanceNotFound.class);
            assertThat(((EnvironmentError.InstanceNotFound) cause).instanceId().value()).isEqualTo(expectedId);
        }
    }

    @Nested
    class ListInstancesTests {

        @Test
        void listInstances_success_returnsMappedList() {
            testClient.describeResponse = Promise.success(
                TestAwsClient.describeResponseWith(List.of(
                    runningInstance("i-1"),
                    pendingInstance("i-2"))));

            provider.listInstances()
                    .await()
                    .onFailure(cause -> assertThat(cause).isNull())
                    .onSuccess(AwsComputeProviderTest::assertTwoInstanceList);
        }

        @Test
        void listInstances_empty_returnsEmptyList() {
            provider.listInstances()
                    .await()
                    .onFailure(cause -> assertThat(cause).isNull())
                    .onSuccess(instances -> assertThat(instances).isEmpty());
        }

        @Test
        void listInstances_failure_mapsToEnvironmentError() {
            testClient.describeResponse = new AwsError.ApiError(500, "InternalError", "Fail").promise();

            provider.listInstances()
                    .await()
                    .onSuccess(list -> assertThat(list).isNull())
                    .onFailure(AwsComputeProviderTest::assertListInstancesFailedError);
        }

        @Test
        void listInstances_withTagFilter_usesTagQuery() {
            testClient.describeResponse = Promise.success(
                TestAwsClient.describeResponseWith(List.of(
                    instanceWithTags("i-1", Map.of("env", "prod")))));

            provider.listInstances(Map.of("env", "prod"))
                    .await()
                    .onFailure(cause -> assertThat(cause).isNull())
                    .onSuccess(instances -> assertThat(instances).hasSize(1));

            assertThat(testClient.lastDescribeTagKey).isEqualTo("env");
            assertThat(testClient.lastDescribeTagValue).isEqualTo("prod");
        }

        /// The EC2 query takes one tag; the SPI contract is that EVERY tag of the filter must match. The
        /// canned response is the superset the single-tag query returns (matches `a` only, `b` only, and
        /// both), so whichever tag is queried first, only the instance carrying both may survive.
        @Test
        void listInstances_twoTagFilter_keepsOnlyInstancesMatchingAllTags_aThenB() {
            assertTwoTagFilterKeepsOnlyFullMatch(orderedFilter("a", "1", "b", "2"));
        }

        @Test
        void listInstances_twoTagFilter_keepsOnlyInstancesMatchingAllTags_bThenA() {
            assertTwoTagFilterKeepsOnlyFullMatch(orderedFilter("b", "2", "a", "1"));
        }

        @Test
        void listInstances_twoTagFilterWithNodeId_postFiltersOnTranslatedKey() {
            testClient.describeResponse = Promise.success(
                TestAwsClient.describeResponseWith(List.of(
                    instanceWithTags("i-both", Map.of("aether-node-id", "node-7", "role", "core", "unrelated", "x")),
                    instanceWithTags("i-wrong-role", Map.of("aether-node-id", "node-7", "role", "worker")))));

            provider.listInstances(orderedFilter("aether.node-id", "node-7", "role", "core"))
                    .await()
                    .onFailure(cause -> assertThat(cause).isNull())
                    .onSuccess(instances -> assertThat(instances).extracting(info -> info.id().value())
                                                                 .containsExactly("i-both"));
        }

        @Test
        void listInstances_emptyTagFilter_returnsEveryInstance() {
            testClient.describeResponse = Promise.success(
                TestAwsClient.describeResponseWith(List.of(
                    instanceWithTags("i-1", Map.of("a", "1")),
                    instanceWithTags("i-2", Map.of()))));

            provider.listInstances(Map.of())
                    .await()
                    .onFailure(cause -> assertThat(cause).isNull())
                    .onSuccess(instances -> assertThat(instances).hasSize(2));
        }

        private void assertTwoTagFilterKeepsOnlyFullMatch(Map<String, String> filter) {
            testClient.describeResponse = Promise.success(
                TestAwsClient.describeResponseWith(List.of(
                    instanceWithTags("i-only-a", Map.of("a", "1")),
                    instanceWithTags("i-both", Map.of("a", "1", "b", "2", "unrelated", "x")),
                    instanceWithTags("i-only-b", Map.of("b", "2")))));

            provider.listInstances(filter)
                    .await()
                    .onFailure(cause -> assertThat(cause).isNull())
                    .onSuccess(instances -> assertThat(instances).extracting(info -> info.id().value())
                                                                 .containsExactly("i-both"));
        }

        private static Map<String, String> orderedFilter(String k1, String v1, String k2, String v2) {
            var filter = new LinkedHashMap<String, String>();

            filter.put(k1, v1);
            filter.put(k2, v2);
            return filter;
        }

        /// #1049 — upper layers select a node's instance by the dotted `aether.node-id`, but this
        /// provider stamps `aether-node-id`. Untranslated, the EC2 filter matches nothing and an existing
        /// replacement reads as deleted to the auto-heal in-flight tracker.
        @Test
        void listInstances_nodeIdTag_translatesToStampedTagKey() {
            testClient.describeResponse = Promise.success(TestAwsClient.describeResponseWith(List.of()));

            provider.listInstances(Map.of("aether.node-id", "node-7"))
                    .await()
                    .onFailure(cause -> assertThat(cause).isNull());

            assertThat(testClient.lastDescribeTagKey).isEqualTo("aether-node-id");
            assertThat(testClient.lastDescribeTagValue).isEqualTo("node-7");
        }
    }

    @Nested
    class ApplyTagsTests {

        @Test
        void applyTags_success_createsTags() {
            var tags = Map.of("env", "prod", "team", "aether");

            provider.applyTags(new InstanceId("i-abc123"), tags)
                    .await()
                    .onFailure(cause -> assertThat(cause).isNull())
                    .onSuccess(unit -> assertThat(unit).isNotNull());

            assertThat(testClient.lastTagResourceIds).containsExactly("i-abc123");
            assertThat(testClient.lastTags).isEqualTo(tags);
        }
    }

    @Nested
    class StatusMappingTests {

        @Test
        void mapStatus_pending_returnsProvisioning() {
            assertThat(AwsComputeProvider.mapStatus("pending")).isEqualTo(InstanceStatus.PROVISIONING);
        }

        @Test
        void mapStatus_running_returnsRunning() {
            assertThat(AwsComputeProvider.mapStatus("running")).isEqualTo(InstanceStatus.RUNNING);
        }

        @Test
        void mapStatus_stopping_returnsStopping() {
            assertThat(AwsComputeProvider.mapStatus("stopping")).isEqualTo(InstanceStatus.STOPPING);
        }

        @Test
        void mapStatus_stopped_returnsStopping() {
            assertThat(AwsComputeProvider.mapStatus("stopped")).isEqualTo(InstanceStatus.STOPPING);
        }

        @Test
        void mapStatus_shuttingDown_returnsStopping() {
            assertThat(AwsComputeProvider.mapStatus("shutting-down")).isEqualTo(InstanceStatus.STOPPING);
        }

        @Test
        void mapStatus_terminated_returnsTerminated() {
            assertThat(AwsComputeProvider.mapStatus("terminated")).isEqualTo(InstanceStatus.TERMINATED);
        }

        /// #1049 — exhaustive over EC2's documented `InstanceStateName` enum (API reference, InstanceState:
        /// pending, running, shutting-down, terminated, stopping, stopped), plus one undocumented value, which
        /// must never read as terminated.
        @Test
        void mapStatus_everyDocumentedState_andAnUnrecognisedOne_mapExhaustively() {
            var expected = Map.ofEntries(Map.entry("pending", InstanceStatus.PROVISIONING),
                                         Map.entry("running", InstanceStatus.RUNNING),
                                         Map.entry("shutting-down", InstanceStatus.STOPPING),
                                         Map.entry("terminated", InstanceStatus.TERMINATED),
                                         Map.entry("stopping", InstanceStatus.STOPPING),
                                         Map.entry("stopped", InstanceStatus.STOPPING),
                                         Map.entry("a-state-ec2-adds-later", InstanceStatus.UNKNOWN));

            assertThat(expected).hasSize(7);
            expected.forEach((state, mapped) -> assertThat(AwsComputeProvider.mapStatus(state)).as(state).isEqualTo(mapped));
        }

        /// #3413 P8a (R8 provider side) — `poweredOff` is set only for EC2's `terminated`: during
        /// `shutting-down` the guest OS, and so the JVM, may still run.
        @Test
        void toInstanceInfo_poweredOff_onlyForTerminated_notShuttingDown() {
            var expected = Map.ofEntries(Map.entry("pending", false),
                                         Map.entry("running", false),
                                         Map.entry("shutting-down", false),
                                         Map.entry("terminated", true),
                                         Map.entry("stopping", false),
                                         Map.entry("stopped", false),
                                         Map.entry("a-state-ec2-adds-later", false));

            assertThat(expected).hasSize(7);
            expected.forEach((state, poweredOff) -> assertThat(AwsComputeProvider.toInstanceInfo(instanceIn(state)).poweredOff()).as(state)
                                                                                                                                .isEqualTo(poweredOff));
        }

        @Test
        void toInstanceInfo_shuttingDown_isStoppingAndNotPoweredOff() {
            var info = AwsComputeProvider.toInstanceInfo(instanceIn("shutting-down"));

            assertThat(info.status()).isEqualTo(InstanceStatus.STOPPING);
            assertThat(info.poweredOff()).isFalse();
        }

        /// #4478: the guest of a machine in `shutting-down` may still run, so neither read a capacity release stands on (the listing, the read by id)
        /// may say TERMINATED before EC2 does.
        @Test
        void aMachineShuttingDown_isStoppingInTheListingAndById_andTerminatedOnlyWhenEc2SaysSo() {
            for (var expected : List.of(Map.entry("shutting-down", InstanceStatus.STOPPING), Map.entry("terminated", InstanceStatus.TERMINATED))) {
                testClient.describeResponse = Promise.success(TestAwsClient.describeResponseWith(List.of(instanceIn(expected.getKey()))));

                assertThat(provider.instanceStatus(new InstanceId("i-1")).await().unwrap().status()).as("by id, %s", expected.getKey())
                                                                                                    .isEqualTo(expected.getValue());
                assertThat(provider.listInstances().await().unwrap()).as("listed, %s", expected.getKey())
                                                                     .extracting(InstanceInfo::status)
                                                                     .containsExactly(expected.getValue());
            }
        }

        private static Instance instanceIn(String state) {
            return new Instance("i-1", "t3.medium", "ami-1", "10.0.0.1", "1.2.3.4",
                                new Instance.InstanceState(state, 0), null,
                                new Instance.Placement("eu-west-1b"));
        }
    }

    @Nested
    class AddressCollectionTests {

        @Test
        void collectAddresses_withPublicAndPrivate_returnsBoth() {
            var instance = instanceWithAddresses("1.2.3.4", "10.0.0.1");
            var addresses = AwsComputeProvider.collectAddresses(instance);

            assertThat(addresses).containsExactly("1.2.3.4", "10.0.0.1");
        }

        @Test
        void collectAddresses_publicOnly_returnsPublic() {
            var instance = instanceWithAddresses("1.2.3.4", null);
            var addresses = AwsComputeProvider.collectAddresses(instance);

            assertThat(addresses).containsExactly("1.2.3.4");
        }

        @Test
        void collectAddresses_noAddresses_returnsEmpty() {
            var instance = instanceWithAddresses(null, null);
            var addresses = AwsComputeProvider.collectAddresses(instance);

            assertThat(addresses).isEmpty();
        }
    }

    @Nested
    class TagExtractionTests {

        @Test
        void extractTags_withTags_returnsMap() {
            var instance = instanceWithTags("i-1", Map.of("env", "prod", "team", "aether"));
            var tags = AwsComputeProvider.extractTags(instance);

            assertThat(tags).containsEntry("env", "prod");
            assertThat(tags).containsEntry("team", "aether");
        }

        @Test
        void extractTags_noTags_returnsEmptyMap() {
            var instance = runningInstance("i-1");
            var tags = AwsComputeProvider.extractTags(instance);

            assertThat(tags).isEmpty();
        }
    }

    @Nested
    class EnvironmentIntegrationTests {

        @Test
        void compute_returnsProvider() {
            var integration = AwsEnvironmentIntegration.awsEnvironmentIntegration(testClient, CONFIG).unwrap();

            assertThat(integration.compute().isPresent()).isTrue();
        }

        @Test
        void secrets_returnsProvider() {
            var integration = AwsEnvironmentIntegration.awsEnvironmentIntegration(testClient, CONFIG).unwrap();

            assertThat(integration.secrets().isPresent()).isTrue();
        }

        @Test
        void discovery_presentWhenClusterNameSet() {
            var configWithDiscovery = CONFIG.withDiscovery(clusterName("my-cluster").unwrap());
            var integration = AwsEnvironmentIntegration.awsEnvironmentIntegration(testClient, configWithDiscovery).unwrap();

            assertThat(integration.discovery().isPresent()).isTrue();
        }

        @Test
        void discovery_emptyWhenNoClusterName() {
            var integration = AwsEnvironmentIntegration.awsEnvironmentIntegration(testClient, CONFIG).unwrap();

            assertThat(integration.discovery().isPresent()).isFalse();
        }

        @Test
        void loadBalancer_presentWhenConfigured() {
            var lbConfig = AwsEnvironmentConfig.AwsLbConfig.awsLbConfig("arn:aws:elasticloadbalancing:us-east-1:123:targetgroup/my-tg/abc").unwrap();
            var configWithLb = AwsEnvironmentConfig.awsEnvironmentConfig(
                CONFIG.awsConfig(), CONFIG.amiId(), CONFIG.instanceType(),
                CONFIG.keyName(), CONFIG.securityGroupIds(), CONFIG.subnetId(),
                CONFIG.userData(), lbConfig).unwrap();
            var integration = AwsEnvironmentIntegration.awsEnvironmentIntegration(testClient, configWithLb).unwrap();

            assertThat(integration.loadBalancer().isPresent()).isTrue();
        }

        @Test
        void loadBalancer_emptyWhenNotConfigured() {
            var integration = AwsEnvironmentIntegration.awsEnvironmentIntegration(testClient, CONFIG).unwrap();

            assertThat(integration.loadBalancer().isPresent()).isFalse();
        }
    }

    // --- Assertion helpers ---

    private static void assertProvisionedInstanceInfo(org.pragmatica.aether.environment.InstanceInfo info) {
        assertThat(info.id().value()).isEqualTo("i-abc123");
        assertThat(info.status()).isEqualTo(InstanceStatus.RUNNING);
        assertThat(info.type()).isEqualTo(InstanceType.ON_DEMAND);
    }

    private static void assertProvisionFailedError(Cause cause) {
        assertThat(cause).isInstanceOf(EnvironmentError.ProvisionFailed.class);
    }

    private static void assertCapacityUnavailable(Cause cause) {
        assertThat(cause).isInstanceOf(EnvironmentError.CapacityUnavailable.class);
    }

    private static void assertTerminateFailedError(Cause cause) {
        assertThat(cause).isInstanceOf(EnvironmentError.TerminateFailed.class);
    }

    private static void assertListInstancesFailedError(Cause cause) {
        assertThat(cause).isInstanceOf(EnvironmentError.ListInstancesFailed.class);
    }

    private static void assertTwoInstanceList(java.util.List<org.pragmatica.aether.environment.InstanceInfo> instances) {
        assertThat(instances).hasSize(2);
        assertThat(instances.get(0).id().value()).isEqualTo("i-1");
        assertThat(instances.get(0).status()).isEqualTo(InstanceStatus.RUNNING);
        assertThat(instances.get(1).id().value()).isEqualTo("i-2");
        assertThat(instances.get(1).status()).isEqualTo(InstanceStatus.PROVISIONING);
    }

    // --- Instance factory helpers ---

    static Instance runningInstance(String instanceId) {
        return new Instance(instanceId, "t3.medium", "ami-12345",
                            "10.0.0.1", "1.2.3.4",
                            new Instance.InstanceState("running", 16),
                            null, null);
    }

    static Instance pendingInstance(String instanceId) {
        return new Instance(instanceId, "t3.medium", "ami-12345",
                            "10.0.0.2", null,
                            new Instance.InstanceState("pending", 0),
                            null, null);
    }

    static Instance terminatedInstance(String instanceId) {
        return new Instance(instanceId, "t3.medium", "ami-12345",
                            "10.0.0.3", null,
                            new Instance.InstanceState("terminated", 48),
                            null, null);
    }

    static Instance instanceWithAddresses(String publicIp, String privateIp) {
        return new Instance("i-test", "t3.medium", "ami-12345",
                            privateIp, publicIp,
                            new Instance.InstanceState("running", 16),
                            null, null);
    }

    static Instance instanceWithTags(String instanceId, Map<String, String> tags) {
        var tagItems = tags.entrySet()
                           .stream()
                           .map(e -> new Instance.Tag(e.getKey(), e.getValue()))
                           .toList();
        return new Instance(instanceId, "t3.medium", "ami-12345",
                            "10.0.0.1", "1.2.3.4",
                            new Instance.InstanceState("running", 16),
                            new Instance.TagSet(tagItems), null);
    }
}
