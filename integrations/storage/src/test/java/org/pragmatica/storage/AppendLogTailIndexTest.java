package org.pragmatica.storage;

import java.io.ByteArrayOutputStream;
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
import org.pragmatica.storage.AppendLog.TornTail;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.fail;

/// The sparse tail index sidecar `<stem>.idx` (streams A2, d-05, ruling C-A2-1): one `(offset, filePos)` entry per 64 KiB of WAL,
/// each with its own CRC, a HINT that lets open scan from the last valid entry instead of byte 0.
///
/// The format is pinned here by a test-side codec that shares nothing with the main code: an entry is 20 bytes, big-endian,
/// `u64 offset, u64 filePos, u32 crc32(offset || filePos)`. The invariant under test: recovery never skips or invents a record,
/// and a hint is only a hint. Frame size is `24 + payload` (`u32 len, u64 offset, u64 timestamp, u32 crc`).
class AppendLogTailIndexTest {
    private static final int HEADER_BYTES = 24;
    private static final int ENTRY_BYTES = 20;
    private static final int SMALL = 1000;
    private static final int SPAN_PAYLOAD = 32 * 1024;

    @TempDir
    Path dir;

    // === the writer ===

    /// One entry per 64 KiB span, each at a frame boundary carrying that frame's offset.
    @Test
    void writer_indexesOneEntryPerSpan_atFrameBoundaries() {
        writeLog(file(), 12, SPAN_PAYLOAD);

        var positions = framePositions(file());
        var entries = decodeValid(readIdx(file()));

        assertThat(entries).as("12 frames of 32 KiB fill six 64 KiB spans: an entry at the first frame to start in each of spans 1 to 5").hasSize(5);
        for (var entry : entries) {
            assertThat(positions).contains(entry.filePos());
            assertThat(entry.offset()).isEqualTo(positions.indexOf(entry.filePos()));
        }
    }

    // === the failing inputs: each must recover what a full scan recovers (or surface LogDamaged for E2) ===

    /// (a) the last entry points past EOF: full scan, not a walk back to the previous entry.
    @Test
    void lastEntryPastEof_fallsBackToTheFullScan() {
        writeLog(file(), 10, SMALL);

        var positions = framePositions(file());

        corruptFrame(file(), positions.get(1));
        writeIdx(file(), entry(3, positions.get(3)), entry(8, sizeOf(file()) + 500));

        var recovered = recoverAll(file());

        assertThat(recovered.offsets()).as("a full scan stops at the damaged frame 1").containsExactly(0L);
        assertThat(recovered.lastOffset()).isEqualTo(0L);
        assertThat(recovered.torn()).hasSize(1);
    }

    /// (b) the last entry is not frame-aligned.
    @Test
    void lastEntryNotFrameAligned_fallsBackToTheFullScan() {
        writeLog(file(), 10, SMALL);

        var positions = framePositions(file());

        corruptFrame(file(), positions.get(1));
        writeIdx(file(), entry(3, positions.get(3)), entry(5, positions.get(5) + 7));

        var recovered = recoverAll(file());

        assertThat(recovered.offsets()).containsExactly(0L);
        assertThat(recovered.lastOffset()).isEqualTo(0L);
    }

    /// (c) a suffix cut, then re-appended records over the cut range: open recovers what a full scan recovers.
    @Test
    void cutThenReappend_recoversTheFullScanSet() {
        var wal = AppendLog.open(file()).unwrap();

        append(wal, 0, 12, SPAN_PAYLOAD, (byte) 1);
        wal.truncateSuffix(4).onFailure(c -> fail(c.message()));
        append(wal, 5, 6, SPAN_PAYLOAD / 2, (byte) 2);
        wal.close();

        var withIndex = recoverAll(file());
        var withoutIndex = recoverAll(copyWithoutIndex(file()));

        assertThat(withIndex.offsets()).containsExactlyElementsOf(withoutIndex.offsets());
        assertThat(withIndex.lastOffset()).isEqualTo(withoutIndex.lastOffset()).isEqualTo(10L);
    }

    /// E3: the suffix cut drops every entry whose `filePos` is at or above the kept end.
    @Test
    void suffixCut_dropsEveryEntryAtOrAboveTheKeptEnd() {
        var wal = AppendLog.open(file()).unwrap();

        append(wal, 0, 12, SPAN_PAYLOAD, (byte) 1);
        assertThat(decodeValid(readIdx(file()))).as("the five entries of the 12-frame log").hasSize(5);
        wal.truncateSuffix(1).onFailure(c -> fail(c.message()));

        assertThat(sizeOf(file())).isEqualTo(2L * (HEADER_BYTES + SPAN_PAYLOAD));
        assertThat(decodeValid(readIdx(file()))).as("both entries lie at or above the kept end").isEmpty();
        wal.close();
    }

    @Test
    void suffixCut_keepsEntriesBelowTheKeptEnd() {
        var wal = AppendLog.open(file()).unwrap();

        append(wal, 0, 12, SPAN_PAYLOAD, (byte) 1);
        var before = decodeValid(readIdx(file()));

        wal.truncateSuffix(4).onFailure(c -> fail(c.message()));
        var keptEnd = sizeOf(file());
        var after = decodeValid(readIdx(file()));

        assertThat(before).hasSize(5);
        assertThat(after).as("only entries below the kept end of %d remain".formatted(keptEnd))
                         .allSatisfy(entry -> assertThat(entry.filePos()).isLessThan(keptEnd))
                         .isNotEmpty();
        wal.close();
    }

    /// (d) a torn last index write: the partial entry is ignored and the previous one is the hint. The frame damaged BELOW that
    /// hint stays (E2), which a full scan would have cut; the head proves the hint was used.
    @Test
    void tornLastIndexWrite_usesThePreviousEntry() {
        writeLog(file(), 10, SMALL);

        var positions = framePositions(file());

        corruptFrame(file(), positions.get(2));
        var torn = Arrays.copyOf(entry(7, positions.get(7)), ENTRY_BYTES - 6);

        writeIdx(file(), entry(3, positions.get(3)), torn);

        var recovered = recoverAll(file());

        assertThat(recovered.lastOffset()).as("hint at frame 3 used; damage at frame 2 below it is left in place").isEqualTo(9L);
        assertThat(recovered.torn()).isEmpty();
    }

    /// (d) the last entry fails its CRC: the previous valid entry is the hint, and above it today's torn-tail cut and report apply.
    @Test
    void badCrcLastEntry_usesThePreviousValidEntry() {
        writeLog(file(), 10, SMALL);

        var positions = framePositions(file());

        corruptFrame(file(), positions.get(5));
        var badCrc = entry(7, positions.get(7));

        badCrc[ENTRY_BYTES - 1] ^= 0x5A;
        writeIdx(file(), entry(3, positions.get(3)), badCrc);

        var recovered = recoverAll(file());

        assertThat(recovered.lastOffset()).as("scan from frame 3 stops at the damaged frame 5; frame 7's entry has a bad CRC").isEqualTo(4L);
        assertThat(recovered.torn()).hasSize(1);
        assertThat(recovered.torn().getFirst().validEnd()).isEqualTo(positions.get(5));
        assertThat(sizeOf(file())).as("the torn tail above the hint is cut").isEqualTo(positions.get(5));
    }

    /// An entry whose frame carries another offset is rejected even when its CRC and position are right: full scan.
    @Test
    void entryWhoseFrameHasAnotherOffset_fallsBackToTheFullScan() {
        writeLog(file(), 10, SMALL);

        var positions = framePositions(file());

        corruptFrame(file(), positions.get(1));
        writeIdx(file(), entry(99, positions.get(5)));

        var recovered = recoverAll(file());

        assertThat(recovered.offsets()).containsExactly(0L);
        assertThat(recovered.lastOffset()).isEqualTo(0L);
    }

    /// E2, C-A2-1 (1): a frame corrupted below the hint is left in place, never cut silently. A range read that reaches it fails
    /// `LogDamaged`; a read that starts at the hint still reads the records above it.
    @Test
    void damageBelowTheHint_isKept_andARangeReadOverItFailsLogDamaged() {
        writeLog(file(), 10, SMALL);

        var positions = framePositions(file());
        var size = sizeOf(file());

        corruptFrame(file(), positions.get(2));
        writeIdx(file(), entry(5, positions.get(5)));

        var recovered = recoverAll(file());

        assertThat(recovered.lastOffset()).as("open recovered from the hint, so the head is frame 9").isEqualTo(9L);
        assertThat(recovered.torn()).as("nothing was cut").isEmpty();
        assertThat(sizeOf(file())).isEqualTo(size);
        Cause failure = AppendLog.readRange(file(), 0, 100, 0, AppendLog.NO_HELD_BOUND).fold(cause -> cause, page -> null);

        assertThat(failure).isEqualTo(new AppendLog.WalError.LogDamaged(file(), positions.get(2), size));

        var above = AppendLog.readRange(file(), 5, 100, positions.get(5), AppendLog.NO_HELD_BOUND).unwrap();

        assertThat(above.records()).extracting(AppendLog.WalRecord::offset).containsExactly(5L, 6L, 7L, 8L, 9L);
    }

    /// E2 through the writer's own index, with no hand-made entry.
    @Test
    void damageBelowTheLastWrittenEntry_isKept() {
        writeLog(file(), 12, SPAN_PAYLOAD);

        var positions = framePositions(file());

        corruptFrame(file(), positions.get(1));

        var recovered = recoverAll(file());

        assertThat(recovered.lastOffset()).isEqualTo(11L);
        assertThat(AppendLog.readRange(file(), 0, 100, 0, AppendLog.NO_HELD_BOUND).isFailure()).isTrue();
    }

    /// (f) C-A2-1 (2): the hint frame itself is corrupted: the full scan runs, with the same record set and the same torn-tail
    /// report as an open with no index at all.
    @Test
    void hintFrameCorrupted_fullScanWithTheSameReportAsNoIndex() {
        writeLog(file(), 10, SMALL);

        var positions = framePositions(file());

        corruptFrame(file(), positions.get(5));
        var bare = copyWithoutIndex(file());

        writeIdx(file(), entry(5, positions.get(5)));

        var withIndex = recoverAll(file());
        var withoutIndex = recoverAll(bare);

        assertThat(withIndex.offsets()).containsExactlyElementsOf(withoutIndex.offsets());
        assertThat(withIndex.lastOffset()).isEqualTo(withoutIndex.lastOffset()).isEqualTo(4L);
        assertThat(withIndex.torn()).hasSize(1);
        assertThat(withIndex.torn().getFirst().validEnd()).isEqualTo(withoutIndex.torn().getFirst().validEnd());
        assertThat(withIndex.torn().getFirst().fileBytes()).isEqualTo(withoutIndex.torn().getFirst().fileBytes());
        assertThat(withIndex.torn().getFirst().lastValidOffset()).isEqualTo(withoutIndex.torn().getFirst().lastValidOffset());
    }

    // === compaction rebuilds the index for the compacted file (C-A2-1 enforcer 3) ===

    /// Compact, then reopen with no full scan: every entry on disk names a frame of the CURRENT file with its offset, every
    /// survivor reads, and the reopen starts from the hint (damage below it is not read, so nothing is cut).
    @Test
    void compaction_rebuildsTheIndex_andAReopenStartsFromItsHint() {
        compactedLog();

        var positions = framePositions(file());
        var entries = decodeValid(readIdx(file()));

        assertThat(entries).as("the compacted file is indexed").isNotEmpty();
        for (var entry : entries) {
            assertThat(positions).as("entry %s names a frame of the compacted file", entry).contains(entry.filePos());
            assertThat(entry.offset()).as("entry %s carries the offset of its frame", entry).isEqualTo(100L + positions.indexOf(entry.filePos()));
        }
        assertThat(recoverAll(file()).offsets()).hasSize(100).startsWith(100L).endsWith(199L);

        corruptFrame(file(), positions.get(1));
        var hinted = recoverAll(file());

        assertThat(hinted.torn()).as("open recovered from the hint: nothing below it was read or cut").isEmpty();
        assertThat(hinted.lastOffset()).isEqualTo(199L);
    }

    /// Crash after the index step, before the rename: the pre-compaction file with the index of the compacted layout. The open
    /// recovers what a full scan recovers and accepts no hint (damage below the foreign hint is cut exactly as with no index).
    @Test
    void crashAfterTheIndexStep_beforeTheRename_recoversTheFullScanSet() {
        var pre = compactedLog();
        var crash = crashState("index-then-crash", pre.resolve("p.wal"), idxOf(file()));

        assertThat(decodeValid(readIdx(crash))).as("control: the foreign index is present").isNotEmpty();
        assertRecoversAsTheFullScan(crash);
    }

    /// Crash after the rename, before the index step: the compacted file with the index of the pre-compaction layout.
    @Test
    void crashAfterTheRename_beforeTheIndexStep_recoversTheFullScanSet() {
        var pre = compactedLog();
        var crash = crashState("rename-then-crash", file(), idxOf(pre.resolve("p.wal")));

        assertThat(decodeValid(readIdx(crash))).as("control: the foreign index is present").isNotEmpty();
        assertRecoversAsTheFullScan(crash);
    }

    /// Writes 200 frames of 64 KiB (12.5 MiB, past the compaction threshold), copies the log and its sidecar to `pre/`, then
    /// seals and truncates through 99 so the log compacts to 100 survivors. Returns the `pre/` directory.
    private Path compactedLog() {
        var wal = AppendLog.open(file()).unwrap();

        append(wal, 0, 200, 64 * 1024, (byte) 3);
        assertThat(decodeValid(readIdx(file()))).as("a 12.5 MiB log is indexed").isNotEmpty();
        var pre = dir.resolve("pre");

        copy(file(), pre.resolve("p.wal"));
        copy(idxOf(file()), pre.resolve("p.idx"));
        wal.markSealed(99L);
        wal.truncate(99L).onFailure(c -> fail(c.message()));
        assertThat(sizeOf(file())).as("the truncate compacted").isLessThan(200L * (HEADER_BYTES + 64 * 1024));
        wal.close();

        return pre;
    }

    private Path crashState(String name, Path walSource, Path idxSource) {
        var wal = dir.resolve(name).resolve("p.wal");

        copy(walSource, wal);
        copy(idxSource, idxOf(wal));

        return wal;
    }

    /// Corrupts the second frame (below any hint), then compares the open of `crash` with the open of the same bytes with no
    /// sidecar; afterwards every entry left on disk names a frame of `crash` with its offset.
    private void assertRecoversAsTheFullScan(Path crash) {
        corruptFrame(crash, framePositions(crash).get(1));
        var bare = dir.resolve("bare-" + crash.getParent().getFileName()).resolve("p.wal");

        copy(crash, bare);
        var recovered = recoverAll(crash);
        var fullScan = recoverAll(bare);

        assertThat(recovered.offsets()).isEqualTo(fullScan.offsets());
        assertThat(recovered.lastOffset()).isEqualTo(fullScan.lastOffset());
        assertThat(recovered.torn()).extracting(TornTail::validEnd).as("no hint was accepted: the damage was cut as with no index")
                                    .isEqualTo(fullScan.torn().stream().map(TornTail::validEnd).toList())
                                    .isNotEmpty();
        var positions = framePositions(crash);

        for (var entry : decodeValid(readIdx(crash))) {
            assertThat(positions).as("entry %s left on disk names a frame of the current file", entry).contains(entry.filePos());
        }
    }

    // === the index is a hint: an unusable sidecar costs speed, never the log ===

    @Test
    void unusableIndexPath_theLogStillAppendsAndRecovers() throws IOException {
        Files.createDirectory(dir.resolve("p.idx"));

        writeLog(file(), 12, SPAN_PAYLOAD);

        assertThat(recoverAll(file()).offsets()).hasSize(12);
    }

    /// `deleteFiles` removes the sidecar with the log, so a log later created at the same path starts without a stale hint.
    @Test
    void deleteFiles_removesTheIndexSidecar() {
        var wal = AppendLog.open(file()).unwrap();

        append(wal, 0, 12, SPAN_PAYLOAD, (byte) 1);
        wal.close();
        assertThat(idxOf(file())).exists();
        wal.deleteFiles().onFailure(c -> fail(c.message()));

        assertThat(idxOf(file())).doesNotExist();
    }

    /// C-A2-1: a replay never returns success with a prefix shorter than the log. Open from the hint leaves the damage in place
    /// (the base cuts it, so its replay succeeds with the two records before it); the replay then reaches it and fails.
    @Test
    void replay_overDamageBelowTheHint_deliversThePrefixThenFailsLogDamaged() {
        writeLog(file(), 10, SMALL);

        var positions = framePositions(file());
        var size = sizeOf(file());

        corruptFrame(file(), positions.get(2));
        writeIdx(file(), entry(5, positions.get(5)));

        var log = AppendLog.open(file()).unwrap();
        var delivered = new ArrayList<Long>();
        Cause failure = log.replay(-1, record -> delivered.add(record.offset())).fold(cause -> cause, unit -> null);

        log.close();

        assertThat(failure).isEqualTo(new AppendLog.WalError.LogDamaged(file(), positions.get(2), size));
        assertThat(delivered).containsExactly(0L, 1L);
    }

    // === helpers ===

    private record Entry(long offset, long filePos) {}

    private record Recovered(List<Long> offsets, long lastOffset, List<TornTail> torn) {}

    private Recovered recoverAll(Path wal) {
        var torn = new ArrayList<TornTail>();
        var log = AppendLog.open(wal, torn::add).unwrap();
        var offsets = new ArrayList<Long>();

        // Damage that open left in place below the hint ends the replay with LogDamaged (C-A2-1) after the prefix before it; any other failure is a bug.
        log.replay(-1, record -> offsets.add(record.offset())).onFailure(c -> assertThat(c).isInstanceOf(AppendLog.WalError.LogDamaged.class));
        var lastOffset = log.lastOffset();

        log.close();

        return new Recovered(offsets, lastOffset, torn);
    }

    private void writeLog(Path wal, int count, int payloadBytes) {
        var log = AppendLog.open(wal).unwrap();

        append(log, 0, count, payloadBytes, (byte) 1);
        log.close();
    }

    private static void append(AppendLog log, int from, int count, int payloadBytes, byte fill) {
        for (var i = from; i < from + count; i++) {
            var payload = new byte[payloadBytes];

            Arrays.fill(payload, (byte) (fill + i));
            log.append(i, payload, i).await().onFailure(c -> fail(c.message()));
        }
    }

    /// The start of every valid frame, read straight from the file.
    private static List<Long> framePositions(Path wal) {
        var bytes = read(wal);
        var buf = ByteBuffer.wrap(bytes).order(ByteOrder.BIG_ENDIAN);
        var positions = new ArrayList<Long>();

        while (buf.remaining() >= HEADER_BYTES) {
            var at = buf.position();
            var length = buf.getInt();

            positions.add((long) at);
            buf.position(at + HEADER_BYTES + length);
        }

        return positions;
    }

    /// Flips a payload byte of the frame at `position`: its CRC no longer matches, its length still fits the file.
    private static void corruptFrame(Path wal, long position) {
        try (var channel = FileChannel.open(wal, StandardOpenOption.READ, StandardOpenOption.WRITE)) {
            var at = position + HEADER_BYTES + 10;
            var one = ByteBuffer.allocate(1);

            channel.read(one, at);
            one.flip();
            var flipped = ByteBuffer.wrap(new byte[]{(byte) (one.get() ^ 0x7F)});

            channel.write(flipped, at);
        } catch (IOException e) {
            throw new AssertionError(e);
        }
    }

    private static void copy(Path from, Path to) {
        try {
            Files.createDirectories(to.getParent());
            Files.copy(from, to);
        } catch (IOException e) {
            throw new AssertionError(e);
        }
    }

    private Path copyWithoutIndex(Path wal) {
        var other = dir.resolve("bare").resolve("p.wal");

        try {
            Files.createDirectories(other.getParent());
            Files.copy(wal, other);
        } catch (IOException e) {
            throw new AssertionError(e);
        }

        return other;
    }

    private static byte[] entry(long offset, long filePos) {
        var buf = ByteBuffer.allocate(ENTRY_BYTES).order(ByteOrder.BIG_ENDIAN);

        buf.putLong(offset);
        buf.putLong(filePos);
        var crc = new CRC32();

        crc.update(buf.array(), 0, 16);
        buf.putInt((int) crc.getValue());

        return buf.array();
    }

    private static List<Entry> decodeValid(byte[] idx) {
        var entries = new ArrayList<Entry>();

        for (var at = 0; at + ENTRY_BYTES <= idx.length; at += ENTRY_BYTES) {
            var slice = Arrays.copyOfRange(idx, at, at + ENTRY_BYTES);
            var buf = ByteBuffer.wrap(slice).order(ByteOrder.BIG_ENDIAN);
            var offset = buf.getLong();
            var filePos = buf.getLong();

            if (Arrays.equals(slice, entry(offset, filePos))) {
                entries.add(new Entry(offset, filePos));
            }
        }

        return entries;
    }

    private static Path idxOf(Path wal) {
        var name = wal.getFileName().toString();

        return wal.resolveSibling(name.substring(0, name.length() - ".wal".length()) + ".idx");
    }

    private static byte[] readIdx(Path wal) {
        return Files.exists(idxOf(wal))
               ? read(idxOf(wal))
               : new byte[0];
    }

    private static void writeIdx(Path wal, byte[]... entries) {
        var out = new ByteArrayOutputStream();

        for (var entry : entries) {
            out.writeBytes(entry);
        }

        try {
            Files.write(idxOf(wal), out.toByteArray());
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
