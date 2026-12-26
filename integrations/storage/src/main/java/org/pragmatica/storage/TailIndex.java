package org.pragmatica.storage;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.zip.CRC32;

import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.io.FileOps;
import org.pragmatica.lang.utils.Causes;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import static org.pragmatica.lang.Unit.unit;


/// The sparse tail index of an [AppendLog] (streams A2, d-05, ruling C-A2-1): `<stem>.idx` beside `<stem>.wal`, one
/// `(offset, filePos)` entry per 64 KiB of WAL, so that open scans from the last entry instead of from byte 0. The WAL frame
/// format is untouched; this is a separate file.
///
/// An entry is 20 bytes, big-endian: `u64 offset, u64 filePos, u32 crc32(offset || filePos)`. `filePos` is the start of the frame
/// holding `offset`, and the first frame to start in a new 64 KiB span of the WAL is the one indexed.
///
/// **A hint is only ever a hint.** Nothing here decides what a log holds: recovery uses [Loaded#hint] only after the WAL frame
/// at `filePos` has decoded with a valid CRC and exactly that `offset`, and otherwise scans the whole file as an index-less open
/// does ([AppendLog]'s `recoverWith`). A lost, torn, stale or shifted entry therefore costs speed, never a record.
///
/// **Durability (C-A2-2):** entries are written, never forced, but an entry is written only after the force that covers its
/// frame. A frame that starts a new 64 KiB span is [#stage]d when it is written and [#publishThrough] writes the staged entries
/// below the synced position once the WAL's force has returned; an entry for an unforced frame is never in the sidecar, so a
/// crash that drops an unsynced WAL page cannot leave an entry above the hole. A lost entry costs only the scan from the entry
/// before it.
///
/// **Failure strategy: FER (degrade forward).** An index that cannot be opened, written, cut or cleared is dropped for the life of
/// this open (WARN, no further writes) and the log carries on without it. The guarantee that earns: the append, the cut and the
/// compaction succeed or fail exactly as without an index. The mechanism that makes dropping safe is the validation above: an
/// entry left behind is checked against the WAL on the next open and ignored if it does not match.
///
/// Thread-safe by its own monitor, a leaf lock: [#stage] runs under the owning log's `writeLock`, [#publishThrough] under its
/// `syncLock`, [#dropFrom] and [#clear] under both, and nothing here calls back into the log.
final class TailIndex {
    private static final Logger log = LoggerFactory.getLogger(TailIndex.class);
    static final int ENTRY_BYTES = 8 + 8 + 4;
    /// One entry per `2^16` bytes of WAL.
    static final int SPAN_SHIFT = 16;
    private static final int CRC_INPUT_BYTES = 8 + 8;
    private static final byte[] NO_BYTES = new byte[0];

    /// An index entry: the frame starting at `filePos` holds `offset`.
    record Entry(long offset, long filePos) {
        static Entry entry(long offset, long filePos) {
            return new Entry(offset, filePos);
        }
    }

    /// The sidecar as found on the volume: its bytes, and the entries among them that carry a valid CRC, in file order. A torn
    /// trailing entry and an entry with a bad CRC are not among them.
    record Loaded(byte[] raw, List<Entry> valid) {
        static Loaded loaded(byte[] raw) {
            return new Loaded(raw, validEntries(raw));
        }

        /// The last entry with a valid CRC. Never walked back from: a hint the WAL rejects means a full scan.
        Option<Entry> hint() {
            return valid.isEmpty()
                   ? Option.none()
                   : Option.some(valid.getLast());
        }

        /// The last entry with a valid CRC whose frame starts below `bound`, for a reader that scanned only that far (#4410).
        Option<Entry> hintBelow(long bound) {
            return Option.from(valid.reversed().stream().filter(entry -> entry.filePos() < bound).findFirst());
        }

        /// The entries with a valid CRC at or below `offset`, the last one first, for a reader that starts at `offset`.
        List<Entry> upTo(long offset) {
            return valid.reversed()
                        .stream()
                        .filter(entry -> entry.offset() <= offset)
                        .toList();
        }
    }

    private final Path path;
    private Option<FileChannel> channel = Option.none();  // opened by the first entry; guarded by this
    private long size;  // bytes of whole entries in the file; guarded by this
    private long indexedSpan;  // the 64 KiB span of the last entry in the file; guarded by this
    private boolean disabled;  // set once on the first failure; guarded by this
    private final ArrayDeque<Entry> staged = new ArrayDeque<>();  // written frames not yet covered by a force, in file order; guarded by this

    private TailIndex(Path path, long size, long indexedSpan) {
        this.path = path;
        this.size = size;
        this.indexedSpan = indexedSpan;
    }

    /// `<name>.idx` beside `<name>.wal` (any other log file name gets `.idx` appended), as [EpochHistory#sidecarOf] names the epoch
    /// sidecar. Not a log file, so [AppendLog#logNamesUnder] never lists it.
    static Path sidecarOf(Path logFile) {
        var name = logFile.getFileName().toString();
        var stem = name.endsWith(".wal")
                   ? name.substring(0,
                                    name.length() - ".wal".length())
                   : name;

        return logFile.resolveSibling(stem + ".idx");
    }

    /// READ-ONLY: what the sidecar of `logFile` holds; nothing when there is none or it cannot be read.
    static Loaded load(Path logFile) {
        var sidecar = sidecarOf(logFile);

        return Loaded.loaded(FileOps.exists(sidecar)
                             ? FileOps.readBytes(sidecar)
                                      .onFailure(cause -> log.warn("Tail index {} is ignored: {}",
                                                                   sidecar,
                                                                   cause.message()))
                                      .or(NO_BYTES)
                             : NO_BYTES);
    }

    /// The bytes of `file` from `from` to its end, for a recovery that scans from a hint. Fails when `from` lies outside the file.
    static Result<byte[]> tailOf(Path file, long from) {
        return FileOps.size(file).flatMap(length -> from < 0 || from > length || length - from > Integer.MAX_VALUE
                                                    ? Causes.cause(String.format(Locale.ROOT,
                                                                                 "index position %d is outside the %d-byte log",
                                                                                 from,
                                                                                 length)).<byte[]> result()
                                                    : Result.lift(Causes::fromThrowable,
                                                                  () -> readFully(file, from, (int)(length - from))));
    }

    /// Opens the sidecar of a log whose recovery has settled on `validEnd`. Entries at or above `validEnd` point into bytes the
    /// log no longer has, so they go; when recovery fell back to the full scan (`hinted` is false) the whole sidecar is suspect and
    /// goes, and the appends of this open rebuild it. Whatever remains is exactly what the sidecar holds afterwards.
    static TailIndex open(Path logFile, Loaded loaded, long validEnd, boolean hinted) {
        var kept = hinted
                   ? loaded.valid().stream().filter(entry -> entry.filePos() < validEnd).toList()
                   : List.<Entry> of();
        var expected = encodeAll(kept);
        var index = new TailIndex(sidecarOf(logFile),
                                  expected.length,
                                  kept.isEmpty()
                                  ? 0
                                  : spanOf(kept.getLast().filePos()));

        return Arrays.equals(loaded.raw(), expected)
               ? index
               : index.rewrite(expected);
    }

    /// Called after the frame at `position` for `offset` was written, under `writeLock`: stages it when it is the first frame to
    /// start in a new 64 KiB span. Nothing reaches the sidecar here; [#publishThrough] does that after the covering force.
    synchronized Unit stage(long offset, long position) {
        return ! disabled && spanOf(position) > lastSpan()
               ? stageEntry(Entry.entry(offset, position))
               : unit();
    }

    /// C-A2-2, under `syncLock` after a successful force that covered the WAL up to `syncedEnd` (the end of the last frame written
    /// before the force began): writes the staged entries whose frame starts below `syncedEnd`. The one gate between a frame and
    /// the sidecar: an entry above the synced position stays staged.
    synchronized Unit publishThrough(long syncedEnd) {
        while (!disabled && !staged.isEmpty() && staged.peekFirst().filePos() < syncedEnd) {
            append(staged.pollFirst());
        }

        return unit();
    }

    /// E3, under `writeLock` inside the cut's fencing window: every entry whose `filePos` is at or above the kept end `validEnd`
    /// goes, so no entry points above the new end of the log.
    synchronized Unit dropFrom(long validEnd) {
        staged.removeIf(entry -> entry.filePos() >= validEnd);

        return disabled
               ? unit()
               : currentBytes().flatMap(raw -> cutTo(raw,
                                                     keptLength(raw, validEnd)))
                             .onFailure(this::disable)
                             .or(unit());
    }

    /// Empties the sidecar, under `writeLock`: a compaction whose rename failed after [#rebuild] keeps the old file, so no entry of
    /// the new layout may remain. A sidecar that cannot be emptied is dropped from use; what it still holds is rejected at the next
    /// open by the exact-offset check of recovery.
    synchronized Unit clear() {
        staged.clear();

        return disabled
               ? unit()
               : currentBytes().flatMap(raw -> cutTo(raw, 0))
                             .onFailure(this::disable)
                             .or(unit());
    }

    /// C-A2-1 enforcer 3, under `writeLock` once the compacted file is written and synced and BEFORE it replaces the log: the
    /// sidecar becomes `layout`, the entries of the compacted file ([#addSpanStart]), and nothing staged for the old layout
    /// remains. Every frame of the compacted file is already forced, so the whole layout is written at once. The channel is closed
    /// first, so the next entry is written to the file that now holds the layout. A sidecar that cannot be written, or was dropped
    /// from use earlier, keeps what it holds; the next open's exact-offset check rejects it and that open's full scan empties it.
    synchronized Unit rebuild(List<Entry> layout) {
        staged.clear();

        return disabled
               ? unit()
               : replaceWith(layout);
    }

    /// The writer's span rule ([#stage]) for a file written in one pass: records the frame at `position` in `layout` when it is the
    /// first to start in a new 64 KiB span.
    static Unit addSpanStart(List<Entry> layout, long offset, long position) {
        return spanOf(position) > lastSpanOf(layout)
               ? addEntry(layout, Entry.entry(offset, position))
               : unit();
    }

    /// After this no entry is written; the log's close.
    synchronized Unit close() {
        disabled = true;
        staged.clear();

        return channel.fold(() -> unit(), this::closeChannel);
    }

    private Unit closeChannel(FileChannel open) {
        channel = Option.none();

        return Result.lift(Causes::fromThrowable, open::close)
                     .onFailure(cause -> log.warn("Tail index {} close issue: {}",
                                                  path,
                                                  cause.message()))
                     .or(unit());
    }

    private long lastSpan() {
        return staged.isEmpty()
               ? indexedSpan
               : spanOf(staged.peekLast().filePos());
    }

    private Unit replaceWith(List<Entry> layout) {
        channel.fold(() -> unit(), this::closeChannel);
        size = (long) layout.size() * ENTRY_BYTES;
        indexedSpan = lastSpanOf(layout);
        rewrite(encodeAll(layout));

        return unit();
    }

    private static long lastSpanOf(List<Entry> layout) {
        return layout.isEmpty()
               ? 0
               : spanOf(layout.getLast().filePos());
    }

    private static Unit addEntry(List<Entry> layout, Entry entry) {
        layout.add(entry);

        return unit();
    }

    private Unit stageEntry(Entry entry) {
        staged.addLast(entry);

        return unit();
    }

    private Unit append(Entry entry) {
        return writableChannel().flatMap(open -> writeFully(open,
                                                            encode(entry),
                                                            size))
                              .onSuccess(_ -> advance(entry.filePos()))
                              .onFailure(this::disable)
                              .or(unit());
    }

    private Unit advance(long position) {
        size += ENTRY_BYTES;
        indexedSpan = spanOf(position);

        return unit();
    }

    private Unit disable(Cause cause) {
        disabled = true;
        staged.clear();
        log.warn("Tail index {} is dropped for this open (the log is unaffected): {}", path, cause.message());

        return unit();
    }

    private TailIndex disabledBy(Cause cause) {
        disable(cause);

        return this;
    }

    private TailIndex rewrite(byte[] expected) {
        return (expected.length == 0
                ? FileOps.deleteIfExists(path).mapToUnit()
                : FileOps.writeBytes(path, expected)).fold(this::disabledBy, _ -> this);
    }

    private Result<byte[]> currentBytes() {
        return FileOps.exists(path)
               ? FileOps.readBytes(path)
               : Result.success(NO_BYTES);
    }

    private Result<Unit> cutTo(byte[] raw, long length) {
        return raw.length == 0 || length >= size
               ? Result.unitResult()
               : writableChannel().flatMap(open -> Result.lift(Causes::fromThrowable,
                                                               () -> open.truncate(length)))
                                .onSuccess(_ -> resize(raw, length))
                                .mapToUnit();
    }

    private Unit resize(byte[] raw, long length) {
        var entries = validEntries(Arrays.copyOf(raw, (int) length));

        size = length;
        indexedSpan = entries.isEmpty()
                      ? 0
                      : spanOf(entries.getLast().filePos());

        return unit();
    }

    private Result<FileChannel> writableChannel() {
        return channel.fold(this::openChannel, Result::success);
    }

    private Result<FileChannel> openChannel() {
        return Result.lift(Causes::fromThrowable,
                           () -> FileChannel.open(path, StandardOpenOption.CREATE, StandardOpenOption.WRITE))
                     .onSuccess(open -> channel = Option.some(open));
    }

    private static Result<Unit> writeFully(FileChannel open, byte[] bytes, long at) {
        return Result.lift(Causes::fromThrowable, () -> writeAt(open, bytes, at));
    }

    /// The byte length of the leading run of entries that lie below `validEnd`: the file is cut where the first entry at or above it
    /// starts.
    private static long keptLength(byte[] raw, long validEnd) {
        for (var at = 0; at + ENTRY_BYTES <= raw.length; at += ENTRY_BYTES) {
            if (decodeAt(raw, at).filter(entry -> entry.filePos() >= validEnd).isPresent()) {
                return at;
            }
        }

        return raw.length;
    }

    private static long spanOf(long position) {
        return position >> SPAN_SHIFT;
    }

    private static byte[] encodeAll(List<Entry> entries) {
        var out = ByteBuffer.allocate(entries.size() * ENTRY_BYTES);

        entries.forEach(entry -> out.put(encode(entry)));

        return out.array();
    }

    private static byte[] encode(Entry entry) {
        var buf = ByteBuffer.allocate(ENTRY_BYTES).order(ByteOrder.BIG_ENDIAN);

        buf.putLong(entry.offset());
        buf.putLong(entry.filePos());
        buf.putInt(crcOf(buf.array(), 0));

        return buf.array();
    }

    private static int crcOf(byte[] bytes, int at) {
        var crc = new CRC32();

        crc.update(bytes, at, CRC_INPUT_BYTES);

        return (int) crc.getValue();
    }

    /// The entries of `raw` that carry a valid CRC, in file order. A torn trailing entry is not a whole slot and is not read.
    private static List<Entry> validEntries(byte[] raw) {
        var entries = new ArrayList<Entry>();

        for (var at = 0; at + ENTRY_BYTES <= raw.length; at += ENTRY_BYTES) {
            decodeAt(raw, at).onPresent(entries::add);
        }

        return entries;
    }

    /// The entry in the slot at `at`, none when its CRC does not match.
    private static Option<Entry> decodeAt(byte[] raw, int at) {
        var buf = ByteBuffer.wrap(raw, at, ENTRY_BYTES).order(ByteOrder.BIG_ENDIAN);
        var offset = buf.getLong();
        var filePos = buf.getLong();

        return buf.getInt() == crcOf(raw, at)
               ? Option.some(Entry.entry(offset, filePos))
               : Option.none();
    }

    /// Imperative I/O leaf, as [AppendLog]'s `writeSynced`; the failure is carried by the `Result` of the caller.
    @SuppressWarnings("JBCT-EX-01")
    private static Unit writeAt(FileChannel open, byte[] bytes, long at) throws IOException {
        var buf = ByteBuffer.wrap(bytes);

        while (buf.hasRemaining()) {
            open.write(buf, at + buf.position());
        }

        return unit();
    }

    /// Imperative I/O leaf: up to `length` bytes of `file` from `from`.
    @SuppressWarnings("JBCT-EX-01")
    private static byte[] readFully(Path file, long from, int length) throws IOException {
        try (var in = Files.newInputStream(file)) {
            in.skipNBytes(from);

            return in.readNBytes(length);
        }
    }
}
