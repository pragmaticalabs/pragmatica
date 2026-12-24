package org.pragmatica.storage;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.zip.CRC32;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.pragmatica.lang.Result;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.fail;

/// #1759 (I-27, CTO D2/D3/D4): [AppendLog#readRange], the READ-ONLY scan a held-unmaterialized replica serves catch-up from.
/// Five records, offset i holding payload "event-i" (frame = 24-byte header + payload). A page continues from the previous
/// page's end position; a bad frame below the tail-index hint (C-A2-3) fails the whole page, one at or above it, or in a log with no
/// hint, is the torn end of the log; nothing on disk changes.
class AppendLogReadRangeTest {
    private static final int HEADER = 24;
    private static final int RECORDS = 5;

    @TempDir
    Path dir;

    private Path file;
    private long[] ends;

    @BeforeEach
    void writeFiveRecords() {
        file = dir.resolve("p.wal");
        ends = new long[RECORDS];
        var log = AppendLog.open(file).unwrap();
        var position = 0L;

        for (var i = 0; i < RECORDS; i++) {
            log.append(i, payload(i), 1_000L + i).await().onFailure(c -> fail(c.message()));
            position += HEADER + payload(i).length;
            ends[i] = position;
        }
        log.close();
    }

    @Test
    void readRange_pagesTheLogInOffsetOrder_eachPageContinuingFromTheLastOnesEndPosition() throws Exception {
        var first = AppendLog.readRange(file, 0, 2, 0, AppendLog.NO_HELD_BOUND).unwrap();
        var second = AppendLog.readRange(file, 2, 2, first.endPosition(), AppendLog.NO_HELD_BOUND).unwrap();
        var third = AppendLog.readRange(file, 4, 2, second.endPosition(), AppendLog.NO_HELD_BOUND).unwrap();

        assertThat(offsets(first)).containsExactly(0L, 1L);
        assertThat(first.endPosition()).isEqualTo(ends[1]);
        assertThat(offsets(second)).containsExactly(2L, 3L);
        assertThat(second.endPosition()).isEqualTo(ends[3]);
        assertThat(offsets(third)).containsExactly(4L);
        assertThat(third.endPosition()).isEqualTo(Files.size(file));
        assertThat(third.records().getFirst().payload()).isEqualTo(payload(4));
        assertThat(third.records().getFirst().timestampMillis()).isEqualTo(1_004L);
    }

    @Test
    void readRange_fromAnOffset_skipsTheRecordsBelowIt() {
        assertThat(offsets(AppendLog.readRange(file, 3, 10, 0, AppendLog.NO_HELD_BOUND).unwrap())).containsExactly(3L, 4L);
        assertThat(offsets(AppendLog.readRange(file, 9, 10, 0, AppendLog.NO_HELD_BOUND).unwrap())).isEmpty();
    }

    @Test
    void readRange_aCrcMismatchBelowTheHintBeforeThePageIsFull_failsTheWholePage_neverAValidPrefix() throws Exception {
        flipByteAt(ends[1] + HEADER + 1);
        hintAtFrame(3);

        var damaged = AppendLog.readRange(file, 0, 10, 0, AppendLog.NO_HELD_BOUND);

        assertDamagedAt(damaged, ends[1]);
        assertThat(offsets(AppendLog.readRange(file, 0, 2, 0, AppendLog.NO_HELD_BOUND).unwrap())).as("a page filled before the damage is served")
                                                                     .containsExactly(0L, 1L);
    }

    @Test
    void readRange_aHeaderCrcMismatchBelowTheHint_failsThePage() throws Exception {
        flipByteAt(ends[2] + 5);
        hintAtFrame(4);

        assertDamagedAt(AppendLog.readRange(file, 0, 10, 0, AppendLog.NO_HELD_BOUND), ends[2]);
    }

    /// A2 (CTO): a torn FINAL frame ends the log; the intact prefix is the page.
    @Test
    void readRange_aTornHeaderAtTheTail_endsTheLog_theIntactPrefixIsServed() throws Exception {
        Files.write(file, new byte[]{0, 0, 0, 40, 1, 2, 3}, StandardOpenOption.APPEND);

        var page = AppendLog.readRange(file, 3, 10, 0, AppendLog.NO_HELD_BOUND).unwrap();

        assertThat(offsets(page)).containsExactly(3L, 4L);
        assertThat(page.endPosition()).as("where the torn frame starts").isEqualTo(ends[4]);
    }

    @Test
    void readRange_aCompleteHeaderWhosePayloadIsCutShortAtTheTail_endsTheLog() throws Exception {
        var header = new byte[HEADER];

        header[3] = 40;
        Files.write(file, header, StandardOpenOption.APPEND);
        Files.write(file, new byte[]{1, 2, 3}, StandardOpenOption.APPEND);

        var page = AppendLog.readRange(file, 0, 10, 0, AppendLog.NO_HELD_BOUND).unwrap();

        assertThat(offsets(page)).containsExactly(0L, 1L, 2L, 3L, 4L);
        assertThat(page.endPosition()).isEqualTo(ends[4]);
    }

    @Test
    void readRange_aPayloadCutShortAtTheTail_endsTheLog_theIntactPrefixIsServed() throws Exception {
        var bytes = Files.readAllBytes(file);

        Files.write(file, Arrays.copyOf(bytes, (int) ends[4] - 2));

        var page = AppendLog.readRange(file, 0, 10, 0, AppendLog.NO_HELD_BOUND).unwrap();

        assertThat(offsets(page)).containsExactly(0L, 1L, 2L, 3L);
        assertThat(page.endPosition()).isEqualTo(ends[3]);
    }

    /// B3 (verifier): an empty payload is a valid record, the last frame included -- exactly one header long, not torn.
    @Test
    void readRange_aZeroLengthPayloadAsTheLastFrame_isServedAsARecord() throws Exception {
        var log = AppendLog.open(file).unwrap();

        log.append(RECORDS, new byte[0], 2_000L).await().onFailure(c -> fail(c.message()));
        log.close();

        var page = AppendLog.readRange(file, 4, 10, 0, AppendLog.NO_HELD_BOUND).unwrap();

        assertThat(offsets(page)).containsExactly(4L, 5L);
        assertThat(page.records().getLast().payload()).isEmpty();
        assertThat(page.endPosition()).isEqualTo(Files.size(file));
    }

    /// The same frame cut one byte short is a torn header: the log ends before it.
    @Test
    void readRange_aZeroLengthLastFrameCutOneByteShort_endsTheLogBeforeIt() throws Exception {
        var log = AppendLog.open(file).unwrap();

        log.append(RECORDS, new byte[0], 2_000L).await().onFailure(c -> fail(c.message()));
        log.close();
        Files.write(file, Arrays.copyOf(Files.readAllBytes(file), (int) ends[RECORDS - 1] + HEADER - 1));

        var page = AppendLog.readRange(file, 4, 10, 0, AppendLog.NO_HELD_BOUND).unwrap();

        assertThat(offsets(page)).containsExactly(4L);
        assertThat(page.endPosition()).isEqualTo(ends[RECORDS - 1]);
    }

    /// C-A2-3: a bad frame at or above the hint is the torn end of the log, as open treats it, whether or not it fits the file.
    @Test
    void readRange_aCrcMismatchInTheFinalFullFrameAboveTheHint_endsTheLog_theIntactPrefixIsServed() throws Exception {
        flipByteAt(ends[4] - 1);
        hintAtFrame(3);

        var page = AppendLog.readRange(file, 0, 10, 0, AppendLog.NO_HELD_BOUND).unwrap();

        assertThat(offsets(page)).containsExactly(0L, 1L, 2L, 3L);
        assertThat(page.endPosition()).isEqualTo(ends[3]);
    }

    /// A log with no hint has nothing below which a bad frame is damage: open's full scan cuts at the first one.
    @Test
    void readRange_aCrcMismatchInALogWithNoHint_endsTheLog_theIntactPrefixIsServed() throws Exception {
        flipByteAt(ends[1] + HEADER + 1);

        var page = AppendLog.readRange(file, 0, 10, 0, AppendLog.NO_HELD_BOUND).unwrap();

        assertThat(offsets(page)).containsExactly(0L, 1L);
        assertThat(page.endPosition()).isEqualTo(ends[1]);
    }

    /// A hint the WAL does not confirm (here: its frame carries another offset) is not used, as open does not use it: the bad frame
    /// below it is the torn end.
    @Test
    void readRange_aBadFrameBelowAHintTheWalDoesNotConfirm_endsTheLog() throws Exception {
        flipByteAt(ends[1] + HEADER + 1);
        writeIdx(entry(99, ends[2]));

        assertThat(offsets(AppendLog.readRange(file, 0, 10, 0, AppendLog.NO_HELD_BOUND).unwrap())).containsExactly(0L, 1L);
    }

    /// The length is not covered by the frame CRC: a negative one on an empty-payload frame passes the CRC and must be
    /// refused by the length guard, not allocated. With a hint above it, it is damage.
    @Test
    void readRange_aNegativeLengthOnAnEmptyPayloadFrameBelowTheHint_failsThePage_notAnAllocationError() throws Exception {
        var log = AppendLog.open(file).unwrap();

        log.append(RECORDS, new byte[0], 2_000L).await().onFailure(c -> fail(c.message()));
        log.append(RECORDS + 1, payload(RECORDS + 1), 2_001L).await().onFailure(c -> fail(c.message()));
        log.close();
        var bytes = Files.readAllBytes(file);

        Arrays.fill(bytes, (int) ends[RECORDS - 1], (int) ends[RECORDS - 1] + 4, (byte) 0xFF);
        Files.write(file, bytes);
        writeIdx(entry(RECORDS + 1, ends[RECORDS - 1] + HEADER));

        assertDamagedAt(AppendLog.readRange(file, RECORDS, 10, ends[RECORDS - 1], AppendLog.NO_HELD_BOUND), ends[RECORDS - 1]);
    }

    @Test
    void rangePage_copiesItsRecords_soALaterChangeToTheSourceListDoesNotShowThrough() {
        var source = new ArrayList<AppendLog.WalRecord>();

        source.add(new AppendLog.WalRecord(0, 1L, payload(0)));
        var page = new AppendLog.RangePage(source, 7L);

        source.clear();

        assertThat(page.records()).hasSize(1);
    }

    @Test
    void readRange_aLogThatWasNeverCreated_isAnEmptyPage_andStaysUncreated() {
        var missing = dir.resolve("never.wal");

        assertThat(AppendLog.readRange(missing, 0, 10, 0, AppendLog.NO_HELD_BOUND).unwrap()).isEqualTo(AppendLog.RangePage.EMPTY);
        assertThat(Files.exists(missing)).isFalse();
    }

    @Test
    void readRange_changesNothingOnDisk_evenOverATornTail() throws Exception {
        Files.write(file, new byte[]{0, 0, 0, 40, 1}, StandardOpenOption.APPEND);
        var before = Files.readAllBytes(file);
        var modified = Files.getLastModifiedTime(file);
        var listing = listing();

        AppendLog.readRange(file, 0, 2, 0, AppendLog.NO_HELD_BOUND).onFailure(c -> fail(c.message()));
        assertThat(offsets(AppendLog.readRange(file, 0, 10, 0, AppendLog.NO_HELD_BOUND).unwrap())).containsExactly(0L, 1L, 2L, 3L, 4L);

        assertThat(Files.readAllBytes(file)).isEqualTo(before);
        assertThat(Files.getLastModifiedTime(file)).isEqualTo(modified);
        assertThat(listing()).isEqualTo(listing);
    }

    private void assertDamagedAt(Result<AppendLog.RangePage> page, long position) throws Exception {
        var size = Files.size(file);

        page.onSuccess(read -> fail("expected LogDamaged, got " + offsets(read)))
            .onFailure(cause -> assertThat(cause).isEqualTo(new AppendLog.WalError.LogDamaged(file, position, size)));
    }

    /// A hand-made sidecar with one entry for the frame that holds offset `frame` (frame `i` of the five records holds offset `i`).
    private void hintAtFrame(int frame) throws Exception {
        writeIdx(entry(frame, frame == 0
                              ? 0
                              : ends[frame - 1]));
    }

    private void writeIdx(byte[] entry) throws Exception {
        var name = file.getFileName().toString();

        Files.write(file.resolveSibling(name.substring(0, name.length() - ".wal".length()) + ".idx"), entry);
    }

    private static byte[] entry(long offset, long filePos) {
        var buf = ByteBuffer.allocate(TailIndex.ENTRY_BYTES).order(ByteOrder.BIG_ENDIAN);

        buf.putLong(offset);
        buf.putLong(filePos);
        var crc = new CRC32();

        crc.update(buf.array(), 0, 16);
        buf.putInt((int) crc.getValue());

        return buf.array();
    }

    private void flipByteAt(long position) throws Exception {
        var bytes = Files.readAllBytes(file);

        bytes[(int) position] ^= 0x5A;
        Files.write(file, bytes);
    }

    private List<String> listing() throws Exception {
        try (var entries = Files.list(dir)) {
            return entries.map(path -> path.getFileName().toString()).sorted().toList();
        }
    }

    private static List<Long> offsets(AppendLog.RangePage page) {
        return page.records().stream().map(AppendLog.WalRecord::offset).toList();
    }

    private static byte[] payload(int i) {
        return ("event-" + i).getBytes();
    }
}
