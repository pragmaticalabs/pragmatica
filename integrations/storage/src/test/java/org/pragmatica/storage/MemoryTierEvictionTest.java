package org.pragmatica.storage;

import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.IntStream;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.fail;

/// An evicting memory tier drops the least recently used block another tier holds durably, and never the only copy.
class MemoryTierEvictionTest {
    private static final int BLOCK = 100;
    private static final int ROOM_FOR_TWO = 2 * BLOCK + BLOCK / 2;

    private final GatedDurableTier disk = new GatedDurableTier();
    private final MemoryTier tier = MemoryTier.evictingMemoryTier(ROOM_FOR_TWO, List.of(disk));
    private final byte[] first = block(1);
    private final byte[] second = block(2);
    private final byte[] third = block(3);

    private static byte[] block(int seed) {
        var content = new byte[BLOCK];

        Arrays.fill(content, (byte) seed);

        return content;
    }

    private static BlockId idOf(byte[] content) {
        return BlockId.blockId(content).unwrap();
    }

    private void putDurable(byte[] content) {
        disk.put(idOf(content), content).await().unwrap();
        tier.put(idOf(content), content).await().unwrap();
    }

    private void putInMemoryOnly(byte[] content) {
        tier.put(idOf(content), content).await().unwrap();
    }

    private boolean holds(byte[] content) {
        return tier.exists(idOf(content)).await().unwrap();
    }

    private static void assertRefusedAsFull(MemoryTier tier, byte[] content) {
        tier.put(idOf(content), content)
            .await()
            .onSuccess(_ -> fail("a full tier accepted the block"))
            .onFailure(cause -> assertThat(cause).isInstanceOf(StorageError.TierFull.class));
    }

    @Test
    void put_thirdBlockIntoRoomForTwo_dropsTheOldest() {
        putDurable(first);
        putDurable(second);
        putDurable(third);

        assertThat(holds(first)).as("the oldest left").isFalse();
        assertThat(holds(second)).isTrue();
        assertThat(holds(third)).isTrue();
        assertThat(tier.usedBytes()).isEqualTo(2 * BLOCK);
    }

    @Test
    void put_fullTierAfterTheOldestWasRead_dropsTheOtherOne() {
        putDurable(first);
        putDurable(second);
        tier.get(idOf(first)).await().unwrap();
        putDurable(third);

        assertThat(holds(first)).as("just read").isTrue();
        assertThat(holds(second)).as("now the least recently used").isFalse();
    }

    @Test
    void put_fullTierAfterTheOldestWasViewed_dropsTheOtherOne() {
        putDurable(first);
        putDurable(second);
        assertThat(tier.view(idOf(first)).isPresent()).isTrue();
        putDurable(third);

        assertThat(holds(first)).as("just viewed").isTrue();
        assertThat(holds(second)).isFalse();
    }

    @Test
    void put_onlyTierFull_refusesAndDropsNothing() {
        var onlyTier = MemoryTier.evictingMemoryTier(ROOM_FOR_TWO, List.of());

        onlyTier.put(idOf(first), first).await().unwrap();
        onlyTier.put(idOf(second), second).await().unwrap();

        assertRefusedAsFull(onlyTier, third);
        assertThat(onlyTier.exists(idOf(first)).await().unwrap()).isTrue();
        assertThat(onlyTier.exists(idOf(second)).await().unwrap()).isTrue();
        assertThat(onlyTier.usedBytes()).isEqualTo(2 * BLOCK);
    }

    @Test
    void put_onlyOtherTierIsNotDurable_refusesAndDropsNothing() {
        var cache = MemoryTier.memoryTier(Long.MAX_VALUE / 4);
        var besideACache = MemoryTier.evictingMemoryTier(ROOM_FOR_TWO, List.of(cache));

        for (var content : List.of(first, second)) {
            cache.put(idOf(content), content).await().unwrap();
            besideACache.put(idOf(content), content).await().unwrap();
        }

        assertRefusedAsFull(besideACache, third);
        assertThat(besideACache.usedBytes()).isEqualTo(2 * BLOCK);
    }

    @Test
    void put_plainMemoryTierFull_refusesAsBefore() {
        var plain = MemoryTier.memoryTier(ROOM_FOR_TWO);

        plain.put(idOf(first), first).await().unwrap();
        plain.put(idOf(second), second).await().unwrap();

        assertRefusedAsFull(plain, third);
        assertThat(plain.isEvicting()).isFalse();
        assertThat(plain.usedBytes()).isEqualTo(2 * BLOCK);
    }

    @Test
    void put_oldestIsNotHeldDurably_dropsALaterOne() {
        putInMemoryOnly(first);
        putDurable(second);
        putDurable(third);

        assertThat(holds(first)).as("the only copy stays").isTrue();
        assertThat(holds(second)).as("the oldest that may leave").isFalse();
        assertThat(holds(third)).isTrue();
    }

    @Test
    void put_nothingIsHeldDurably_refusesAndDropsNothing() {
        putInMemoryOnly(first);
        putInMemoryOnly(second);

        assertRefusedAsFull(tier, third);
        assertThat(holds(first)).isTrue();
        assertThat(holds(second)).isTrue();
    }

    @Test
    void put_durableBlocksFreeTooLittle_dropsNoneOfThem() {
        putDurable(first);
        putInMemoryOnly(second);

        assertRefusedAsFull(tier, new byte[2 * BLOCK]);
        assertThat(holds(first)).as("dropping it would not have made the room").isTrue();
        assertThat(holds(second)).isTrue();
    }

    @Test
    void put_durableTierCannotAnswer_dropsNothing() {
        putDurable(first);
        putDurable(second);
        disk.failExists.set(true);

        assertRefusedAsFull(tier, third);
        assertThat(holds(first)).isTrue();
        assertThat(holds(second)).isTrue();
    }

    @Test
    void put_blockOverTheMaximum_refusesAndDropsNothing() {
        putDurable(first);
        putDurable(second);

        assertRefusedAsFull(tier, new byte[ROOM_FOR_TWO + 1]);
        assertThat(holds(first)).isTrue();
        assertThat(holds(second)).isTrue();
    }

    @Test
    void put_oldestDeletedAndWrittenAgainWhileAskedAbout_keepsTheNewCopy() {
        var rewritten = new AtomicBoolean();

        putDurable(first);
        putDurable(second);
        disk.beforeExistsAnswer = id -> {
            if (id.equals(idOf(first)) && rewritten.compareAndSet(false, true)) {
                disk.delete(id).await().unwrap();
                tier.delete(id).await().unwrap();
                putInMemoryOnly(first);
            }
        };
        tier.put(idOf(third), third).await();

        assertThat(rewritten.get()).as("control: the block was asked about").isTrue();
        assertThat(holds(first)).as("the answer was about the copy that is gone; this one is the only copy").isTrue();
        assertThat(tier.usedBytes()).isLessThanOrEqualTo(ROOM_FOR_TWO);
    }

    @Test
    void put_oldestWrittenAgainWhileAskedAbout_keepsTheNewCopy() {
        var rewritten = new AtomicBoolean();

        putDurable(first);
        putDurable(second);
        disk.beforeExistsAnswer = id -> {
            if (id.equals(idOf(first)) && rewritten.compareAndSet(false, true)) {
                putInMemoryOnly(first);
            }
        };
        tier.put(idOf(third), third).await();

        assertThat(holds(first)).as("a writer relies on the copy it has just put").isTrue();
    }

    @Test
    void put_blockAlreadyHeldInAFullTier_dropsNothing() {
        putDurable(first);
        putDurable(second);
        putDurable(first);

        assertThat(holds(first)).isTrue();
        assertThat(holds(second)).isTrue();
        assertThat(tier.usedBytes()).isEqualTo(2 * BLOCK);
    }

    @Test
    void keep_blockAlreadyHeld_storesNothingToTakeBack() {
        putDurable(first);

        assertThat(tier.keep(idOf(first), first).await().unwrap().isPresent()).isFalse();
        assertThat(tier.usedBytes()).isEqualTo(BLOCK);
    }

    @Test
    void takeBack_blockWrittenAgain_leavesTheNewCopy() {
        var kept = tier.keep(idOf(first), first).await().unwrap().unwrap();

        putInMemoryOnly(first);

        assertThat(tier.takeBack(kept)).as("nothing freed").isZero();
        assertThat(holds(first)).isTrue();
        assertThat(tier.usedBytes()).isEqualTo(BLOCK);
    }

    @Test
    void takeBack_blockStillTheKeptOne_removesIt() {
        var kept = tier.keep(idOf(first), first).await().unwrap().unwrap();

        assertThat(tier.takeBack(kept)).isEqualTo(BLOCK);
        assertThat(holds(first)).isFalse();
        assertThat(tier.usedBytes()).isZero();
    }

    @Test
    void get_callerAltersEveryArrayItHolds_keptBytesStay() {
        var given = block(1);
        var id = idOf(given);

        tier.put(id, given).await().unwrap();
        given[0] = 99;
        tier.get(id).await().unwrap().unwrap()[1] = 99;

        assertThat(tier.get(id).await().unwrap().unwrap()).isEqualTo(block(1));
        assertThat(tier.view(id).unwrap().isReadOnly()).isTrue();
    }

    @Test
    void put_manyWritersIntoASmallTier_neverExceedsTheMaximum() throws Exception {
        var contents = IntStream.range(0, 40).mapToObj(MemoryTierEvictionTest::block).toList();
        var highest = new AtomicLong();
        var done = new CountDownLatch(8);

        contents.forEach(content -> disk.put(idOf(content), content).await().unwrap());
        try (var writers = Executors.newFixedThreadPool(8)) {
            for (var writer = 0; writer < 8; writer++ ) {
                var offset = writer * 5;

                writers.execute(() -> {
                    for (var round = 0; round < 500; round++ ) {
                        var content = contents.get((offset + round) % contents.size());

                        tier.put(idOf(content), content).await();
                        highest.accumulateAndGet(tier.usedBytes(), Math::max);
                    }
                    done.countDown();
                });
            }
            assertThat(done.await(60, TimeUnit.SECONDS)).as("every writer finished").isTrue();
        }

        assertThat(highest.get()).isPositive().isLessThanOrEqualTo(ROOM_FOR_TWO);
        assertThat(tier.usedBytes()).as("used bytes are those of the blocks held")
                                    .isEqualTo(contents.stream().filter(this::holds).count() * BLOCK);
    }
}
