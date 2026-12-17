// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.stream.benchmark;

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
import org.pragmatica.lang.Contract;
import org.pragmatica.aether.stream.OffHeapRingBuffer;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.utils.Causes;
import org.pragmatica.storage.AppendLog;
import org.pragmatica.storage.AppendLog.WalRecord;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Random;
import java.util.concurrent.TimeUnit;

/// Legacy restart recovery (spec §10.2 item 1, third bullet): the time to bring one partition back from a `logMiB` MiB log.
///
/// What one shot does is what the manager does when it materializes a partition with a WAL and nothing sealed (`base = -1`):
/// `AppendLog.open` (the recovery scan: torn-tail check, epoch history, acked marker), `replay` of every record into a list,
/// the offset sort and contiguity check, then every record placed in a fresh ring (`appendOrdered` + `markDurable`).
/// Ring and log are released after the shot, outside the timing.
///
/// The log is built once per fork (`@Setup(Level.Trial)`) from fixed-size records, with no per-record fsync (one group commit
/// at the end), so it is hot in the page cache: this measures recovery CPU and scan cost, not a cold read from disk (a cold
/// read needs root to drop the cache). Payload 4 KiB only [guess]: replay holds the whole file's records in memory, so 256 B
/// records would make the 1 GiB log ~4 M objects and measure the garbage collector.
@BenchmarkMode(Mode.SingleShotTime)
@OutputTimeUnit(TimeUnit.MILLISECONDS)
@Warmup(iterations = 1)
@Measurement(iterations = 5)
@Fork(value = 2, jvmArgsAppend = {"-Xms4g", "-Xmx4g"})
@State(Scope.Benchmark)
public class LegacyRecoveryBenchmark {
    private static final int PAYLOAD_BYTES = 4096;
    /// A WAL frame header: length 4, offset 8, timestamp 8, crc 4.
    private static final int FRAME_HEADER_BYTES = 24;

    @Param({"1024"})
    public int logMiB;

    private Path dir;
    private Path file;
    private long records;
    private AppendLog wal;
    private OffHeapRingBuffer ring;

    @Setup(Level.Trial)
    @Contract
    public void buildLog() {
        dir = BenchDir.create("legacy-recovery-");
        file = dir.resolve("wal.log");
        records = (long) logMiB * 1024 * 1024 / (PAYLOAD_BYTES + FRAME_HEADER_BYTES);

        var payload = new byte[PAYLOAD_BYTES];

        new Random(11).nextBytes(payload);
        writeRecords(payload);
        System.err.println("bench-env recovery log records=" + records + " bytes=" + file.toFile().length());
    }

    @TearDown(Level.Trial)
    @Contract
    public void dropLog() {
        BenchDir.delete(dir);
    }

    @TearDown(Level.Invocation)
    @Contract
    public void release() {
        wal.close();
        ring.close();
    }

    @Benchmark
    public long recover() {
        wal = AppendLog.open(file).unwrap();
        ring = LegacyPartition.newRing(0);

        var replayed = new ArrayList<WalRecord>();

        wal.replay(-1L, replayed::add).unwrap();
        placeAll(replayed.stream().sorted(Comparator.comparingLong(WalRecord::offset)).toList()).unwrap();

        return ring.headOffset();
    }

    private Result<Unit> placeAll(List<WalRecord> sorted) {
        var placed = Result.unitResult();

        for (var i = 0; i < sorted.size(); i++) {
            var index = i;

            placed = placed.flatMap(_ -> placeOne(sorted.get(index), index));
        }

        return placed;
    }

    private Result<Unit> placeOne(WalRecord record, long expected) {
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

    private void writeRecords(byte[] payload) {
        var log = AppendLog.open(file).unwrap();
        var lastSeq = 0L;

        for (var offset = 0L; offset < records; offset++) {
            lastSeq = log.write(offset, payload, offset).unwrap();
        }
        log.commit(lastSeq).await().unwrap();
        log.close();
    }
}
