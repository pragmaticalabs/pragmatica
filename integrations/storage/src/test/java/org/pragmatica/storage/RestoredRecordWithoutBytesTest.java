package org.pragmatica.storage;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;

import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.utils.Causes;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.assertj.core.api.Assertions.assertThat;
import static org.pragmatica.testing.PollUntil.pollUntil;

/// #4427: a store call that returned success has the bytes on this node, whatever record of the block it found.
///
/// A record can outlive its bytes: the collector and [StorageInstance#delete] remove the bytes and drop the record in memory,
/// and a crash before the next metadata snapshot brings the record back. The crash is imitated by abandoning the running
/// node's objects and building the next node over the same directories, from the newest snapshot on disk.
class RestoredRecordWithoutBytesTest {
    private static final byte[] CONTENT = "stored, removed, stored again".getBytes(StandardCharsets.UTF_8);
    private static final BlockId ID = BlockId.blockId(CONTENT).unwrap();
    private static final GarbageCollectorConfig SHORT_GRACE = GarbageCollectorConfig.garbageCollectorConfig(1, 500);

    @TempDir
    Path dir;

    @Test
    void storeAfterCollectionAndCrash_recordRestoredWithCountZero_writesTheBytes() {
        assertStoreWritesTheBytes(restartAfterCollection(0), TierScope.ALL, 1);
    }

    @Test
    void privateStoreAfterCollectionAndCrash_recordRestoredWithCountZero_writesTheBytes() {
        assertStoreWritesTheBytes(restartAfterCollection(0), TierScope.PRIVATE, 1);
    }

    @Test
    void storeAfterCollectionAndCrash_recordRestoredWithCountAboveZero_writesTheBytes() {
        assertStoreWritesTheBytes(restartAfterCollection(1), TierScope.ALL, 2);
    }

    @Test
    void privateStoreAfterCollectionAndCrash_recordRestoredWithCountAboveZero_writesTheBytes() {
        assertStoreWritesTheBytes(restartAfterCollection(1), TierScope.PRIVATE, 2);
    }

    @Test
    void storeAfterDeleteAndCrash_recordRestoredWithCountZero_writesTheBytes() {
        assertStoreWritesTheBytes(restartAfterDelete(0), TierScope.ALL, 1);
    }

    @Test
    void privateStoreAfterDeleteAndCrash_recordRestoredWithCountZero_writesTheBytes() {
        assertStoreWritesTheBytes(restartAfterDelete(0), TierScope.PRIVATE, 1);
    }

    @Test
    void storeAfterDeleteAndCrash_recordRestoredWithCountAboveZero_writesTheBytes() {
        assertStoreWritesTheBytes(restartAfterDelete(1), TierScope.ALL, 2);
    }

    @Test
    void privateStoreAfterDeleteAndCrash_recordRestoredWithCountAboveZero_writesTheBytes() {
        assertStoreWritesTheBytes(restartAfterDelete(1), TierScope.PRIVATE, 2);
    }

    /// The store that names nothing takes the same path as the one that names a reference.
    @Test
    void putAfterCollectionAndCrash_writesTheBytes() {
        var restarted = restartAfterCollection(0);

        assertThat(restarted.storage().put(CONTENT).await().unwrap()).isEqualTo(ID);
        assertThat(restarted.holds(ID)).isTrue();
    }

    @Test
    void get_restoredRecordWithoutBytes_findsNothing() {
        assertThat(restartAfterCollection(1).storage().get(ID).await().unwrap().isPresent()).isFalse();
    }

    @Test
    void exists_restoredRecordWithoutBytes_isFalse() {
        assertThat(restartAfterCollection(1).storage().exists(ID).await().unwrap()).isFalse();
    }

    @Test
    void exists_restoredRecordWithBytes_isTrue() {
        var node = Node.start(dir);

        node.storage().putRef("first", CONTENT).await().unwrap();
        node.snapshots().snapshotNow().unwrap();

        assertThat(Node.start(dir).storage().exists(ID).await().unwrap()).isTrue();
    }

    /// The bytes are there: the store only credits the record. It looks once; the stores after it do not look again.
    @Test
    void storeOntoRestoredRecordWithBytes_looksOnceAndWritesNothing() {
        var node = Node.start(dir);

        node.storage().putRef("first", CONTENT).await().unwrap();
        node.snapshots().snapshotNow().unwrap();

        var restarted = Node.start(dir);

        restarted.storage().putRef("second", CONTENT).await().unwrap();
        restarted.storage().putRef("third", CONTENT).await().unwrap();

        assertThat(restarted.disk().puts.get()).as("writes").isZero();
        assertThat(restarted.disk().looks.get()).as("presence checks").isEqualTo(1);
        assertThat(restarted.refCount()).isEqualTo(3);
    }

    /// The control for the cost: a record written since the start of the node is reused without asking the tier.
    @Test
    void storeOntoRecordWrittenSinceTheStart_doesNotLook() {
        var node = Node.start(dir);

        node.storage().putRef("first", CONTENT).await().unwrap();

        var looksOfTheWrite = node.disk().looks.get();

        node.storage().putRef("second", CONTENT).await().unwrap();

        assertThat(node.disk().looks.get()).isEqualTo(looksOfTheWrite);
        assertThat(node.disk().puts.get()).isEqualTo(1);
    }

    /// A store that cannot write the missing bytes fails, holds no reference, and leaves the record as doubtful as it was:
    /// the next store writes them.
    @Test
    void storeOntoRestoredRecord_writeFails_failsAndTheNextStoreWrites() {
        var restarted = restartAfterCollection(0);

        restarted.disk().refusePuts.set(true);
        assertThat(restarted.storage().putRef("second", CONTENT).await().isFailure()).isTrue();
        assertThat(restarted.refCount()).isZero();

        restarted.disk().refusePuts.set(false);
        assertStoreWritesTheBytes(restarted, TierScope.ALL, 1);
    }

    /// No crash is needed: a delete that fails on a later tier keeps the record, and an earlier tier has already lost the block.
    @Test
    void storeAfterDeleteThatFailedHalfWay_writesTheBytes() {
        var second = secondTier();
        var node = Node.start(dir, List.of(second));

        node.storage().putRef("first", CONTENT).await().unwrap();
        second.refuseDeletes.set(true);
        assertThat(node.storage().delete(ID).await().isFailure()).isTrue();
        assertThat(node.holds(ID)).as("the first tier has lost the block").isFalse();

        assertStoreWritesTheBytes(node, TierScope.ALL, 2);
    }

    @Test
    void storeAfterCollectionThatFailedHalfWay_writesTheBytes() {
        var second = secondTier();
        var node = Node.start(dir, List.of(second));

        node.storage().putRef("first", CONTENT).await().unwrap();
        node.storage().deleteRef("first").await().unwrap();
        second.refuseDeletes.set(true);
        assertThat(node.storage().deleteFromPrivateTiers(node.store().getLifecycle(ID).unwrap()).await().isFailure()).isTrue();
        assertThat(node.holds(ID)).as("the first tier has lost the block").isFalse();

        assertStoreWritesTheBytes(node, TierScope.ALL, 1);
    }

    /// The collector keeps the cluster's shared copy. That copy does not count: the bytes must be on this node.
    @Test
    void storeAfterCollectionAndCrash_sharedCopyKept_writesTheBytesOnThisNode() {
        var shared = SharedTestTier.sharedDurableTestTier();
        var node = Node.start(dir, List.of(shared));

        node.storage().putRef("first", CONTENT).await().unwrap();
        node.snapshots().snapshotNow().unwrap();
        node.storage().deleteRef("first").await().unwrap();
        assertThat(node.storage().deleteFromPrivateTiers(node.store().getLifecycle(ID).unwrap()).await().unwrap()).isTrue();

        var restarted = Node.start(dir, List.of(shared));

        assertThat(restarted.holds(ID)).as("the local copy is gone").isFalse();
        assertThat(shared.exists(ID).await().unwrap()).as("the shared copy is kept").isTrue();
        assertStoreWritesTheBytes(restarted, TierScope.ALL, 2);
    }

    /// Every required private tier must hold the block: the first one having it proves nothing about the next.
    @Test
    void storeOntoRestoredRecord_laterPrivateTierLacksTheBlock_writesItThere() {
        var second = secondTier();
        var node = Node.start(dir, List.of(second));

        node.storage().putRef("first", CONTENT).await().unwrap();
        node.snapshots().snapshotNow().unwrap();
        second.backing.delete(ID).await().unwrap();

        var restarted = Node.start(dir, List.of(second));

        assertThat(restarted.holds(ID)).as("the first tier has the block").isTrue();
        assertThat(second.backing.exists(ID).await().unwrap()).as("the second tier lacks it").isFalse();
        assertStoreWritesTheBytes(restarted, TierScope.ALL, 2);
        assertThat(second.backing.exists(ID).await().unwrap()).as("the bytes on the second tier").isTrue();
    }

    /// A tier that cannot say whether it has the block is written to, not trusted.
    @Test
    void storeOntoRestoredRecord_presenceCheckFails_writesTheBytes() {
        var restarted = restartAfterCollection(0);

        restarted.disk().refuseLooks.set(true);

        assertStoreWritesTheBytes(restarted, TierScope.ALL, 1);
    }

    private static void assertStoreWritesTheBytes(Node node, TierScope scope, int expectedCount) {
        assertThat(node.storage().putRef("second", CONTENT, scope).await().unwrap()).isEqualTo(ID);
        assertThat(node.holds(ID)).as("the bytes behind a confirmed store").isTrue();
        assertThat(node.storage().get(ID).await().unwrap().unwrap()).isEqualTo(CONTENT);
        assertThat(node.refCount()).isEqualTo(expectedCount);
    }

    /// `restoredCount` 0: the newest snapshot is taken after the release. 1: it is older than the release and the collection.
    private Node restartAfterCollection(int restoredCount) {
        var node = storedAndSnapshotted(restoredCount);
        var collector = StorageGarbageCollector.storageGarbageCollector(node.storage(), node.store(), SHORT_GRACE);

        collector.activate();
        pollUntil(() -> collectAndLook(node, collector), held -> !held, Duration.ofSeconds(10)).assertMet("the block to be collected");

        return restarted(restoredCount);
    }

    private static boolean collectAndLook(Node node, StorageGarbageCollector collector) {
        collector.collectGarbage();

        return node.holds(ID);
    }

    private Node restartAfterDelete(int restoredCount) {
        var node = storedAndSnapshotted(restoredCount);

        node.storage().delete(ID).await().unwrap();

        return restarted(restoredCount);
    }

    private Node storedAndSnapshotted(int restoredCount) {
        var node = Node.start(dir);

        node.storage().putRef("first", CONTENT).await().unwrap();
        if (restoredCount > 0) {
            node.snapshots().snapshotNow().unwrap();
            node.storage().deleteRef("first").await().unwrap();
        } else {
            node.storage().deleteRef("first").await().unwrap();
            node.snapshots().snapshotNow().unwrap();
        }

        return node;
    }

    private Node restarted(int restoredCount) {
        var restarted = Node.start(dir);

        assertThat(restarted.refCount()).as("the restored record").isEqualTo(restoredCount);
        assertThat(restarted.holds(ID)).as("the block is gone").isFalse();

        return restarted;
    }

    private ObservedTier secondTier() {
        return new ObservedTier(LocalDiskTier.localDiskTier(dir.resolve("second"), 1 << 20).unwrap(), TierLevel.REMOTE);
    }

    /// One life of a storage node over `dir`: the disk tier and the snapshots are durable, everything else is memory.
    private record Node(ObservedTier disk, MetadataStore store, StorageInstance storage, SnapshotManager snapshots) {
        static Node start(Path dir) {
            return start(dir, List.of());
        }

        static Node start(Path dir, List<StorageTier> laterTiers) {
            var disk = new ObservedTier(LocalDiskTier.localDiskTier(dir.resolve("blocks"), 1 << 20).unwrap(), TierLevel.LOCAL_DISK);
            var store = MetadataStore.inMemoryMetadataStore("restored-record");
            var snapshots = SnapshotManager.snapshotManager(store, SnapshotConfig.snapshotConfig(dir.resolve("snapshots"), "node"));
            var tiers = Stream.concat(Stream.of((StorageTier) disk), laterTiers.stream()).toList();

            snapshots.restoreFromLatest().unwrap().onPresent(snapshot -> install(snapshot, store));

            return new Node(disk, store, StorageInstance.storageInstance("restored-record", tiers, store), snapshots);
        }

        /// Asks the disk itself, so that the count of the tier's presence checks is the storage instance's alone.
        boolean holds(BlockId id) {
            return disk.backing.exists(id).await().unwrap();
        }

        int refCount() {
            return store.getLifecycle(ID).unwrap().refCount();
        }

        private static void install(MetadataSnapshot snapshot, MetadataStore store) {
            store.restoreLifecycles(snapshot.lifecycles());
            store.restoreRefs(snapshot.refs());
            store.restoreEpoch(snapshot.epoch());
        }
    }

    /// A durable private tier that counts what it is asked and can be told to refuse writes, deletes or presence checks.
    private static final class ObservedTier implements StorageTier {
        private final StorageTier backing;
        private final TierLevel level;
        private final AtomicInteger puts = new AtomicInteger();
        private final AtomicInteger looks = new AtomicInteger();
        private final AtomicBoolean refusePuts = new AtomicBoolean();
        private final AtomicBoolean refuseDeletes = new AtomicBoolean();
        private final AtomicBoolean refuseLooks = new AtomicBoolean();

        private ObservedTier(StorageTier backing, TierLevel level) {
            this.backing = backing;
            this.level = level;
        }

        @Override
        public Promise<Option<byte[]>> get(BlockId id) {
            return backing.get(id);
        }

        @Override
        public Promise<Unit> put(BlockId id, byte[] content) {
            puts.incrementAndGet();

            return refusePuts.get()
                   ? Causes.cause("put refused").promise()
                   : backing.put(id, content);
        }

        @Override
        public Promise<Unit> delete(BlockId id) {
            return refuseDeletes.get()
                   ? Causes.cause("delete refused").promise()
                   : backing.delete(id);
        }

        @Override
        public Promise<Boolean> exists(BlockId id) {
            looks.incrementAndGet();

            return refuseLooks.get()
                   ? Causes.cause("presence check refused").promise()
                   : backing.exists(id);
        }

        @Override
        public TierLevel level() {
            return level;
        }

        @Override
        public long usedBytes() {
            return backing.usedBytes();
        }

        @Override
        public long maxBytes() {
            return backing.maxBytes();
        }

        @Override
        public boolean isDurable() {
            return true;
        }
    }
}
