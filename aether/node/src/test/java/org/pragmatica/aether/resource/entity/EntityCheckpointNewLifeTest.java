// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.resource.entity;

import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.locks.LockSupport;
import java.util.function.BooleanSupplier;

import org.pragmatica.aether.node.StreamEntityLogSubstrate;
import org.pragmatica.aether.slice.ReplicationFactors;
import org.pragmatica.aether.slice.kvstore.AetherKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.EntityCheckpointKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.StreamConfigKey;
import org.pragmatica.aether.slice.kvstore.AetherValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.EntityFoldCheckpointValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.StreamConfigValue;
import org.pragmatica.aether.stream.EvictionListener;
import org.pragmatica.aether.stream.StreamPartitionManager;
import org.pragmatica.aether.stream.segment.SegmentIndex;
import org.pragmatica.cluster.node.ClusterNode;
import org.pragmatica.cluster.state.kvstore.KVCommand;
import org.pragmatica.cluster.state.kvstore.KVStore;
import org.pragmatica.cluster.state.kvstore.KVStoreNotification.ValuePut;
import org.pragmatica.cluster.state.kvstore.KVStoreNotification.ValueRemove;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.topology.TopologyManager;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.io.TimeSpan;
import org.pragmatica.messaging.MessageRouter;
import org.pragmatica.serialization.Deserializer;
import org.pragmatica.serialization.Serializer;
import org.pragmatica.storage.BlockId;
import org.pragmatica.storage.MemoryTier;
import org.pragmatica.storage.MetadataStore;
import org.pragmatica.storage.StorageInstance;
import org.pragmatica.storage.StorageTier;
import org.pragmatica.storage.TierLevel;

import io.netty.buffer.ByteBuf;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.pragmatica.aether.stream.StreamPartitionManager.streamPartitionManager;
import static org.assertj.core.api.Assertions.assertThat;


/// #1657: a keyspace log destroyed and created again under the same name starts a new life at offset 0. The checkpoint pointer is fenced
/// to the highest offset it ever held, so a pointer left by the ended life would refuse every checkpoint of the new one below it.
///
/// The stream manager and the substrate share one KV store here, as on a node: what the destroy commits is what the next save reads.
class EntityCheckpointNewLifeTest {
    private static final String KEYSPACE = "orders";
    private static final String STREAM = "entity:orders";
    private static final int PARTITIONS = 2;
    private static final long ONE_GB = 1024L * 1024 * 1024;
    private static final TimeSpan WAIT = TimeSpan.timeSpan(15).seconds();
    private static final long OLD_CHECKPOINT = 5L;
    private static final long OLD_APPLIED = 9L;

    private KVStore<AetherKey, AetherValue> kv;
    private StreamPartitionManager manager;
    private HoldingTier tier;
    private StorageInstance storage;
    private EntityLogSubstrate substrate;
    /// Whether the store's notifications reach the manager.
    private volatile boolean delivering = true;

    /// Run when the driver asks for a save, before the substrate is entered.
    private Runnable beforeSave = () -> {};

    private Promise<?> lastSave;

    @BeforeEach
    void setUp() {
        var router = MessageRouter.mutable();

        router.addRoute(ValuePut.class, this::deliverPut);
        router.addRoute(ValueRemove.class, this::deliverRemove);
        kv = new KVStore<>(router, noopSerializer(), noopDeserializer());
        manager = streamPartitionManager(Long.MAX_VALUE, new ApplyingClusterNode());
        manager.committedConfigSource(name -> kv.getTyped(StreamConfigKey.streamConfigKey(name),
                                                          StreamConfigValue.class)
                                                .map(StreamConfigValue::config));
        tier = new HoldingTier();
        storage = StorageInstance.storageInstance("entity-new-life",
                                                  List.of(tier),
                                                  MetadataStore.inMemoryMetadataStore("entity-new-life"));
        substrate = StreamEntityLogSubstrate.streamEntityLogSubstrate(manager,
                                                                      (_, _) -> new StreamPartitionManager.ReplicaCatchupSource.CatchupView(0,
                                                                                                                                            true),
                                                                      null,
                                                                      new SegmentIndex(),
                                                                      EvictionListener.NOOP,
                                                                      storage,
                                                                      kv,
                                                                      this::apply);
    }

    @AfterEach
    void tearDown() {
        tier.hold = Option.none();
        manager.close();
        storage.shutdown();
    }

    @Test
    void aLogCreatedAgainUnderTheSameName_checkpointsFromItsOwnOffsets() {
        createLog();
        save(100L, "old life");
        assertThat(claim()).as("control: the pointer of the first life").isEqualTo(Option.some(100L));
        manager.destroyStream(STREAM).unwrap();
        createLog();
        assertThat(claim()).as("the new life reads no pointer of the ended one").isEqualTo(Option.none());
        save(5L, "new life");
        assertThat(claim()).as("a checkpoint below the ended life's offset is accepted").isEqualTo(Option.some(5L));
    }

    /// The block write of a checkpoint is still running when the log is destroyed and created again: its pointer names state of the ended
    /// life, so it is not published, and the block nothing names is deleted.
    @Test
    void aCheckpointWhoseBlockWriteStraddlesADestroy_publishesNoPointer_andDeletesItsBlock() {
        straddleADestroy();
    }

    /// As above, before the committed configs have been applied to the stream manager of this node: a created log is held here from the
    /// create on, and its life is known from then.
    @Test
    void aCheckpointStraddlingADestroy_publishesNoPointer_beforeTheConfigIsAppliedHere() {
        delivering = false;
        straddleADestroy();
    }

    private void straddleADestroy() {
        createLog();
        var release = Promise.<Unit> promise();

        tier.hold = Option.some(release);
        var straddling = substrate.saveCheckpoint(KEYSPACE, 0, 100L, snapshot("old life"));

        eventually("control: the block write is under way", () -> tier.puts.size() == 1);
        assertThat(straddling.isResolved()).as("control: the save waits for its block write").isFalse();
        manager.destroyStream(STREAM).unwrap();
        createLog();
        release.succeed(Unit.unit());
        assertThat(straddling.await().isSuccess()).as("nothing of this life is left to save, so the save is not retried")
                  .isTrue();
        assertThat(claim()).as("no pointer of the ended life in the new one").isEqualTo(Option.none());
        eventually("the block no pointer names is deleted", () -> tier.deletes.equals(tier.puts));
    }

    /// The other side of the check above: a save that stays inside one life publishes, however long its block write takes.
    @Test
    void aCheckpointWhoseBlockWriteIsSlow_publishesItsPointer_inTheSameLife() {
        createLog();
        var release = Promise.<Unit> promise();

        tier.hold = Option.some(release);
        var slow = substrate.saveCheckpoint(KEYSPACE, 0, 100L, snapshot("one life"));

        release.succeed(Unit.unit());
        assertThat(slow.await().isSuccess()).isTrue();
        assertThat(claim()).isEqualTo(Option.some(100L));
        assertThat(tier.deletes).isEmpty();
    }

    /// An entity stays loaded while its log is destroyed, and its fold holds writes no checkpoint has covered yet: the driver's next
    /// tick saves nothing.
    @Test
    void aLoadedEntityWhoseLogWasDestroyed_savesNoCheckpoint() {
        var loaded = loadAheadOfItsCheckpoint();

        manager.destroyStream(STREAM).unwrap();
        loaded.driver().tick();
        assertThat(loaded.saves()).as("no save after the destroy").containsExactly(OLD_CHECKPOINT);
        assertThat(claim()).isEqualTo(Option.none());
    }

    /// The same entity after the name was created again: nothing of the ended life is published, below or above the offsets it had
    /// reached, and the rebuilt fold holds the new log only.
    @Test
    void aLoadedEntityWhoseLogWasCreatedAgain_publishesNothingOfTheEndedLife() {
        var loaded = loadAheadOfItsCheckpoint();

        manager.destroyStream(STREAM).unwrap();
        createLog();
        loaded.driver().tick();
        assertThat(claim()).as("tick on the empty new log").isEqualTo(Option.none());
        assertThat(append("new", 3)).as("control: below the old checkpoint").isLessThan(OLD_CHECKPOINT);
        loaded.driver().tick();
        assertThat(claim()).as("tick below the old checkpoint").isEqualTo(Option.none());
        var head = append("new", 9);

        assertThat(head).as("control: above everything the ended life reached").isGreaterThan(OLD_APPLIED);
        loaded.driver().tick();
        assertThat(loaded.saves()).as("no save from the fold of the ended life").containsExactly(OLD_CHECKPOINT);
        assertThat(claim()).isEqualTo(Option.none());
        assertThat(loaded.fold().ready(0).await().isSuccess()).as("control: rebuilt").isTrue();
        assertThat(loaded.fold().get(0, "old").isPresent()).as("no state of the ended life").isFalse();
        assertThat(loaded.fold().get(0, "new").isPresent()).isTrue();
        loaded.driver().tick();
        eventually("the new life checkpoints from its own offsets",
                   () -> claim().equals(Option.some(head)));
        var seeded = EntityFold.entityFold(KEYSPACE, substrate);

        assertThat(seeded.ready(0).await().isSuccess()).isTrue();
        assertThat(seeded.get(0, "old").isPresent()).as("the new pointer names no state of the ended life").isFalse();
    }

    /// The entity stays registered with the same driver, which remembers what it saved for the ended life: that offset does not hold back
    /// the checkpoints of the new life below it.
    @Test
    void aNewLifeBelowTheOldCheckpoint_isCheckpointedByTheSameDriver() {
        var loaded = loadAheadOfItsCheckpoint();

        destroyAndCreate();
        assertThat(append("new", 3)).as("control: below the old checkpoint").isEqualTo(2L);
        assertThat(loaded.fold().ready(0).await().isSuccess()).as("control: rebuilt").isTrue();
        assertThat(loaded.fold().checkpointableThrough(0)).as("control: the fold covers the new log").isEqualTo(2L);
        loaded.driver().tick();
        eventually("the new life is checkpointed below the old offset",
                   () -> claim().equals(Option.some(2L)));
    }

    /// The destroy lands after the driver has taken its candidate and before the substrate is asked to save it.
    @Test
    void aCandidateTakenBeforeADestroy_publishesNoPointer() {
        savesAfter(() -> manager.destroyStream(STREAM)
                                .unwrap());
    }

    @Test
    void aCandidateTakenBeforeADestroyAndCreate_publishesNoPointer() {
        savesAfter(this::destroyAndCreate);
    }

    private void destroyAndCreate() {
        manager.destroyStream(STREAM).unwrap();
        createLog();
    }

    private void savesAfter(Runnable change) {
        var loaded = loadAheadOfItsCheckpoint();

        beforeSave = change;
        loaded.driver().tick();
        assertThat(loaded.saves()).as("control: the candidate of the old log is saved")
                  .containsExactly(OLD_CHECKPOINT, OLD_APPLIED);
        assertThat(lastSave.await().isSuccess()).as("control: the save settled").isTrue();
        assertThat(claim()).as("no pointer of the ended life").isEqualTo(Option.none());
        eventually("the block no pointer names is deleted",
                   () -> tier.deletes.contains(tier.puts.getLast()));
    }

    /// An entity whose checkpoint covers [#OLD_CHECKPOINT] and whose fold has applied through [#OLD_APPLIED].
    private Loaded loadAheadOfItsCheckpoint() {
        createLog();
        var saves = new ArrayList<Long>();
        var fold = EntityFold.entityFold(KEYSPACE, substrate);
        var driver = EntityCheckpointDriver.entityCheckpointDriver();

        driver.register(KEYSPACE, PARTITIONS, fold, recordingSaves(saves), partition -> partition == 0);
        append("old", (int) OLD_CHECKPOINT + 1);
        assertThat(fold.ready(0).await().isSuccess()).as("control: loaded").isTrue();
        driver.tick();
        eventually("control: the first checkpoint",
                   () -> claim().equals(Option.some(OLD_CHECKPOINT)));
        for (var written = OLD_CHECKPOINT; written < OLD_APPLIED; written++) {
            fold.apply(0, append("old", 1), upsert("old"));
        }

        assertThat(fold.checkpointableThrough(0)).as("control: the fold is ahead of its checkpoint")
                  .isEqualTo(OLD_APPLIED);

        return new Loaded(fold, driver, saves);
    }

    /// Appends `count` upserts of `key` to partition 0, answering the last offset.
    private long append(String key, int count) {
        var last = -1L;

        for (var i = 0; i < count; i++) {
            last = substrate.append(KEYSPACE, 0, upsert(key).encode()).await().unwrap();
        }

        return last;
    }

    private static EntityLogRecord upsert(String key) {
        return EntityLogRecord.upsert(key, "v".getBytes(StandardCharsets.UTF_8));
    }

    /// The substrate, noting the offset of every checkpoint it is asked to save: the driver asks on the ticking thread, so the list is
    /// complete when a tick returns.
    private EntityLogSubstrate recordingSaves(List<Long> saves) {
        return (EntityLogSubstrate) Proxy.newProxyInstance(EntityLogSubstrate.class.getClassLoader(),
                                                           new Class<?>[]{EntityLogSubstrate.class},
                                                           (_, method, args) -> forward(saves, method, args));
    }

    private Object forward(List<Long> saves, Method method, Object[] args) throws ReflectiveOperationException {
        if (!method.getName().equals("saveCheckpoint")) {
            return method.invoke(substrate, args);
        }

        saves.add((Long) args[2]);
        beforeSave.run();
        lastSave = (Promise<?>) method.invoke(substrate, args);

        return lastSave;
    }

    private record Loaded(EntityFold fold, EntityCheckpointDriver driver, List<Long> saves) {}

    /// The store tells the manager of an applied config, as the router of a node does.
    @SuppressWarnings({"unchecked", "rawtypes"})
    private void deliverPut(ValuePut put) {
        if (delivering && put.cause().key() instanceof StreamConfigKey) {
            manager.onStreamConfigPut((ValuePut<StreamConfigKey, StreamConfigValue>) put);
        }
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private void deliverRemove(ValueRemove remove) {
        if (delivering && remove.cause().key() instanceof StreamConfigKey) {
            manager.onStreamConfigRemove((ValueRemove<StreamConfigKey, StreamConfigValue>) remove);
        }
    }

    private void createLog() {
        substrate.ensureLog(KEYSPACE, PARTITIONS, new ReplicationFactors(1, 1)).unwrap();
    }

    private void save(long through, String state) {
        substrate.saveCheckpoint(KEYSPACE, 0, through, snapshot(state)).await().unwrap();
    }

    private Option<Long> claim() {
        return kv.getTyped(EntityCheckpointKey.entityCheckpointKey(KEYSPACE, 0),
                           EntityFoldCheckpointValue.class)
                 .map(EntityFoldCheckpointValue::throughOffset);
    }

    private <R> Promise<List<R>> apply(List<KVCommand<AetherKey>> commands) {
        kv.process(kv.createBatch(commands));

        return Promise.success(List.of());
    }

    private static void eventually(String description, BooleanSupplier condition) {
        var deadline = System.nanoTime() + WAIT.nanos();

        while (!condition.getAsBoolean() && System.nanoTime() < deadline) {
            LockSupport.parkNanos(TimeSpan.timeSpan(10).millis().nanos());
        }

        assertThat(condition.getAsBoolean()).as(description).isTrue();
    }

    private static byte[] snapshot(String value) {
        return EntityFoldSnapshot.encode(Map.of("k", value.getBytes(StandardCharsets.UTF_8)),
                                         Map.of());
    }

    /// Applies each batch to the shared store before it answers, as the consensus applier of this node does.
    private final class ApplyingClusterNode implements ClusterNode<KVCommand<AetherKey>> {
        @Override
        public NodeId self() {
            return NodeId.nodeId("node-self").unwrap();
        }

        @Override
        public TopologyManager topologyManager() {
            throw new UnsupportedOperationException();
        }

        @Override
        public Promise<Unit> start() {
            return Promise.unitPromise();
        }

        @Override
        public Promise<Unit> stop() {
            return Promise.unitPromise();
        }

        @Override
        public <R> Promise<List<R>> apply(List<KVCommand<AetherKey>> commands) {
            return EntityCheckpointNewLifeTest.this.apply(commands);
        }
    }

    /// A tier whose writes wait for `hold` when it is set, and which records every put and delete.
    private static final class HoldingTier implements StorageTier {
        private final StorageTier delegate = MemoryTier.memoryTier(ONE_GB);
        private final List<BlockId> puts = new CopyOnWriteArrayList<>();
        private final List<BlockId> deletes = new CopyOnWriteArrayList<>();
        private volatile Option<Promise<Unit>> hold = Option.none();

        @Override
        public Promise<Option<byte[]>> get(BlockId id) {
            return delegate.get(id);
        }

        @Override
        public Promise<Unit> put(BlockId id, byte[] content) {
            puts.add(id);

            return hold.or(Promise.unitPromise())
                       .flatMap(_ -> delegate.put(id, content));
        }

        @Override
        public Promise<Unit> delete(BlockId id) {
            deletes.add(id);

            return delegate.delete(id);
        }

        @Override
        public Promise<Boolean> exists(BlockId id) {
            return delegate.exists(id);
        }

        @Override
        public TierLevel level() {
            return TierLevel.REMOTE;
        }

        @Override
        public long usedBytes() {
            return delegate.usedBytes();
        }

        @Override
        public long maxBytes() {
            return delegate.maxBytes();
        }
    }

    private static Serializer noopSerializer() {
        return new Serializer() {
            @Override
            public <T> void write(ByteBuf byteBuf, T object) {}
        };
    }

    private static Deserializer noopDeserializer() {
        return new Deserializer() {
            @Override
            public <T> T read(ByteBuf byteBuf) {
                return null;
            }
        };
    }
}
