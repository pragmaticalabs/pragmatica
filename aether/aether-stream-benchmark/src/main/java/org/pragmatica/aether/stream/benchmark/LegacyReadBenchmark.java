// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.stream.benchmark;

import java.nio.file.Path;
import java.util.Random;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;

import org.pragmatica.lang.Contract;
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


/// Legacy hot tail read (spec §10.2 item 1, second bullet): the latency of reading just-written events that are still in the page cache
/// (the log) and still in the ring.
///
/// A partition of [#RECORDS] events is written durably and left as it is: the whole log is hot in the page cache and the
/// whole range sits inside the ring's default hot window. Single reader thread; the latency distribution (p50/p99/p99.9, in
/// nanoseconds) is the result, the throughput mode is the same number inverted.
///
/// - `ringReadSlice`: `OffHeapRingBuffer.readSlice` of one random offset.
/// - `logReadRange`: `AppendLog.readRange` of `pageRecords` records from a random offset, starting at the byte position the
///   setup recorded for that offset (the tail reader's remembered position: `RangePage#endPosition` of the page before it).
@BenchmarkMode({Mode.SampleTime, Mode.Throughput})
@OutputTimeUnit(TimeUnit.NANOSECONDS)
@Warmup(iterations = 3, time = 2)
@Measurement(iterations = 5, time = 3)
@Fork(value = 2, jvmArgsAppend = {"-Xms1g", "-Xmx1g"})
@State(Scope.Benchmark)
public class LegacyReadBenchmark {
    /// Events in the partition; at 4 KiB they fit the default 4 MiB hot window with room to spare [guess].
    static final int RECORDS = 512;

    @Param({"256", "4096"})
    public int payloadBytes;

    @Param({"1", "16"})
    public int pageRecords;

    private LegacyPartition partition;
    private Path dir;
    private Path file;
    private long[] positions;

    @Setup(Level.Trial)
    @Contract
    public void fill() {
        dir = BenchDir.create("legacy-read-");
        file = dir.resolve("wal.log");
        partition = LegacyPartition.legacyPartition(0, file);
        var payload = new byte[payloadBytes];

        new Random(7).nextBytes(payload);
        for (var i = 0; i < RECORDS; i++) {
            partition.append(payload, System.currentTimeMillis());
        }

        positions = positionsOf(file);
    }

    @TearDown(Level.Trial)
    @Contract
    public void drop() {
        partition.close();
        BenchDir.delete(dir);
    }

    @Benchmark
    public long ringReadSlice() {
        return partition.ring()
                        .readSlice(ThreadLocalRandom.current().nextInt(RECORDS))
                        .unwrap()
                        .byteSize();
    }

    @Benchmark
    public int logReadRange() {
        var from = ThreadLocalRandom.current().nextInt(RECORDS - pageRecords + 1);

        return AppendLog.readRange(file, from, pageRecords, positions[from])
                        .unwrap()
                        .records()
                        .size();
    }

    /// The byte position at which each offset's frame starts, found by paging the log record by record.
    private static long[] positionsOf(Path file) {
        var found = new long[RECORDS];
        var position = 0L;

        for (var offset = 0; offset < RECORDS; offset++) {
            found[offset] = position;
            position = AppendLog.readRange(file, offset, 1, position).unwrap().endPosition();
        }

        return found;
    }
}
