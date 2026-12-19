package org.pragmatica.storage;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;
import org.pragmatica.storage.AppendLog.WalError.CutRaced;
import org.pragmatica.storage.AppendLog.WalError.FailStopped;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.fail;

/// C-A2B-FENCE items 1 and 2 (#4201, #4190): the compaction fence ends on every outcome and stays up for the whole swap. The swap
/// probe ([AppendLog#swapWindowProbe]) runs three times, in order: before the rename (1), between the rename and the reopen (2),
/// after the reopen (3).
class AppendLogCompactionFenceTest {
    private static final int RECORDS = 200;  // 200 frames of 64 KiB: past the 8 MiB compaction threshold
    private static final int PAYLOAD = 64 * 1024;
    private static final long FRAME = 24L + PAYLOAD;  // u32 len, u64 offset, u64 timestamp, u32 crc, payload
    private static final long SEALED = 99L;
    private static final long READ_FROM = 150L;

    @TempDir
    Path dir;

    /// Item 1, rename: the temp file is gone when the rename runs, so the compaction fails there and the old file stays the log.
    @Test
    void aCompactionThatFailsAtTheRename_endsTheGenerationEven_andTheLogStaysUsable() {
        var wal = sealedLog();
        var before = wal.cutGeneration();
        var step = new AtomicInteger();

        wal.swapWindowProbe(() -> onStep(step, 1, () -> deleteIfExists(dir.resolve("p.wal.compact"))));
        wal.truncate(SEALED).onSuccess(_ -> fail("control: the rename fails, so the compaction fails"));
        assertThat(step.get()).as("control: the probe ran before the rename and the swap stopped there").isEqualTo(1);
        assertThat(wal.cutGeneration() % 2).as("a failed compaction is over: reads are not refused forever").isZero();
        assertThat(wal.cutGeneration()).as("advanced: a read that began before saw the move").isEqualTo(before + 2);
        wal.append(RECORDS, new byte[PAYLOAD], RECORDS).await().onFailure(c -> fail("the next append: " + c.message()));
        assertThat(offsets(wal.readRange(READ_FROM, 10, READ_FROM * FRAME, AppendLog.NO_HELD_BOUND).unwrap()))
                  .as("the old file is still the log, at its old layout")
                  .containsExactly(150L, 151L, 152L, 153L, 154L, 155L, 156L, 157L, 158L, 159L);
        wal.close();
        assertThat(replayed(AppendLog.open(dir.resolve("p.wal")).unwrap()))
                  .as("(c): a restart recovers every acknowledged record, the failed rename having kept the old file whole")
                  .hasSize(RECORDS + 1)
                  .startsWith(0L)
                  .endsWith((long) RECORDS);
    }

    /// Item 1, reopen: the log path is a directory when the reopen runs, so it fails and fail-stops the instance (by design,
    /// AppendLog#reopenAfterCompaction: no zombie). The contract after it (C-A2B-FENCE item 1, amended): (a) the generation is even,
    /// so no reader spins; (b) every later append and read answers the typed fail-stop error at once; (c) a restart recovers every
    /// acknowledged record: the rename is atomic, so the file that comes back is the whole compacted one.
    @Test
    @Timeout(60)
    void aCompactionThatFailsAtTheReopen_endsTheGenerationEven_refusesAppendsAndReads_andARestartRecoversTheRecords() {
        var wal = sealedLog();
        var before = wal.cutGeneration();
        var step = new AtomicInteger();
        var log = dir.resolve("p.wal");
        var aside = dir.resolve("p.wal.aside");

        wal.swapWindowProbe(() -> onStep(step, 2, () -> replaceTheLogWithADirectory(log, aside)));
        wal.truncate(SEALED).onSuccess(_ -> fail("control: the reopen fails, so the compaction fails"));
        assertThat(step.get()).as("control: the probe ran between the rename and the reopen, the swap stopped there").isEqualTo(2);
        assertThat(wal.failStopped()).as("control: a failed reopen fail-stops the instance").isTrue();
        assertThat(wal.cutGeneration() % 2).as("(a) a failed compaction is over, fail-stop or not").isZero();
        assertThat(wal.cutGeneration()).isEqualTo(before + 2);
        wal.append(RECORDS, new byte[PAYLOAD], RECORDS)
           .await()
           .onSuccess(_ -> fail("(b) an append to a fail-stopped log was accepted"))
           .onFailure(cause -> assertThat(cause).as("(b) the append").isInstanceOf(FailStopped.class));
        assertFailStopped(wal.readRange(READ_FROM, 10, 0L, AppendLog.NO_HELD_BOUND));
        wal.close();
        restoreTheLog(log, aside);
        assertThat(replayed(AppendLog.open(log).unwrap()))
                  .as("(c): every acknowledged record above the sealed prefix survives the restart")
                  .hasSize(RECORDS - (int) SEALED - 1)
                  .startsWith(SEALED + 1)
                  .endsWith((long) RECORDS - 1);
    }

    /// (b) with a whole file: a fail-stopped log refuses a read although its file is intact and would answer it.
    @Test
    @Timeout(60)
    void aFailStoppedLog_refusesReads_thoughItsFileIsWhole() throws Exception {
        var wal = AppendLog.open(dir.resolve("q.wal")).unwrap();

        wal.append(0, new byte[PAYLOAD], 0).await().onFailure(c -> fail(c.message()));
        assertThat(wal.readRange(0, 10, 0L, AppendLog.NO_HELD_BOUND).isSuccess()).as("control: a healthy log is read").isTrue();
        failStopByClosingTheChannel(wal);
        assertThat(wal.failStopped()).as("control: the I/O failure fail-stops the log").isTrue();
        assertFailStopped(wal.readRange(0, 10, 0L, AppendLog.NO_HELD_BOUND));
        wal.close();
    }

    /// Item 2: a reader that samples the generation, and one that STARTS a read, at each of the three swap steps sees the fence up:
    /// odd generation, [CutRaced]. After the swap the generation is even and moved by two.
    @Test
    void theGenerationStaysOdd_andAReadStartedInsideTheSwapIsRefused_atEveryStepOfTheSwap() {
        var wal = sealedLog();
        var before = wal.cutGeneration();
        var generations = new ArrayList<Long>();
        var reads = new ArrayList<Result<AppendLog.RangePage>>();

        wal.swapWindowProbe(() -> sampled(wal, generations, reads));
        wal.truncate(SEALED).onFailure(c -> fail(c.message()));
        assertThat(generations).as("control: the probe ran at all three steps").hasSize(3);
        assertThat(generations).as("odd at every step of the swap").allMatch(g -> g % 2 == 1);
        assertThat(generations).as("one odd generation for the whole swap").containsOnly(before + 1);
        reads.forEach(AppendLogCompactionFenceTest::assertCutRaced);
        assertThat(reads).hasSize(3);
        assertThat(wal.cutGeneration()).as("even and moved by the one swap").isEqualTo(before + 2);
        wal.close();
    }

    private AppendLog sealedLog() {
        var wal = AppendLog.open(dir.resolve("p.wal")).unwrap();

        for (var i = 0; i < RECORDS; i++) {
            wal.append(i, new byte[PAYLOAD], i).await().onFailure(c -> fail(c.message()));
        }
        wal.markSealed(SEALED);

        return wal;
    }

    private static Result<Unit> sampled(AppendLog wal, List<Long> generations, List<Result<AppendLog.RangePage>> reads) {
        generations.add(wal.cutGeneration());
        reads.add(wal.readRange(READ_FROM, 10, READ_FROM * FRAME, AppendLog.NO_HELD_BOUND));

        return Result.unitResult();
    }

    /// Runs `action` at the probe call numbered `target`; the action breaks the swap's next step, which is what stops it.
    private static Result<Unit> onStep(AtomicInteger step, int target, Runnable action) {
        if (step.incrementAndGet() == target) {
            action.run();
        }

        return Result.unitResult();
    }

    private static void deleteIfExists(Path path) {
        try {
            Files.deleteIfExists(path);
        } catch (IOException e) {
            fail(e);
        }
    }

    private static void replaceTheLogWithADirectory(Path log, Path aside) {
        try {
            Files.move(log, aside);
            Files.createDirectory(log);
        } catch (IOException e) {
            fail(e);
        }
    }

    private static void restoreTheLog(Path log, Path aside) {
        try {
            Files.delete(log);
            Files.move(aside, log);
        } catch (IOException e) {
            fail(e);
        }
    }

    private static void failStopByClosingTheChannel(AppendLog wal) throws Exception {
        channelOf(wal).close();
        wal.write(1, new byte[1], 1L);
    }

    private static FileChannel channelOf(AppendLog wal) throws Exception {
        var field = AppendLog.class.getDeclaredField("channel");

        field.setAccessible(true);
        return (FileChannel) field.get(wal);
    }

    private static List<Long> replayed(AppendLog wal) {
        var offsets = new ArrayList<Long>();

        wal.replay(-1L, record -> offsets.add(record.offset())).onFailure(c -> fail(c.message()));
        wal.close();

        return offsets;
    }

    private static void assertFailStopped(Result<AppendLog.RangePage> read) {
        read.onSuccess(page -> fail("(b) a read of a fail-stopped log returned " + offsets(page)))
            .onFailure(cause -> assertThat(cause).as("(b) the read").isInstanceOf(FailStopped.class));
    }

    private static void assertCutRaced(Result<AppendLog.RangePage> read) {
        read.onSuccess(page -> fail("a read started inside the swap returned " + offsets(page)))
            .onFailure(cause -> assertThat(cause).isInstanceOf(CutRaced.class));
    }

    private static List<Long> offsets(AppendLog.RangePage page) {
        return page.records().stream().map(AppendLog.WalRecord::offset).toList();
    }
}
