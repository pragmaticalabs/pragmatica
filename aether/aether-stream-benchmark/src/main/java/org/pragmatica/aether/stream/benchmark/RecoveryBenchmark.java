// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.stream.benchmark;

import java.lang.foreign.MemorySegment;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Random;
import java.util.concurrent.TimeUnit;
import java.util.stream.LongStream;

import org.pragmatica.aether.stream.OffHeapRingBuffer;
import org.pragmatica.aether.stream.storage.BenchStores;
import org.pragmatica.aether.stream.storage.PartitionStorage;
import org.pragmatica.lang.Contract;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.utils.Causes;
import org.pragmatica.storage.AppendLog;
import org.pragmatica.storage.AppendLog.WalRecord;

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


/// Restart recovery (spec §10.2 item 1, third bullet: "Restart recovery time on a 1 GiB partition (target: < 50 ms via
/// `AppendLog` sparse index vs. legacy whole-WAL replay)"): the time from a closed `logMiB` MiB partition on disk until it
/// is ready to serve its tail. Every scenario holds the same records (count, size, content) and every shot ends the same
/// way: the last record is read back and its offset and bytes are checked, so a partition that recovered nothing fails.
///
/// - `legacy`: `AppendLog.open` (torn-tail check, epoch history, acked marker), `replay` of every record into a list, the
///   offset sort and contiguity check, every record placed in a fresh ring (`appendOrdered` + `markDurable`) and made visible, then the
///   last record read from the ring. This is what the manager does with a WAL and nothing sealed (`base = -1`).
/// - `ahseLog`: the AHSE storage with nothing sealed, the whole partition in its `AppendLog`.
/// - `ahseSeal8` / `ahseSeal16`: sealed every 8 / 16 MiB as the engine does in operation, with one full unsealed block left
///   in the log (the longest tail a restart meets at that `sealBlockBytes`).
///
/// An AHSE shot is: open the `LocalDiskTier` and the storage instance over the same directory, open the partition (anchor
/// and log recovery), read the last record. The tier's open is inside the timing; a node pays it once for all partitions,
/// so this over-states one partition's recovery. Release is outside the timing on both sides.
///
/// The partition is built once per fork with one group commit per block, and is hot in the page cache: this measures
/// recovery CPU and scan cost, not a cold read from disk (a cold read needs root to drop the cache). Payload 4 KiB only
/// [guess]: legacy replay holds the whole file's records in memory, so 256 B records would make the 1 GiB log ~4 M objects
/// and measure the garbage collector.
@BenchmarkMode(Mode.SingleShotTime)
@OutputTimeUnit(TimeUnit.MILLISECONDS)
@Warmup(iterations = 1)
@Measurement(iterations = 5)
@Fork(value = 1, jvmArgsAppend = {"-Xms4g", "-Xmx4g"})
@State(Scope.Benchmark)
public class RecoveryBenchmark {
    private static final int PAYLOAD_BYTES = 4096;
    /// A WAL frame header: length 4, offset 8, timestamp 8, crc 4.
    private static final int FRAME_HEADER_BYTES = 24;
    /// Room a sealed block spends per record beside the payload (a marked over-estimate of the frame).
    private static final int RECORD_OVERHEAD = 64;

    @Param({"legacy", "ahseLog", "ahseSeal8", "ahseSeal16"})
    public String scenario;

    @Param({"1024"})
    public int logMiB;

    private final byte[] payload = new byte[PAYLOAD_BYTES];
    private Path dir;
    private long records;
    private Option<Runnable> closing = none();

    @Setup(Level.Trial)
    @Contract
    public void build() {
        dir = BenchDir.create("recovery-");
        records = (long) logMiB * 1024 * 1024 / (PAYLOAD_BYTES + FRAME_HEADER_BYTES);
        new Random(11).nextBytes(payload);
        switch (scenario) {
            case "legacy" -> writeLegacyLog();
            case "ahseLog" -> writeAhse(records);
            case "ahseSeal8" -> writeAhse(blockRecords(8));
            case "ahseSeal16" -> writeAhse(blockRecords(16));
            default -> fail("unknown scenario " + scenario);
        }

        System.err.println("bench-env recovery scenario=" + scenario + " records=" + records);
    }

    @TearDown(Level.Trial)
    @Contract
    public void drop() {
        BenchDir.delete(dir);
    }

    @TearDown(Level.Invocation)
    @Contract
    public void release() {
        closing.onPresent(Runnable::run);
        closing = none();
    }

    @Benchmark
    public long recover() {
        return scenario.equals("legacy")
               ? recoverLegacy()
               : recoverAhse();
    }

    private long recoverLegacy() {
        var wal = AppendLog.open(walFile()).unwrap();
        var ring = LegacyPartition.newRing(0);
        var replayed = new ArrayList<WalRecord>();

        wal.replay(-1L, replayed::add).unwrap();
        placeAll(ring,
                 replayed.stream().sorted(Comparator.comparingLong(WalRecord::offset)).toList()).unwrap();
        ring.advanceVisible(records - 1);
        closing = some(() -> close(wal, ring));

        return checked(ring.headOffset() == records - 1 && ring.readSlice(records - 1)
                                                               .unwrap()
                                                               .mismatch(MemorySegment.ofArray(payload)) == -1);
    }

    private long recoverAhse() {
        var volume = BenchStores.volume(dir, 0L);
        var storage = volume.open(0);
        var tail = storage.read(records - 1, 1, Integer.MAX_VALUE).await().unwrap().records();

        closing = some(() -> close(storage, volume));

        return checked(tail.size() == 1
                       && tail.getFirst()
                              .offset() == records - 1
                       && Arrays.equals(tail.getFirst().payload(),
                                        payload));
    }

    private long checked(boolean tailServed) {
        require(tailServed, "the recovered partition does not serve its last record: " + scenario);

        return records;
    }

    private static void close(AppendLog wal, OffHeapRingBuffer ring) {
        wal.close();
        ring.close();
    }

    private static void close(PartitionStorage storage, BenchStores.Volume volume) {
        storage.close();
        volume.shutdown();
    }

    private Path walFile() {
        return dir.resolve("wal.log");
    }

    private static Result<Unit> placeAll(OffHeapRingBuffer ring, List<WalRecord> sorted) {
        var placed = Result.unitResult();

        for (var i = 0; i < sorted.size(); i++) {
            var index = i;

            placed = placed.flatMap(_ -> placeOne(ring, sorted.get(index), index));
        }

        return placed;
    }

    private static Result<Unit> placeOne(OffHeapRingBuffer ring, WalRecord record, long expected) {
        return contiguous(record, expected).flatMap(_ -> ring.appendOrdered(record.payload(),
                                                                            record.timestampMillis(),
                                                                            Result::success))
                         .onSuccess(ring::markDurable)
                         .mapToUnit();
    }

    private static Result<WalRecord> contiguous(WalRecord record, long expected) {
        return record.offset() == expected
               ? Result.success(record)
               : Causes.cause("log is not contiguous: expected offset " + expected + ", found " + record.offset()).result();
    }

    private void writeLegacyLog() {
        var log = AppendLog.open(walFile()).unwrap();
        var lastSeq = 0L;

        for (var offset = 0L; offset < records; offset++) {
            lastSeq = log.write(offset, payload, offset).unwrap();
        }

        log.commit(lastSeq).await().unwrap();
        log.close();
    }

    private long blockRecords(int blockMiB) {
        return ((long) blockMiB << 20) / (PAYLOAD_BYTES + RECORD_OVERHEAD);
    }

    /// Writes the records in blocks of `block`, the remainder first so that the last block is full, sealing every block
    /// but the last.
    private void writeAhse(long block) {
        var volume = BenchStores.volume(dir, 0L);
        var storage = volume.open(0);
        var partition = StoragePartition.storagePartition(storage);
        var firstEnd = records % block == 0
                       ? block
                       : records % block;

        LongStream.iterate(firstEnd,
                           end -> end <= records,
                           end -> end + block).forEach(end -> writeBlock(storage,
                                                                         partition,
                                                                         Math.max(0, end - block),
                                                                         end));
        partition.close();
        volume.shutdown();
    }

    private void writeBlock(PartitionStorage storage, BenchPartition partition, long from, long end) {
        var commit = partition.append(payload, from);

        for (var offset = from + 1; offset < end; offset++) {
            commit = partition.append(payload, offset);
        }

        var last = commit.await();

        if (end < records) {
            BenchStores.seal(storage, last).await().unwrap();
        }
    }
}
