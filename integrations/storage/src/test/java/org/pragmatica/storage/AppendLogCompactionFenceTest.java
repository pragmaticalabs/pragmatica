package org.pragmatica.storage;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;
import org.pragmatica.storage.AppendLog.WalError.CutRaced;

import org.junit.jupiter.api.Test;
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
    }

    /// Item 1, reopen: the log path is a directory when the reopen runs, so it fails and fail-stops the instance (by design,
    /// AppendLog#reopenAfterCompaction: no zombie). Fail-stop refuses the next append, so what is asserted is what the design
    /// allows: the generation is even and advanced, so a read answers what the file says and not CutRaced for good.
    @Test
    void aCompactionThatFailsAtTheReopen_endsTheGenerationEven_andReadsAreNotRefusedForGood() {
        var wal = sealedLog();
        var before = wal.cutGeneration();
        var step = new AtomicInteger();

        wal.swapWindowProbe(() -> onStep(step, 2, () -> replaceTheLogWithADirectory(dir.resolve("p.wal"))));
        wal.truncate(SEALED).onSuccess(_ -> fail("control: the reopen fails, so the compaction fails"));
        assertThat(step.get()).as("control: the probe ran between the rename and the reopen, the swap stopped there").isEqualTo(2);
        assertThat(wal.failStopped()).as("control: a failed reopen fail-stops the instance").isTrue();
        assertThat(wal.cutGeneration() % 2).as("a failed compaction is over, fail-stop or not").isZero();
        assertThat(wal.cutGeneration()).isEqualTo(before + 2);
        wal.readRange(READ_FROM, 10, 0L, AppendLog.NO_HELD_BOUND)
           .onFailure(cause -> assertThat(cause).as("the read is answered by the file, not refused by a stuck fence")
                                                .isNotInstanceOf(CutRaced.class));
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

    private static void replaceTheLogWithADirectory(Path log) {
        try {
            Files.delete(log);
            Files.createDirectory(log);
        } catch (IOException e) {
            fail(e);
        }
    }

    private static void assertCutRaced(Result<AppendLog.RangePage> read) {
        read.onSuccess(page -> fail("a read started inside the swap returned " + offsets(page)))
            .onFailure(cause -> assertThat(cause).isInstanceOf(CutRaced.class));
    }

    private static List<Long> offsets(AppendLog.RangePage page) {
        return page.records().stream().map(AppendLog.WalRecord::offset).toList();
    }
}
