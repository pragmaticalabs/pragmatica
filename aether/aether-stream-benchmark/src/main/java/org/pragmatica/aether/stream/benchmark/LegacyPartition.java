// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.stream.benchmark;

import java.nio.file.Path;
import java.util.List;
import java.util.stream.IntStream;

import org.pragmatica.aether.slice.generation.Epoch;
import org.pragmatica.aether.slice.stream.RingGeometry;
import org.pragmatica.aether.stream.EvictionListener;
import org.pragmatica.aether.stream.EvictionPolicy;
import org.pragmatica.aether.stream.OffHeapRingBuffer;
import org.pragmatica.aether.stream.provenance.ProvenanceEntry;
import org.pragmatica.lang.Contract;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;
import org.pragmatica.storage.AppendLog;
import org.pragmatica.storage.AppendLog.EpochKey;

import static org.pragmatica.lang.Option.none;


/// One legacy partition as `StreamPartitionManager` composes it: an [OffHeapRingBuffer] sized as a user stream's default hot
/// window plus the partition's [AppendLog], driven the way the publish path drives them (not through the manager).
///
/// Append path, mirrored from the manager: `buffer.appendOrdered` runs the WAL frame write (attributed to an owner epoch, no
/// fsync) inside the ordered section; the group commit is started inside, awaited OUTSIDE the section, and only then are the
/// durable and visible positions advanced (`ownerDurable`, confirmation factor 1). The batch path mirrors
/// `appendBatchOrdered` + `writeWalFrames` + `commitLast`: one group commit covers the whole run.
///
/// Left out on purpose, so the number is the storage path and nothing else: the epoch-fence admission guard of the section,
/// replication (RF/CF are Wave 2), the segment sealer behind eviction ([EvictionListener#NOOP]) and the seam byte budget.
/// A failed step throws: a benchmark that silently measured a refused append would publish a wrong number.
final class LegacyPartition implements BenchPartition {
    /// The stream's default maximum event size (`StreamConfig`), which sizes the ring's first data region.
    private static final long MAX_EVENT_SIZE = 1_048_576L;
    private static final EpochKey EPOCH = epoch();

    private final OffHeapRingBuffer ring;
    private final AppendLog wal;

    private LegacyPartition(OffHeapRingBuffer ring, AppendLog wal) {
        this.ring = ring;
        this.wal = wal;
    }

    /// A fresh partition: an empty ring of the default user-stream hot window and a log created at `walFile`.
    static LegacyPartition legacyPartition(int partition, Path walFile) {
        return new LegacyPartition(newRing(partition),
                                   AppendLog.open(walFile).unwrap());
    }

    /// A fresh ring of the default user-stream hot window (`RingGeometry`: 16384 entries, 4 MiB), as the manager builds it.
    static OffHeapRingBuffer newRing(int partition) {
        return OffHeapRingBuffer.offHeapRingBuffer("bench",
                                                   partition,
                                                   RingGeometry.HOT_WINDOW_ENTRIES,
                                                   RingGeometry.hotWindowBytes(MAX_EVENT_SIZE),
                                                   MAX_EVENT_SIZE,
                                                   EvictionListener.NOOP,
                                                   EvictionPolicy.DROP_OLDEST,
                                                   _ -> true,
                                                   _ -> {},
                                                   () -> 0L)
                                .unwrap();
    }

    OffHeapRingBuffer ring() {
        return ring;
    }

    AppendLog wal() {
        return wal;
    }

    /// Write one event; [Commit#await] returns its offset once its WAL frame is fsync-durable and visible.
    @Override
    public Commit append(byte[] payload, long timestamp) {
        var logged = ring.appendOrdered(payload, timestamp, offset -> writeFrame(offset, payload, timestamp)).unwrap();

        return () -> durable(logged);
    }

    /// Write `payloads` as one contiguous run under ONE group commit; [Commit#await] returns the last offset once durable
    /// and visible.
    @Override
    public Commit appendBatch(List<byte[]> payloads, long[] timestamps) {
        var logged = ring.appendBatchOrdered(payloads,
                                             timestamps,
                                             lastOffset -> writeRun(lastOffset, payloads, timestamps[0]))
                         .unwrap();

        return () -> durable(logged);
    }

    private long durable(Logged logged) {
        logged.commit().await().unwrap();
        ring.markDurable(logged.offset());
        ring.advanceVisible(logged.offset());

        return logged.offset();
    }

    private Result<Logged> writeFrame(long offset, byte[] payload, long timestamp) {
        return wal.write(offset, payload, timestamp, EPOCH, ProvenanceEntry.ORDER)
                  .map(writeSeq -> new Logged(offset,
                                              wal.commit(writeSeq)));
    }

    private Result<Logged> writeRun(long lastOffset, List<byte[]> payloads, long timestamp) {
        var firstOffset = lastOffset - payloads.size() + 1;
        var writes = IntStream.range(0,
                                     payloads.size())
                              .mapToObj(i -> wal.write(firstOffset + i,
                                                       payloads.get(i),
                                                       timestamp,
                                                       EPOCH,
                                                       ProvenanceEntry.ORDER))
                              .toList();

        return Result.allOf(writes).map(writeSeqs -> new Logged(lastOffset, commitLast(writeSeqs)));
    }

    /// One group commit covering the whole run: its last write covers every earlier one; an empty run waits for nothing.
    private Promise<Unit> commitLast(List<Long> writeSeqs) {
        return writeSeqs.isEmpty()
               ? Promise.unitPromise()
               : wal.commit(writeSeqs.getLast());
    }

    @Override
    @Contract
    public void close() {
        wal.close();
        ring.close();
    }

    private static EpochKey epoch() {
        return ProvenanceEntry.provenanceEntry(Epoch.epoch(1L, 1L, 1L),
                                               none(),
                                               0L)
                              .key()
                              .unwrap();
    }

    /// The offset a publish took and the group commit that makes it durable.
    private record Logged(long offset, Promise<Unit> commit) {}
}
