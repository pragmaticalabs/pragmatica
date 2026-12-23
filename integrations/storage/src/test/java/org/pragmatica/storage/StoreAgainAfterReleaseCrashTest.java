package org.pragmatica.storage;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.assertj.core.api.Assertions.assertThat;
import static org.pragmatica.testing.PollUntil.pollUntil;

/// #4419: content whose last reference was dropped, and which is then stored again, must survive a crash as soon as the
/// second store has returned success.
///
/// The crash is imitated by abandoning the running node's objects: nothing is closed and no further snapshot is taken, so
/// whatever only its memory held is gone. The next node is built from the same directories, over the same disk tier files,
/// from the newest metadata snapshot on disk.
class StoreAgainAfterReleaseCrashTest {
    private static final byte[] CONTENT = "stored, released, stored again".getBytes(StandardCharsets.UTF_8);
    private static final byte[] RELEASED_FOR_GOOD = "stored, released".getBytes(StandardCharsets.UTF_8);
    private static final GarbageCollectorConfig SHORT_GRACE = GarbageCollectorConfig.garbageCollectorConfig(1, 500);

    @TempDir
    Path dir;

    @Test
    void contentStoredAgainAfterItsRelease_survivesACrashBeforeTheNextSnapshot() {
        var node = Node.start(dir);
        var id = storeReleaseSnapshotAndStoreAgain(node);

        var restarted = Node.start(dir);

        collectWithTheGracePeriodOver(restarted);

        assertStillReadable(restarted, id);
    }

    /// The control: the same sequence, except that a snapshot records the second store before the crash.
    @Test
    void contentStoredAgainAfterItsRelease_survivesACrashAfterTheNextSnapshot() {
        var node = Node.start(dir);
        var id = storeReleaseSnapshotAndStoreAgain(node);

        node.snapshots().snapshotNow().unwrap();

        var restarted = Node.start(dir);

        collectWithTheGracePeriodOver(restarted);

        assertStillReadable(restarted, id);
    }

    private static BlockId storeReleaseSnapshotAndStoreAgain(Node node) {
        var id = node.storage().putRef("first", CONTENT).await().unwrap();

        node.storage().putRef("released", RELEASED_FOR_GOOD).await().unwrap();
        node.storage().deleteRef("first").await().unwrap();
        node.storage().deleteRef("released").await().unwrap();

        var recorded = node.snapshots().snapshotNow().unwrap();

        assertThat(recorded.lifecycles()).as("the snapshot records both releases")
                                         .hasSize(2)
                                         .allMatch(BlockLifecycle::isOrphaned);

        var again = node.storage().putRef("second", CONTENT).await().unwrap();

        assertThat(again).as("same content, same block").isEqualTo(id);
        assertThat(node.store().getLifecycle(id).unwrap().refCount()).as("the second store holds a reference").isEqualTo(1);

        return id;
    }

    /// The block released for good is the witness that the collector ran with the grace period over. It was released last,
    /// so once it is collected the grace period of the other release is over too.
    private static void collectWithTheGracePeriodOver(Node node) {
        var witness = BlockId.blockId(RELEASED_FOR_GOOD).unwrap();
        var collector = StorageGarbageCollector.storageGarbageCollector(node.storage(), node.store(), SHORT_GRACE);

        assertThat(node.holds(witness)).as("the witness is on disk before the collection").isTrue();

        collector.activate();
        pollUntil(() -> collectAndLook(node, collector, witness), held -> !held, Duration.ofSeconds(10)).assertMet("the witness to be collected");
    }

    private static boolean collectAndLook(Node node, StorageGarbageCollector collector, BlockId witness) {
        collector.collectGarbage();

        return node.holds(witness);
    }

    private static void assertStillReadable(Node node, BlockId id) {
        var found = node.storage().get(id).await().unwrap();

        assertThat(found.isPresent()).as("content whose store returned success is readable after the crash and a collection").isTrue();
        assertThat(found.unwrap()).isEqualTo(CONTENT);
    }

    /// One life of a storage node over `dir`: the disk tier and the snapshots are durable, everything else is memory.
    private record Node(LocalDiskTier disk, MetadataStore store, StorageInstance storage, SnapshotManager snapshots) {
        static Node start(Path dir) {
            var disk = LocalDiskTier.localDiskTier(dir.resolve("blocks"), 1 << 20).unwrap();
            var store = MetadataStore.inMemoryMetadataStore("store-again");
            var snapshots = SnapshotManager.snapshotManager(store, SnapshotConfig.snapshotConfig(dir.resolve("snapshots"), "node"));

            snapshots.restoreFromLatest().unwrap().onPresent(snapshot -> install(snapshot, store));

            return new Node(disk, store, StorageInstance.storageInstance("store-again", List.of(disk), store), snapshots);
        }

        boolean holds(BlockId id) {
            return disk.exists(id).await().unwrap();
        }

        private static void install(MetadataSnapshot snapshot, MetadataStore store) {
            store.restoreLifecycles(snapshot.lifecycles());
            store.restoreRefs(snapshot.refs());
            store.restoreEpoch(snapshot.epoch());
        }
    }
}
