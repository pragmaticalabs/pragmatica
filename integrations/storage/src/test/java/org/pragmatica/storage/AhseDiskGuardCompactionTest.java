package org.pragmatica.storage;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.IntStream;

import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;
import org.pragmatica.testlogging.SourceWalk;

import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.pragmatica.lang.Unit.unit;
import static org.pragmatica.storage.AhseDiskGuardTest.ANCHOR;
import static org.pragmatica.storage.AhseDiskGuardTest.BLOCK;
import static org.pragmatica.storage.AhseDiskGuardTest.CRITICAL;
import static org.pragmatica.storage.AhseDiskGuardTest.HARD_FLOOR;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.fail;


/// #4212: a log is compacted on a volume below the critical watermark, in the room above one seal, and never takes that seal's
/// room. The volume is simulated by what the logs really hold: its usable space is the room the test gives it minus the size of
/// every file under the test's directory, so a compaction frees space here only by freeing it on disk.
class AhseDiskGuardCompactionTest {
    private static final int RECORDS = 10;
    private static final int PAYLOAD = 176;
    private static final long FRAME = 24L + PAYLOAD;  // u32 len, u64 offset, u64 timestamp, u32 crc, payload
    private static final long SEALED = 7;
    private static final long SUFFIX = (RECORDS - 1 - SEALED) * FRAME;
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
        return AhseDiskGuard.ahseDiskGuard(() -> Result.success(room.get() - used()),
                                           nanos::get,
                                           AhseDiskGuard.Watermarks.watermarks(CRITICAL * 2, CRITICAL, HARD_FLOOR).unwrap(),
                                           BLOCK,
                                           ANCHOR,
                                           (_, _) -> unit())
                            .unwrap();
    }

    /// Another program frees `bytes`; the next reading sees it.
    private void freeElsewhere(long bytes) {
        room.addAndGet(bytes);
        nanos.addAndGet(AhseDiskGuard.REFRESH_NANOS);
    }

    /// Records 0 to 9 of one frame size, sealed through 7.
    private AppendLog sealedLog(String name) {
        var wal = AppendLog.open(dir.resolve(name)).unwrap();

        IntStream.range(0, RECORDS).forEach(i -> append(wal, i));
        wal.markSealed(SEALED);

        return wal;
    }

    private static void append(AppendLog wal, long offset) {
        wal.append(offset, new byte[PAYLOAD], 1L).await().onFailure(cause -> fail(cause.message()));
    }

    private static void truncateAndAppend(AppendLog wal) {
        assertDone(wal.truncate(SEALED));
        append(wal, RECORDS);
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

        /// Just above the critical watermark an append is refused already, and only the logs' own waste holds the volume there.
        @Test
        void truncate_aboveCriticalWithoutRoomForOneAppend_compactsASmallLog() {
            var wal = sealedLog("a.wal").withDiskGuard(guardAt(CRITICAL + FRAME - 1));

            assertRefusedForSpace(wal.write(RECORDS, new byte[PAYLOAD], 1L));
            assertDone(wal.truncate(SEALED));
            append(wal, RECORDS);
            wal.close();
        }

        /// With room for ordinary writes the size threshold stands: a small log is not rewritten.
        @Test
        void truncate_withRoomForOrdinaryWrites_leavesASmallLogAsItIs() {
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
    }

    @Nested
    class ManyLogs {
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

        /// Must-fail (v): 64 logs far below the size threshold hold a volume below critical with what they have discarded. Each in
        /// turn truncates and appends, with no second passing: the truncates bring back what the appends need, and the volume
        /// ends at or above critical.
        @Test
        void truncate_of64SmallLogsBelowCritical_letsEveryLogAppend() {
            var logs = IntStream.range(0, 64).mapToObj(i -> sealedLog("p" + i + ".wal")).toList();
            var guard = guardAt(CRITICAL - 1);

            logs.forEach(wal -> wal.withDiskGuard(guard));
            logs.forEach(wal -> assertRefusedForSpace(wal.write(RECORDS, new byte[PAYLOAD], 1L)));
            logs.forEach(AhseDiskGuardCompactionTest::truncateAndAppend);
            assertThat(room.get() - used()).isGreaterThanOrEqualTo(CRITICAL);
            logs.forEach(AppendLog::close);
        }
    }

    @Nested
    class Turn {
        /// One turn at a time per volume: while a seal holds it, another log's compaction is skipped, and the seal's own log is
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
            assertDone(turn.await());
            assertThat(sizeOf(dir.resolve("a.wal"))).as("compacted in the seal's turn").isEqualTo(SUFFIX);
            freeElsewhere(-(room.get() - used() - (CRITICAL - 1)));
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
            assertThat(failureOf(first.await())).isInstanceOf(StorageError.WriteError.class);
            assertDone(second.await());
            assertThat(began).containsExactly(1, 2);
            assertThat(guard.tryReclaimTurn().isPresent()).as("free again").isTrue();
        }

        private static Promise<Unit> noted(List<Integer> began, int turn, Promise<Unit> work) {
            began.add(turn);

            return work;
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
