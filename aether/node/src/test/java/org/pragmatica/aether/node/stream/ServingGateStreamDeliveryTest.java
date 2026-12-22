// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.node.stream;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import java.util.stream.IntStream;

import org.pragmatica.aether.artifact.Artifact;
import org.pragmatica.aether.deployment.membership.committed.DrainOutcome;
import org.pragmatica.aether.deployment.membership.committed.Effect;
import org.pragmatica.aether.deployment.membership.committed.NodePhase;
import org.pragmatica.aether.deployment.membership.committed.NodeRecord;
import org.pragmatica.aether.deployment.membership.committed.NodeRecordApplier;
import org.pragmatica.aether.deployment.membership.committed.NodeRecordApplier.NodeSide;
import org.pragmatica.aether.deployment.membership.committed.QuorumServingMonitor;
import org.pragmatica.aether.deployment.membership.committed.QuorumServingRule.QuorumTimeout;
import org.pragmatica.aether.deployment.membership.committed.RingId;
import org.pragmatica.aether.endpoint.EndpointRegistry;
import org.pragmatica.aether.endpoint.TopicSubscriptionRegistry;
import org.pragmatica.aether.invoke.InvocationAdmission;
import org.pragmatica.aether.invoke.InvocationHandler;
import org.pragmatica.aether.invoke.SliceInvoker;
import org.pragmatica.aether.node.assembly.ServingGate;
import org.pragmatica.aether.slice.ConsumerConfig;
import org.pragmatica.aether.slice.ConsumerConfig.ErrorStrategy;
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
import org.pragmatica.aether.slice.kvstore.AetherKey.TopicSubscriptionKey;
import org.pragmatica.aether.slice.kvstore.AetherValue.ConsumerAssignmentValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.QuorumHeartbeatValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.TopicSubscriptionValue;
import org.pragmatica.aether.slice.resource.ResourceAddress;
import org.pragmatica.aether.slice.stream.PublishOutcome;
import org.pragmatica.aether.stream.StreamConsumerRuntime.ConsumerCallback;
import org.pragmatica.aether.stream.ConsumerFence;
import org.pragmatica.aether.stream.DeadLetterHandler;
import org.pragmatica.aether.stream.StreamConsumerRuntime;
import org.pragmatica.aether.stream.StreamPartitionManager;
import org.pragmatica.aether.stream.consumer.TransactionalCursorCommit;
import org.pragmatica.aether.stream.topic.DurableTopicPublisher;
import org.pragmatica.aether.stream.topic.TopicCodecsStream;
import org.pragmatica.aether.stream.topic.TopicEventEnvelope;
import org.pragmatica.aether.update.DeploymentManager;
import org.pragmatica.cluster.state.kvstore.KVCommand;
import org.pragmatica.cluster.state.kvstore.KVStoreNotification.ValuePut;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.net.ClusterNetwork;
import org.pragmatica.hlc.HlcClock;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.type.TypeToken;
import org.pragmatica.serialization.Deserializer;
import org.pragmatica.serialization.FrameworkCodecs;
import org.pragmatica.serialization.Serializer;
import org.pragmatica.serialization.SliceCodec;
import org.pragmatica.utility.warning.OperatorWarningSink;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.fail;
import static org.mockito.Mockito.mock;

/// #4271 must-fail tests f and g: no stream delivery while the serving gate is closed, and a refusal is not a handler failure.
/// A real consumer runtime and manager deliver a durable-topic group through a real invocation handler whose admission refuses
/// with the gate's constant while the gate is closed, as the node's shared admission does. The manager is fenced with the
/// production `ServingGate.fence`. Red without the fence conjunct (f) and without the abandon on the closing edge (g).
class ServingGateStreamDeliveryTest {
    record AppEvent(String id) {}

    private static final SliceCodec.TypeCodec<AppEvent> APP_EVENT_CODEC = new SliceCodec.TypeCodec<>(AppEvent.class,
                                                                                                     SliceCodec.deterministicTag(AppEvent.class.getName()),
                                                                                                     (codec, buf, value) -> codec.write(buf,
                                                                                                                                        value.id()),
                                                                                                     (codec, buf) -> new AppEvent(codec.read(buf)));
    private static final Artifact ARTIFACT = Artifact.artifact("org.example:gated-orders:1.0.0").unwrap();
    private static final MethodName ON_PLACED = MethodName.methodName("onPlaced").unwrap();
    private static final NodeId SELF = NodeId.nodeId("node-1").unwrap();
    private static final NodeId PEER_A = NodeId.nodeId("node-2").unwrap();
    private static final NodeId PEER_B = NodeId.nodeId("node-3").unwrap();
    private static final Set<NodeId> VOTERS = Set.of(SELF, PEER_A, PEER_B);
    private static final QuorumTimeout TIMEOUT = QuorumTimeout.quorumTimeout(3).unwrap();
    private static final String TOPIC_ADDRESS = "org.example:gated-order-events:1.0.0";
    private static final String TOPIC_STREAM = "topic:" + TOPIC_ADDRESS;
    private static final int PARTITIONS = 2;
    private static final int TARGET_PARTITION = 1;
    /// Longer than RETRY's five attempts at 100, 200, 400 and 800 ms backoff, so a refusal treated as a handler failure would
    /// exhaust the strategy inside the closed window.
    private static final long CLOSED_WINDOW_MS = 3_000;

    private final SliceCodec nodeCodec = SliceCodec.sliceCodec(FrameworkCodecs.frameworkCodecs(), TopicCodecsStream.CODECS);
    private final SliceCodec sliceCodec = SliceCodec.sliceCodec(FrameworkCodecs.frameworkCodecs(), List.of(APP_EVENT_CODEC));
    private final List<AppEvent> seen = new CopyOnWriteArrayList<>();
    private volatile CountDownLatch holdFirst = new CountDownLatch(0);
    private volatile CountDownLatch firstEntered = new CountDownLatch(0);
    private StreamPartitionManager partitions;
    private DeadLetterHandler deadLetters;
    private StreamConsumerRuntime runtime;
    private QuorumServingMonitor monitor;
    private ServingGate gate;
    private StreamConsumerManager manager;

    @BeforeEach
    void setUp() {
        partitions = StreamPartitionManager.streamPartitionManager();
        partitions.createStream(StreamConfig.streamConfig(TOPIC_STREAM,
                                                          PARTITIONS,
                                                          RetentionPolicy.retentionPolicy(10_000, 1024 * 1024, 600_000),
                                                          "earliest"))
                  .onFailure(cause -> fail(cause.message()));
        deadLetters = DeadLetterHandler.deadLetterHandler();
        monitor = QuorumServingMonitor.quorumServingMonitor(activeSide());
        monitor.onDelivered(majority(1));
        gate = ServingGate.servingGate(SELF);
        gate.bind(monitor, OperatorWarningSink.logOnly());
    }

    @AfterEach
    void tearDown() throws Exception {
        holdFirst.countDown();
        runtime.close();
        partitions.close();
    }

    /// f: gate closed, the closing edge abandons, the next reconcile re-attaches from the frozen mirror: nothing is attempted
    /// and nothing dead-letters. The gate opens: the event published before the cut reaches the handler from the committed
    /// cursor with no new publish.
    @Test
    void closedGate_abandonThenReconcile_deliversNothing_andReopeningResumesFromTheCommittedCursor() throws InterruptedException {
        wire(ErrorStrategy.RETRY);
        publish(new AppEvent("before-cut"));
        await("the open gate delivers before the cut").atMost(10, TimeUnit.SECONDS).until(() -> seen.contains(new AppEvent("before-cut")));

        closeGate();
        await("the closing edge abandons every consumer").atMost(5, TimeUnit.SECONDS).until(() -> manager.activeSubscriptionCount() == 0);
        publish(new AppEvent("during-cut"));
        manager.reconcile();
        TimeUnit.MILLISECONDS.sleep(CLOSED_WINDOW_MS);

        assertThat(seen).as("nothing is delivered while the gate is closed").doesNotContain(new AppEvent("during-cut"));
        assertThat(deadLetters.read(TOPIC_STREAM, 100).await().unwrap()).as("a refusal never reaches the error strategy").isEmpty();

        openGate();
        manager.reconcile();
        await("reopening resumes from the committed cursor").atMost(15, TimeUnit.SECONDS).until(() -> seen.contains(new AppEvent("during-cut")));

        assertThat(deadLetters.read(TOPIC_STREAM, 100).await().unwrap()).isEmpty();
        assertThat(stalled()).isEmpty();
    }

    /// g: the gate closes while a batch is in flight, once per error strategy. After reopening every event reaches the handler,
    /// nothing dead-letters and no consumer is stalled: the closing edge's abandon cancels the batch and its retries without
    /// moving the cursor, so the refused events are redelivered instead of diverted.
    @ParameterizedTest
    @EnumSource(ErrorStrategy.class)
    void gateClosesMidBatch_afterReopening_everyEventReachesTheHandler_andNoConsumerIsStalled(ErrorStrategy strategy) throws InterruptedException {
        holdFirst = new CountDownLatch(1);
        firstEntered = new CountDownLatch(1);
        wire(strategy);
        var events = IntStream.range(0, 3).mapToObj(i -> new AppEvent("e" + i)).toList();

        events.forEach(this::publish);
        assertThat(firstEntered.await(10, TimeUnit.SECONDS)).as("the first event of the batch is in the handler").isTrue();
        closeGate();
        TimeUnit.MILLISECONDS.sleep(200);
        holdFirst.countDown();
        manager.reconcile();
        TimeUnit.MILLISECONDS.sleep(CLOSED_WINDOW_MS);

        openGate();
        manager.reconcile();
        await(strategy + ": every event reaches the handler after reopening").atMost(20, TimeUnit.SECONDS).until(() -> seen.containsAll(events));

        assertThat(deadLetters.read(TOPIC_STREAM, 100).await().unwrap()).as("%s: no refused event is dead-lettered", strategy).isEmpty();
        assertThat(stalled()).as("%s: no consumer is stalled", strategy).isEmpty();
    }

    private void closeGate() {
        IntStream.range(0, TIMEOUT.ticks()).forEach(_ -> monitor.onTick(TIMEOUT));
        assertThat(gate.open()).isFalse();
    }

    private long slot = 1;

    private void openGate() {
        monitor.onDelivered(majority(++slot));
        assertThat(gate.open()).isTrue();
    }

    private List<StreamConsumerRuntime.SubscriptionSnapshot> stalled() {
        return runtime.subscriptions()
                      .stream()
                      .filter(StreamConsumerRuntime.SubscriptionSnapshot::stalled)
                      .toList();
    }

    private void wire(ErrorStrategy strategy) {
        runtime = withStrategy(StreamConsumerRuntime.streamConsumerRuntime(partitions, deadLetters), strategy);
        var network = mock(ClusterNetwork.class);
        var handler = InvocationHandler.invocationHandler(SELF, network);
        var bridge = DefaultSliceBridge.defaultSliceBridge(ARTIFACT, () -> List.of(subscriber()), sliceCodec);

        // The node's shared admission refuses with the gate's constant while the gate is closed (ServingGateQuorumLossTest);
        // built here from the same parts so these tests read only the consumer fencing.
        handler.setInvocationAdmission(InvocationAdmission.gated(InvocationAdmission.open(),
                                                                 gate::open,
                                                                 InvocationAdmission.Error.QUORUM_UNAVAILABLE));
        handler.registerSlice(ARTIFACT, bridge);
        var invoker = SliceInvoker.sliceInvoker(SELF,
                                                network,
                                                EndpointRegistry.endpointRegistry(),
                                                handler,
                                                mock(Serializer.class),
                                                mock(Deserializer.class),
                                                mock(DeploymentManager.class));
        var topics = TopicSubscriptionRegistry.topicSubscriptionRegistry();

        subscribe(topics);
        StreamConsumerManager.SlicePlacement placement = _ -> Map.of(SELF, SliceState.ACTIVE);

        manager = StreamConsumerManager.streamConsumerManager(StreamConsumerRegistry.streamConsumerRegistry(),
                                                              runtime,
                                                              invoker,
                                                              handler,
                                                              nodeCodec,
                                                              new SelfOwnsEverything(),
                                                              placement,
                                                              SELF,
                                                              TopicGroupDeclarationSource.topicGroupDeclarationSource(topics, _ -> true),
                                                              leaderAuthority());
        gate.fence(manager);
        manager.reconcile();
    }

    private SliceMethod<Unit, AppEvent> subscriber() {
        return new SliceMethod<>(ON_PLACED, this::handle, new TypeToken<Unit>() {}, new TypeToken<AppEvent>() {});
    }

    private Promise<Unit> handle(AppEvent event) {
        firstEntered.countDown();
        awaitRelease();
        seen.add(event);
        return Promise.unitPromise();
    }

    private void awaitRelease() {
        try {
            holdFirst.await(30, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static NodeSide activeSide() {
        var record = NodeRecord.nodeRecord(NodePhase.ACTIVE, 2, 1, 0xB1L, RingId.ringId(0), 0, DrainOutcome.NONE, Option.none(), Set.of());

        return NodeRecordApplier.applyRecord(NodeSide.nodeSide(SELF, RingId.ringId(0)), Effect.RecordUpdate.recordUpdate(SELF, record));
    }

    private static QuorumHeartbeatValue majority(long slot) {
        return QuorumHeartbeatValue.quorumHeartbeatValue(slot, VOTERS, Set.of(SELF, PEER_A));
    }

    private void publish(AppEvent event) {
        new DurableTopicPublisher<AppEvent>(sliceCodec, singlePublisher(this::appendToTarget)).publish(event)
                                                                                           .await()
                                                                                           .onFailure(cause -> fail(cause.message()));
    }

    private Promise<Unit> appendToTarget(TopicEventEnvelope envelope) {
        return partitions.publishLocal(TOPIC_STREAM, TARGET_PARTITION, nodeCodec.encode(envelope), System.currentTimeMillis())
                         .async()
                         .mapToUnit();
    }

    private static StreamPublisher<TopicEventEnvelope> singlePublisher(Function<TopicEventEnvelope, Promise<Unit>> publish) {
        return new StreamPublisher<>() {
            @Override
            public Promise<Unit> publish(TopicEventEnvelope event) {
                return publish.apply(event);
            }

            @Override
            public Promise<List<PublishOutcome>> publishBatch(List<TopicEventEnvelope> events) {
                return Promise.success(IntStream.range(0, events.size())
                                                .<PublishOutcome> mapToObj(PublishOutcome.Published::new)
                                                .toList());
            }
        };
    }

    private static void subscribe(TopicSubscriptionRegistry topics) {
        var key = TopicSubscriptionKey.topicSubscriptionKey(ResourceAddress.resourceAddress(TOPIC_ADDRESS).unwrap(),
                                                            ARTIFACT,
                                                            ON_PLACED,
                                                            SELF);

        topics.onSubscriptionPut(new ValuePut<>(new KVCommand.Put<>(key, TopicSubscriptionValue.topicSubscriptionValue(SELF)),
                                                Option.none()));
    }

    private static StreamConsumerManager.AssignmentAuthority leaderAuthority() {
        Map<ConsumerAssignmentKey, ConsumerAssignmentValue> committedAssignments = new ConcurrentHashMap<>();
        ConsumerAssignmentWriter.CommittedAssignments committed = (stream, partition, group) -> Option.option(committedAssignments.get(ConsumerAssignmentKey.consumerAssignmentKey(stream,
                                                                                                                                                                           partition,
                                                                                                                                                                           group)));

        return StreamConsumerManager.AssignmentAuthority.assignmentAuthority(committed,
                                                                             ConsumerAssignmentWriter.consumerAssignmentWriter(() -> true,
                                                                                                                               () -> Epoch.epoch(1L, 1L, 0L),
                                                                                                                               HlcClock.hlcClock(SELF),
                                                                                                                               committed),
                                                                             commands -> applyAssignments(committedAssignments, commands),
                                                                             () -> true);
    }

    private static Promise<Unit> applyAssignments(Map<ConsumerAssignmentKey, ConsumerAssignmentValue> committedAssignments,
                                                  List<KVCommand<AetherKey>> commands) {
        commands.forEach(command -> applyAssignment(committedAssignments, command));
        return Promise.unitPromise();
    }

    private static void applyAssignment(Map<ConsumerAssignmentKey, ConsumerAssignmentValue> committedAssignments,
                                        KVCommand<AetherKey> command) {
        if (command instanceof KVCommand.Put<?, ?> put && put.key() instanceof ConsumerAssignmentKey key && put.value() instanceof ConsumerAssignmentValue value) {
            committedAssignments.put(key, value);
        }
    }

    /// The manager gives every durable-topic group RETRY; this runtime hands the attach `strategy` instead, with three-event
    /// batches, so each strategy meets the closing edge mid-batch. Everything else is the real runtime.
    private static StreamConsumerRuntime withStrategy(StreamConsumerRuntime delegate, ErrorStrategy strategy) {
        return new StreamConsumerRuntime() {
            @Override
            public void close() {
                delegate.close();
            }

            @Override
            public Result<Unit> subscribe(String streamName, int partition, ConsumerConfig config, ConsumerCallback callback) {
                return delegate.subscribe(streamName, partition, adjusted(config, strategy), callback);
            }

            @Override
            public Result<Unit> subscribe(String streamName,
                                          int partition,
                                          ConsumerConfig config,
                                          ConsumerCallback callback,
                                          IdlePolicy idlePolicy) {
                return delegate.subscribe(streamName, partition, adjusted(config, strategy), callback, idlePolicy);
            }

            @Override
            public Result<Unit> subscribe(String streamName,
                                          int partition,
                                          ConsumerConfig config,
                                          ConsumerCallback callback,
                                          IdlePolicy idlePolicy,
                                          ConsumerFence fence) {
                return delegate.subscribe(streamName, partition, adjusted(config, strategy), callback, idlePolicy, fence);
            }

            @Override
            public Result<Unit> unsubscribe(String streamName, int partition, String consumerGroup) {
                return delegate.unsubscribe(streamName, partition, consumerGroup);
            }

            @Override
            public Result<Unit> abandon(String streamName, int partition, String consumerGroup) {
                return delegate.abandon(streamName, partition, consumerGroup);
            }

            @Override
            public Option<Long> cursorPosition(String streamName, int partition, String consumerGroup) {
                return delegate.cursorPosition(streamName, partition, consumerGroup);
            }

            @Override
            public Option<TransactionalCursorCommit> transactionalCursorCommit() {
                return delegate.transactionalCursorCommit();
            }

            @Override
            public DeadLetterHandler deadLetterHandler() {
                return delegate.deadLetterHandler();
            }

            @Override
            public List<SubscriptionSnapshot> subscriptions() {
                return delegate.subscriptions();
            }

            @Override
            public long cursorCommitFailureCount() {
                return delegate.cursorCommitFailureCount();
            }
        };
    }

    private static ConsumerConfig adjusted(ConsumerConfig config, ErrorStrategy strategy) {
        return ConsumerConfig.consumerConfig(config.groupId(),
                                             3,
                                             config.processingMode(),
                                             strategy,
                                             config.checkpointInterval().millis(),
                                             config.maxRetries(),
                                             config.deadLetterStream());
    }

    private static final class SelfOwnsEverything implements StreamConsumerManager.PartitionOwnership {
        @Override
        public Option<Integer> partitionCount(String streamName) {
            return Option.some(PARTITIONS);
        }

        @Override
        public Option<NodeId> ownerOf(String streamName, int partition) {
            return Option.some(SELF);
        }

        @Override
        public List<NodeId> liveMembers() {
            return List.of(SELF);
        }

        @Override
        public List<NodeId> liveWorkers() {
            return List.of();
        }
    }
}
