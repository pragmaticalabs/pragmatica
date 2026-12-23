// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.invoke;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;

import org.pragmatica.aether.artifact.Artifact;
import org.pragmatica.aether.artifact.ArtifactBase;
import org.pragmatica.aether.endpoint.EndpointRegistry;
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
/// The registry splits traffic only when each version has at least as many instances as its percentage; below that it
/// sends every call to the old version, and a call naming the old version would pass for that reason alone. The
/// half-shifted tests therefore register 50 instances of each version (all on that version's node) and make one full
/// weighted cycle of calls.
class SliceInvokerCallerVersionTest {
    private static final NodeId SELF = new NodeId("caller-node");
    private static final NodeId OLD_NODE = new NodeId("old-version-node");
    private static final NodeId NEW_NODE = new NodeId("new-version-node");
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

    private void assertFireAndForgetRunsOldVersion(int calls) throws InterruptedException {
        oldVersionRuns = new CountDownLatch(calls);
        var reported = IntStream.range(0, calls)
                                .mapToObj(i -> invoker.invoke(OLD, METHOD, "request-" + i)
                                                      .await()
                                                      .fold(cause -> "FAILED: " + cause.message(),
                                                            _ -> "success"))
                                .toList();
        var _ = oldVersionRuns.await(TIMEOUT_MS, TimeUnit.MILLISECONDS);

        assertThat(executed).as("versions that ran for %s calls naming %s; the caller was told %s", calls, OLD, reported)
                  .containsOnly(OLD)
                  .hasSize(calls);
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
        node(OLD_NODE).registerSlice(OLD, new VersionBridge(OLD));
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

    private void shiftHalfTheTraffic() {
        var _ = manager.promote(deployment.deploymentId()).unwrap();

        assertNewVersionShare(50);
        assertRegistrySplitsTraffic();
    }

    /// Setup check: one weighted cycle of the registry's own pick reaches both nodes.
    private void assertRegistrySplitsTraffic() {
        var routing = manager.activeRouting(BASE).unwrap().routing();
        var picked = IntStream.range(0, SPLIT_CALLS)
                              .mapToObj(_ -> registry.selectEndpointWithRouting(BASE,
                                                                                METHOD,
                                                                                routing,
                                                                                OLD.version(),
                                                                                NEW.version())
                                                     .unwrap()
                                                     .nodeId())
                              .toList();

        assertThat(picked).contains(OLD_NODE, NEW_NODE);
    }

    private void assertNewVersionShare(int percent) {
        assertThat(manager.activeRouting(BASE).map(active -> active.routing()
                                                                   .newVersionPercentage())).isEqualTo(Option.some((double) percent));
    }

    /// Hands each invocation message to the node it is addressed to.
    private static final class RoutingNetwork extends StubClusterNetwork {
        private final Map<NodeId, InvocationHandler> nodes = new ConcurrentHashMap<>();
        private SliceInvoker invoker;

        @Override
        public <M extends ProtocolMessage> Promise<WriteOutcome> send(NodeId nodeId, M message) {
            if (message instanceof InvokeRequest request) {
                nodes.get(nodeId).onInvokeRequest(request);
            }

            if (message instanceof InvokeResponse response) {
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
