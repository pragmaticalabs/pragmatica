package org.pragmatica.storage;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.CRC32;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.io.FileError;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.fail;

/// Ruling C-A2-5 (table `a2-invariant-table.md` section 6): [AppendLog#endAt] is the one end decision. A reader may end an answer
/// after record `lastGood` only if `lastGood` reaches the process promise and the offset of the last tail-index entry the WAL
/// confirms; any other end is [AppendLog.WalError.LogDamaged]. [AppendLog#promisedHead] is the one formula for the promise a live
/// log makes: its last offset, or -1 when compaction emptied the file.
class AppendLogEndAtTest {
    private static final int HEADER_BYTES = 24;
    private static final int RECORDS = 10;
    private static final int PAYLOAD_BYTES = 1 << 20;
    private static final long STOP = 777L;
    private static final long FILE_BYTES = 999L;

    @TempDir
    Path dir;

    /// Corner 1: no promise and no hint, so there is nothing to fall short of, and any end is the end.
    @Test
    void endAt_noPromiseAndNoHint_ends() {
        assertThat(AppendLog.endAt(file(), STOP, FILE_BYTES, -1L, -1L).isSuccess()).isTrue();
    }

    /// Corner 2: below the promise is damage, at the promise is the end. Red under "the promise test dropped".
    @Test
    void endAt_lastGoodBelowThePromise_isDamage_atThePromise_ends() {
        assertDamaged(AppendLog.endAt(file(), STOP, FILE_BYTES, 3L, 4L));
        assertThat(AppendLog.endAt(file(), STOP, FILE_BYTES, 4L, 4L).isSuccess()).isTrue();
    }

    /// Corner 2, no valid record at all: -1 is below every promise of 0 or more.
    @Test
    void endAt_noGoodRecordUnderAPromiseOfZero_isDamage() {
        assertDamaged(AppendLog.endAt(file(), STOP, FILE_BYTES, -1L, 0L));
    }

    /// Corner 3: below the offset of the confirmed hint is damage, at it is the end. Red under "the hint test dropped".
    @Test
    void endAt_lastGoodBelowTheConfirmedHint_isDamage_atTheHint_ends() {
        hintedLog(5);

        assertDamaged(AppendLog.endAt(file(), STOP, FILE_BYTES, 4L, -1L));
        assertThat(AppendLog.endAt(file(), STOP, FILE_BYTES, 5L, -1L).isSuccess()).isTrue();
    }

    /// Corner 3, counter-pin: a hint the WAL does not confirm (no frame carries offset 99 at that position) is no hint.
    @Test
    void endAt_hintTheWalDoesNotConfirm_isNoHint() {
        hintedLog(99);

        assertThat(AppendLog.endAt(file(), STOP, FILE_BYTES, 4L, -1L).isSuccess()).isTrue();
    }

    /// Corner 4: at or above both the promise and the hint, the end stands.
    @Test
    void endAt_lastGoodAboveThePromiseAndTheHint_ends() {
        hintedLog(5);

        assertThat(AppendLog.endAt(file(), STOP, FILE_BYTES, 9L, 7L).isSuccess()).isTrue();
    }

    /// The hint is read ONLY when the promise has not decided. The sidecar names a frame of a WAL that is absent, so reading the hint
    /// fails with ReadFailed; with the promise already unmet the answer is LogDamaged, and with the promise met it IS ReadFailed
    /// (the positive control: the hint would have been read).
    @Test
    void endAt_promiseAlreadyDecides_theHintIsNotRead() {
        writeIdx(file(), entry(5, 0));

        assertDamaged(AppendLog.endAt(file(), STOP, FILE_BYTES, 2L, 5L));

        var read = AppendLog.endAt(file(), STOP, FILE_BYTES, 9L, 5L);

        assertThat(read.isFailure()).as("read=%s", read).isTrue();
        read.onFailure(cause -> assertThat(cause).isInstanceOf(FileError.ReadFailed.class));
    }

    /// A fresh log promises nothing.
    @Test
    void promisedHead_freshLog_isMinusOne() {
        var log = AppendLog.open(file()).unwrap();

        assertThat(log.promisedHead()).isEqualTo(-1L);
        log.close();
    }

    /// Appends 0..9 promise 9.
    @Test
    void promisedHead_afterAppends_isTheLastOffset() {
        var log = appended();

        assertThat(log.promisedHead()).isEqualTo(9L);
        log.close();
    }

    /// Sealed and compacted through 9, the file is emptied (`writePosition` 0, `lastOffset` left at 9) and promises nothing. Red
    /// under "promisedHead ignores lastCompactedUpto".
    @Test
    void promisedHead_compactedThroughTheHead_emptiedFile_isMinusOne() throws IOException {
        var log = appended();

        log.markSealed(9L);
        log.truncate(9L).onFailure(c -> fail(c.message()));
        assertThat(Files.size(file())).as("compaction emptied the WAL").isZero();
        assertThat(log.promisedHead()).isEqualTo(-1L);
        log.close();
    }

    /// Compacted through 4 only, records 5..9 remain and the head is still promised.
    @Test
    void promisedHead_compactedThroughFour_isStillTheHead() throws IOException {
        var log = appended();
        var before = Files.size(file());

        log.markSealed(4L);
        log.truncate(4L).onFailure(c -> fail(c.message()));
        assertThat(Files.size(file())).as("compaction rewrote the WAL").isLessThan(before).isPositive();
        assertThat(log.promisedHead()).isEqualTo(9L);
        log.close();
    }

    private AppendLog appended() {
        var log = AppendLog.open(file()).unwrap();
        var payload = new byte[PAYLOAD_BYTES];

        // Ten 1 MiB records pass the 8 MiB compaction threshold, so a truncate rewrites the file.
        for (var offset = 0L; offset < RECORDS; offset++) {
            log.append(offset, payload, 1L).await().onFailure(c -> fail(c.message()));
        }

        return log;
    }

    private void hintedLog(long hintOffset) {
        var log = AppendLog.open(file()).unwrap();

        for (var offset = 0L; offset < RECORDS; offset++) {
            log.append(offset, new byte[100], 1L).await().onFailure(c -> fail(c.message()));
        }

        log.close();
        writeIdx(file(), entry(hintOffset, framePositions(file()).get(5)));
    }

    private static void assertDamaged(Result<Unit> result) {
        assertThat(result.isFailure()).as("result=%s", result).isTrue();
        result.onFailure(AppendLogEndAtTest::assertIsLogDamaged);
    }

    private static void assertIsLogDamaged(Cause cause) {
        assertThat(cause).isInstanceOf(AppendLog.WalError.LogDamaged.class);
        var damaged = (AppendLog.WalError.LogDamaged) cause;

        assertThat(damaged.position()).isEqualTo(STOP);
        assertThat(damaged.fileBytes()).isEqualTo(FILE_BYTES);
    }

    private Path file() {
        return dir.resolve("0.wal");
    }

    private static List<Long> framePositions(Path wal) {
        var buf = ByteBuffer.wrap(read(wal)).order(ByteOrder.BIG_ENDIAN);
        var positions = new ArrayList<Long>();

        while (buf.remaining() >= HEADER_BYTES) {
            var at = buf.position();
            var length = buf.getInt();

            positions.add((long) at);
            buf.position(at + HEADER_BYTES + length);
        }

        return positions;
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

    private static void writeIdx(Path wal, byte[] entry) {
        var name = wal.getFileName().toString();

        try {
            Files.write(wal.resolveSibling(name.substring(0, name.length() - ".wal".length()) + ".idx"), entry);
        } catch (IOException e) {
            throw new AssertionError(e);
        }
    }

    private static byte[] read(Path path) {
        try {
            return Files.readAllBytes(path);
        } catch (IOException e) {
            throw new AssertionError(e);
        }
    }
}
