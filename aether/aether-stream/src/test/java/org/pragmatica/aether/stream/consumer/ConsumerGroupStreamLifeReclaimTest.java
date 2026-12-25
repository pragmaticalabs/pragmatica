// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.stream.consumer;

import io.netty.buffer.ByteBuf;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.pragmatica.aether.slice.StreamConfig;
import org.pragmatica.aether.slice.generation.Epoch;
import org.pragmatica.aether.slice.kvstore.AetherKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.ConsumerGroupKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.StreamConfigKey;
import org.pragmatica.aether.slice.kvstore.AetherValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.ConsumerGroupTombstone;
import org.pragmatica.aether.slice.kvstore.AetherValue.ConsumerGroupValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.StreamConfigValue;
import org.pragmatica.cluster.node.ClusterNode;
import org.pragmatica.cluster.state.kvstore.KVCommand;
import org.pragmatica.cluster.state.kvstore.KVStore;
import org.pragmatica.cluster.state.kvstore.KVStoreNotification.ValuePut;
import org.pragmatica.cluster.state.kvstore.KVStoreNotification.ValueRemove;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.leader.LeaderNotification.LeaderChange;
import org.pragmatica.consensus.topology.TopologyManager;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Unit;
import org.pragmatica.messaging.MessageRouter;
import org.pragmatica.serialization.Deserializer;
import org.pragmatica.serialization.Serializer;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import org.apache.logging.log4j.Level;
import org.pragmatica.lang.utils.Causes;
import org.pragmatica.testlogging.LogCapture;

import static org.assertj.core.api.Assertions.assertThat;

/// #3041: the tombstones of a deleted stream, and of partitions a group no longer has, are reclaimed; the guard of the
/// stream's life keeps the reclaim sound. The coordinator drives a REAL [KVStore] that commits every batch at once.
///
/// The reclaim is wired to the node-local reaction to a committed removal of a stream's config, as `AetherNode` wires it.
/// (i): a `Remove` of the old life committing late, after a recreate, leaves the new life's records. (j): a leader change
/// between the delete and the reclaim still reclaims, by the new leader's activation sweep.
class ConsumerGroupStreamLifeReclaimTest {
    private static final NodeId SELF = new NodeId("leader-node");
    private static final NodeId NODE_A = new NodeId("node-a");
    private static final int PARTITIONS = 4;

    private MessageRouter.MutableRouter router;
    private KVStore<AetherKey, AetherValue> store;
    private ConsumerGroupRegistry registry;
    private ConsumerGroupCoordinator coordinator;
    private final List<KVCommand<AetherKey>> deferred = new ArrayList<>();
    private boolean deferRemovals;
    private boolean refuseRemovals;
    private long life = 10;

    @BeforeEach
    void setUp() {
        router = MessageRouter.mutable();

        store = new KVStore<>(router, stubSerializer(), stubDeserializer());
        registry = ConsumerGroupRegistry.consumerGroupRegistry();
        router.addRoute(ValuePut.class, this::route);
        router.addRoute(ValueRemove.class, this::routeRemove);
        coordinator = newCoordinator();
    }

    @SuppressWarnings("unchecked")
    private void route(ValuePut<?, ?> event) {
        if (event.cause().key() instanceof ConsumerGroupKey) {
            registry.onConsumerGroupPut((ValuePut<ConsumerGroupKey, AetherValue>) event);
            coordinator.onConsumerGroupPut((ValuePut<ConsumerGroupKey, AetherValue>) event);
        }
    }

    @SuppressWarnings("unchecked")
    private void routeRemove(ValueRemove<?, ?> event) {
        if (event.cause().key() instanceof ConsumerGroupKey) {
            registry.onConsumerGroupRemove((ValueRemove<ConsumerGroupKey, ConsumerGroupValue>) event);
        }
        if (event.cause().key() instanceof StreamConfigKey) {
            coordinator.onStreamConfigRemove((ValueRemove<StreamConfigKey, StreamConfigValue>) event);
        }
    }

    private void routeLeaderChange(LeaderChange change) {
        coordinator.onLeaderChange(change);
    }

    private ConsumerGroupCoordinator newCoordinator() {
        var created = ConsumerGroupCoordinator.consumerGroupCoordinator(immediateClusterNode(),
                                                                        registry,
                                                                        () -> Epoch.epoch(1L, 1L, 0L),
                                                                        StreamLives.committedIn(store));

        created.onLeaderChange(new LeaderChange(Option.some(SELF), true));

        return created;
    }

    private ClusterNode<KVCommand<AetherKey>> immediateClusterNode() {
        return new ClusterNode<>() {
            @Override
            public NodeId self() {
                return SELF;
            }

            @Override
            public TopologyManager topologyManager() {
                return null;
            }

            @Override
            public Promise<Unit> start() {
                return Promise.success(Unit.unit());
            }

            @Override
            public Promise<Unit> stop() {
                return Promise.success(Unit.unit());
            }

            @Override
            @SuppressWarnings("unchecked")
            public <R> Promise<List<R>> apply(List<KVCommand<AetherKey>> commands) {
                if (refuseRemovals && commands.stream().allMatch(KVCommand.Remove.class::isInstance)) {
                    deferred.addAll(commands);
                    return Causes.cause("older than the floor").promise();
                }
                if (deferRemovals && commands.stream().allMatch(KVCommand.Remove.class::isInstance)) {
                    deferred.addAll(commands);
                    return Promise.success((List<R>) List.of());
                }
                store.process(store.createBatch(commands));
                return Promise.success((List<R>) List.of());
            }
        };
    }

    @Test
    void joinThenLeave_onLiveStream_writesTheTombstones_g() {
        createStream("events");

        assertThat(coordinator.joinGroup("g", "events", PARTITIONS, "c1", NODE_A).isSuccess()).isTrue();
        assertThat(recordsOf("events")).as("the join commits an assignment per partition").hasSize(PARTITIONS);
        assertThat(coordinator.leaveGroup("g", "events", "c1").isSuccess()).isTrue();

        assertThat(tombstonesOf("events")).as("the last leave tombstones every partition, as at base")
                                          .hasSize(PARTITIONS);
    }

    @Test
    void join_forStreamNeverCreated_isRefused_f() {
        var joined = coordinator.joinGroup("g", "ghost", PARTITIONS, "c1", NODE_A);

        assertThat(joined.isFailure()).as("a join for a stream with no committed config is refused").isTrue();
        assertThat(recordsOf("ghost")).as("and nothing is committed for it").isEmpty();
    }

    @Test
    void join_forStreamDeleted_isRefused_f() {
        createStream("events");
        deleteStream("events");

        var joined = coordinator.joinGroup("g", "events", PARTITIONS, "c1", NODE_A);

        assertThat(joined.isFailure()).as("a join for a deleted stream is refused").isTrue();
        assertThat(recordsOf("events")).isEmpty();
    }

    @Test
    void leave_afterStreamDeleted_succeedsAndWritesNoTombstone_d() {
        createStream("events");
        coordinator.joinGroup("g", "events", PARTITIONS, "c1", NODE_A);
        deleteStream("events");

        assertThat(coordinator.leaveGroup("g", "events", "c1").isSuccess()).as("design-out: nothing can commit, so the leave is not an error")
                                                                           .isTrue();
        assertThat(tombstonesOf("events")).as("and no tombstone of the dead life is written").isEmpty();
    }

    @Test
    void streamDeleted_withTombstonedGroups_leavesNoTombstoneOfThatStream_a() {
        createStream("events");
        createStream("other");
        coordinator.joinGroup("g1", "events", PARTITIONS, "c1", NODE_A);
        coordinator.leaveGroup("g1", "events", "c1");
        coordinator.joinGroup("g2", "events", PARTITIONS, "c2", NODE_A);
        coordinator.leaveGroup("g2", "events", "c2");
        coordinator.joinGroup("g1", "other", PARTITIONS, "c1", NODE_A);
        coordinator.leaveGroup("g1", "other", "c1");

        deleteStream("events");

        assertThat(tombstonesOf("events")).as("no tombstone of the deleted stream remains").isEmpty();
        assertThat(tombstonesOf("other")).as("the live stream keeps its own").hasSize(PARTITIONS);
    }

    @Test
    void rejoinWithFewerPartitions_leavesNoStaleTombstoneBehindTheNewEpoch_b() {
        createStream("events");
        coordinator.joinGroup("g", "events", PARTITIONS, "c1", NODE_A);
        coordinator.leaveGroup("g", "events", "c1");
        coordinator.joinGroup("g", "events", 2, "c1", NODE_A);

        var rejoinEpoch = assignmentEpoch("events", 0);

        for (var partition = 2; partition < PARTITIONS; partition++) {
            var key = ConsumerGroupKey.consumerGroupKey("g", "events", partition);

            assertThat(store.get(key)
                            .map(ConsumerGroupStreamLifeReclaimTest::epochOf)
                            .or(rejoinEpoch))
                    .as("partition %d: gone, or superseded by an epoch not older than the rejoin", partition)
                    .isGreaterThanOrEqualTo(rejoinEpoch);
        }
    }

    @Test
    void churn_boundsTheTombstones_byGroupsTimesPartitionsOfLiveStreams_bound() {
        var streams = List.of("s0", "s1", "s2", "s3", "s4");
        var groups = List.of("g1", "g2");

        for (var stream : streams) {
            createStream(stream);
            for (var group : groups) {
                coordinator.joinGroup(group, stream, PARTITIONS, "c", NODE_A);
                coordinator.leaveGroup(group, stream, "c");
            }
        }
        deleteStream("s0");
        deleteStream("s1");
        deleteStream("s2");

        var liveStreams = 2;
        var bound = groups.size() * PARTITIONS * liveStreams;
        var tombstones = store.snapshot().values().stream().filter(ConsumerGroupTombstone.class::isInstance).count();

        assertThat(tombstones).as("tombstones <= groups x partitions of live streams").isLessThanOrEqualTo(bound);
    }

    @Test
    void lateRemoveOfTheOldLife_afterRecreate_leavesTheNewLifesRecords_i() {
        createStream("events");
        coordinator.joinGroup("g", "events", PARTITIONS, "c1", NODE_A);
        coordinator.leaveGroup("g", "events", "c1");
        deferRemovals = true;
        deleteStream("events");
        assertThat(deferred).as("the reclaim of the dead life was proposed, and has not committed yet")
                            .hasSize(PARTITIONS);
        createStream("events");
        coordinator.joinGroup("g", "events", PARTITIONS, "c2", NODE_A);
        deferRemovals = false;

        store.process(store.createBatch(List.copyOf(deferred)));

        assertThat(recordsOf("events")).as("the late Remove of the old life deleted nothing of the new life")
                                       .hasSize(PARTITIONS)
                                       .allSatisfy(entry -> assertThat(entry.getValue()).isInstanceOf(ConsumerGroupValue.class));
        assertThat(registry.recordsOf("events")).hasSize(PARTITIONS);
    }

    @Test
    void leaderChange_betweenDeleteAndReclaim_stillReclaims_bySweepOfTheNewLeader_j() {
        createStream("events");
        coordinator.joinGroup("g", "events", PARTITIONS, "c1", NODE_A);
        coordinator.leaveGroup("g", "events", "c1");
        deferRemovals = true;
        deleteStream("events");
        assertThat(deferred).as("the old leader proposed the reclaim and died before it committed")
                            .hasSize(PARTITIONS);
        assertThat(tombstonesOf("events")).hasSize(PARTITIONS);
        deferred.clear();
        deferRemovals = false;

        coordinator = newCoordinator();

        assertThat(recordsOf("events")).as("the new leader's activation sweep reclaimed the dead life").isEmpty();
        assertThat(registry.streamNames()).as("and the registry dropped in step").doesNotContain("events");
    }

    /// The control of the sweep (#3041): a new leader's activation sweep reclaims by life, so the records of a stream whose
    /// committed life they carry survive it.
    @Test
    void leaderChange_onALiveStream_sweepLeavesTheRecordsOfTheLiveLife_e() {
        createStream("events");
        coordinator.joinGroup("g", "events", PARTITIONS, "c1", NODE_A);

        coordinator = newCoordinator();

        assertThat(recordsOf("events")).as("the sweep removed nothing of the live life")
                                       .hasSize(PARTITIONS)
                                       .allSatisfy(entry -> assertThat(entry.getValue()).isInstanceOf(ConsumerGroupValue.class));
    }

    /// F1 (#3041 fix round 1), production order: the activation sweep runs on the router thread (a `LeaderChange` route, as
    /// `AetherNode` wires it) while the KV notification dispatcher thread commits and mirrors a recreate. The sweep has read the
    /// stream's life as absent (the delete committed); the recreate and the new life's records then commit and are mirrored; the
    /// sweep's next read finds the new life's records. A reclaim deletes only records of a life that is not the committed life
    /// of its stream when the deletion APPLIES, whatever the leader read when it decided.
    @Test
    void sweepRacingARecreate_leavesTheNewLifesRecords_f1() {
        createStream("events");
        coordinator.joinGroup("g", "events", PARTITIONS, "c1", NODE_A);
        coordinator.leaveGroup("g", "events", "c1");
        deferRemovals = true;
        deleteStream("events");
        deferred.clear();
        deferRemovals = false;
        var raced = new AtomicBoolean();

        coordinator = ConsumerGroupCoordinator.consumerGroupCoordinator(immediateClusterNode(),
                                                                        registry,
                                                                        () -> Epoch.epoch(1L, 2L, 0L),
                                                                        recreatingAfterTheFirstRead(raced));
        router.addRoute(LeaderChange.class, this::routeLeaderChange);
        onThread("leader-change-router", () -> router.route(new LeaderChange(Option.some(SELF), true)));

        assertThat(raced.get()).as("the race was staged").isTrue();
        assertThat(recordsOf("events")).as("the sweep removed nothing of the new life")
                                       .hasSize(PARTITIONS)
                                       .allSatisfy(entry -> assertThat(entry.getValue()).isInstanceOf(ConsumerGroupValue.class));
    }

    /// F5: a cold boot whose LeaderChange (local leader) is handled before the replay burst reaches the registry. The restored
    /// records of a dead life have no StreamConfig Remove in the burst (the key is absent), so the sweep that read an empty
    /// mirror is the only trigger and it is gone: the records must still be reclaimed once the burst is delivered. The order
    /// can occur: LeaderKey and ConsumerGroupKey share replay rank 0 (AetherNode.replayRank), so their order is the
    /// iteration order of the store's ConcurrentHashMap.
    @Test
    void coldBoot_leaderChangeBeforeTheReplay_stillReclaimsTheDeadLifesRecords_f5() {
        coldBoot(deadLifeSnapshot());

        router.route(new LeaderChange(Option.some(SELF), true));
        store.replayNotifications();

        assertThat(recordsOf("events")).as("the dead life's records were reclaimed after the burst").isEmpty();
        assertThat(registry.streamNames()).as("and the registry dropped in step").doesNotContain("events");
    }

    /// Control of F5: the same cold boot with the burst delivered BEFORE the LeaderChange is reclaimed by the activation sweep.
    @Test
    void coldBoot_replayBeforeTheLeaderChange_reclaimsTheDeadLifesRecords_f5Control() {
        coldBoot(deadLifeSnapshot());

        store.replayNotifications();
        router.route(new LeaderChange(Option.some(SELF), true));

        assertThat(recordsOf("events")).as("the sweep reclaimed the dead life").isEmpty();
        assertThat(registry.streamNames()).doesNotContain("events");
    }

    /// F5, assignments: the same cold boot where the dead life holds assignment values (its group never left), not tombstones.
    @Test
    void coldBoot_leaderChangeBeforeTheReplay_stillReclaimsTheDeadLifesAssignments_f5() {
        coldBoot(deadLifeAssignmentsSnapshot());

        router.route(new LeaderChange(Option.some(SELF), true));
        store.replayNotifications();

        assertThat(recordsOf("events")).as("the dead life's assignments were reclaimed after the burst").isEmpty();
        assertThat(registry.streamNames()).doesNotContain("events");
    }

    /// F5, stale life of a LIVE stream: the cold boot restores the committed new life's config and records, and the old life's
    /// records that were never reclaimed. The per-record trigger reclaims the old life's on arrival, whatever life is committed,
    /// and leaves the new life's.
    @Test
    void coldBoot_leaderChangeBeforeTheReplay_reclaimsTheStaleLifeOfALiveStream_f5() {
        coldBoot(staleLifeSnapshot());

        router.route(new LeaderChange(Option.some(SELF), true));
        store.replayNotifications();

        assertThat(recordsOf("events")).as("only the live life's records remain").hasSize(PARTITIONS)
                                       .allSatisfy(entry -> assertThat(((ConsumerGroupValue) entry.getValue()).streamIncarnation()).isEqualTo(life));
    }

    /// F5, leader gate: a node that is not the leader proposes nothing when the burst delivers a dead life's records.
    @Test
    void coldBoot_replayWithoutALeaderChange_proposesNoReclaim_f5() {
        coldBoot(deadLifeSnapshot());

        store.replayNotifications();

        assertThat(recordsOf("events")).as("a dormant coordinator reclaims nothing").hasSize(PARTITIONS);
    }

    /// #4334: a refused reclaim leaves the dead life's records until the next sweep, so the warning names each of them.
    @Test
    void refusedReclaim_isLogged_withEveryRecordKeyAndTheCause() {
        createStream("events");
        coordinator.joinGroup("g", "events", PARTITIONS, "c1", NODE_A);
        refuseRemovals = true;

        try (var logs = LogCapture.capture(ConsumerGroupCoordinator.class.getPackageName(), Level.ALL, false)) {
            deleteStream("events");
            var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);

            while (logs.messages().stream().noneMatch(line -> line.contains("Reclaim proposal failed"))) {
                assertThat(System.nanoTime() - deadline).as("the refused reclaim is logged").isNegative();
                Thread.onSpinWait();
            }

            assertThat(deferred).as("fixture: the reclaim was proposed").isNotEmpty();
            assertThat(logs.messages(Level.ERROR)).anySatisfy(line -> assertThat(line).contains("events")
                                                                                      .contains(deferred.getFirst().key().toString())
                                                                                      .contains("older than the floor"));
        }
    }

    /// F5, no overreach: a record of the committed life that arrives (a join) proposes no removal at all; the applier's fence
    /// would refuse it, but the trigger must not even ask.
    @Test
    void liveRecordArriving_proposesNoRemoval_f5() {
        createStream("events");
        deferRemovals = true;

        coordinator.joinGroup("g", "events", PARTITIONS, "c1", NODE_A);

        assertThat(deferred).as("no removal proposed for records of the committed life").isEmpty();
        assertThat(recordsOf("events")).hasSize(PARTITIONS);
    }

    /// F2 (m5): a delete whose reclaim never committed, then a recreate before the next sweep. The sweep removes the old
    /// life's records of the LIVE stream, and leaves the new life's.
    @Test
    void staleLifeRecords_ofALiveStream_areReclaimedByTheSweep_theLiveLifesStay_f2() {
        createStream("events");
        coordinator.joinGroup("old", "events", PARTITIONS, "c1", NODE_A);
        deferRemovals = true;
        deleteStream("events");
        deferred.clear();
        deferRemovals = false;
        createStream("events");
        coordinator.joinGroup("new", "events", PARTITIONS, "c2", NODE_A);
        assertThat(recordsOf("events")).as("both lives' records are present before the sweep").hasSize(2 * PARTITIONS);

        coordinator = newCoordinator();

        assertThat(recordsOfGroup("old", "events")).as("the dead life's records of the live stream were reclaimed").isEmpty();
        assertThat(recordsOfGroup("new", "events")).as("the live life's records stay")
                                                   .hasSize(PARTITIONS)
                                                   .allSatisfy(entry -> assertThat(entry.getValue()).isInstanceOf(ConsumerGroupValue.class));
    }

    /// F3 (m1), production path: the same Remove of the old life is proposed twice (the delete trigger and a sweep). The first
    /// copy commits and the mirror drops the records; the new life is then minted by a lagging term source, so its epoch ranks
    /// BELOW the old witness's. The late copy's epoch witness is current, so only the applier's life arm (`readsOtherLife`)
    /// keeps the new life's records.
    @Test
    void lateRemoveOfTheOldLife_whoseWitnessOutranksTheNewLifesEpoch_leavesTheNewLifesRecords_f3() {
        var term = new AtomicLong(9L);

        coordinator = ConsumerGroupCoordinator.consumerGroupCoordinator(immediateClusterNode(),
                                                                        registry,
                                                                        () -> Epoch.epoch(1L, term.get(), 0L),
                                                                        StreamLives.committedIn(store));
        coordinator.onLeaderChange(new LeaderChange(Option.some(SELF), true));
        createStream("events");
        coordinator.joinGroup("g", "events", PARTITIONS, "c1", NODE_A);
        var oldEpoch = assignmentEpoch("events", 0);
        deferRemovals = true;
        deleteStream("events");
        var late = List.copyOf(deferred);
        deferred.clear();
        deferRemovals = false;
        assertThat(late).as("the delete trigger proposed the reclaim of the old life").hasSize(PARTITIONS);
        store.process(store.createBatch(late));
        createStream("events");
        term.set(2L);
        assertThat(coordinator.joinGroup("g", "events", PARTITIONS, "c2", NODE_A).isSuccess()).isTrue();
        assertThat(assignmentEpoch("events", 0)).as("the new life ranks below the old witness").isLessThan(oldEpoch);

        store.process(store.createBatch(late));

        assertThat(recordsOf("events")).as("the late Remove of the old life deleted nothing of the new life")
                                       .hasSize(PARTITIONS)
                                       .allSatisfy(entry -> assertThat(entry.getValue()).isInstanceOf(ConsumerGroupValue.class));
    }

    private StreamLives recreatingAfterTheFirstRead(AtomicBoolean raced) {
        var committed = StreamLives.committedIn(store);

        return name -> readThenRecreate(committed, name, raced);
    }

    private Option<Long> readThenRecreate(StreamLives committed, String name, AtomicBoolean raced) {
        var read = committed.incarnationOf(name);

        if (raced.compareAndSet(false, true)) {
            onThread("kv-dispatcher", () -> recreateWithRecords(name));
        }
        return read;
    }

    private void recreateWithRecords(String name) {
        createStream(name);
        var puts = new ArrayList<KVCommand<AetherKey>>();

        for (var partition = 0; partition < PARTITIONS; partition++) {
            puts.add(new KVCommand.Put<AetherKey, AetherValue>(ConsumerGroupKey.consumerGroupKey("g", name, partition),
                                                               ConsumerGroupValue.consumerGroupValue(NODE_A,
                                                                                                     "c2",
                                                                                                     Epoch.epoch(1L, 2L, 100L),
                                                                                                     life)));
        }
        store.process(store.createBatch(puts));
    }

    /// The committed state of a node that held a stream's group records when the stream was deleted and whose reclaim never
    /// committed: the records without their StreamConfig.
    private Map<AetherKey, AetherValue> deadLifeSnapshot() {
        createStream("events");
        coordinator.joinGroup("g", "events", PARTITIONS, "c1", NODE_A);
        coordinator.leaveGroup("g", "events", "c1");
        deferRemovals = true;
        deleteStream("events");
        deferred.clear();
        deferRemovals = false;
        assertThat(recordsOf("events")).as("the dead life's records remain in the snapshot").hasSize(PARTITIONS);
        return Map.copyOf(store.snapshot());
    }

    /// Like [#deadLifeSnapshot()], but the group never left: the dead life holds assignment values.
    private Map<AetherKey, AetherValue> deadLifeAssignmentsSnapshot() {
        createStream("events");
        coordinator.joinGroup("g", "events", PARTITIONS, "c1", NODE_A);
        deferRemovals = true;
        deleteStream("events");
        deferred.clear();
        deferRemovals = false;
        assertThat(recordsOf("events")).as("the dead life's assignments remain in the snapshot").hasSize(PARTITIONS);
        return Map.copyOf(store.snapshot());
    }

    /// A stream deleted without its reclaim and recreated: the old life's group records and the new life's.
    private Map<AetherKey, AetherValue> staleLifeSnapshot() {
        createStream("events");
        coordinator.joinGroup("old", "events", PARTITIONS, "c1", NODE_A);
        deferRemovals = true;
        deleteStream("events");
        deferred.clear();
        deferRemovals = false;
        createStream("events");
        coordinator.joinGroup("new", "events", PARTITIONS, "c2", NODE_A);
        assertThat(recordsOf("events")).as("both lives' records are in the snapshot").hasSize(2 * PARTITIONS);
        return Map.copyOf(store.snapshot());
    }

    /// A fresh node: new router, store and registry, the snapshot installed silently, the coordinator dormant until a
    /// LeaderChange is routed. The burst is NOT replayed here.
    private void coldBoot(Map<AetherKey, AetherValue> snapshot) {
        router = MessageRouter.mutable();
        registry = ConsumerGroupRegistry.consumerGroupRegistry();
        store = new KVStore<>(router, stubSerializer(), snapshotDeserializer(snapshot));
        router.addRoute(ValuePut.class, this::route);
        router.addRoute(ValueRemove.class, this::routeRemove);
        router.addRoute(LeaderChange.class, this::routeLeaderChange);
        coordinator = ConsumerGroupCoordinator.consumerGroupCoordinator(immediateClusterNode(),
                                                                        registry,
                                                                        () -> Epoch.epoch(1L, 1L, 0L),
                                                                        StreamLives.committedIn(store));
        assertThat(store.restoreSnapshot(new byte[0]).isSuccess()).as("the snapshot installed").isTrue();
        assertThat(registry.streamNames()).as("a silent install notifies nothing").isEmpty();
    }

    private static void onThread(String name, Runnable task) {
        var executor = Executors.newSingleThreadExecutor(runnable -> new Thread(runnable, name));

        try {
            executor.submit(task).get(10, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError("interrupted while staging on " + name, e);
        } catch (ExecutionException | TimeoutException e) {
            throw new AssertionError("staged step failed on " + name, e);
        } finally {
            executor.shutdownNow();
        }
    }

    private List<Map.Entry<AetherKey, AetherValue>> recordsOfGroup(String groupId, String streamName) {
        return recordsOf(streamName).stream()
                                    .filter(entry -> entry.getKey() instanceof ConsumerGroupKey key && key.groupId().equals(groupId))
                                    .toList();
    }

    private static Deserializer snapshotDeserializer(Map<AetherKey, AetherValue> snapshot) {
        return new Deserializer() {
            @Override
            @SuppressWarnings("unchecked")
            public <T> T decode(byte[] bytes) {
                return (T) snapshot;
            }

            @Override
            public <T> T read(ByteBuf buffer) {
                return null;
            }
        };
    }

    private void createStream(String name) {
        life++;
        store.process(store.createBatch(List.of(new KVCommand.Put<AetherKey, AetherValue>(StreamConfigKey.streamConfigKey(name),
                                                                                           StreamConfigValue.streamConfigValue(StreamConfig.streamConfig(name)
                                                                                                                                           .withIncarnation(life))))));
    }

    private void deleteStream(String name) {
        store.process(store.createBatch(List.of(new KVCommand.Remove<AetherKey>(StreamConfigKey.streamConfigKey(name)))));
    }

    private List<Map.Entry<AetherKey, AetherValue>> recordsOf(String streamName) {
        return store.snapshot()
                    .entrySet()
                    .stream()
                    .filter(entry -> entry.getKey() instanceof ConsumerGroupKey key && key.streamName().equals(streamName))
                    .toList();
    }

    private List<Map.Entry<AetherKey, AetherValue>> tombstonesOf(String streamName) {
        return recordsOf(streamName).stream()
                                    .filter(entry -> entry.getValue() instanceof ConsumerGroupTombstone)
                                    .toList();
    }

    private Epoch assignmentEpoch(String streamName, int partition) {
        return store.get(ConsumerGroupKey.consumerGroupKey("g", streamName, partition))
                    .map(ConsumerGroupStreamLifeReclaimTest::epochOf)
                    .or(Epoch.epoch(0L, 0L, 0L));
    }

    private static Epoch epochOf(AetherValue value) {
        return switch (value) {
            case ConsumerGroupValue assignment -> assignment.epoch();
            case ConsumerGroupTombstone tombstone -> tombstone.epoch();
            default -> Epoch.epoch(0L, 0L, 0L);
        };
    }

    private static Serializer stubSerializer() {
        return new Serializer() {
            @Override
            public <T> void write(ByteBuf buffer, T value) {}
        };
    }

    private static Deserializer stubDeserializer() {
        return new Deserializer() {
            @Override
            public <T> T read(ByteBuf buffer) {
                return null;
            }
        };
    }
}
