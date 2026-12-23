package org.pragmatica.storage;

import java.nio.ByteBuffer;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;
import java.util.stream.Stream;

import org.pragmatica.lang.Contract;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;

import static org.pragmatica.lang.Option.none;
import static org.pragmatica.lang.Option.option;
import static org.pragmatica.lang.Option.some;
import static org.pragmatica.lang.Unit.unit;


/// In-memory storage tier using ConcurrentHashMap.
/// Thread-safe, bounded by configurable max bytes. Each block keeps the time it was written or last touched, read from
/// the tier's clock ([#stat], [#touch]).
///
/// A full tier refuses a put with [StorageError.TierFull], unless it was built by [#evictingMemoryTier]: that one makes
/// room by dropping its least recently used blocks, but only blocks another tier holds durably at that moment. Used bytes
/// never exceed the maximum in either mode, because the bytes are reserved before the block is stored.
///
/// An evicting tier keeps its own copy of what is put and hands out copies or read-only views, so no caller can alter the
/// kept bytes. They are verified by whoever puts them, once: damage to the heap after that is not detected.
public final class MemoryTier implements StorageTier {
    private final ConcurrentHashMap<BlockId, Entry> store = new ConcurrentHashMap<>();
    private final AtomicLong usedBytes = new AtomicLong(0);
    private final long maxBytes;
    private final TierLevel level;
    private final LongSupplier clockMillis;
    private final boolean evicting;
    private final List<StorageTier> durableTiers;
    /// Orders uses for eviction. A counter, not the clock: uses within one millisecond must still have an order.
    private final AtomicLong uses = new AtomicLong();

    /// Two entries are equal only if they are the same stored block: `content` and `lastUse` compare by reference.
    private record Entry(byte[] content, long writtenAtMillis, AtomicLong lastUse) {
        static Entry entry(byte[] content, long writtenAtMillis, long use) {
            return new Entry(content, writtenAtMillis, new AtomicLong(use));
        }

        Entry touchedAt(long millis) {
            return new Entry(content, millis, lastUse);
        }

        int length() {
            return content.length;
        }
    }

    /// One stored block as it was when looked at. `lastUse` is read once, so a sort sees a fixed order while reads go on.
    record Held(BlockId id, Entry entry, long lastUse) {
        private static Held held(BlockId id, Entry entry) {
            return new Held(id,
                            entry,
                            entry.lastUse().get());
        }

        private long length() {
            return entry.length();
        }
    }

    private MemoryTier(long maxBytes,
                       TierLevel level,
                       LongSupplier clockMillis,
                       boolean evicting,
                       List<StorageTier> durableTiers) {
        this.maxBytes = maxBytes;
        this.level = level;
        this.clockMillis = clockMillis;
        this.evicting = evicting;
        this.durableTiers = durableTiers;
    }

    public static MemoryTier memoryTier(long maxBytes) {
        return memoryTier(maxBytes, TierLevel.MEMORY);
    }

    /// Create a memory-backed tier that reports a custom tier level (useful for testing).
    public static MemoryTier memoryTier(long maxBytes, TierLevel level) {
        return memoryTier(maxBytes, level, System::currentTimeMillis);
    }

    /// As above, with the clock that stamps writes and touches (useful for testing).
    public static MemoryTier memoryTier(long maxBytes, TierLevel level, LongSupplier clockMillis) {
        return new MemoryTier(maxBytes, level, clockMillis, false, List.of());
    }

    /// Create a memory tier that drops its least recently used blocks to make room for a put. `storeTiers` are the other
    /// tiers of the same store: a block is dropped only after a durable one among them ([StorageTier#isDurable]) answers
    /// that it holds the block. With no durable tier among them nothing is ever dropped and a full tier refuses.
    public static MemoryTier evictingMemoryTier(long maxBytes, List<StorageTier> storeTiers) {
        return new MemoryTier(maxBytes,
                              TierLevel.MEMORY,
                              System::currentTimeMillis,
                              true,
                              storeTiers.stream().filter(StorageTier::isDurable).toList());
    }

    /// Whether this tier drops blocks to make room ([#evictingMemoryTier]).
    public boolean isEvicting() {
        return evicting;
    }

    /// The kept bytes without a copy, read-only.
    Option<ByteBuffer> view(BlockId id) {
        return option(store.get(id)).onPresent(this::markUsed)
                     .map(entry -> ByteBuffer.wrap(entry.content()).asReadOnlyBuffer());
    }

    @Override
    public Promise<Option<byte[]>> get(BlockId id) {
        return Promise.success(evicting
                               ? copyOf(id)
                               : option(store.get(id)).map(Entry::content));
    }

    private Option<byte[]> copyOf(BlockId id) {
        return option(store.get(id)).onPresent(this::markUsed)
                     .map(entry -> entry.content()
                                        .clone());
    }

    @Contract
    private void markUsed(Entry entry) {
        entry.lastUse().set(uses.incrementAndGet());
    }

    @Override
    public Promise<Unit> put(BlockId id, byte[] content) {
        return evicting
               ? putEvicting(id, newEntry(content.clone()))
               : reserve(content.length).map(_ -> insert(id,
                                                         newEntry(content)))
                        .async();
    }

    private Entry newEntry(byte[] content) {
        return Entry.entry(content, clockMillis.getAsLong(), uses.incrementAndGet());
    }

    /// Atomic capacity reservation using CAS loop to prevent TOCTOU race. An overwrite reserves the full length too, as the
    /// old size is not known yet; [#insert] corrects the overcount.
    private Result<Unit> reserve(long length) {
        long current;
        long updated;

        do {
            current = usedBytes.get();
            updated = current + length;
            if (updated > maxBytes) {
                return StorageError.TierFull.tierFull(level(), current, maxBytes).result();
            }
        } while (!usedBytes.compareAndSet(current, updated));

        return Result.success(unit());
    }

    private Unit insert(BlockId id, Entry entry) {
        option(store.put(id, entry)).onPresent(previous -> usedBytes.addAndGet(-previous.length()));

        return unit();
    }

    // --- Eviction ---
    /// A block already held is replaced, not left as it is: the writer now relies on this copy, so an eviction or a
    /// [#takeBack] that was decided for the previous one must miss it.
    private Promise<Unit> putEvicting(BlockId id, Entry entry) {
        return replaceHeld(id, entry)
               ? Promise.success(unit())
               : reserveEvicting(entry.length()).map(_ -> insert(id, entry));
    }

    private boolean replaceHeld(BlockId id, Entry entry) {
        return store.computeIfPresent(id, (_, held) -> replacementFor(held, entry)) == entry;
    }

    /// Only for one of the same length: the bytes reserved for the previous entry are then those of the new one.
    private static Entry replacementFor(Entry held, Entry entry) {
        return held.length() == entry.length()
               ? entry
               : held;
    }

    /// Keeps a copy of a block that was read from another tier; `content` must have been verified against `id`. Answers what
    /// was stored, for [#takeBack], or none when the block was already here. Fails with [StorageError.TierFull] when no
    /// room can be made.
    Promise<Option<Held>> keep(BlockId id, byte[] content) {
        return store.containsKey(id)
               ? Promise.success(none())
               : reserveEvicting(content.length).map(_ -> insertIfAbsent(id, newEntry(content.clone())));
    }

    private Option<Held> insertIfAbsent(BlockId id, Entry entry) {
        if (option(store.putIfAbsent(id, entry)).isPresent()) {
            usedBytes.addAndGet(-entry.length());

            return none();
        }

        return some(Held.held(id, entry));
    }

    /// Drops the block only if it is still the one `held` names, and answers the bytes freed. A block deleted and written
    /// again under the same id is another entry, perhaps not durable yet, and stays.
    long takeBack(Held held) {
        if (!store.remove(held.id(), held.entry())) {
            return 0;
        }

        usedBytes.addAndGet(-held.length());

        return held.length();
    }

    private Promise<Unit> reserveEvicting(long length) {
        return reserve(length).fold(_ -> makeRoom(length).flatMap(_ -> reserve(length).async()),
                                    Promise::success);
    }

    /// Drops nothing unless the blocks that may go free enough together.
    private Promise<Unit> makeRoom(long length) {
        var missing = usedBytes.get() + length - maxBytes;
        var oldestFirst = store.entrySet()
                               .stream()
                               .map(entry -> Held.held(entry.getKey(),
                                                       entry.getValue()))
                               .sorted(Comparator.comparingLong(Held::lastUse))
                               .toList();

        return bytesOf(oldestFirst) < missing
               ? Promise.success(unit())
               : durableRun(oldestFirst, 1, List.of(), missing).map(run -> dropOldest(run, missing));
    }

    /// The oldest durably held blocks that free `missing` bytes, or none if there are not enough. Each block is asked about
    /// once, so blocks that must stay cannot hold the search up; each round asks about twice as many as the one before.
    private Promise<List<Held>> durableRun(List<Held> unasked, int ask, List<Held> found, long missing) {
        if (bytesOf(found) >= missing) {
            return Promise.success(found);
        }

        if (unasked.isEmpty()) {
            return Promise.success(List.of());
        }

        var batch = Math.min(ask, unasked.size());

        return heldDurably(unasked.subList(0, batch)).flatMap(more -> durableRun(unasked.subList(batch, unasked.size()),
                                                                                 batch * 2,
                                                                                 Stream.concat(found.stream(),
                                                                                               more.stream())
                                                                                       .toList(),
                                                                                 missing));
    }

    private Promise<List<Held>> heldDurably(List<Held> blocks) {
        return Promise.allOf(blocks.stream().map(this::ifHeldDurably).toList()).map(answers -> answers.stream()
                                                                                                      .flatMap(answer -> answer.or(none())
                                                                                                                               .stream())
                                                                                                      .toList());
    }

    private Promise<Option<Held>> ifHeldDurably(Held block) {
        return isHeldDurably(block.id()).map(durable -> some(block).filter(_ -> durable));
    }

    /// Whether a durable tier of the store holds the block now.
    Promise<Boolean> isHeldDurably(BlockId id) {
        return isHeldDurably(id, 0);
    }

    /// FER: a tier that fails to answer counts as not holding the block, so the block stays in memory.
    private Promise<Boolean> isHeldDurably(BlockId id, int tierIndex) {
        return tierIndex >= durableTiers.size()
               ? Promise.success(false)
               : durableTiers.get(tierIndex)
                             .exists(id)
                             .recover(_ -> false)
                             .flatMap(held -> heldOrAskNext(held, id, tierIndex));
    }

    private Promise<Boolean> heldOrAskNext(boolean held, BlockId id, int tierIndex) {
        return held
               ? Promise.success(true)
               : isHeldDurably(id, tierIndex + 1);
    }

    private Unit dropOldest(List<Held> run, long missing) {
        var freed = 0L;

        for (var held : run) {
            if (freed >= missing) {
                break;
            }

            freed += takeBack(held);
        }

        return unit();
    }

    private static long bytesOf(List<Held> blocks) {
        return blocks.stream()
                     .mapToLong(Held::length)
                     .sum();
    }

    @Override
    public Promise<Unit> delete(BlockId id) {
        option(store.remove(id)).onPresent(removed -> usedBytes.addAndGet(-removed.length()));

        return Promise.success(unit());
    }

    @Override
    public Promise<Boolean> exists(BlockId id) {
        return Promise.success(store.containsKey(id));
    }

    @Override
    public Promise<Option<BlockStat>> stat(BlockId id) {
        return Promise.success(option(store.get(id)).map(entry -> statOf(id, entry)));
    }

    /// Sorts the shard's blocks on every page: memory tiers are small, and a sweep pages through them rarely.
    @Override
    public Promise<Page<BlockStat>> scan(KeyShard shard, Option<Cursor> after, int limit) {
        return KeyShard.pageLimit(limit)
                       .flatMap(_ -> KeyShard.resumeAfter(after))
                       .map(resume -> KeyShard.pageOf(blocksAfter(shard, resume),
                                                      limit))
                       .async();
    }

    private List<BlockStat> blocksAfter(KeyShard shard, Option<String> resume) {
        return store.entrySet()
                    .stream()
                    .filter(entry -> shard.contains(entry.getKey()))
                    .map(entry -> statOf(entry.getKey(),
                                         entry.getValue()))
                    .filter(stat -> resume.fold(() -> true,
                                                hex -> stat.id()
                                                           .hexString()
                                                           .compareTo(hex) > 0))
                    .sorted(Comparator.comparing(stat -> stat.id()
                                                             .hexString()))
                    .toList();
    }

    @Override
    public Promise<Boolean> touch(BlockId id) {
        var now = clockMillis.getAsLong();

        return Promise.success(option(store.computeIfPresent(id, (_, entry) -> entry.touchedAt(now))).isPresent());
    }

    private static BlockStat statOf(BlockId id, Entry entry) {
        return BlockStat.blockStat(id, entry.length(), entry.writtenAtMillis());
    }

    @Override
    public TierLevel level() {
        return level;
    }

    @Override
    public long usedBytes() {
        return usedBytes.get();
    }

    @Override
    public long maxBytes() {
        return maxBytes;
    }
}
