// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.node;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;

import org.pragmatica.aether.artifact.Artifact;
import org.pragmatica.aether.endpoint.EndpointRegistry;
import org.pragmatica.aether.endpoint.TopicSubscriptionRegistry;
import org.pragmatica.aether.invoke.InvocationHandler;
import org.pragmatica.aether.invoke.ScheduledTaskManager;
import org.pragmatica.aether.invoke.ScheduledTaskRegistry;
import org.pragmatica.aether.invoke.SliceInvoker;
import org.pragmatica.aether.invoke.TopicPublisher;
import org.pragmatica.aether.slice.DefaultSliceBridge;
import org.pragmatica.aether.slice.ExecutionMode;
import org.pragmatica.aether.slice.MethodName;
import org.pragmatica.aether.slice.SliceMethod;
import org.pragmatica.aether.slice.kvstore.AetherKey.EndpointKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.ScheduledTaskKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.TopicSubscriptionKey;
import org.pragmatica.aether.slice.kvstore.AetherValue.EndpointValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.ScheduledTaskValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.TopicSubscriptionValue;
import org.pragmatica.aether.slice.resource.ResourceAddress;
import org.pragmatica.aether.update.DeploymentManager;
import org.pragmatica.aether.update.VersionRouting;
import org.pragmatica.cluster.state.kvstore.KVCommand;
import org.pragmatica.cluster.state.kvstore.KVStoreNotification.ValuePut;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.leader.LeaderManager;
import org.pragmatica.consensus.leader.LeaderNotification;
import org.pragmatica.consensus.net.ClusterNetwork;
import org.pragmatica.consensus.topology.ClusterStateNotification;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.type.TypeToken;
import org.pragmatica.serialization.FrameworkCodecs;
import org.pragmatica.serialization.SliceCodec;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.fail;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;


/// While two versions of one blueprint run side by side, a scheduled task and an ephemeral topic message must
/// run on exactly one of them: the old version while the new version's weight is below 100, the new one at 100.
///
/// Real: the scheduled task manager and registry, the topic publisher and subscription registry, the slice
/// invoker, invocation handler, endpoint registry and slice bridges. Faked: the network (one node hosts
/// everything), the deployment manager's rollout answer, leadership and quorum notifications, and the
/// key-value rows, which are fed straight to the registries. Scheduler claims are held in memory.
///
/// Each rollout case has a control with the same wiring and weight but only the selected version deployed.
class RolloutScheduleAndTopicVersionTest {
    private static final Artifact OLD = Artifact.artifact("org.example:orders:1.0.0").unwrap();
    private static final Artifact NEW = Artifact.artifact("org.example:orders:1.1.0").unwrap();
    private static final NodeId SELF = NodeId.nodeId("node-1").unwrap();
    private static final MethodName ON_TICK = MethodName.methodName("onTick").unwrap();
    private static final MethodName ON_PLACED = MethodName.methodName("onPlaced").unwrap();
    private static final String TOPIC_ADDRESS = "org.example:order-events:1.0.0";

    private static final List<String> MESSAGES = IntStream.range(0, 5).mapToObj(index -> "order-" + index).toList();

    enum Stage {
        BELOW_FULL(VersionRouting.versionRouting(1, 1).unwrap(),
                   OLD),
        FULL(VersionRouting.ALL_NEW, NEW);
        private final VersionRouting routing;
        private final Artifact selected;
        Stage(VersionRouting routing, Artifact selected) {
            this.routing = routing;
            this.selected = selected;
        }
    }

    private record Handled(Artifact version, String message) {}

    private final SliceCodec codec = SliceCodec.sliceCodec(FrameworkCodecs.frameworkCodecs(), List.of());
    private final List<Artifact> ticks = new CopyOnWriteArrayList<>();
    private final List<Handled> handled = new CopyOnWriteArrayList<>();
    private InvocationHandler handler;
    private EndpointRegistry endpoints;
    private DeploymentManager deploymentManager;
    private Option<SliceInvoker> invoker = Option.none();
    private Option<ScheduledTaskManager> scheduler = Option.none();

    @BeforeEach
    void setUp() {
        handler = InvocationHandler.invocationHandler(SELF, mock(ClusterNetwork.class));
        endpoints = EndpointRegistry.endpointRegistry();
        deploymentManager = mock(DeploymentManager.class);
    }

    @AfterEach
    void tearDown() {
        scheduler.onPresent(ScheduledTaskManager::stop);
        invoker.onPresent(running -> running.stop()
                                            .await());
    }

    @ParameterizedTest
    @EnumSource(Stage.class)
    void scheduledTask_firesOnlyOnTheSelectedVersion_whileBothVersionsRun(Stage stage) throws InterruptedException {
        runSchedule(stage, List.of(OLD, NEW));
        assertThat(ticks).as("versions the scheduled task fired on, stage %s", stage).containsOnly(stage.selected);
    }

    @ParameterizedTest
    @EnumSource(Stage.class)
    void control_scheduledTaskFires_whenOnlyTheSelectedVersionRuns(Stage stage) throws InterruptedException {
        runSchedule(stage, List.of(stage.selected));
        assertThat(ticks).hasSizeGreaterThanOrEqualTo(2).containsOnly(stage.selected);
    }

    @ParameterizedTest
    @EnumSource(Stage.class)
    void topicMessage_isHandledOnceByTheSelectedVersion_whileBothVersionsRun(Stage stage) {
        publishMessages(stage, List.of(OLD, NEW));
        assertThat(handled).as("deliveries, stage %s", stage)
                  .containsExactlyInAnyOrderElementsOf(oncePerMessage(stage.selected));
    }

    @ParameterizedTest
    @EnumSource(Stage.class)
    void control_topicMessageIsHandledOnce_whenOnlyTheSelectedVersionRuns(Stage stage) {
        publishMessages(stage, List.of(stage.selected));
        assertThat(handled).containsExactlyInAnyOrderElementsOf(oncePerMessage(stage.selected));
    }

    private static List<Handled> oncePerMessage(Artifact version) {
        return MESSAGES.stream()
                       .map(message -> new Handled(version, message))
                       .toList();
    }

    /// Runs a one-second SINGLE task declared by every given version until the stage's selected version has
    /// fired twice, so every other armed timer of the same period has had its turn too.
    private void runSchedule(Stage stage, List<Artifact> versions) throws InterruptedException {
        var running = startInvoker(stage);
        var registry = ScheduledTaskRegistry.scheduledTaskRegistry();
        var leaderManager = mock(LeaderManager.class);

        when(leaderManager.isLeader()).thenReturn(true);
        when(leaderManager.leader()).thenReturn(Option.some(SELF));
        when(leaderManager.currentLeaderEpoch()).thenReturn(Option.none());
        versions.forEach(version -> deploy(version, scheduledMethod(version)));
        var manager = ScheduledTaskManager.scheduledTaskManager(registry,
                                                                running,
                                                                SELF,
                                                                _ -> {},
                                                                _ -> Option.none(),
                                                                leaderManager);

        scheduler = Option.some(manager);
        versions.forEach(version -> declareTask(registry, version));
        manager.onLeaderChange(LeaderNotification.leaderChange(Option.some(SELF), true));
        manager.onQuorumStateChange(ClusterStateNotification.active());
        var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);

        while (ticks.stream().filter(stage.selected::equals).count() < 2 && System.nanoTime() < deadline) {
            Thread.sleep(50);
        }

        manager.stop();
        assertThat(ticks).as("the selected version fired at least twice (setup)")
                  .filteredOn(stage.selected::equals)
                  .hasSizeGreaterThanOrEqualTo(2);
    }

    private void publishMessages(Stage stage, List<Artifact> versions) {
        var running = startInvoker(stage);
        var topics = TopicSubscriptionRegistry.topicSubscriptionRegistry();

        versions.forEach(version -> deploy(version, subscriberMethod(version)));
        versions.forEach(version -> subscribe(topics, version));
        var publisher = TopicPublisher.<String> topicPublisher("order-events",
                                                               TOPIC_ADDRESS,
                                                               "org.example:checkout:1.0.0",
                                                               topics,
                                                               running,
                                                               Option.none());

        MESSAGES.forEach(message -> publisher.publish(message)
                                             .await()
                                             .onFailure(cause -> fail(cause.message())));
    }

    private SliceInvoker startInvoker(Stage stage) {
        when(deploymentManager.activeRouting(any())).thenReturn(Option.some(new DeploymentManager.ActiveRouting(stage.routing,
                                                                                                                OLD.version(),
                                                                                                                NEW.version())));
        var created = SliceInvoker.sliceInvoker(SELF,
                                                mock(ClusterNetwork.class),
                                                endpoints,
                                                handler,
                                                codec,
                                                codec,
                                                deploymentManager);

        invoker = Option.some(created);

        return created;
    }

    private void deploy(Artifact version, SliceMethod<?, ?> method) {
        handler.registerSlice(version,
                              DefaultSliceBridge.defaultSliceBridge(version, () -> List.of(method), codec));
        var key = new EndpointKey(version, method.name(), 0);

        endpoints.registerEndpoint(key, EndpointValue.endpointValue(SELF));
    }

    private SliceMethod<Unit, Unit> scheduledMethod(Artifact version) {
        return new SliceMethod<>(ON_TICK, _ -> recordTick(version), new TypeToken<Unit>() {}, new TypeToken<Unit>() {});
    }

    private Promise<Unit> recordTick(Artifact version) {
        ticks.add(version);

        return Promise.unitPromise();
    }

    private SliceMethod<Unit, String> subscriberMethod(Artifact version) {
        return new SliceMethod<>(ON_PLACED,
                                 message -> recordMessage(version, message),
                                 new TypeToken<Unit>() {},
                                 new TypeToken<String>() {});
    }

    private Promise<Unit> recordMessage(Artifact version, String message) {
        handled.add(new Handled(version, message));

        return Promise.unitPromise();
    }

    private static void declareTask(ScheduledTaskRegistry registry, Artifact version) {
        var key = ScheduledTaskKey.scheduledTaskKey("cache", version, ON_TICK);
        var value = ScheduledTaskValue.intervalTask(SELF, "1s", ExecutionMode.SINGLE);

        registry.onScheduledTaskPut(new ValuePut<>(new KVCommand.Put<>(key, value), Option.none()));
    }

    private static void subscribe(TopicSubscriptionRegistry topics, Artifact version) {
        var key = TopicSubscriptionKey.topicSubscriptionKey(ResourceAddress.resourceAddress(TOPIC_ADDRESS).unwrap(),
                                                            version,
                                                            ON_PLACED,
                                                            SELF);

        topics.onSubscriptionPut(new ValuePut<>(new KVCommand.Put<>(key,
                                                                    TopicSubscriptionValue.topicSubscriptionValue(SELF)),
                                                Option.none()));
    }
}
