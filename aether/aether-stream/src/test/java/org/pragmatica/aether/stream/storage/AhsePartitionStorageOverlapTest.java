// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.stream.storage;

import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;
import java.util.stream.IntStream;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.pragmatica.aether.slice.stream.OwnerEpoch;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.io.TimeSpan;
import org.pragmatica.lang.utils.Causes;
import org.pragmatica.storage.AppendLog.WalError.CutRaced;

import static org.assertj.core.api.Assertions.assertThat;
import static org.pragmatica.aether.stream.storage.BlockFixtures.UID;
import static org.pragmatica.aether.stream.storage.BlockFixtures.epoch;
import static org.pragmatica.aether.stream.storage.BlockFixtures.failureOf;
import static org.pragmatica.aether.stream.storage.PartitionStorageError.Closed.closed;
import static org.pragmatica.aether.stream.storage.PartitionStorageError.CutBelowSealed.cutBelowSealed;
import static org.pragmatica.aether.stream.storage.PartitionStorageError.CutPending.cutPending;
import static org.pragmatica.aether.stream.storage.PartitionStorageError.SyncOvertakenByCut.syncOvertakenByCut;
import static org.pragmatica.aether.stream.storage.StreamsFixture.PARTITION;
import static org.pragmatica.aether.stream.storage.StreamsFixture.appendDurable;
import static org.pragmatica.lang.io.TimeSpan.timeSpan;

/// Two operations of one partition overlap, and no accepted record is lost, hidden or misattributed (#4396, #4394). Every overlap is
/// forced: the second operation is called inside a window of the first one. Nothing sleeps. A window never waits for the second
/// operation and never throws: it keeps the answers, and the test looks at them once the first operation is over.
@Timeout(60)
class AhsePartitionStorageOverlapTest {
    private static final int ALL = 1000;
    private static final int BYTES = 1 << 20;
    private static final TimeSpan LIMIT = timeSpan(10).seconds();
    /// The first payload byte of the first record of [#appendNew]; the records of [StreamsFixture#appendDurable] start at 0.
    private static final int NEW = 100;
    private static final OwnerEpoch OLD_EPOCH = epoch(1, 1);
    private static final OwnerEpoch NEW_EPOCH = epoch(2, 1);

    @TempDir
    Path root;

    private final List<Result<AppendResult>> appended = new CopyOnWriteArrayList<>();
    private volatile Promise<Long> cut;
    private volatile boolean cutAnsweredInTheWindow;
    private volatile Promise<Long> reclaim;
    private volatile boolean reclaimAnsweredBeforeTheAnchor;
    private volatile Result<List<AppendResult>> batch;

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

    // ---- a cut against a seal or a reclaim
    @Test
    void truncateFrom_insideTheRangeOfARunningSeal_losesNoAcceptedRecord() {
        sealedThenTail();
        fixture.beforeSeal = () -> cutThenAppend(7);

        answerOf(storage.seal(9, 9)).unwrap();

        assertThat(appended).as("no record is accepted while the cut waits")
                            .hasSize(3)
                            .allSatisfy(answer -> assertThat(failureOf(answer)).isEqualTo(pendingCut()));
        assertThat(failureOf(answerOf(cut))).isEqualTo(cutBelowSealed(7, 9));
        assertThat(served(5)).containsExactly("5=0", "6=1", "7=2", "8=3", "9=4");
    }

    @Test
    void truncateFrom_aboveTheRangeOfARunningSeal_runsAfterTheSeal() {
        appendDurable(storage, 10);
        fixture.beforeSeal = () -> startCut(7);

        answerOf(storage.seal(4, 4)).unwrap();

        assertThat(cutAnsweredInTheWindow).as("the cut ran inside the seal").isFalse();
        assertThat(answerOf(cut).unwrap()).isEqualTo(7L);
        assertThat(storage.bounds().sealedOffset()).isEqualTo(5L);
        assertThat(storage.bounds().highOffset()).isEqualTo(7L);
    }

    @Test
    void truncateFrom_duringAReclaim_runsAfterTheReclaim() {
        sealedThenTail();
        answerOf(storage.seal(9, 9)).unwrap();
        appendDurable(storage, 5);
        fixture.beforeAnchor = () -> startCut(12);

        assertThat(answerOf(storage.reclaimBefore(5)).unwrap()).isEqualTo(5L);

        assertThat(cutAnsweredInTheWindow).as("the cut ran inside the reclaim").isFalse();
        assertThat(answerOf(cut).unwrap()).isEqualTo(12L);
        assertThat(storage.bounds().highOffset()).isEqualTo(12L);
    }

    @Test
    void reclaimBefore_duringASeal_runsAfterTheSeal() {
        sealedThenTail();
        fixture.beforeSeal = () -> reclaim = storage.reclaimBefore(5);
        fixture.beforeAnchor = () -> reclaimAnsweredBeforeTheAnchor = reclaim.isResolved();

        answerOf(storage.seal(9, 9)).unwrap();

        assertThat(reclaimAnsweredBeforeTheAnchor).as("the reclaim ran inside the seal").isFalse();
        assertThat(answerOf(reclaim).unwrap()).isEqualTo(5L);
        assertThat(storage.bounds().sealedOffset()).isEqualTo(10L);
        assertThat(served(5)).containsExactly("5=0", "6=1", "7=2", "8=3", "9=4");
    }

    // ---- a seal that dies between the block write and the anchor write
    @Test
    void seal_whoseAnchorWriteNeverHappens_keepsEveryRecordOverARestart() {
        sealedThenTail();
        fixture.anchorOverride = () -> Causes.cause("died before the anchor").promise();
        assertThat(answerOf(storage.seal(9, 9)).isFailure()).as("control: the seal failed").isTrue();
        storage.close();

        reopen();

        assertThat(storage.bounds().sealedOffset()).isEqualTo(5L);
        assertThat(storage.bounds().highOffset()).isEqualTo(10L);
        assertThat(served(5)).containsExactly("5=0", "6=1", "7=2", "8=3", "9=4");
    }

    // ---- an append against a cut that waits
    @Test
    void append_whileACutWaits_isCutPending_andIsAcceptedAfterTheCut() {
        appendDurable(storage, 10);
        fixture.beforeSeal = () -> cutThenAppend(7);

        answerOf(storage.seal(4, 4)).unwrap();

        assertThat(appended).allSatisfy(answer -> assertThat(failureOf(answer)).isEqualTo(pendingCut()));
        assertThat(answerOf(cut).unwrap()).isEqualTo(7L);
        assertThat(append(NEW_EPOCH, NEW).unwrap().offset()).isEqualTo(7L);
    }

    @Test
    void appendBatch_whileACutWaits_isCutPending_andIsAcceptedAfterTheCut() {
        appendDurable(storage, 10);
        fixture.beforeSeal = () -> cutThenAppendBatch(7);

        answerOf(storage.seal(4, 4)).unwrap();

        assertThat(failureOf(batch)).isEqualTo(pendingCut());
        assertThat(answerOf(cut).unwrap()).isEqualTo(7L);
        assertThat(appendBatch().unwrap()).extracting(AppendResult::offset).containsExactly(7L, 8L);
    }

    @Test
    void append_afterARefusedCut_isAccepted() {
        appendDurable(storage, 10);
        fixture.beforeSeal = () -> startCut(2);

        answerOf(storage.seal(4, 4)).unwrap();

        assertThat(failureOf(answerOf(cut))).isEqualTo(cutBelowSealed(2, 4));
        assertThat(append(OLD_EPOCH, NEW).unwrap().offset()).isEqualTo(10L);
    }

    // ---- a read against a cut
    @Test
    void read_overtakenByACutBeforeTheEpochLookup_isCutRaced() {
        appendDurable(storage, 10);
        inTheEpochWindow(this::cutAndAppendUnderTheNewEpoch);

        var overtaken = answerOf(storage.read(5, ALL, BYTES));

        assertThat(failureOf(overtaken.map(AhsePartitionStorageOverlapTest::attributed))).isInstanceOf(CutRaced.class);
        assertThat(attributed(read(5))).containsExactly("5=5@" + OLD_EPOCH,
                                                        "6=6@" + OLD_EPOCH,
                                                        "7=100@" + NEW_EPOCH,
                                                        "8=101@" + NEW_EPOCH,
                                                        "9=102@" + NEW_EPOCH);
    }

    @Test
    void seal_overtakenByACutOfTheLogBeforeTheEpochLookup_isCutRaced_andSealsNothing() {
        sealedThenTail();
        inTheEpochWindow(() -> fixture.log().truncateSuffix(6).mapToUnit());

        var overtaken = answerOf(storage.seal(9, 9));

        assertThat(failureOf(overtaken)).isInstanceOf(CutRaced.class);
        assertThat(fixture.anchorVersions).as("the anchor writes: the first seal's only").hasSize(1);
        assertThat(storage.bounds().sealedOffset()).isEqualTo(5L);
        assertThat(served(5)).containsExactly("5=0", "6=1");
    }

    // ---- a sync against a cut
    @Test
    void sync_ofARecordACutRemoved_isSyncOvertakenByCut() {
        appendDurable(storage, 5);
        var removed = append(OLD_EPOCH, NEW).unwrap();

        assertThat(answerOf(storage.truncateFrom(removed.offset())).unwrap()).isEqualTo(5L);

        assertThat(failureOf(answerOf(storage.sync(removed.writeSeq())))).isEqualTo(syncOvertakenByCut(removed.writeSeq(),
                                                                                                       removed.writeSeq()));
    }

    @Test
    void sync_ofAWriteAfterTheCut_isConfirmed() {
        appendDurable(storage, 5);
        answerOf(storage.truncateFrom(3)).unwrap();
        var later = append(OLD_EPOCH, NEW).unwrap();

        assertThat(answerOf(storage.sync(later.writeSeq())).unwrap()).isEqualTo(later.writeSeq());
        assertThat(storage.bounds().durableOffset()).isEqualTo(4L);
    }

    @Test
    void sync_afterACutThatRemovesNothing_isConfirmed() {
        appendDurable(storage, 5);
        var kept = append(OLD_EPOCH, NEW).unwrap();

        assertThat(answerOf(storage.truncateFrom(6)).unwrap()).isEqualTo(6L);

        assertThat(answerOf(storage.sync(kept.writeSeq())).unwrap()).isEqualTo(kept.writeSeq());
        assertThat(storage.bounds().durableOffset()).isEqualTo(6L);
    }

    // ---- a close against everything else
    @Test
    void seal_overtakenByClose_writesNoAnchor_andIsClosed() {
        sealedThenTail();
        fixture.beforeSeal = storage::close;
        fixture.events.clear();

        var overtaken = answerOf(storage.seal(9, 9));

        assertThat(fixture.events).as("the block is put, and no anchor is written after the close").containsExactly("seal");
        assertThat(fixture.anchorVersions).as("the anchor writes: the first seal's only").hasSize(1);
        assertThat(failureOf(overtaken)).isEqualTo(closedPartition());

        reopen();

        assertThat(storage.bounds().sealedOffset()).isEqualTo(5L);
        assertThat(served(5)).containsExactly("5=0", "6=1", "7=2", "8=3", "9=4");
    }

    @Test
    void read_overtakenByClose_isClosed() {
        appendDurable(storage, 5);
        storage.tailWindowProbe(this::closeInTheWindow);

        assertThat(failureOf(answerOf(storage.read(0, ALL, BYTES)))).isEqualTo(closedPartition());
    }

    @Test
    void seal_afterClose_isClosed() {
        appendDurable(storage, 5);
        storage.close();

        assertThat(failureOf(answerOf(storage.seal(4, 4)))).isEqualTo(closedPartition());
        assertThat(fixture.anchorVersions).isEmpty();
    }

    @Test
    void reclaimBefore_afterClose_isClosed() {
        sealedThenTail();
        answerOf(storage.seal(9, 9)).unwrap();
        storage.close();

        assertThat(failureOf(answerOf(storage.reclaimBefore(5)))).isEqualTo(closedPartition());
        assertThat(fixture.anchorVersions).as("the anchor writes: the two seals' only").hasSize(2);
    }

    @Test
    void truncateFrom_afterClose_isClosed() {
        appendDurable(storage, 5);
        storage.close();

        assertThat(failureOf(answerOf(storage.truncateFrom(3)))).isEqualTo(closedPartition());
    }

    // ---- a cut after an anchor write that failed and is visible
    @Test
    void truncateFrom_afterASealWhoseAnchorAnswerWasLost_keepsTheNewRecordsOverARestart() {
        sealWithALostAnswer();

        assertThat(answerOf(storage.truncateFrom(7)).unwrap()).isEqualTo(7L);
        appendNew(2);
        answerOf(storage.sync(appended.getLast().unwrap().writeSeq())).unwrap();
        assertThat(served(7)).as("control: served before the restart").containsExactly("7=100", "8=101");

        storage.close();
        reopen();

        assertThat(served(7)).as("served after the restart").containsExactly("7=100", "8=101");
    }

    @Test
    void truncateFrom_whenTheVisibleAnchorCannotBeReplaced_cutsNothing() {
        sealWithALostAnswer();
        fixture.anchorOverride = () -> Causes.cause("anchor tier down").promise();

        assertThat(answerOf(storage.truncateFrom(7)).isFailure()).as("the cut is refused").isTrue();
        assertThat(storage.bounds().highOffset()).isEqualTo(10L);
        assertThat(served(5)).containsExactly("5=0", "6=1", "7=2", "8=3", "9=4");
    }

    // ---- set-up
    /// One block, `[0, 4]`, and the durable records 5 to 9 in the log.
    private void sealedThenTail() {
        appendDurable(storage, 5);
        answerOf(storage.seal(4, 4)).unwrap();
        appendDurable(storage, 5);
    }

    /// The seal of `[5, 9]` fails for the storage, and its anchor is on the disk.
    private void sealWithALostAnswer() {
        sealedThenTail();
        fixture.anchorAnswerLost = true;
        assertThat(answerOf(storage.seal(9, 9)).isFailure()).as("control: the seal failed").isTrue();
        fixture.anchorAnswerLost = false;
        assertThat(storage.bounds().sealedOffset()).as("control: the sealed end did not move").isEqualTo(5L);
    }

    private void reopen() {
        fixture = StreamsFixture.over(root);
        storage = fixture.open();
    }

    // ---- windows
    private void startCut(long fromOffset) {
        cut = storage.truncateFrom(fromOffset);
        cutAnsweredInTheWindow = cut.isResolved();
    }

    private void cutThenAppend(long fromOffset) {
        startCut(fromOffset);
        appendNew(3);
    }

    private void cutThenAppendBatch(long fromOffset) {
        startCut(fromOffset);
        batch = appendBatch();
    }

    private Result<Unit> cutAndAppendUnderTheNewEpoch() {
        return answerOf(storage.truncateFrom(7)).onSuccessRun(() -> appendNew(3))
                                                .mapToUnit();
    }

    private Result<Unit> closeInTheWindow() {
        storage.close();
        return Result.unitResult();
    }

    /// Runs `step` once, in the first window between a scan of the log and the look at its records' epochs.
    private void inTheEpochWindow(Supplier<Result<Unit>> step) {
        var entered = new AtomicBoolean();

        storage.epochWindowProbe(() -> entered.compareAndSet(false, true) ? step.get() : Result.unitResult());
    }

    // ---- steps
    private void appendNew(int count) {
        IntStream.range(0, count).forEach(index -> appended.add(append(NEW_EPOCH, NEW + index)));
    }

    private Result<AppendResult> append(OwnerEpoch epoch, int first) {
        return storage.append(epoch, BlockFixtures.timestampOf(first), BlockFixtures.payloadOf(first, 4));
    }

    private Result<List<AppendResult>> appendBatch() {
        return storage.appendBatch(NEW_EPOCH,
                                   List.of(RawRecord.rawRecord(1L, BlockFixtures.payloadOf(NEW, 4)),
                                           RawRecord.rawRecord(2L, BlockFixtures.payloadOf(NEW + 1, 4))));
    }

    private static <T> Result<T> answerOf(Promise<T> operation) {
        return operation.await(LIMIT);
    }

    // ---- answers
    /// `offset=first payload byte` of every record a read from `fromOffset` answers.
    private List<String> served(long fromOffset) {
        return read(fromOffset).records().stream().map(AhsePartitionStorageOverlapTest::named).toList();
    }

    private static List<String> attributed(ReadSlice slice) {
        return slice.records().stream().map(record -> named(record) + "@" + record.epoch()).toList();
    }

    private static String named(StoredRecord record) {
        return record.offset() + "=" + record.payload()[0];
    }

    private ReadSlice read(long fromOffset) {
        return answerOf(storage.read(fromOffset, ALL, BYTES)).unwrap();
    }

    private static PartitionStorageError.CutPending pendingCut() {
        return cutPending(StreamNames.uidText(UID), PARTITION);
    }

    private static PartitionStorageError.Closed closedPartition() {
        return closed(StreamNames.uidText(UID), PARTITION);
    }
}
