package org.pragmatica.storage;

import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.RepeatedTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Promise;
import org.pragmatica.storage.AppendLog.WalRecord;
import org.pragmatica.lang.Unit;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.MappedByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.ReadableByteChannel;
import java.nio.channels.WritableByteChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.ReentrantLock;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.LongStream;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.fail;

class AppendLogTest {

    @TempDir
    Path dir;

    @Nested
    class Roundtrip {

        @Test
        void replay_returnsAllRecords_inAppendOrderWithFields() {
            var wal = open("roundtrip.wal");

            IntStream.range(0, 5).forEach(i -> appendSync(wal, i, payload(i), 1000L + i));
            wal.close();

            var records = replayAll(open("roundtrip.wal"), -1L);

            assertThat(records).hasSize(5);
            IntStream.range(0, 5).forEach(i -> assertRecord(records.get(i), i, 1000L + i));
        }

        @Test
        void replay_skipsOffsetsAtOrBelowAfterOffset() {
            var wal = open("skip.wal");

            IntStream.range(0, 5).forEach(i -> appendSync(wal, i, payload(i), 2000L + i));

            var records = replayAll(wal, 2L);

            assertThat(offsetsOf(records)).containsExactly(3L, 4L);
            wal.close();
        }

        @Test
        void replay_returnsNothing_onFreshFile_andAppendWorksAfterOpen() {
            var wal = open("fresh.wal");

            assertThat(replayAll(wal, -1L)).isEmpty();

            appendSync(wal, 0L, payload(0), 7L);

            assertThat(offsetsOf(replayAll(wal, -1L))).containsExactly(0L);
            wal.close();
        }

        @Test
        void lastOffset_tracksLastAppendedRecord() {
            var wal = open("last.wal");

            assertThat(wal.lastOffset()).isEqualTo(-1L);
            appendSync(wal, 41L, payload(41), 1L);
            appendSync(wal, 42L, payload(42), 1L);

            assertThat(wal.lastOffset()).isEqualTo(42L);
            wal.close();
        }

        /// NT-21 (#2201 C-02): a spilled seal reads its range through `replay`, which used to read the whole file into one
        /// array (O(file) memory, and a 2 GiB limit). On a ~32 MiB log a replay of its last record allocates a small
        /// constant -- a bounded scan buffer and the one delivered payload -- not the file; and a full replay still
        /// delivers every record in order with its fields.
        @Test
        void replay_ofALargeLog_allocatesABoundedBuffer_notTheFile() throws Exception {
            var file = dir.resolve("large.wal");
            var wal = AppendLog.open(file).unwrap();
            var big = new byte[4096];

            for (var offset = 0L; offset < 8_192; offset++) {
                wal.write(offset, big, 1L + offset).unwrap();
            }
            wal.commit(0).await();

            var threads = (com.sun.management.ThreadMXBean) java.lang.management.ManagementFactory.getThreadMXBean();
            var thread = Thread.currentThread().threadId();
            var before = threads.getThreadAllocatedBytes(thread);
            var tail = replayAll(wal, 8_190L);
            var allocated = threads.getThreadAllocatedBytes(thread) - before;

            assertThat(Files.size(file)).isGreaterThan(32L * 1024 * 1024);
            assertThat(offsetsOf(tail)).containsExactly(8_191L);
            assertThat(allocated).as("bytes allocated by a replay of the last record of a %d byte log", Files.size(file))
                                 .isLessThan(1024L * 1024);

            var all = replayAll(wal, -1L);

            assertThat(offsetsOf(all)).containsExactlyElementsOf(LongStream.range(0, 8_192).boxed().toList());
            assertThat(all.get(4_000).timestampMillis()).isEqualTo(4_001L);
            assertThat(all.get(4_000).payload()).hasSize(4096);
            wal.close();
        }
    }

    /// The bounded `replay` scan keeps recovery's validity rules (#2201 C-02, outcome amended by C-A2-1): it delivers
    /// nothing at or after the first record whose CRC or length frame is wrong, whether that record is delivered or skipped,
    /// fails with `LogDamaged` naming its byte position instead of returning the prefix as a success, and never buffers the
    /// rest of the file for a length that runs past it. The file is corrupted under the open log, as a bad
    /// sector or a torn write would leave it. Each test names the mutation that reddens it.
    @Nested
    class ReplayValidity {
        private static final int PAYLOAD = 1024;
        private static final int FRAME = 24 + PAYLOAD;

        /// Red under "a delivered record's CRC is not checked" and under "a bad frame ends the replay as a success".
        @Test
        void replay_failsLogDamagedAtADeliveredRecordWhoseCrcIsWrong() throws IOException {
            var wal = logOf("crc-delivered.wal", 5);
            var size = Files.size(dir.resolve("crc-delivered.wal"));

            corrupt("crc-delivered.wal", 2L * FRAME + 24, (byte) 0x5A);

            var delivered = new ArrayList<WalRecord>();

            assertThat(replayFailure(wal, -1L, delivered)).isEqualTo(new AppendLog.WalError.LogDamaged(dir.resolve("crc-delivered.wal"), 2L * FRAME, size));
            assertThat(offsetsOf(delivered)).containsExactly(0L, 1L);
            wal.close();
        }

        /// A skipped record is still validated: the replay fails at it, so nothing after it is delivered. Red under "a
        /// skipped record's CRC is not checked".
        @Test
        void replay_failsLogDamagedAtASkippedRecordWhoseCrcIsWrong() throws IOException {
            var wal = logOf("crc-skipped.wal", 5);
            var size = Files.size(dir.resolve("crc-skipped.wal"));

            corrupt("crc-skipped.wal", 1L * FRAME + 24, (byte) 0x5A);

            var delivered = new ArrayList<WalRecord>();

            assertThat(replayFailure(wal, 2L, delivered)).isEqualTo(new AppendLog.WalError.LogDamaged(dir.resolve("crc-skipped.wal"), 1L * FRAME, size));
            assertThat(delivered).isEmpty();
            wal.close();
        }

        /// A negative length is damage: the records before it are delivered, then the replay fails. Red under "a negative
        /// length is not refused" and under "a bad frame ends the replay as a success".
        @Test
        void replay_failsLogDamagedAtANegativeLength_afterDeliveringThePrefix() throws IOException {
            var wal = logOf("negative.wal", 5);
            var size = Files.size(dir.resolve("negative.wal"));

            writeLength("negative.wal", 3L * FRAME, -1);

            var delivered = new ArrayList<WalRecord>();

            assertThat(replayFailure(wal, -1L, delivered)).isEqualTo(new AppendLog.WalError.LogDamaged(dir.resolve("negative.wal"), 3L * FRAME, size));
            assertThat(offsetsOf(delivered)).containsExactly(0L, 1L, 2L);
            wal.close();
        }

        /// A delivered record whose length runs past the end of the file is damage below the written position: the replay
        /// fails `LogDamaged` at it without buffering what remains (C-A2-1). A replay of the second half of a ~4 MiB log,
        /// whose first delivered record claims one byte more than the file holds after its header, delivers nothing and
        /// allocates far less than the 2 MiB after it. Red under "no length bound", under "the bound does not advance
        /// with the scan" and under "a scan that stops below the written position succeeds".
        @Test
        void replay_aLengthPastTheEnd_failsLogDamagedWithoutBufferingTheRest() throws IOException {
            var wal = logOf("past-end.wal", 4_096);
            var size = Files.size(dir.resolve("past-end.wal"));

            writeLength("past-end.wal", 2_048L * FRAME, (int) (size - 2_048L * FRAME - 24 + 1));

            var threads = (com.sun.management.ThreadMXBean) java.lang.management.ManagementFactory.getThreadMXBean();
            var thread = Thread.currentThread().threadId();
            var before = threads.getThreadAllocatedBytes(thread);
            var records = new ArrayList<WalRecord>();
            var failure = replayFailure(wal, 2_047L, records);
            var allocated = threads.getThreadAllocatedBytes(thread) - before;

            assertThat(failure).isEqualTo(new AppendLog.WalError.LogDamaged(dir.resolve("past-end.wal"), 2_048L * FRAME, size));
            assertThat(records).isEmpty();
            assertThat(allocated).as("bytes allocated by a replay stopped at a length past the end").isLessThan(1024L * 1024);
            wal.close();
        }

        /// A length that FITS the file but is corrupt (a flipped header: record 0 of a ~34 MiB log claims the rest of the
        /// file, so its CRC is wrong) is damage at byte 0, without buffering what it claims: the
        /// replay fails `LogDamaged` with nothing delivered and allocates far less than the file (v-2520 H3, know 73fd8d9759). Red
        /// under "a delivered record is read whole before its CRC is checked", which allocates the claimed length and on a
        /// small heap dies with `OutOfMemoryError`.
        @Test
        void replay_aCorruptLengthThatFitsTheFile_failsLogDamagedWithoutBufferingIt() throws IOException {
            var wal = logOf("in-bounds.wal", 32_768);
            var size = Files.size(dir.resolve("in-bounds.wal"));

            writeLength("in-bounds.wal", 0L, (int) (size - 24));

            var threads = (com.sun.management.ThreadMXBean) java.lang.management.ManagementFactory.getThreadMXBean();
            var thread = Thread.currentThread().threadId();
            var before = threads.getThreadAllocatedBytes(thread);
            var records = new ArrayList<WalRecord>();
            var failure = replayFailure(wal, -1L, records);
            var allocated = threads.getThreadAllocatedBytes(thread) - before;

            assertThat(size).isGreaterThan(32L * 1024 * 1024);
            assertThat(failure).isEqualTo(new AppendLog.WalError.LogDamaged(dir.resolve("in-bounds.wal"), 0L, size));
            assertThat(records).isEmpty();
            assertThat(allocated).as("bytes allocated by a replay stopped at a corrupt length inside a %d byte log", size)
                                 .isLessThan(1024L * 1024);
            wal.close();
        }

        /// A record larger than the scan buffer is CRC-checked in several chunks and delivered whole, and so is the record
        /// after it. Red under "the CRC covers only the first chunk" and under "a chunk is not capped at the buffer".
        @Test
        void replay_aRecordLargerThanTheScanBuffer_isDeliveredWhole() {
            var wal = open("large-record.wal");
            var big = new byte[3 * AppendLog.REPLAY_BUFFER_BYTES + 17];

            new java.util.Random(7).nextBytes(big);
            wal.write(0L, big, 1L).unwrap();
            wal.write(1L, new byte[PAYLOAD], 2L).unwrap();
            wal.commit(0).await();

            var records = replayAll(wal, -1L);

            assertThat(offsetsOf(records)).containsExactly(0L, 1L);
            assertThat(records.getFirst().payload()).isEqualTo(big);
            wal.close();
        }

        private AppendLog logOf(String name, int records) {
            var wal = open(name);

            for (var offset = 0L; offset < records; offset++) {
                wal.write(offset, new byte[PAYLOAD], 1L + offset).unwrap();
            }
            wal.commit(0).await();

            return wal;
        }

        private void corrupt(String name, long position, byte value) throws IOException {
            try (var channel = FileChannel.open(dir.resolve(name), StandardOpenOption.WRITE)) {
                channel.write(ByteBuffer.wrap(new byte[]{value}), position);
            }
        }

        private void writeLength(String name, long position, int length) throws IOException {
            try (var channel = FileChannel.open(dir.resolve(name), StandardOpenOption.WRITE)) {
                channel.write(ByteBuffer.allocate(4).putInt(0, length), position);
            }
        }
    }

    @Nested
    class Durability {

        // Proves the append fsync, not mere buffering: a SECOND WAL opened on the same file while
        // the first is still open (and never closed) must see every acked record.
        @Test
        void appendedRecords_surviveReopen_withoutClosingFirstWal() {
            var first = open("durable.wal");

            IntStream.range(0, 8).forEach(i -> appendSync(first, i, payload(i), 5000L + i));

            var second = open("durable.wal");
            var records = replayAll(second, -1L);

            assertThat(offsetsOf(records)).containsExactly(0L, 1L, 2L, 3L, 4L, 5L, 6L, 7L);
            first.close();
            second.close();
        }
    }

    @Nested
    class Recovery {

        @Test
        void tornTrailingBytes_droppedOnReopen_validRecordsKept() throws IOException {
            var wal = open("torn.wal");
            IntStream.range(0, 3).forEach(i -> appendSync(wal, i, payload(i), 1L));
            wal.close();

            Files.write(file("torn.wal"), new byte[]{(byte) 0xAB, (byte) 0xCD, (byte) 0xEF, 0x12, 0x34, 0x56},
                        StandardOpenOption.APPEND);

            var reopened = open("torn.wal");
            assertThat(offsetsOf(replayAll(reopened, -1L))).containsExactly(0L, 1L, 2L);
            assertThat(reopened.lastOffset()).isEqualTo(2L);

            appendSync(reopened, 3L, payload(3), 1L);
            assertThat(offsetsOf(replayAll(reopened, -1L))).containsExactly(0L, 1L, 2L, 3L);
            reopened.close();
        }

        @Test
        void recordTruncatedMidPayload_droppedOnReopen_earlierKept() throws IOException {
            var wal = open("midcut.wal");
            IntStream.range(0, 3).forEach(i -> appendSync(wal, i, payload(i), 1L));
            wal.close();

            setFileLength(file("midcut.wal"), Files.size(file("midcut.wal")) - 5);

            var reopened = open("midcut.wal");
            assertThat(offsetsOf(replayAll(reopened, -1L))).containsExactly(0L, 1L);
            reopened.close();
        }

        @Test
        void flippedPayloadByte_stopsReplayAtCorruptedRecord_earlierIntact() throws IOException {
            var wal = open("crc.wal");
            IntStream.range(0, 3).forEach(i -> appendSync(wal, i, fixedPayload(i), 1L));
            wal.close();

            var recordSize = WAL_HEADER_BYTES + fixedPayload(0).length;
            flipByte(file("crc.wal"), (long) recordSize + WAL_HEADER_BYTES); // record 1 payload start

            var records = replayAll(open("crc.wal"), -1L);

            assertThat(offsetsOf(records)).containsExactly(0L);
        }
    }

    @Nested
    class Truncate {

        @Test
        void truncate_dropsAtOrBelow_keepsAbove_lazyBelowThreshold() throws IOException {
            var wal = open("truncate.wal");
            IntStream.range(0, 5).forEach(i -> appendSync(wal, i, payload(i), 1L));

            var sizeBefore = Files.size(file("truncate.wal"));
            wal.markSealed(2L);
            wal.truncate(2L).onFailure(c -> fail(c.message()));

            assertThat(offsetsOf(replayAll(wal, -1L))).containsExactly(3L, 4L);
            assertThat(Files.size(file("truncate.wal"))).isEqualTo(sizeBefore); // lazy: no rewrite
            wal.close();
        }

        // Crosses COMPACTION_THRESHOLD_BYTES (8 MiB) with large payloads so truncate physically
        // rewrites: surviving records replay correctly and the file shrinks on disk.
        @Test
        void truncate_compactsAndShrinks_pastThreshold() throws IOException {
            var big = new byte[64 * 1024];
            var wal = open("compact.wal");
            IntStream.range(0, 200).forEach(i -> appendSync(wal, i, big, 1L));

            var sizeBefore = Files.size(file("compact.wal"));
            wal.markSealed(99L);
            wal.truncate(99L).onFailure(c -> fail(c.message()));

            var survivors = offsetsOf(replayAll(wal, -1L));
            assertThat(survivors).hasSize(100).first().isEqualTo(100L);
            assertThat(survivors).last().isEqualTo(199L);
            assertThat(Files.size(file("compact.wal"))).isLessThan(sizeBefore);
            wal.close();

            assertThat(offsetsOf(replayAll(open("compact.wal"), -1L))).hasSize(100);
        }
    }

    /// #1567: the seal gate. Only `StorageInstance.seal` advances `sealedThrough`, and `truncate`
    /// never discards past it, whatever bound the caller passes.
    @Nested
    class SealGate {

        @Test
        void truncate_discardsNothing_beforeAnySeal() {
            var wal = open("unsealed.wal");
            IntStream.range(0, 5).forEach(i -> appendSync(wal, i, payload(i), 1L));

            wal.truncate(4L).onFailure(c -> fail(c.message()));

            assertThat(wal.sealedThrough()).isEqualTo(-1L);
            assertThat(offsetsOf(replayAll(wal, -1L))).containsExactly(0L, 1L, 2L, 3L, 4L);
            wal.close();
        }

        @Test
        void truncate_stopsAtSealedThrough_whenCallerBoundIsHigher() {
            var wal = open("partly-sealed.wal");
            IntStream.range(0, 5).forEach(i -> appendSync(wal, i, payload(i), 1L));

            wal.markSealed(1L);
            wal.truncate(4L).onFailure(c -> fail(c.message()));

            assertThat(offsetsOf(replayAll(wal, -1L))).containsExactly(2L, 3L, 4L);
            wal.close();
        }

        @Test
        void markSealed_neverLowersTheBound() {
            var wal = open("monotonic.wal");

            wal.markSealed(7L);
            wal.markSealed(3L);

            assertThat(wal.sealedThrough()).isEqualTo(7L);
            wal.close();
        }

        /// The bound is in memory: a reopened log truncates nothing until the first seal of the new
        /// process -- the safe direction, at the price of the log growing until then.
        @Test
        void sealedThrough_resetsOnReopen_soNothingTruncatesBeforeTheFirstSeal() {
            var wal = open("reopen-seal.wal");
            IntStream.range(0, 3).forEach(i -> appendSync(wal, i, payload(i), 1L));
            wal.markSealed(2L);
            wal.close();

            var reopened = open("reopen-seal.wal");
            reopened.truncate(2L).onFailure(c -> fail(c.message()));

            assertThat(reopened.sealedThrough()).isEqualTo(-1L);
            assertThat(offsetsOf(replayAll(reopened, -1L))).containsExactly(0L, 1L, 2L);
            reopened.close();
        }
    }

    /// #1567: the group-commit `force(false)` covers a log's bytes, never the directory entry that
    /// names the file, so `open` forces the directory -- also for a file that exists (#4547): the process that renamed
    /// or created it may have died before its own directory force.
    @Nested
    class CreationDurability {

        @Test
        void open_forcesTheDirectory_whenItCreatesTheLogFile() {
            var logDir = dir.resolve("fresh");
            var created = logDir.resolve("p.wal");

            var forced = FileForceRecording.forcedFilesDuring(() -> AppendLog.open(created).onSuccess(AppendLog::close)
                                                                                    .onFailure(c -> fail(c.message())));

            assertThat(forced.stream().map(FileForceRecording.ForcedFile::path).toList())
                .as("the directory holding the created log file is forced")
                .contains(logDir.toAbsolutePath());
        }

        @Test
        void open_forcesTheDirectory_whenTheLogFileExists() {
            var logDir = dir.resolve("existing");
            var existing = logDir.resolve("p.wal");
            AppendLog.open(existing).onSuccess(AppendLog::close);

            var forced = FileForceRecording.forcedFilesDuring(() -> AppendLog.open(existing).onSuccess(AppendLog::close)
                                                                                           .onFailure(c -> fail(c.message())));

            assertThat(forced.stream().map(FileForceRecording.ForcedFile::path).toList())
                .as("the directory entry of an existing log is forced before the log is handed out")
                .contains(logDir.toAbsolutePath());
        }
    }

    /// #634-3: the observability surface. Every value here is read from a counter the append/truncate
    /// path already maintained — the point of the assertions is that the snapshot reports what the file
    /// and the watermark ACTUALLY are, since an accounting-only counter that drifts from disk is exactly
    /// the lying sensor an operator would then act on.
    @Nested
    class Stats {

        @Test
        void stats_reportsSizeAndOffsets_afterAppends() throws IOException {
            var wal = open("stats-size.wal");

            assertThat(wal.stats().sizeBytes()).as("a fresh WAL holds no bytes").isZero();
            assertThat(wal.stats().lastOffset()).isEqualTo(-1L);

            IntStream.range(0, 5).forEach(i -> appendSync(wal, i, payload(i), 1L));

            var stats = wal.stats();

            assertThat(stats.sizeBytes()).as("sizeBytes is the write position — with no compaction yet that IS the file length")
                                         .isEqualTo(Files.size(file("stats-size.wal")));
            assertThat(stats.sizeBytes()).isPositive();
            assertThat(stats.lastOffset()).isEqualTo(4L);
            assertThat(stats.truncatedUpto()).isEqualTo(-1L);
            assertThat(stats.lastCompactedUpto()).isEqualTo(-1L);
            assertThat(stats.failStopped()).as("a healthy WAL reports not fail-stopped").isFalse();
            wal.close();
        }

        // Each append is AWAITED before the next fires, so no two can share a group commit and the
        // count is exact rather than merely non-zero.
        @Test
        void stats_countsFsyncs_andAccumulatesLatency() {
            var wal = open("stats-fsync.wal");

            assertThat(wal.stats().fsyncCount()).as("nothing has been forced yet").isZero();
            assertThat(wal.stats().fsyncTotalNanos()).isZero();

            IntStream.range(0, 4).forEach(i -> appendSync(wal, i, payload(i), 1L));

            var stats = wal.stats();

            assertThat(stats.fsyncCount()).isEqualTo(4L);
            assertThat(stats.fsyncTotalNanos()).as("a real force() spans at least one nanoTime tick")
                                               .isPositive();
            assertThat(stats.fsyncMaxNanos() * stats.fsyncCount())
                .as("max must dominate the mean the reader derives as total/count")
                .isGreaterThanOrEqualTo(stats.fsyncTotalNanos());
            wal.close();
        }

        @Test
        void stats_reflectsTruncationWatermark() throws IOException {
            var wal = open("stats-truncate.wal");

            IntStream.range(0, 5).forEach(i -> appendSync(wal, i, payload(i), 1L));

            var sizeBefore = wal.stats().sizeBytes();

            assertThat(wal.stats().truncatedUpto()).as("nothing truncated yet — else the bump below proves nothing")
                                                   .isEqualTo(-1L);
            wal.markSealed(2L);
            wal.truncate(2L).onFailure(c -> fail(c.message()));

            var stats = wal.stats();

            assertThat(stats.truncatedUpto()).isEqualTo(2L);
            assertThat(stats.sizeBytes()).as("below the compaction threshold a truncate is a watermark bump; bytes are NOT"
                                             + " reclaimed, and reporting a shrunken size would hide real disk usage")
                                         .isEqualTo(sizeBefore);
            assertThat(Files.size(file("stats-truncate.wal"))).isEqualTo(sizeBefore);
            assertThat(stats.lastCompactedUpto()).as("no physical compaction ran").isEqualTo(-1L);
            wal.close();
        }
    }

    /// #1232: file order is offset order. `append` writes its frame in the CALLER's thread before it
    /// returns (only the group-commit fsync is asynchronous), so a caller that assigns offsets inside an
    /// ordered section gets a file in offset order — and an out-of-order offset is refused unwritten.
    @Nested
    class Ordering {

        /// Replaces the former `concurrentAppends_allDurableAndReplayable`, whose order-insensitive
        /// `containsAll` accepted a reordered file as correct — it encoded the #1232 defect. Offsets are
        /// taken and appended inside one section (as the partition manager does); the fsync is awaited
        /// outside it. The file must hold exactly 0..N-1 in that order.
        @RepeatedTest(20)
        void concurrentAppends_fromOrderedSection_replayInOffsetOrder() throws InterruptedException {
            var wal = open("concurrent.wal");
            var threads = 4;
            var perThread = 25;
            var section = new ReentrantLock();
            var nextOffset = new long[]{0};
            var promises = new CopyOnWriteArrayList<Promise<Unit>>();
            var pool = Executors.newFixedThreadPool(threads);
            var start = new CountDownLatch(1);
            var done = new CountDownLatch(threads);

            IntStream.range(0, threads)
                     .forEach(_ -> pool.submit(() -> fireOrdered(wal, section, nextOffset, perThread, promises, start, done)));
            start.countDown();
            done.await(30, TimeUnit.SECONDS);
            promises.forEach(p -> p.await().onFailure(c -> fail(c.message())));
            pool.shutdownNow();
            wal.close();

            var records = replayAll(open("concurrent.wal"), -1L);

            assertThat(offsetsOf(records)).containsExactlyElementsOf(LongStream.range(0, threads * perThread).boxed().toList());
            records.forEach(r -> assertThat(new String(r.payload(), UTF_8)).isEqualTo("v" + r.offset()));
        }

        /// Un-awaited appends from one thread land in call order: the frame is written before `append`
        /// returns, never on a pooled task that a later call can overtake.
        @RepeatedTest(20)
        void unawaitedAppends_landInCallOrder() {
            var wal = open("pipelined.wal");
            var count = 500;
            var promises = LongStream.range(0, count)
                                     .mapToObj(offset -> wal.append(offset, ("v" + offset).getBytes(UTF_8), 1L))
                                     .toList();

            promises.forEach(p -> p.await().onFailure(c -> fail(c.message())));

            assertThat(offsetsOf(replayAll(wal, -1L))).containsExactlyElementsOf(LongStream.range(0, count).boxed().toList());
            wal.close();
        }

        @Test
        void append_writesFrameBeforeReturning() {
            var wal = open("sync-write.wal");

            wal.append(0L, payload(0), 1L);

            assertThat(wal.lastOffset()).as("frame written in the caller's thread, before the fsync resolves")
                                        .isEqualTo(0L);
            assertThat(offsetsOf(replayAll(wal, -1L))).containsExactly(0L);
            wal.close();
        }

        /// #2855: a commit that runs after close() must not mutate the directory (its force on the closed channel used to
        /// fail-stop the log and write the fail-stop mark, so @TempDir cleanup raced it).
        @Test
        void commitAfterClose_mutatesNoFile_andResolvesFromTheCloseTimeSync() throws IOException {
            var wal = open("commit-after-close.wal");
            var seq = wal.write(0L, payload(0), 1L).unwrap();

            wal.close();
            var before = listing();
            var commit = wal.commit(seq).await();

            assertThat(commit.isSuccess()).as("the close-time fsync covered the write").isTrue();
            assertThat(wal.failStopped()).isFalse();
            assertThat(listing()).isEqualTo(before);
        }

        /// #2855 (the wait): close() takes `writeLock` then `syncLock`, so an fsync in flight (modelled by holding `syncLock`)
        /// finishes before the channel closes. A close() that did not wait would close under the commit and leave the log
        /// to fail-stop on a closed channel. The closer thread's BLOCKED state is the observation, bounded by a deadline.
        @Test
        @Timeout(30)
        void close_blocksWhileAGroupCommitHoldsSyncLock_thenCompletesWithNoFailStopMark() throws Exception {
            var wal = open("close-waits.wal");
            var seq = wal.write(0L, payload(0), 1L).unwrap();
            var closer = new Thread(wal::close);
            Promise<Unit> commit;
            Thread.State whileHeld;
            boolean writableWhileHeld;

            synchronized (lockOf(wal, "syncLock")) {
                commit = wal.commit(seq);
                closer.start();
                whileHeld = awaitSettled(closer);
                writableWhileHeld = wal.writable().isSuccess();
            }

            closer.join();
            var commitResult = commit.await();

            assertThat(whileHeld).as("close() waits for the in-flight commit").isEqualTo(Thread.State.BLOCKED);
            assertThat(writableWhileHeld).as("the log is not closed while the commit is in flight").isTrue();
            assertThat(commitResult.isSuccess()).isTrue();
            assertThat(wal.failStopped()).isFalse();
            assertThat(listing()).noneMatch(name -> name.contains(".failstopped"));
        }

        /// #2855 (the refusal): a commit for a sequence the close-time force did not cover is refused with WAL_CLOSED, without
        /// forcing the closed channel -- which would fail-stop the log and write the mark beside a log that is gone.
        @Test
        void commitBeyondTheCloseTimeForce_isRefusedClosed_withoutFailStop() throws IOException {
            var wal = open("commit-beyond-close.wal");
            var seq = wal.write(0L, payload(0), 1L).unwrap();

            wal.close();
            var before = listing();
            var commit = wal.commit(seq + 1).await();

            assertThat(commit.isFailure()).as("seq %d was never written, so no close-time force covered it", seq + 1).isTrue();
            commit.onFailure(cause -> assertThat(cause).isEqualTo(AppendLog.WalError.General.WAL_CLOSED));
            assertThat(wal.failStopped()).isFalse();
            assertThat(listing()).isEqualTo(before);
        }

        private static Object lockOf(AppendLog wal, String name) throws ReflectiveOperationException {
            var field = AppendLog.class.getDeclaredField(name);

            field.setAccessible(true);
            return field.get(wal);
        }

        /// The thread's state once it has parked on a monitor or finished; fails the test past the deadline.
        private static Thread.State awaitSettled(Thread thread) throws InterruptedException {
            var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);

            while (thread.getState() != Thread.State.BLOCKED && thread.getState() != Thread.State.TERMINATED) {
                if (System.nanoTime() > deadline) {
                    fail("thread neither blocked nor finished: " + thread.getState());
                }
                Thread.sleep(2);
            }
            return thread.getState();
        }

        private List<String> listing() throws IOException {
            try (var files = Files.list(dir)) {
                return files.map(f -> f.getFileName() + ":" + fileLength(f)).sorted().toList();
            }
        }

        private static long fileLength(Path f) {
            try {
                return Files.size(f);
            } catch (IOException e) {
                return -1L;
            }
        }

        /// The write-side inverse of recovery's duplicate refusal: a non-increasing offset is refused
        /// with [AppendLog.WalError.OffsetRegression] and nothing is written.
        @Test
        void append_refusesNonIncreasingOffset_withoutWriting() {
            var wal = open("regression.wal");

            appendSync(wal, 5L, payload(5), 1L);
            var sizeBefore = wal.stats().sizeBytes();

            assertRefusedAsRegression(wal.append(5L, payload(5), 1L), 5L);
            assertRefusedAsRegression(wal.append(4L, payload(4), 1L), 4L);

            assertThat(wal.stats().sizeBytes()).isEqualTo(sizeBefore);
            assertThat(offsetsOf(replayAll(wal, -1L))).containsExactly(5L);
            appendSync(wal, 6L, payload(6), 1L);
            wal.close();
        }

        private static void assertRefusedAsRegression(Promise<Unit> append, long offset) {
            append.await()
                  .onSuccess(_ -> fail("offset %d does not follow 5 and must be refused".formatted(offset)))
                  .onFailure(cause -> assertThat(cause).isEqualTo(new AppendLog.WalError.OffsetRegression(offset, 5L)));
        }
    }

    /// A0b: a log that fail-stops tells its sink, once, naming the file and the cause; the appends it then refuses are not reports.
    @Nested
    class FailStopReport {
        @Test
        void failStop_reachesTheSinkOnce_withTheLogAndTheCause() {
            var reports = new CopyOnWriteArrayList<String>();
            var sink = new AppendLog.TornTailSink() {
                @Override
                public void accept(AppendLog.TornTail tornTail) {
                    fail("no torn tail in this log");
                }

                @Override
                public void failStopped(Path file, org.pragmatica.lang.Cause cause) {
                    reports.add(file.getFileName() + "|" + cause.message());
                }
            };
            var wal = AppendLog.open(file("failstop-sink.wal"), sink).unwrap();

            appendSync(wal, 0L, payload(0), 1L);
            var wrapper = injectForceFailingChannel(wal);

            wrapper.failWrites = true;
            wal.append(1L, payload(1), 1L).await().onSuccess(_ -> fail("the frame write was injected to fail"));
            restoreChannel(wal, wrapper);
            wal.append(2L, payload(2), 1L).await().onSuccess(_ -> fail("a fail-stopped log refuses appends"));

            assertThat(reports).as("one report for the fail-stop, none for the refused append").hasSize(1);
            assertThat(reports.getFirst()).startsWith("failstop-sink.wal|");
            wal.close();
        }
    }

    /// #1232 (ruling know 801a8b54e): a failed FRAME WRITE fail-stops the WAL exactly like a failed
    /// fsync. Otherwise a later frame that did land would leave a hole at the failed record's offset —
    /// the ring already assigned it — and recovery refuses a hole loudly rather than renumbering.
    @Nested
    class WriteFailure {

        @Test
        void failedFrameWrite_failStopsTheWal_soNoLaterFrameLeavesAGap() {
            var wal = open("write-failure.wal");

            appendSync(wal, 0L, payload(0), 1L);
            var wrapper = injectForceFailingChannel(wal);

            wrapper.failWrites = true;
            wal.append(1L, payload(1), 1L).await().onSuccess(_ -> fail("the frame write was injected to fail"));
            restoreChannel(wal, wrapper);

            wal.append(2L, payload(2), 1L)
               .await()
               .onSuccess(_ -> fail("a frame after a failed write would leave a hole at offset 1"))
               .onFailure(cause -> assertThat(cause).isInstanceOf(AppendLog.WalError.FailStopped.class));
            assertThat(wal.stats().failStopped()).isTrue();
            assertThat(wrapper.forceCalls).as("a failed write never reaches the fsync").hasValue(0);
            wal.close();

            var reopened = open("write-failure.wal");

            assertThat(offsetsOf(replayAll(reopened, -1L))).as("reopen recovers the contiguous prefix").containsExactly(0L);
            appendSync(reopened, 1L, payload(1), 1L);
            reopened.close();
        }

        /// A refused offset is NOT an I/O failure: nothing was written, so the WAL stays open.
        @Test
        void offsetRegression_doesNotFailStop() {
            var wal = open("regression-no-failstop.wal");

            appendSync(wal, 3L, payload(3), 1L);
            wal.append(3L, payload(3), 1L).await().onSuccess(_ -> fail("duplicate offset must be refused"));

            assertThat(wal.stats().failStopped()).isFalse();
            appendSync(wal, 4L, payload(4), 1L);
            wal.close();
        }
    }

    /// #634-7: fsync-failure injection. The channel is swapped (reflection, same package) for a
    /// delegate whose `force` throws — the one I/O primitive the durability claim rests on. The
    /// pins: no ack over a failed fsync, no retry of a failed force, fail-stop until reopen.
    @Nested
    class FsyncFailure {

        @Test
        void append_resolvesFailure_whenGroupCommitFsyncThrows() {
            var wal = open("fsync-fail.wal");
            var wrapper = injectForceFailingChannel(wal);

            wal.append(0L, payload(0), 1L)
               .await()
               .onSuccess(_ -> fail("append must not ack over a failed fsync"))
               .onFailure(cause -> assertThat(cause.message()).contains("injected fsync failure"));

            assertThat(wal.stats().fsyncCount()).as("a failed force is not a completed group commit").isZero();
            restoreChannel(wal, wrapper);
            wal.close();
        }

        // fsyncgate: after one failed force the OS may drop the covered dirty pages while clearing
        // the error, so a RETRIED force can falsely report durability. The channel is deliberately
        // RESTORED — a retry WOULD succeed here — and the append must still be refused, without
        // writing a byte or forcing anything.
        @Test
        void append_isRefused_afterFsyncFailure_evenWhenRetryWouldSucceed() {
            var wal = open("fail-stop.wal");

            appendSync(wal, 0L, payload(0), 1L);

            var wrapper = injectForceFailingChannel(wal);

            wal.append(1L, payload(1), 1L).await().onSuccess(_ -> fail("fsync was injected to fail"));
            restoreChannel(wal, wrapper);

            var sizeBefore = fileSize("fail-stop.wal");

            wal.append(2L, payload(2), 1L)
               .await()
               .onSuccess(_ -> fail("fail-stopped WAL must refuse appends"))
               .onFailure(cause -> assertThat(cause.message()).contains("fail-stopped"));

            assertThat(fileSize("fail-stop.wal")).as("a refused append writes nothing — on DISK, not per the accounting")
                                                 .isEqualTo(sizeBefore);
            assertThat(wal.stats().fsyncCount()).as("only the pre-failure commit completed").isEqualTo(1L);
            assertThat(wal.stats().failStopped()).as("the state is operator-visible").isTrue();
            wal.close();
        }

        // The fail-stop holds across the covered group, and specifically via the guard INSIDE
        // forceUpTo — the interleaving is forced: the first append parks INSIDE force (holding
        // syncLock, fail-stop not yet recorded), so the second append's entry check deterministically
        // passes; it writes and queues on syncLock. Releasing the gate makes the first force throw
        // and fail-stop; the second then acquires syncLock and can only have been refused by the
        // in-lock guard. Both fail, `force` is attempted exactly ONCE — never retried.
        @Test
        void pipelinedAppends_underFsyncFailure_bothFail_withSingleForceAttempt() {
            var wal = open("single-force.wal");
            var wrapper = injectGatedForceFailingChannel(wal);

            var first = wal.append(0L, payload(0), 1L);

            await(wrapper.forceEntered);
            var second = wal.append(1L, payload(1), 1L);

            wrapper.forceProceed.countDown();

            first.await().onSuccess(_ -> fail("first append must not ack"));
            second.await()
                  .onSuccess(_ -> fail("second append must not ack"))
                  .onFailure(cause -> assertThat(cause.message()).as("refused by the in-lock fail-stop guard")
                                                                 .contains("fail-stopped"));
            assertThat(wrapper.forceCalls.get()).as("a failed force is never retried").isEqualTo(1);
            restoreChannel(wal, wrapper);
            wal.close();
        }

        // A fail-stopped WAL still serves reads (a read is not a durability claim), and reopening
        // the file — the operator recovery action — recovers acked records and accepts appends.
        // close() on a fail-stopped WAL SKIPS the close-time force (that would be the forbidden
        // retry) and must still close the channel. Offset 1's FAILED append reappears on reopen
        // and that is CORRECT: its bytes were written (only the fsync failed), it was never acked,
        // and unacked-but-recovered records are at-least-once territory the layers above tolerate.
        @Test
        void reopen_afterFailStop_recoversAckedRecords_andAcceptsAppends() {
            var wal = open("fail-stop-reopen.wal");

            appendSync(wal, 0L, payload(0), 1L);

            var wrapper = injectForceFailingChannel(wal);

            wal.append(1L, payload(1), 1L).await().onSuccess(_ -> fail("fsync was injected to fail"));

            assertThat(offsetsOf(replayAll(wal, -1L))).as("reads still serve").containsExactly(0L, 1L);
            wal.close();
            assertThat(wrapper.forceCalls.get()).as("fail-stopped close skips the close-time force — the forbidden retry")
                                                .isEqualTo(1);
            assertThat(wrapper.delegate.isOpen()).as("the channel is still closed, not leaked").isFalse();

            var reopened = open("fail-stop-reopen.wal");

            assertThat(offsetsOf(replayAll(reopened, -1L))).as("acked record 0 survives; unacked 1 legitimately resurrects")
                                                           .containsExactly(0L, 1L);
            assertThat(reopened.stats().failStopped()).as("fail-stop is per-instance, cleared by reopen").isFalse();
            appendSync(reopened, 2L, payload(2), 1L);
            assertThat(reopened.lastOffset()).isEqualTo(2L);
            reopened.close();
        }

        // Close-time fsync failure on a HEALTHY (not fail-stopped) WAL: the force fails and the
        // channel must STILL be closed — the old force→flatMap→close chain skipped close() on a
        // force failure and leaked the channel.
        @Test
        void close_onHealthyWal_stillClosesChannel_whenCloseTimeFsyncFails() {
            var wal = open("close-leak.wal");

            appendSync(wal, 0L, payload(0), 1L);

            var wrapper = injectForceFailingChannel(wal);

            wal.close();

            assertThat(wrapper.forceCalls.get()).as("a healthy close still attempts the final fsync").isEqualTo(1);
            assertThat(wrapper.delegate.isOpen()).as("a failed close-time fsync must not leak the channel").isFalse();
        }

        // MAJOR review catch: without this gate, a threshold-crossing truncate would compact and
        // republish `syncedSeq = writtenSeq` — un-freezing the fail-stop and letting an in-flight
        // append ack over bytes the failed fsync may have dropped. Truncate must refuse instead.
        @Test
        void truncate_isRefused_afterFailStop_soCompactionCannotUnfreezeIt() {
            var wal = open("truncate-poisoned.wal");

            appendSync(wal, 0L, payload(0), 1L);

            var wrapper = injectForceFailingChannel(wal);

            wal.append(1L, payload(1), 1L).await().onSuccess(_ -> fail("fsync was injected to fail"));
            restoreChannel(wal, wrapper);

            wal.markSealed(0L);
            wal.truncate(0L)
               .onSuccess(_ -> fail("a fail-stopped WAL must refuse truncate"))
               .onFailure(cause -> assertThat(cause.message()).contains("fail-stopped"));
            wal.close();
        }

        // Compaction I/O failure is LOUD and leaves the live file intact — and does NOT fail-stop
        // the append path: a reclamation failure is not a durability failure. The temp path is made
        // unopenable (a directory sits on it), failing the compaction before any rename.
        @Test
        void truncate_failsLoudly_liveFileIntact_appendsUnaffected_whenTempUnwritable() throws IOException {
            var big = new byte[64 * 1024];
            var wal = open("compact-fail.wal");

            IntStream.range(0, 200).forEach(i -> appendSync(wal, i, big, 1L));
            Files.createDirectory(file("compact-fail.wal.compact"));

            var sizeBefore = Files.size(file("compact-fail.wal"));

            wal.markSealed(99L);
            wal.truncate(99L)
               .onSuccess(_ -> fail("compaction with an unwritable temp must fail"))
               .onFailure(cause -> assertThat(cause.message()).contains("WAL truncate failed"));

            assertThat(Files.size(file("compact-fail.wal"))).as("live file untouched").isEqualTo(sizeBefore);
            assertThat(offsetsOf(replayAll(wal, -1L))).as("watermark still filters replay").hasSize(100).first().isEqualTo(100L);
            appendSync(wal, 200L, payload(200), 1L);
            wal.close();
        }
    }

    /// #634-7: crash-mid-compaction. A live JVM cannot be killed inside `truncate`, so each test
    /// CONSTRUCTS the exact post-crash disk state of one window (the artifacts a SIGKILL would
    /// leave) and drives recovery over it — the same technique as the torn-write Recovery group.
    @Nested
    class CrashMidCompaction {

        // Window 1 — crash AFTER the temp is fully written+synced, BEFORE the rename. The temp
        // here is a complete VALID WAL (a decoy with different offsets): recovery must read only
        // the live file, no matter how plausible the temp looks.
        @Test
        void open_readsOnlyLiveFile_ignoringCompleteValidTemp() throws IOException {
            var wal = open("window1.wal");

            IntStream.range(0, 5).forEach(i -> appendSync(wal, i, payload(i), 1L));
            wal.close();

            var decoy = open("decoy.wal");

            IntStream.range(50, 53).forEach(i -> appendSync(decoy, i, payload(i), 1L));
            decoy.close();
            Files.copy(file("decoy.wal"), file("window1.wal.compact"));

            var reopened = open("window1.wal");

            assertThat(offsetsOf(replayAll(reopened, -1L))).containsExactly(0L, 1L, 2L, 3L, 4L);
            reopened.close();
        }

        // Window 2 — crash MID-temp-write: a torn temp beside the intact live file.
        @Test
        void open_unaffected_byTornTemp() throws IOException {
            var wal = open("window2.wal");

            IntStream.range(0, 5).forEach(i -> appendSync(wal, i, payload(i), 1L));
            wal.close();

            Files.write(file("window2.wal.compact"), new byte[]{0x01, 0x02, 0x03});

            var reopened = open("window2.wal");

            assertThat(offsetsOf(replayAll(reopened, -1L))).containsExactly(0L, 1L, 2L, 3L, 4L);
            assertThat(reopened.lastOffset()).isEqualTo(4L);
            reopened.close();
        }

        // A stale temp from a crashed compaction must not block the NEXT one: it is overwritten
        // (TRUNCATE_EXISTING) and consumed by the rename.
        @Test
        void nextCompaction_overwritesStaleTemp_andCompletes() throws IOException {
            var big = new byte[64 * 1024];
            var wal = open("stale-then-compact.wal");

            IntStream.range(0, 200).forEach(i -> appendSync(wal, i, big, 1L));
            Files.write(file("stale-then-compact.wal.compact"), new byte[]{0x0A, 0x0B});

            wal.markSealed(99L);
            wal.truncate(99L).onFailure(c -> fail(c.message()));

            assertThat(Files.notExists(file("stale-then-compact.wal.compact"))).as("temp consumed by the rename").isTrue();
            assertThat(offsetsOf(replayAll(wal, -1L))).hasSize(100).first().isEqualTo(100L);
            wal.close();

            assertThat(offsetsOf(replayAll(open("stale-then-compact.wal"), -1L))).hasSize(100);
        }

        // Window 3 — crash right AFTER the rename: the survivors must already be durable WITHOUT
        // the instance's close(), because the temp was force(true)'d BEFORE the rename. Simulated
        // per the Durability group's precedent: an independent WAL on the same file, first never
        // closed.
        @Test
        void survivors_durableImmediatelyAfterCompaction_withoutClose() {
            var big = new byte[64 * 1024];
            var wal = open("window3.wal");

            IntStream.range(0, 200).forEach(i -> appendSync(wal, i, big, 1L));
            wal.markSealed(99L);
            wal.truncate(99L).onFailure(c -> fail(c.message()));

            var independent = open("window3.wal");
            var survivors = offsetsOf(replayAll(independent, -1L));

            assertThat(survivors).hasSize(100).first().isEqualTo(100L);
            assertThat(survivors).last().isEqualTo(199L);
            assertThat(independent.lastOffset()).isEqualTo(199L);
            independent.close();
            wal.close();
        }
    }

    // === helpers ===

    private static final int WAL_HEADER_BYTES = 24;

    private AppendLog open(String name) {
        return AppendLog.open(file(name)).unwrap();
    }

    private Path file(String name) {
        return dir.resolve(name);
    }

    private long fileSize(String name) {
        try {
            return Files.size(file(name));
        } catch (IOException e) {
            return fail("file size read failed: " + e);
        }
    }

    private static void appendSync(AppendLog wal, long offset, byte[] payload, long ts) {
        wal.append(offset, payload, ts).await().onFailure(c -> fail(c.message()));
    }

    private static void fireOrdered(AppendLog wal,
                                    ReentrantLock section,
                                    long[] nextOffset,
                                    int count,
                                    List<Promise<Unit>> sink,
                                    CountDownLatch start,
                                    CountDownLatch done) {
        await(start);
        IntStream.range(0, count).forEach(_ -> sink.add(appendInSection(wal, section, nextOffset)));
        done.countDown();
    }

    private static Promise<Unit> appendInSection(AppendLog wal, ReentrantLock section, long[] nextOffset) {
        section.lock();
        try {
            var offset = nextOffset[0]++;

            return wal.append(offset, ("v" + offset).getBytes(UTF_8), 1L);
        } finally {
            section.unlock();
        }
    }

    private static void await(CountDownLatch latch) {
        try {
            latch.await(30, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            fail("interrupted while waiting on latch");
        }
    }

    private static List<WalRecord> replayAll(AppendLog wal, long afterOffset) {
        var records = new ArrayList<WalRecord>();
        wal.replay(afterOffset, records::add).onFailure(c -> fail(c.message()));
        return records;
    }

    private static Cause replayFailure(AppendLog wal, long afterOffset, List<WalRecord> delivered) {
        Cause failure = wal.replay(afterOffset, delivered::add).fold(cause -> cause, unit -> null);

        return failure;
    }

    private static List<Long> offsetsOf(List<WalRecord> records) {
        return records.stream().map(WalRecord::offset).collect(Collectors.toList());
    }

    private static void assertRecord(WalRecord record, long offset, long ts) {
        assertThat(record.offset()).isEqualTo(offset);
        assertThat(record.timestampMillis()).isEqualTo(ts);
        assertThat(record.payload()).isEqualTo(payload((int) offset));
    }

    private static byte[] payload(int i) {
        return ("payload-" + i).getBytes(UTF_8);
    }

    private static byte[] fixedPayload(int i) {
        return "payload-%02d".formatted(i).getBytes(UTF_8); // constant length for CRC byte targeting
    }

    private static void setFileLength(Path path, long length) throws IOException {
        try (var channel = FileChannel.open(path, StandardOpenOption.WRITE)) {
            channel.truncate(length);
        }
    }

    private static void flipByte(Path path, long position) throws IOException {
        try (var channel = FileChannel.open(path, StandardOpenOption.READ, StandardOpenOption.WRITE)) {
            var buf = ByteBuffer.allocate(1);
            channel.read(buf, position);
            buf.array()[0] ^= (byte) 0xFF;
            buf.flip();
            channel.write(buf, position);
        }
    }

    // === fsync-failure injection (reflection: the channel is the WAL's only I/O seam) ===

    private static ForceFailingChannel injectForceFailingChannel(AppendLog wal) {
        return injectChannel(wal, false);
    }

    private static ForceFailingChannel injectGatedForceFailingChannel(AppendLog wal) {
        return injectChannel(wal, true);
    }

    private static ForceFailingChannel injectChannel(AppendLog wal, boolean gated) {
        try {
            var field = channelField();
            var wrapper = new ForceFailingChannel((FileChannel) field.get(wal), gated);

            field.set(wal, wrapper);
            return wrapper;
        } catch (ReflectiveOperationException e) {
            return fail("channel injection failed: " + e);
        }
    }

    private static void restoreChannel(AppendLog wal, ForceFailingChannel wrapper) {
        try {
            channelField().set(wal, wrapper.delegate);
        } catch (ReflectiveOperationException e) {
            fail("channel restore failed: " + e);
        }
    }

    private static java.lang.reflect.Field channelField() throws NoSuchFieldException {
        var field = AppendLog.class.getDeclaredField("channel");

        field.setAccessible(true);
        return field;
    }

    /// Delegates every operation to the real channel except `force`, which counts the attempt and
    /// throws — so writes land normally and ONLY the durability step fails, the exact shape of a
    /// real fsync failure. `forceCalls` pins that a failed force is never retried. A GATED wrapper
    /// additionally parks inside `force` (holding the WAL's syncLock) until released — the handle
    /// tests need to arm a specific interleaving deterministically.
    private static final class ForceFailingChannel extends FileChannel {
        final FileChannel delegate;
        final AtomicInteger forceCalls = new AtomicInteger();
        final CountDownLatch forceEntered = new CountDownLatch(1);
        final CountDownLatch forceProceed;
        volatile boolean failWrites;

        ForceFailingChannel(FileChannel delegate, boolean gated) {
            this.delegate = delegate;
            this.forceProceed = new CountDownLatch(gated ? 1 : 0);
        }

        @Override
        public void force(boolean metaData) throws IOException {
            forceCalls.incrementAndGet();
            forceEntered.countDown();
            await(forceProceed);
            throw new IOException("injected fsync failure");
        }

        @Override
        public int read(ByteBuffer dst) throws IOException {
            return delegate.read(dst);
        }

        @Override
        public long read(ByteBuffer[] dsts, int offset, int length) throws IOException {
            return delegate.read(dsts, offset, length);
        }

        @Override
        public int read(ByteBuffer dst, long position) throws IOException {
            return delegate.read(dst, position);
        }

        @Override
        public int write(ByteBuffer src) throws IOException {
            return delegate.write(src);
        }

        @Override
        public long write(ByteBuffer[] srcs, int offset, int length) throws IOException {
            return delegate.write(srcs, offset, length);
        }

        @Override
        public int write(ByteBuffer src, long position) throws IOException {
            if (failWrites) {
                throw new IOException("injected write failure");
            }
            return delegate.write(src, position);
        }

        @Override
        public long position() throws IOException {
            return delegate.position();
        }

        @Override
        public FileChannel position(long newPosition) throws IOException {
            return delegate.position(newPosition);
        }

        @Override
        public long size() throws IOException {
            return delegate.size();
        }

        @Override
        public FileChannel truncate(long size) throws IOException {
            return delegate.truncate(size);
        }

        @Override
        public long transferTo(long position, long count, WritableByteChannel target) throws IOException {
            return delegate.transferTo(position, count, target);
        }

        @Override
        public long transferFrom(ReadableByteChannel src, long position, long count) throws IOException {
            return delegate.transferFrom(src, position, count);
        }

        @Override
        public MappedByteBuffer map(MapMode mode, long position, long size) throws IOException {
            return delegate.map(mode, position, size);
        }

        @Override
        public FileLock lock(long position, long size, boolean shared) throws IOException {
            return delegate.lock(position, size, shared);
        }

        @Override
        public FileLock tryLock(long position, long size, boolean shared) throws IOException {
            return delegate.tryLock(position, size, shared);
        }

        @Override
        protected void implCloseChannel() throws IOException {
            delegate.close();
        }
    }
}
