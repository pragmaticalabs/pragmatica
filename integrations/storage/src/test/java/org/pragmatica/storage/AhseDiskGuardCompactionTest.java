package org.pragmatica.storage;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.IntStream;

import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Functions.Fn0;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.io.CoreError;
import org.pragmatica.lang.io.TimeSpan;
import org.pragmatica.testlogging.SourceWalk;

import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.pragmatica.lang.Unit.unit;
import static org.pragmatica.lang.io.TimeSpan.timeSpan;
import static org.pragmatica.storage.AhseDiskGuardTest.ANCHOR;
import static org.pragmatica.storage.AhseDiskGuardTest.BLOCK;
import static org.pragmatica.storage.AhseDiskGuardTest.CRITICAL;
import static org.pragmatica.storage.AhseDiskGuardTest.HARD_FLOOR;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.fail;


/// #4212: a log is compacted on a volume short of space, in the room above one seal, and never takes that seal's
/// room. The volume is simulated by what the logs really hold: its usable space is the room the test gives it minus the size of
/// every file under the test's directory, so a compaction frees space here only by freeing it on disk.
class AhseDiskGuardCompactionTest {
    private static final int RECORDS = 10;
    private static final int PAYLOAD = 176;
    private static final long FRAME = 24L + PAYLOAD;  // u32 len, u64 offset, u64 timestamp, u32 crc, payload
    private static final long SEALED = 7;
    private static final long SUFFIX = (RECORDS - 1 - SEALED) * FRAME;
    private static final int MIB = 1 << 20;
    private static final TimeSpan SHORT = timeSpan(100).millis();
    private static final TimeSpan LIMIT = timeSpan(10).seconds();
    private static final AppendLog.EpochOrder ORDER = (later, earlier) -> later.token().compareTo(earlier.token()) > 0;

    @TempDir
    Path dir;

    private final AtomicLong room = new AtomicLong();
    private final AtomicLong nanos = new AtomicLong();

    private long used() {
        return Result.lift(() -> SourceWalk.files(dir)
                                           .stream()
                                           .mapToLong(AhseDiskGuardCompactionTest::sizeOf)
                                           .sum())
                     .unwrap();
    }

    private static long sizeOf(Path file) {
        return Result.lift(() -> Files.size(file)).unwrap();
    }

    /// The guard of the test's volume, whose usable space is `usable` now.
    private AhseDiskGuard guardAt(long usable) {
        room.set(used() + usable);

        return newGuard();
    }

    private AhseDiskGuard newGuard() {
        return newGuard(CRITICAL, BLOCK);
    }

    private AhseDiskGuard newGuard(long critical, long maxBlockBytes) {
        return newGuard(() -> Result.success(room.get() - used()), critical, maxBlockBytes);
    }

    private AhseDiskGuard newGuard(Fn0<Result<Long>> reading) {
        return newGuard(reading, CRITICAL, BLOCK);
    }

    private AhseDiskGuard newGuard(Fn0<Result<Long>> reading, long critical, long maxBlockBytes) {
        return AhseDiskGuard.ahseDiskGuard(reading,
                                           nanos::get,
                                           AhseDiskGuard.Watermarks.watermarks(critical * 2, critical, HARD_FLOOR).unwrap(),
                                           maxBlockBytes,
                                           ANCHOR,
                                           (_, _) -> unit())
                            .unwrap();
    }

    /// Another program frees `bytes`; the next reading sees it.
    private void freeElsewhere(long bytes) {
        room.addAndGet(bytes);
        nanos.addAndGet(AhseDiskGuard.REFRESH_NANOS);
    }

    /// Another program takes or frees what makes the usable space `usable`; the next reading sees it.
    private void setUsable(long usable) {
        freeElsewhere(usable - (room.get() - used()));
    }

    /// Records 0 to 9 of one frame size, sealed through 7.
    private AppendLog sealedLog(String name) {
        var wal = AppendLog.open(dir.resolve(name)).unwrap();

        IntStream.range(0, RECORDS).forEach(i -> append(wal, i));
        wal.markSealed(SEALED);

        return wal;
    }

    /// [#sealedLog] sealed through its last record.
    private AppendLog logSealedInFull(String name) {
        var wal = sealedLog(name);

        wal.markSealed(RECORDS - 1);

        return wal;
    }

    private static void append(AppendLog wal, long offset) {
        wal.append(offset, new byte[PAYLOAD], 1L).await().onFailure(cause -> fail(cause.message()));
    }

    private static Cause failureOf(Result<?> result) {
        return result.fold(cause -> cause, _ -> fail("expected a refusal"));
    }

    private static void assertRefusedForSpace(Result<?> result) {
        assertThat(failureOf(result)).isInstanceOf(StorageError.StorageFull.class);
    }

    private static void assertDone(Result<?> result) {
        result.onFailure(cause -> fail(cause.message()));
    }

    private static AppendLog.EpochKey key(String token) {
        return AppendLog.EpochKey.epochKey(token).unwrap();
    }

    @Nested
    class Compaction {
        /// Must-fail (i): below critical an append is refused, and a truncate of the same small log compacts it, down to the
        /// records above the seal. The append is then admitted with no new second on the clock: the turn read the volume again.
        @Test
        void truncate_belowCritical_compactsASmallLogAndTheRefusedAppendIsAdmitted() {
            var wal = sealedLog("a.wal").withDiskGuard(guardAt(CRITICAL - 1));

            assertRefusedForSpace(wal.write(RECORDS, new byte[PAYLOAD], 1L));
            assertDone(wal.truncate(SEALED));
            assertThat(sizeOf(dir.resolve("a.wal"))).isEqualTo(SUFFIX);
            append(wal, RECORDS);
            wal.close();
        }

        /// A few bytes above the critical watermark an append is refused as well, so a small log is compacted there too, and the
        /// append is then admitted.
        @Test
        void truncate_aFewBytesAboveCritical_compactsASmallLogAndTheRefusedAppendIsAdmitted() {
            var wal = sealedLog("a.wal").withDiskGuard(guardAt(CRITICAL + 10));

            assertRefusedForSpace(wal.write(RECORDS, new byte[PAYLOAD], 1L));
            assertDone(wal.truncate(SEALED));
            assertThat(sizeOf(dir.resolve("a.wal"))).isEqualTo(SUFFIX);
            append(wal, RECORDS);
            wal.close();
        }

        /// The volume is short as soon as a maximum block may not fit, with no write refused yet.
        @Test
        void truncate_oneByteShortOfABlockAboveCritical_compactsASmallLog() {
            var wal = sealedLog("a.wal").withDiskGuard(guardAt(CRITICAL + BLOCK - 1));

            assertDone(wal.truncate(SEALED));
            assertThat(sizeOf(dir.resolve("a.wal"))).isEqualTo(SUFFIX);
            wal.close();
        }

        /// The size threshold is dropped while the volume is short, not near it: where a maximum block fits, a small log is not
        /// rewritten.
        @Test
        void truncate_oneBlockAboveCritical_leavesASmallLogAsItIs() {
            var wal = sealedLog("a.wal").withDiskGuard(guardAt(CRITICAL + BLOCK));

            assertDone(wal.truncate(SEALED));
            assertThat(sizeOf(dir.resolve("a.wal"))).isEqualTo(RECORDS * FRAME);
            wal.close();
        }

        /// Must-fail (ii), the band that fits both: while the compaction's temp file is on the volume, a whole seal is admitted.
        @Test
        void truncate_withRoomForTheSuffixAndOneSeal_admitsASealInTheMiddleOfTheCompaction() {
            var wal = sealedLog("a.wal");
            var guard = guardAt(HARD_FLOOR + BLOCK + ANCHOR + SUFFIX);
            var seals = new ArrayList<Result<AhseDiskGuard.Reservation>>();

            wal.withDiskGuard(guard).swapWindowProbe(() -> sealOnce(guard, seals));
            assertDone(wal.truncate(SEALED));
            assertThat(sizeOf(dir.resolve("a.wal"))).as("control: the compaction ran").isEqualTo(SUFFIX);
            assertThat(seals).hasSize(1);
            assertDone(seals.getFirst());
            wal.close();
        }

        private Result<Unit> sealOnce(AhseDiskGuard guard, List<Result<AhseDiskGuard.Reservation>> seals) {
            if (seals.isEmpty()) {
                seals.add(guard.admit(new AhseDiskGuard.ReclaimProgress(), BLOCK + ANCHOR));
            }

            return Result.unitResult();
        }

        /// Must-fail (ii), one byte less: the compaction gives way, and the seal is admitted.
        @Test
        void truncate_oneByteShortOfTheSuffixAndOneSeal_isSkippedAndTheSealIsAdmitted() {
            var wal = sealedLog("a.wal");
            var guard = guardAt(HARD_FLOOR + BLOCK + ANCHOR + SUFFIX - 1);

            wal.withDiskGuard(guard);
            assertDone(wal.truncate(SEALED));
            assertThat(sizeOf(dir.resolve("a.wal"))).as("the log is as it was").isEqualTo(RECORDS * FRAME);
            assertDone(guard.admit(new AhseDiskGuard.ReclaimProgress(), BLOCK + ANCHOR));
            wal.close();
        }

        /// Must-fail (iii): a compaction that does not fit is a truncate that succeeded lazily: no temp file, the discarded
        /// records stay hidden, the log is not fail-stopped. Once space is freed the log appends, and the same truncate compacts.
        @Test
        void truncate_thatDoesNotFit_isSkippedAndTheLogAppendsAndCompactsOnceSpaceIsFreed() {
            var wal = sealedLog("a.wal").withDiskGuard(guardAt(HARD_FLOOR + BLOCK + ANCHOR));

            assertDone(wal.truncate(SEALED));
            assertThat(sizeOf(dir.resolve("a.wal"))).isEqualTo(RECORDS * FRAME);
            assertThat(dir.resolve("a.wal.compact")).doesNotExist();
            assertThat(wal.failStopped()).isFalse();
            freeElsewhere(CRITICAL);
            append(wal, RECORDS);
            freeElsewhere(-(CRITICAL - SUFFIX - 3 * FRAME));
            assertDone(wal.truncate(SEALED));
            assertThat(sizeOf(dir.resolve("a.wal"))).isEqualTo(SUFFIX + FRAME);
            wal.close();
        }

        /// A temp file left by a crash holds the room its log's compaction needs: the refused compaction deletes it, and the next
        /// one fits.
        @Test
        void truncate_refusedBecauseOfAStaleTempFile_deletesItAndTheNextOneCompacts() throws IOException {
            var wal = sealedLog("a.wal");

            Files.write(dir.resolve("a.wal.compact"), new byte[(int) SUFFIX]);
            wal.withDiskGuard(guardAt(HARD_FLOOR + BLOCK + ANCHOR));
            assertDone(wal.truncate(SEALED));
            assertThat(dir.resolve("a.wal.compact")).doesNotExist();
            assertDone(wal.truncate(SEALED));
            assertThat(sizeOf(dir.resolve("a.wal"))).isEqualTo(SUFFIX);
            wal.close();
        }

        /// A compaction that fails after it was admitted gives its bytes back and leaves no temp file. The clock does not move and
        /// the room fits one compaction, so a leaked reservation refuses the next one.
        @Test
        void truncate_whoseSwapFails_givesItsBytesBackAndLeavesNoTempFile() {
            var wal = sealedLog("a.wal").withDiskGuard(guardAt(HARD_FLOOR + BLOCK + ANCHOR + SUFFIX));

            wal.swapWindowProbe(() -> StorageError.WriteError.writeError("injected").result());
            assertThat(failureOf(wal.truncate(SEALED))).isInstanceOf(StorageError.WriteError.class);
            assertThat(dir.resolve("a.wal.compact")).doesNotExist();
            wal.swapWindowProbe(Result::unitResult);
            assertDone(wal.truncate(SEALED));
            assertThat(sizeOf(dir.resolve("a.wal"))).isEqualTo(SUFFIX);
            wal.close();
        }

        /// A log sealed in full keeps nothing, so its compaction writes no bytes and gives back the whole file: it runs on a volume
        /// with nothing left.
        @Test
        void truncate_ofALogSealedInFullOnAFullVolume_compacts() {
            var wal = logSealedInFull("a.wal").withDiskGuard(guardAt(0));

            assertDone(wal.truncate(RECORDS - 1));
            assertThat(sizeOf(dir.resolve("a.wal"))).isZero();
            wal.close();
        }

        /// The same on a volume that cannot be measured any more, where every write that takes room fails with the reading's cause.
        @Test
        void truncate_ofALogSealedInFullOnAVolumeThatCannotBeRead_compacts() {
            var reading = new AtomicReference<Result<Long>>(Result.success(HARD_FLOOR));
            var guard = newGuard(reading::get);
            var wal = logSealedInFull("a.wal").withDiskGuard(guard);

            reading.set(StorageError.WriteError.writeError("unreadable").result());
            nanos.addAndGet(AhseDiskGuard.REFRESH_NANOS);
            assertThat(failureOf(guard.admit(new AhseDiskGuard.LogRewrite(), 1))).isInstanceOf(StorageError.WriteError.class);
            assertDone(wal.truncate(RECORDS - 1));
            assertThat(sizeOf(dir.resolve("a.wal"))).isZero();
            wal.close();
        }

        /// Only a log's own rewrite of no bytes passes: an anchor put asks for its value's length and writes a frame around it, so an
        /// empty one still takes room.
        @Test
        void admit_ofNoBytesOfAnotherClass_keepsItsFloor() {
            var guard = guardAt(HARD_FLOOR - 1);

            assertRefusedForSpace(guard.admit(AhseDiskGuard.NORMAL, 0));
            assertRefusedForSpace(guard.admit(new AhseDiskGuard.ReclaimProgress(), 0));
        }
    }

    @Nested
    class ManyLogs {
        /// Two seals at once, neither in a turn, take the room of a compaction (#4212): what is left above the hard floor is less than
        /// one seal. Both logs were sealed in full, so both still shrink, and that space is what ends the shortage.
        @Test
        void truncate_ofTwoLogsWhoseSealsTookTheRoomOfACompaction_compactsBoth() {
            var first = logSealedInFull("a.wal");
            var second = logSealedInFull("b.wal");
            var guard = guardAt(CRITICAL);

            first.withDiskGuard(guard);
            second.withDiskGuard(guard);
            var seals = List.of(admittedSeal(guard), admittedSeal(guard));

            writeSeal("a.block", seals.getFirst());
            writeSeal("b.block", seals.getLast());
            nanos.addAndGet(AhseDiskGuard.REFRESH_NANOS);
            assertRefusedForSpace(guard.admit(new AhseDiskGuard.LogRewrite(), 1));
            assertDone(first.truncate(RECORDS - 1));
            assertDone(second.truncate(RECORDS - 1));
            assertThat(sizeOf(dir.resolve("a.wal"))).as("the first log").isZero();
            assertThat(sizeOf(dir.resolve("b.wal"))).as("the second log").isZero();
            first.close();
            second.close();
        }

        private static AhseDiskGuard.Reservation admittedSeal(AhseDiskGuard guard) {
            return guard.admit(new AhseDiskGuard.ReclaimProgress(), BLOCK + ANCHOR).unwrap();
        }

        private void writeSeal(String name, AhseDiskGuard.Reservation seal) {
            assertDone(seal.settle(Result.lift(() -> Files.write(dir.resolve(name), new byte[(int) (BLOCK + ANCHOR)]))));
        }

        /// Must-fail (iv): two logs on one volume are given one guard, so what one has in flight the other cannot have: with room
        /// for one suffix above the seal, the second compaction is refused while the first holds its temp file.
        @Test
        void truncate_ofASecondLogDuringTheFirst_findsTheRoomTaken() {
            var first = sealedLog("a.wal");
            var second = sealedLog("b.wal");
            var guard = guardAt(HARD_FLOOR + BLOCK + ANCHOR + SUFFIX);

            first.withDiskGuard(guard);
            second.withDiskGuard(guard);
            var turn = guard.tryReclaimTurn().unwrap();

            first.swapWindowProbe(() -> second.truncate(SEALED, turn));
            assertDone(first.truncate(SEALED, turn));
            assertThat(sizeOf(dir.resolve("a.wal"))).as("the first is compacted").isEqualTo(SUFFIX);
            assertThat(sizeOf(dir.resolve("b.wal"))).as("the second found the room taken").isEqualTo(RECORDS * FRAME);
            turn.endWith(Result.unitResult());
            assertDone(second.truncate(SEALED));
            assertThat(sizeOf(dir.resolve("b.wal"))).as("and is compacted after it").isEqualTo(SUFFIX);
            first.close();
            second.close();
        }

        /// Must-fail (v): 64 logs far below the size threshold, on a volume that is below critical each time one of them truncates:
        /// every one is compacted down to its suffix, and appends.
        @Test
        void truncate_of64SmallLogsBelowCritical_compactsEveryOne() {
            var logs = IntStream.range(0, 64).mapToObj(i -> sealedLog("p" + i + ".wal")).toList();
            var guard = guardAt(CRITICAL - 1);

            logs.forEach(wal -> wal.withDiskGuard(guard));
            logs.forEach(this::compactBelowCriticalAndAppend);
            assertThat(IntStream.range(0, 64).mapToLong(i -> sizeOf(dir.resolve("p" + i + ".wal")))).containsOnly(SUFFIX + FRAME);
            logs.forEach(AppendLog::close);
        }

        private void compactBelowCriticalAndAppend(AppendLog wal) {
            setUsable(CRITICAL - 1);
            assertRefusedForSpace(wal.write(RECORDS, new byte[PAYLOAD], 1L));
            assertDone(wal.truncate(SEALED));
            append(wal, RECORDS);
        }
    }

    @Nested
    class Turn {
        /// Where a maximum block fits above the critical watermark there is no turn: two logs seal at the same time. Both finish
        /// when the volume goes below the watermark meanwhile, the second one's compaction while the first one is still storing its block.
        @Test
        void inReclaimTurn_oneBlockAboveCritical_runsTwoSealsAtOnceAndBothFinishBelowCritical() {
            var first = sealedLog("a.wal");
            var second = sealedLog("b.wal");
            var guard = guardAt(CRITICAL + BLOCK);
            var began = new ArrayList<Integer>();
            var firstStored = Promise.<Unit>promise();
            var secondStored = Promise.<Unit>promise();

            first.withDiskGuard(guard);
            second.withDiskGuard(guard);
            var firstSeal = guard.inReclaimTurn(held -> noted(began, 1, firstStored).flatMap(_ -> first.truncate(SEALED, held).async()));
            var secondSeal = guard.inReclaimTurn(held -> noted(began, 2, secondStored).flatMap(_ -> second.truncate(SEALED, held).async()));

            assertThat(began).containsExactly(1, 2);
            setUsable(CRITICAL - 1);
            secondStored.succeed(unit());
            assertDone(secondSeal.await(LIMIT));
            assertThat(sizeOf(dir.resolve("b.wal"))).isEqualTo(SUFFIX);
            assertThat(firstSeal.isResolved()).as("control: the first is still under way").isFalse();
            setUsable(CRITICAL - 1);
            firstStored.succeed(unit());
            assertDone(firstSeal.await(LIMIT));
            assertThat(sizeOf(dir.resolve("a.wal"))).isEqualTo(SUFFIX);
            first.close();
            second.close();
        }

        /// A turn that began below critical holds off nothing once the volume is no longer short: a log past the size threshold is
        /// compacted beside it.
        @Test
        void truncate_aboveCriticalWhileATurnIsHeld_compacts() {
            var guard = guardAt(CRITICAL - 1);
            var stored = Promise.<Unit>promise();
            var turn = guard.inReclaimTurn(_ -> stored);
            var wal = AppendLog.open(dir.resolve("a.wal")).unwrap();

            IntStream.range(0, RECORDS).forEach(i -> wal.append(i, new byte[MIB], 1L).await().onFailure(cause -> fail(cause.message())));
            wal.markSealed(SEALED);
            setUsable(CRITICAL + 4L * MIB);
            assertDone(wal.withDiskGuard(guard).truncate(SEALED));
            assertThat(sizeOf(dir.resolve("a.wal"))).isEqualTo((RECORDS - 1 - SEALED) * (24L + MIB));
            assertThat(turn.isResolved()).as("control: the turn was held all along").isFalse();
            stored.succeed(unit());
            assertDone(turn.await(LIMIT));
            wal.close();
        }

        /// The compaction belongs to the seal's turn: another log waiting for its own turn does not make it skip.
        @Test
        void inReclaimTurn_whileAnotherSealWaits_compactsItsOwnLog() {
            var sealing = sealedLog("a.wal");
            var waiting = sealedLog("b.wal");
            var guard = guardAt(CRITICAL - 1);
            var stored = Promise.<Unit>promise();

            sealing.withDiskGuard(guard);
            waiting.withDiskGuard(guard);
            var first = guard.inReclaimTurn(held -> stored.flatMap(_ -> sealing.truncate(SEALED, held).async()));
            var second = guard.inReclaimTurn(held -> belowCriticalAgain().flatMap(_ -> waiting.truncate(SEALED, held).async()));

            assertThat(second.isResolved()).as("queued, not failed").isFalse();
            stored.succeed(unit());
            assertDone(first.await(LIMIT));
            assertDone(second.await(LIMIT));
            assertThat(sizeOf(dir.resolve("a.wal"))).isEqualTo(SUFFIX);
            assertThat(sizeOf(dir.resolve("b.wal"))).isEqualTo(SUFFIX);
            sealing.close();
            waiting.close();
        }

        /// What the first compaction freed is taken by another program.
        private Promise<Unit> belowCriticalAgain() {
            setUsable(CRITICAL - 1);

            return Promise.unitPromise();
        }

        /// A turn whose caller timed out is released: the next one runs although the first one's work never ends.
        @Test
        void inReclaimTurn_whoseCallerTimedOut_letsTheNextOneRun() {
            var guard = guardAt(CRITICAL - 1);
            var began = new ArrayList<Integer>();
            var first = guard.inReclaimTurn(_ -> noted(began, 1, Promise.promise())).timeout(SHORT);
            var second = guard.inReclaimTurn(_ -> noted(began, 2, Promise.unitPromise()));

            assertThat(failureOf(first.await(LIMIT))).isInstanceOf(CoreError.Timeout.class);
            assertDone(second.await(LIMIT));
            assertThat(began).containsExactly(1, 2);
        }

        /// A caller that timed out while queued gave its seal up: the seal never begins, and the one behind it still waits for the
        /// turn before both.
        @Test
        void inReclaimTurn_whoseCallerTimedOutInTheQueue_neverBeginsAndKeepsTheOrder() {
            var guard = guardAt(CRITICAL - 1);
            var began = new ArrayList<Integer>();
            var firstWork = Promise.<Unit>promise();
            var first = guard.inReclaimTurn(_ -> noted(began, 1, firstWork));
            var second = guard.inReclaimTurn(_ -> noted(began, 2, Promise.unitPromise())).timeout(SHORT);
            var third = guard.inReclaimTurn(_ -> noted(began, 3, Promise.unitPromise()));

            assertThat(failureOf(second.await(LIMIT))).isInstanceOf(CoreError.Timeout.class);
            assertThat(third.await(SHORT).isFailure()).as("behind the first still").isTrue();
            assertThat(began).containsExactly(1);
            firstWork.succeed(unit());
            assertDone(first.await(LIMIT));
            assertDone(third.await(LIMIT));
            assertThat(began).containsExactly(1, 3);
        }

        /// One turn at a time per volume below critical: while a seal holds it, another log's compaction is skipped, and the seal's own log is
        /// compacted inside the seal's turn.
        @Test
        void inReclaimTurn_holdsOffAnotherLogsCompactionAndRunsItsOwn() {
            var sealing = sealedLog("a.wal");
            var other = sealedLog("b.wal");
            var guard = guardAt(CRITICAL - 1);
            var stored = Promise.<Unit>promise();

            sealing.withDiskGuard(guard);
            other.withDiskGuard(guard);
            var turn = guard.inReclaimTurn(held -> stored.flatMap(_ -> sealing.truncate(SEALED, held).async()));

            assertDone(other.truncate(SEALED));
            assertThat(sizeOf(dir.resolve("b.wal"))).as("held off").isEqualTo(RECORDS * FRAME);
            stored.succeed(unit());
            assertDone(turn.await(LIMIT));
            assertThat(sizeOf(dir.resolve("a.wal"))).as("compacted in the seal's turn").isEqualTo(SUFFIX);
            setUsable(CRITICAL - 1);
            assertDone(other.truncate(SEALED));
            assertThat(sizeOf(dir.resolve("b.wal"))).as("after the turn").isEqualTo(SUFFIX);
            sealing.close();
            other.close();
        }

        /// Turns begin in the order they were asked for, each after the one before ended, a failed one included.
        @Test
        void inReclaimTurn_runsQueuedWorkInOrder_pastAFailedTurn() {
            var guard = guardAt(CRITICAL - 1);
            var began = new ArrayList<Integer>();
            var firstWork = Promise.<Unit>promise();
            var first = guard.inReclaimTurn(_ -> noted(began, 1, firstWork));
            var second = guard.inReclaimTurn(_ -> noted(began, 2, Promise.unitPromise()));

            assertThat(guard.tryReclaimTurn().isEmpty()).as("queued turns hold it").isTrue();
            assertThat(second.isResolved()).isFalse();
            firstWork.resolve(StorageError.WriteError.writeError("injected").result());
            assertThat(failureOf(first.await(LIMIT))).isInstanceOf(StorageError.WriteError.class);
            assertDone(second.await(LIMIT));
            assertThat(began).containsExactly(1, 2);
            assertThat(guard.tryReclaimTurn().isPresent()).as("free again").isTrue();
        }

        private static Promise<Unit> noted(List<Integer> began, int turn, Promise<Unit> work) {
            began.add(turn);

            return work;
        }
    }

    @Nested
    class EncryptedBlocks {
        private static final String KEY_ID = "k1";
        private static final long STORED_BLOCK = BLOCK + 35 + KEY_ID.length();  // header 7, nonce 12, tag 16, and the key id
        private static final long CRITICAL_AT_MINIMUM_BAND = HARD_FLOOR + 3 * STORED_BLOCK + 2 * ANCHOR;

        /// The band at its exact minimum, counted in blocks as they are stored: from the critical watermark a full block is sealed
        /// through an encrypting tier, a suffix of one block is rewritten, and the next full block is sealed.
        @Test
        void seal_ofFullEncryptedBlocksAtTheExactBandMinimum_leavesRoomForTheCompactionBetweenThem() {
            room.set(used() + CRITICAL_AT_MINIMUM_BAND);
            var guard = newGuard(CRITICAL_AT_MINIMUM_BAND, STORED_BLOCK);
            var tier = encrypted(LocalDiskTier.localDiskTier(dir.resolve("blocks"), MIB, guard).unwrap());

            seal(tier, guard, (byte) 1);
            assertDone(guard.admit(new AhseDiskGuard.LogRewrite(), STORED_BLOCK));
            seal(tier, guard, (byte) 2);
        }

        private static StorageTier encrypted(LocalDiskTier disk) {
            var encryptor = BlockEncryptor.aesGcm(new byte[32], KEY_ID).unwrap();

            return EncryptingStorageTier.wrap(disk, EncryptionKeyring.encryptionKeyring(Map.of(KEY_ID, encryptor), KEY_ID).unwrap());
        }

        private static void seal(StorageTier tier, AhseDiskGuard guard, byte fill) {
            var block = new byte[(int) BLOCK];

            Arrays.fill(block, fill);
            assertDone(TierWrites.put(tier, BlockId.blockId(block).unwrap(), block, new AhseDiskGuard.ReclaimProgress()).await(LIMIT));
            assertDone(guard.admit(new AhseDiskGuard.ReclaimProgress(), ANCHOR));
        }
    }

    @Nested
    class EpochSidecar {
        /// The first append of an epoch needs the sidecar's bytes too: with room for the frame alone it is refused before
        /// anything is written, and goes through once there is room.
        @Test
        void write_ofANewEpochWithRoomForTheFrameOnly_isRefusedWithNothingWritten() {
            var wal = AppendLog.open(dir.resolve("a.wal")).unwrap().withDiskGuard(guardAt(CRITICAL + FRAME));

            assertRefusedForSpace(wal.write(0, new byte[PAYLOAD], 1L, key("1"), ORDER));
            assertThat(wal.epochHistory()).isEmpty();
            assertThat(dir.resolve("a.epochs")).doesNotExist();
            assertThat(wal.failStopped()).isFalse();
            freeElsewhere(200);
            assertDone(wal.write(0, new byte[PAYLOAD], 1L, key("1"), ORDER));
            assertThat(wal.epochHistory()).hasSize(1);
            wal.close();
        }

        /// An append of the epoch already current writes no sidecar and asks for the frame's bytes only.
        @Test
        void write_ofTheCurrentEpochWithRoomForTheFrameOnly_isAdmitted() {
            var wal = AppendLog.open(dir.resolve("a.wal")).unwrap();

            assertDone(wal.write(0, new byte[PAYLOAD], 1L, key("1"), ORDER));
            wal.withDiskGuard(guardAt(CRITICAL + FRAME));
            assertDone(wal.write(1, new byte[PAYLOAD], 1L, key("1"), ORDER));
            wal.close();
        }

        /// A sidecar rewrite with no append is the log's own: admitted below critical, refused where it would take a seal's room.
        @Test
        void recordEpochStart_belowCritical_isAdmittedDownToOneSealAboveTheHardFloor() {
            var wal = AppendLog.open(dir.resolve("a.wal")).unwrap().withDiskGuard(guardAt(CRITICAL - 1));

            assertDone(wal.recordEpochStart(key("1"), 0, ORDER));
            wal.withDiskGuard(guardAt(HARD_FLOOR + BLOCK + ANCHOR));
            assertRefusedForSpace(wal.recordEpochStart(key("2"), 5, ORDER));
            assertThat(wal.epochHistory()).hasSize(1);
            assertThat(wal.failStopped()).isFalse();
            assertDone(wal.recordEpochStart(key("1"), 0, ORDER));
            assertRefusedForSpace(wal.truncateEpochsAbove(-1));
            assertRefusedForSpace(wal.dropEpochStartsAboveHead(-1, wal.epochHistory()));
            assertDone(wal.truncateEpochsAboveHead(3));
            wal.close();
        }

        /// A suffix cut whose sidecar rewrite is refused has cut nothing.
        @Test
        void truncateSuffix_whoseSidecarRewriteIsRefused_cutsNothing() {
            var wal = AppendLog.open(dir.resolve("a.wal")).unwrap();

            assertDone(wal.write(0, new byte[PAYLOAD], 1L, key("1"), ORDER));
            assertDone(wal.write(1, new byte[PAYLOAD], 1L, key("2"), ORDER));
            wal.withDiskGuard(guardAt(HARD_FLOOR + BLOCK + ANCHOR));
            assertRefusedForSpace(wal.truncateSuffix(0));
            assertThat(sizeOf(dir.resolve("a.wal"))).isEqualTo(2 * FRAME);
            assertThat(wal.epochHistory()).hasSize(2);
            freeElsewhere(200);
            assertDone(wal.truncateSuffix(0));
            assertThat(wal.epochHistory()).hasSize(1);
            wal.close();
        }
    }
}
