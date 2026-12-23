// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.invoke;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;

import org.pragmatica.aether.artifact.Artifact;
import org.pragmatica.aether.artifact.ArtifactBase;
import org.pragmatica.aether.endpoint.EndpointRegistry;
import org.pragmatica.aether.endpoint.EndpointRegistry.Endpoint;
import org.pragmatica.aether.invoke.InvocationMessage.InvokeRequest;
import org.pragmatica.aether.invoke.InvocationMessage.InvokeResponse;
import org.pragmatica.aether.slice.MethodName;
import org.pragmatica.aether.slice.SliceBridge;
import org.pragmatica.aether.slice.kvstore.AetherKey.EndpointKey;
import org.pragmatica.aether.slice.kvstore.AetherValue.EndpointValue;
import org.pragmatica.aether.update.CanaryAnalysisConfig;
import org.pragmatica.aether.update.CanaryStage;
import org.pragmatica.aether.update.CleanupPolicy;
import org.pragmatica.aether.update.Deployment;
import org.pragmatica.aether.update.DeploymentManager;
import org.pragmatica.aether.update.DeploymentState;
import org.pragmatica.aether.update.DeploymentStrategy;
import org.pragmatica.aether.update.HealthThresholds;
import org.pragmatica.aether.update.RolloutFixture;
import org.pragmatica.aether.update.StrategyConfig;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.ProtocolMessage;
import org.pragmatica.consensus.net.WriteOutcome;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.type.TypeToken;
import org.pragmatica.serialization.FrameworkCodecs;
import org.pragmatica.serialization.SliceCodec;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;


/// A call that names a slice version runs that version, or says it did not: while a rollout shifts traffic of the slice,
/// a caller's request is not handed to a node that hosts only the other version.
///
/// Faked: the network (a request is handed to the target node's `InvocationHandler`, a response back to the invoker),
/// consensus (see [RolloutFixture]) and the slice bridges (strings as UTF-8; each answers with its own artifact and
/// records that it ran). The invoker, endpoint registry, invocation handlers and deployment manager are production ones,
/// and the traffic weights are set by the manager's own `start` and `promote`.
///
/// Topology: the invoker's node hosts only the calling slice; one node hosts only the old version, another only the new.
///
/// An internal call reaches only an endpoint registered for exactly the artifact it names, through every entry:
/// request/response, fire-and-forget, awaiting completion, key-routed and re-routed. An active rollout does not move it.
///
/// The half-shifted tests register 50 instances of each version (all on that version's node): the registry's traffic
/// split needs at least as many instances as the percentage, so with fewer a selection that honoured the split would
/// still send every call to the old version and these tests could not tell it from an exact one.
class SliceInvokerCallerVersionTest {
    private static final NodeId SELF = new NodeId("caller-node");
    private static final NodeId OLD_NODE = new NodeId("old-version-node");
    private static final NodeId NEW_NODE = new NodeId("new-version-node");
    private static final NodeId SPARE_NODE = new NodeId("second-old-version-node");
    private static final String NO_ENDPOINT = "FAILED: No endpoint found for slice/method";
    private static final String NOT_HOSTED = "Slice not found: org.example:routed-slice:1.0.0";
    private static final ArtifactBase BASE = ArtifactBase.artifactBase("org.example:routed-slice").unwrap();
    private static final Artifact OLD = Artifact.artifact("org.example:routed-slice:1.0.0").unwrap();
    private static final Artifact NEW = Artifact.artifact("org.example:routed-slice:2.0.0").unwrap();
    private static final Artifact CALLER = Artifact.artifact("org.example:caller-slice:1.0.0").unwrap();
    private static final String BLUEPRINT = "org.example:routed-app:2.0.0";
    private static final MethodName METHOD = MethodName.methodName("handle").unwrap();
    private static final long TIMEOUT_MS = 2_000L;
    private static final long CLEANUP_INTERVAL_MS = 60_000L;
    private static final int CALLS = 6;
    private static final int SPLIT_INSTANCES = 50;
    private static final int SPLIT_CALLS = 100;

    private final RoutingNetwork network = new RoutingNetwork();
    private final EndpointRegistry registry = EndpointRegistry.endpointRegistry();
    private final List<Artifact> executed = new CopyOnWriteArrayList<>();
    private volatile CountDownLatch oldVersionRuns = new CountDownLatch(CALLS);
    private InvocationHandler oldNodeHandler;
    private DeploymentManager manager;
    private Deployment deployment;
    private SliceInvoker invoker;

    @AfterEach
    void tearDown() {
        if (invoker != null) {
            invoker.stop().await();
        }
    }

    @Test
    void requestResponse_isAnsweredByTheNamedVersion_withoutRollout() {
        startCluster();
        assertThat(requestResponseOutcomes(OLD, CALLS)).containsOnly(answeredBy(OLD)).hasSize(CALLS);
    }

    @Test
    void requestResponse_isAnsweredByTheNamedVersion_whenRolloutHasShiftedNoTraffic() {
        startCluster();
        startRollout();
        assertNewVersionShare(0);
        assertThat(requestResponseOutcomes(OLD, CALLS)).containsOnly(answeredBy(OLD)).hasSize(CALLS);
    }

    @Test
    void requestResponse_isAnsweredByTheNamedVersion_whenHalfTheTrafficIsShifted() {
        startCluster(SPLIT_INSTANCES);
        startRollout();
        shiftHalfTheTraffic();
        assertThat(requestResponseOutcomes(OLD, SPLIT_CALLS)).containsOnly(answeredBy(OLD)).hasSize(SPLIT_CALLS);
    }

    /// The promote that reaches `PROMOTING` stores 1:0 (#4378). A caller that names the old version is still answered.
    @Test
    void requestResponse_isAnsweredByTheNamedVersion_whenPromotingWithAllTrafficShifted() {
        startCluster(SPLIT_INSTANCES);
        startRollout();
        shiftHalfTheTraffic();
        promoteToAllTraffic();
        assertThat(requestResponseOutcomes(OLD, CALLS)).containsOnly(answeredBy(OLD)).hasSize(CALLS);
    }

    @Test
    void requestResponse_isAnsweredByTheNamedNewVersion_whenRolloutHasShiftedNoTraffic() {
        startCluster();
        startRollout();
        assertNewVersionShare(0);
        assertThat(requestResponseOutcomes(NEW, CALLS)).containsOnly(answeredBy(NEW)).hasSize(CALLS);
    }

    @Test
    void fireAndForget_runsTheNamedVersion_withoutRollout() throws InterruptedException {
        startCluster();
        assertFireAndForgetRunsOldVersion(CALLS);
    }

    @Test
    void fireAndForget_runsTheNamedVersion_whenHalfTheTrafficIsShifted() throws InterruptedException {
        startCluster(SPLIT_INSTANCES);
        startRollout();
        shiftHalfTheTraffic();
        assertFireAndForgetRunsOldVersion(SPLIT_CALLS);
    }

    @Test
    void awaitingCompletion_runsTheNamedVersion_whenHalfTheTrafficIsShifted() {
        startHalfShiftedCluster();
        assertThat(awaitingCompletionOutcomes(OLD, SPLIT_CALLS)).containsOnly("success");
        assertThat(executed).containsOnly(OLD).hasSize(SPLIT_CALLS);
    }

    @Test
    void keyRoutedCalls_runTheNamedVersion_whenTheKeyPointsAtTheOtherVersionsNode() throws InterruptedException {
        startHalfShiftedCluster();
        invoker.registerAffinityResolver(OLD, METHOD, _ -> Option.some(NEW_NODE));
        assertThat(requestResponseOutcomes(OLD, SPLIT_CALLS)).containsOnly(answeredBy(OLD));
        executed.clear();
        assertFireAndForgetRunsOldVersion(SPLIT_CALLS);
    }

    @Test
    void requestResponse_isReroutedToAnotherInstanceOfTheNamedVersion_whenTheTransportRefusesOne() {
        startHalfShiftedCluster();
        registerSpareOldInstances();
        network.refusing.add(OLD_NODE);
        assertThat(requestResponseOutcomes(OLD, SPLIT_CALLS)).containsOnly(answeredBy(OLD)).hasSize(SPLIT_CALLS);
        assertThat(executed).containsOnly(OLD);
    }

    @Test
    void requestResponse_failsWithTheRefusal_whenOnlyTheOtherVersionIsLeftToRerouteTo() {
        startHalfShiftedCluster();
        network.refusing.add(OLD_NODE);
        assertThat(requestResponseOutcomes(OLD, SPLIT_CALLS)).allSatisfy(outcome -> assertThat(outcome).contains("Transport refused the invocation request"));
        assertThat(executed).isEmpty();
    }

    @Test
    void everyCallForm_fails_whenTheNamedVersionHasNoInstanceYet() {
        startCluster();
        unregisterInstances(NEW, 1);
        startRollout();
        shiftHalfTheTrafficWithoutInstanceCheck();
        assertEveryCallFormFailsForLackOfAnEndpoint(NEW);
    }

    @Test
    void everyCallForm_fails_whenTheNamedVersionsInstancesWereJustRemoved() {
        startHalfShiftedCluster();
        unregisterInstances(OLD, SPLIT_INSTANCES);
        assertEveryCallFormFailsForLackOfAnEndpoint(OLD);
    }

    @Test
    void callerIsToldTheSliceIsNotFound_whenTheChosenNodeNoLongerHostsTheNamedVersion() {
        startCluster();
        oldNodeHandler.unregisterSlice(OLD);
        assertThat(requestResponseOutcomes(OLD, 1)).allSatisfy(outcome -> assertThat(outcome).contains(NOT_HOSTED));
        assertThat(awaitingCompletionOutcomes(OLD, 1)).allSatisfy(outcome -> assertThat(outcome).contains(NOT_HOSTED));
        assertThat(executed).isEmpty();
    }

    /// The hand-over of a fire-and-forget call is not acknowledged, so this caller learns nothing.
    @Test
    void fireAndForget_reportsSuccess_whenTheChosenNodeNoLongerHostsTheNamedVersion() {
        startCluster();
        oldNodeHandler.unregisterSlice(OLD);
        assertThat(fireAndForgetOutcomes(OLD, 1)).containsExactly("success");
        assertThat(network.delivered).containsExactly(OLD_NODE);
        assertThat(network.responses.get()).isZero();
        assertThat(executed).isEmpty();
    }

    private void assertEveryCallFormFailsForLackOfAnEndpoint(Artifact named) {
        assertThat(requestResponseOutcomes(named, CALLS)).containsOnly(NO_ENDPOINT);
        assertThat(fireAndForgetOutcomes(named, CALLS)).containsOnly(NO_ENDPOINT);
        assertThat(awaitingCompletionOutcomes(named, CALLS)).containsOnly(NO_ENDPOINT);
        assertThat(network.delivered).isEmpty();
        assertThat(executed).isEmpty();
    }

    private void assertFireAndForgetRunsOldVersion(int calls) throws InterruptedException {
        oldVersionRuns = new CountDownLatch(calls);
        var reported = fireAndForgetOutcomes(OLD, calls);
        var _ = oldVersionRuns.await(TIMEOUT_MS, TimeUnit.MILLISECONDS);

        assertThat(executed).as("versions that ran for %s calls naming %s; the caller was told %s", calls, OLD, reported)
                  .containsOnly(OLD)
                  .hasSize(calls);
    }

    private List<String> fireAndForgetOutcomes(Artifact named, int calls) {
        return IntStream.range(0, calls)
                        .mapToObj(i -> outcomeOf(invoker.invoke(named, METHOD, "request-" + i)))
                        .toList();
    }

    private List<String> awaitingCompletionOutcomes(Artifact named, int calls) {
        return IntStream.range(0, calls)
                        .mapToObj(i -> outcomeOf(invoker.invokeAwaitingCompletion(named, METHOD, "request-" + i)))
                        .toList();
    }

    private static String outcomeOf(Promise<Unit> call) {
        return call.await()
                   .fold(cause -> "FAILED: " + cause.message(),
                         _ -> "success");
    }

    private List<String> requestResponseOutcomes(Artifact named, int calls) {
        return IntStream.range(0, calls)
                        .mapToObj(i -> invoker.invoke(named,
                                                      METHOD,
                                                      "request-" + i,
                                                      new TypeToken<String>() {})
                                              .await()
                                              .fold(cause -> "FAILED: " + cause.message(),
                                                    value -> "answered by " + value))
                        .toList();
    }

    private static String answeredBy(Artifact artifact) {
        return "answered by " + artifact.asString();
    }

    private void startCluster() {
        startCluster(1);
    }

    private void startCluster(int instancesPerVersion) {
        manager = RolloutFixture.managerReadyToRollOut(BLUEPRINT, OLD, NEW);
        var callerHandler = node(SELF);

        callerHandler.registerSlice(CALLER, new CallerBridge());
        oldNodeHandler = node(OLD_NODE);
        oldNodeHandler.registerSlice(OLD, new VersionBridge(OLD));
        node(NEW_NODE).registerSlice(NEW, new VersionBridge(NEW));
        IntStream.range(0, instancesPerVersion).forEach(this::registerInstancePair);
        invoker = SliceInvoker.sliceInvoker(SELF,
                                            network,
                                            registry,
                                            callerHandler,
                                            new StubSerializer(),
                                            new StubDeserializer(),
                                            TIMEOUT_MS,
                                            CLEANUP_INTERVAL_MS,
                                            manager);
        network.invoker = invoker;
    }

    private void registerInstancePair(int instance) {
        registry.registerEndpoint(new EndpointKey(OLD, METHOD, instance), EndpointValue.endpointValue(OLD_NODE));
        registry.registerEndpoint(new EndpointKey(NEW, METHOD, instance), EndpointValue.endpointValue(NEW_NODE));
    }

    private void registerSpareOldInstances() {
        node(SPARE_NODE).registerSlice(OLD, new VersionBridge(OLD));
        IntStream.range(SPLIT_INSTANCES, 2 * SPLIT_INSTANCES).forEach(instance -> registry.registerEndpoint(new EndpointKey(OLD,
                                                                                                                            METHOD,
                                                                                                                            instance),
                                                                                                            EndpointValue.endpointValue(SPARE_NODE)));
    }

    private void unregisterInstances(Artifact artifact, int instances) {
        IntStream.range(0, instances).forEach(instance -> registry.unregisterEndpoint(new EndpointKey(artifact,
                                                                                                      METHOD,
                                                                                                      instance)));
        assertThat(registry.findEndpoints(artifact, METHOD)).isEmpty();
    }

    private InvocationHandler node(NodeId id) {
        var handler = InvocationHandler.invocationHandler(id, network);

        network.nodes.put(id, handler);

        return handler;
    }

    private void startRollout() {
        var stages = List.of(stage(1), stage(50), stage(100));

        deployment = manager.start(BLUEPRINT,
                                   NEW.version(),
                                   DeploymentStrategy.CANARY,
                                   new StrategyConfig.CanaryConfig(stages, CanaryAnalysisConfig.DEFAULT),
                                   HealthThresholds.DEFAULT,
                                   CleanupPolicy.GRACE_PERIOD,
                                   1)
                            .unwrap();
    }

    private static CanaryStage stage(int trafficPercent) {
        return CanaryStage.canaryStage(trafficPercent, 0).unwrap();
    }

    private void startHalfShiftedCluster() {
        startCluster(SPLIT_INSTANCES);
        startRollout();
        shiftHalfTheTraffic();
    }

    private void shiftHalfTheTraffic() {
        shiftHalfTheTrafficWithoutInstanceCheck();
        assertBothVersionsRegistered();
    }

    private void shiftHalfTheTrafficWithoutInstanceCheck() {
        var _ = manager.promote(deployment.deploymentId()).unwrap();

        assertNewVersionShare(50);
    }

    private void promoteToAllTraffic() {
        var promoted = manager.promote(deployment.deploymentId()).unwrap();

        assertThat(promoted.state()).isEqualTo(DeploymentState.PROMOTING);
        assertNewVersionShare(100);
    }

    /// Setup check: each version has its own instances, on its own node, when the calls are made.
    private void assertBothVersionsRegistered() {
        assertThat(registry.findEndpoints(OLD, METHOD)).extracting(Endpoint::nodeId).containsOnly(OLD_NODE);
        assertThat(registry.findEndpoints(NEW, METHOD)).extracting(Endpoint::nodeId).containsOnly(NEW_NODE);
    }

    private void assertNewVersionShare(int percent) {
        assertThat(manager.activeRouting(BASE).map(active -> active.routing()
                                                                   .newVersionPercentage())).isEqualTo(Option.some((double) percent));
    }

    /// Hands each invocation message to the node it is addressed to.
    private static final class RoutingNetwork extends StubClusterNetwork {
        private final Map<NodeId, InvocationHandler> nodes = new ConcurrentHashMap<>();
        private final Set<NodeId> refusing = ConcurrentHashMap.newKeySet();
        private final List<NodeId> delivered = new CopyOnWriteArrayList<>();
        private final AtomicInteger responses = new AtomicInteger();
        private SliceInvoker invoker;

        @Override
        public <M extends ProtocolMessage> Promise<WriteOutcome> send(NodeId nodeId, M message) {
            if (refusing.contains(nodeId)) {
                return Promise.success(new WriteOutcome.NoPeerState(nodeId));
            }

            if (message instanceof InvokeRequest request) {
                delivered.add(nodeId);
                nodes.get(nodeId).onInvokeRequest(request);
            }

            if (message instanceof InvokeResponse response) {
                responses.incrementAndGet();
                invoker.onInvokeResponse(response);
            }

            return Promise.success(new WriteOutcome.Sent(nodeId));
        }
    }

    /// A hosted version: answers with its own artifact and records that it ran.
    private final class VersionBridge extends TextBridge {
        private final Artifact hosted;

        private VersionBridge(Artifact hosted) {
            this.hosted = hosted;
        }

        @Override
        public Promise<byte[]> invoke(String methodName, byte[] input) {
            executed.add(hosted);
            if (hosted.equals(OLD)) {
                oldVersionRuns.countDown();
            }

            return Promise.success(hosted.asString().getBytes(StandardCharsets.UTF_8));
        }
    }

    /// The calling slice: its bridge is the one the invoker finds to encode the request and decode the response.
    private static final class CallerBridge extends TextBridge {
        @Override
        public Promise<byte[]> invoke(String methodName, byte[] input) {
            return Promise.promise();
        }

        @Override
        public Option<SliceCodec> sliceCodec() {
            return Option.some(FrameworkCodecs.frameworkCodecs());
        }
    }

    private abstract static class TextBridge implements SliceBridge {
        @Override
        public Promise<Unit> start() {
            return Promise.unitPromise();
        }

        @Override
        public Promise<Unit> stop() {
            return Promise.unitPromise();
        }

        @Override
        public Promise<byte[]> encode(Object input) {
            return Promise.success(input.toString().getBytes(StandardCharsets.UTF_8));
        }

        @Override
        public Promise<Object> decode(byte[] bytes) {
            return Promise.success(new String(bytes, StandardCharsets.UTF_8));
        }

        @Override
        public ClassLoader classLoader() {
            return SliceInvokerCallerVersionTest.class.getClassLoader();
        }

        @Override
        public List<String> methodNames() {
            return List.of(METHOD.name());
        }
    }
}
