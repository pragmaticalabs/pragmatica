// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.stream.benchmark;

import java.nio.file.Path;
import java.util.Random;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.stream.LongStream;

import org.pragmatica.aether.stream.storage.BenchStores;
import org.pragmatica.aether.stream.storage.BlockIndexEntry;
import org.pragmatica.aether.stream.storage.PartitionStorage;
import org.pragmatica.lang.Contract;
import org.pragmatica.lang.Option;
import org.pragmatica.storage.AppendLog;

import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Fork;
import org.openjdk.jmh.annotations.Level;
import org.openjdk.jmh.annotations.Measurement;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Param;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.TearDown;
import org.openjdk.jmh.annotations.Warmup;

import static org.pragmatica.lang.Option.none;
import static org.pragmatica.lang.Option.some;
import static org.pragmatica.aether.stream.benchmark.Require.fail;
import static org.pragmatica.aether.stream.benchmark.Require.require;


/// The read paths of spec §10.2 item 1, second bullet: "Hot tail read latency (`AppendLog.readRange` page cache) vs. AHSE
/// `MemoryTier` cache hit vs. `LocalDiskTier` sealed block read." Single reader thread, random start offset, `pageRecords`
/// records per call, and a call that returns fewer records or another offset fails the run. Latency in nanoseconds.
///
/// - Tail: `legacyRing` (`OffHeapRingBuffer.readSlice`, once per record of the page), `legacyLog` (`AppendLog.readRange`
///   from the byte position remembered for the offset), `ahseTail` (`PartitionStorage.read` of an unsealed offset) over
///   [#RECORDS] records, and `memoryTail` (the memory storage's open chunk).
/// - `ahseMem8` / `ahseMem16`: a sealed block of 8 / 16 MiB held by the `MemoryTier`; the setup checks it is held.
/// - `ahseDisk8` / `ahseDisk16`: the same block with only a `LocalDiskTier`. The block file is in the page cache, so this
///   is the tier's read and decode path, not a cold disk read.
/// - `memorySealed`: a sealed chunk of the memory storage.
@BenchmarkMode(Mode.SampleTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
@Warmup(iterations = 3, time = 2)
@Measurement(iterations = 4, time = 3)
@Fork(value = 1, jvmArgsAppend = {"-Xms1g", "-Xmx1g"})
@State(Scope.Benchmark)
public class ReadBenchmark {
    /// Events in a tail partition; at 4 KiB they fit the default 4 MiB hot window with room to spare [guess].
    static final int RECORDS = 512;
    private static final long MEMORY_TIER_BYTES = 64L << 20;
    private static final long MEMORY_STREAM_BYTES = 64L << 20;
    /// Room a sealed block spends per record beside the payload (a marked over-estimate of the frame).
    private static final int RECORD_OVERHEAD = 64;

    @Param({"legacyRing", "legacyLog", "ahseTail", "memoryTail", "ahseMem8", "ahseDisk8", "ahseMem16", "ahseDisk16", "memorySealed"})
    public String scenario;

    @Param({"256", "4096"})
    public int payloadBytes;

    @Param({"1", "16"})
    public int pageRecords;

    private Path dir;
    private Reader reader;
    private Option<Runnable> closing = none();
    /// Start offsets are drawn from `[first, bound)`.
    private long first;
    private long bound;

    @Setup(Level.Trial)
    @Contract
    public void fill() {
        dir = BenchDir.create("read-");
        reader = switch (scenario) {
            case "legacyRing" -> legacy(true);
            case "legacyLog" -> legacy(false);
            case "ahseTail" -> ahseTail();
            case "ahseMem8" -> sealed(8, MEMORY_TIER_BYTES);
            case "ahseMem16" -> sealed(16, MEMORY_TIER_BYTES);
            case "ahseDisk8" -> sealed(8, 0L);
            case "ahseDisk16" -> sealed(16, 0L);
            case "memoryTail" -> memory(false);
            case "memorySealed" -> memory(true);
            default -> fail("unknown scenario " + scenario);
        };
    }

    @TearDown(Level.Trial)
    @Contract
    public void drop() {
        closing.onPresent(Runnable::run);
        closing = none();
        BenchDir.delete(dir);
    }

    @Benchmark
    public long read() {
        var from = ThreadLocalRandom.current().nextLong(first, bound);

        return reader.read(from);
    }

    private interface Reader {
        long read(long from);
    }

    private Reader legacy(boolean ring) {
        var file = dir.resolve("wal.log");
        var partition = LegacyPartition.legacyPartition(0, file);
        var payload = payload();

        LongStream.range(0, RECORDS).forEach(_ -> partition.append(payload,
                                                                   System.currentTimeMillis())
                                                           .await());
        closing = some(partition::close);
        range(0, RECORDS);
        if (ring) {
            return from -> ringRead(partition, from);
        }

        var positions = positionsOf(file);

        return from -> logRead(file, from, positions);
    }

    private long ringRead(LegacyPartition partition, long from) {
        var bytes = 0L;

        for (var offset = from; offset < from + pageRecords; offset++) {
            bytes += partition.ring().readSlice(offset).unwrap().byteSize();
        }

        return bytes;
    }

    private long logRead(Path file, long from, long[] positions) {
        var records = AppendLog.readRange(file,
                                          from,
                                          pageRecords,
                                          positions[(int) from],
                                          AppendLog.NO_HELD_BOUND)
                               .unwrap()
                               .records();

        return checked(from,
                       records.size(),
                       records.getFirst().offset());
    }

    private Reader ahseTail() {
        var volume = BenchStores.volume(dir, 0L);
        var storage = volume.open(0);
        var partition = StoragePartition.storagePartition(storage);

        fill(partition, RECORDS);
        closing = some(() -> close(partition, volume::shutdown));
        range(0, RECORDS);

        return from -> storageRead(storage, from);
    }

    private Reader sealed(int blockMiB, long memoryBytes) {
        var volume = BenchStores.volume(dir, memoryBytes);
        var storage = volume.open(0);
        var partition = StoragePartition.storagePartition(storage);
        var count = ((long) blockMiB << 20) / (payloadBytes + RECORD_OVERHEAD);
        var last = fill(partition, count);
        var entry = BenchStores.seal(storage, last).await().unwrap();

        closing = some(() -> close(partition, volume::shutdown));
        range(0, count);
        storageRead(storage, 0L);
        announce(entry, volume.memoryBytes(), memoryBytes > 0);

        return from -> storageRead(storage, from);
    }

    private void announce(BlockIndexEntry entry, long held, boolean expectMemory) {
        System.err.println("bench-env scenario=" + scenario
                          + " blockBytes=" + entry.blockBytes()
                          + " memoryTierBytes=" + held);
        require(!expectMemory || held >= entry.blockBytes(),
                "the memory tier does not hold the block: " + held + " bytes");
    }

    private Reader memory(boolean sealedRead) {
        var instance = BenchStores.memoryInstance(2 * MEMORY_STREAM_BYTES);
        var storage = BenchStores.memoryStorage(instance, 0, MEMORY_STREAM_BYTES);
        var partition = StoragePartition.storagePartition(storage);
        var count = (1L << 20) / payloadBytes * 5 / 2;

        fill(partition, count);
        closing = some(() -> close(partition, instance::shutdown));
        var sealedOffset = storage.bounds().sealedOffset();

        if (sealedRead) {
            range(0, sealedOffset);
        } else {
            range(sealedOffset, count);
        }

        return from -> storageRead(storage, from);
    }

    private static void close(BenchPartition partition, Runnable instance) {
        partition.close();
        instance.run();
    }

    /// Offsets whose page lies wholly inside `[low, end)`.
    private void range(long low, long end) {
        first = low;
        bound = end - pageRecords + 1;
    }

    /// Appends `count` records, awaits the last one's durable point and returns its offset.
    private long fill(BenchPartition partition, long count) {
        var payload = payload();
        var commit = partition.append(payload, System.currentTimeMillis());

        for (var i = 1L; i < count; i++) {
            commit = partition.append(payload, System.currentTimeMillis());
        }

        return commit.await();
    }

    private byte[] payload() {
        var payload = new byte[payloadBytes];

        new Random(7).nextBytes(payload);

        return payload;
    }

    private long storageRead(PartitionStorage storage, long from) {
        var records = storage.read(from, pageRecords, Integer.MAX_VALUE).await().unwrap().records();

        return checked(from,
                       records.size(),
                       records.getFirst().offset());
    }

    private long checked(long from, int size, long firstOffset) {
        require(size == pageRecords && firstOffset == from,
                "short or shifted read at " + from + ": " + size + " from " + firstOffset);

        return firstOffset + size;
    }

    /// The byte position at which each offset's frame starts, found by paging the log record by record.
    private static long[] positionsOf(Path file) {
        var found = new long[RECORDS];
        var position = 0L;

        for (var offset = 0; offset < RECORDS; offset++) {
            found[offset] = position;
            position = AppendLog.readRange(file, offset, 1, position, AppendLog.NO_HELD_BOUND).unwrap().endPosition();
        }

        return found;
    }
}
