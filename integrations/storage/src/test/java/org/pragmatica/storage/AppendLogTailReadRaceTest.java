package org.pragmatica.storage;

import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Supplier;
import java.util.stream.LongStream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.fail;
import static org.pragmatica.lang.Result.unitResult;

/// #4410: a reader takes the file size once, scans up to it, and only then reads the tail-index hint. A hint may say something about
/// that scan only if the frame it names lies within what the scan read: an append and sync, or a compaction, in between publishes
/// entries that do not. Each interleaving is forced, not raced: the end-window probe (or the replay consumer) runs the writer
/// between the size and the hint.
class AppendLogTailReadRaceTest {
    private static final int HEADER_BYTES = 24;
    private static final int PAYLOAD_BYTES = 1000;
    private static final int FRAME_BYTES = HEADER_BYTES + PAYLOAD_BYTES;
    /// 64 frames of 1024 bytes fill a 64 KiB span exactly, so frame 64 opens span 1 and frame 128 opens span 2.
    private static final int SPAN_FRAMES = 64;
    private static final int TWO_SPANS = 2 * SPAN_FRAMES;
    private static final int COMPACTING_RECORDS = 10;
    private static final int COMPACTING_PAYLOAD_BYTES = 1 << 20;
    private static final int INSPECT_BUFFER_BYTES = 64 * 1024;
    private static final Duration WRITER_SETTLES_WITHIN = Duration.ofSeconds(30);

    @TempDir
    Path dir;

    @Test
    void readRange_appendAndSyncOpenTheNextSpanAfterTheSize_isTheHealthyTail() {
        var log = written(TWO_SPANS);
        var page = readRange(() -> appendSpanOpener(log));

        page.onFailure(cause -> fail(cause.message()))
            .onSuccess(read -> assertThat(offsetsOf(read)).isEqualTo(offsets(TWO_SPANS)));
        log.close();
    }

    @Test
    void inspect_appendAndSyncOpenTheNextSpanAfterTheSize_isTheHealthyTail() {
        var log = written(TWO_SPANS);
        var extent = inspect(() -> appendSpanOpener(log));

        extent.onFailure(cause -> fail(cause.message()))
              .onSuccess(read -> assertThat(read.headOffset()).isEqualTo(TWO_SPANS - 1L));
        log.close();
    }

    @Test
    void replay_appendAndSyncOpenTheNextSpanAfterTheSize_isTheHealthyTail() {
        var log = written(TWO_SPANS);
        var replayed = new ArrayList<Long>();

        log.replay(-1L, record -> {
            replayed.add(record.offset());
            if (record.offset() == 0L) {
                appendSpanOpener(log);
            }
        }).onFailure(cause -> fail(cause.message()));

        assertThat(replayed).isEqualTo(offsets(TWO_SPANS));
        log.close();
    }

    /// The size was taken while the frame that opens span 2 was partly written: the frame starts below the size and ends above it.
    @Test
    void endAt_hintFrameStraddlesTheScannedSize_saysNothingAboutTheScan() {
        written(TWO_SPANS + 1).close();
        var stop = position(TWO_SPANS);

        AppendLog.endAt(file(), stop, stop + HEADER_BYTES, TWO_SPANS - 1L, -1L).onFailure(cause -> fail(cause.message()));
    }

    /// Counter-pin: the frame ends exactly at the scanned size, so the scan read it, and an end before it is damage.
    @Test
    void endAt_hintFrameEndsAtTheScannedSize_isDamage() {
        written(TWO_SPANS + 1).close();
        var stop = position(TWO_SPANS);

        assertDamagedAt(AppendLog.endAt(file(), stop, stop + FRAME_BYTES, TWO_SPANS - 1L, -1L), stop);
    }

    /// The straddling entry is passed over, not the entry before it: a bad frame below that one is still damage.
    @Test
    void endAt_hintFrameStraddlesTheScannedSize_badFrameBelowTheEntryBefore_isDamage() {
        written(TWO_SPANS + 1).close();

        assertDamagedAt(AppendLog.endAt(file(), position(10), position(TWO_SPANS) + HEADER_BYTES, 9L, -1L), position(10));
    }

    @Test
    void readRange_badFrameBelowTheSize_hintBelowTheSize_failsLogDamaged() {
        written(TWO_SPANS + 1).close();
        corruptFrame(10);

        assertDamagedAt(readRange(Result::unitResult), position(10));
    }

    @Test
    void readRange_badFrameBelowTheSize_hintAboveTheSize_failsLogDamaged() {
        var log = written(TWO_SPANS);

        corruptFrame(10);

        assertDamagedAt(readRange(() -> appendSpanOpener(log)), position(10));
        log.close();
    }

    @Test
    void inspect_badFrameBelowTheSize_hintAboveTheSize_failsLogDamaged() {
        var log = written(TWO_SPANS);

        corruptFrame(10);

        assertDamagedAt(inspect(() -> appendSpanOpener(log)), position(10));
        log.close();
    }

    /// A bad frame above the last entry the scan covers is the torn end, as it is without the race; the entry published in the window
    /// lies within what the next read scans, and that read reports the damage.
    @Test
    void readRange_badFrameAboveEveryEntryTheScanCovers_isTheTornEnd_andDamageForTheNextRead() {
        var log = written(TWO_SPANS);

        corruptFrame(100);
        readRange(() -> appendSpanOpener(log)).onFailure(cause -> fail(cause.message()))
                                              .onSuccess(read -> assertThat(offsetsOf(read)).isEqualTo(offsets(100)));

        assertDamagedAt(readRange(Result::unitResult), position(100));
        log.close();
    }

    /// The compacted file replaces the one being scanned and grows by one record, whose frame starts far below the size of the old
    /// file: the entry names a frame of a file this scan did not read.
    @Test
    void readRange_compactionAndAppendAfterTheSize_isTheHealthyTailOfTheFileItRead() {
        var log = writtenForCompaction();
        var page = readRange(() -> compactAndAppend(log));

        page.onFailure(cause -> fail(cause.message()))
            .onSuccess(read -> assertThat(offsetsOf(read)).isEqualTo(offsets(COMPACTING_RECORDS)));
        log.close();
    }

    @Test
    void inspect_compactionAndAppendAfterTheSize_isTheHealthyTailOfTheFileItRead() {
        var log = writtenForCompaction();
        var extent = inspect(() -> compactAndAppend(log));

        extent.onFailure(cause -> fail(cause.message()))
              .onSuccess(read -> assertThat(read.headOffset()).isEqualTo(COMPACTING_RECORDS - 1L));
        log.close();
    }

    @Test
    void replay_compactionAndAppendAfterTheSize_isTheHealthyTailOfTheFileItRead() {
        var log = writtenForCompaction();
        var replayed = new ArrayList<Long>();

        log.replay(-1L, record -> {
            replayed.add(record.offset());
            if (record.offset() == 0L) {
                compactAndAppend(log);
            }
        }).onFailure(cause -> fail(cause.message()));

        assertThat(replayed).isEqualTo(offsets(COMPACTING_RECORDS));
        log.close();
    }

    /// The promise is taken, then a compaction that keeps no record replaces the file: the empty file breaks no promise.
    @Test
    void replay_compactionEmptiesTheLogBetweenThePromiseAndTheOpen_isNotDamage() {
        var log = writtenForCompaction();
        var compaction = new Thread(() -> log.truncate(COMPACTING_RECORDS - 1L));

        log.markSealed(COMPACTING_RECORDS - 1L);
        log.promiseWindowProbe(() -> startedAndSettled(compaction));
        var replayed = log.replay(-1L, _ -> {});

        joined(compaction);
        assertThat(log.promisedHead()).as("precondition: the compaction emptied the log").isEqualTo(-1L);
        replayed.onFailure(cause -> fail(cause.message()));
        log.close();
    }

    /// Counter-pin: the same writer in the same window does not excuse a log whose first frame is bad.
    @Test
    void replay_badFirstFrame_compactionBetweenThePromiseAndTheOpen_failsLogDamaged() {
        var log = writtenForCompaction();
        var compaction = new Thread(() -> log.truncate(COMPACTING_RECORDS - 1L));

        corruptFrame(0);
        log.markSealed(COMPACTING_RECORDS - 1L);
        log.promiseWindowProbe(() -> startedAndSettled(compaction));
        var replayed = log.replay(-1L, _ -> {});

        joined(compaction);
        assertDamagedAt(replayed, 0L);
        log.close();
    }

    private Result<AppendLog.RangePage> readRange(Supplier<Result<Unit>> endWindowProbe) {
        return AppendLog.readRange(file(), 0L, Integer.MAX_VALUE, 0L, AppendLog.NO_HELD_BOUND, endWindowProbe);
    }

    private Result<AppendLog.LogExtent> inspect(Supplier<Result<Unit>> endWindowProbe) {
        return AppendLog.inspect(file(), INSPECT_BUFFER_BYTES, AppendLog.NO_HELD_BOUND, endWindowProbe);
    }

    private AppendLog written(int count) {
        var log = AppendLog.open(file()).unwrap();

        append(log, 0, count, PAYLOAD_BYTES);

        return log;
    }

    private AppendLog writtenForCompaction() {
        var log = AppendLog.open(file()).unwrap();

        append(log, 0, COMPACTING_RECORDS, COMPACTING_PAYLOAD_BYTES);

        return log;
    }

    private Result<Unit> appendSpanOpener(AppendLog log) {
        append(log, TWO_SPANS, 1, PAYLOAD_BYTES);
        assertHint(TWO_SPANS, position(TWO_SPANS));

        return unitResult();
    }

    /// Leaves record 9 at byte 0 of the new file and puts record 10 behind it.
    private Result<Unit> compactAndAppend(AppendLog log) {
        log.markSealed(COMPACTING_RECORDS - 2L);
        log.truncate(COMPACTING_RECORDS - 2L).onFailure(cause -> fail(cause.message()));
        append(log, COMPACTING_RECORDS, 1, COMPACTING_PAYLOAD_BYTES);
        assertHint(COMPACTING_RECORDS, HEADER_BYTES + COMPACTING_PAYLOAD_BYTES);

        return unitResult();
    }

    /// Runs `writer` until it has finished or waits for a lock the calling thread holds: either way it does nothing more in this window.
    private static Result<Unit> startedAndSettled(Thread writer) {
        var deadline = System.nanoTime() + WRITER_SETTLES_WITHIN.toNanos();

        writer.start();
        while (writer.isAlive() && !waitsForThisThread(writer)) {
            assertThat(System.nanoTime()).as("the writer neither finished nor waits for this thread").isLessThan(deadline);
            Thread.onSpinWait();
        }

        return unitResult();
    }

    private static boolean waitsForThisThread(Thread writer) {
        return Option.option(ManagementFactory.getThreadMXBean().getThreadInfo(writer.threadId()))
                     .filter(info -> info.getLockOwnerId() == Thread.currentThread().threadId())
                     .isPresent();
    }

    private static void joined(Thread writer) {
        try {
            assertThat(writer.join(WRITER_SETTLES_WITHIN)).as("the writer finished").isTrue();
        } catch (InterruptedException e) {
            throw new AssertionError(e);
        }
    }

    /// The precondition of every forced interleaving: the writer has published this entry when the end is judged.
    private void assertHint(long offset, long filePos) {
        var valid = TailIndex.load(file()).valid();

        assertThat(valid).isNotEmpty();
        assertThat(valid.getLast()).isEqualTo(TailIndex.Entry.entry(offset, filePos));
    }

    private static void append(AppendLog log, int from, int count, int payloadBytes) {
        for (var offset = from; offset < from + count; offset++) {
            log.append(offset, new byte[payloadBytes], 1L).await().onFailure(cause -> fail(cause.message()));
        }
    }

    private static void assertDamagedAt(Result<?> result, long position) {
        assertThat(result.isFailure()).as("result=%s", result).isTrue();
        result.onFailure(cause -> {
            assertThat(cause).isInstanceOf(AppendLog.WalError.LogDamaged.class);
            assertThat(((AppendLog.WalError.LogDamaged) cause).position()).isEqualTo(position);
        });
    }

    private static List<Long> offsetsOf(AppendLog.RangePage page) {
        return page.records().stream().map(AppendLog.WalRecord::offset).toList();
    }

    private static List<Long> offsets(int count) {
        return LongStream.range(0, count).boxed().toList();
    }

    private static long position(int frame) {
        return (long) frame * FRAME_BYTES;
    }

    private void corruptFrame(int frame) {
        try (var channel = FileChannel.open(file(), StandardOpenOption.WRITE)) {
            channel.write(ByteBuffer.wrap(new byte[]{1}), position(frame) + HEADER_BYTES + 10);
        } catch (IOException e) {
            throw new AssertionError(e);
        }
    }

    private Path file() {
        return dir.resolve("0.wal");
    }
}
