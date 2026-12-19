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

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.pragmatica.lang.Result;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.fail;

/// Ruling C-A2-5 (table `a2-invariant-table.md` section 6), storage rows: a reader of a WAL file may end an answer after record `L`
/// without failing only if `L` is at or above what the caller has promised (here the `heldBound` of [AppendLog#readRange]); any
/// other end is [AppendLog.WalError.LogDamaged]. The ends below are the two that the page loop of the range scan leaves WITHOUT
/// classifying them: a torn header at the end of the file, and a file that ends exactly at a frame boundary. Five records 0..4,
/// bound 4 published; frame 4 is the one the bound promises.
class AppendLogEndClassificationTest {
    private static final int HEADER_BYTES = 24;
    private static final int RECORDS = 5;

    @TempDir
    Path dir;

    /// F1: the header of frame 4 is cut to 10 bytes. The records before it are 0..3, below the promised 4: damage at frame 4's start.
    @Test
    void readRange_tornHeaderAtTheFramePromisedByTheBound_failsLogDamaged() {
        var positions = fiveRecords();

        truncateTo(file(), positions.get(4) + 10);
        assertDamagedAt(AppendLog.readRange(file(), 0, 100, 0, 4), positions.get(4));
    }

    /// F1 EOF: the file ends exactly at frame 4's start, so frame 4 is gone entirely.
    @Test
    void readRange_fileEndingWhereThePromisedFrameStarts_failsLogDamaged() {
        var positions = fiveRecords();

        truncateTo(file(), positions.get(4));
        assertDamagedAt(AppendLog.readRange(file(), 0, 100, 0, 4), positions.get(4));
    }

    /// Row 3, unchanged: the same torn header with the bound at 3 (frame 4 is above every promise) is the torn end.
    @Test
    void readRange_tornHeaderAboveTheBound_isTheTornEnd() {
        var positions = fiveRecords();

        truncateTo(file(), positions.get(4) + 10);
        var page = AppendLog.readRange(file(), 0, 100, 0, 3);

        assertThat(page.isSuccess()).as("page=%s", page).isTrue();
        assertThat(offsets(page.unwrap())).containsExactly(0L, 1L, 2L, 3L);
    }

    /// Row 2, unchanged: a payload cut short below the bound fails (the classified exit; the controls of F1 around it).
    @Test
    void readRange_payloadCutShortAtThePromisedFrame_failsLogDamaged() {
        var positions = fiveRecords();

        truncateTo(file(), positions.get(4) + HEADER_BYTES + 10);
        assertDamagedAt(AppendLog.readRange(file(), 0, 100, 0, 4), positions.get(4));
    }

    private static void assertDamagedAt(Result<AppendLog.RangePage> page, long position) {
        assertThat(page.isFailure()).as("page=%s", page.map(p -> offsets(p)))
                  .isTrue();
        page.onFailure(cause -> {
            assertThat(cause).isInstanceOf(AppendLog.WalError.LogDamaged.class);
            assertThat(((AppendLog.WalError.LogDamaged) cause).position()).isEqualTo(position);
        });
    }

    private static List<Long> offsets(AppendLog.RangePage page) {
        return page.records().stream().map(AppendLog.WalRecord::offset).toList();
    }

    private List<Long> fiveRecords() {
        var log = AppendLog.open(file()).unwrap();

        for (var i = 0; i < RECORDS; i++) {
            var payload = new byte[1000];

            Arrays.fill(payload, (byte) (1 + i));
            log.append(i, payload, i).await().onFailure(cause -> fail(cause.message()));
        }
        log.close();

        var buf = ByteBuffer.wrap(read(file())).order(ByteOrder.BIG_ENDIAN);
        var positions = new ArrayList<Long>();

        while (buf.remaining() >= HEADER_BYTES) {
            var at = buf.position();
            var length = buf.getInt();

            positions.add((long) at);
            buf.position(at + HEADER_BYTES + length);
        }

        return positions;
    }

    private Path file() {
        return dir.resolve("p.wal");
    }

    private static byte[] read(Path wal) {
        try {
            return Files.readAllBytes(wal);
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
}
