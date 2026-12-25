package org.pragmatica.storage;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.zip.CRC32;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Result;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.fail;

/// Ruling C-A2-1: a read of the log that meets damage inside `[0, writePosition)` fails `LogDamaged`; it never returns success with a
/// prefix shorter than the log. An open from a tail-index hint leaves damage below the hint in place (E2), so every reader that
/// stops early on a bad frame is exercised here against such a file: the replay, the read-only inspect and the read-only range read.
/// The compaction refuses such a file (E2), and so does a suffix cut; only a discard of the whole log empties it.
class AppendLogDamageBelowHintTest {
    private static final int HEADER_BYTES = 24;

    @TempDir
    Path dir;

    /// F2: a length field below the hint damaged to run past EOF. The replay starts below `writePosition`, so it fails `LogDamaged`.
    @Test
    void replay_lengthOverrunBelowTheHint_failsLogDamaged() {
        hintedLogWithDamage(true);
        var log = AppendLog.open(file()).unwrap();
        var delivered = new ArrayList<Long>();
        Cause failure = log.replay(-1, record -> delivered.add(record.offset())).fold(cause -> cause, unit -> null);
        var last = log.lastOffset();

        log.close();

        assertThat(last).as("a hinted open recovers to frame 9").isEqualTo(9L);
        assertThat(failure).as("replay delivered %s and returned success", delivered).isInstanceOf(AppendLog.WalError.LogDamaged.class);
    }

    /// F6: the file is shorter than `writePosition` at a frame boundary (pages lost under a live log): the replay loop ends on the
    /// size check, not on a bad frame, and still returns success short.
    @Test
    void replay_fileShorterThanTheWrittenPositionAtAFrameBoundary_failsLogDamaged() {
        writeLog(10, 1000);
        var positions = framePositions(file());
        var log = AppendLog.open(file()).unwrap();

        truncateTo(file(), positions.get(6));
        var delivered = new ArrayList<Long>();
        Cause failure = log.replay(-1, record -> delivered.add(record.offset())).fold(cause -> cause, unit -> null);

        log.close();

        assertThat(failure).as("replay delivered %s and returned success", delivered).isInstanceOf(AppendLog.WalError.LogDamaged.class);
    }

    /// F3: inspect over CRC damage below the hint, after a hinted open, must not report a head short of the open log's head.
    @Test
    void inspect_crcDamageBelowTheHint_doesNotSucceedShort() {
        hintedLogWithDamage(false);
        var log = AppendLog.open(file()).unwrap();
        var last = log.lastOffset();

        log.close();
        var extent = AppendLog.inspect(file());

        assertThat(last).isEqualTo(9L);
        assertThat(extent.isFailure() || extent.unwrap().headOffset() == last).as("inspect=%s while open's head=%d", extent, last).isTrue();
    }

    /// C-A2-3: the same file, read-only, fails exactly as open's hint dictates: the bad frame starts below the hint.
    @Test
    void inspect_crcDamageBelowTheHint_failsLogDamagedAtTheBadFrame() {
        hintedLogWithDamage(false);
        var size = sizeOf(file());
        var extent = AppendLog.inspect(file());

        assertThat(extent.isFailure()).as("inspect=%s", extent).isTrue();
        extent.onFailure(cause -> assertThat(cause).isEqualTo(new AppendLog.WalError.LogDamaged(file(), framePositions(file()).get(2), size)));
    }

    /// C-A2-3, the counter-pin: a bad frame ABOVE the hint is the torn end, as open cuts it; inspect reports the prefix.
    @Test
    void inspect_crcDamageAboveTheHint_isTheTornEnd() {
        writeLog(10, 1000);
        var positions = framePositions(file());

        corruptFrame(file(), positions.get(7));
        writeIdx(file(), entry(5, positions.get(5)));
        var extent = AppendLog.inspect(file());

        assertThat(extent.isSuccess()).as("inspect=%s", extent).isTrue();
        assertThat(extent.unwrap().headOffset()).isEqualTo(6L);
        assertThat(extent.unwrap().validBytes()).isEqualTo(positions.get(7));
    }

    /// C-A2-3, the counter-pin: a hint the WAL does not confirm is not used (open falls back to the full scan), so the bad frame
    /// below it is the torn end.
    @Test
    void inspect_crcDamageBelowAHintTheWalDoesNotConfirm_isTheTornEnd() {
        writeLog(10, 1000);
        var positions = framePositions(file());

        corruptFrame(file(), positions.get(2));
        writeIdx(file(), entry(99, positions.get(5)));
        var extent = AppendLog.inspect(file());

        assertThat(extent.isSuccess()).as("inspect=%s", extent).isTrue();
        assertThat(extent.unwrap().headOffset()).isEqualTo(1L);
    }

    /// A discard of the whole log has no prefix to measure, so the damaged log is emptied and takes appends from 0 again.
    @Test
    void discardAll_emptiesADamagedLog() {
        hintedLogWithDamage(false);
        var log = AppendLog.open(file()).unwrap();
        var cut = log.discardAll();
        var last = log.lastOffset();

        append(log, 0, 1, 1000);
        log.close();
        var reopened = AppendLog.open(file()).unwrap();
        var delivered = new ArrayList<Long>();

        reopened.replay(-1, record -> delivered.add(record.offset())).unwrap();
        reopened.close();

        assertThat(cut.isSuccess()).as("cut=%s", cut).isTrue();
        assertThat(last).isEqualTo(-1L);
        assertThat(delivered).containsExactly(0L);
    }

    /// The counter-pin: a suffix cut that keeps nothing is refused like every other cut, and the file is left as it was.
    @Test
    void truncateSuffix_keepingNothing_refusesADamagedLog() {
        hintedLogWithDamage(false);

        assertCutRefused(-1L);
    }

    /// Damage on both sides of the cut point: frame 2 would be kept, frame 4 would be cut.
    @Test
    void truncateSuffix_damageBelowAndAboveTheCut_failsLogDamaged_fileUnchanged() {
        hintedLogWithDamage(false);
        corruptFrame(file(), framePositions(file()).get(4));

        assertCutRefused(3L);
    }

    @Test
    void truncateSuffix_keepingTheFirstRecord_refusesADamagedLog() {
        hintedLogWithDamage(false);
        var size = sizeOf(file());
        var log = AppendLog.open(file()).unwrap();
        Cause failure = log.truncateSuffix(0L).fold(cause -> cause, unit -> null);

        log.close();

        assertThat(failure).isInstanceOf(AppendLog.WalError.LogDamaged.class);
        assertThat(sizeOf(file())).isEqualTo(size);
    }

    /// F5: the static range read over a length overrun below the hint, after a hinted open, must not return a short page as success.
    @Test
    void readRange_lengthOverrunBelowTheHint_doesNotSucceedShort() {
        hintedLogWithDamage(true);
        var log = AppendLog.open(file()).unwrap();

        log.close();
        var page = AppendLog.readRange(file(), 0, 100, 0, AppendLog.NO_HELD_BOUND);

        assertThat(page.isFailure()).as("page=%s", page.map(p -> p.records().stream().map(AppendLog.WalRecord::offset).toList())).isTrue();
    }

    /// C-A2-4: a bad frame ABOVE the hint but at or below the highest offset the caller has acknowledged as durable is damage, not the
    /// torn end: the read fails `LogDamaged` at the frame, never returns offsets 0..k.
    @Test
    void readRange_badFrameAboveTheHintBelowTheHeldBound_failsLogDamaged() {
        var positions = hintedLogWithDamageAboveTheHint();
        var page = AppendLog.readRange(file(), 0, 100, 0, 9);

        assertDamagedAt(page, positions.get(7));
    }

    /// C-A2-4: the bound equal to the bad frame's own offset names a record at or after the bad frame: damage.
    @Test
    void readRange_heldBoundAtTheBadFramesOwnOffset_failsLogDamaged() {
        var positions = hintedLogWithDamageAboveTheHint();
        var page = AppendLog.readRange(file(), 0, 100, 0, 7);

        assertDamagedAt(page, positions.get(7));
    }

    /// C-A2-4, the counter-pin: the bound at the last intact record (6) lies before the bad frame, so the bad frame is above every
    /// bound: the torn end, the intact prefix is the page.
    @Test
    void readRange_badFrameAboveEveryBound_isTheTornEnd() {
        var positions = hintedLogWithDamageAboveTheHint();
        var page = AppendLog.readRange(file(), 0, 100, 0, 6);

        assertThat(page.isSuccess()).as("page=%s", page).isTrue();
        assertThat(page.unwrap().records()).extracting(AppendLog.WalRecord::offset)
                  .containsExactly(0L, 1L, 2L, 3L, 4L, 5L, 6L);
        assertThat(page.unwrap().endPosition()).isEqualTo(positions.get(7));
    }

    /// C-A2-4, boot semantics: a reader that has acknowledged nothing has only the hint, and the bad frame is above it.
    @Test
    void readRange_withNoHeldBound_theBadFrameAboveTheHintIsTheTornEnd() {
        hintedLogWithDamageAboveTheHint();
        var page = AppendLog.readRange(file(), 0, 100, 0, AppendLog.NO_HELD_BOUND);

        assertThat(page.isSuccess()).as("page=%s", page).isTrue();
        assertThat(page.unwrap().records()).hasSize(7);
    }

    /// C-A2-4: a scan resumed from a remembered position meets a torn frame at once. The record before it is `fromOffset - 1`, so a
    /// bound at that record leaves the frame above every bound (the empty page that ends a paged catch-up), and a bound above it
    /// makes the frame damage.
    @Test
    void readRange_resumedAtTheBadFrame_isJudgedByTheRecordBeforeIt() {
        var positions = hintedLogWithDamageAboveTheHint();
        var atTheEnd = AppendLog.readRange(file(), 7, 100, positions.get(7), 6);
        var behindTheBound = AppendLog.readRange(file(), 7, 100, positions.get(7), 9);

        assertThat(atTheEnd.isSuccess()).as("page=%s", atTheEnd).isTrue();
        assertThat(atTheEnd.unwrap().records()).isEmpty();
        assertDamagedAt(behindTheBound, positions.get(7));
    }

    /// Frame 7 of ten damaged above a hint at frame 5 that the WAL confirms, so the open-time rule alone calls it torn.
    private List<Long> hintedLogWithDamageAboveTheHint() {
        writeLog(10, 1000);
        var positions = framePositions(file());

        corruptFrame(file(), positions.get(7));
        writeIdx(file(), entry(5, positions.get(5)));

        return positions;
    }

    private void assertDamagedAt(Result<AppendLog.RangePage> page, long position) {
        assertThat(page.isFailure()).as("page=%s",
                                        page.map(p -> p.records()
                                                       .stream()
                                                       .map(AppendLog.WalRecord::offset)
                                                       .toList()))
                  .isTrue();
        page.onFailure(cause -> assertThat(cause).isEqualTo(new AppendLog.WalError.LogDamaged(file(),
                                                                                              position,
                                                                                              sizeOf(file()))));
    }

    /// F4 (keptPrefix): a suffix cut over CRC damage below the hint fails `LogDamaged` and leaves the file as it was. Without the
    /// `intact` check the kept prefix would end at the damage and the cut would drop every record above it.
    @Test
    void truncateSuffix_crcDamageBelowTheHint_failsLogDamaged_fileUnchanged() {
        hintedLogWithDamage(false);
        var size = sizeOf(file());
        var log = AppendLog.open(file()).unwrap();
        Cause failure = log.truncateSuffix(7).fold(cause -> cause, unit -> null);

        log.close();

        assertThat(failure).isInstanceOf(AppendLog.WalError.LogDamaged.class);
        assertThat(sizeOf(file())).isEqualTo(size);
    }

    /// F4 (collectSurvivors): compaction over CRC damage below the hint rewrites nothing. Without the `intact` check the survivors
    /// would end at the damage and the rewrite would drop every record above it.
    @Test
    void compaction_crcDamageBelowTheHint_dropsNoRecord() {
        var wal = AppendLog.open(file()).unwrap();

        append(wal, 0, 200, 64 * 1024);
        wal.close();
        corruptFrame(file(), framePositions(file()).get(150));
        var size = sizeOf(file());
        var log = AppendLog.open(file()).unwrap();

        assertThat(log.lastOffset()).as("a hinted open recovers to the head").isEqualTo(199L);
        log.markSealed(99L);
        var outcome = log.truncate(99L);

        log.close();

        assertThat(sizeOf(file())).as("compaction outcome %s", outcome).isEqualTo(size);
    }

    // === helpers ===
    private void assertCutRefused(long keepThrough) {
        var before = read(file());
        var log = AppendLog.open(file()).unwrap();
        Cause failure = log.truncateSuffix(keepThrough).fold(cause -> cause, unit -> null);
        var last = log.lastOffset();

        log.close();

        assertThat(failure).isInstanceOf(AppendLog.WalError.LogDamaged.class);
        assertThat(last).isEqualTo(9L);
        assertThat(read(file())).isEqualTo(before);
    }


    /// Ten 1000-byte frames closed, one frame damaged (frame 2) and a hand-made index entry at frame 5: a hinted open leaves the damage.
    private void hintedLogWithDamage(boolean lengthOverrun) {
        writeLog(10, 1000);
        var positions = framePositions(file());

        if (lengthOverrun) {
            writeInt(file(), positions.get(2), 0x7FFF0000);
        } else {
            corruptFrame(file(), positions.get(2));
        }

        writeIdx(file(), entry(5, positions.get(5)));
    }

    private void writeLog(int count, int payloadBytes) {
        var log = AppendLog.open(file()).unwrap();

        append(log, 0, count, payloadBytes);
        log.close();
    }

    private static void append(AppendLog log, int from, int count, int payloadBytes) {
        for (var i = from; i < from + count; i++) {
            var payload = new byte[payloadBytes];

            Arrays.fill(payload, (byte) (1 + i));
            log.append(i, payload, i).await().onFailure(cause -> fail(cause.message()));
        }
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

    private static void corruptFrame(Path wal, long position) {
        try (var channel = FileChannel.open(wal, StandardOpenOption.READ, StandardOpenOption.WRITE)) {
            var at = position + HEADER_BYTES + 10;
            var one = ByteBuffer.allocate(1);

            channel.read(one, at);
            one.flip();
            channel.write(ByteBuffer.wrap(new byte[]{(byte) (one.get() ^ 0x7F)}), at);
        } catch (IOException e) {
            throw new AssertionError(e);
        }
    }

    private static void writeInt(Path wal, long position, int value) {
        try (var channel = FileChannel.open(wal, StandardOpenOption.WRITE)) {
            channel.write(ByteBuffer.allocate(4).order(ByteOrder.BIG_ENDIAN).putInt(0, value), position);
        } catch (IOException e) {
            throw new AssertionError(e);
        }
    }

    private static void truncateTo(Path wal, long length) {
        try (var channel = FileChannel.open(wal, StandardOpenOption.WRITE)) {
            channel.truncate(length);
        } catch (IOException e) {
            throw new AssertionError(e);
        }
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

    private static long sizeOf(Path path) {
        try {
            return Files.size(path);
        } catch (IOException e) {
            throw new AssertionError(e);
        }
    }

    private Path file() {
        return dir.resolve("p.wal");
    }
}
