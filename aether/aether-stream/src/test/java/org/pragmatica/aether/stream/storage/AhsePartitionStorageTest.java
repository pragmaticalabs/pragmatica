// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.stream.storage;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.utils.Causes;
import org.pragmatica.storage.AhseDiskGuard;
import org.pragmatica.storage.AppendLog.WalError.EpochRegression;
import org.pragmatica.aether.stream.storage.PartitionStorageError.CursorExpired;
import org.pragmatica.aether.stream.storage.PartitionStorageError.CutBelowSealed;
import org.pragmatica.aether.stream.storage.PartitionStorageError.NothingToSeal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.pragmatica.aether.stream.storage.BlockFixtures.epoch;
import static org.pragmatica.aether.stream.storage.BlockFixtures.failureOf;
import static org.pragmatica.aether.stream.storage.PartitionStorageError.RecordExceedsBlock.recordExceedsBlock;
import static org.pragmatica.aether.stream.storage.PartitionStorageError.SealAboveCommitted.sealAboveCommitted;
import static org.pragmatica.aether.stream.storage.StreamsFixture.appendDurable;
import static org.pragmatica.aether.stream.storage.StreamsFixture.refOf;
import static org.pragmatica.lang.Unit.unit;
import static org.pragmatica.lang.io.TimeSpan.timeSpan;

/// The order guarantees of [AhsePartitionStorage] (streams spec 4.1, 4.2), one test group per invariant row, against a real
/// `streams` instance. The orderings are pinned with Promises the test holds and resolves by hand; nothing sleeps,
/// and the one timed wait is for something that must not happen.
class AhsePartitionStorageTest {
    private static final int ALL = 1000;
    private static final int BYTES = 1 << 20;
    private static final long NOTHING_TRUNCATED = -1L;

    @TempDir
    Path root;

    private StreamsFixture fixture;
    private AhsePartitionStorage storage;

    @BeforeEach
    void open() {
        fixture = StreamsFixture.over(root);
        storage = fixture.open();
    }

    @AfterEach
    void close() {
        storage.close();
    }

    // ---- row 1: a seal never loses the only copy
    @Test
    void seal_whenTheAnchorWriteFails_neverTruncates_andTheRecordsStayReadable() {
        var last = appendDurable(storage, 10);

        fixture.anchorOverride = () -> Causes.cause("anchor tier down").promise();

        assertThat(storage.seal(last, last).await().isFailure()).isTrue();
        assertThat(fixture.events).containsExactly("seal", "putReclaimAnchor");
        assertThat(fixture.log().stats().truncatedUpto()).isEqualTo(NOTHING_TRUNCATED);
        assertThat(storage.read(0, ALL, BYTES).await().unwrap().records()).hasSize(10);
        assertThat(storage.bounds().sealedOffset()).isZero();
    }

    @Test
    void seal_whenTheBlockWriteFails_writesNoAnchor_andNeverTruncates() {
        var last = appendDurable(storage, 10);

        fixture.sealOverride = () -> Causes.cause("block tier down").promise();

        assertThat(storage.seal(last, last).await().isFailure()).isTrue();
        assertThat(fixture.events).containsExactly("seal");
        assertThat(fixture.log().stats().truncatedUpto()).isEqualTo(NOTHING_TRUNCATED);
        assertThat(storage.read(0, ALL, BYTES).await().unwrap().records()).hasSize(10);
    }

    @Test
    void seal_whenItSucceeds_servesTheSameRecordsFromTheBlock() {
        var last = appendDurable(storage, 10);
        var before = storage.read(0, ALL, BYTES).await().unwrap().records();

        storage.seal(last, last).await().unwrap();

        assertThat(fixture.events).containsExactly("seal", "putReclaimAnchor");
        assertThat(fixture.log().stats().truncatedUpto()).isEqualTo(last);
        assertThat(storage.bounds().sealedOffset()).isEqualTo(10);
        assertThat(storage.read(0, ALL, BYTES).await().unwrap().records()).usingRecursiveComparison().isEqualTo(before);
    }

    // ---- a seal never offers a block over the instance's limit
    @Test
    void seal_whenTheRangePacksOverTheBlockLimit_sealsWhatFits_andTheNextCallSealsTheRest() {
        limitBlocksTo(blockBytes(6));

        var last = appendDurable(storage, 10);
        var before = storage.read(0, ALL, BYTES).await().unwrap().records();
        var first = storage.seal(last, last).await().unwrap();

        assertThat(first.endOffset()).as("the longest prefix that fits, to the byte").isEqualTo(5);
        assertThat(first.blockBytes()).isEqualTo(blockBytes(6));
        assertThat(fixture.log().stats().truncatedUpto()).as("nothing above the block is truncated").isEqualTo(5);
        assertThat(storage.bounds().sealedOffset()).isEqualTo(6);
        assertThat(storage.read(6, ALL, BYTES).await().unwrap().records()).as("the rest is still in the log").hasSize(4);

        var second = storage.seal(last, last).await().unwrap();

        assertThat(second.baseOffset()).isEqualTo(6);
        assertThat(second.endOffset()).isEqualTo(last);
        assertThat(fixture.log().stats().truncatedUpto()).isEqualTo(last);
        assertThat(everyRecord(last)).usingRecursiveComparison().isEqualTo(before);
    }

    @Test
    void seal_whenOneByteShortOfTheRange_endsOneRecordEarlier() {
        limitBlocksTo(blockBytes(6) - 1);

        var last = appendDurable(storage, 10);

        assertThat(storage.seal(last, last).await().unwrap().endOffset()).isEqualTo(4);
        assertThat(fixture.log().stats().truncatedUpto()).isEqualTo(4);
    }

    @Test
    void seal_whenOneRecordAloneIsOverTheBlockLimit_isRefused_andOffersNothing() {
        limitBlocksTo(blockBytes(1) - 1);

        var last = appendDurable(storage, 3);

        assertThat(failureOf(storage.seal(last, last).await())).isEqualTo(recordExceedsBlock(0, blockBytes(1), blockBytes(1) - 1));
        assertThat(fixture.events).isEmpty();
        assertThat(fixture.log().stats().truncatedUpto()).isEqualTo(NOTHING_TRUNCATED);
        assertThat(storage.read(0, ALL, BYTES).await().unwrap().records()).hasSize(3);
    }

    @Test
    void seal_publishesTheMirrorBeforeItsPromiseResolves() {
        appendDurable(storage, 100);

        for (var offset = 0L; offset < 100; offset++) {
            storage.seal(offset, offset).await().unwrap();

            assertThat(storage.bounds().sealedOffset()).isEqualTo(offset + 1);
        }
    }

    @Test
    @Timeout(30)
    void aFailedAnchorWrite_isNeverReused_asTheNextVersion() {
        for (var round = 0; round < 30; round++) {
            var last = appendDurable(storage, 1);

            fixture.anchorOverride = () -> Causes.cause("anchor tier down").promise();
            storage.seal(last, last).await();
            fixture.anchorOverride = null;
            storage.seal(last, last).await().unwrap();
        }

        assertThat(fixture.anchorVersions).doesNotHaveDuplicates().isSorted();
    }

    // ---- a seal never covers a record above the committed offset
    @Test
    void seal_throughTheCommittedOffset_isAllowed() {
        appendDurable(storage, 10);

        assertThat(storage.seal(6, 6).await().unwrap().endOffset()).isEqualTo(6L);
        assertThat(storage.bounds().sealedOffset()).isEqualTo(7L);
    }

    @Test
    void seal_oneAboveTheCommittedOffset_isRefused_andSealsNothing() {
        appendDurable(storage, 10);

        assertThat(failureOf(storage.seal(7, 6).await())).isEqualTo(sealAboveCommitted(7, 6));
        assertThat(failureOf(storage.seal(0, -1).await())).as("nothing is committed").isEqualTo(sealAboveCommitted(0, -1));
        assertThat(fixture.events).isEmpty();
        assertThat(storage.bounds().sealedOffset()).isZero();
    }

    /// The follower's log holds 10 durable records and the owner has told it of the commit of 0 to 3 only.
    @Test
    void seal_onAFollowerThatKnowsAnOlderCommittedOffset_sealsOnlyUpToIt() {
        var logEnd = appendDurable(storage, 10);

        assertThat(failureOf(storage.seal(logEnd, 3).await())).isEqualTo(sealAboveCommitted(logEnd, 3));
        assertThat(storage.seal(3, 3).await().unwrap().endOffset()).isEqualTo(3L);
        assertThat(storage.bounds().sealedOffset()).isEqualTo(4L);
        assertThat(storage.truncateFrom(4).await().unwrap()).as("the records above it can still be cut").isEqualTo(4L);
    }

    @Test
    void seal_aboveTheDurableTail_isNothingToSeal() {
        appendDurable(storage, 3);

        assertThat(failureOf(storage.seal(9, 9).await())).isInstanceOf(NothingToSeal.class);
        assertThat(fixture.events).isEmpty();
    }

    // ---- row 2: the anchor never names a deleted block
    @Test
    void reclaim_startsNoDelete_beforeTheAnchorIsDurable() {
        sealTwoBlocks();
        var slowAnchor = Promise.<Unit>promise();
        var anchorStarted = Promise.<Unit>promise();
        var deleteStarted = Promise.<Unit>promise();

        fixture.anchorOverride = () -> slowAnchor;
        fixture.beforeAnchor = () -> anchorStarted.succeed(unit());
        fixture.beforeDelete = () -> deleteStarted.succeed(unit());
        fixture.events.clear();
        var reclaim = storage.reclaimBefore(5);

        assertThat(anchorStarted.await(timeSpan(10).seconds()).isSuccess()).as("the anchor write begins").isTrue();
        assertThat(deleteStarted.await(timeSpan(200).millis()).isSuccess()).as("a delete starts while the anchor is not durable")
                  .isFalse();
        assertThat(fixture.events).containsExactly("putReclaimAnchor");
        assertThat(storage.bounds().lowOffset()).isZero();

        slowAnchor.succeed(Unit.unit());

        assertThat(reclaim.await().unwrap()).isEqualTo(5L);
        assertThat(fixture.events).containsExactly("putReclaimAnchor", refOf(0, 4));
    }

    @Test
    void reclaim_whenTheAnchorWriteFails_deletesNothing_andLeavesTheLowOffset() {
        sealTwoBlocks();
        fixture.anchorOverride = () -> Causes.cause("anchor tier down").promise();
        fixture.events.clear();

        assertThat(storage.reclaimBefore(5).await().isFailure()).isTrue();
        assertThat(fixture.events).containsExactly("putReclaimAnchor");
        assertThat(storage.bounds().lowOffset()).isZero();
        assertThat(storage.read(0, ALL, BYTES).await().unwrap().records().getFirst().offset()).isZero();
    }

    @Test
    void reclaim_belowTheFirstBlocksEnd_dropsNothing() {
        sealTwoBlocks();
        fixture.events.clear();

        assertThat(storage.reclaimBefore(4).await().unwrap()).isZero();
        assertThat(fixture.events).isEmpty();
    }

    // ---- row 3: no silent skip below the low offset
    @Test
    void read_belowTheLowOffset_isCursorExpired_neverAnEmptySuccess() {
        sealTwoBlocks();
        storage.reclaimBefore(5).await().unwrap();

        var failure = failureOf(storage.read(4, ALL, BYTES).await());

        assertThat(failure).isInstanceOf(CursorExpired.class);
        assertThat(((CursorExpired) failure).lowOffset()).isEqualTo(5L);
    }

    @Test
    void read_atExactlyTheLowOffset_isServed() {
        sealTwoBlocks();
        storage.reclaimBefore(5).await().unwrap();

        var slice = storage.read(5, ALL, BYTES).await().unwrap();

        assertThat(slice.records().getFirst().offset()).isEqualTo(5L);
        assertThat(storage.bounds().lowOffset()).isEqualTo(5L);
    }

    // ---- row 5: bounds carry the cut generation
    @Test
    void truncateFrom_raisesTheCutGeneration_andMovesTheHighOffset() {
        appendDurable(storage, 5);
        var before = storage.bounds();

        assertThat(storage.truncateFrom(3).await().unwrap()).isEqualTo(3L);

        var after = storage.bounds();

        assertThat(after.cutGeneration()).isGreaterThan(before.cutGeneration());
        assertThat(after.cutGeneration() % 2).isZero();
        assertThat(after.highOffset()).isEqualTo(3L);
    }

    @Test
    void truncateFrom_insideTheSealedRange_isCutBelowSealed() {
        sealTwoBlocks();

        assertThat(failureOf(storage.truncateFrom(9).await())).isInstanceOf(CutBelowSealed.class);
    }

    // ---- row 6: recovery
    @Test
    void restart_afterASealWithATail_givesTheSameBoundsAndReads() {
        appendDurable(storage, 10);
        storage.seal(4, 4).await().unwrap();
        var bounds = storage.bounds();
        var reads = storage.read(0, ALL, BYTES).await().unwrap().records();

        storage.close();
        storage = StreamsFixture.over(root).open();

        assertThat(storage.bounds()).usingRecursiveComparison().ignoringFields("cutGeneration").isEqualTo(bounds);
        assertThat(storage.read(0, ALL, BYTES).await().unwrap().records()).usingRecursiveComparison().isEqualTo(reads);
    }

    @Test
    void restart_withAnAnchorAndNoWalTail_isOpened_andAppendsContinueAfterTheSealedRange() {
        var last = appendDurable(storage, 10);
        storage.seal(last, last).await().unwrap();
        var bounds = storage.bounds();

        storage.close();
        storage = StreamsFixture.over(root).open();

        assertThat(storage.bounds()).usingRecursiveComparison().ignoringFields("cutGeneration").isEqualTo(bounds);
        assertThat(storage.read(0, ALL, BYTES).await().unwrap().records()).hasSize(10);
        assertThat(storage.append(epoch(1, 1), 1L, new byte[]{1}).unwrap().offset()).isEqualTo(10L);
    }

    @Test
    void reclaim_pastEverySealedBlock_keepsTheLastOne_soARestartKeepsTheLowOffsetAndTheNextOffset() {
        sealTwoBlocks();
        fixture.events.clear();

        assertThat(storage.reclaimBefore(100).await().unwrap()).isEqualTo(5L);
        assertThat(fixture.events).containsExactly("putReclaimAnchor", refOf(0, 4));

        var bounds = storage.bounds();

        storage.close();
        storage = StreamsFixture.over(root).open();

        assertThat(storage.bounds()).usingRecursiveComparison().ignoringFields("cutGeneration").isEqualTo(bounds);
        assertThat(failureOf(storage.read(3, ALL, BYTES).await())).isInstanceOf(CursorExpired.class);
        assertThat(storage.read(5, ALL, BYTES).await().unwrap().records()).hasSize(5);
        assertThat(storage.append(epoch(1, 1), 1L, new byte[]{1}).unwrap().offset()).isEqualTo(10L);
    }

    // ---- row 7: epoch attribution
    @Test
    void append_underALowerEpochAfterAHigherOne_isRefusedByTheLogsEpochOrder() {
        storage.append(epoch(2, 1), 1L, new byte[]{1}).unwrap();

        assertThat(failureOf(storage.append(epoch(1, 9), 2L, new byte[]{2}))).isInstanceOf(EpochRegression.class);
    }

    @Test
    void append_recordsTheEpochItWasWrittenUnder_andReadsItBack() {
        var written = epoch(3, 7);

        storage.append(written, 1L, new byte[]{1}).unwrap();

        assertThat(storage.read(0, ALL, BYTES).await().unwrap().records().getFirst().epoch()).isEqualTo(written);
        assertThat(storage.bounds().lastEpoch().unwrap()).isEqualTo(written);
    }

    // ---- a full volume still seals and reclaims
    /// The anchor of a seal and of retention is what lets the log truncate and the block go: refused as an ordinary write, a
    /// volume below the critical watermark would never free space again.
    @Test
    void sealAndReclaim_belowTheCriticalWatermark_writeTheirAnchors() {
        var guard = guardAtCritical();

        storage.close();
        fixture = StreamsFixture.over(root.resolve("full"), guard);
        storage = fixture.open();
        sealTwoBlocks();

        assertThat(guard.admit(AhseDiskGuard.NORMAL, 1).isFailure()).as("an ordinary write is refused").isTrue();
        assertThat(storage.bounds().sealedOffset()).isEqualTo(10);
        assertThat(storage.reclaimBefore(5).await().unwrap()).isEqualTo(5);
    }

    /// A volume at its critical watermark, with a band of four maximum blocks below it.
    private static AhseDiskGuard guardAtCritical() {
        var block = 1L << 20;
        var watermarks = AhseDiskGuard.Watermarks.watermarks(8 * block, 5 * block, block).unwrap();

        return AhseDiskGuard.ahseDiskGuard(() -> Result.success(5 * block), () -> 0L, watermarks, block, block / 2, (_, _) -> unit())
                            .unwrap();
    }

    private void limitBlocksTo(int maxBlockBytes) {
        storage.close();
        fixture = StreamsFixture.withBlockLimit(root.resolve("limited"), maxBlockBytes);
        storage = fixture.open();
    }

    /// The size of a block of `count` records as [StreamsFixture#appendDurable] writes them, taken from the encoder.
    private static int blockBytes(int count) {
        return StreamBlockCodec.encode(BlockFixtures.block(0, count, 4, AhsePartitionStorage.MINI_INDEX_STRIDE)).unwrap().length;
    }

    /// The records `[0, last]`, one read per block or tail piece: a read stops at the end of a block.
    private List<StoredRecord> everyRecord(long last) {
        var found = new ArrayList<StoredRecord>();

        while (found.size() <= last) {
            found.addAll(storage.read(found.size(), ALL, BYTES).await().unwrap().records());
        }

        return found;
    }

    private void sealTwoBlocks() {
        appendDurable(storage, 10);
        storage.seal(4, 4).await().unwrap();
        storage.seal(9, 9).await().unwrap();
    }
}
