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
import java.util.function.Function;
import java.util.zip.CRC32;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.pragmatica.lang.Cause;
import org.pragmatica.storage.AppendLog.TornTail;

import static org.assertj.core.api.Assertions.assertThat;

/// Ruling C-A2-2: every durable tail-index entry points at a frame at or below the WAL's synced position. An entry is recorded only
/// after the force that covers its frame, so a crash that drops an unsynced WAL page cannot leave an entry above the hole.
///
/// The format is read by a test-side codec, as in [AppendLogTailIndexTest]. Frames of 32 KiB put an entry at every second frame.
class AppendLogTailIndexDurabilityTest {
    private static final int HEADER_BYTES = 24;
    private static final int ENTRY_BYTES = 20;
    private static final int FRAME_PAYLOAD = 32 * 1024;
    private static final int PAGE_BYTES = 4096;
    private static final int SYNCED_FRAMES = 4;
    private static final int ALL_FRAMES = 12;

    @TempDir
    Path dir;

    /// The enforcer: with frames written and not forced, the sidecar holds no entry for them.
    @Test
    void unforcedWrites_leaveNoIndexEntryAboveTheSyncedPosition() {
        var log = AppendLog.open(file()).unwrap();

        appendSynced(log, 0, 6);
        var syncedPosition = sizeOf(file());

        writeUnsynced(log, 6, ALL_FRAMES - 6);
        var entries = decodeValid(readIdx(file()));

        log.close();

        assertThat(entries).as("frames 0..5 are forced and 12 frames of 32 KiB index frames 2 and 4 of them").hasSize(2);
        assertThat(entries).extracting(Entry::filePos).allSatisfy(position -> assertThat(position).isLessThan(syncedPosition));
    }

    /// The counter-pin: the entries are not lost, they follow the force that covers their frames.
    @Test
    void forcedWrites_areIndexedOnceTheForceCoversThem() {
        var log = AppendLog.open(file()).unwrap();

        appendSynced(log, 0, 6);
        var lastSeq = writeUnsynced(log, 6, ALL_FRAMES - 6);

        log.commit(lastSeq).await().onFailure(AppendLogTailIndexDurabilityTest::failed);
        var entries = decodeValid(readIdx(file()));

        log.close();

        assertThat(entries).extracting(Entry::filePos).containsExactlyElementsOf(indexedStarts(framePositions(file())));
        assertThat(entries).hasSize(5);
    }

    /// The crash image, built through the production write path: frames 0..3 forced, frames 4..11 written and not forced, a 4 KiB page
    /// inside frame 4 dropped and the later pages kept, the sidecar exactly as `write` left it. Open must succeed with the log cut at
    /// the end of the last forced frame.
    @Test
    void crashImage_withAnEntryAboveADroppedPage_opensCutAtTheLastSyncedFrame() {
        var image = crashImage();
        var torn = new ArrayList<TornTail>();
        var opened = AppendLog.open(image.wal(), torn::add);
        var head = opened.fold(_ -> -2L, log -> closeAfterReading(log, AppendLog::lastOffset));

        assertThat(head).as("open of %s", opened).isEqualTo(SYNCED_FRAMES - 1L);
        assertThat(sizeOf(image.wal())).as("the log is cut where the first unsynced frame began").isEqualTo(image.positions().get(SYNCED_FRAMES));
    }

    /// The same image: its replay delivers the forced frames and succeeds. Today the hint above the hole is kept and the replay
    /// returns LogDamaged forever.
    @Test
    void crashImage_withAnEntryAboveADroppedPage_replaysTheSyncedFrames() {
        var image = crashImage();
        var log = AppendLog.open(image.wal()).unwrap();
        var delivered = new ArrayList<Long>();
        Cause failure = log.replay(-1, record -> delivered.add(record.offset())).fold(cause -> cause, unit -> null);

        log.close();

        assertThat(failure).as("replay delivered %s", delivered).isNull();
        assertThat(delivered).containsExactly(0L, 1L, 2L, 3L);
    }

    // === helpers ===

    private record Entry(long offset, long filePos) {}

    private record Image(Path wal, List<Long> positions) {}

    private static <T> T closeAfterReading(AppendLog log, Function<AppendLog, T> read) {
        var value = read.apply(log);

        log.close();

        return value;
    }

    private static void failed(Cause cause) {
        throw new AssertionError(cause.message());
    }

    /// The files a crash would leave, copied while the log is still open: the WAL and the sidecar as the writer left them, then one
    /// page inside the first unsynced frame zeroed.
    private Image crashImage() {
        var log = AppendLog.open(file()).unwrap();

        appendSynced(log, 0, SYNCED_FRAMES);
        writeUnsynced(log, SYNCED_FRAMES, ALL_FRAMES - SYNCED_FRAMES);
        var positions = framePositions(file());
        var image = copyOf(file());

        log.close();
        zeroPage(image, firstPageInside(positions.get(SYNCED_FRAMES)));

        return new Image(image, positions);
    }

    private static long firstPageInside(long frameStart) {
        return (frameStart + PAGE_BYTES - 1) / PAGE_BYTES * PAGE_BYTES;
    }

    private Path copyOf(Path wal) {
        var image = dir.resolve("image").resolve("p.wal");

        try {
            Files.createDirectories(image.getParent());
            Files.copy(wal, image);
            Files.copy(idxOf(wal), idxOf(image));
        } catch (IOException e) {
            throw new AssertionError(e);
        }

        return image;
    }

    private static void zeroPage(Path wal, long from) {
        try (var channel = FileChannel.open(wal, StandardOpenOption.WRITE)) {
            channel.write(ByteBuffer.allocate(PAGE_BYTES), from);
        } catch (IOException e) {
            throw new AssertionError(e);
        }
    }

    private static void appendSynced(AppendLog log, int from, int count) {
        for (var i = from; i < from + count; i++) {
            log.append(i, payload(i), i).await().onFailure(AppendLogTailIndexDurabilityTest::failed);
        }
    }

    /// Writes the frames and returns the write sequence of the last: no force is requested.
    private static long writeUnsynced(AppendLog log, int from, int count) {
        var seq = -1L;

        for (var i = from; i < from + count; i++) {
            seq = log.write(i, payload(i), i).unwrap();
        }

        return seq;
    }

    private static byte[] payload(int i) {
        var payload = new byte[FRAME_PAYLOAD];

        Arrays.fill(payload, (byte) (1 + i));

        return payload;
    }

    /// The frame starts that open a new 64 KiB span after span 0: where the writer indexes.
    private static List<Long> indexedStarts(List<Long> positions) {
        var starts = new ArrayList<Long>();
        var span = 0L;

        for (var position : positions) {
            if (position >> TailIndex.SPAN_SHIFT > span) {
                starts.add(position);
                span = position >> TailIndex.SPAN_SHIFT;
            }
        }

        return starts;
    }

    /// The start of every valid frame, read straight from the file.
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
