package org.pragmatica.storage;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.utils.Causes;
import org.pragmatica.storage.AppendLog.RangePage;
import org.pragmatica.storage.AppendLog.WalRecord;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.fail;


/// Streams I-7: an instance range read can never return a record a concurrent suffix cut removed. The cut is a seqlock
/// ([AppendLog#cutGeneration]: odd while a cut is in progress); the read snapshots it before its scan and compares after.
class AppendLogCutGenerationTest {
    private static final int CUT = 5;
    private static final int COMPACT_RECORDS = 200;  // 200 frames of 64 KiB: past the 8 MiB compaction threshold
    private static final int COMPACT_PAYLOAD = 64 * 1024;
    private static final long COMPACT_FRAME = 24L + COMPACT_PAYLOAD;  // u32 len, u64 offset, u64 timestamp, u32 crc, payload

    @TempDir
    Path dir;

    /// Input 1: a complete cut runs between the read's snapshot and its compare, with records above the cut present.
    @Test
    void aCompleteCutInsideTheReadWindow_isCutRaced_andNoRecordAboveTheCutIsReturned() {
        var wal = filled(10);
        var ran = new AtomicBoolean();

        wal.readWindowProbe(() -> once(ran, () -> wal.truncateSuffix(CUT)));
        var read = wal.readRange(0, 100, 0L, AppendLog.NO_HELD_BOUND);

        assertThat(ran).as("control: the cut ran inside the window").isTrue();
        assertCutRaced(read);
        assertThat(offsets(retried(wal))).as("a retry sees only what the cut left")
                  .containsExactly(0L, 1L, 2L, 3L, 4L, 5L);
        wal.close();
    }

    /// Input 2: the cut is followed by new records over the cut offsets, so the file is as long as before and a size check
    /// alone would pass; only the generation tells.
    @Test
    void aCutThenReAppendInsideTheReadWindow_isCutRaced() {
        var wal = filled(10);
        var ran = new AtomicBoolean();

        wal.readWindowProbe(() -> once(ran, () -> cutAndReAppend(wal)));
        var read = wal.readRange(0, 100, 0L, AppendLog.NO_HELD_BOUND);

        assertThat(ran).as("control: the cut and the re-append ran inside the window").isTrue();
        assertCutRaced(read);
        assertThat(payloads(retried(wal))).as("a retry sees the owner's records above the cut")
                  .containsExactly("r0", "r1", "r2", "r3", "r4", "r5", "owner-6", "owner-7", "owner-8", "owner-9");
        wal.close();
    }

    /// Input 3: a complete instance read inside the cut itself, after the marker lowering and before the bytes are cut.
    @Test
    void aReadInsideTheCutWindow_neverReturnsARecordAboveTheCut() {
        var wal = filled(10);
        var inside = new AtomicReference<Result<RangePage>>();

        wal.cutWindowProbe(() -> readInside(wal, inside));
        wal.truncateSuffix(CUT).onFailure(c -> fail(c.message()));
        assertThat(inside.get()).as("control: the read ran inside the cut").isNotNull();
        assertCutRaced(inside.get());
        assertThat(offsets(retried(wal))).containsExactly(0L, 1L, 2L, 3L, 4L, 5L);
        wal.close();
    }

    /// Input 4: no cut overlaps, so the instance read is the static read, page by page.
    @Test
    void withoutACut_theInstanceReadEqualsTheStaticRead() {
        var wal = filled(10);
        var instance = wal.readRange(2, 4, 0L, AppendLog.NO_HELD_BOUND).unwrap();
        var expected = AppendLog.readRange(file(), 2, 4, 0L, AppendLog.NO_HELD_BOUND).unwrap();

        assertThat(instance).usingRecursiveComparison().isEqualTo(expected);
        var nextInstance = wal.readRange(2, 100, instance.endPosition(), AppendLog.NO_HELD_BOUND).unwrap();
        var nextExpected = AppendLog.readRange(file(), 2, 100, expected.endPosition(), AppendLog.NO_HELD_BOUND).unwrap();

        assertThat(nextInstance).usingRecursiveComparison().isEqualTo(nextExpected);
        assertThat(offsets(nextInstance)).containsExactly(6L, 7L, 8L, 9L);
        wal.close();
    }

    @Test
    void theGeneration_isEvenAtRest_andAdvancesOnEverySuffixCut_neverDecreasing() {
        var wal = filled(10);
        var g0 = wal.cutGeneration();

        wal.truncateSuffix(CUT).onFailure(c -> fail(c.message()));
        var g1 = wal.cutGeneration();

        wal.truncateSuffix(99).onFailure(c -> fail(c.message()));
        var g2 = wal.cutGeneration();

        assertThat(g0 % 2).as("even at rest").isZero();
        assertThat(g1).isGreaterThan(g0);
        assertThat(g1 % 2).isZero();
        assertThat(g2).isGreaterThan(g1);
        assertThat(g2 % 2).isZero();
        wal.close();
    }

    @Test
    void aCutThatFailsMidWay_leavesTheGenerationEvenAndAdvanced() {
        var wal = filled(10);
        var before = wal.cutGeneration();

        wal.cutWindowProbe(() -> Causes.cause("injected: the cut is interrupted").result());
        wal.truncateSuffix(CUT).onSuccess(_ -> fail("control: the probe interrupts the cut"));
        assertThat(wal.cutGeneration()).as("a failed cut is over: reads are not refused forever").isGreaterThan(before);
        assertThat(wal.cutGeneration() % 2).isZero();
        assertThat(wal.readRange(0, 100, 0L, AppendLog.NO_HELD_BOUND).isSuccess()).isTrue();
        wal.close();
    }

    @Test
    void aCutRefusedBelowTheDiscardedPrefix_doesNotMoveTheGeneration() {
        var wal = filled(10);

        wal.markSealed(7);
        wal.truncate(7).onFailure(c -> fail(c.message()));
        var before = wal.cutGeneration();

        wal.truncateSuffix(CUT).onSuccess(_ -> fail("a cut below the discarded prefix must be refused"));
        assertThat(wal.cutGeneration()).as("nothing changed, nothing to fence").isEqualTo(before);
        wal.close();
    }

    /// #4190: a compaction swap lands between the read's promise and its file open, so the scan would open the compacted file
    /// with a position of the old layout. The read answers CutRaced -- never a shifted page, never LogDamaged for this healthy
    /// log -- and a retry at the compacted layout's position reads the same records.
    @Test
    void aCompactionBetweenThePromiseAndTheFileOpen_isCutRaced() {
        var wal = AppendLog.open(file()).unwrap();

        for (var i = 0; i < COMPACT_RECORDS; i++) {
            wal.append(i, new byte[COMPACT_PAYLOAD], i).await().onFailure(c -> fail(c.message()));
        }
        wal.markSealed(99L);
        var ran = new AtomicBoolean();

        wal.promiseWindowProbe(() -> once(ran, () -> wal.truncate(99L)));
        var read = wal.readRange(150, 10, 150L * COMPACT_FRAME, AppendLog.NO_HELD_BOUND);

        assertThat(ran).as("control: the compaction ran inside the window").isTrue();
        assertCutRaced(read);
        assertThat(offsets(wal.readRange(150, 10, 50L * COMPACT_FRAME, AppendLog.NO_HELD_BOUND).unwrap()))
                  .as("a retry at the compacted layout reads the records the read asked for")
                  .containsExactly(150L, 151L, 152L, 153L, 154L, 155L, 156L, 157L, 158L, 159L);
        wal.close();
    }

    @Test
    void thePrefixTruncate_doesNotMoveTheGeneration() {
        var wal = filled(10);

        wal.markSealed(7);
        var before = wal.cutGeneration();

        wal.truncate(7).onFailure(c -> fail(c.message()));
        assertThat(wal.cutGeneration()).as("a prefix discard removes only sealed records").isEqualTo(before);
        wal.close();
    }

    /// A reader loops while the owner cycles cut-and-re-append over offsets 6..9, tagging each cycle. A page that was not
    /// refused holds, above the cut, records of ONE cycle only: never a mix of before and after.
    @Test
    void underAConcurrentCutCycle_noReadReturnsAMixOfCycles() {
        var wal = filled(10);
        var stop = new AtomicBoolean();
        var mixed = new AtomicReference<String>();
        var successes = new AtomicInteger();
        var served = new CountDownLatch(1);
        var reader = Thread.ofPlatform().start(() -> readUntil(wal, stop, mixed, successes, served));

        assertThat(awaitFor(served, 30)).as("control: the reader served before the first cut").isTrue();
        for (var cycle = 0; cycle < 300; cycle++) {
            var tag = "c" + cycle;

            wal.truncateSuffix(CUT).onFailure(c -> fail(c.message()));
            for (var offset = CUT + 1; offset < 10; offset++) {
                wal.append(offset,
                           (tag + "-" + offset).getBytes(StandardCharsets.UTF_8),
                           offset)
                   .await()
                   .onFailure(c -> fail(c.message()));
            }
        }

        stop.set(true);
        joinFor(reader, 30_000);
        assertThat(mixed.get()).as("a page that mixed cycles").isNull();
        assertThat(successes.get()).as("control: the reader was served between cuts").isPositive();
        wal.close();
    }

    private static void readUntil(AppendLog wal,
                                  AtomicBoolean stop,
                                  AtomicReference<String> mixed,
                                  AtomicInteger successes,
                                  CountDownLatch served) {
        while (!stop.get()) {
            wal.readRange(0, 100, 0L, AppendLog.NO_HELD_BOUND).onSuccess(page -> checkOneCycle(page, mixed, successes, served));
        }
    }

    private static void checkOneCycle(RangePage page,
                                      AtomicReference<String> mixed,
                                      AtomicInteger successes,
                                      CountDownLatch served) {
        successes.incrementAndGet();
        served.countDown();
        var tags = page.records()
                       .stream()
                       .filter(record -> record.offset() > CUT)
                       .map(AppendLogCutGenerationTest::cycleTag)
                       .distinct()
                       .toList();

        if (tags.size() > 1) {
            mixed.set(String.join(",", payloads(page)));
        }
    }

    /// The cycle a record above the cut belongs to: the `cN` prefix the owner wrote, or `init` for the records written before the first cut.
    private static String cycleTag(WalRecord record) {
        var text = new String(record.payload(), StandardCharsets.UTF_8);

        return text.contains("-")
               ? text.substring(0, text.indexOf('-'))
               : "init";
    }

    private static boolean awaitFor(CountDownLatch latch, long seconds) {
        try {
            return latch.await(seconds, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();

            return false;
        }
    }

    private static void joinFor(Thread thread, long millis) {
        try {
            thread.join(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static Result<Unit> once(AtomicBoolean ran, Supplier<Result<Unit>> action) {
        return ran.compareAndSet(false, true)
               ? action.get()
               : Result.unitResult();
    }

    private Result<Unit> cutAndReAppend(AppendLog wal) {
        var result = wal.truncateSuffix(CUT);

        for (var offset = CUT + 1; offset < 10; offset++) {
            wal.append(offset,
                       ("owner-" + offset).getBytes(StandardCharsets.UTF_8),
                       offset)
               .await()
               .onFailure(c -> fail(c.message()));
        }

        return result;
    }

    private static Result<Unit> readInside(AppendLog wal, AtomicReference<Result<RangePage>> inside) {
        inside.set(wal.readRange(0, 100, 0L, AppendLog.NO_HELD_BOUND));

        return Result.unitResult();
    }

    private static void assertCutRaced(Result<RangePage> read) {
        read.onSuccess(page -> fail("a read that overlapped a cut returned " + offsets(page)))
            .onFailure(cause -> assertThat(cause).isInstanceOf(AppendLog.WalError.CutRaced.class));
    }

    private static RangePage retried(AppendLog wal) {
        return wal.readRange(0, 100, 0L, AppendLog.NO_HELD_BOUND)
                  .unwrap();
    }

    private static List<Long> offsets(RangePage page) {
        return page.records()
                   .stream()
                   .map(WalRecord::offset)
                   .toList();
    }

    private static List<String> payloads(RangePage page) {
        var out = new ArrayList<String>();

        page.records().forEach(record -> out.add(new String(record.payload(), StandardCharsets.UTF_8)));

        return out;
    }

    private AppendLog filled(int count) {
        var wal = AppendLog.open(file()).unwrap();

        for (var i = 0; i < count; i++) {
            wal.append(i, ("r" + i).getBytes(StandardCharsets.UTF_8), i).await().onFailure(c -> fail(c.message()));
        }

        return wal;
    }

    private Path file() {
        return dir.resolve("p.wal");
    }
}
