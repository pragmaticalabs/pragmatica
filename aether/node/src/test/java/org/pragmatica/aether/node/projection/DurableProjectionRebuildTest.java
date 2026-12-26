// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.node.projection;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.stream.IntStream;

import org.pragmatica.aether.artifact.Artifact;
import org.pragmatica.aether.endpoint.EndpointRegistry;
import org.pragmatica.aether.endpoint.TopicSubscriptionRegistry;
import org.pragmatica.aether.invoke.InvocationHandler;
import org.pragmatica.aether.invoke.SliceInvoker;
import org.pragmatica.aether.node.SlotPasses;
import org.pragmatica.aether.node.assembly.StreamAssembly;
import org.pragmatica.aether.node.stream.ClusterCursorStore;
import org.pragmatica.aether.node.stream.CommittedCursorRead;
import org.pragmatica.aether.node.stream.ConsumerAssignmentWriter;
import org.pragmatica.aether.node.stream.ConsumerAssignmentWriter.CommittedAssignments;
import org.pragmatica.aether.node.stream.StreamConsumerManager;
import org.pragmatica.aether.node.stream.StreamConsumerRegistry;
import org.pragmatica.aether.node.stream.TopicGroupDeclarationSource;
import org.pragmatica.aether.resource.projection.InMemoryProjectionClaims;
import org.pragmatica.aether.resource.projection.InMemoryProjectionStore;
import org.pragmatica.aether.resource.projection.Projection;
import org.pragmatica.aether.resource.projection.ProjectionStore;
import org.pragmatica.aether.resource.projection.ProjectionStore.ReplayStatus;
import org.pragmatica.aether.resource.projection.ProjectionStore.RewindToken;
import org.pragmatica.aether.slice.DefaultSliceBridge;
import org.pragmatica.aether.slice.MethodName;
import org.pragmatica.aether.slice.RetentionPolicy;
import org.pragmatica.aether.slice.SliceMethod;
import org.pragmatica.aether.slice.SliceState;
import org.pragmatica.aether.slice.StreamConfig;
import org.pragmatica.aether.slice.StreamPublisher;
import org.pragmatica.aether.slice.stream.PublishOutcome;
import org.pragmatica.aether.slice.generation.Epoch;
import org.pragmatica.aether.slice.generation.RewindEpoch;
import org.pragmatica.aether.slice.kvstore.AetherKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.ConsumerAssignmentKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.StreamCursorCheckpointKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.TopicSubscriptionKey;
import org.pragmatica.aether.slice.kvstore.AetherValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.ConsumerAssignmentValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.ConsumerAssignmentValue.AssignmentToken;
import org.pragmatica.aether.slice.kvstore.AetherValue.StreamCursorCheckpointValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.TopicSubscriptionValue;
import org.pragmatica.aether.slice.kvstore.ReplicaFilter;
import org.pragmatica.aether.slice.resource.ResourceAddress;
import org.pragmatica.aether.slice.topic.ContextualEvent;
import org.pragmatica.aether.slice.topic.Topic;
import org.pragmatica.aether.stream.DeadLetterHandler;
import org.pragmatica.aether.stream.DeadLetterHandler.DeadLetterEntry;
import org.pragmatica.aether.stream.StreamConsumerRuntime;
import org.pragmatica.aether.stream.StreamPartitionManager;
import org.pragmatica.aether.stream.StreamReadRouter;
import org.pragmatica.aether.stream.segment.ConsumerCursorStore;
import org.pragmatica.aether.stream.topic.DurableGroupIdentity;
import org.pragmatica.aether.stream.topic.DurableTopicPublisher;
import org.pragmatica.aether.stream.topic.TopicCodecsStream;
import org.pragmatica.aether.stream.topic.TopicEventEnvelope;
import org.pragmatica.aether.update.DeploymentManager;
import org.pragmatica.cluster.state.kvstore.DecidedWrite;
import org.pragmatica.cluster.state.kvstore.KVCommand;
import org.pragmatica.cluster.state.kvstore.KVStore;
import org.pragmatica.cluster.state.kvstore.KVStoreNotification.ValuePut;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.net.ClusterNetwork;
import org.pragmatica.hlc.HlcClock;
import org.pragmatica.hlc.HlcTimestamp;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.io.TimeSpan;
import org.pragmatica.lang.type.TypeToken;
import org.pragmatica.lang.utils.Causes;
import org.pragmatica.messaging.MessageRouter;
import org.pragmatica.serialization.Deserializer;
import org.pragmatica.serialization.FrameworkCodecs;
import org.pragmatica.serialization.Serializer;
import org.pragmatica.serialization.SliceCodec;
import org.pragmatica.testing.PollUntil;

import io.netty.buffer.ByteBuf;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.fail;
import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;


/// #1333 in-JVM twin of `DurableProjectionRebuildForgeTest` — the same scenario on the real
/// in-process runtime, so the mutation table can be run in seconds. Everything on the path is REAL:
/// the stream store, the consumer runtime with its retry and dead-letter handling, the real `KVStore`
/// applier (so the epoch fence is the production one), `ClusterCursorStore`, the projection commit hook,
/// the registry, `NodeReplayCursor`, `StreamConsumerManager` with its rewind restart, `SliceInvoker`,
/// `DefaultSliceBridge`, and the `Projection` facade over the in-memory store and claims. The network,
/// serializers and deployment manager are mocks; consensus is a single-thread executor applying commands
/// in order. #1271 (merged after the first round): the group's partition is assigned by a COMMITTED
/// record the manager's own writer puts on the first reconcile (this node is the leader); the consumer
/// attaches on the pass after it lands, every checkpoint carries the assignment token, and the rewind
/// record does too — so the twin runs both applier fences, not one.
///
/// Scenario (design §4): publish seq 1..6 → model 123456. Arm poison for seq 3. Rebuild → REBUILDING over
/// `[0, 5]`. The rewound consumer replays 1, 2 (admitted in order), dead-letters seq 3 after 5 attempts,
/// and its FORCED cursor commit (`3`, one past the dead-lettered offset 2) is reported stamped with the
/// rewind token, so the store skips offset 2 and admits 4, 5, 6 → model 12456, LIVE, exactly ONE dead
/// letter. Publish
/// seq 7 → 124567, still one dead letter.
///
/// Mutation table (each production hunk reverted → the named test goes red):
/// - hook reports nothing (`ProjectionAwareCursorStore.report` removed) — the RED-first shape: `rebuild_…`
///   times out REBUILDING with model `12`;
/// - forced commit removed (`completeDeadLetter` without `requestCheckpoint`): `rebuild_…` red on the
///   dead-letter count (2, the cadence gap);
/// - hook stamps the CURRENT committed epoch instead of the consumer's (X6): the detached consumer's final
///   flush at cursor 6 is honoured, the partition goes LIVE before replaying, `rebuild_…` red on the model;
/// - applier fence dropped (`StreamCursorCheckpointValue` no longer `EpochBearing`):
///   `zombieCheckpoint_…` red — the zombie's put replaces the rewound cursor;
/// - resume by offset only (`Cursor.later` on offset): `resume_…` red;
/// - rewind restart removed (`StreamConsumerManager.restartRewound`): `rebuild_…` red, REBUILDING forever;
/// - #1400, route removed (the fixture's `hook::onCheckpointPut` line, the twin of the assembly's own, which
///   `ProjectionCheckpointRouteWiringTest` pins by source): `assignmentMovedAwayMidRebuild_…` red, the old store stays
///   REBUILDING at offset 0 under the new assignee's checkpoints;
/// - #1400, the report stamped with a different epoch than the record's (`RewindEpoch.NONE`):
///   `assignmentMovedAwayMidRebuild_…` red the same way, the stamp no longer matches the store's rewind token.
class DurableProjectionRebuildTest {
    /// #2654: the life's committed incarnation the cursor mints in; at `ClusterIncarnation.NONE` no rewind is minted.
    private static final long INCARNATION = 1L;

    record AppEvent(int seq) {}

    private static final SliceCodec.TypeCodec<AppEvent> APP_EVENT_CODEC = new SliceCodec.TypeCodec<>(AppEvent.class,
                                                                                                     SliceCodec.deterministicTag(AppEvent.class.getName()),
                                                                                                     (codec, buf, value) -> codec.write(buf,
                                                                                                                                        value.seq()),
                                                                                                     (codec, buf) -> new AppEvent(codec.read(buf)));

    private static final Artifact ARTIFACT = Artifact.artifact("org.example:orders:1.0.0").unwrap();
    private static final MethodName ON_PROJECTION_EVENT = MethodName.methodName("onProjectionEvent").unwrap();
    private static final NodeId SELF = NodeId.nodeId("node-1").unwrap();
    private static final String TOPIC_NAME = "projection-events";
    private static final String TOPIC_ADDRESS = "org.example:" + TOPIC_NAME + ":1.0.0";
    private static final String TOPIC_STREAM = "topic:" + TOPIC_ADDRESS;
    private static final String GROUP = DurableGroupIdentity.groupId(ARTIFACT, ON_PROJECTION_EVENT);
    private static final Topic<AppEvent> TOPIC = Topic.topic(TOPIC_NAME, AppEvent.class);
    private static final String MODEL_KEY = "model";
    private static final int PARTITION = 0;
    /// The owner epoch every checkpoint here carries. This harness binds no ownership records (`StreamPartitionManager#ownershipRecords`
    /// stays unbound), so each read the consumer is admitted under is answered with ZERO and the production commit stamps that ZERO
    /// (`ConsumerState#storedOwnerEpoch`); a lineage-bearing epoch here would be one production never produces in this wiring.
    private static final Epoch NO_OWNER_RECORD_EPOCH = Epoch.ZERO;
    private static final StreamCursorCheckpointKey CHECKPOINT_KEY = StreamCursorCheckpointKey.streamCursorCheckpointKey(TOPIC_STREAM,
                                                                                                                     PARTITION,
                                                                                                                     GROUP);
    private static final ConsumerAssignmentKey ASSIGNMENT_KEY = ConsumerAssignmentKey.consumerAssignmentKey(TOPIC_STREAM, PARTITION, GROUP);
    /// #1400: the node the partition's assignment moves to; it does not exist in the harness, its checkpoints are puts.
    private static final NodeId OTHER = NodeId.nodeId("node-2").unwrap();

    private final SliceCodec nodeCodec = SliceCodec.sliceCodec(FrameworkCodecs.frameworkCodecs(),
                                                               TopicCodecsStream.CODECS);

    private final SliceCodec sliceCodec = SliceCodec.sliceCodec(FrameworkCodecs.frameworkCodecs(),
                                                                List.of(APP_EVENT_CODEC));

    private final AtomicInteger poisonSeq = new AtomicInteger(-1);
    private final AtomicInteger attempts = new AtomicInteger();
    private final AtomicReference<Runnable> afterRewind = new AtomicReference<>();
    /// #4334: how many of the next rewind submissions a newer checkpoint overtakes, and how many the applier refused as older.
    private final AtomicInteger overtakes = new AtomicInteger();
    private final AtomicInteger refusedRewinds = new AtomicInteger();
    private final AtomicLong rewindSlot = new AtomicLong();
    private final InMemoryProjectionStore<Long> store = InMemoryProjectionStore.inMemoryProjectionStore();
    private final InMemoryClusterCursorStore localCursors = new InMemoryClusterCursorStore();
    /// #3283: the manager's rewind check reads through the production epoch source; while this is false the node is a
    /// core and reads its own committed state, when true it is a forwarding node whose reads are [#epochReads].
    private final AtomicBoolean forwardingEpochs = new AtomicBoolean(false);
    /// #3285: while true the node is a WORKER: its reads of committed state and the notifications it receives are cut by the
    /// production [ReplicaFilter] (a worker's replica holds no cursor checkpoint and gets no put notification for one), while
    /// the commands still apply on the real core applier [#kv] through [#applyAll], as a forwarded batch does.
    private final AtomicBoolean workerView = new AtomicBoolean(false);
    /// #3285: the node's committed-cursor read as production builds it: the remote arm (a worker) answers from the core's applier,
    /// as the forwarded Get does; the local arm (a core) is this node's own committed state.
    private final CommittedCursorRead authority = CommittedCursorRead.byRole(workerView::get,
                                                                             this::committed,
                                                                             this::remoteAnswer);
    /// #3285: faults of the remote arm for the tests that pin what a reader does with a read that fails or answers absent: while
    /// set, the remote arm fails with the cause, or answers "absent" (a key the core holds, read as not found).
    private final AtomicReference<Cause> remoteFault = new AtomicReference<>();
    private final AtomicBoolean remoteAbsent = new AtomicBoolean(false);
    private final List<Promise<List<Object>>> epochReads = new CopyOnWriteArrayList<>();
    /// #3853: when above zero, [#reconcileAndReturnUnit] counts it down and makes the node a forwarding one once it reaches zero, so the
    /// first passes of [#passUntilEpochReadsSent] send no read.
    private final AtomicInteger passesBeforeForwarding = new AtomicInteger();
    /// The runtime as the manager sees it, so a test can count the manager's abandons (a rewind restart abandons).
    private StreamConsumerRuntime managedRuntime;
    /// #3285 (R4): the follow tick as `StreamAssembly.cursorFollowTick` schedules it: what it hands to `defer` is held here and armed by
    /// [#startFollowTick], as the node's periodic tasks arm it; [#tearDown] cancels the armed handles, as the node's stop does.
    private final List<Supplier<ScheduledFuture<?>>> deferredTicks = new CopyOnWriteArrayList<>();
    private final List<ScheduledFuture<?>> armedTicks = new CopyOnWriteArrayList<>();
    /// #3285 (R4): every read the follow tick issued through the node's authoritative read.
    private final AtomicInteger followReads = new AtomicInteger();
    /// #3285 (R4): how many times the armed tick has asked for the node's role, that is, how many times it has fired.
    private final AtomicInteger tickRoleChecks = new AtomicInteger();
    private ExecutorService consensus;
    private KVStore<AetherKey, AetherValue> kv;
    private StreamPartitionManager partitions;
    private DeadLetterHandler deadLetters;
    private ConsumerCursorStore cursorStore;
    private ProjectionAwareCursorStore hook;
    private ProjectionRegistry registry;
    private ProjectionNodeSupport support;
    private StreamConsumerRuntime runtime;
    private StreamConsumerManager manager;
    private Projection<Long, AppEvent> projection;

    @BeforeEach
    void setUp() throws InterruptedException {
        consensus = Executors.newSingleThreadExecutor();
        var router = MessageRouter.mutable();

        kv = new KVStore<>(router, stubSerializer(), stubDeserializer());
        partitions = StreamPartitionManager.streamPartitionManager();
        partitions.createStream(StreamConfig.streamConfig(TOPIC_STREAM,
                                                          1,
                                                          RetentionPolicy.retentionPolicy(10_000, 1024 * 1024, 600_000),
                                                          "earliest"))
                  .onFailure(cause -> fail(cause.message()));
        deadLetters = DeadLetterHandler.deadLetterHandler();
        var topics = TopicSubscriptionRegistry.topicSubscriptionRegistry();

        subscribe(topics);
        registry = ProjectionRegistry.projectionRegistry(topics::allSubscriptions);
        var cluster = ClusterCursorStore.clusterCursorStore(localCursors,
                                                            SELF,
                                                            this::committed,
                                                            this::committedAssignment,
                                                            this::applyAll,
                                                            () -> false);
        hook = ProjectionAwareCursorStore.projectionAwareCursorStore(cluster, registry);
        var witness = CommitWitness.commitWitness();

        cursorStore = hook;
        support = ProjectionNodeSupport.projectionNodeSupport(registry,
                                                              hook::reportFailureCount,
                                                              _ -> Option.some(1),
                                                              PartitionBounds.routed(StreamReadRouter.localOnly(partitions)),
                                                              this::applyRewind,
                                                              authority,
                                                              this::committedAssignment,
                                                              () -> INCARNATION,
                                                              witness);
        projection = support.attach(ARTIFACT.base(),
                                    TOPIC_STREAM,
                                    Option.none(),
                                    Projection.projection(TOPIC)
                                              .into(store, _ -> MODEL_KEY)
                                              .apply(DurableProjectionRebuildTest::fold)
                                              .withClaims(InMemoryProjectionClaims.inMemoryProjectionClaims(),
                                                          TimeSpan.timeSpan(30).seconds()))
                            .unwrap();
        runtime = StreamConsumerRuntime.streamConsumerRuntime(partitions, deadLetters, cursorStore);
        manager = wireManager(topics);
        router.addRoute(ValuePut.class, (ValuePut<?, ?> put) -> ifReceivedHere(put, manager::onCheckpointPut));
        // #1400: the twin of StreamAssembly's route, pinned there by source: every accepted checkpoint reaches the
        // projection hosted here, whichever node committed it.
        router.addRoute(ValuePut.class, (ValuePut<?, ?> put) -> ifReceivedHere(put, hook::onCheckpointPut));
        router.addRoute(ValuePut.class, (ValuePut<?, ?> put) -> ifReceivedHere(put, witness::onPut));
        // #1271: the first pass computes and PUTS the assignment (fire-and-forget through consensus) and
        // admits nothing; the consumer attaches on the pass after the record is committed.
        manager.reconcile();
        awaitAssignment(5_000);
        manager.reconcile();
        // #3285 (R4): the tick is armed at assembly on a node that is still a core; a test that makes it a worker does so afterwards.
        startFollowTick();
    }

    /// #3285 (R4): the production tick, through production's own scheduling decision, at a pace a test can wait on. It is armed on every
    /// node and follows, for a REBUILDING partition only, while [#workerView] says the node is a worker at that tick.
    private void startFollowTick() {
        StreamAssembly.cursorFollowTick(this::countedWorkerRole,
                                        () -> hook.followCommittedCursors(this::countedAuthorityRead),
                                        TimeSpan.timeSpan(100).millis(),
                                        deferredTicks::add);
        deferredTicks.forEach(armer -> armedTicks.add(armer.get()));
    }

    private boolean countedWorkerRole() {
        tickRoleChecks.incrementAndGet();
        return workerView.get();
    }

    private Promise<Option<StreamCursorCheckpointValue>> countedAuthorityRead(StreamCursorCheckpointKey key) {
        followReads.incrementAndGet();
        return authority.read(key);
    }

    private void awaitAssignment(long maxMs) throws InterruptedException {
        var deadline = System.currentTimeMillis() + maxMs;

        while (committedAssignment(TOPIC_STREAM, PARTITION, GROUP).isEmpty() && System.currentTimeMillis() < deadline) {
            TimeUnit.MILLISECONDS.sleep(20);
        }

        assertThat(committedAssignment(TOPIC_STREAM, PARTITION, GROUP).map(ConsumerAssignmentValue::assignee))
                  .as("the committed consumer assignment names this node")
                  .isEqualTo(Option.some(SELF));
    }

    private Option<ConsumerAssignmentValue> committedAssignment(String stream, int partition, String group) {
        return kv.getTyped(ConsumerAssignmentKey.consumerAssignmentKey(stream, partition, group), ConsumerAssignmentValue.class);
    }

    /// The committed assignment's token and epoch — what every checkpoint and rewind record must carry.
    private AssignmentToken selfToken() {
        return committedAssignment(TOPIC_STREAM, PARTITION, GROUP).map(ConsumerAssignmentValue::token).unwrap();
    }

    private Epoch assignmentEpoch() {
        return selfToken().epoch();
    }

    @AfterEach
    void tearDown() throws Exception {
        armedTicks.forEach(tick -> tick.cancel(false));
        manager.stop();
        runtime.close();
        partitions.close();
        consensus.shutdownNow();
    }

    /// Order-sensitive fold: `state * 10 + seq`, so `123456` says every event applied exactly once, in order.
    private static Long fold(Option<Long> current, AppEvent event) {
        return current.or(0L) * 10 + event.seq();
    }

    @Test
    void rebuild_replaysInOrder_skipsTheDeadLetteredOffsetOnTheCommittedCursor_andGoesLive() throws InterruptedException {
        publishAll(1, 6);
        awaitModel(123456L, 15_000);
        assertThat(deadLettersForGroup()).as("control: nothing dead-lettered before the rebuild").isEmpty();
        poisonSeq.set(3);
        projection.rebuild().await().onFailure(cause -> fail("rebuild refused: " + cause.message()));
        var afterRebuild = replayStatus();

        assertThat(afterRebuild.generation()).isEqualTo(1L);
        assertThat(afterRebuild.rebuilding()).as("REBUILDING over [0, 5] on partition 0").containsOnlyKeys(PARTITION);
        assertThat(afterRebuild.rebuilding().get(PARTITION).throughOffset()).as("captured head = last visible offset")
                  .isEqualTo(5L);
        // The checkpoint-put trigger restarts the consumer inside the rewind's own apply, so by the time
        // rebuild() resolves (after the committed read-back) offsets 0 and 1 may already be replayed. The
        // poison offset 2 cannot have been passed: it needs the dead letter first.
        assertThat(afterRebuild.rebuilding().get(PARTITION).nextOffset()).as("replay started at 0 and has not passed the poison offset")
                  .isBetween(0L, 2L);
        var token = afterRebuild.currentRewind().unwrap();

        awaitLive(20_000);
        assertThat(model()).as("seq 3 dead-lettered and SKIPPED on the committed cursor; 4, 5, 6 applied in order")
                  .isEqualTo(Option.some(12456L));
        var entries = deadLettersForGroup();

        assertThat(entries).as("exactly ONE dead letter for the poison replay offset — a second one is the cadence gap the forced commit closes")
                  .hasSize(1);
        assertThat(entries.getFirst().offset()).isEqualTo(2L);
        assertThat(entries.getFirst().attemptCount()).isEqualTo(5);
        assertThat(committedEpoch()).as("the rewound consumer commits under the rewind token")
                  .isEqualTo(Option.some(NodeReplayCursor.epochOf(token)));
        // LIVE is observed on the forced commit at 3; the acks of 4, 5, 6 reach KV through the follow-up the
        // forced request scheduled (one interval after the commit at 3 persists). Budgeted generously: a
        // full-module run on a shared host missed 5s once (committed still 3 at 6.8s), and the property is
        // "lands without a further event", not "lands within N ms".
        awaitCommittedCursor(6L, 20_000);
        poisonSeq.set(-1);
        publishAll(7, 7);
        awaitModel(124567L, 15_000);
        assertThat(deadLettersForGroup()).as("live writes admitted after LIVE; no Rebuilding cascade").hasSize(1);
    }

    /// The fence, on the real applier: a zombie's checkpoint stamped with the pre-rewind epoch is refused, so
    /// the rewound cursor stands. Dropping `EpochBearing` from the checkpoint value turns this red.
    ///
    /// The setUp consumer is detached first: this test drives the applier alone. A live consumer restarted
    /// by the rewind's own apply commits its catch-up checkpoint (offset 0, the rewound epoch) on its own
    /// thread, and the applier accepts a same-epoch write at a lower offset, so that commit could land
    /// after the test's put of 3 and turn the read-back into `Some(0)`.
    @Test
    void zombieCheckpoint_atTheOldEpoch_isRefusedByTheApplier() {
        var rewound = RewindEpoch.rewindEpoch(INCARNATION, 1L, 1L);

        manager.stop();
        runtime.close();
        applyNow(checkpoint(6L, RewindEpoch.NONE));
        assertThat(committedCursor()).as("control: the pre-rewind checkpoint landed").isEqualTo(Option.some(6L));
        applyNow(checkpoint(0L, rewound));
        assertThat(committedCursor()).as("the rewind lowered the cursor").isEqualTo(Option.some(0L));
        applyNow(checkpoint(6L, RewindEpoch.NONE));
        assertThat(committedCursor()).as("the zombie's put at the old epoch is REFUSED by the applier")
                  .isEqualTo(Option.some(0L));
        assertThat(committedEpoch()).isEqualTo(Option.some(rewound));
        applyNow(checkpoint(3L, rewound));
        assertThat(committedCursor()).as("the rewound consumer's own same-epoch checkpoint is accepted")
                  .isEqualTo(Option.some(3L));
    }

    /// Ruling (know 504ee397f): a pre-restart consumer's put under the old rewind epoch is refused AND that
    /// consumer is detached by `restartRewound` in the SAME apply — asserted on the runtime's delivery
    /// state right after the rewind's apply, not on the refused put alone. The rewind record's KV
    /// notification runs the manager's reconcile inside the apply (`onCheckpointPut` → `reconcile` →
    /// `restartRewound` → `abandon`), so when `rebuild()` resolves the subscription that ran under
    /// `RewindEpoch.NONE` is gone: the only subscription for the group either already runs under the
    /// minted epoch or is still fetching its cursor. Nothing else observable distinguishes the zombie from
    /// its successor — the consumer key is the same — so the epoch on the live snapshot IS the assertion.
    /// Its late put at the old epoch is then refused by the applier and leaves the committed epoch alone.
    @Test
    void rewind_detachesTheZombieInTheSameApply_andRefusesItsLateCheckpoint() throws InterruptedException {
        publishAll(1, 6);
        awaitModel(123456L, 15_000);
        // No committed-cursor control here: six events inside the first 500 ms on a partition that then
        // goes quiet leave NO checkpoint (#1385); the zombie's late put below is what lands one at NONE.
        var before = subscriptionsForGroup();

        assertThat(before).as("control: one live consumer, never rewound, cursor fetched").hasSize(1);
        assertThat(before.getFirst().rewindEpoch()).isEqualTo(RewindEpoch.NONE);
        assertThat(before.getFirst().awaitingCursorFetch()).isFalse();
        projection.rebuild().await().onFailure(cause -> fail("rebuild refused: " + cause.message()));
        var token = replayStatus().currentRewind().unwrap();
        var epoch = NodeReplayCursor.epochOf(token);
        var after = subscriptionsForGroup();

        assertThat(after).as("exactly one subscription for the group right after the rewind's apply: %s", after).hasSize(1);
        assertThat(after.getFirst().awaitingCursorFetch() || after.getFirst().rewindEpoch().equals(epoch))
                  .as("the NONE-epoch consumer is detached in the rewind's own apply; what remains is its successor (fetching, or running under %s): %s",
                      epoch,
                      after.getFirst())
                  .isTrue();
        assertThat(after.getFirst().rewindEpoch().equals(RewindEpoch.NONE) && !after.getFirst().awaitingCursorFetch())
                  .as("a consumer still running under NONE after the apply is the zombie: %s", after.getFirst())
                  .isFalse();
        applyNow(checkpoint(6L, RewindEpoch.NONE));
        assertThat(committedEpoch()).as("the zombie's late checkpoint at the old epoch is refused by the applier")
                  .isEqualTo(Option.some(epoch));
        awaitLive(20_000);
        assertThat(model()).isEqualTo(Option.some(123456L));
    }

    private StreamCursorCheckpointValue checkpointAtEpoch(long sequence) {
        return StreamCursorCheckpointValue.streamCursorCheckpointValue(6L,
                                                                       selfToken(),
                                                                       RewindEpoch.rewindEpoch(INCARNATION, sequence, 1L));
    }

    private void awaitStarted(long maxMs) {
        PollUntil.pollUntil(this::startedConsumers, started -> started == 1, Duration.ofMillis(maxMs))
                 .assertMet("the consumer started once its fetch landed");
        assertThat(subscriptionsForGroup()).as("exactly one consumer, and it is not fetching").hasSize(1);
    }

    private long startedConsumers() {
        return subscriptionsForGroup().stream()
                                      .filter(snapshot -> !snapshot.awaitingCursorFetch())
                                      .count();
    }

    /// #1400 (the RED pin, red at the base: the old store stays REBUILDING at offset 0). A rebuild requested here whose
    /// partition then moves to another assignee: this node's consumer is gone (detached first, like the zombie test, so
    /// nothing local commits), the committed assignment names another node, and that node's consumer resumes under the
    /// rewind's epoch. Its accepted checkpoints are the group's committed cursor, and the store hosted here follows it:
    /// partway through it stays REBUILDING at that cursor, and past the captured head it goes LIVE. LIVE is not a complete
    /// model (#3736): the model here is still empty, pinned below.
    @Test
    void assignmentMovedAwayMidRebuild_oldStoreLeavesRebuilding_whenTheGroupsCommittedCursorPassesTheHead() throws InterruptedException {
        publishAll(1, 6);
        awaitModel(123456L, 15_000);
        manager.stop();
        runtime.close();
        projection.rebuild().await().onFailure(cause -> fail("rebuild refused: " + cause.message()));
        var rewound = NodeReplayCursor.epochOf(replayStatus().currentRewind().unwrap());

        assertThat(replayStatus().rebuilding()).as("control: REBUILDING over [0, 5], and nothing local consumes").containsOnlyKeys(PARTITION);
        assertThat(nextOffset()).as("control: no replay write, no local commit").isEqualTo(Option.some(0L));
        var oldToken = selfToken();

        applyNow(assignmentTo(OTHER));
        applyNow(checkpoint(3L, rewound));
        awaitNextOffset(3L, 10_000);
        assertThat(replayStatus().isLive()).as("the cursor is still inside the captured range").isFalse();
        // Only an ACCEPTED put is the group's committed cursor: the deposed assignee's late checkpoint, under its old token,
        // is refused by the applier, emits no notification, and so cannot carry the store past the head.
        applyNow(checkpoint(6L, oldToken, rewound));
        assertThat(committedCursor()).as("control: the deposed assignee's put was refused").isEqualTo(Option.some(3L));
        assertThat(nextOffset()).as("a refused put does not move the store").isEqualTo(Option.some(3L));
        applyNow(checkpoint(6L, rewound));
        awaitLive(10_000);
        assertThat(model()).as("#3736 tripwire on the CURRENT behaviour: LIVE means the rebuild is over for the group, not that this"
                               + " node's model is complete; the old store went LIVE over the model the rebuild's reset cleared."
                               + " When #3736 lands, flip this to the rebuilt model")
                  .isEqualTo(Option.none());
    }

    /// #1400: a store that already finished its rebuild, on a node whose assignment then moved, is not disturbed by the
    /// new assignee's checkpoints: LIVE stays LIVE and the model stands.
    @Test
    void assignmentMovedAwayAfterTheRebuildWentLive_oldStoreStaysLiveAndKeepsItsModel() throws InterruptedException {
        publishAll(1, 6);
        awaitModel(123456L, 15_000);
        projection.rebuild().await().onFailure(cause -> fail("rebuild refused: " + cause.message()));
        awaitLive(20_000);
        awaitModel(123456L, 15_000);
        awaitCommittedCursor(6L, 20_000);
        var rewound = committedEpoch().unwrap();

        manager.stop();
        runtime.close();
        applyNow(assignmentTo(OTHER));
        applyNow(checkpoint(7L, rewound));
        awaitCommittedCursor(7L, 10_000);
        assertThat(replayStatus().isLive()).isTrue();
        assertThat(model()).isEqualTo(Option.some(123456L));
    }

    /// #1400 STATED LIMIT, an enabled tripwire on the current behaviour: the old store follows the group's cursor only
    /// under its OWN rewind token. A LATER rebuild requested on another node voids that token (a strictly newer epoch is
    /// committed), so the new assignee's checkpoints under it no longer move this store, which stays REBUILDING, truthfully:
    /// it holds a generation nobody completes. Fixing that needs the store to learn of its own supersession (an SPI change,
    /// not made here); when it lands, flip the final assertion to LIVE or to a retired state and delete this note.
    @Test
    void assignmentMovedAway_thenALaterRebuildElsewhere_leavesTheOldStoreRebuildingUnderTheVoidedToken() throws InterruptedException {
        publishAll(1, 6);
        awaitModel(123456L, 15_000);
        manager.stop();
        runtime.close();
        projection.rebuild().await().onFailure(cause -> fail("rebuild refused: " + cause.message()));
        var rewound = NodeReplayCursor.epochOf(replayStatus().currentRewind().unwrap());
        var later = RewindEpoch.rewindEpoch(INCARNATION, 2L, 1L);

        applyNow(assignmentTo(OTHER));
        applyNow(checkpoint(3L, rewound));
        awaitNextOffset(3L, 10_000);
        applyNow(checkpoint(0L, later));
        applyNow(checkpoint(6L, later));
        assertThat(committedEpoch()).as("control: the later rewind epoch is the committed one").isEqualTo(Option.some(later));
        assertThat(committedCursor()).as("control: the group's cursor is past the captured head").isEqualTo(Option.some(6L));
        assertThat(nextOffset()).as("LIMIT (see the javadoc): the checkpoints under the voided token are not followed; the store stays REBUILDING at 3")
                  .isEqualTo(Option.some(3L));
    }

    private List<StreamConsumerRuntime.SubscriptionSnapshot> subscriptionsForGroup() {
        return runtime.subscriptions()
                      .stream()
                      .filter(snapshot -> snapshot.streamName().equals(TOPIC_STREAM) && snapshot.partition() == PARTITION && snapshot.consumerGroup().equals(GROUP))
                      .toList();
    }

    /// #3283 round 2: a stale FOUND on a forwarding node. The last FOUND says epoch 5, but the checkpoint was deleted and
    /// recreated at epoch 0 since (with the node's local cursor gone with it), which the applier's rewind fence does not
    /// cover. The stale epoch restarts the consumer; the restart abandons it without a flush and re-fetches the cursor
    /// from committed state, so it resumes at the recreated cursor, and once a read sent after the change has answered
    /// there is no further restart.
    @Test
    void forwardingNode_staleFoundAfterTheCheckpointWasRecreated_resumesAtTheRecreatedCursor_andRestartsNoFurther() throws InterruptedException {
        publishAll(1, 6);
        awaitModel(123456L, 15_000);
        awaitCommittedCursor(6L, 20_000);

        recreateCheckpointAt(2L);
        assertThat(committedCursor()).as("control: the checkpoint was deleted and recreated at 2, the applier did not refuse either write")
                  .isEqualTo(Option.some(2L));
        forwardingEpochs.set(true);
        passUntilEpochReadsSent(1);
        var consumerEpoch = subscriptionsForGroup().getFirst().rewindEpoch();
        var answerEpoch = RewindEpoch.rewindEpoch(INCARNATION, 5L, 1L);

        assertThat(consumerEpoch).as("the re-attached consumer runs at the recreated checkpoint's epoch").isEqualTo(RewindEpoch.NONE);
        assertThat(answerEpoch.isStrictlyAfter(consumerEpoch)).as("restart cause: the answer's epoch %s is newer than the running consumer's epoch %s",
                                                                  answerEpoch,
                                                                  consumerEpoch)
                                                              .isTrue();
        epochReads.getFirst()
                  .succeed(List.of(Option.some(StreamCursorCheckpointValue.streamCursorCheckpointValue(6L, selfToken(), answerEpoch))));
        passUntilEpochReadsSent(2);
        verify(managedRuntime, times(1)).abandon(TOPIC_STREAM, PARTITION, GROUP);
        awaitCommittedCursor(6L, 20_000);

        answerEpochReadFromCommittedState(1);
        passUntilEpochReadsSent(3);
        answerEpochReadFromCommittedState(2);
        passUntilEpochReadsSent(4);
        verify(managedRuntime, times(1)).abandon(TOPIC_STREAM, PARTITION, GROUP);
        assertThat(committedEpoch()).isEqualTo(Option.some(RewindEpoch.NONE));
    }

    /// #3835: ONE stale FOUND restarts the consumer ONCE, however many passes run before a later read answers. The read
    /// sent by the restarting pass stays unanswered here, so every pass in between acts on the same stale epoch; the
    /// restarted consumer has fetched its cursor by then (its epoch is the recreated one), so each of those passes sees it
    /// "rewound behind" the stale epoch. Before #3835 each pass abandoned the restarted consumer again. In production the
    /// same happens whenever the answer of the read sent after the restart has not been recorded when a pass starts.
    @Test
    void forwardingNode_staleFound_restartsTheConsumerOnce_whateverNumberOfPassesRunBeforeALaterReadAnswers() throws InterruptedException {
        publishAll(1, 6);
        awaitModel(123456L, 15_000);
        awaitCommittedCursor(6L, 20_000);

        recreateCheckpointAt(2L);
        forwardingEpochs.set(true);
        passUntilEpochReadsSent(1);
        epochReads.getFirst().succeed(List.of(Option.some(checkpointAtEpoch(5L))));
        passUntilEpochReadsSent(2);
        verify(managedRuntime, times(1)).abandon(TOPIC_STREAM, PARTITION, GROUP);
        awaitCommittedCursor(6L, 20_000);

        manager.reconcile();
        manager.reconcile();
        manager.reconcile();

        verify(managedRuntime, times(1)).abandon(TOPIC_STREAM, PARTITION, GROUP);
        assertThat(epochReads).as("the passes between sent no read: the second is still outstanding").hasSize(2);
    }

    /// #3835: the once-per-epoch memory ends when a later read answers anything else. A checkpoint that reads epoch 5, then
    /// the recreated epoch, then epoch 5 again is a new rewind to the same epoch value, and it restarts the consumer again.
    @Test
    void forwardingNode_theSameEpochAnsweredAgainAfterAnotherAnswer_restartsTheConsumerAgain() throws InterruptedException {
        publishAll(1, 6);
        awaitModel(123456L, 15_000);
        awaitCommittedCursor(6L, 20_000);

        recreateCheckpointAt(2L);
        forwardingEpochs.set(true);
        passUntilEpochReadsSent(1);
        epochReads.getFirst().succeed(List.of(Option.some(checkpointAtEpoch(5L))));
        passUntilEpochReadsSent(2);
        awaitCommittedCursor(6L, 20_000);
        assertThat(abandonsOfTheGroup()).as("the first answer restarted the consumer once").isEqualTo(1);

        answerEpochReadFromCommittedState(1);
        passUntilEpochReadsSent(3);
        manager.reconcile();
        epochReads.get(2).succeed(List.of(Option.some(checkpointAtEpoch(5L))));
        PollUntil.pollUntil(this::reconcileAndCountAbandons, abandons -> abandons >= 2, Duration.ofSeconds(10))
                 .assertMet("epoch 5 answered again after the recreated epoch restarted the consumer again");
    }

    /// #3853: [#passUntilEpochReadsSent] waits for the count-th read, however many passes that takes. The first three passes run while
    /// the node is a core and read its own committed state, so they send nothing; the node forwards from the fourth. A wait that
    /// returned after one pass (the sent count not read) would return with no read sent. Mutant t5: the sent supplier constant MAX.
    @Test
    void passUntilEpochReadsSent_theFirstPassesSendNoRead_keepsPassingUntilTheReadIsSent() throws InterruptedException {
        publishAll(1, 6);
        awaitModel(123456L, 15_000);
        awaitCommittedCursor(6L, 20_000);
        passesBeforeForwarding.set(3);

        passUntilEpochReadsSent(1);

        assertThat(forwardingEpochs).describedAs("the passes ran until the node forwarded").isTrue();
        assertThat(epochReads).describedAs("the wait returned only after the first read was sent, and the extra pass sent no second").hasSize(1);
    }

    private long reconcileAndCountAbandons() {
        manager.reconcile();

        return abandonsOfTheGroup();
    }

    private long abandonsOfTheGroup() {
        return Mockito.mockingDetails(managedRuntime)
                      .getInvocations()
                      .stream()
                      .filter(invocation -> invocation.getMethod().getName().equals("abandon"))
                      .count();
    }

    /// #3283 round 2: a consumer still fetching its cursor has no epoch yet and is left alone, however much newer the
    /// committed one is: it picks the committed epoch up when its fetch lands. The restarted consumer's fetch is held
    /// here, so passes that read a strictly newer epoch run while it is awaiting; none of them restarts it again.
    @Test
    void forwardingNode_consumerStillFetchingItsCursor_isNotRestartedAgainByANewerCommittedEpoch() throws InterruptedException {
        publishAll(1, 6);
        awaitModel(123456L, 15_000);
        awaitCommittedCursor(6L, 20_000);

        localCursors.holdFetches();
        forwardingEpochs.set(true);
        passUntilEpochReadsSent(1);
        epochReads.getFirst().succeed(List.of(Option.some(checkpointAtEpoch(5L))));
        passUntilEpochReadsSent(2);
        verify(managedRuntime, times(1)).abandon(TOPIC_STREAM, PARTITION, GROUP);
        assertThat(subscriptionsForGroup()).as("the restarted consumer is fetching its cursor")
                                           .allMatch(StreamConsumerRuntime.SubscriptionSnapshot::awaitingCursorFetch);

        epochReads.get(1).succeed(List.of(Option.some(checkpointAtEpoch(5L))));
        passUntilEpochReadsSent(3);
        epochReads.get(2).succeed(List.of(Option.some(checkpointAtEpoch(5L))));
        passUntilEpochReadsSent(4);

        assertThat(subscriptionsForGroup()).as("still fetching: nothing restarted it")
                                           .allMatch(StreamConsumerRuntime.SubscriptionSnapshot::awaitingCursorFetch);
        verify(managedRuntime, times(1)).abandon(TOPIC_STREAM, PARTITION, GROUP);

        localCursors.releaseFetches();
        awaitStarted(20_000);
    }

    /// rev1369 probe B: a FRESH store after a committed rewind (node restart, or the assignee moved). A
    /// process-local mint restarts at 1/1 — equal to the committed 1/1 — so the put is accepted at an equal
    /// epoch, the running consumer is never restarted (`restartRewound` needs strictly newer) and its next
    /// checkpoint drives the EMPTY rebuilt model LIVE. Minting from committed state gives a strictly newer
    /// token: the consumer restarts and the fresh store is rebuilt.
    @Test
    void freshStoreAfterACommittedRewind_mintsAStrictlyNewerEpoch_andRestartsTheConsumer() throws InterruptedException {
        publishAll(1, 6);
        awaitModel(123456L, 15_000);
        projection.rebuild().await().onFailure(cause -> fail("first rebuild refused: " + cause.message()));
        awaitLive(20_000);
        awaitModel(123456L, 15_000);
        awaitCommittedEpoch(RewindEpoch.rewindEpoch(INCARNATION, 1L, 1L), 20_000);
        // The assignee's slice restarts: the registration goes with it, and a NEW store (generation 0)
        // comes back. Whatever the store counts, the committed epoch is 1/1.
        registry.unregister(ARTIFACT.base(), TOPIC_STREAM);
        var freshStore = InMemoryProjectionStore.<Long> inMemoryProjectionStore();

        projection = support.attach(ARTIFACT.base(),
                                    TOPIC_STREAM,
                                    Option.none(),
                                    Projection.projection(TOPIC)
                                              .into(freshStore, _ -> MODEL_KEY)
                                              .apply(DurableProjectionRebuildTest::fold)
                                              .withClaims(InMemoryProjectionClaims.inMemoryProjectionClaims(),
                                                          TimeSpan.timeSpan(30).seconds()))
                            .unwrap();
        assertThat(freshStore.read(MODEL_KEY).await().unwrap()).as("control: the fresh store is empty")
                  .isEqualTo(Option.none());
        projection.rebuild().await().onFailure(cause -> fail("second rebuild refused: " + cause.message()));
        var minted = freshStore.replayStatus().await().unwrap().currentRewind().unwrap();

        assertThat(NodeReplayCursor.epochOf(minted).isStrictlyAfter(RewindEpoch.rewindEpoch(INCARNATION, 1L, 1L))).as("minted strictly after the committed 1/1, from committed state: %s",
                                                                                                         minted)
                  .isTrue();
        awaitCommittedEpoch(NodeReplayCursor.epochOf(minted), 20_000);
        var deadline = System.currentTimeMillis() + 20_000;

        while (!freshStore.read(MODEL_KEY).await().unwrap().filter(value -> value == 123456L).isPresent() && System.currentTimeMillis() < deadline) {
            TimeUnit.MILLISECONDS.sleep(50);
        }

        assertThat(freshStore.read(MODEL_KEY).await().unwrap()).as("the consumer restarted under the new epoch and rebuilt the FRESH store")
                  .isEqualTo(Option.some(123456L));
        assertThat(freshStore.replayStatus().await().unwrap().isLive()).isTrue();
    }

    /// rev1369 pin (2): an equal-epoch rewind record is REFUSED by the applier (it mints its epoch, so
    /// equal is stale), and `rebuild()` reports the refusal instead of Success. The race: another rebuild of
    /// the group committed the same next epoch between this one's mint and its put.
    @Test
    void equalEpochRewindPut_isRefusedByTheApplier_andRebuildReportsIt() throws InterruptedException {
        publishAll(1, 3);
        awaitModel(123L, 15_000);
        var racingCursor = new RacingCursor(projection.replayCursor());
        var racing = projection.withReplayCursor(racingCursor);
        var outcome = racing.rebuild().await();

        assertThat(outcome.isFailure()).as("the losing rebuild is refused, never Success: %s", outcome).isTrue();
        assertThat(outcome.fold(Cause::message, _ -> "")).contains("not committed");
        // The competitor's record restarts the consumer, whose same-epoch checkpoints are accepted — so
        // what is committed is the competitor's record or a checkpoint at ITS epoch, never OUR rewind
        // record (same epoch, `rewind = true`, a later timestamp).
        var committed = committed(StreamCursorCheckpointKey.streamCursorCheckpointKey(TOPIC_STREAM, PARTITION, GROUP)).unwrap();

        assertThat(committed.rewindEpoch()).isEqualTo(racingCursor.competitor.rewindEpoch());
        assertThat(committed.rewind() && committed.commitTimestamp() != racingCursor.competitor.commitTimestamp()).as("our equal-epoch rewind record never committed: %s",
                                                                                                                      committed)
                  .isFalse();
    }

    /// #4334: a consumer checkpoint minted after the rewind and decided before it makes the applier refuse the rewind as older. The
    /// rewind is submitted again and the rebuild ends as if it had not been overtaken.
    @Test
    void rebuild_whoseRewindIsOvertakenByANewerCheckpoint_submitsItAgain_andGoesLive() throws InterruptedException {
        publishAll(1, 3);
        awaitModel(123L, 15_000);
        overtakes.set(1);
        projection.rebuild().await().onFailure(cause -> fail("the overtaken rewind must be submitted again: " + cause.message()));
        assertThat(refusedRewinds).as("control: the applier refused the first submission").hasValue(1);
        awaitLive(20_000);
        assertThat(model()).isEqualTo(Option.some(123L));
    }

    /// #4334: a rebuild whose rewind gives up has cleared the read model already, so it must be repeatable: nothing of the failed one
    /// refuses the next, which rebuilds the whole model.
    @Test
    void rebuild_afterOneWhoseRewindGaveUp_isAccepted_andGoesLive() throws InterruptedException {
        publishAll(1, 3);
        awaitModel(123L, 15_000);
        overtakes.set(DecidedWrite.MAX_SUBMISSIONS);

        var givenUp = projection.rebuild().await();

        givenUp.onSuccess(_ -> fail("every submission of the rewind was refused"))
               .onFailure(cause -> assertThat(cause).isInstanceOf(NodeReplayCursor.RewindError.RewindNotSettled.class));
        assertThat(refusedRewinds).as("control: the applier refused each submission").hasValue(DecidedWrite.MAX_SUBMISSIONS);
        assertThat(replayStatus().isLive()).as("the model is cleared and nothing replays it").isFalse();

        projection.rebuild().await().onFailure(cause -> fail("the repeated rebuild was refused: " + cause.message()));
        awaitLive(20_000);
        assertThat(model()).isEqualTo(Option.some(123L));
    }

    /// Between the mint and the put, a competing rebuild commits a rewind record under the SAME epoch.
    private final class RacingCursor implements Projection.ReplayCursor {
        private final StreamCursorCheckpointValue competitor = new StreamCursorCheckpointValue(0L, 1L, selfToken(), INCARNATION, 1L, 1L, true, Epoch.ZERO);
        private final Projection.ReplayCursor real;

        private RacingCursor(Projection.ReplayCursor real) {
            this.real = real;
        }

        @Override
        public Promise<ProjectionStore.ReplayRange> capture() {
            return real.capture();
        }

        @Override
        public Promise<RewindToken> mintRewindToken(long generation) {
            return real.mintRewindToken(generation);
        }

        @Override
        public Promise<Unit> rewind(ProjectionStore.ReplayRange range, RewindToken token) {
            applyNow(new KVCommand.Put<AetherKey, AetherValue>(StreamCursorCheckpointKey.streamCursorCheckpointKey(TOPIC_STREAM,
                                                                                                                   PARTITION,
                                                                                                                   GROUP),
                                                               competitor));
            assertThat(NodeReplayCursor.epochOf(token)).as("control: both minted the same next epoch")
                      .isEqualTo(competitor.rewindEpoch());

            return real.rewind(range, token);
        }
    }

    /// rev1369 MEDIUM: after a CLEAN rebuild (no dead letter, no further event) the replay lands inside one
    /// cadence, so nothing would checkpoint the rebuilt head — the committed cursor would sit at the rewind
    /// offset. The rewound consumer's catch-up pass requests one.
    @Test
    void cleanRebuild_commitsTheRebuiltHead_withoutAFurtherEvent() throws InterruptedException {
        publishAll(1, 6);
        awaitModel(123456L, 15_000);
        projection.rebuild().await().onFailure(cause -> fail("rebuild refused: " + cause.message()));
        awaitLive(20_000);
        assertThat(model()).isEqualTo(Option.some(123456L));
        assertThat(deadLettersForGroup()).isEmpty();
        awaitCommittedCursor(6L, 5_000);
        assertThat(committedEpoch()).isEqualTo(Option.some(RewindEpoch.rewindEpoch(INCARNATION, 1L, 1L)));
    }

    /// The rewind record's own apply restarts the consumer (`onCheckpointPut` → `restartRewound`), and that
    /// consumer's first checkpoint, at the minted epoch, is an ordinary next commit. When it lands between
    /// the rewind's apply and `rebuild()`'s read-back, the committed value is no longer the rewind record,
    /// though the rewind DID commit. The read-back then reported `RewindNotCommitted` ("the cluster cursor carries
    /// epoch 0/1/1", the token's own epoch). This was the full-run flake of the `rebuild refused` tests.
    /// Here the interleaving is forced on the consensus thread instead of waiting for it.
    @Test
    void rewindCommitted_thenOvertakenByTheRestartedConsumersCheckpoint_beforeTheReadBack_isReportedCommitted() throws InterruptedException {
        publishAll(1, 6);
        awaitModel(123456L, 15_000);
        var rewindRecordCommitted = new AtomicReference<Boolean>();

        afterRewind.set(() -> {
            var record = committed(StreamCursorCheckpointKey.streamCursorCheckpointKey(TOPIC_STREAM, PARTITION, GROUP)).unwrap();

            rewindRecordCommitted.set(record.rewind());
            kv.process(kv.createBatch(List.of(checkpoint(record.committedOffset(), record.rewindEpoch()))));
        });
        var outcome = projection.rebuild().await();

        assertThat(rewindRecordCommitted.get()).as("control: the rewind record itself committed, then was overtaken").isTrue();
        assertThat(committed(StreamCursorCheckpointKey.streamCursorCheckpointKey(TOPIC_STREAM, PARTITION, GROUP)).unwrap().rewind())
                  .as("control: the read-back saw the overtaking checkpoint, not the rewind record")
                  .isFalse();
        assertThat(outcome.isSuccess()).as("a rewind that committed is reported committed: %s", outcome).isTrue();
        awaitLive(20_000);
        assertThat(model()).isEqualTo(Option.some(123456L));
    }

    /// Resume order is `(epoch, offset)`: a stale-high local cursor from before the rewind loses to the
    /// rewound cluster cursor, however low. `max(local, cluster)` on the offset turns this red.
    @Test
    void resume_prefersTheRewoundClusterCursor_overAStaleHighLocalOne() {
        var rewound = RewindEpoch.rewindEpoch(INCARNATION, 1L, 1L);

        localCursors.commit(GROUP, TOPIC_STREAM, PARTITION, 6L, assignmentEpoch(), RewindEpoch.NONE).await();
        applyNow(checkpoint(0L, rewound));
        var resumed = cursorStore.fetchCursor(GROUP, TOPIC_STREAM, PARTITION, assignmentEpoch()).await().unwrap();

        assertThat(resumed).isEqualTo(Option.some(ConsumerCursorStore.Cursor.cursor(0L, rewound)));
    }

    // ---- #3285: a worker's view of the cursor -------------------------------------------------
    //
    // `workerView` cuts this node's reads and notifications by the production ReplicaFilter; the core applier is the real one. Each
    // test below pins the invariant: no reader presents a local read or a local notification as the committed cursor. The fixture
    // builds `support` and the hook's follow tick by hand and hands them [#authority], built by the production
    // `CommittedCursorRead.byRole` the way `StreamAssembly` builds it (pinned in `WorkerProjectionCursorWiringTest`); its remote
    // arm answers from the core's applier, as a forwarded Get does.

    /// #3285 (1). A worker rebuild completes: the rewind that the core committed is witnessed by the authoritative read, not by a
    /// notification the worker never receives. Mutation: restore the local read as the witness's source and this goes red.
    @Test
    void workerRebuild_rewindIsWitnessedByTheAuthoritativeRead_completes() throws InterruptedException {
        publishAll(1, 6);
        awaitModel(123456L, 15_000);
        awaitCommittedCursor(6L, 20_000);
        becomeWorker();
        var outcome = projection.rebuild().await();

        assertThat(outcome.isSuccess()).as("#3285 (1): a worker-hosted rebuild whose rewind committed on the core completes; got %s", outcome).isTrue();
        assertThat(coreCommitted(CHECKPOINT_KEY).filter(record -> record.rewindEpoch().isStrictlyAfter(RewindEpoch.NONE)).isPresent())
                  .as("control: the core holds the rewind record")
                  .isTrue();
    }

    /// #3285 (R2). The mint on a worker is strictly newer than the epoch the core committed.
    @Test
    void workerMint_afterACommittedRewind_isStrictlyNewerThanTheCommittedEpoch() throws InterruptedException {
        var committedRewind = committedRewindOnTheCore();

        becomeWorker();
        var minted = NodeReplayCursor.epochOf(projection.replayCursor().mintRewindToken(1L).await().unwrap());

        assertThat(minted.isStrictlyAfter(committedRewind)).as("#3285 (R2): minted %s must be strictly after the committed %s", minted, committedRewind).isTrue();
    }

    /// #3285 (R2, failure input): a mint whose committed-epoch read FAILS fails with that cause; it is never taken as "none committed",
    /// which would mint an epoch the applier refuses silently. Mutation: recover the failed read to an absent answer; the mint succeeds.
    @Test
    void workerMint_whenTheCommittedReadIsUnreadable_failsWithThatCause_notAsNoneCommitted() throws InterruptedException {
        committedRewindOnTheCore();
        becomeWorker();
        remoteFault.set(Causes.cause("committed read down"));
        var minted = projection.replayCursor().mintRewindToken(1L).await();

        assertThat(minted.isFailure()).as("an unreadable read fails the mint: %s", minted).isTrue();
        assertThat(minted.fold(Cause::message, _ -> "")).contains("committed read down");
    }

    /// #3285 (R1, failure input): the rewind witness whose read answers ABSENT (no notification, no committed record found) reports the
    /// rewind as not committed; absent is never committed. Mutation: treat an absent read as committed; the rebuild then reports Success.
    @Test
    void workerRebuild_whenTheAuthoritativeReadAnswersAbsent_reportsTheRewindNotCommitted() throws InterruptedException {
        publishAll(1, 6);
        awaitModel(123456L, 15_000);
        awaitCommittedCursor(6L, 20_000);
        becomeWorker();
        remoteAbsent.set(true);
        var outcome = projection.rebuild().await();

        assertThat(outcome.isFailure()).as("an absent read is not a committed rewind: %s", outcome).isTrue();
        assertThat(outcome.fold(Cause::message, _ -> "")).contains("not committed");
    }

    /// #3883 TRIPWIRE for #3885 (the class: a plain Put returns no outcome for the write itself, so a worker has no evidence of its
    /// own write). The same-epoch overtake on a WORKER: the rewind record commits, the restarted consumer's checkpoint at the same
    /// epoch overtakes it before the worker's authoritative read is answered, and the worker, which is sent no put notification,
    /// judges the write by the read's value. It asserts TODAY's behaviour (`RewindNotCommitted` for a rewind that committed). When
    /// #3885 gives the write its own outcome, this goes red: delete it and enable [#workerRebuild_whenAConsumerCheckpointOvertakesTheRewindRecordBeforeTheRead_isStillCommitted].
    @Test
    void workerRebuild_whenAConsumerCheckpointOvertakesTheRewindRecordBeforeTheRead_tripwire_reportsNotCommittedToday() throws InterruptedException {
        var outcome = workerRebuildOvertakenBeforeTheRead();

        assertThat(outcome.isFailure()).as("#3885 tripwire: today a worker reports a committed rewind as not committed; if this is red, enable the twin and delete this: %s", outcome).isTrue();
        assertThat(outcome.fold(Cause::message, _ -> "")).contains("not committed");
    }

    /// #3883 / #3885: the assertion the tripwire above stands in for. A rewind that committed is reported committed on a worker.
    @Disabled("#3885: a worker has no evidence of its own write; enable when the write's own outcome is the evidence")
    @Test
    void workerRebuild_whenAConsumerCheckpointOvertakesTheRewindRecordBeforeTheRead_isStillCommitted() throws InterruptedException {
        var outcome = workerRebuildOvertakenBeforeTheRead();

        assertThat(outcome.isSuccess()).as("the rewind committed; an overtaking checkpoint at its epoch must not read as not committed: %s", outcome).isTrue();
    }

    /// The overtake is forced on the consensus thread (the fixture's `afterRewind` seam, a direct `kv.process`: awaiting an apply from
    /// that thread would wait on its own queue), as the core twin `rewindCommitted_thenOvertakenByTheRestartedConsumersCheckpoint_...`
    /// forces it. Its two controls hold in both callers: the rewind record committed, then the core held the overtaking checkpoint.
    private Result<Unit> workerRebuildOvertakenBeforeTheRead() throws InterruptedException {
        publishAll(1, 6);
        awaitModel(123456L, 15_000);
        awaitCommittedCursor(6L, 20_000);
        becomeWorker();
        var rewindRecordCommitted = new AtomicReference<Boolean>();

        afterRewind.set(() -> {
            var record = coreCommitted(CHECKPOINT_KEY).unwrap();

            rewindRecordCommitted.set(record.rewind());
            kv.process(kv.createBatch(List.of(checkpoint(record.committedOffset(), record.rewindEpoch()))));
        });
        var outcome = projection.rebuild().await(TimeSpan.timeSpan(60).seconds());

        assertThat(rewindRecordCommitted.get()).as("control: the rewind record itself committed, then was overtaken").isTrue();
        assertThat(coreCommitted(CHECKPOINT_KEY).unwrap().rewind()).as("control: the core now holds the overtaking checkpoint").isFalse();

        return outcome;
    }

    /// This node becomes a worker in the state production reaches: its reads and notifications are cut by the replica filter, and its
    /// epoch source is the forwarding one (`forwardingEpochs`), as `StreamAssembly` builds it on a worker.
    private void becomeWorker() {
        workerView.set(true);
        forwardingEpochs.set(true);
    }

    private RewindEpoch committedRewindOnTheCore() throws InterruptedException {
        publishAll(1, 6);
        awaitModel(123456L, 15_000);
        projection.rebuild().await().onFailure(cause -> fail("first rebuild refused: " + cause.message()));
        var committedRewind = RewindEpoch.rewindEpoch(INCARNATION, 1L, 1L);

        awaitCommittedEpoch(committedRewind, 20_000);

        return committedRewind;
    }

    /// #3285 (R4). A worker-hosted store follows the group's committed cursor (the same shape as
    /// `assignmentMovedAwayMidRebuild_oldStoreLeavesRebuilding_whenTheGroupsCommittedCursorPassesTheHead`).
    @Test
    void workerOldStore_assignmentMovedAwayMidRebuild_followsTheGroupsCommittedCursor() throws InterruptedException {
        var rewound = movedAwayMidRebuildOnAWorker();

        applyNow(checkpoint(3L, rewound));
        awaitNextOffset(3L, 5_000);
        assertThat(deferredTicks).as("one follow tick, armed at assembly").hasSize(1);
        assertThat(followReads.get()).as("the follow came from the tick's authoritative read").isPositive();
    }

    /// #3285 (R4, failure input): a CORE with a REBUILDING projection whose assignment moved away learns the group's committed cursor from
    /// the put notification, and issues zero follow reads although the armed tick fires meanwhile: a read there would be a second way.
    /// Mutation: follow regardless of the role (`followOnWorker` without its guard); the tick then reads while the store is REBUILDING.
    @Test
    void coreOldStore_assignmentMovedAwayMidRebuild_learnsTheCursorFromTheNotification_andIssuesNoFollowRead() throws InterruptedException {
        publishAll(1, 6);
        awaitModel(123456L, 15_000);
        manager.stop();
        runtime.close();
        projection.rebuild().await().onFailure(cause -> fail("rebuild refused: " + cause.message()));
        var rewound = NodeReplayCursor.epochOf(replayStatus().currentRewind().unwrap());

        applyNow(assignmentTo(OTHER));
        applyNow(checkpoint(3L, rewound));
        awaitNextOffset(3L, 5_000);

        assertThat(replayStatus().rebuilding()).as("control: still REBUILDING, so a tick would have read").containsOnlyKeys(PARTITION);
        PollUntil.pollUntil(tickRoleChecks::get, count -> count >= 3, Duration.ofSeconds(10))
                 .assertMet("control: the armed tick fired on the core, so a read would have happened");
        assertThat(followReads.get()).as("a core issues no follow read").isZero();
    }

    /// The rebuild ran with the core's view (what a fixed worker rebuild leaves behind), then this node became a worker and the
    /// partition moved to another assignee.
    private RewindEpoch movedAwayMidRebuildOnAWorker() throws InterruptedException {
        publishAll(1, 6);
        awaitModel(123456L, 15_000);
        manager.stop();
        runtime.close();
        projection.rebuild().await().onFailure(cause -> fail("rebuild refused: " + cause.message()));
        var rewound = NodeReplayCursor.epochOf(replayStatus().currentRewind().unwrap());

        becomeWorker();
        applyNow(assignmentTo(OTHER));

        return rewound;
    }

    // ---- fixture -------------------------------------------------------------------------------
    private StreamConsumerManager wireManager(TopicSubscriptionRegistry topics) {
        var handler = InvocationHandler.invocationHandler(SELF, mock(ClusterNetwork.class));
        var bridge = DefaultSliceBridge.defaultSliceBridge(ARTIFACT, () -> List.of(subscriber()), sliceCodec);

        handler.registerSlice(ARTIFACT, bridge);
        var invoker = SliceInvoker.sliceInvoker(SELF,
                                                mock(ClusterNetwork.class),
                                                EndpointRegistry.endpointRegistry(),
                                                handler,
                                                mock(Serializer.class),
                                                mock(Deserializer.class),
                                                mock(DeploymentManager.class));
        StreamConsumerManager.SlicePlacement placement = _ -> Map.of(SELF, SliceState.ACTIVE);

        managedRuntime = mock(StreamConsumerRuntime.class, delegatesTo(runtime));

        return StreamConsumerManager.streamConsumerManager(StreamConsumerRegistry.streamConsumerRegistry(),
                                                           managedRuntime,
                                                           invoker,
                                                           handler,
                                                           nodeCodec,
                                                           new SelfOwnsEverything(),
                                                           placement,
                                                           SELF,
                                                           TopicGroupDeclarationSource.topicGroupDeclarationSource(topics,
                                                                                                                   _ -> true),
                                                           authority(),
                                                           CommittedCursorRead.committedEpochs(forwardingEpochs::get,
                                                                                               this::committed,
                                                                                               CommittedCursorRead.consensusReads(this::pendingEpochRead)));
    }

    private Promise<List<Object>> pendingEpochRead(List<KVCommand<AetherKey>> commands) {
        var reply = Promise.<List<Object>> promise();

        epochReads.add(reply);

        return reply;
    }

    /// Runs passes until the `count`-th epoch read is sent, then one more pass that acts on every answer that freed the slot.
    /// The contract and why the sending pass is not the one to act is at [SlotPasses].
    private void passUntilEpochReadsSent(int count) {
        SlotPasses.passUntilSent(this::reconcileAndReturnUnit, epochReads::size, count, Duration.ofSeconds(10));
    }

    private Unit reconcileAndReturnUnit() {
        manager.reconcile();
        forwardWhenCountdownEnds();

        return Unit.unit();
    }

    private void forwardWhenCountdownEnds() {
        if (passesBeforeForwarding.get() > 0 && passesBeforeForwarding.decrementAndGet() == 0) {
            forwardingEpochs.set(true);
        }
    }

    /// The committed checkpoint as a core answers the epoch read: one Get answer for the one held key.
    private void answerEpochReadFromCommittedState(int index) {
        epochReads.get(index).succeed(List.of(committed(CHECKPOINT_KEY)));
    }

    /// #1271: this node is the leader, so the manager's own writer commits the assignment through the
    /// real applier; every node's admission (here, this one's) reads the committed record.
    private StreamConsumerManager.AssignmentAuthority authority() {
        return StreamConsumerManager.AssignmentAuthority.assignmentAuthority(this::committedAssignment,
                                                                             ConsumerAssignmentWriter.consumerAssignmentWriter(() -> true,
                                                                                                                               () -> Epoch.epoch(1L, 1L, 0L),
                                                                                                                               HlcClock.hlcClock(SELF),
                                                                                                                               this::committedAssignment),
                                                                             this::applyAll,
                                                                             () -> true);
    }

    /// The slice's durable subscriber: the generated-adapter shape (a [ContextualEvent] parameter) delegating
    /// to the ATTACHED projection. The poison arm refuses BEFORE the fold, like a fold that throws would.
    private SliceMethod<Unit, ContextualEvent> subscriber() {
        return new SliceMethod<>(ON_PROJECTION_EVENT,
                                 this::onProjectionEvent,
                                 new TypeToken<Unit>() {},
                                 new TypeToken<ContextualEvent>() {});
    }

    private Promise<Unit> onProjectionEvent(ContextualEvent contextual) {
        var event = (AppEvent) contextual.event();

        attempts.incrementAndGet();
        if (event.seq() == poisonSeq.get()) {
            return Causes.cause("poison: seq " + event.seq()).promise();
        }

        return projection.onEvent(event, contextual.context());
    }

    private static final class SelfOwnsEverything implements StreamConsumerManager.PartitionOwnership {
        @Override
        public Option<Integer> partitionCount(String streamName) {
            return Option.some(1);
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

    private static void subscribe(TopicSubscriptionRegistry topics) {
        var key = TopicSubscriptionKey.topicSubscriptionKey(ResourceAddress.resourceAddress(TOPIC_ADDRESS).unwrap(),
                                                            ARTIFACT,
                                                            ON_PROJECTION_EVENT,
                                                            SELF);

        topics.onSubscriptionPut(new ValuePut<>(new KVCommand.Put<>(key,
                                                                    TopicSubscriptionValue.topicSubscriptionValue(SELF)),
                                                Option.none()));
    }

    /// Consensus stand-in: commands are applied in order on one thread, asynchronously to the caller —
    /// a commit issued from inside a KV notification never re-enters the applier.
    private Promise<Unit> applyAll(List<KVCommand<AetherKey>> commands) {
        return Promise.promise(promise -> consensus.execute(() -> {
            kv.process(kv.createBatch(commands));
            afterRewindApply(commands);
            promise.succeed(Unit.unit());
        }));
    }

    /// The rewind's writer: the applier's answers, or its refusal of the submission. While [#overtakes] is above zero, a checkpoint
    /// minted after the rewind is applied before it.
    private Promise<List<Object>> applyRewind(List<KVCommand<AetherKey>> commands) {
        return Promise.promise(promise -> consensus.execute(() -> {
            var batch = kv.createBatch(commands);

            overtakeRewind(commands);
            var outcome = kv.<Object> applyCommitted(batch, rewindSlot.incrementAndGet())
                            .onFailure(_ -> refusedRewinds.incrementAndGet());

            afterRewindApply(commands);
            promise.resolve(outcome);
        }));
    }

    private void overtakeRewind(List<KVCommand<AetherKey>> commands) {
        if (commands.stream().anyMatch(DurableProjectionRebuildTest::isRewindRecord) && overtakes.getAndUpdate(left -> Math.max(0, left - 1)) > 0) {
            kv.process(kv.createBatch(List.of(checkpoint(3L, committedEpoch().or(RewindEpoch.NONE)))));
        }
    }

    /// When armed, the next applied batch that carries a rewind record is followed, on the consensus thread and
    /// before the writer learns its batch was applied, by `afterRewind` — the next commit a real cluster can order
    /// between a rewind's apply and the rewinder's read-back.
    private void afterRewindApply(List<KVCommand<AetherKey>> commands) {
        if (commands.stream().anyMatch(DurableProjectionRebuildTest::isRewindRecord)) {
            Option.option(afterRewind.getAndSet(null)).onPresent(Runnable::run);
        }
    }

    private static boolean isRewindRecord(KVCommand<AetherKey> command) {
        return command instanceof KVCommand.Put<AetherKey, ?> put && put.value() instanceof StreamCursorCheckpointValue value && value.rewind();
    }

    private Promise<Unit> apply(KVCommand<AetherKey> command) {
        return applyAll(List.of(command));
    }

    /// A checkpoint under this node's committed assignment token at `epoch`.
    private KVCommand<AetherKey> checkpoint(long offset, RewindEpoch epoch) {
        return checkpoint(offset, selfToken(), epoch);
    }

    private static KVCommand<AetherKey> checkpoint(long offset, AssignmentToken token, RewindEpoch epoch) {
        return ClusterCursorStore.checkpointCommand(StreamCursorCheckpointKey.streamCursorCheckpointKey(TOPIC_STREAM, PARTITION, GROUP),
                                                    offset,
                                                    token,
                                                    epoch,
                                                    NO_OWNER_RECORD_EPOCH);
    }

    private void applyNow(KVCommand<AetherKey> command) {
        apply(command).await().onFailure(cause -> fail(cause.message()));
    }

    /// The checkpoint of a recreated life, reached in the production order (#3856). The applier refuses to delete a record
    /// whose token is the committed assignment's, so the consumer is abandoned (the quorum-loss path, no flush), the
    /// assignment moves away (the old checkpoint is a dead life's record), the delete is applied and its premise asserted,
    /// then the assignment comes back at a newer epoch and the cursor is recreated under the new token.
    private void recreateCheckpointAt(long offset) {
        manager.abandonAll();
        applyNow(assignmentTo(OTHER, 1L));
        applyNow(removeCheckpoint());
        assertThat(committed(CHECKPOINT_KEY)).as("premise: the checkpoint is absent before it is recreated").isEqualTo(Option.none());
        localCursors.forget();
        applyNow(assignmentTo(SELF, 2L));
        applyNow(checkpoint(offset, RewindEpoch.NONE));
        clearInvocations(managedRuntime);
    }

    /// The applier refuses a witnessless `Remove` of a fenced value, so the delete carries the committed value as its witness.
    private KVCommand<AetherKey> removeCheckpoint() {
        return new KVCommand.Remove<>(CHECKPOINT_KEY, Option.<Object> some(committed(CHECKPOINT_KEY).unwrap()));
    }

    private Option<StreamCursorCheckpointValue> committed(StreamCursorCheckpointKey key) {
        return workerView.get() && ReplicaFilter.replicaFilter().excludes(key)
               ? Option.none()
               : coreCommitted(key);
    }

    /// What the core's applier holds, whatever this node's view is.
    private Promise<Option<StreamCursorCheckpointValue>> remoteAnswer(StreamCursorCheckpointKey key) {
        var fault = remoteFault.get();

        return fault != null
               ? fault.promise()
               : Promise.success(remoteAbsent.get()
                                 ? Option.<StreamCursorCheckpointValue> none()
                                 : coreCommitted(key));
    }

    private Option<StreamCursorCheckpointValue> coreCommitted(StreamCursorCheckpointKey key) {
        return kv.getTyped(key, StreamCursorCheckpointValue.class);
    }

    /// A notification reaches this node's routes unless it is a worker's and the production filter excludes the key.
    private void ifReceivedHere(ValuePut<?, ?> put, Consumer<ValuePut<?, ?>> route) {
        if (!workerView.get() || !ReplicaFilter.replicaFilter().excludes(put.cause().key())) {
            route.accept(put);
        }
    }

    /// #1400: the assignment record moved to `assignee` at a strictly newer epoch, so every checkpoint under the old token
    /// is refused and the committed token (`selfToken()`, the committed record's) is the new assignee's.
    private static KVCommand<AetherKey> assignmentTo(NodeId assignee) {
        return assignmentTo(assignee, 1L);
    }

    private static KVCommand<AetherKey> assignmentTo(NodeId assignee, long epochSequence) {
        return new KVCommand.Put<AetherKey, AetherValue>(ASSIGNMENT_KEY,
                                                         ConsumerAssignmentValue.consumerAssignmentValue(assignee,
                                                                                                         Epoch.epoch(1L, 1L, epochSequence),
                                                                                                         2L,
                                                                                                         HlcTimestamp.ZERO,
                                                                                                         Option.none()));
    }

    private Option<Long> nextOffset() {
        return Option.option(replayStatus().rebuilding().get(PARTITION)).map(replay -> replay.nextOffset());
    }

    private void awaitNextOffset(long expected, long maxMs) {
        PollUntil.pollUntil(this::nextOffset, offset -> offset.filter(value -> value == expected).isPresent(), Duration.ofMillis(maxMs))
                 .assertMet("next replay offset " + expected + "; status " + replayStatus());
    }

    private Option<Long> committedCursor() {
        return committed(StreamCursorCheckpointKey.streamCursorCheckpointKey(TOPIC_STREAM, PARTITION, GROUP)).map(StreamCursorCheckpointValue::committedOffset);
    }

    private Option<RewindEpoch> committedEpoch() {
        return committed(StreamCursorCheckpointKey.streamCursorCheckpointKey(TOPIC_STREAM, PARTITION, GROUP)).map(StreamCursorCheckpointValue::rewindEpoch);
    }

    private void publishAll(int fromSeq, int toSeq) {
        for (var seq = fromSeq; seq <= toSeq; seq++) {
            publish(new AppEvent(seq));
        }
    }

    private void publish(AppEvent event) {
        var appended = new AtomicReference<Long>();

        new DurableTopicPublisher<AppEvent>(sliceCodec, singlePublisher(captured -> append(captured, appended))).publish(event)
                                                                                                                .await()
                                                                                                                .onFailure(cause -> fail(cause.message()));
    }

    /// #1342 made `publishBatch` abstract; this fixture publishes one envelope at a time, so the batch form
    /// answers each event as published and is never reached (same adapter as `DurableTopicContextDeliveryTest`).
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

    private Promise<Unit> append(TopicEventEnvelope envelope, AtomicReference<Long> offset) {
        return partitions.publishLocal(TOPIC_STREAM,
                                       PARTITION,
                                       nodeCodec.encode(envelope),
                                       System.currentTimeMillis())
                         .onSuccess(offset::set)
                         .async()
                         .mapToUnit();
    }

    private Option<Long> model() {
        return store.read(MODEL_KEY)
                    .await()
                    .unwrap();
    }

    private ReplayStatus replayStatus() {
        return store.replayStatus()
                    .await()
                    .unwrap();
    }

    private List<DeadLetterEntry> deadLettersForGroup() {
        return deadLetters.read(TOPIC_STREAM, 100)
                          .await()
                          .unwrap()
                          .stream()
                          .filter(entry -> entry.failingGroup()
                                                .equals(GROUP))
                          .toList();
    }

    private void awaitModel(long expected, long maxMs) throws InterruptedException {
        var deadline = System.currentTimeMillis() + maxMs;

        while (!model().filter(value -> value == expected).isPresent() && System.currentTimeMillis() < deadline) {
            TimeUnit.MILLISECONDS.sleep(50);
        }

        assertThat(model()).as("model within " + maxMs + "ms (attempts so far: " + attempts.get() + ")")
                  .isEqualTo(Option.some(expected));
    }

    private void awaitCommittedCursor(long expected, long maxMs) throws InterruptedException {
        var deadline = System.currentTimeMillis() + maxMs;

        while (!committedCursor().filter(value -> value == expected).isPresent() && System.currentTimeMillis() < deadline) {
            TimeUnit.MILLISECONDS.sleep(50);
        }

        assertThat(committedCursor()).as("committed cursor within " + maxMs + "ms").isEqualTo(Option.some(expected));
    }

    private void awaitCommittedEpoch(RewindEpoch expected, long maxMs) throws InterruptedException {
        var deadline = System.currentTimeMillis() + maxMs;

        while (!committedEpoch().filter(expected::equals).isPresent() && System.currentTimeMillis() < deadline) {
            TimeUnit.MILLISECONDS.sleep(50);
        }

        assertThat(committedEpoch()).as("committed epoch within " + maxMs + "ms").isEqualTo(Option.some(expected));
    }

    private void awaitLive(long maxMs) throws InterruptedException {
        var deadline = System.currentTimeMillis() + maxMs;

        while (!replayStatus().isLive() && System.currentTimeMillis() < deadline) {
            TimeUnit.MILLISECONDS.sleep(50);
        }

        assertThat(replayStatus().isLive()).as("LIVE within " + maxMs
                                              + "ms; status " + replayStatus()
                                              + ", model " + model()
                                              + ", dead letters " + deadLettersForGroup().size())
                  .isTrue();
    }

    /// The node-local half of the cluster store, in memory: a cursor per key carrying the assignment epoch
    /// it was written under and its rewind epoch, like the 40-byte disk block; a fenced fetch answers only
    /// for the tenure it was written under (#1271).
    private static final class InMemoryClusterCursorStore implements ConsumerCursorStore {
        private record Stored(Cursor cursor, Option<Epoch> assignmentEpoch) {}

        private final Map<String, Stored> cursors = new ConcurrentHashMap<>();
        private volatile Promise<Unit> fetchGate = Promise.unitPromise();

        /// Fetches of a fenced cursor stay pending until [#releaseFetches].
        void holdFetches() {
            fetchGate = Promise.<Unit> promise();
        }

        void releaseFetches() {
            fetchGate.succeed(Unit.unit());
        }

        /// The node's local cursors are gone (the group was deleted with its checkpoint).
        void forget() {
            cursors.clear();
        }

        @Override
        public Promise<CommitOutcome> commit(String consumerGroup, String streamName, int partition, long offset) {
            cursors.put(consumerGroup + "/" + streamName + "/" + partition, new Stored(Cursor.unrewound(offset), Option.none()));

            return Promise.success(CommitOutcome.persisted());
        }

        @Override
        public Promise<CommitOutcome> commit(String consumerGroup,
                                             String streamName,
                                             int partition,
                                             long offset,
                                             Epoch assignmentEpoch,
                                             RewindEpoch rewindEpoch) {
            cursors.put(consumerGroup + "/" + streamName + "/" + partition,
                        new Stored(Cursor.cursor(offset, rewindEpoch), Option.some(assignmentEpoch)));

            return Promise.success(CommitOutcome.persisted());
        }

        @Override
        public Promise<Option<Long>> fetch(String consumerGroup, String streamName, int partition) {
            return Promise.success(Option.option(cursors.get(consumerGroup + "/" + streamName + "/" + partition))
                                         .map(stored -> stored.cursor().offset()));
        }

        @Override
        public Promise<Option<Cursor>> fetchCursor(String consumerGroup, String streamName, int partition, Epoch assignmentEpoch) {
            return fetchGate.map(_ -> Option.option(cursors.get(consumerGroup + "/" + streamName + "/" + partition))
                                           .filter(stored -> stored.assignmentEpoch().filter(assignmentEpoch::equals).isPresent())
                                           .map(Stored::cursor));
        }
    }

    private static Serializer stubSerializer() {
        return new Serializer() {
            @Override
            public <T> void write(ByteBuf byteBuf, T object) {}
        };
    }

    private static Deserializer stubDeserializer() {
        return new Deserializer() {
            @Override
            public <T> T read(ByteBuf byteBuf) {
                return null;
            }
        };
    }
}
