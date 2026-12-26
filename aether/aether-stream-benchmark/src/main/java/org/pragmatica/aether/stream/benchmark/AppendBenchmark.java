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

import org.pragmatica.aether.slice.stream.RingGeometry;
import org.pragmatica.aether.stream.storage.BenchStores;
import org.pragmatica.lang.Contract;
import org.pragmatica.lang.Option;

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

import static org.pragmatica.lang.Option.none;
import static org.pragmatica.lang.Option.some;
import static org.pragmatica.aether.stream.benchmark.Require.fail;


/// Append (spec §10.2 item 1, first bullet): publishers append to `partitions` partitions and each call returns only at
/// the engine's durable point.
///
/// - `engine`: `legacy` (ring + [AppendLog], as the publish path drives them) against `ahse` (the AHSE partition
///   storage, append then `sync`), both durable by group commit; `legacyRing` (ring alone) against `memory` (the
///   memory storage), neither durable. A durable number is never compared with a memory one.
/// - `copies`: the storage half of the confirmation factor [marked guess]: with 2, the event is written to the owner
///   partition and to a mirror partition and the call waits for both durable points. No network, and both copies share
///   one host and one disk, so it is not a two-node latency.
/// - No sealing runs on either side (the legacy harness leaves the sealer out as well).
/// - 16 publisher threads (a marked guess: concurrent publishers are what group commit batches); thread `i` publishes to
///   partition `i % partitions`.
/// - `append`: one event per call. `appendBatch`: [#BATCH] events per call under one commit.
/// - Throughput is calls per microsecond: multiply by 1e6 for calls/s, by the payload for B/s, and for `appendBatch` by
///   [#BATCH] for messages/s. The latency distribution of one call is in microseconds.
/// - The partitions are rebuilt before every iteration and their files deleted after it.
@BenchmarkMode({Mode.Throughput, Mode.SampleTime})
@OutputTimeUnit(TimeUnit.MICROSECONDS)
@Warmup(iterations = 2, time = 2)
@Measurement(iterations = 4, time = 3)
@Fork(value = 1, jvmArgsAppend = {"-Xms2g", "-Xmx2g"})
@Threads(16)
@State(Scope.Benchmark)
public class AppendBenchmark {
    /// Events per `appendBatch` call [guess: a modest producer batch].
    static final int BATCH = 32;
    /// The default maximum event size the legacy ring is sized for; the memory storage keeps the same window.
    private static final long MAX_EVENT_SIZE = 1_048_576L;
    private static final long MEMORY_TIER_BYTES = 512L << 20;

    @Param({"legacy", "ahse", "legacyRing", "memory"})
    public String engine;

    @Param({"1", "16"})
    public int partitions;

    @Param({"256", "4096"})
    public int payloadBytes;

    @Param({"1", "2"})
    public int copies;

    private final AtomicInteger nextThread = new AtomicInteger();
    private volatile BenchPartition[] open = new BenchPartition[0];
    private volatile Option<Runnable> shutdown = none();
    private volatile Path dir;

    @Setup(Level.Iteration)
    @Contract
    public void openPartitions() {
        dir = BenchDir.create("append-");
        var factory = factory();

        open = IntStream.range(0, partitions * copies).mapToObj(factory::apply).toArray(BenchPartition[]::new);
    }

    @TearDown(Level.Iteration)
    @Contract
    public void closePartitions() {
        Arrays.stream(open).forEach(BenchPartition::close);
        shutdown.onPresent(Runnable::run);
        shutdown = none();
        BenchDir.delete(dir);
    }

    private Factory factory() {
        return switch (engine) {
            case "legacy" -> this::legacy;
            case "ahse" -> ahse();
            case "legacyRing" -> LegacyRingPartition::legacyRingPartition;
            case "memory" -> memory();
            default -> fail("unknown engine " + engine);
        };
    }

    private BenchPartition legacy(int partition) {
        return LegacyPartition.legacyPartition(partition,
                                               dir.resolve("p" + partition).resolve("wal.log"));
    }

    private Factory ahse() {
        var volume = BenchStores.volume(dir, 0L);

        shutdown = some(volume::shutdown);

        return partition -> StoragePartition.storagePartition(volume.open(partition));
    }

    private Factory memory() {
        var instance = BenchStores.memoryInstance(MEMORY_TIER_BYTES);
        var cap = RingGeometry.hotWindowBytes(MAX_EVENT_SIZE);

        shutdown = some(instance::shutdown);

        return partition -> StoragePartition.storagePartition(BenchStores.memoryStorage(instance, partition, cap));
    }

    private interface Factory {
        BenchPartition apply(int partition);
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
        private void init(AppendBenchmark bench) {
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
        var now = System.currentTimeMillis();
        var owner = open[partition].append(publisher.payload, now);

        if (copies == 1) {
            return owner.await();
        }

        var mirror = open[partitions + partition].append(publisher.payload, now);

        return owner.await() + mirror.await();
    }

    @Benchmark
    public long appendBatch(Publisher publisher) {
        var partition = partitionOf(publisher);

        Arrays.fill(publisher.timestamps, System.currentTimeMillis());
        var owner = open[partition].appendBatch(publisher.batch, publisher.timestamps);

        if (copies == 1) {
            return owner.await();
        }

        var mirror = open[partitions + partition].appendBatch(publisher.batch, publisher.timestamps);

        return owner.await() + mirror.await();
    }

    private int partitionOf(Publisher publisher) {
        if (!publisher.bound) {
            publisher.init(this);
        }

        return publisher.slot % partitions;
    }
}
