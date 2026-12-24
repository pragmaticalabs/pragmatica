package org.pragmatica.storage;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.assertj.core.api.Assertions.assertThat;
import static org.pragmatica.storage.InMemoryMetadataStore.inMemoryMetadataStore;
import static org.pragmatica.storage.MetadataSnapshot.metadataSnapshot;
import static org.pragmatica.storage.SnapshotConfig.snapshotConfig;
import static org.pragmatica.storage.SnapshotManager.snapshotManager;

class SnapshotManagerTest {

    private static final byte[] CONTENT_A = "snapshot-alpha".getBytes(StandardCharsets.UTF_8);
    private static final byte[] CONTENT_B = "snapshot-beta".getBytes(StandardCharsets.UTF_8);
    private static final byte[] CONTENT_C = "snapshot-gamma".getBytes(StandardCharsets.UTF_8);
    private static final String NODE_ID = "node-test-1";

    private static BlockId blockIdOf(byte[] content) {
        return BlockId.blockId(content).unwrap();
    }

    @Nested
    class MetadataSnapshotTests {

        @Test
        void metadataSnapshot_factory_computesHash() {
            var idA = blockIdOf(CONTENT_A);
            var lifecycle = BlockLifecycle.blockLifecycle(idA, TierLevel.MEMORY);
            var refs = Map.of("ref-a", idA);

            var snapshot = metadataSnapshot(1L, NODE_ID, List.of(lifecycle), refs);

            assertThat(snapshot.contentHash()).isNotNull();
            assertThat(snapshot.contentHash()).hasSize(32);
            assertThat(snapshot.epoch()).isEqualTo(1L);
            assertThat(snapshot.nodeId()).isEqualTo(NODE_ID);
        }

        @Test
        void metadataSnapshot_isValid_returnsTrueForUnmodified() {
            var idA = blockIdOf(CONTENT_A);
            var lifecycle = BlockLifecycle.blockLifecycle(idA, TierLevel.MEMORY);

            var snapshot = metadataSnapshot(1L, NODE_ID, List.of(lifecycle), Map.of("ref-a", idA));

            assertThat(snapshot.isValid()).isTrue();
        }

        @Test
        void metadataSnapshot_defensiveCopy_lifecyclesIsImmutable() {
            var idA = blockIdOf(CONTENT_A);
            var lifecycle = BlockLifecycle.blockLifecycle(idA, TierLevel.MEMORY);
            var mutableList = new ArrayList<>(List.of(lifecycle));

            var snapshot = metadataSnapshot(1L, NODE_ID, mutableList, Map.of());

            mutableList.clear();
            assertThat(snapshot.lifecycles()).hasSize(1);
        }

        @Test
        void metadataSnapshot_contentHash_returnsDefensiveCopy() {
            var idA = blockIdOf(CONTENT_A);
            var snapshot = metadataSnapshot(1L, NODE_ID, List.of(), Map.of("ref-a", idA));

            var firstHash = snapshot.contentHash();
            var secondHash = snapshot.contentHash();

            assertThat(firstHash).isEqualTo(secondHash);
            assertThat(firstHash).isNotSameAs(secondHash);
        }
    }

    @Nested
    class InMemoryMetadataStoreEpochTests {

        private InMemoryMetadataStore store;

        @BeforeEach
        void setUp() {
            store = inMemoryMetadataStore("epoch-test");
        }

        @Test
        void currentEpoch_initiallyZero() {
            assertThat(store.currentEpoch()).isZero();
        }

        @Test
        void currentEpoch_incrementsOnCreate() {
            var id = blockIdOf(CONTENT_A);
            store.createLifecycle(BlockLifecycle.blockLifecycle(id, TierLevel.MEMORY));

            assertThat(store.currentEpoch()).isEqualTo(1);
        }

        @Test
        void currentEpoch_incrementsOnClaim() {
            var id = blockIdOf(CONTENT_A);
            store.claimBlock(id, BlockLifecycle.blockLifecycle(id, TierLevel.MEMORY));

            assertThat(store.currentEpoch()).isEqualTo(1);
        }

        @Test
        void currentEpoch_incrementsOnCompute() {
            var id = blockIdOf(CONTENT_A);
            store.createLifecycle(BlockLifecycle.blockLifecycle(id, TierLevel.MEMORY));
            var epochAfterCreate = store.currentEpoch();

            store.computeLifecycle(id, BlockLifecycle::withRefCountIncremented);

            assertThat(store.currentEpoch()).isEqualTo(epochAfterCreate + 1);
        }

        @Test
        void listAllLifecycles_returnsAllEntries() {
            var idA = blockIdOf(CONTENT_A);
            var idB = blockIdOf(CONTENT_B);
            store.createLifecycle(BlockLifecycle.blockLifecycle(idA, TierLevel.MEMORY));
            store.createLifecycle(BlockLifecycle.blockLifecycle(idB, TierLevel.LOCAL_DISK));

            var all = store.listAllLifecycles();

            assertThat(all).hasSize(2);
            assertThat(all.stream().map(BlockLifecycle::blockId))
                .containsExactlyInAnyOrder(idA, idB);
        }

        @Test
        void restoreLifecycles_replacesExistingEntries() {
            var idA = blockIdOf(CONTENT_A);
            store.createLifecycle(BlockLifecycle.blockLifecycle(idA, TierLevel.MEMORY));

            var idB = blockIdOf(CONTENT_B);
            var replacement = BlockLifecycle.blockLifecycle(idB, TierLevel.LOCAL_DISK);
            store.restoreLifecycles(List.of(replacement));

            assertThat(store.containsBlock(idA)).isFalse();
            assertThat(store.containsBlock(idB)).isTrue();
            assertThat(store.listAllLifecycles()).hasSize(1);
        }

        @Test
        void listAllRefs_returnsAllMappings() {
            var idA = blockIdOf(CONTENT_A);
            var idB = blockIdOf(CONTENT_B);
            store.putRef("ref-alpha", idA);
            store.putRef("ref-beta", idB);

            var allRefs = store.listAllRefs();

            assertThat(allRefs).hasSize(2);
            assertThat(allRefs).containsEntry("ref-alpha", idA);
            assertThat(allRefs).containsEntry("ref-beta", idB);
        }

        /// #1012: a restored snapshot carries the epoch its file name was derived from. Dropping it
        /// restarts the sequence near zero on every boot, so the next snapshot is written under
        /// every retained predecessor and becomes the prune's first victim.
        @Test
        void restoreEpoch_raisesEpochToSnapshotValue() {
            store.restoreEpoch(4_200L);

            assertThat(store.currentEpoch()).isEqualTo(4_200L);
        }

        /// The epoch is a monotonic mutation counter and the snapshot file-name sequence at once, so
        /// restoring an older snapshot over a store that has already moved on must not rewind it --
        /// that would hand out file names the store has already retired.
        @Test
        void restoreEpoch_neverLowersEpoch() {
            var id = blockIdOf(CONTENT_A);

            store.createLifecycle(BlockLifecycle.blockLifecycle(id, TierLevel.MEMORY));
            store.restoreEpoch(0L);

            assertThat(store.currentEpoch()).isEqualTo(1L);
        }

        @Test
        void restoreRefs_replacesExistingMappings() {
            var idA = blockIdOf(CONTENT_A);
            store.putRef("old-ref", idA);

            var idB = blockIdOf(CONTENT_B);
            store.restoreRefs(Map.of("new-ref", idB));

            assertThat(store.resolveRef("old-ref").isEmpty()).isTrue();
            assertThat(store.resolveRef("new-ref").isPresent()).isTrue();
        }
    }

    @Nested
    class SnapshotManagerTests {

        @TempDir
        Path tempDir;

        private InMemoryMetadataStore store;

        @BeforeEach
        void setUp() {
            store = inMemoryMetadataStore("snap-test");
        }

        @Test
        void maybeSnapshot_belowThreshold_noSnapshot() throws IOException {
            var config = snapshotConfig(tempDir, 100, 600_000, 5, NODE_ID);
            var manager = snapshotManager(store, config);

            var id = blockIdOf(CONTENT_A);
            store.createLifecycle(BlockLifecycle.blockLifecycle(id, TierLevel.MEMORY));

            manager.maybeSnapshot();

            assertThat(snapshotFileCount(tempDir)).isZero();
        }

        @Test
        void forceSnapshot_writesFile() throws IOException {
            var config = snapshotConfig(tempDir, 100, 600_000, 5, NODE_ID);
            var manager = snapshotManager(store, config);

            var id = blockIdOf(CONTENT_A);
            store.createLifecycle(BlockLifecycle.blockLifecycle(id, TierLevel.MEMORY));
            store.putRef("artifact-1", id);

            manager.forceSnapshot();

            assertThat(snapshotFileCount(tempDir)).isEqualTo(1);
        }

        @Test
        void forceSnapshot_createsLatestSymlink() {
            var config = snapshotConfig(tempDir, 100, 600_000, 5, NODE_ID);
            var manager = snapshotManager(store, config);

            manager.forceSnapshot();

            var latestFile = tempDir.resolve("LATEST");
            assertThat(Files.exists(latestFile)).isTrue();
        }

        @Test
        void restoreFromLatest_afterSnapshot_returnsSnapshot() {
            var config = snapshotConfig(tempDir, 100, 600_000, 5, NODE_ID);
            var manager = snapshotManager(store, config);

            var idA = blockIdOf(CONTENT_A);
            store.createLifecycle(BlockLifecycle.blockLifecycle(idA, TierLevel.MEMORY));
            store.putRef("my-ref", idA);

            manager.forceSnapshot();

            var restored = manager.restoreFromLatest().unwrap();

            var snap = restored.unwrap();
            assertThat(snap.lifecycles()).hasSize(1);
            assertThat(snap.refs()).containsKey("my-ref");
            assertThat(snap.isValid()).isTrue();
        }

        @Test
        void restoreFromLatest_noSnapshot_returnsNone() {
            var config = snapshotConfig(tempDir, 100, 600_000, 5, NODE_ID);
            var manager = snapshotManager(store, config);

            var restored = manager.restoreFromLatest().unwrap();

            assertThat(restored.isEmpty()).isTrue();
        }

        @Test
        void forceSnapshot_prunesOldSnapshots() throws IOException {
            var retentionCount = 2;
            var config = snapshotConfig(tempDir, 1, 600_000, retentionCount, NODE_ID);
            var manager = snapshotManager(store, config);

            for (int i = 0; i < 5; i++) {
                var content = ("prune-content-" + i).getBytes(StandardCharsets.UTF_8);
                var id = blockIdOf(content);
                store.createLifecycle(BlockLifecycle.blockLifecycle(id, TierLevel.MEMORY));
                manager.forceSnapshot();
            }

            assertThat(snapshotFileCount(tempDir)).isLessThanOrEqualTo(retentionCount);
        }

        @Test
        void maybeSnapshot_epochThresholdExceeded_takesSnapshot() throws IOException {
            var config = snapshotConfig(tempDir, 2, 600_000, 5, NODE_ID);
            var manager = snapshotManager(store, config);

            var idA = blockIdOf(CONTENT_A);
            store.createLifecycle(BlockLifecycle.blockLifecycle(idA, TierLevel.MEMORY));
            var idB = blockIdOf(CONTENT_B);
            store.createLifecycle(BlockLifecycle.blockLifecycle(idB, TierLevel.MEMORY));

            manager.maybeSnapshot();

            assertThat(snapshotFileCount(tempDir)).isEqualTo(1);
        }

        @Test
        void roundTrip_snapshotThenRestore_preservesData() {
            var config = snapshotConfig(tempDir, 100, 600_000, 5, NODE_ID);
            var manager = snapshotManager(store, config);

            var idA = blockIdOf(CONTENT_A);
            var idB = blockIdOf(CONTENT_B);
            var idC = blockIdOf(CONTENT_C);
            store.createLifecycle(BlockLifecycle.blockLifecycle(idA, TierLevel.MEMORY));
            store.createLifecycle(BlockLifecycle.blockLifecycle(idB, TierLevel.LOCAL_DISK));
            store.createLifecycle(BlockLifecycle.blockLifecycle(idC, TierLevel.MEMORY));
            store.putRef("alpha", idA);
            store.putRef("beta", idB);

            manager.forceSnapshot();

            var freshStore = inMemoryMetadataStore("restored");
            var freshManager = snapshotManager(freshStore, config);

            var restored = freshManager.restoreFromLatest().unwrap();

            var snap = restored.unwrap();
            assertThat(snap.lifecycles()).hasSize(3);
            assertThat(snap.refs()).hasSize(2);
            assertThat(snap.refs()).containsKey("alpha");
            assertThat(snap.refs()).containsKey("beta");
            assertThat(snap.isValid()).isTrue();

            freshStore.restoreLifecycles(snap.lifecycles());
            freshStore.restoreRefs(snap.refs());

            assertThat(freshStore.containsBlock(idA)).isTrue();
            assertThat(freshStore.containsBlock(idB)).isTrue();
            assertThat(freshStore.containsBlock(idC)).isTrue();
            assertThat(freshStore.resolveRef("alpha").isPresent()).isTrue();
            assertThat(freshStore.resolveRef("beta").isPresent()).isTrue();
        }

        /// #737 fix round 2: orphanedAt must survive a snapshot round-trip. Without this, a node
        /// restart would silently reintroduce the original bug -- restored orphaned blocks would
        /// fall back through the pre-round-2 6-arg factory (orphanedAt = lastAccessedAt), robbing
        /// them of an accurate grace start exactly like the unfixed GC filter did.
        @Test
        void roundTrip_snapshotThenRestore_preservesOrphanedAt() {
            var config = snapshotConfig(tempDir, 100, 600_000, 5, NODE_ID);
            var manager = snapshotManager(store, config);

            var idA = blockIdOf(CONTENT_A);
            store.createLifecycle(BlockLifecycle.blockLifecycle(idA, TierLevel.MEMORY));
            store.computeLifecycle(idA, BlockLifecycle::withRefCountDecremented);
            var expectedOrphanedAt = store.getLifecycle(idA).unwrap().orphanedAt();

            assertThat(expectedOrphanedAt).isNotZero();

            manager.forceSnapshot();

            var freshStore = inMemoryMetadataStore("restored-orphaned-at");
            var freshManager = snapshotManager(freshStore, config);
            var snap = freshManager.restoreFromLatest().unwrap().unwrap();

            freshStore.restoreLifecycles(snap.lifecycles());

            assertThat(freshStore.getLifecycle(idA).unwrap().orphanedAt()).isEqualTo(expectedOrphanedAt);
        }

        /// #1012 reproducer. A restart resets the in-memory metadata epoch to zero, so the first
        /// snapshot written after the restart carries a LOWER sequence number than every retained
        /// predecessor. Pruning picks the oldest files by that sequence number -- which is now the
        /// file `LATEST` was pointed at moments earlier -- and deletes it. The pointer is left
        /// dangling, so every later boot restores nothing and keeps writing low-sequence snapshots:
        /// the corruption sustains itself rather than costing one file.
        @Test
        void forceSnapshot_afterEpochReset_keepsLatestTargetOnDisk() throws IOException {
            var config = snapshotConfig(tempDir, 1, 600_000, 2, NODE_ID);
            var beforeRestart = snapshotManager(store, config);

            for (var i = 0; i < 3; i++) {
                var content = ("pre-restart-" + i).getBytes(StandardCharsets.UTF_8);

                store.createLifecycle(BlockLifecycle.blockLifecycle(blockIdOf(content), TierLevel.MEMORY));
                beforeRestart.forceSnapshot();
            }

            var restartedStore = inMemoryMetadataStore("after-restart");
            var afterRestart = snapshotManager(restartedStore, config);

            restartedStore.createLifecycle(BlockLifecycle.blockLifecycle(blockIdOf(CONTENT_A), TierLevel.MEMORY));
            afterRestart.forceSnapshot();

            assertThat(latestTarget(tempDir)).exists();
            assertThat(afterRestart.restoreFromLatest().unwrap().isPresent()).isTrue();
        }

        /// #1012: prune order must come from the epoch the file name ENCODES, not from the name
        /// itself. `snapshot-%06d.dat` zero-pads to six digits, so lexicographic order agrees with
        /// numeric order only below epoch 1_000_000; above it `snapshot-1000000.dat` sorts ahead of
        /// `snapshot-999999.dat` and the NEWEST retained snapshot becomes the first prune victim.
        /// The LATEST-target guard cannot catch this one -- the mis-ordered file is not the file the
        /// pointer names -- so this pins the ordering independently of that guard.
        @Test
        void forceSnapshot_prunesByEpochOrder_notByFileName() throws IOException {
            var config = snapshotConfig(tempDir, 1, 600_000, 1, NODE_ID);
            var older = tempDir.resolve("snapshot-999999.dat");
            var newer = tempDir.resolve("snapshot-1000000.dat");

            Files.writeString(older, "stale snapshot body");
            Files.writeString(newer, "stale snapshot body");

            var manager = snapshotManager(store, config);

            store.createLifecycle(BlockLifecycle.blockLifecycle(blockIdOf(CONTENT_A), TierLevel.MEMORY));
            manager.forceSnapshot();

            // Deliberately says nothing about the LATEST target: that is
            // forceSnapshot_afterEpochReset_keepsLatestTargetOnDisk's claim, and asserting it here
            // too would make this test redden for the guard as well as for the ordering, so neither
            // test could pin its own hunk.
            assertThat(newer).exists();
            assertThat(older).doesNotExist();
        }

        /// The inert manager never claims a snapshot on disk, and its restore finds none, which lets a readiness gate open.
        @Test
        void noopManager_failsASnapshotAskedForNow_andRestoresNone() {
            SnapshotManager.NOOP.maybeSnapshot();
            SnapshotManager.NOOP.forceSnapshot();

            assertThat(SnapshotManager.NOOP.snapshotNow().isFailure()).isTrue();
            assertThat(SnapshotManager.NOOP.restoreFromLatest().unwrap().isEmpty()).isTrue();
            assertThat(SnapshotManager.NOOP.lastSnapshotEpoch()).isZero();
            assertThat(SnapshotManager.NOOP.lastSnapshotTimestamp()).isZero();
        }

        /// Resolves whatever `LATEST` currently names against the snapshot directory, WITHOUT
        /// asserting the target exists -- a dangling pointer is exactly what the tests above are
        /// looking for, so the resolution must survive it and let the assertion do the judging.
        private static Path latestTarget(Path dir) throws IOException {
            return dir.resolve(Files.readString(dir.resolve("LATEST")).trim());
        }

        private long snapshotFileCount(Path dir) throws IOException {
            if (!Files.exists(dir)) {
                return 0;
            }

            try (Stream<Path> files = Files.list(dir)) {
                return files.filter(p -> p.getFileName().toString().startsWith("snapshot-"))
                            .filter(p -> p.getFileName().toString().endsWith(".dat"))
                            .count();
            }
        }
    }
}
