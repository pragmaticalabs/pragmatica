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
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.io.FileOps;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.fail;

/// Ruling C-A2-5: the end of a read of the log is decided by the one end rule against what the process promised. Two sites enforce the
/// promise and are pinned here (#4097 verifier mutants vb and vc):
///
///  - compaction passes the log's own `promisedHead()`: damage ABOVE the last confirmed hint (or with no hint at all) but at or below
///    `lastOffset` refuses with `LogDamaged`, the file untouched, so no promised record is dropped (vb);
///  - the boot open with a published process promise ends the tail scan through the same rule even when the scan runs cleanly to the
///    end of the file, on the hinted path and on the full-scan path (vc).
class AppendLogPromiseEndTest {
    private static final int HEADER_BYTES = 24;

    @TempDir
    Path dir;

    // === compaction promise (vb) ===

    /// No tail-index entry at all: only the promise can refuse the damaged frame 150, because the hint half reads `-1`.
    @Test
    void compaction_damageWithNoHint_refusesAndDropsNoRecord() {
        var log = openWithDamageAboveTheHint(false);
        var size = sizeOf(file());

        log.markSealed(99L);

        var outcome = log.truncate(99L);

        log.close();

        assertThat(failureOf(outcome)).as("compaction outcome %s", outcome)
                                                               .isInstanceOf(AppendLog.WalError.LogDamaged.class);
        assertThat(sizeOf(file())).as("the refused compaction leaves the file as it was").isEqualTo(size);
    }

    /// A confirmed hint at frame 20 sits BELOW the damage at frame 150: the hint is satisfied (`lastGood` 149 >= 20), so only the
    /// promise (`lastOffset` 199) refuses.
    @Test
    void compaction_damageAboveTheLastConfirmedHint_refusesAndDropsNoRecord() {
        var log = openWithDamageAboveTheHint(true);
        var size = sizeOf(file());

        log.markSealed(99L);

        var outcome = log.truncate(99L);

        log.close();

        assertThat(failureOf(outcome)).as("compaction outcome %s", outcome)
                                                               .isInstanceOf(AppendLog.WalError.LogDamaged.class);
        assertThat(sizeOf(file())).as("the refused compaction leaves the file as it was").isEqualTo(size);
    }

    // === boot promise (vc) ===

    /// Hinted path: the tail from the hint scans cleanly to the end of the file, yet the process promised a higher offset.
    @Test
    void open_hintedTailCleanButBelowThePromise_failsLogDamaged() {
        writeLog(10, 1000);
        writeIdx(file(), entry(5, framePositions(file()).get(5)));

        assertThat(openWithPromise(20L)).isInstanceOf(AppendLog.WalError.LogDamaged.class);
    }

    /// Full-scan path (no sidecar): the whole file scans cleanly, yet the process promised a higher offset.
    @Test
    void open_fullScanCleanButBelowThePromise_failsLogDamaged() {
        writeLog(10, 1000);
        deleteIdx(file());

        assertThat(openWithPromise(20L)).isInstanceOf(AppendLog.WalError.LogDamaged.class);
    }

    /// Control, hinted: the promise equals the last offset, so the open succeeds.
    @Test
    void open_hintedTailReachingThePromise_opens() {
        writeLog(10, 1000);
        writeIdx(file(), entry(5, framePositions(file()).get(5)));

        assertThat(openWithPromise(9L)).as("a promise at the last offset is kept").isNull();
    }

    /// Control, full scan: the promise equals the last offset, so the open succeeds.
    @Test
    void open_fullScanReachingThePromise_opens() {
        writeLog(10, 1000);
        deleteIdx(file());

        assertThat(openWithPromise(9L)).as("a promise at the last offset is kept").isNull();
    }

    // === fixtures ===

    /// 200 frames of 64 KiB closed, the sidecar replaced by `hint` (frame 20) or removed, the log reopened over the intact file (head
    /// 199), then frame 150 damaged on disk under the open log.
    private AppendLog openWithDamageAboveTheHint(boolean hint) {
        writeLog(200, 64 * 1024);
        deleteIdx(file());

        if (hint) {
            writeIdx(file(), entry(20, framePositions(file()).get(20)));
        }

        var log = AppendLog.open(file()).unwrap();

        assertThat(log.lastOffset()).as("the open recovers to the head").isEqualTo(199L);
        corruptFrame(file(), framePositions(file()).get(150));

        return log;
    }

    /// The failure of a boot open with `processPromise`, `null` when it opens (the log is closed again).
    private Cause openWithPromise(long processPromise) {
        var opened = AppendLog.open(file(), AppendLog.TornTailSink.logOnly(), FileOps::writeBytesForced, FileOps::writeBytesForced, processPromise);
        var failure = opened.fold(cause -> cause, log -> null);

        opened.onSuccess(AppendLog::close);

        return failure;
    }

    private static Cause failureOf(Result<Unit> outcome) {
        return outcome.fold(cause -> cause, unit -> null);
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

    private static byte[] entry(long offset, long filePos) {
        var buf = ByteBuffer.allocate(TailIndex.ENTRY_BYTES).order(ByteOrder.BIG_ENDIAN);

        buf.putLong(offset);
        buf.putLong(filePos);
        var crc = new CRC32();

        crc.update(buf.array(), 0, 16);
        buf.putInt((int) crc.getValue());

        return buf.array();
    }

    private static Path idxOf(Path wal) {
        var name = wal.getFileName().toString();

        return wal.resolveSibling(name.substring(0, name.length() - ".wal".length()) + ".idx");
    }

    private static void writeIdx(Path wal, byte[] entry) {
        try {
            Files.write(idxOf(wal), entry);
        } catch (IOException e) {
            throw new AssertionError(e);
        }
    }

    private static void deleteIdx(Path wal) {
        try {
            Files.deleteIfExists(idxOf(wal));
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
