// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.node.stream;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiConsumer;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import java.util.stream.IntStream;

import org.pragmatica.aether.artifact.Artifact;
import org.pragmatica.aether.endpoint.EndpointRegistry;
import org.pragmatica.aether.endpoint.TopicSubscriptionRegistry;
import org.pragmatica.aether.invoke.InvocationHandler;
import org.pragmatica.aether.invoke.SliceInvoker;
import org.pragmatica.aether.slice.DefaultSliceBridge;
import org.pragmatica.aether.slice.MethodName;
import org.pragmatica.aether.slice.RetentionPolicy;
import org.pragmatica.aether.slice.SliceMethod;
import org.pragmatica.aether.slice.SliceState;
import org.pragmatica.aether.slice.StreamConfig;
import org.pragmatica.aether.slice.StreamPublisher;
import org.pragmatica.aether.slice.generation.Epoch;
import org.pragmatica.aether.slice.kvstore.AetherKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.ConsumerAssignmentKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.StreamRegistrationKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.TopicSubscriptionKey;
import org.pragmatica.aether.slice.kvstore.AetherValue.ConsumerAssignmentValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.StreamRegistrationValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.TopicSubscriptionValue;
import org.pragmatica.aether.slice.resource.ResourceAddress;
import org.pragmatica.aether.slice.stream.PublishOutcome;
import org.pragmatica.aether.stream.DeadLetterHandler;
import org.pragmatica.aether.stream.StreamConsumerRuntime;
import org.pragmatica.aether.stream.StreamPartitionManager;
import org.pragmatica.aether.stream.topic.DurableTopicPublisher;
import org.pragmatica.aether.stream.topic.TopicCodecsStream;
import org.pragmatica.aether.stream.topic.TopicEventEnvelope;
import org.pragmatica.aether.update.DeploymentManager;
import org.pragmatica.aether.update.VersionRouting;
import org.pragmatica.cluster.state.kvstore.KVCommand;
import org.pragmatica.cluster.state.kvstore.KVStoreNotification.ValuePut;
import org.pragmatica.cluster.state.kvstore.KVStoreNotification.ValueRemove;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.net.ClusterNetwork;
import org.pragmatica.hlc.HlcClock;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.type.TypeToken;
import org.pragmatica.serialization.Deserializer;
import org.pragmatica.serialization.FrameworkCodecs;
import org.pragmatica.serialization.Serializer;
import org.pragmatica.serialization.SliceCodec;
import org.pragmatica.testing.PollUntil;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.fail;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;


/// Which version of one slice handles stream and durable-topic records while two versions run. The expected
/// behaviour: the old version handles every record while the new version's weight is below 100, and the new
/// version handles every record once the weight is 100.
///
/// REAL: the stream store, one consumer runtime and [StreamConsumerManager] per node, [SliceInvoker],
/// [InvocationHandler], [DefaultSliceBridge], the declaration registries and [DurableTopicPublisher].
/// FAKED: the cluster network, the rollout weight (a mocked [DeploymentManager]), leadership and partition
/// ownership (node-1), the assignment commit (queued and applied after each pair of passes), one stream store
/// shared by both nodes, no committed-cursor store, and the order of the declarations, which is forced so that
/// both orders are exercised.
class RolloutConsumerVersionTest {
    private static final Artifact OLD = Artifact.artifact("org.example:orders:1.0.0").unwrap();
    private static final Artifact NEW = Artifact.artifact("org.example:orders:1.1.0").unwrap();
    private static final NodeId NODE_1 = NodeId.nodeId("node-1").unwrap();
    private static final NodeId NODE_2 = NodeId.nodeId("node-2").unwrap();
    private static final MethodName ON_PLACED = MethodName.methodName("onPlaced").unwrap();
    private static final String TOPIC_ADDRESS = "org.example:order-events:1.0.0";
    private static final String GROUP = "orders-onPlaced";
    private static final List<String> RECORDS = List.of("r0", "r1", "r2", "r3");
    private static final Duration PASS_INTERVAL = Duration.ofMillis(300);
    private static final Duration CASE_DEADLINE = Duration.ofSeconds(8);
    private static final int SETTLE_PASSES = 3;

    enum Trigger {
        STREAM("orders-stream"),
        DURABLE_TOPIC("topic:" + TOPIC_ADDRESS);
        private final String streamName;
        Trigger(String streamName) {
            this.streamName = streamName;
        }
    }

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

    @ParameterizedTest
    @EnumSource(Trigger.class)
    void bothVersionsOnOneNode_everyRecordIsHandledByTheVersionTheRolloutSelects(Trigger trigger) throws Exception {
        var expected = new LinkedHashMap<String, String>();
        var actual = new LinkedHashMap<String, String>();

        for (var stage : Stage.values()) {
            for (var order : List.of(List.of(OLD, NEW), List.of(NEW, OLD))) {
                var name = stage + ", " + version(order.getFirst()) + " declared first";

                expected.put(name, handledOnlyBy(stage.selected));
                actual.put(name, run(trigger, stage, Map.of(OLD, NODE_1, NEW, NODE_1), order));
            }
        }

        assertThat(actual).containsExactlyEntriesOf(expected);
    }

    @ParameterizedTest
    @EnumSource(Trigger.class)
    void versionsOnDifferentNodes_everyRecordIsHandledByTheVersionTheRolloutSelects(Trigger trigger) throws Exception {
        var expected = new LinkedHashMap<String, String>();
        var actual = new LinkedHashMap<String, String>();

        for (var stage : Stage.values()) {
            for (var oldNode : List.of(NODE_1, NODE_2)) {
                var newNode = oldNode.equals(NODE_1)
                              ? NODE_2
                              : NODE_1;

                for (var order : List.of(List.of(OLD, NEW), List.of(NEW, OLD))) {
                    var name = stage + ", old on " + oldNode.id() + ", " + version(order.getFirst()) + " declared first";

                    expected.put(name, handledOnlyBy(stage.selected));
                    actual.put(name, run(trigger, stage, Map.of(OLD, oldNode, NEW, newNode), order));
                }
            }
        }

        assertThat(actual).containsExactlyEntriesOf(expected);
    }

    /// Control for the tests above: with a single version deployed the harness delivers every record to it, on
    /// the leader and on the other node.
    @ParameterizedTest
    @EnumSource(Trigger.class)
    void singleVersionOnEitherNode_handlesEveryRecord(Trigger trigger) throws Exception {
        var expected = new LinkedHashMap<String, String>();
        var actual = new LinkedHashMap<String, String>();

        for (var node : List.of(NODE_1, NODE_2)) {
            expected.put("old on " + node.id(), handledOnlyBy(OLD));
            actual.put("old on " + node.id(),
                       run(trigger, Stage.BELOW_FULL, Map.of(OLD, node), List.of(OLD)));
            expected.put("new on " + node.id(), handledOnlyBy(NEW));
            actual.put("new on " + node.id(),
                       run(trigger, Stage.FULL, Map.of(NEW, node), List.of(NEW)));
        }

        assertThat(actual).containsExactlyEntriesOf(expected);
    }

    private static String version(Artifact artifact) {
        return artifact.version()
                       .withQualifier();
    }

    private static String handledOnlyBy(Artifact artifact) {
        return outcome(Set.of(version(artifact)), List.of());
    }

    private static String outcome(Set<String> versions, List<String> unhandled) {
        return "handled by " + new TreeSet<>(versions) + ", unhandled " + unhandled;
    }

    private static String run(Trigger trigger,
                              Stage stage,
                              Map<Artifact, NodeId> hosting,
                              List<Artifact> declarationOrder) throws Exception {
        try (var cluster = new Cluster(trigger, stage, hosting, declarationOrder)) {
            cluster.publishAll();
            cluster.reconcileUntilHandled();

            return cluster.observed();
        }
    }

    private static final class Cluster implements AutoCloseable {
        private final Trigger trigger;
        private final Map<Artifact, NodeId> hosting;

        private final SliceCodec nodeCodec = SliceCodec.sliceCodec(FrameworkCodecs.frameworkCodecs(),
                                                                   TopicCodecsStream.CODECS);

        private final SliceCodec sliceCodec = SliceCodec.sliceCodec(FrameworkCodecs.frameworkCodecs(), List.of());

        private final Map<String, Set<String>> handled = new ConcurrentHashMap<>();
        private final Map<ConsumerAssignmentKey, ConsumerAssignmentValue> committed = new ConcurrentHashMap<>();
        private final List<KVCommand<AetherKey>> proposed = new CopyOnWriteArrayList<>();
        private final StreamPartitionManager partitions = StreamPartitionManager.streamPartitionManager();
        private final List<StreamConsumerRuntime> runtimes = new ArrayList<>();
        private final List<SliceInvoker> invokers = new ArrayList<>();
        private final List<StreamConsumerManager> managers = new ArrayList<>();

        private Cluster(Trigger trigger, Stage stage, Map<Artifact, NodeId> hosting, List<Artifact> declarationOrder) {
            this.trigger = trigger;
            this.hosting = hosting;
            partitions.createStream(StreamConfig.streamConfig(trigger.streamName,
                                                              1,
                                                              RetentionPolicy.retentionPolicy(10_000,
                                                                                              1024 * 1024,
                                                                                              600_000),
                                                              "earliest"))
                      .onFailure(cause -> fail(cause.message()));
            var registry = ordered(declarations(), declarationOrder);
            var topics = subscriptions();

            for (var node : List.of(NODE_1, NODE_2)) {
                managers.add(manager(node, stage, registry, topics, declarationOrder));
            }
        }

        private StreamConsumerRegistry declarations() {
            var registry = StreamConsumerRegistry.streamConsumerRegistry();

            if (trigger == Trigger.STREAM) {
                hosting.forEach((artifact, node) -> declare(registry, artifact, node));
            }

            return registry;
        }

        private void declare(StreamConsumerRegistry registry, Artifact artifact, NodeId node) {
            var key = StreamRegistrationKey.streamRegistrationKey(trigger.streamName, "orders", artifact, ON_PLACED);
            var value = StreamRegistrationValue.streamRegistrationValue(node, GROUP, false, "java.lang.String");

            registry.onStreamRegistrationPut(new ValuePut<>(new KVCommand.Put<>(key, value), Option.none()));
        }

        private TopicSubscriptionRegistry subscriptions() {
            var topics = TopicSubscriptionRegistry.topicSubscriptionRegistry();

            if (trigger == Trigger.DURABLE_TOPIC) {
                hosting.forEach((artifact, node) -> subscribe(topics, artifact, node));
            }

            return topics;
        }

        private static void subscribe(TopicSubscriptionRegistry topics, Artifact artifact, NodeId node) {
            var key = TopicSubscriptionKey.topicSubscriptionKey(ResourceAddress.resourceAddress(TOPIC_ADDRESS).unwrap(),
                                                                artifact,
                                                                ON_PLACED,
                                                                node);
            var value = TopicSubscriptionValue.topicSubscriptionValue(node);

            topics.onSubscriptionPut(new ValuePut<>(new KVCommand.Put<>(key, value), Option.none()));
        }

        private StreamConsumerManager manager(NodeId node,
                                              Stage stage,
                                              StreamConsumerRegistry registry,
                                              TopicSubscriptionRegistry topics,
                                              List<Artifact> declarationOrder) {
            var network = mock(ClusterNetwork.class);
            var handler = InvocationHandler.invocationHandler(node, network);

            hosting.forEach((artifact, host) -> {
                if (host.equals(node)) {
                    handler.registerSlice(artifact, bridge(artifact));
                }
            });
            var deployments = mock(DeploymentManager.class);
            var routing = new DeploymentManager.ActiveRouting(stage.routing, OLD.version(), NEW.version());

            when(deployments.activeRouting(any())).thenReturn(Option.some(routing));
            var invoker = SliceInvoker.sliceInvoker(node,
                                                    network,
                                                    EndpointRegistry.endpointRegistry(),
                                                    handler,
                                                    mock(Serializer.class),
                                                    mock(Deserializer.class),
                                                    deployments);
            var runtime = StreamConsumerRuntime.streamConsumerRuntime(partitions, DeadLetterHandler.deadLetterHandler());

            invokers.add(invoker);
            runtimes.add(runtime);
            var topicGroups = TopicGroupDeclarationSource.topicGroupDeclarationSource(topics, _ -> true);

            return StreamConsumerManager.streamConsumerManager(registry,
                                                               runtime,
                                                               invoker,
                                                               handler,
                                                               nodeCodec,
                                                               new LeaderOwnsEverything(),
                                                               this::placement,
                                                               node,
                                                               () -> sorted(topicGroups.declarations(), declarationOrder),
                                                               authority(node));
        }

        private DefaultSliceBridge bridge(Artifact artifact) {
            var method = new SliceMethod<Unit, String>(ON_PLACED,
                                                       record -> handle(artifact, record),
                                                       new TypeToken<Unit>() {},
                                                       new TypeToken<String>() {});

            return DefaultSliceBridge.defaultSliceBridge(artifact, () -> List.of(method), sliceCodec);
        }

        private Promise<Unit> handle(Artifact artifact, String record) {
            handled.computeIfAbsent(record, _ -> ConcurrentHashMap.newKeySet()).add(version(artifact));

            return Promise.unitPromise();
        }

        private Map<NodeId, SliceState> placement(Artifact artifact) {
            return Option.option(hosting.get(artifact))
                         .map(node -> Map.of(node, SliceState.ACTIVE))
                         .or(Map.of());
        }

        private StreamConsumerManager.AssignmentAuthority authority(NodeId node) {
            BooleanSupplier leader = () -> node.equals(NODE_1);
            ConsumerAssignmentWriter.CommittedAssignments assignments = (stream, partition, group) -> Option.option(committed.get(ConsumerAssignmentKey.consumerAssignmentKey(stream,
                                                                                                                                                                              partition,
                                                                                                                                                                              group)));

            return StreamConsumerManager.AssignmentAuthority.assignmentAuthority(assignments,
                                                                                 ConsumerAssignmentWriter.consumerAssignmentWriter(leader,
                                                                                                                                   () -> Epoch.epoch(1L,
                                                                                                                                                     1L,
                                                                                                                                                     0L),
                                                                                                                                   HlcClock.hlcClock(node),
                                                                                                                                   assignments),
                                                                                 this::propose,
                                                                                 leader);
        }

        private Promise<Unit> propose(List<KVCommand<AetherKey>> commands) {
            proposed.addAll(commands);

            return Promise.unitPromise();
        }

        private void commitProposed() {
            var commands = List.copyOf(proposed);

            proposed.clear();
            commands.forEach(this::commit);
        }

        private void commit(KVCommand<AetherKey> command) {
            if (command instanceof KVCommand.Put<?, ?> put && put.key() instanceof ConsumerAssignmentKey key && put.value() instanceof ConsumerAssignmentValue value) {
                committed.put(key, value);
            }
        }

        private void publishAll() {
            if (trigger == Trigger.STREAM) {
                RECORDS.forEach(record -> append(sliceCodec.encode(record)).await()
                                                .onFailure(cause -> fail(cause.message())));

                return;
            }

            var publisher = new DurableTopicPublisher<String>(sliceCodec, singlePublisher(this::appendEnvelope));

            RECORDS.forEach(record -> publisher.publish(record)
                                               .await()
                                               .onFailure(cause -> fail(cause.message())));
        }

        private Promise<Unit> appendEnvelope(TopicEventEnvelope envelope) {
            return append(nodeCodec.encode(envelope));
        }

        private Promise<Unit> append(byte[] payload) {
            return partitions.publishLocal(trigger.streamName,
                                           0,
                                           payload,
                                           System.currentTimeMillis())
                             .async()
                             .mapToUnit();
        }

        private void reconcileUntilHandled() {
            var passes = new AtomicInteger();

            PollUntil.pollUntil(this::pass, count -> count == RECORDS.size(), CASE_DEADLINE, PASS_INTERVAL);
            PollUntil.pollUntil(() -> {
                                    pass();

                                    return passes.incrementAndGet();
                                },
                                count -> count >= SETTLE_PASSES,
                                CASE_DEADLINE,
                                PASS_INTERVAL);
        }

        private int pass() {
            managers.forEach(StreamConsumerManager::reconcile);
            commitProposed();

            return handled.size();
        }

        private String observed() {
            var versions = new TreeSet<String>();

            handled.values().forEach(versions::addAll);

            return outcome(versions,
                           RECORDS.stream().filter(record -> !handled.containsKey(record)).toList());
        }

        @Override
        public void close() throws Exception {
            for (var runtime : runtimes) {
                runtime.close();
            }

            for (var invoker : invokers) {
                invoker.stop().await();
            }

            partitions.close();
        }
    }

    private static List<StreamConsumerRegistry.ConsumerDeclaration> sorted(List<StreamConsumerRegistry.ConsumerDeclaration> declarations,
                                                                           List<Artifact> order) {
        return declarations.stream()
                           .sorted(Comparator.comparingInt(declaration -> order.indexOf(declaration.artifact())))
                           .toList();
    }

    private static StreamConsumerRegistry ordered(StreamConsumerRegistry delegate, List<Artifact> order) {
        return new StreamConsumerRegistry() {
            @Override
            public void onStreamRegistrationPut(ValuePut<StreamRegistrationKey, StreamRegistrationValue> valuePut) {
                delegate.onStreamRegistrationPut(valuePut);
            }

            @Override
            public void onStreamRegistrationRemove(ValueRemove<StreamRegistrationKey, StreamRegistrationValue> remove) {
                delegate.onStreamRegistrationRemove(remove);
            }

            @Override
            public List<ConsumerDeclaration> allDeclarations() {
                return sorted(delegate.allDeclarations(), order);
            }

            @Override
            public void setChangeListener(BiConsumer<StreamRegistrationKey, Option<ConsumerDeclaration>> listener) {
                delegate.setChangeListener(listener);
            }
        };
    }

    private static StreamPublisher<TopicEventEnvelope> singlePublisher(Function<TopicEventEnvelope, Promise<Unit>> publish) {
        return new StreamPublisher<>() {
            @Override
            public Promise<Unit> publish(TopicEventEnvelope event) {
                return publish.apply(event);
            }

            @Override
            public Promise<List<PublishOutcome>> publishBatch(List<TopicEventEnvelope> events) {
                return Promise.success(IntStream.range(0,
                                                       events.size())
                                                .<PublishOutcome> mapToObj(PublishOutcome.Published::new)
                                                .toList());
            }
        };
    }

    private static final class LeaderOwnsEverything implements StreamConsumerManager.PartitionOwnership {
        @Override
        public Option<Integer> partitionCount(String streamName) {
            return Option.some(1);
        }

        @Override
        public Option<NodeId> ownerOf(String streamName, int partition) {
            return Option.some(NODE_1);
        }

        @Override
        public List<NodeId> liveMembers() {
            return List.of(NODE_1, NODE_2);
        }

        @Override
        public List<NodeId> liveWorkers() {
            return List.of();
        }
    }
}
