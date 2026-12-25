// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.stream.storage;

import java.io.IOException;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;
import java.util.stream.LongStream;
import java.util.zip.CRC32;

import org.pragmatica.aether.slice.stream.OwnerEpoch;
import org.pragmatica.aether.stream.storage.LogMark.CatchUpUnfinished;
import org.pragmatica.aether.stream.storage.LogMark.Unrecognized;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.utils.Causes;
import org.pragmatica.storage.AppendLog;
import org.pragmatica.storage.AppendLog.WalError;
import org.pragmatica.storage.StorageInstance;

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
import static org.junit.jupiter.api.Assertions.assertAll;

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
    /// The epoch of the committed start that orders the restarts here.
    private static final OwnerEpoch ORDERED_BY = epoch(9, 3);
    private static final Option<LogMark> MARKED = some(CatchUpUnfinished.catchUpUnfinished(ORDERED_BY));
    private static final byte[] FRESH = {42, 43};
    private static final Cause DOWN = Causes.cause("tier down");
    private static final int FRAME_HEADER_BYTES = 24;
    private static final int INDEX_ENTRY_BYTES = 20;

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

        /// Whether the anchor the next open finds says that the restart is unfinished.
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

        assertThat(storage.restartAt(START, some(LAST), ORDERED_BY).await().unwrap()).isEqualTo(START);
        storage.close();

        assertUsableFrom(START, some(LAST));
    }

    @Test
    void aReopenAfterAFullDiscard_isAnEmptyLogWithoutAnEpoch() {
        var storage = filled(StreamsFixture.over(root));

        assertThat(storage.restartAt(0L, none(), ORDERED_BY).await().unwrap()).isZero();
        storage.close();

        assertUsableFrom(0L, none());
    }

    @Test
    void theSealedBlocksAreDeletedBetweenTheTwoAnchors() {
        var fixture = StreamsFixture.over(root);

        try (var storage = filled(fixture)) {
            fixture.events.clear();

            storage.restartAt(START, some(LAST), ORDERED_BY).await().unwrap();

            assertThat(fixture.events).containsExactly("putReclaimAnchor", refOf(0L, 2L), "putReclaimAnchor");
        }
    }

    @Test
    void sealsAndReclaimsOfTheRestartedLog_surviveAReopen() {
        var storage = filled(StreamsFixture.over(root));

        storage.restartAt(START, some(LAST), ORDERED_BY).await().unwrap();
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

        assertThat(opened.isFailure()).isTrue();
        assertClosed(failing.log());

        assertUsableFrom(START, some(LAST));
    }

    /// The restart stops with the sealed block still referenced; the open that finishes it drops the reference. The second storage is
    /// opened on the same instance, so that it sees the same references.
    @Test
    void anOpenAfterARestartThatCouldNotDeleteABlock_leavesNoReferenceToIt() {
        var fixture = StreamsFixture.over(root);
        var storage = filled(fixture);
        var refName = StreamNames.blockRefName(UID, PARTITION, 0L, 2L);

        Stop.BLOCK_DELETE_FAILED.arrange(fixture);
        assertThat(storage.restartAt(START, some(LAST), ORDERED_BY).await().isFailure()).isTrue();
        storage.close();
        assertThat(fixture.instance().resolveRef(refName).isPresent()).as("referenced after the stop").isTrue();

        fixture.deleteOverride = null;
        fixture.open().close();

        assertThat(fixture.instance().resolveRef(refName).isPresent()).as("referenced after the next open").isFalse();
    }

    @Test
    void aFirstAnchorNeverWritten_leavesTheOldLog() {
        var fixture = StreamsFixture.over(root);
        var storage = filled(fixture);

        fixture.anchorOverride = DOWN::promise;
        assertThat(storage.restartAt(START, some(LAST), ORDERED_BY).await().isFailure()).isTrue();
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
            assertThat(storage.restartAt(START, some(LAST), ORDERED_BY).await().isFailure()).isTrue();

            assertUnfinished(storage.append(OLD, 1L, FRESH));
            assertUnfinished(storage.read(0L, 10, 1_000).await());
            assertUnfinished(storage.read(3L, 10, 1_000).await());
            assertUnfinished(storage.seal(4L, 4L).await());
            assertUnfinished(storage.truncateFrom(3L).await());
            assertUnfinished(storage.reclaimBefore(3L).await());

            healed(fixture);
            assertThat(storage.restartAt(START, some(LAST), ORDERED_BY).await().unwrap()).isEqualTo(START);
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

        var restart = storage.restartAt(START, some(LAST), ORDERED_BY);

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
        storage.restartAt(START, some(LAST), ORDERED_BY).await();

        assertClosed(fixture.log());
        assertUsableFrom(START, some(LAST));
    }

    /// close() called while the restart is inside its open of the log: it returns only after that open, and the log is closed.
    @Test
    void aCloseDuringTheReopenOfTheLog_waitsForIt_andClosesThatLog() {
        var real = StreamsFixture.over(root).instance();
        var opens = new AtomicInteger();
        var closeReturnedInside = new AtomicBoolean();
        var target = new AtomicReference<AhsePartitionStorage>();
        var last = new AtomicReference<AppendLog>();
        var instance = (StorageInstance) Proxy.newProxyInstance(StorageInstance.class.getClassLoader(),
                                                                new Class<?>[]{StorageInstance.class},
                                                                (_, method, args) -> {
            var restartOpen = method.getName().equals("openLog") && opens.incrementAndGet() == 2;

            if (restartOpen) {
                var closer = Thread.ofPlatform().start(() -> target.get().close());

                closer.join(500L);
                closeReturnedInside.set(!closer.isAlive());
            }

            try {
                var result = method.invoke(real, args);

                if (restartOpen) {
                    ((Result<?>) result).onSuccess(log -> last.set((AppendLog) log));
                }
                return result;
            } catch (InvocationTargetException e) {
                throw e.getCause();
            }
        });
        var storage = filled(AhsePartitionStorage.open(instance, UID, PARTITION).await().unwrap());

        target.set(storage);
        storage.restartAt(START, some(LAST), ORDERED_BY).await();

        assertThat(opens.get()).isEqualTo(2);
        assertThat(closeReturnedInside.get()).as("close returned before the restart opened the log").isFalse();
        assertClosed(last.get());
    }

    // ---- the mark
    /// Wherever a restart stops, the storage it failed on says that the log is marked, and so does every later opening.
    @ParameterizedTest
    @EnumSource
    void aStoppedRestart_isMarked_andStaysMarkedAcrossReopens(Stop stop) {
        var fixture = StreamsFixture.over(root);

        try (var storage = filled(fixture)) {
            stop.arrange(fixture);
            assertThat(storage.restartAt(START, some(LAST), ORDERED_BY).await().isFailure()).isTrue();
            assertThat(storage.mark()).as("on the failed storage").isEqualTo(MARKED);
        }
        stop.afterClose(fixture);

        assertMarkAfterReopen("the first open", MARKED);
        assertMarkAfterReopen("the second open", MARKED);
    }

    /// A seal and a reclaim write the anchor anew: neither drops the mark.
    @Test
    void aSealAndAReclaim_keepTheMark() {
        restarted();

        try (var storage = StreamsFixture.over(root).open()) {
            storage.sync(appendFresh(storage, 2)).await().unwrap();
            storage.seal(START, START).await().unwrap();
            storage.seal(START + 1, START + 1).await().unwrap();
            assertThat(storage.mark()).as("after a seal").isEqualTo(MARKED);
        }
        assertMarkAfterReopen("after a seal", MARKED);

        try (var storage = StreamsFixture.over(root).open()) {
            assertThat(storage.reclaimBefore(START + 2).await().unwrap()).isEqualTo(START + 1);
            assertThat(storage.mark()).as("after a reclaim").isEqualTo(MARKED);
        }
        assertMarkAfterReopen("after a reclaim", MARKED);
    }

    @Test
    void aFinishedCatchUp_removesTheMark_acrossReopens_andKeepsTheRecords() {
        restarted();

        try (var storage = StreamsFixture.over(root).open()) {
            storage.sync(appendFresh(storage, 2)).await().unwrap();
            storage.catchUpFinished().await().unwrap();
        }
        assertMarkAfterReopen("the first open", none());
        assertMarkAfterReopen("the second open", none());

        try (var storage = StreamsFixture.over(root).open()) {
            assertThat(offsetsFrom(storage, START)).containsExactly(START, START + 1);
        }
    }

    @Test
    void aRemovalThatWasNotWritten_leavesTheMark() {
        restarted();

        var fixture = StreamsFixture.over(root);

        try (var storage = fixture.open()) {
            fixture.anchorOverride = DOWN::promise;
            assertThat(storage.catchUpFinished().await().isFailure()).isTrue();
            assertThat(storage.mark()).isEqualTo(MARKED);
        }
        assertMarkAfterReopen("after the failure", MARKED);
    }

    /// The removal reached the disk and its answer was lost: the storage still says marked, and its next anchor write says it again.
    @Test
    void aRemovalWhoseAnswerWasLost_isTakenBackByTheNextAnchorWrite() {
        restarted();

        var fixture = StreamsFixture.over(root);

        try (var storage = fixture.open()) {
            storage.sync(appendFresh(storage, 2)).await().unwrap();
            fixture.anchorAnswerLost = true;
            assertThat(storage.catchUpFinished().await().isFailure()).isTrue();
            assertThat(storage.mark()).isEqualTo(MARKED);

            healed(fixture);
            storage.seal(START + 1, START + 1).await().unwrap();
            assertThat(fixture.anchorVersions).doesNotHaveDuplicates().isSorted();
        }
        assertMarkAfterReopen("after the seal", MARKED);
    }

    @Test
    void anUnfinishedRestart_refusesToFinishItsCatchUp() {
        var fixture = StreamsFixture.over(root);

        try (var storage = filled(fixture)) {
            fixture.anchorAnswerLost = true;
            assertThat(storage.restartAt(START, some(LAST), ORDERED_BY).await().isFailure()).isTrue();
            healed(fixture);

            assertUnfinished(storage.catchUpFinished().await());
            assertThat(storage.mark()).isEqualTo(MARKED);
        }
    }

    /// A mark of a later build: the log is marked, the mark outlives what this build writes, and only a restart replaces it.
    @Test
    void aMarkThisBuildDoesNotKnow_isKept_andOnlyARestartReplacesIt() {
        var unknown = Option.<LogMark> some(Unrecognized.unrecognized(new byte[]{2, 1, 5}));

        writeAnchorAfterRestart(PartitionAnchor.Settled.settled(AnchorBlockIndex.empty(), START, unknown));

        try (var storage = StreamsFixture.over(root).open()) {
            assertThat(storage.mark()).isEqualTo(unknown);
            assertThat(failureOf(storage.catchUpFinished().await())).isInstanceOf(PartitionStorageError.MarkUnrecognized.class);

            storage.sync(appendFresh(storage, 2)).await().unwrap();
            storage.seal(START + 1, START + 1).await().unwrap();
        }
        assertMarkAfterReopen("after a seal", unknown);

        try (var storage = StreamsFixture.over(root).open()) {
            storage.restartAt(START, some(LAST), ORDERED_BY).await().unwrap();
            assertThat(storage.mark()).isEqualTo(MARKED);
        }
        assertMarkAfterReopen("after a restart", MARKED);
    }

    // ---- the anchor an open writes
    /// The open that finishes a restart writes the order again and then the end of the restart, both above the anchor it found.
    @Test
    void theOpenThatFinishesARestart_takesTheNextTwoAnchorVersions() {
        assertOpenWritesTheNextVersions(Stop.FIRST_ANCHOR_WRITTEN, 2);
    }

    /// So does the open that finds a finished restart and no block: the anchor it found may be on some tiers only.
    @Test
    void theOpenAfterAFinishedRestart_writesTheAnchorAgain_atTheNextVersion() {
        assertOpenWritesTheNextVersions(Stop.SECOND_ANCHOR_WRITTEN, 1);
    }

    @Test
    void anOpenThatFindsASealedBlock_orNoAnchor_writesNoAnchor() {
        var first = StreamsFixture.over(root);

        first.open().close();
        assertThat(first.anchorVersions).as("no anchor").isEmpty();

        filled(first).close();

        var second = StreamsFixture.over(root);

        second.open().close();
        assertThat(second.anchorVersions).as("an anchor that names a block").isEmpty();
    }

    // ---- close and the block deletes
    /// The next storage seals the same offsets, so its blocks have the names the old restart was about to delete.
    @Test
    void aCloseDuringTheBlockDeletesOfARestart_startsNoFurtherDelete_andTheNextStorageKeepsItsBlock() {
        var fixture = StreamsFixture.over(root);
        var storage = filled(fixture);
        var eventsAtReturn = new AtomicInteger();

        storage.seal(4L, 4L).await().unwrap();
        fixture.beforeDelete = () -> {
            fixture.beforeDelete = () -> {};
            storage.close();

            var next = fixture.open();

            next.sync(appendFresh(next, RECORDS)).await().unwrap();
            next.seal(2L, 2L).await().unwrap();
            next.seal(4L, 4L).await().unwrap();
            next.close();
            eventsAtReturn.set(fixture.events.size());
        };

        var restarted = storage.restartAt(0L, none(), ORDERED_BY).await();

        assertAll(() -> assertThat(eventsAtReturn.get()).as("the hook ran").isPositive(),
                  () -> assertThat(failureOf(restarted).message()).contains("is closed"),
                  () -> assertThat(fixture.events.subList(eventsAtReturn.get(), fixture.events.size())).as("events after the close")
                                                                                                      .isEmpty(),
                  () -> assertThat(fixture.instance()
                                          .resolveRef(StreamNames.blockRefName(UID, PARTITION, 3L, 4L))
                                          .isPresent()).as("the next storage's block 3-4 is still referenced").isTrue());
    }

    /// The reclaim drops blocks 0-2 and 3-3; the last block always stays.
    @Test
    void aCloseDuringTheBlockDeletesOfAReclaim_startsNoFurtherDelete() {
        var fixture = StreamsFixture.over(root);
        var storage = filled(fixture);

        storage.seal(3L, 3L).await().unwrap();
        storage.seal(4L, 4L).await().unwrap();
        fixture.events.clear();
        fixture.beforeDelete = storage::close;

        assertThat(failureOf(storage.reclaimBefore(5L).await()).message()).contains("is closed");
        assertThat(fixture.events).containsExactly("putReclaimAnchor", refOf(0L, 2L));
    }

    // ---- damage in the old log
    /// The control of the next test: open leaves damage below its tail-index hint in place.
    @Test
    void aLogWithADamagedRecord_opensAndTakesAppends_withoutARestart() throws IOException {
        damaged().close();

        try (var reopened = StreamsFixture.over(root).open()) {
            assertThat(reopened.bounds().highOffset()).isEqualTo(64L);
            reopened.sync(appendAs(OLD, reopened, 1)).await().unwrap();
        }
    }

    @Test
    void aLogWithADamagedRecord_canBeRestarted_andOpenedAfterwards() throws IOException {
        var storage = damaged();
        var first = storage.restartAt(START, some(LAST), ORDERED_BY).await();
        var second = storage.restartAt(START, some(LAST), ORDERED_BY).await();

        storage.close();

        assertAll(() -> assertThat(first).as("restart").isEqualTo(Result.success(START)),
                  () -> assertThat(second).as("second restart").isEqualTo(Result.success(START)),
                  () -> assertUsableFrom(START, some(LAST)));
    }

    /// The restart stops after its first anchor, so it is the open that empties the damaged log.
    @Test
    void aRestartOfADamagedLogThatStopped_isFinishedByTheNextOpen() throws IOException {
        damaged().close();
        var fixture = StreamsFixture.over(root);
        var storage = fixture.open();

        fixture.anchorAnswerLost = true;
        assertThat(storage.restartAt(START, some(LAST), ORDERED_BY).await().isFailure()).isTrue();
        storage.close();

        assertUsableFrom(START, some(LAST));
    }

    /// The counter-pin: only a restart gives up a damaged log. A cut to 0 is refused and every byte stays.
    @Test
    void aLogWithADamagedRecord_refusesACutToZero_andKeepsItsFile() throws IOException {
        var storage = damaged();
        var log = largestFile(root.resolve("logs"));
        var before = Files.readAllBytes(log);
        var cut = storage.truncateFrom(0L).await();
        var high = storage.bounds().highOffset();

        storage.close();

        assertAll(() -> assertThat(cut.isFailure()).as("cut=%s", cut).isTrue(),
                  () -> cut.onFailure(cause -> assertThat(cause).isInstanceOf(WalError.LogDamaged.class)),
                  () -> assertThat(high).isEqualTo(64L),
                  () -> assertThat(Files.readAllBytes(log).length).isEqualTo(before.length),
                  () -> assertThat(Arrays.equals(Files.readAllBytes(log), before)).as("file unchanged").isTrue());
    }

    @Test
    void aDamagedLog_keepsEveryByte_acrossAReopenAndAnAppend() throws IOException {
        damaged().close();
        var log = largestFile(root.resolve("logs"));
        var before = Files.readAllBytes(log);

        try (var reopened = StreamsFixture.over(root).open()) {
            assertThat(Arrays.equals(Files.readAllBytes(log), before)).as("unchanged by the open").isTrue();
            reopened.sync(appendAs(OLD, reopened, 1)).await().unwrap();
            assertThat(answeredOffsets(reopened, 64L, 1)).containsExactly(64L);
        }

        var after = Files.readAllBytes(log);

        assertThat(after.length).isGreaterThan(before.length);
        assertThat(Arrays.equals(after, 0, before.length, before, 0, before.length)).as("old bytes unchanged").isTrue();
    }

    @Test
    void aReadBelowTheDamage_answers() throws IOException {
        try (var storage = damaged()) {
            assertThat(answeredOffsets(storage, 0L, 1)).containsExactly(0L);
        }
    }

    @Test
    void aReadAboveTheDamage_answers_upToTheEndOfTheLog() throws IOException {
        try (var storage = damaged()) {
            assertAll(() -> assertThat(answeredOffsets(storage, 2L, 1)).as("next to the damage").containsExactly(2L),
                      () -> assertThat(answeredOffsets(storage, 40L, 3)).as("in the middle").containsExactly(40L, 41L, 42L),
                      () -> assertThat(answeredOffsets(storage, 62L, 10)).as("last records").containsExactly(62L, 63L),
                      () -> assertThat(answeredOffsets(storage, 64L, 10)).as("end of the log").isEmpty());
        }
    }

    /// A read that begins on the damage, and one that begins below it and does not end before it.
    @Test
    void aReadThatMeetsTheDamage_failsTyped_andIsNoShorterAnswer() throws IOException {
        try (var storage = damaged()) {
            assertAll(() -> assertUnreadable(storage, 1L, 1), () -> assertUnreadable(storage, 0L, 2));
        }
    }

    /// The log was not reopened and no index entry lies above the damage: only what the log has appended tells the damage from its end.
    @Test
    void aReadOfDamageInALogThatWasNotReopened_failsTyped_andIsNoShorterAnswer() throws IOException {
        try (var storage = StreamsFixture.over(root).open()) {
            storage.sync(appendAs(OLD, storage, RECORDS)).await().unwrap();
            damageLastByteOfRecord(2);

            assertAll(() -> assertUnreadable(storage, 0L, 10),
                      () -> assertUnreadable(storage, 2L, 10),
                      () -> assertUnreadable(storage, 3L, 10),
                      () -> assertUnreadable(storage, 4L, 10),
                      () -> assertThat(answeredOffsets(storage, 0L, 2)).as("below the damage").containsExactly(0L, 1L));
        }
    }

    /// Records of 1 KiB, so an index entry names only every 63rd record: from the damage up to the next entry nothing says where a
    /// record begins.
    @Test
    void theRecordsBetweenTheDamageAndTheNextIndexEntry_failTyped() throws IOException {
        try (var storage = damaged(300, 1024)) {
            assertAll(() -> assertUnreadable(storage, 2L, 1),
                      () -> assertUnreadable(storage, 62L, 1),
                      () -> assertThat(answeredOffsets(storage, 63L, 1)).as("at the entry").containsExactly(63L),
                      () -> assertThat(answeredOffsets(storage, 100L, 2)).as("above the entry").containsExactly(100L, 101L));
        }
    }

    /// The entry of record 40 names the position of record 41, and the entry of record 50 is damaged itself.
    @Test
    void aStaleOrDamagedIndexEntry_isSkippedToTheNextOne() throws IOException {
        try (var storage = damaged()) {
            overwriteIndexEntry(40, indexEntry(40L, 41L * (FRAME_HEADER_BYTES + 256 * 1024)));
            overwriteIndexEntry(50, new byte[INDEX_ENTRY_BYTES]);

            assertAll(() -> assertThat(answeredOffsets(storage, 40L, 2)).as("stale entry").containsExactly(40L, 41L),
                      () -> assertThat(answeredOffsets(storage, 50L, 2)).as("damaged entry").containsExactly(50L, 51L));
        }
    }

    /// The seal's records include the damaged one: it fails with the log's own error before anything is stored.
    @Test
    void aSealAcrossTheDamage_failsAsLogDamaged_andChangesNothing() throws IOException {
        try (var storage = damaged()) {
            var file = largestFile(root.resolve("logs"));
            var bytes = Files.readAllBytes(file);
            var bounds = storage.bounds();

            var sealed = storage.seal(10L, 10L).await();

            assertAll(() -> assertThat(failureOf(sealed)).isInstanceOf(WalError.LogDamaged.class),
                      () -> assertThat(storage.bounds()).isEqualTo(bounds),
                      () -> assertThat(Arrays.equals(Files.readAllBytes(file), bytes)).as("the log's bytes").isTrue(),
                      () -> assertThat(answeredOffsets(storage, 2L, 2)).containsExactly(2L, 3L));
        }
    }

    /// The seal ends below the damage: the block and its anchor are written, then the compaction of the log meets the damage. The seal
    /// answers with that error although the block is published; the log is not rewritten.
    @Test
    void aSealBelowTheDamage_publishesTheBlock_failsAsLogDamaged_andKeepsTheLog() throws IOException {
        try (var storage = damaged()) {
            var file = largestFile(root.resolve("logs"));
            var bytes = Files.readAllBytes(file);

            var sealed = storage.seal(0L, 0L).await();

            assertAll(() -> assertThat(failureOf(sealed)).isInstanceOf(WalError.LogDamaged.class),
                      () -> assertThat(storage.bounds().sealedOffset()).as("past record 0").isEqualTo(1L),
                      () -> assertThat(Arrays.equals(Files.readAllBytes(file), bytes)).as("the log's bytes").isTrue(),
                      () -> assertThat(answeredOffsets(storage, 0L, 1)).containsExactly(0L),
                      () -> assertThat(answeredOffsets(storage, 2L, 2)).containsExactly(2L, 3L));
        }
    }

    /// 300 records of 1 KiB are not due for compaction, so the seal of record 0 does not meet the damage in record 1 and succeeds.
    /// Across reopens the sealed record, every record from the next index entry (63) on and every new append read once at their offset.
    @Test
    void aSealBelowTheDamageOfALogNotDueForCompaction_losesAndDuplicatesNothing() throws IOException {
        try (var storage = damaged(300, 1024)) {
            storage.seal(0L, 0L).await().unwrap();

            assertThat(failureOf(storage.seal(0L, 0L).await())).as("repeated").isInstanceOf(PartitionStorageError.NothingToSeal.class);
            assertThat(failureOf(storage.seal(63L, 63L).await())).as("across").isInstanceOf(WalError.LogDamaged.class);
            storage.sync(appendAs(OLD, storage, 1)).await().unwrap();
            assertSealedBelowTheDamage(storage, 301L);
        }

        try (var storage = StreamsFixture.over(root).open()) {
            assertSealedBelowTheDamage(storage, 301L);
            storage.sync(appendAs(OLD, storage, 1)).await().unwrap();
            assertSealedBelowTheDamage(storage, 302L);
            assertThat(failureOf(storage.truncateFrom(64L).await())).as("cut").isInstanceOf(WalError.LogDamaged.class);
            assertThat(storage.reclaimBefore(1L).await().unwrap()).as("the last block stays").isZero();
        }

        try (var storage = StreamsFixture.over(root).open()) {
            assertSealedBelowTheDamage(storage, 302L);
            assertThat(storage.restartAt(500L, some(LAST), ORDERED_BY).await().unwrap()).isEqualTo(500L);
        }

        try (var storage = StreamsFixture.over(root).open()) {
            assertThat(storage.bounds().highOffset()).isEqualTo(500L);
            assertThat(storage.mark()).isEqualTo(MARKED);
        }
    }

    @Test
    void aTailReadOvertakenBeforeItsScan_isRefused() {
        assertTailReadRefused(AhsePartitionStorage::tailWindowProbe);
    }

    @Test
    void aTailReadOvertakenBetweenItsScanAndTheEpochs_isRefused() {
        assertTailReadRefused(AhsePartitionStorage::epochWindowProbe);
    }

    /// A tail read whose scan is over when a restart has begun and not ended is refused.
    @Test
    void aTailReadOvertakenByARunningRestart_isRefused() {
        var fixture = StreamsFixture.over(root);

        try (var storage = filled(fixture)) {
            var began = Promise.<Unit> promise();
            var held = Promise.<Unit> promise();
            var entered = new AtomicBoolean();
            var restart = new AtomicReference<Promise<Long>>();

            storage.epochWindowProbe(() -> {
                if (entered.compareAndSet(false, true)) {
                    fixture.anchorOverride = () -> {
                        began.succeed(Unit.unit());
                        return held;
                    };
                    restart.set(storage.restartAt(START, some(LAST), ORDERED_BY));
                    began.await().unwrap();
                }
                return Result.unitResult();
            });

            var read = storage.read(3L, 10, 1_000).await();

            fixture.anchorOverride = null;
            held.succeed(Unit.unit());
            restart.get().await().unwrap();
            assertThat(failureOf(read)).isInstanceOf(WalError.CutRaced.class);
        }
    }

    /// A block is found by its content, so a read that began before the restart is answered as of its beginning: old records under
    /// their old epoch, none of the new ones that hold offsets 1 and 2 by then. A read that begins later finds the new log.
    @Test
    void aSealedReadOvertakenBeforeItsGet_answersOldRecordsOnly() {
        var fixture = StreamsFixture.over(root);

        try (var storage = filled(fixture)) {
            fixture.getOverride = get -> () -> storage.restartAt(1L, some(LAST), ORDERED_BY)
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
            fixture.getOverride = _ -> () -> storage.restartAt(START, some(LAST), ORDERED_BY).map(_ -> Option.none());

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
            assertThat(reopened.restartAt(START, some(LAST), ORDERED_BY).await().unwrap()).isEqualTo(START);
        }

        assertUsableFrom(START, some(LAST));
    }

    // ---- steps
    private static AhsePartitionStorage filled(StreamsFixture fixture) {
        return filled(fixture.open());
    }

    private static AhsePartitionStorage filled(AhsePartitionStorage storage) {
        var writeSeq = 0L;

        for (var index = 0; index < RECORDS; index++) {
            writeSeq = storage.append(OLD, 1_000L + index, BlockFixtures.payloadOf(index, 4)).unwrap().writeSeq();
        }

        storage.sync(writeSeq).await().unwrap();
        storage.seal(2L, 2L).await().unwrap();
        return storage;
    }

    /// 64 synced records of 256 KiB, reopened, with bytes changed inside record 1.
    private AhsePartitionStorage damaged() throws IOException {
        return damaged(64, 256 * 1024);
    }

    /// `records` synced records of `payloadBytes`, reopened, with bytes changed inside record 1.
    private AhsePartitionStorage damaged(int records, int payloadBytes) throws IOException {
        try (var storage = StreamsFixture.over(root).open()) {
            var writeSeq = 0L;

            for (var index = 0; index < records; index++) {
                writeSeq = storage.append(OLD, 1L, new byte[payloadBytes]).unwrap().writeSeq();
            }
            storage.sync(writeSeq).await().unwrap();
        }

        try (var channel = FileChannel.open(largestFile(root.resolve("logs")), StandardOpenOption.WRITE)) {
            channel.write(ByteBuffer.wrap(new byte[]{1, 2, 3}), payloadBytes + 1000L);
        }

        return StreamsFixture.over(root).open();
    }

    /// Changes the last payload byte of record `index` in a log of [#FRESH] records.
    private void damageLastByteOfRecord(int index) throws IOException {
        try (var channel = FileChannel.open(largestFile(root.resolve("logs")), StandardOpenOption.WRITE)) {
            channel.write(ByteBuffer.wrap(new byte[]{99}), (index + 1L) * (FRAME_HEADER_BYTES + FRESH.length) - 1);
        }
    }

    /// Record 0 sealed, records 1 to 62 behind the damage, and one record at each offset from 63 up to `highOffset`.
    private static void assertSealedBelowTheDamage(PartitionStorage storage, long highOffset) {
        assertThat(storage.bounds().sealedOffset()).isEqualTo(1L);
        assertThat(storage.bounds().highOffset()).isEqualTo(highOffset);
        assertThat(answeredOffsets(storage, 0L, 1)).containsExactly(0L);
        assertUnreadable(storage, 1L, 1);
        assertThat(answeredOffsets(storage, 63L, Integer.MAX_VALUE)).containsExactlyElementsOf(LongStream.range(63L, highOffset)
                                                                                                        .boxed()
                                                                                                        .toList());
    }

    private static List<Long> answeredOffsets(PartitionStorage storage, long fromOffset, int maxRecords) {
        return storage.read(fromOffset, maxRecords, Integer.MAX_VALUE)
                      .await()
                      .unwrap()
                      .records()
                      .stream()
                      .map(StoredRecord::offset)
                      .toList();
    }

    private static void assertUnreadable(PartitionStorage storage, long fromOffset, int maxRecords) {
        var cause = failureOf(storage.read(fromOffset, maxRecords, Integer.MAX_VALUE).await());

        assertThat(cause).isInstanceOfSatisfying(PartitionStorageError.LogUnreadable.class, unreadable -> {
            assertThat(unreadable.streamUid()).isEqualTo(StreamNames.uidText(UID));
            assertThat(unreadable.partition()).isEqualTo(PARTITION);
            assertThat(unreadable.fromOffset()).isEqualTo(fromOffset);
            assertThat(unreadable.origin()).isInstanceOf(WalError.LogDamaged.class);
        });
    }

    /// An index entry as the log writes it: offset, file position and the CRC of both.
    private static byte[] indexEntry(long offset, long filePos) {
        var entry = ByteBuffer.allocate(INDEX_ENTRY_BYTES).putLong(offset).putLong(filePos);
        var crc = new CRC32();

        crc.update(entry.array(), 0, 2 * Long.BYTES);

        return entry.putInt((int) crc.getValue()).array();
    }

    private void overwriteIndexEntry(int slot, byte[] entry) throws IOException {
        try (var files = Files.walk(root.resolve("logs"));
             var channel = FileChannel.open(files.filter(path -> path.toString().endsWith(".idx")).findFirst().orElseThrow(),
                                            StandardOpenOption.WRITE)) {
            channel.write(ByteBuffer.wrap(entry), (long) slot * INDEX_ENTRY_BYTES);
        }
    }

    private static Path largestFile(Path directory) throws IOException {
        try (var files = Files.walk(directory)) {
            return files.filter(Files::isRegularFile).max(Comparator.comparingLong(path -> path.toFile().length())).orElseThrow();
        }
    }

    private StreamsFixture stopped(Stop stop) {
        var fixture = StreamsFixture.over(root);
        var storage = filled(fixture);

        stop.arrange(fixture);
        assertThat(storage.restartAt(START, some(LAST), ORDERED_BY).await().isFailure()).isTrue();
        storage.close();
        stop.afterClose(fixture);
        return fixture;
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

    private StreamsFixture restarted() {
        var fixture = StreamsFixture.over(root);

        try (var storage = filled(fixture)) {
            storage.restartAt(START, some(LAST), ORDERED_BY).await().unwrap();
        }
        return fixture;
    }

    private void writeAnchorAfterRestart(PartitionAnchor anchor) {
        var fixture = restarted();

        StreamNames.anchorName(UID, PARTITION)
                   .async()
                   .flatMap(name -> fixture.instance()
                                           .putReclaimAnchor(name,
                                                             fixture.anchorVersions.getLast() + 1,
                                                             PartitionAnchorCodec.encode(anchor).unwrap()))
                   .await()
                   .unwrap();
    }

    private void assertMarkAfterReopen(String when, Option<LogMark> expected) {
        try (var storage = StreamsFixture.over(root).open()) {
            assertThat(storage.mark()).as(when).isEqualTo(expected);
        }
    }

    private static void healed(StreamsFixture fixture) {
        fixture.beforeAnchor = () -> {};
        fixture.anchorOverride = null;
        fixture.deleteOverride = null;
        fixture.anchorAnswerLost = false;
    }

    private static long appendFresh(PartitionStorage storage, int count) {
        return appendAs(LAST, storage, count);
    }

    private static long appendAs(OwnerEpoch epoch, PartitionStorage storage, int count) {
        var writeSeq = 0L;

        for (var index = 0; index < count; index++) {
            writeSeq = storage.append(epoch, 9_000L, FRESH).unwrap().writeSeq();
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
                    storage.restartAt(1L, some(LAST), ORDERED_BY).await().unwrap();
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
    private void assertOpenWritesTheNextVersions(Stop stop, int count) {
        var found = stopped(stop).anchorVersions.getLast();
        var next = StreamsFixture.over(root);

        next.open().close();
        assertThat(next.anchorVersions).containsExactlyElementsOf(LongStream.rangeClosed(found + 1, found + count).boxed().toList());
    }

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
