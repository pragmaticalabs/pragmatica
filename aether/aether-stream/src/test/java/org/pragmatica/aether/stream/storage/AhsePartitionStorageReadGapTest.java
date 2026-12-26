// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.stream.storage;

import java.io.ByteArrayOutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.function.UnaryOperator;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.pragmatica.aether.stream.storage.PartitionStorageError.CursorExpired;
import org.pragmatica.aether.stream.storage.PartitionStorageError.SealedBlockMissing;
import org.pragmatica.aether.stream.storage.PartitionStorageError.TailGap;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.utils.Causes;
import org.pragmatica.storage.AppendLog;

import static org.assertj.core.api.Assertions.assertThat;
import static org.pragmatica.aether.stream.storage.BlockFixtures.epoch;
import static org.pragmatica.aether.stream.storage.BlockFixtures.failureOf;
import static org.pragmatica.aether.stream.storage.StreamsFixture.appendDurable;

/// A read answers one run of offsets from `fromOffset`, or says why not (#4386). Every overlap is forced: a seal, compaction or
/// reclaim runs to its end inside a window of the read, on the read's own thread. Nothing sleeps.
@Timeout(60)
class AhsePartitionStorageReadGapTest {
    private static final int ALL = 1000;
    private static final int BYTES = 1 << 20;
    private static final int TIER_BYTES = 32 << 20;
    /// With this many 1 MiB records the log's file is past its compaction threshold (8 MiB).
    private static final int COMPACTING = 9;
    private static final int FRAME_BYTES = 24 + 4;

    @TempDir
    Path root;

    private StreamsFixture fixture;
    private AhsePartitionStorage storage;

    @BeforeEach
    void open() {
        fixture = StreamsFixture.over(root, TIER_BYTES);
        storage = fixture.open();
    }

    @AfterEach
    void close() {
        storage.close();
    }

    // ---- the log tail
    @Test
    void tailRead_overtakenBySealAndCompaction_startsAtFromOffset() {
        appendDurable(storage, 5);
        appendLarge(COMPACTING);
        inTheTailWindow(() -> sealThrough(4));

        var slice = read(2);

        assertThat(firstOffsetInTheLog()).as("control: the log compacted the sealed records away").isEqualTo(5L);
        assertThat(offsets(slice)).containsExactly(2L, 3L, 4L);
        assertThat(slice.nextOffset()).isEqualTo(5L);
    }

    @Test
    void tailRead_overtakenUntilTheLogIsEmpty_isNotAnEmptyAnswer() {
        appendLarge(COMPACTING);
        inTheTailWindow(() -> sealThrough(COMPACTING - 1));

        var slice = read(2);

        assertThat(logRecords()).as("control: compaction emptied the log").isEmpty();
        assertThat(offsets(slice)).startsWith(2L);
    }

    @Test
    void tailRead_overtakenBySealCompactionAndReclaim_isCursorExpired() {
        appendDurable(storage, 5);
        appendLarge(COMPACTING);
        inTheTailWindow(() -> sealThrough(4).flatMap(_ -> sealThrough(5))
                                            .flatMap(_ -> storage.reclaimBefore(5).await())
                                            .mapToUnit());

        assertThat(failureOf(storage.read(2, ALL, BYTES).await())).isEqualTo(CursorExpired.cursorExpired(2, 5));
    }

    @Test
    void tailRead_atTheLogsEnd_isEmpty() {
        appendDurable(storage, 5);

        assertEmptyAt(5, read(5));
    }

    @Test
    void tailRead_atTheLogsEnd_isEmpty_whenASealAndCompactionOvertakeIt() {
        appendLarge(COMPACTING);
        inTheTailWindow(() -> sealThrough(COMPACTING - 1));

        assertEmptyAt(COMPACTING, read(COMPACTING));
    }

    @Test
    void tailRead_atAGapBelowTheEnd_isDamage() {
        appendDurable(storage, 8);
        loseFrames(5, 6);

        assertThat(failureOf(storage.read(5, ALL, BYTES).await())).isEqualTo(TailGap.tailGap(5, 7));
    }

    @Test
    void tailRead_acrossAGap_endsBeforeIt() {
        appendDurable(storage, 8);
        loseFrames(5, 6);

        var slice = read(3);

        assertThat(offsets(slice)).containsExactly(3L, 4L);
        assertThat(slice.nextOffset()).isEqualTo(5L);
    }

    // ---- the sealed blocks
    @Test
    void sealedRead_whoseBlockIsReclaimedBeforeTheGet_isCursorExpired() {
        sealTwoBlocks();
        fixture.getOverride = once(_ -> missingAfter(storage.reclaimBefore(5).await().mapToUnit()));

        assertThat(failureOf(storage.read(2, ALL, BYTES).await())).isEqualTo(CursorExpired.cursorExpired(2, 5));
    }

    @Test
    void sealedRead_thatHasItsBlock_finishes_whenAReclaimOverlapsIt() {
        sealTwoBlocks();
        fixture.getOverride = once(this::reclaimedAfter);

        assertThat(offsets(read(2))).containsExactly(2L, 3L, 4L);
        assertThat(storage.bounds().lowOffset()).as("control: the reclaim overlapped the read").isEqualTo(5L);
    }

    @Test
    void sealedRead_whoseBlockIsMissing_startsAgain_whenTheExtentMovedOn() {
        sealTwoBlocks();
        appendDurable(storage, 1);
        fixture.getOverride = once(_ -> missingAfter(sealThrough(10)));

        assertThat(offsets(read(2))).containsExactly(2L, 3L, 4L);
        assertThat(fixture.gets).hasValue(2);
    }

    @Test
    void sealedRead_whoseBlockIsMissing_isDamage_whenTheExtentIsTheSame() {
        sealTwoBlocks();
        fixture.getOverride = _ -> () -> Promise.success(Option.none());

        assertThat(failureOf(storage.read(2, ALL, BYTES).await())).isEqualTo(SealedBlockMissing.sealedBlockMissing(2));
        assertThat(fixture.gets).as("no second look at an extent that did not move").hasValue(1);
    }

    @Test
    void sealedRead_whoseBlockIsMissing_isDamage_whenOnlyAnAnchorVersionWasBurned() {
        sealTwoBlocks();
        appendDurable(storage, 1);
        var before = storage.anchorVersion();

        fixture.getOverride = _ -> () -> missingAfter(failedSeal(10));

        assertThat(failureOf(storage.read(2, ALL, BYTES).await())).isEqualTo(SealedBlockMissing.sealedBlockMissing(2));
        assertThat(storage.anchorVersion()).as("control: a version was burned").isGreaterThan(before);
        assertThat(fixture.gets).as("a burned version is not a move").hasValue(1);
    }

    @Test
    void sealedRead_belowAnUnreadableBlock_endsBeforeIt() {
        sealTwoBlocks();
        var calls = new AtomicInteger();

        fixture.getOverride = real -> calls.getAndIncrement() == 0 ? real : () -> Promise.success(Option.none());

        var slice = read(0);

        assertThat(offsets(slice)).containsExactly(0L, 1L, 2L, 3L, 4L);
        assertThat(slice.nextOffset()).isEqualTo(5L);
        assertThat(failureOf(storage.read(5, ALL, BYTES).await())).isEqualTo(SealedBlockMissing.sealedBlockMissing(5));
    }

    // ---- windows
    /// Runs `step` once, in the first window between a read's look at the extent and its scan of the log.
    private void inTheTailWindow(Supplier<Result<Unit>> step) {
        var entered = new AtomicBoolean();

        storage.tailWindowProbe(() -> entered.compareAndSet(false, true) ? step.get() : Result.unitResult());
    }

    /// The first block `get` is answered by `answer`, every later one by the instance.
    private static UnaryOperator<Supplier<Promise<Option<byte[]>>>> once(Function<Supplier<Promise<Option<byte[]>>>, Promise<Option<byte[]>>> answer) {
        var entered = new AtomicBoolean();

        return real -> entered.compareAndSet(false, true) ? () -> answer.apply(real) : real;
    }

    private Promise<Option<byte[]>> reclaimedAfter(Supplier<Promise<Option<byte[]>>> real) {
        var found = real.get().await().unwrap();

        storage.reclaimBefore(5).await().unwrap();
        return Promise.success(found);
    }

    /// The block is gone once `step` is over. A reclaim drops the block's ref and the bytes go later, so the test answers for the
    /// storage that has already deleted them.
    private static Promise<Option<byte[]>> missingAfter(Result<Unit> step) {
        step.unwrap();
        return Promise.success(Option.none());
    }

    // ---- steps
    private Result<Unit> sealThrough(long toOffset) {
        return storage.seal(toOffset, toOffset).await().mapToUnit();
    }

    private Result<Unit> failedSeal(long toOffset) {
        fixture.anchorOverride = () -> Causes.cause("anchor tier down").promise();
        assertThat(storage.seal(toOffset, toOffset).await().isFailure()).isTrue();
        return Result.unitResult();
    }

    /// Two blocks, `[0, 4]` and `[5, 9]`.
    private void sealTwoBlocks() {
        appendDurable(storage, 5);
        sealThrough(4).unwrap();
        appendDurable(storage, 5);
        sealThrough(9).unwrap();
    }

    private void appendLarge(int count) {
        var writeSeq = 0L;

        for (var index = 0; index < count; index++) {
            writeSeq = storage.append(epoch(1, 1), BlockFixtures.timestampOf(index), new byte[1 << 20]).unwrap().writeSeq();
        }

        storage.sync(writeSeq).await().unwrap();
    }

    /// Cuts the frames of `[first, last]` out of the log's file, each one a header and the 4 payload bytes of [StreamsFixture#appendDurable]:
    /// the damage a log cannot see by itself, because the frames left are whole and in order.
    private void loseFrames(int first, int last) {
        var file = root.resolve("logs").resolve(StreamNames.logName(BlockFixtures.UID, StreamsFixture.PARTITION).unwrap() + ".wal");
        var bytes = Result.lift(() -> Files.readAllBytes(file)).unwrap();
        var kept = new ByteArrayOutputStream();

        kept.write(bytes, 0, first * FRAME_BYTES);
        kept.write(bytes, (last + 1) * FRAME_BYTES, bytes.length - (last + 1) * FRAME_BYTES);
        Result.lift(() -> Files.write(file, kept.toByteArray())).unwrap();
    }

    // ---- answers
    private ReadSlice read(long fromOffset) {
        return storage.read(fromOffset, ALL, BYTES).await().unwrap();
    }

    private static List<Long> offsets(ReadSlice slice) {
        return slice.records().stream().map(StoredRecord::offset).toList();
    }

    private static void assertEmptyAt(long offset, ReadSlice slice) {
        assertThat(slice.records()).isEmpty();
        assertThat(slice.nextOffset()).isEqualTo(offset);
    }

    private List<AppendLog.WalRecord> logRecords() {
        return fixture.log().readRange(0L, 1, 0L, AppendLog.NO_HELD_BOUND).unwrap().records();
    }

    private long firstOffsetInTheLog() {
        return logRecords().getFirst().offset();
    }
}
