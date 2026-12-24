// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.stream.storage;

import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;

import org.pragmatica.aether.slice.stream.OwnerEpoch;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.utils.Causes;
import org.pragmatica.storage.AppendLog;
import org.pragmatica.storage.AppendLog.WalError;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import static org.pragmatica.aether.stream.storage.BlockFixtures.UID;
import static org.pragmatica.aether.stream.storage.BlockFixtures.epoch;
import static org.pragmatica.aether.stream.storage.BlockFixtures.failureOf;
import static org.pragmatica.aether.stream.storage.StreamsFixture.PARTITION;
import static org.pragmatica.aether.stream.storage.StreamsFixture.refOf;
import static org.pragmatica.lang.Option.none;
import static org.pragmatica.lang.Option.some;
import static org.assertj.core.api.Assertions.assertThat;

/// What a durable partition holds after [AhsePartitionStorage#restartAt] when it is opened again, whichever durable step was the
/// last one before the stop. Every test starts from offsets 0 to 4 under epoch (5, 1), 0 to 2 of them sealed. A second
/// [StreamsFixture] over the same root is a process restart.
@Timeout(60)
class AhsePartitionStorageRestartTest {
    private static final int RECORDS = 5;
    private static final long START = 10L;
    private static final OwnerEpoch OLD = epoch(5, 1);
    /// Below [#OLD]: it is accepted and answered only when nothing is left of the old epoch history.
    private static final OwnerEpoch LAST = epoch(4, 2);
    private static final byte[] FRESH = {42, 43};
    private static final Cause DOWN = Causes.cause("tier down");

    @TempDir
    Path root;

    /// Where a restart stops: each arranges the failure of one durable step, with every step before it done.
    enum Stop {
        FIRST_ANCHOR_WRITTEN(true) {
            @Override
            void arrange(StreamsFixture fixture) {
                fixture.anchorAnswerLost = true;
            }
        },
        LOG_EMPTIED(true) {
            @Override
            void arrange(StreamsFixture fixture) {
                fixture.anchorAnswerLost = true;
            }

            @Override
            void afterClose(StreamsFixture fixture) {
                var log = StreamNames.logName(UID, PARTITION).flatMap(fixture::openLogUnder).unwrap();

                log.truncateSuffix(-1L).unwrap();
                log.close();
            }
        },
        BLOCK_DELETE_FAILED(true) {
            @Override
            void arrange(StreamsFixture fixture) {
                fixture.deleteOverride = DOWN::promise;
            }
        },
        SECOND_ANCHOR_NOT_WRITTEN(true) {
            @Override
            void arrange(StreamsFixture fixture) {
                onAnchor(fixture, 2, () -> fixture.anchorOverride = DOWN::promise);
            }
        },
        SECOND_ANCHOR_WRITTEN(false) {
            @Override
            void arrange(StreamsFixture fixture) {
                onAnchor(fixture, 2, () -> fixture.anchorAnswerLost = true);
            }
        };

        /// Whether the next open has steps left to do, so that it writes an anchor.
        final boolean unfinished;

        Stop(boolean unfinished) {
            this.unfinished = unfinished;
        }

        abstract void arrange(StreamsFixture fixture);

        void afterClose(StreamsFixture fixture) {}
    }

    @Test
    void aReopen_findsTheNewStart_andTheRecordsAppendedThere() {
        var storage = filled(StreamsFixture.over(root));

        assertThat(storage.restartAt(START, some(LAST)).await().unwrap()).isEqualTo(START);
        storage.close();

        assertUsableFrom(START, some(LAST));
    }

    @Test
    void aReopenAfterAFullDiscard_isAnEmptyLogWithoutAnEpoch() {
        var storage = filled(StreamsFixture.over(root));

        assertThat(storage.restartAt(0L, none()).await().unwrap()).isZero();
        storage.close();

        assertUsableFrom(0L, none());
    }

    @Test
    void theSealedBlocksAreDeletedBetweenTheTwoAnchors() {
        var fixture = StreamsFixture.over(root);

        try (var storage = filled(fixture)) {
            fixture.events.clear();

            storage.restartAt(START, some(LAST)).await().unwrap();

            assertThat(fixture.events).containsExactly("putReclaimAnchor", refOf(0L, 2L), "putReclaimAnchor");
        }
    }

    @Test
    void sealsAndReclaimsOfTheRestartedLog_surviveAReopen() {
        var storage = filled(StreamsFixture.over(root));

        storage.restartAt(START, some(LAST)).await().unwrap();
        storage.sync(appendFresh(storage, RECORDS)).await().unwrap();
        storage.seal(12L, 12L).await().unwrap();
        storage.seal(13L, 13L).await().unwrap();
        assertThat(storage.reclaimBefore(13L).await().unwrap()).isEqualTo(13L);
        storage.close();

        try (var reopened = StreamsFixture.over(root).open()) {
            assertBounds(reopened, 13L, 14L, 15L);
            assertThat(offsetsFrom(reopened, 13L)).startsWith(13L);
            assertThat(offsetsFrom(reopened, 14L)).containsExactly(14L);
            assertExpired(reopened, 12L);
        }
    }

    @ParameterizedTest
    @EnumSource
    void aStopAtAnyStep_isFinishedByTheNextOpen(Stop stop) {
        stopped(stop);

        assertUsableFrom(START, some(LAST));
    }

    @ParameterizedTest
    @EnumSource
    void anOpenThatCannotFinish_fails_andTheOneAfterItFinishes(Stop stop) {
        stopped(stop);

        var failing = StreamsFixture.over(root);

        failing.anchorOverride = DOWN::promise;

        var opened = failing.tryOpen();

        assertThat(opened.isFailure()).isEqualTo(stop.unfinished);
        opened.onSuccess(AhsePartitionStorage::close);
        assertClosed(failing.log());

        assertUsableFrom(START, some(LAST));
    }

    @Test
    void aFirstAnchorNeverWritten_leavesTheOldLog() {
        var fixture = StreamsFixture.over(root);
        var storage = filled(fixture);

        fixture.anchorOverride = DOWN::promise;
        assertThat(storage.restartAt(START, some(LAST)).await().isFailure()).isTrue();
        storage.close();

        try (var reopened = StreamsFixture.over(root).open()) {
            assertBounds(reopened, 0L, 3L, 5L);
            assertThat(offsetsFrom(reopened, 0L)).startsWith(0L);
            assertThat(offsetsFrom(reopened, 3L)).containsExactly(3L, 4L);
        }
    }

    @ParameterizedTest
    @EnumSource
    void aFailedRestart_refusesEverythingElse_untilOneSucceeds(Stop stop) {
        var fixture = StreamsFixture.over(root);

        try (var storage = filled(fixture)) {
            stop.arrange(fixture);
            assertThat(storage.restartAt(START, some(LAST)).await().isFailure()).isTrue();

            assertUnfinished(storage.append(OLD, 1L, FRESH));
            assertUnfinished(storage.read(0L, 10, 1_000).await());
            assertUnfinished(storage.read(3L, 10, 1_000).await());
            assertUnfinished(storage.seal(4L, 4L).await());
            assertUnfinished(storage.truncateFrom(3L).await());
            assertUnfinished(storage.reclaimBefore(3L).await());

            healed(fixture);
            assertThat(storage.restartAt(START, some(LAST)).await().unwrap()).isEqualTo(START);
            assertStart(storage, START, some(LAST));
            assertThat(fixture.anchorVersions).doesNotHaveDuplicates().isSorted();
        }

        assertUsableFrom(START, some(LAST));
    }

    @Test
    void aCloseDuringTheFirstAnchorWrite_leavesTheLogFileAlone() {
        var fixture = StreamsFixture.over(root);
        var storage = filled(fixture);
        var called = Promise.<Unit> promise();
        var pending = Promise.<Unit> promise();

        fixture.anchorOverride = () -> {
            called.succeed(Unit.unit());
            return pending;
        };

        var restart = storage.restartAt(START, some(LAST));

        called.await().unwrap();

        var opened = fixture.log();

        storage.close();
        pending.succeed(Unit.unit());

        assertThat(failureOf(restart.await())).isInstanceOf(PartitionStorageError.Closed.class);
        assertThat(fixture.log()).isSameAs(opened);
        assertClosed(opened);

        // The anchor was answered and not written, so the old log is what a newer storage over the file has.
        try (var reopened = StreamsFixture.over(root).open()) {
            assertBounds(reopened, 0L, 3L, 5L);
        }
    }

    @ParameterizedTest
    @EnumSource(names = {"FIRST_ANCHOR_WRITTEN", "SECOND_ANCHOR_WRITTEN"})
    void aCloseWhileAnAnchorIsWritten_closesTheLog_andTheNextOpenBeginsAtTheStart(Stop stop) {
        var fixture = StreamsFixture.over(root);
        var storage = filled(fixture);

        onAnchor(fixture, stop.unfinished ? 1 : 2, storage::close);
        storage.restartAt(START, some(LAST)).await();

        assertClosed(fixture.log());
        assertUsableFrom(START, some(LAST));
    }

    @Test
    void aTailReadOvertakenBeforeItsScan_isRefused() {
        assertTailReadRefused(AhsePartitionStorage::tailWindowProbe);
    }

    @Test
    void aTailReadOvertakenBetweenItsScanAndTheEpochs_isRefused() {
        assertTailReadRefused(AhsePartitionStorage::epochWindowProbe);
    }

    /// A block is found by its content, so a read that began before the restart is answered as of its beginning: old records under
    /// their old epoch, none of the new ones that hold offsets 1 and 2 by then. A read that begins later finds the new log.
    @Test
    void aSealedReadOvertakenBeforeItsGet_answersOldRecordsOnly() {
        var fixture = StreamsFixture.over(root);

        try (var storage = filled(fixture)) {
            fixture.getOverride = get -> () -> storage.restartAt(1L, some(LAST))
                                                      .onSuccess(_ -> appendFresh(storage, RECORDS))
                                                      .flatMap(_ -> get.get());

            var records = storage.read(0L, 10, 1_000).await().unwrap().records();

            assertThat(records).extracting(StoredRecord::offset).containsExactly(0L, 1L, 2L);
            assertThat(records).extracting(StoredRecord::epoch).containsOnly(OLD);
            assertExpired(storage, 0L);
        }
    }

    @Test
    void aSealedReadWhoseBlockIsGoneAfterTheRestart_findsTheCursorExpired() {
        var fixture = StreamsFixture.over(root);

        try (var storage = filled(fixture)) {
            fixture.getOverride = _ -> () -> storage.restartAt(START, some(LAST)).map(_ -> Option.none());

            assertExpired(storage, 0L);
        }
    }

    /// The form anchors had before they carried a low offset: such a partition opens as it did, and can be restarted.
    @Test
    void anAnchorOfTheFirstFormat_opensWithTheSameBounds_andCanBeRestarted() {
        var fixture = StreamsFixture.over(root);
        var storage = filled(fixture);
        var name = StreamNames.anchorName(UID, PARTITION).unwrap();
        var stored = fixture.instance().latestAnchor(name).await().unwrap().unwrap();
        var index = PartitionAnchorCodec.decode(stored.value()).unwrap().index();

        storage.close();
        fixture.instance().putReclaimAnchor(name, stored.version() + 1, IndexFixtures.encoded(index)).await().unwrap();

        try (var reopened = StreamsFixture.over(root).open()) {
            assertBounds(reopened, 0L, 3L, 5L);
            assertThat(offsetsFrom(reopened, 0L)).startsWith(0L);
            assertThat(reopened.restartAt(START, some(LAST)).await().unwrap()).isEqualTo(START);
        }

        assertUsableFrom(START, some(LAST));
    }

    // ---- steps
    private static AhsePartitionStorage filled(StreamsFixture fixture) {
        var storage = fixture.open();
        var writeSeq = 0L;

        for (var index = 0; index < RECORDS; index++) {
            writeSeq = storage.append(OLD, 1_000L + index, BlockFixtures.payloadOf(index, 4)).unwrap().writeSeq();
        }

        storage.sync(writeSeq).await().unwrap();
        storage.seal(2L, 2L).await().unwrap();
        return storage;
    }

    private void stopped(Stop stop) {
        var fixture = StreamsFixture.over(root);
        var storage = filled(fixture);

        stop.arrange(fixture);
        assertThat(storage.restartAt(START, some(LAST)).await().isFailure()).isTrue();
        storage.close();
        stop.afterClose(fixture);
    }

    /// Runs `action` before the `count`-th anchor write from now reaches the instance or its override.
    private static void onAnchor(StreamsFixture fixture, int count, Runnable action) {
        var target = fixture.anchorVersions.size() + count;

        fixture.beforeAnchor = () -> {
            if (fixture.anchorVersions.size() == target) {
                action.run();
            }
        };
    }

    private static void healed(StreamsFixture fixture) {
        fixture.beforeAnchor = () -> {};
        fixture.anchorOverride = null;
        fixture.deleteOverride = null;
        fixture.anchorAnswerLost = false;
    }

    private static long appendFresh(PartitionStorage storage, int count) {
        var writeSeq = 0L;

        for (var index = 0; index < count; index++) {
            writeSeq = storage.append(LAST, 9_000L, FRESH).unwrap().writeSeq();
        }

        return writeSeq;
    }

    /// The read is of offset 3, which the restarted log holds again when the scan or the epoch look runs: answered, it would mix the
    /// two logs.
    private void assertTailReadRefused(Seam seam) {
        try (var storage = filled(StreamsFixture.over(root))) {
            var entered = new AtomicBoolean();

            seam.set(storage, () -> {
                if (entered.compareAndSet(false, true)) {
                    storage.restartAt(1L, some(LAST)).await().unwrap();
                    storage.sync(appendFresh(storage, RECORDS)).await().unwrap();
                }
                return Result.unitResult();
            });

            assertThat(failureOf(storage.read(3L, 10, 1_000).await())).isInstanceOf(WalError.CutRaced.class);
            assertThat(offsetsFrom(storage, 3L)).containsExactly(3L, 4L, 5L);
        }
    }

    @FunctionalInterface
    private interface Seam {
        void set(AhsePartitionStorage storage, Supplier<Result<Unit>> probe);
    }

    // ---- observations
    /// Opens the partition as a new process, finds it empty at `start`, appends there, and finds that record after one more open.
    private void assertUsableFrom(long start, Option<OwnerEpoch> lastEpoch) {
        try (var reopened = StreamsFixture.over(root).open()) {
            assertStart(reopened, start, lastEpoch);

            for (var offset = 0L; offset < start; offset++) {
                assertExpired(reopened, offset);
            }

            var appended = reopened.append(LAST, 9_000L, FRESH).unwrap();

            assertThat(appended.offset()).isEqualTo(start);
            reopened.sync(appended.writeSeq()).await().unwrap();
        }

        try (var again = StreamsFixture.over(root).open()) {
            assertBounds(again, start, start, start + 1);

            var records = again.read(start, 10, 1_000).await().unwrap().records();

            assertThat(records).extracting(StoredRecord::offset).containsExactly(start);
            assertThat(records.getFirst().payload()).isEqualTo(FRESH);
            assertThat(records.getFirst().epoch()).isEqualTo(LAST);
        }
    }

    private static void assertStart(PartitionStorage storage, long start, Option<OwnerEpoch> lastEpoch) {
        assertBounds(storage, start, start, start);
        assertThat(storage.bounds().lastEpoch()).isEqualTo(lastEpoch);
        assertThat(offsetsFrom(storage, start)).isEmpty();
    }

    private static void assertBounds(PartitionStorage storage, long low, long sealed, long high) {
        var bounds = storage.bounds();

        assertThat(List.of(bounds.lowOffset(), bounds.sealedOffset(), bounds.durableOffset(), bounds.highOffset()))
            .containsExactly(low, sealed, high, high);
    }

    private static List<Long> offsetsFrom(PartitionStorage storage, long fromOffset) {
        return storage.read(fromOffset, 10, 1_000).await().unwrap().records().stream().map(StoredRecord::offset).toList();
    }

    private static void assertExpired(PartitionStorage storage, long offset) {
        assertThat(failureOf(storage.read(offset, 10, 1_000).await())).isInstanceOf(PartitionStorageError.CursorExpired.class);
    }

    private static void assertUnfinished(Result<?> result) {
        assertThat(failureOf(result)).isInstanceOf(PartitionStorageError.RestartUnfinished.class);
    }

    private static void assertClosed(AppendLog log) {
        assertThat(failureOf(log.replay(-1L, _ -> {}))).isEqualTo(WalError.General.WAL_CLOSED);
    }
}
