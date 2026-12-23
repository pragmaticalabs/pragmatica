package org.pragmatica.storage;

import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.function.BooleanSupplier;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.fail;

/// [StorageInstance#view] serves blocks from an evicting memory tier: verified when they enter, read-only for the caller,
/// and gone when the block is deleted, also when the delete meets a read in progress.
class StorageInstanceViewTest {
    private static final int BLOCK = 100;

    private final GatedDurableTier disk = new GatedDurableTier();
    private final MemoryTier memory = MemoryTier.evictingMemoryTier(2 * BLOCK + BLOCK / 2, List.of(disk));
    private final MetadataStore store = MetadataStore.inMemoryMetadataStore("view");
    private final StorageInstance storage = StorageInstance.storageInstance("view", List.of(memory, disk), store);

    private static byte[] block(int seed) {
        var content = new byte[BLOCK];

        Arrays.fill(content, (byte) seed);

        return content;
    }

    private static byte[] bytesOf(ByteBuffer view) {
        var content = new byte[view.remaining()];

        view.get(content);

        return content;
    }

    private static byte[] viewed(StorageInstance storage, BlockId id) {
        return bytesOf(storage.view(id).await().unwrap().unwrap());
    }

    private boolean inMemory(BlockId id) {
        return memory.exists(id).await().unwrap();
    }

    /// Written through, then dropped from memory, as an eviction leaves it.
    private BlockId onDiskOnly(int seed) {
        var id = storage.put(block(seed)).await().unwrap();

        memory.delete(id).await().unwrap();

        return id;
    }

    private static void awaitTrue(BooleanSupplier condition, String what) throws InterruptedException {
        var deadline = System.nanoTime() + 15_000_000_000L;

        while (!condition.getAsBoolean()) {
            if (System.nanoTime() > deadline) {
                throw new AssertionError("timed out waiting for " + what);
            }
            Thread.sleep(5);
        }
    }

    @Test
    void view_blockReadFromDisk_isKeptAndServedFromMemoryNext() {
        var id = onDiskOnly(1);

        assertThat(viewed(storage, id)).isEqualTo(block(1));
        assertThat(inMemory(id)).isTrue();
        assertThat(viewed(storage, id)).isEqualTo(block(1));
        assertThat(disk.gets.get()).as("the disk was read once").isEqualTo(1);
    }

    @Test
    void view_moreBlocksThanFit_servesEachOne() {
        var ids = List.of(onDiskOnly(1), onDiskOnly(2), onDiskOnly(3));

        for (var round = 0; round < 3; round++ ) {
            for (var i = 0; i < ids.size(); i++ ) {
                assertThat(viewed(storage, ids.get(i))).isEqualTo(block(i + 1));
                assertThat(memory.usedBytes()).isPositive().isLessThanOrEqualTo(memory.maxBytes());
            }
        }
    }

    @Test
    void view_unknownBlock_isEmpty() {
        assertThat(storage.view(BlockId.blockId(block(9)).unwrap()).await().unwrap().isPresent()).isFalse();
    }

    @Test
    void view_blockLargerThanTheMemoryTier_isServedWithoutBeingKept() {
        var large = new byte[3 * BLOCK];
        var id = storage.put(large).await().unwrap();

        assertThat(viewed(storage, id)).isEqualTo(large);
        assertThat(inMemory(id)).isFalse();
        assertThat(memory.usedBytes()).isZero();
    }

    @Test
    void view_blockDamagedOnDisk_isRefusedAndNotKept(@TempDir Path dir) throws Exception {
        var realDisk = LocalDiskTier.localDiskTier(dir, 1024 * 1024).unwrap();
        var realMemory = MemoryTier.evictingMemoryTier(1024, List.of(realDisk));
        var onRealDisk = StorageInstance.storageInstance("damaged", List.of(realMemory, realDisk));
        var id = onRealDisk.put(block(1)).await().unwrap();

        realMemory.delete(id).await().unwrap();
        assertThat(viewed(onRealDisk, id)).as("control: readable before the damage").isEqualTo(block(1));
        realMemory.delete(id).await().unwrap();
        damageTheBlockUnder(dir);

        onRealDisk.view(id)
                  .await()
                  .onSuccess(_ -> fail("a damaged block was served"))
                  .onFailure(cause -> assertThat(cause).isInstanceOf(StorageError.IntegrityError.class));
        assertThat(realMemory.exists(id).await().unwrap()).as("it did not enter the memory tier").isFalse();
    }

    private static void damageTheBlockUnder(Path dir) throws Exception {
        try (var files = Files.walk(dir)) {
            var blocks = files.filter(Files::isRegularFile)
                              .filter(StorageInstanceViewTest::isTheBlock)
                              .toList();

            assertThat(blocks).as("control: the block's file").hasSize(1);

            var bytes = Files.readAllBytes(blocks.getFirst());

            bytes[bytes.length / 2] ^= 1;
            Files.write(blocks.getFirst(), bytes);
        }
    }

    private static boolean isTheBlock(Path file) {
        return file.toFile().length() == BLOCK;
    }

    @Test
    void view_callerAltersEveryArrayItHolds_keptBytesStay() {
        var given = block(1);
        var id = storage.put(given).await().unwrap();

        given[0] = 99;
        storage.get(id).await().unwrap().unwrap()[1] = 99;

        assertThat(storage.view(id).await().unwrap().unwrap().isReadOnly()).as("from memory").isTrue();
        assertThat(viewed(storage, id)).isEqualTo(block(1));

        memory.delete(id).await().unwrap();
        assertThat(storage.view(id).await().unwrap().unwrap().isReadOnly()).as("from disk").isTrue();
        assertThat(viewed(storage, id)).isEqualTo(block(1));
    }

    @Test
    void view_twoReadersOfOneBlock_doNotShareAPosition() {
        var id = onDiskOnly(1);
        var one = storage.view(id).await().unwrap().unwrap();
        var other = storage.view(id).await().unwrap().unwrap();

        one.position(BLOCK);

        assertThat(other.remaining()).isEqualTo(BLOCK);
    }

    @Test
    void view_instanceWithoutAnEvictingTier_answersAsGet() {
        var plain = StorageInstance.storageInstance("plain", List.of(MemoryTier.memoryTier(1024), new GatedDurableTier()));
        var id = plain.put(block(1)).await().unwrap();

        assertThat(plain.view(id).await().unwrap().unwrap().isReadOnly()).isTrue();
        assertThat(viewed(plain, id)).isEqualTo(block(1));
    }

    @Test
    void view_blockDeletedWhileBeingFetched_isNotLeftInMemory() throws Exception {
        var id = onDiskOnly(1);

        disk.holdGets.set(true);

        var view = storage.view(id);

        awaitTrue(() -> disk.heldGets() > 0, "the read to reach the disk");
        storage.delete(id).await().unwrap();
        disk.releaseGets();
        view.await();

        assertThat(inMemory(id)).isFalse();
        assertThat(memory.usedBytes()).isZero();
        assertThat(storage.view(id).await().unwrap().isPresent()).as("the block stays deleted").isFalse();
    }

    @Test
    void view_fetchedWhileADeleteIsStillRunning_isNotLeftInMemory() throws Exception {
        var id = onDiskOnly(1);

        disk.holdGets.set(true);
        disk.holdDeletes.set(true);

        var view = storage.view(id);

        awaitTrue(() -> disk.heldGets() > 0, "the read to reach the disk");

        var delete = storage.delete(id);

        awaitTrue(() -> disk.heldDeletes() > 0, "the delete to reach the disk");
        disk.releaseGets();
        view.await();
        assertThat(disk.exists(id).await().unwrap()).as("control: the disk still holds it").isTrue();
        assertThat(inMemory(id)).isFalse();

        disk.releaseDeletes();
        delete.await().unwrap();
        assertThat(inMemory(id)).isFalse();
    }

    @Test
    void view_fetchedWhileACollectionIsStillRunning_isNotLeftInMemory() throws Exception {
        var id = onDiskOnly(1);

        disk.holdGets.set(true);
        disk.holdDeletes.set(true);

        var view = storage.view(id);

        awaitTrue(() -> disk.heldGets() > 0, "the read to reach the disk");

        var collection = storage.deleteFromPrivateTiers(store.getLifecycle(id).unwrap());

        awaitTrue(() -> disk.heldDeletes() > 0, "the collection to reach the disk");
        disk.releaseGets();
        view.await();
        assertThat(inMemory(id)).isFalse();

        disk.releaseDeletes();
        assertThat(collection.await().unwrap()).as("control: the block was collected").isTrue();
        assertThat(inMemory(id)).isFalse();
    }

    @Test
    void put_blockKeptInTheEvictingTier_isNotRecordedAsPresentThere() {
        var id = storage.put(block(1)).await().unwrap();

        assertThat(inMemory(id)).as("control: a write also enters the memory tier").isTrue();
        assertThat(store.getLifecycle(id).unwrap().presentIn()).doesNotContain(TierLevel.MEMORY);
    }
}
