// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.stream.benchmark;

import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;

import org.pragmatica.lang.Contract;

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
import org.openjdk.jmh.annotations.Threads;
import org.openjdk.jmh.annotations.Warmup;


/// Legacy durable append (spec §10.2 item 1, first bullet): publishers append to `partitions` partitions and each call returns only once
/// its WAL frame is fsync-durable (group commit), as the publish path does.
///
/// - 16 publisher threads (a marked guess: concurrent publishers are what group commit batches); thread `i` publishes to
///   partition `i % partitions`, so `partitions=1` is 16 publishers contending on one ordered section and one log, and
///   `partitions=16` is one publisher per partition.
/// - `append`: one event per call. `appendBatch`: [#BATCH] events per call under one group commit, the batch publish path.
/// - Two modes per method: throughput (the unit is calls per microsecond: multiply by 1e6 for calls/s, by the payload for
///   B/s, and for `appendBatch` by [#BATCH] for messages/s) and the latency distribution of one call, p50/p99/p99.9 in
///   microseconds (the `appendBatch` latency is per batch, the latency a batch publisher sees).
/// - The log and ring are rebuilt before every iteration and the log deleted after it, so a fork never appends to a log
///   grown by an earlier iteration and the data disk is bounded by one iteration's bytes.
@BenchmarkMode({Mode.Throughput, Mode.SampleTime})
@OutputTimeUnit(TimeUnit.MICROSECONDS)
@Warmup(iterations = 2, time = 5)
@Measurement(iterations = 5, time = 5)
@Fork(value = 2, jvmArgsAppend = {"-Xms2g", "-Xmx2g"})
@Threads(16)
@State(Scope.Benchmark)
public class LegacyAppendBenchmark {
    /// Events per `appendBatch` call [guess: a modest producer batch].
    static final int BATCH = 32;

    @Param({"1", "16"})
    public int partitions;

    @Param({"256", "4096"})
    public int payloadBytes;

    private final AtomicInteger nextThread = new AtomicInteger();
    private volatile LegacyPartition[] open = new LegacyPartition[0];
    private volatile Path dir;

    @Setup(Level.Iteration)
    @Contract
    public void openPartitions() {
        dir = BenchDir.create("legacy-append-");
        open = IntStream.range(0, partitions)
                        .mapToObj(partition -> LegacyPartition.legacyPartition(partition,
                                                                               dir.resolve("p" + partition)
                                                                                  .resolve("wal.log")))
                        .toArray(LegacyPartition[]::new);
    }

    @TearDown(Level.Iteration)
    @Contract
    public void closePartitions() {
        Arrays.stream(open).forEach(LegacyPartition::close);
        BenchDir.delete(dir);
    }

    /// One publisher thread's inputs: its partition slot and payloads, built once per thread.
    @State(Scope.Thread)
    public static class Publisher {
        private int slot;
        private byte[] payload;
        private List<byte[]> batch;
        private long[] timestamps;
        private boolean bound;

        /// First call of this thread: JMH fixture methods take no other state, so the thread binds itself to the benchmark here.
        private void init(LegacyAppendBenchmark bench) {
            slot = bench.nextThread.getAndIncrement();
            payload = new byte[bench.payloadBytes];
            new Random(slot).nextBytes(payload);
            batch = IntStream.range(0, BATCH).mapToObj(_ -> payload).toList();
            timestamps = new long[BATCH];
            bound = true;
        }
    }

    @Benchmark
    public long append(Publisher publisher) {
        var partition = partitionOf(publisher);

        return partition.append(publisher.payload, System.currentTimeMillis());
    }

    @Benchmark
    public long appendBatch(Publisher publisher) {
        var partition = partitionOf(publisher);

        Arrays.fill(publisher.timestamps, System.currentTimeMillis());

        return partition.appendBatch(publisher.batch, publisher.timestamps);
    }

    private LegacyPartition partitionOf(Publisher publisher) {
        if (!publisher.bound) {
            publisher.init(this);
        }

        return open[publisher.slot % partitions];
    }
}
