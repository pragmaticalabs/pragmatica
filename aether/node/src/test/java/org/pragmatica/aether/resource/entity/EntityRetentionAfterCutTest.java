// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.resource.entity;

import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;

import org.pragmatica.aether.dht.EntityPartitionArc;
import org.pragmatica.aether.node.AetherNode;
import org.pragmatica.aether.node.assembly.StreamAssembly;
import org.pragmatica.aether.slice.ReplicationFactors;
import org.pragmatica.aether.slice.generation.Epoch;
import org.pragmatica.aether.slice.kvstore.AetherKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.EntityCheckpointKey;
import org.pragmatica.aether.slice.kvstore.AetherValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.EntityFoldCheckpointValue;
import org.pragmatica.aether.stream.StreamPartitionManager;
import org.pragmatica.aether.stream.replication.ReplicaSetController;
import org.pragmatica.aether.stream.replication.ReplicationManager;
import org.pragmatica.aether.stream.segment.RetentionEnforcer;
import org.pragmatica.aether.stream.segment.SegmentIndex;
import org.pragmatica.aether.stream.segment.SegmentReader;
import org.pragmatica.aether.stream.segment.SegmentSealer;
import org.pragmatica.aether.stream.segment.StorageSegmentSink;
import org.pragmatica.aether.stream.segment.TieredStreamReader;
import org.pragmatica.cluster.state.kvstore.KVStore;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.messaging.MessageRouter;
import org.pragmatica.serialization.Deserializer;
import org.pragmatica.serialization.Serializer;
import org.pragmatica.storage.BlockId;
import org.pragmatica.storage.LocalDiskTier;
import org.pragmatica.storage.MemoryTier;
import org.pragmatica.storage.MetadataStore;
import org.pragmatica.storage.StorageInstance;

import io.netty.buffer.ByteBuf;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.assertj.core.api.Assertions.assertThat;
import static org.pragmatica.aether.node.StreamEntityLogSubstrate.streamEntityLogSubstrate;

/// Retention never removes an acknowledged record of an entity log that no USABLE checkpoint covers. A cut below the committed checkpoint's
/// claim makes that checkpoint unusable (a rebuild discards it), so from then on the log is the only copy of what it holds.
///
/// The real ring, WAL, sealer, segment storage, checkpoint block store, KV pointer, retention enforcer and the node's own retention floor. The
/// ring evicts by its byte bound, as it does on a node: nothing here evicts by age.
class EntityRetentionAfterCutTest {
    private static final String KEYSPACE = "orders";
    private static final String STREAM = EntityPartitionArc.arcName(KEYSPACE);
    private static final int PARTITION = 0;
    private static final long ONE_GB = 1024L * 1024 * 1024;
    private static final long MANAGER_BUDGET_BYTES = 512L * 1024 * 1024;
    private static final Epoch E1 = Epoch.epoch(1L, 1L, 1L);
    private static final Epoch E2 = Epoch.epoch(1L, 2L, 1L);
    /// Twice the node's default retention age: every record is old enough to be reclaimed.
    private static final long AGED = System.currentTimeMillis() - 2 * AetherNode.DEFAULT_STREAM_RETENTION_MS;
    /// The first offset the cut removes, and where the large records start in both tests.
    private static final long FIRST_LARGE = 10L;
    /// 100 records of 800 000 bytes exceed the entity ring's 64 MiB, so the oldest ones leave the ring and are sealed.
    private static final long LAST_LARGE = 109L;
    private static final int LARGE_BYTES = 800_000;
    private static final long CLAIM = 199L;
    private static final long COMMIT_EVERY = 10L;

    @TempDir
    Path dir;

    private StreamPartitionManager manager;
    private SegmentSealer sealer;
    private SegmentIndex index;
    private StorageInstance storage;
    private EntityLogSubstrate substrate;
    private KVStore<AetherKey, AetherValue> kv;

    @BeforeEach
    void setUp() {
        kv = new KVStore<>(MessageRouter.mutable(), noopSerializer(), noopDeserializer());
        start(dir.resolve("first"));
    }

    /// A node over the logs and segments under `home`, with the cluster state `kv` holds.
    private void start(Path home) {
        index = new SegmentIndex();
        storage = StorageInstance.storageInstance("entity-retention",
                                                  List.of(MemoryTier.memoryTier(ONE_GB), LocalDiskTier.localDiskTier(home.resolve("blocks"), ONE_GB).unwrap()),
                                                  MetadataStore.inMemoryMetadataStore("entity-retention"));
        sealer = SegmentSealer.segmentSealer(StorageSegmentSink.storageSegmentSink(storage, index));
        manager = StreamPartitionManager.streamPartitionManager(MANAGER_BUDGET_BYTES,
                                                                sealer,
                                                                ReplicationManager.NONE,
                                                                Option.some(home.resolve("wal")),
                                                                index::lastSealedOffset);
        manager.placementRoleSupplier((_, _) -> ReplicaSetController.Role.REPLICA);
        substrate = streamEntityLogSubstrate(manager,
                                             (_, _) -> new StreamPartitionManager.ReplicaCatchupSource.CatchupView(0, true),
                                             TieredStreamReader.tieredStreamReader(index, storage),
                                             index,
                                             sealer,
                                             storage,
                                             kv,
                                             commands -> {
                                                 kv.process(kv.createBatch(commands));

                                                 return Promise.success(List.of());
                                             });
        substrate.ensureLog(KEYSPACE, 1, new ReplicationFactors(1, 1)).unwrap();
    }

    @AfterEach
    void tearDown() {
        manager.close();
        sealer.close();
        storage.shutdown();
    }

    /// The checkpoint claims offset 199. The log is cut back to offset 9 and grows again to 109 with other records, all acknowledged. The
    /// checkpoint is of the removed lineage and no checkpoint of the new one exists, so retention must leave the log whole.
    @Test
    void acknowledgedRecordsWrittenAfterACut_surviveRetention_whenTheOnlyCheckpointIsOfTheEarlierLineage() {
        landSmall(0L, CLAIM, E1);
        checkpointAt(CLAIM);
        cutBackTo(FIRST_LARGE - 1L);
        landLarge(E2);
        awaitSealed();

        assertThat(manager.earliestRetainedOffset(STREAM, PARTITION)).as("control: the first rewritten record has left the ring").isGreaterThan(FIRST_LARGE);
        assertThat(checkpointIsUsable()).as("control: the checkpoint is not of this log's lineage").isFalse();
        var before = EntityFold.entityFold(KEYSPACE, substrate);

        assertThat(rebuild(before)).as("control: before retention runs, the log alone rebuilds the partition").isEqualTo("rebuilt");
        assertThat(before.get(PARTITION, "large-10").isPresent()).as("control: the first rewritten record is acknowledged state").isTrue();

        var reclaimed = retentionPass();
        var after = EntityFold.entityFold(KEYSPACE, substrate);

        assertThat(rebuild(after)).as("rebuild after retention reclaimed %s segment(s), floor %s, log head %s, earliest readable offset %s",
                                      reclaimed,
                                      retentionFloor(STREAM, PARTITION),
                                      substrate.headOffset(KEYSPACE, PARTITION),
                                      substrate.earliestRetainedOffset(KEYSPACE, PARTITION))
                                  .isEqualTo("rebuilt");
        assertThat(after.get(PARTITION, "large-10").isPresent()).as("the first rewritten record").isTrue();
    }

    /// Control: the same large records at the same offsets and the same claim, but no cut. Retention does reclaim the sealed records, and the
    /// rebuild loses nothing because the checkpoint covers them.
    @Test
    void acknowledgedRecordsBelowAUsableCheckpoint_areReclaimed_andTheRebuildLosesNothing() {
        landSmall(0L, FIRST_LARGE - 1L, E1);
        landLarge(E1);
        landSmall(LAST_LARGE + 1L, CLAIM, E1);
        awaitSealed();
        checkpointAt(CLAIM);

        assertThat(manager.earliestRetainedOffset(STREAM, PARTITION)).as("control: the first large record has left the ring").isGreaterThan(FIRST_LARGE);
        assertThat(checkpointIsUsable()).as("control: the checkpoint is of this log's lineage").isTrue();
        assertThat(retentionPass()).as("control: the pass does reclaim").isPositive();
        assertThat(substrate.earliestRetainedOffset(KEYSPACE, PARTITION)).as("control: the first large record is gone from the log").isGreaterThan(FIRST_LARGE);
        var fold = EntityFold.entityFold(KEYSPACE, substrate);

        assertThat(rebuild(fold)).isEqualTo("rebuilt");
        assertThat(fold.get(PARTITION, "large-10").isPresent()).as("the first large record, from the checkpoint").isTrue();
    }

    /// The logs are lost and the cluster state is restored: the pointer claims offset 199, the new log has only reached 109. Its records are
    /// acknowledged and no checkpoint covers them.
    @Test
    void acknowledgedRecordsOfARestartedLog_surviveRetention_whileTheRestoredCheckpointClaimsMoreThanTheLogHolds() {
        landSmall(0L, CLAIM, E1);
        checkpointAt(CLAIM);
        loseLogsAndRestoreClusterState();
        landSmall("new-", 0L, FIRST_LARGE - 1L, E2);
        landLarge(E2);
        awaitSealed();

        assertThat(rebuild(EntityFold.entityFold(KEYSPACE, substrate))).as("control: before retention runs, the log alone rebuilds the partition").isEqualTo("rebuilt");
        var reclaimed = retentionPass();
        var after = EntityFold.entityFold(KEYSPACE, substrate);

        assertThat(rebuild(after)).as("rebuild after retention reclaimed %s segment(s), floor %s", reclaimed, retentionFloor(STREAM, PARTITION)).isEqualTo("rebuilt");
        assertThat(after.get(PARTITION, "new-5").isPresent()).as("a record of the restarted log").isTrue();
    }

    /// The restarted log and its sealed floor have passed the restored claim (9). The writer of the checkpoint saw a sealed floor BELOW the claim, so
    /// the claim is validated against the log.
    @Test
    void aRestoredCheckpointTheRestartedLogHasPassed_isNotSeeded_whenItsWriterSawALowerSealedFloor() {
        landSmall(0L, FIRST_LARGE - 1L, E1);
        assertThat(manager.sealedFloor(STREAM, PARTITION)).as("control: the writer's sealed floor").isLessThan(FIRST_LARGE - 1L);
        checkpointAt(FIRST_LARGE - 1L);

        assertTheRestartedLogAloneIsRebuilt();
    }

    /// The same, but the writer of the checkpoint saw a sealed floor AT OR ABOVE the claim: the log ran a ring ahead of its committed position.
    @Disabled("known defect: the checkpoint is accepted without validation and the state of the lost log is served; it needs its own fix")
    @Test
    void aRestoredCheckpointTheRestartedLogHasPassed_isNotSeeded_whenItsWriterSawAHigherSealedFloor() {
        landSmall(0L, FIRST_LARGE - 1L, E1);
        landLargeUncommitted(E1);
        awaitSealed();
        assertThat(manager.sealedFloor(STREAM, PARTITION)).as("control: the writer's sealed floor").isGreaterThanOrEqualTo(FIRST_LARGE - 1L);
        checkpointAt(FIRST_LARGE - 1L);

        assertTheRestartedLogAloneIsRebuilt();
    }

    private void assertTheRestartedLogAloneIsRebuilt() {
        loseLogsAndRestoreClusterState();
        landSmall("new-", 0L, FIRST_LARGE - 1L, E2);
        landLarge(E2);
        awaitSealed();
        var fold = EntityFold.entityFold(KEYSPACE, substrate);

        assertThat(rebuild(fold)).as("no retention ran: the restarted log is whole").isEqualTo("rebuilt");
        assertThat(List.of(fold.get(PARTITION, "small-5").isPresent(), fold.get(PARTITION, "new-5").isPresent()))
            .as("[a record of the lost log is served, an acknowledged record of the restarted log is served]").containsExactly(false, true);
    }

    private void landSmall(long from, long through, Epoch epoch) {
        landSmall("small-", from, through, epoch);
    }

    private void landSmall(String prefix, long from, long through, Epoch epoch) {
        for (var offset = from; offset <= through; offset++) {
            land(offset, record(prefix + offset, 1), epoch);
        }

        commit(through, epoch);
    }

    /// The large records, received but not reported committed: the ring evicts and seals the oldest of them all the same.
    private void landLargeUncommitted(Epoch epoch) {
        for (var offset = FIRST_LARGE; offset <= LAST_LARGE; offset++) {
            land(offset, record("large-rest", LARGE_BYTES), epoch);
        }

        manager.syncReplicated(STREAM, PARTITION).await();
    }

    /// Only the first large record has a key of its own, so the fold (and the checkpoint block) stays small.
    private void landLarge(Epoch epoch) {
        for (var offset = FIRST_LARGE; offset <= LAST_LARGE; offset++) {
            land(offset, record(offset == FIRST_LARGE ? "large-10" : "large-rest", LARGE_BYTES), epoch);

            if (offset % COMMIT_EVERY == 0) {
                commit(offset, epoch);
            }
        }

        commit(LAST_LARGE, epoch);
    }

    private void land(long offset, byte[] record, Epoch epoch) {
        manager.appendRecovered(STREAM, PARTITION, offset, record, AGED, epoch)
               .onFailure(cause -> {
                   throw new AssertionError("append at " + offset + ": " + cause.message());
               });
    }

    /// The owner reports `through` committed; repeated until the copy's own write is durable and the position is exposed.
    private void commit(long through, Epoch epoch) {
        var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);

        manager.syncReplicated(STREAM, PARTITION).await();

        do {
            manager.commitAdvanced(STREAM, PARTITION, through, epoch);

            if (substrate.committedOffset(KEYSPACE, PARTITION) >= through) {
                return;
            }

            LockSupport.parkNanos(5_000_000L);
        } while (System.nanoTime() < deadline);

        assertThat(substrate.committedOffset(KEYSPACE, PARTITION)).as("the committed position reached " + through).isGreaterThanOrEqualTo(through);
    }

    /// Every log and segment of the node is lost, and the cluster state comes back from a backup: the checkpoint pointer, and the block it names,
    /// survive. The log starts again at offset 0.
    private void loseLogsAndRestoreClusterState() {
        var pointer = kv.getTyped(EntityCheckpointKey.entityCheckpointKey(KEYSPACE, PARTITION), EntityFoldCheckpointValue.class).unwrap();
        var block = storage.get(BlockId.fromHex(pointer.blockIdHex()).unwrap()).await().unwrap().unwrap();

        tearDown();
        start(dir.resolve("restored"));
        storage.put(block).await().unwrap();

        assertThat(substrate.headOffset(KEYSPACE, PARTITION)).as("control: the log restarted empty").isEqualTo(-1L);
        assertThat(substrate.loadCheckpoint(KEYSPACE, PARTITION).await().unwrap().isPresent()).as("control: the restored checkpoint is readable").isTrue();
    }

    private void checkpointAt(long claim) {
        var fold = EntityFold.entityFold(KEYSPACE, substrate);

        assertThat(rebuild(fold)).isEqualTo("rebuilt");
        var candidate = fold.checkpointCandidate(PARTITION, -1L).unwrap();

        assertThat(candidate.throughOffset()).as("control: the claim").isEqualTo(claim);
        assertThat(substrate.saveCheckpoint(KEYSPACE, PARTITION, claim, candidate.snapshot(), candidate.lineage()).await().isSuccess()).isTrue();
        assertThat(retentionFloor(STREAM, PARTITION)).as("control: the floor follows the committed pointer").isEqualTo(claim);
    }

    /// The new owner's record at `keep + 1` differs from the one held here: the copy is quarantined there and repaired by cutting its tail.
    private void cutBackTo(long keep) {
        assertThat(manager.appendRecovered(STREAM, PARTITION, keep + 1L, record("large-10", LARGE_BYTES), AGED, E2).isFailure())
            .as("control: a divergence").isTrue();
        assertThat(manager.repairDivergence(STREAM, PARTITION, _ -> true).isSuccess()).as("control: the cut").isTrue();
        assertThat(substrate.headOffset(KEYSPACE, PARTITION)).as("control: the log ends at the kept offset").isEqualTo(keep);
    }

    private void awaitSealed() {
        sealer.flushAll().await();
        assertThat(sealer.pendingBytes()).as("control: every evicted record is sealed").isZero();
        assertThat(index.lastSealedOffset(STREAM, PARTITION)).as("control: the first large record is sealed").isGreaterThanOrEqualTo(FIRST_LARGE);
    }

    private boolean checkpointIsUsable() {
        var checkpoint = substrate.loadCheckpoint(KEYSPACE, PARTITION).await().unwrap().unwrap();

        return substrate.lineageHolds(KEYSPACE, PARTITION, checkpoint.throughOffset(), checkpoint.lineage().unwrap());
    }

    private static String rebuild(EntityFold fold) {
        return fold.ready(PARTITION).await().fold(Cause::message, _ -> "rebuilt");
    }

    /// One production retention pass: the node's default age and the node's own floor. `enforceNow` is package-private and answers the count.
    @SuppressWarnings("unchecked")
    private int retentionPass() {
        var enforcer = RetentionEnforcer.retentionEnforcer(storage,
                                                           index,
                                                           AetherNode.DEFAULT_STREAM_RETENTION_MS,
                                                           this::retentionFloor,
                                                           SegmentReader.segmentReader(storage, index));

        return ((Promise<Integer>) invoke(method(RetentionEnforcer.class, "enforceNow"), enforcer)).await().unwrap();
    }

    /// The floor the node wires into its enforcer. It is private, and calling a copy would prove nothing about the node.
    private long retentionFloor(String stream, int partition) {
        return (long) invoke(method(StreamAssembly.class, "entityRetentionFloor", KVStore.class, String.class, int.class), null, kv, stream, partition);
    }

    private static Method method(Class<?> owner, String name, Class<?>... parameters) {
        try {
            var method = owner.getDeclaredMethod(name, parameters);

            method.setAccessible(true);

            return method;
        } catch (ReflectiveOperationException e) {
            throw new AssertionError(owner.getSimpleName() + "." + name + " is not reachable: " + e, e);
        }
    }

    private static Object invoke(Method method, Object target, Object... arguments) {
        try {
            return method.invoke(target, arguments);
        } catch (ReflectiveOperationException e) {
            throw new AssertionError(method + " failed: " + e, e);
        }
    }

    private static byte[] record(String key, int valueBytes) {
        return EntityLogRecord.upsert(key, "v".repeat(valueBytes).getBytes(StandardCharsets.UTF_8)).encode();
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
