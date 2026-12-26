package org.pragmatica.storage;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;

import org.apache.logging.log4j.Level;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.utils.Causes;
import org.pragmatica.testlogging.LogCapture;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.fail;
import static org.pragmatica.storage.DemotionConfig.demotionConfig;
import static org.pragmatica.storage.DemotionManager.demotionManager;

class DemotionManagerTest {

    private static final long TIER_MAX = 200;
    private static final byte[] BLOCK_A = "alpha-block-content".getBytes(StandardCharsets.UTF_8);
    private static final byte[] BLOCK_B = "bravo-block-content".getBytes(StandardCharsets.UTF_8);
    private static final byte[] BLOCK_C = "charlie-block-data!".getBytes(StandardCharsets.UTF_8);
    private static final byte[] BLOCK_D = "delta-block-content".getBytes(StandardCharsets.UTF_8);

    private MemoryTier memoryTier;
    private MemoryTier diskTier;
    private MetadataStore metadataStore;

    @BeforeEach
    void setUp() {
        memoryTier = MemoryTier.memoryTier(TIER_MAX, TierLevel.MEMORY);
        diskTier = MemoryTier.memoryTier(TIER_MAX * 10, TierLevel.LOCAL_DISK);
        metadataStore = MetadataStore.inMemoryMetadataStore("demotion-test");
    }

    /// Store a block directly in the memory tier and register its lifecycle metadata.
    private BlockId storeInMemory(byte[] content) {
        var id = BlockId.blockId(content)
                        .fold(c -> { fail("blockId failed: " + c.message()); return null; },
                              blockId -> blockId);
        memoryTier.put(id, content).await()
                  .onFailure(c -> fail("put failed: " + c.message()));
        metadataStore.createLifecycle(BlockLifecycle.blockLifecycle(id, TierLevel.MEMORY));
        return id;
    }

    @Nested
    class WatermarkTests {

        @Test
        void demote_tierAboveHighWatermark_movesBlocks() {
            storeInMemory(BLOCK_A);
            storeInMemory(BLOCK_B);
            storeInMemory(BLOCK_C);
            storeInMemory(BLOCK_D);

            // Memory tier has data. Set high watermark very low to trigger demotion.
            var config = demotionConfig(DemotionStrategy.LRU, 0.1, 0.05, 100);
            var dm = demotionManager(List.of(memoryTier, diskTier), metadataStore, config);
            dm.activate();

            var demoted = dm.demote();

            assertThat(demoted).isGreaterThan(0);
            assertThat(diskTier.usedBytes()).isGreaterThan(0);
        }

        @Test
        void demote_tierBelowHighWatermark_noAction() {
            storeInMemory(BLOCK_A);

            // High watermark 90% — with small data in 200-byte tier, utilization is well below.
            var config = demotionConfig(DemotionStrategy.LRU, 0.9, 0.7, 100);
            var dm = demotionManager(List.of(memoryTier, diskTier), metadataStore, config);
            dm.activate();

            var demoted = dm.demote();

            assertThat(demoted).isZero();
        }
    }

    @Nested
    class StrategyTests {

        @Test
        void demote_ageStrategy_oldestFirst() {
            var idA = storeInMemory(BLOCK_A);
            var idB = storeInMemory(BLOCK_B);

            // Force idA to have older createdAt
            metadataStore.computeLifecycle(idA, lc -> new BlockLifecycle(
                lc.blockId(), lc.presentIn(), lc.refCount(), lc.lastAccessedAt(), 1000L, lc.accessCount(), lc.orphanedAt()));
            metadataStore.computeLifecycle(idB, lc -> new BlockLifecycle(
                lc.blockId(), lc.presentIn(), lc.refCount(), lc.lastAccessedAt(), 9999L, lc.accessCount(), lc.orphanedAt()));

            // Batch size 1 so only the oldest is demoted.
            var config = demotionConfig(DemotionStrategy.AGE, 0.01, 0.009, 1);
            var dm = demotionManager(List.of(memoryTier, diskTier), metadataStore, config);
            dm.activate();

            dm.demote();

            // idA should be demoted (oldest createdAt), no longer in MEMORY tier
            var lcA = metadataStore.getLifecycle(idA);
            lcA.onPresent(lc -> assertThat(lc.presentIn()).doesNotContain(TierLevel.MEMORY));
        }

        @Test
        void demote_lfuStrategy_leastAccessedFirst() {
            var idA = storeInMemory(BLOCK_A);
            var idB = storeInMemory(BLOCK_B);

            // Give idB more access count than idA
            metadataStore.computeLifecycle(idB, lc -> new BlockLifecycle(
                lc.blockId(), lc.presentIn(), lc.refCount(), lc.lastAccessedAt(), lc.createdAt(), 100, lc.orphanedAt()));

            var config = demotionConfig(DemotionStrategy.LFU, 0.01, 0.009, 1);
            var dm = demotionManager(List.of(memoryTier, diskTier), metadataStore, config);
            dm.activate();

            dm.demote();

            // idA (accessCount=0) should be demoted first
            var lcA = metadataStore.getLifecycle(idA);
            lcA.onPresent(lc -> assertThat(lc.presentIn()).doesNotContain(TierLevel.MEMORY));

            // idB should still be in MEMORY
            var lcB = metadataStore.getLifecycle(idB);
            lcB.onPresent(lc -> assertThat(lc.presentIn()).contains(TierLevel.MEMORY));
        }

        @Test
        void demote_lruStrategy_leastRecentFirst() {
            var idA = storeInMemory(BLOCK_A);
            var idB = storeInMemory(BLOCK_B);

            // Make idA least recently accessed
            metadataStore.computeLifecycle(idA, lc -> new BlockLifecycle(
                lc.blockId(), lc.presentIn(), lc.refCount(), 1000L, lc.createdAt(), lc.accessCount(), lc.orphanedAt()));
            metadataStore.computeLifecycle(idB, lc -> new BlockLifecycle(
                lc.blockId(), lc.presentIn(), lc.refCount(), Long.MAX_VALUE, lc.createdAt(), lc.accessCount(), lc.orphanedAt()));

            var config = demotionConfig(DemotionStrategy.LRU, 0.01, 0.009, 1);
            var dm = demotionManager(List.of(memoryTier, diskTier), metadataStore, config);
            dm.activate();

            dm.demote();

            // idA should be demoted (least recently accessed)
            var lcA = metadataStore.getLifecycle(idA);
            lcA.onPresent(lc -> assertThat(lc.presentIn()).doesNotContain(TierLevel.MEMORY));
        }
    }

    @Nested
    class BatchAndEdgeCaseTests {

        @Test
        void demote_batchLimited() {
            storeInMemory(BLOCK_A);
            storeInMemory(BLOCK_B);
            storeInMemory(BLOCK_C);
            storeInMemory(BLOCK_D);

            // Low high watermark to trigger, batch size 2
            var config = demotionConfig(DemotionStrategy.LRU, 0.01, 0.001, 2);
            var dm = demotionManager(List.of(memoryTier, diskTier), metadataStore, config);
            dm.activate();

            var demoted = dm.demote();

            assertThat(demoted).isLessThanOrEqualTo(2);
        }

        @Test
        void demote_noNextTier_skips() {
            var singleTier = MemoryTier.memoryTier(TIER_MAX);
            var singleMeta = MetadataStore.inMemoryMetadataStore("single-tier");

            var id = BlockId.blockId(BLOCK_A)
                            .fold(c -> { fail("blockId failed: " + c.message()); return null; },
                                  blockId -> blockId);
            singleTier.put(id, BLOCK_A).await();
            singleMeta.createLifecycle(BlockLifecycle.blockLifecycle(id, TierLevel.MEMORY));

            var config = demotionConfig(DemotionStrategy.LRU, 0.01, 0.005, 100);
            var dm = demotionManager(List.of(singleTier), singleMeta, config);
            dm.activate();

            var demoted = dm.demote();

            assertThat(demoted).isZero();
        }
    }

    @Nested
    class SharedTierSafetyTests {

        /// #250 review: mirrors the GC-side `SharedTierSafetyTests` in `StorageGarbageCollectorTest`.
        /// `demoteAllTiers()` walks `tiers` in order and treats index 0..size-2 as demotion SOURCES on
        /// the convention that a cluster-shared tier (e.g. DHT) is placed LAST. Placing it first pins
        /// that `DefaultDemotionManager` does not rely on that convention: a shared tier must never be
        /// read as a demotion source regardless of position, because its local watermark reading says
        /// nothing about cluster-wide liveness.
        @Test
        void demote_sharedTierFirst_demotesNothingFromIt() {
            storeInMemory(BLOCK_A);
            storeInMemory(BLOCK_B);
            storeInMemory(BLOCK_C);
            storeInMemory(BLOCK_D);

            var sharedFirst = new SharedMemoryTier(memoryTier);

            // Watermarks low enough that, absent the guard, the shared tier's utilization would
            // trigger demotion out of it and into diskTier.
            var config = demotionConfig(DemotionStrategy.LRU, 0.01, 0.005, 100);
            var dm = demotionManager(List.of(sharedFirst, diskTier), metadataStore, config);
            dm.activate();

            var demoted = dm.demote();

            assertThat(demoted).isZero();
            assertThat(diskTier.usedBytes()).isZero();
        }
    }

    /// #4748: a tier that is closed to writers refuses the delete at the source; the record must then still name
    /// every tier that holds the block.
    @Nested
    class RefusedDeleteTests {
        private static final Cause CLOSED = WriterGate.Closed.closed("block delete");
        private static final Cause DISK_ERROR = Causes.cause("disk error");

        @Test
        void demote_deleteAtTheSourceRefused_recordNamesBothTiers() {
            var id = storeInMemory(BLOCK_A);

            var demoted = demoteFrom(new UndeletableTier(memoryTier, CLOSED));

            assertThat(demoted).as("a block that stayed at the source is not demoted").isZero();
            assertThat(diskTier.exists(id).await().or(false)).as("the copy in the target tier is written").isTrue();
            assertThat(presentIn(id)).containsExactlyInAnyOrder(TierLevel.MEMORY, TierLevel.LOCAL_DISK);
        }

        @Test
        void demote_evictionOfACachedCopyRefused_recordStaysAsItWas() {
            var id = BlockId.blockId(BLOCK_A).unwrap();
            memoryTier.put(id, BLOCK_A).await().unwrap();
            metadataStore.createLifecycle(BlockLifecycle.cacheOnlyLifecycle(id, Set.of(TierLevel.MEMORY)));
            var before = metadataStore.getLifecycle(id);

            var demoted = demoteFrom(new UndeletableTier(memoryTier, CLOSED));

            assertThat(demoted).as("a cached copy that stayed is not evicted").isZero();
            assertThat(metadataStore.getLifecycle(id)).isEqualTo(before);
        }

        /// The storage is closed for good, so copying the next blocks down would only repeat the refusal.
        @Test
        void demote_deleteAtTheSourceRefused_endsThePass() {
            storeInMemory(BLOCK_A);
            storeInMemory(BLOCK_B);

            demoteFrom(new UndeletableTier(memoryTier, CLOSED));

            assertThat(diskTier.usedBytes()).as("one block was copied, then the pass ended").isEqualTo(BLOCK_A.length);
        }

        /// One file that cannot be deleted must not keep the blocks behind it from being demoted.
        @Test
        void demote_deleteAtTheSourceFailsOtherwise_goesOnWithTheNextBlock() {
            storeInMemory(BLOCK_A);
            storeInMemory(BLOCK_B);

            demoteFrom(new UndeletableTier(memoryTier, DISK_ERROR));

            assertThat(diskTier.usedBytes()).as("both blocks were tried").isEqualTo(BLOCK_A.length + BLOCK_B.length);
        }

        /// Blocks are immutable: a copy that is in the target tier stays good, only the delete is left to do.
        @Test
        void demote_deleteFailedInAnEarlierPass_doesNotCopyAgain() {
            var id = storeInMemory(BLOCK_A);
            var target = PutRecordingTier.putRecordingTier(diskTier);
            var dm = activeManager(new UndeletableTier(memoryTier, DISK_ERROR), target, 100);

            dm.demote();
            dm.demote();

            assertThat(target.puts()).as("copied once in two passes").containsExactly(id);
            assertThat(presentIn(id)).containsExactlyInAnyOrder(TierLevel.MEMORY, TierLevel.LOCAL_DISK);
        }

        /// The record is no proof that the target holds the block, so the target is asked before the copy is left out.
        @Test
        void demote_deleteFailedAndTheTargetLostItsCopy_copiesAgain() {
            var id = storeInMemory(BLOCK_A);
            var target = PutRecordingTier.putRecordingTier(diskTier);
            var dm = activeManager(new UndeletableTier(memoryTier, DISK_ERROR), target, 100);

            dm.demote();
            diskTier.delete(id).await().unwrap();
            dm.demote();

            assertThat(target.puts()).containsExactly(id, id);
        }

        @Test
        void demote_deleteFailedInAnEarlierPass_takesTheOtherBlocksFirst() {
            var oldest = storeInMemory(BLOCK_A);
            var next = storeInMemory(BLOCK_B);
            createdAt(oldest, 1000L);
            createdAt(next, 2000L);
            var target = PutRecordingTier.putRecordingTier(diskTier);
            var dm = activeManager(new UndeletableTier(memoryTier, DISK_ERROR), target, 1);

            dm.demote();
            dm.demote();

            assertThat(target.puts()).as("a batch of one goes to the block not tried yet").containsExactly(oldest, next);
        }

        @Test
        void demote_deleteFailsInEveryPass_warnsOnce() {
            storeInMemory(BLOCK_A);
            var dm = activeManager(new UndeletableTier(memoryTier, DISK_ERROR), diskTier, 100);

            try (var capture = LogCapture.capture(DefaultDemotionManager.class.getName(), Level.ALL, false)) {
                dm.demote();
                dm.demote();

                assertThat(capture.messages(Level.WARN)).as("one warning for the block, not one per pass")
                                                        .hasSize(1);
            }
        }

        private int demoteFrom(StorageTier source) {
            return activeManager(source, diskTier, 100).demote();
        }

        private DemotionManager activeManager(StorageTier source, StorageTier target, int batchSize) {
            var dm = demotionManager(List.of(source, target),
                                     metadataStore,
                                     demotionConfig(DemotionStrategy.AGE, 0.01, 0.005, batchSize));
            dm.activate();

            return dm;
        }

        private void createdAt(BlockId id, long createdAt) {
            metadataStore.computeLifecycle(id, lc -> new BlockLifecycle(
                lc.blockId(), lc.presentIn(), lc.refCount(), lc.lastAccessedAt(), createdAt, lc.accessCount(), lc.orphanedAt()));
        }

        private Set<TierLevel> presentIn(BlockId id) {
            return metadataStore.getLifecycle(id).map(BlockLifecycle::presentIn).or(Set.of());
        }
    }

    /// Reads and writes like its delegate and fails every delete with `refusal`.
    private record UndeletableTier(MemoryTier delegate, Cause refusal) implements StorageTier {
        @Override
        public Promise<Option<byte[]>> get(BlockId id) {
            return delegate.get(id);
        }

        @Override
        public Promise<Unit> put(BlockId id, byte[] content) {
            return delegate.put(id, content);
        }

        @Override
        public Promise<Unit> delete(BlockId id) {
            return refusal.promise();
        }

        @Override
        public Promise<Boolean> exists(BlockId id) {
            return delegate.exists(id);
        }

        @Override
        public TierLevel level() {
            return delegate.level();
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

    /// Writes to its delegate and lists every block it was given, in order.
    private record PutRecordingTier(MemoryTier delegate, List<BlockId> puts) implements StorageTier {
        static PutRecordingTier putRecordingTier(MemoryTier delegate) {
            return new PutRecordingTier(delegate, new CopyOnWriteArrayList<>());
        }

        @Override
        public Promise<Option<byte[]>> get(BlockId id) {
            return delegate.get(id);
        }

        @Override
        public Promise<Unit> put(BlockId id, byte[] content) {
            puts.add(id);

            return delegate.put(id, content);
        }

        @Override
        public Promise<Unit> delete(BlockId id) {
            return delegate.delete(id);
        }

        @Override
        public Promise<Boolean> exists(BlockId id) {
            return delegate.exists(id);
        }

        @Override
        public TierLevel level() {
            return delegate.level();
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

    /// #250 review: minimal shared-tier double -- delegates storage operations to a MemoryTier
    /// while reporting `isShared() == true`, mirroring the DHT tier's contract without pulling
    /// the DHT module into this test's dependencies.
    private static final class SharedMemoryTier implements StorageTier {
        private final MemoryTier delegate;

        SharedMemoryTier(MemoryTier delegate) {
            this.delegate = delegate;
        }

        @Override
        public Promise<Option<byte[]>> get(BlockId id) {
            return delegate.get(id);
        }

        @Override
        public Promise<Unit> put(BlockId id, byte[] content) {
            return delegate.put(id, content);
        }

        @Override
        public Promise<Unit> delete(BlockId id) {
            return delegate.delete(id);
        }

        @Override
        public Promise<Boolean> exists(BlockId id) {
            return delegate.exists(id);
        }

        @Override
        public TierLevel level() {
            return delegate.level();
        }

        @Override
        public long usedBytes() {
            return delegate.usedBytes();
        }

        @Override
        public long maxBytes() {
            return delegate.maxBytes();
        }

        @Override
        public boolean isShared() {
            return true;
        }
    }

    @Nested
    class StatsTests {

        @Test
        void stats_initiallyEmpty() {
            var config = demotionConfig(DemotionStrategy.LRU, 0.9, 0.7, 100);
            var dm = demotionManager(List.of(memoryTier, diskTier), metadataStore, config);

            var s = dm.stats();

            assertThat(s.blocksDemoted()).isZero();
            assertThat(s.bytesMoved()).isZero();
            assertThat(s.lastRunMs()).isZero();
        }

        @Test
        void stats_tracksMovedBlocks() {
            storeInMemory(BLOCK_A);
            storeInMemory(BLOCK_B);

            var config = demotionConfig(DemotionStrategy.LRU, 0.01, 0.005, 100);
            var dm = demotionManager(List.of(memoryTier, diskTier), metadataStore, config);
            dm.activate();

            dm.demote();

            var s = dm.stats();
            assertThat(s.blocksDemoted()).isGreaterThan(0);
            assertThat(s.bytesMoved()).isGreaterThan(0);
            assertThat(s.lastRunMs()).isGreaterThan(0);
        }
    }
}
