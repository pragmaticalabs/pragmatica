// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.stream.storage;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.IntStream;

import org.pragmatica.aether.slice.stream.OwnerEpoch;
import org.pragmatica.aether.slice.stream.StreamUid;
import org.pragmatica.aether.stream.storage.PartitionStorageError.BlockTooLarge;
import org.pragmatica.aether.stream.storage.PartitionStorageError.BlockUnreadable;
import org.pragmatica.aether.stream.storage.PartitionStorageError.RecordsNotConsecutive;
import org.pragmatica.lang.Functions.ThrowingFn0;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.Verify;
import org.pragmatica.lang.utils.Causes;

import static org.pragmatica.aether.stream.storage.PartitionStorageError.General.MINI_INDEX_MISMATCH;
import static org.pragmatica.aether.stream.storage.PartitionStorageError.RecordsNotConsecutive.recordsNotConsecutive;
import static org.pragmatica.aether.stream.storage.PartitionStorageError.TrailingBytes.trailingBytes;


/// The persisted form of a [StreamBlock] (streams spec 4.2). LEVEL A: a wrong decode on a surviving volume is silent and
/// irreversible, so a decode returns the block or a typed refusal, never a partial value.
///
/// **Frame** (big-endian), following the CRC32C framing of the storage module's anchor frame:
/// ```
/// format (1, = 1)
/// header: streamUid.high (8) | streamUid.low (8) | partition (4) | baseOffset (8) | endOffset (8)
///         | maxTimestampMs (8) | miniIndexStride (4)
/// records, endOffset - baseOffset + 1 of them, each:
///         offset (8) | epoch.term (8) | epoch.seq (8) | timestampMs (8) | payload length (4) | payload
/// mini-index: entry count (4), then each entry: offset (8) | byte position of that record's frame (4)
/// CRC32C of everything before it (4)
/// ```
/// The mini-index holds an entry for every `miniIndexStride`-th record, starting with the first, so a reader seeks to
/// the nearest entry at or below its offset and scans at most `miniIndexStride - 1` records. [#DEFAULT_STRIDE] is 64: for
/// 1 KiB records that is a scan of at most 64 KiB behind a 12-byte entry per 64 KiB, and a block of an 8 MiB seal carries
/// about 1.5 KiB of index.
///
/// **Enforcers** ([FrameIntegrity]). The format byte is checked before anything else, so an unknown one is named and never read as format 1.
/// The CRC32C is the ONE integrity check: a flipped byte anywhere in the header, a record or the mini-index fails it.
/// A frame cut short fails the length floor or the CRC. The content invariants (consecutive offsets, count, maximum
/// timestamp) are [StreamBlock#streamBlock]'s, and the stored mini-index is compared with the one derived from the
/// records.
///
/// [#page] reads a part of a block whose bytes the caller has already verified. It checks what it uses: the length floor, the
/// format, the header, the entry count, the one mini-index entry it starts from and the offset of every record it passes. It
/// checks neither the CRC32C nor the rest of the block.
public final class StreamBlockCodec {
    /// The mini-index stride a writer picks unless it has a reason not to.
    public static final int DEFAULT_STRIDE = 64;
    static final String ARTIFACT = "stream block";
    static final byte FORMAT = 1;
    static final int HEADER_BYTES = 1 + 8 + 8 + 4 + 8 + 8 + 8 + 4;
    static final int RECORD_FIXED_BYTES = 8 + 8 + 8 + 8 + 4;
    static final int MINI_INDEX_ENTRY_BYTES = 8 + 4;
    private static final int COUNT_BYTES = 4;
    private static final int CRC_BYTES = FrameIntegrity.CRC_BYTES;
    private static final int MINIMUM_BYTES = HEADER_BYTES + COUNT_BYTES + CRC_BYTES;
    private static final long MAX_BLOCK_BYTES = Integer.MAX_VALUE - 8L;

    private StreamBlockCodec() {}

    /// The block's bytes. Total for every block a [StreamBlock#streamBlock] built; refuses only a block too large for a
    /// Java array.
    public static Result<byte[]> encode(StreamBlock block) {
        return Verify.ensure(sizeOf(block), Verify.Is::lessThanOrEqualTo, MAX_BLOCK_BYTES, BlockTooLarge.FACTORY).map(size -> write(block,
                                                                                                                                    size.intValue()));
    }

    /// The block `bytes` hold, or the reason they do not.
    public static Result<StreamBlock> decode(byte[] bytes) {
        return FrameIntegrity.longEnough(bytes, MINIMUM_BYTES, ARTIFACT)
                             .flatMap(found -> FrameIntegrity.knownFormat(found, FORMAT, ARTIFACT))
                             .flatMap(found -> FrameIntegrity.intact(found, ARTIFACT))
                             .flatMap(StreamBlockCodec::parse);
    }

    /// The run of records from `fromOffset` in the block `view` holds between its position and its limit: at most `maxRecords`,
    /// and at most `maxBytes` of payload, but a first record larger than that is still returned alone. None when the block's
    /// range does not hold `fromOffset`. Only the payloads returned are copied, and `view` is left as it was.
    ///
    /// The bytes must be verified already (`StorageInstance#view` checks them against the block's id): a changed payload byte
    /// is not detected here. A mini-index entry that is not the one the header implies is MINI_INDEX_MISMATCH, and a record
    /// that is not at the offset its place implies is `RecordsNotConsecutive`, so no record is served under another's offset.
    public static Result<List<StoredRecord>> page(ByteBuffer view, long fromOffset, int maxRecords, int maxBytes) {
        var wanted = Wanted.wanted(fromOffset, maxRecords, maxBytes);

        return FrameIntegrity.longEnough(view.slice(),
                                         MINIMUM_BYTES,
                                         ARTIFACT)
                             .flatMap(frame -> FrameIntegrity.knownFormat(frame, FORMAT, ARTIFACT))
                             .flatMap(frame -> parsePage(frame, wanted));
    }

    /// The mini-index entries of `block`: one per `miniIndexStride` records from the first, at the byte position the
    /// encoded frame puts that record.
    static List<MiniIndexEntry> miniIndex(StreamBlock block) {
        var entries = new ArrayList<MiniIndexEntry>();
        var stride = block.header().miniIndexStride();
        var position = HEADER_BYTES;

        for (var index = 0; index < block.records().size(); index++) {
            var record = block.records().get(index);

            if (index % stride == 0) {
                entries.add(MiniIndexEntry.miniIndexEntry(record.offset(), position));
            }

            position += RECORD_FIXED_BYTES + record.payloadLength();
        }

        return entries;
    }

    // ---- encode
    private static long sizeOf(StreamBlock block) {
        var indexEntries = indexEntries(block.records().size(),
                                        block.header().miniIndexStride());
        var recordBytes = block.records()
                               .stream()
                               .mapToLong(record -> RECORD_FIXED_BYTES + (long) record.payloadLength())
                               .sum();

        return HEADER_BYTES + recordBytes + COUNT_BYTES + indexEntries * MINI_INDEX_ENTRY_BYTES + CRC_BYTES;
    }

    /// How many mini-index entries `records` records have: one for every `stride`-th, starting with the first.
    private static long indexEntries(int records, int stride) {
        return (records + (long) stride - 1) / stride;
    }

    private static byte[] write(StreamBlock block, int size) {
        var buffer = ByteBuffer.allocate(size);

        putHeader(buffer, block.header());
        block.records().forEach(record -> putRecord(buffer, record));
        putMiniIndex(buffer, miniIndex(block));

        return buffer.putInt(FrameIntegrity.crcOf(buffer.array(),
                                                  buffer.position()))
                     .array();
    }

    private static void putHeader(ByteBuffer buffer, StreamBlockHeader header) {
        buffer.put(FORMAT)
              .putLong(header.streamUid().high())
              .putLong(header.streamUid().low())
              .putInt(header.partition())
              .putLong(header.baseOffset())
              .putLong(header.endOffset())
              .putLong(header.maxTimestampMs())
              .putInt(header.miniIndexStride());
    }

    private static void putRecord(ByteBuffer buffer, StoredRecord record) {
        buffer.putLong(record.offset())
              .putLong(record.epoch().term())
              .putLong(record.epoch().seq())
              .putLong(record.timestampMs())
              .putInt(record.payloadLength())
              .put(record.payload());
    }

    private static void putMiniIndex(ByteBuffer buffer, List<MiniIndexEntry> entries) {
        buffer.putInt(entries.size());
        entries.forEach(entry -> buffer.putLong(entry.offset())
                                       .putInt(entry.bytePosition()));
    }

    // ---- decode: fields. The reads below throw on a field that runs past the frame; `unreadable` is the boundary that
    // turns every such throw into a typed BlockUnreadable carrying the original failure.
    private static Result<StreamBlock> parse(byte[] bytes) {
        var buffer = ByteBuffer.wrap(bytes, 1, bytes.length - 1 - CRC_BYTES);

        return unreadable(() -> readHeaderFields(buffer)).flatMap(RawHeader::header)
                         .flatMap(header -> readBlock(buffer, header));
    }

    private static Result<StreamBlock> readBlock(ByteBuffer buffer, StreamBlockHeader header) {
        return unreadable(() -> readFrames(buffer,
                                           header.recordCount())).flatMap(StreamBlockCodec::toRecords)
                         .flatMap(records -> StreamBlock.streamBlock(header, records))
                         .flatMap(block -> checkMiniIndex(buffer, block));
    }

    private static Result<List<StoredRecord>> toRecords(List<RawFrame> frames) {
        return Result.allOf(frames.stream().map(RawFrame::storedRecord).toList());
    }

    private static Result<StreamBlock> checkMiniIndex(ByteBuffer buffer, StreamBlock block) {
        return unreadable(() -> readMiniIndex(buffer)).flatMap(stored -> Verify.ensure(stored,
                                                                                       found -> found.equals(miniIndex(block)),
                                                                                       MINI_INDEX_MISMATCH))
                         .flatMap(stored -> fullyConsumed(buffer, block));
    }

    private static Result<StreamBlock> fullyConsumed(ByteBuffer buffer, StreamBlock block) {
        return Verify.ensure(block,
                             found -> !buffer.hasRemaining(),
                             found -> trailingBytes(ARTIFACT, buffer.remaining()));
    }

    // ---- decode: a page
    private static Result<List<StoredRecord>> parsePage(ByteBuffer frame, Wanted wanted) {
        return unreadable(() -> readHeaderFields(frame.position(1))).flatMap(RawHeader::header)
                         .flatMap(header -> pageWithin(frame, header, wanted));
    }

    private static Result<List<StoredRecord>> pageWithin(ByteBuffer frame, StreamBlockHeader header, Wanted wanted) {
        return wanted.fromOffset() < header.baseOffset() || wanted.fromOffset() > header.endOffset()
               ? Result.success(List.of())
               : indexStart(frame, header).flatMap(start -> pageFrom(frame, header, start, wanted));
    }

    private static Result<List<StoredRecord>> pageFrom(ByteBuffer frame,
                                                       StreamBlockHeader header,
                                                       int indexStart,
                                                       Wanted wanted) {
        return entryFor(frame, header, indexStart, wanted.fromOffset()).flatMap(entry -> scan(recordsAt(frame,
                                                                                                        entry,
                                                                                                        indexStart),
                                                                                              entry.offset(),
                                                                                              wanted.within(header)));
    }

    /// Where the mini-index starts. The frame's end and the header's count and stride imply it, and the count stored there must
    /// be the implied one.
    private static Result<Integer> indexStart(ByteBuffer frame, StreamBlockHeader header) {
        var entries = indexEntries(header.recordCount(), header.miniIndexStride());
        var start = frame.limit() - CRC_BYTES - entries * MINI_INDEX_ENTRY_BYTES - COUNT_BYTES;

        return Verify.ensure(start,
                             found -> found >= HEADER_BYTES && frame.getInt(found.intValue()) == entries,
                             MINI_INDEX_MISMATCH)
                     .map(Long::intValue);
    }

    /// The nearest mini-index entry at or below `fromOffset`: it must name the offset its place implies and a position inside the
    /// records.
    private static Result<MiniIndexEntry> entryFor(ByteBuffer frame,
                                                   StreamBlockHeader header,
                                                   int indexStart,
                                                   long fromOffset) {
        var ordinal = (fromOffset - header.baseOffset()) / header.miniIndexStride();
        var place = (int)(indexStart + COUNT_BYTES + ordinal * MINI_INDEX_ENTRY_BYTES);
        var implied = header.baseOffset() + ordinal * header.miniIndexStride();

        return Verify.ensure(MiniIndexEntry.miniIndexEntry(frame.getLong(place), frame.getInt(place + Long.BYTES)),
                             found -> found.offset() == implied
                                      && found.bytePosition() >= HEADER_BYTES
                                      && found.bytePosition() < indexStart,
                             MINI_INDEX_MISMATCH);
    }

    /// The records from the one `entry` names, ending where the mini-index starts, so no index byte is read as a record.
    private static ByteBuffer recordsAt(ByteBuffer frame, MiniIndexEntry entry, int indexStart) {
        return frame.limit(indexStart)
                    .position(entry.bytePosition());
    }

    private static Result<List<StoredRecord>> scan(ByteBuffer records, long firstOffset, Wanted wanted) {
        return unreadable(() -> skipTo(records,
                                       firstOffset,
                                       wanted.fromOffset())).flatMap(StreamBlockCodec::unbroken)
                         .flatMap(_ -> unreadable(() -> readWanted(records, wanted)))
                         .flatMap(frames -> consecutive(frames,
                                                        wanted.fromOffset()))
                         .flatMap(StreamBlockCodec::toRecords);
    }

    private static Result<Unit> unbroken(Option<RecordsNotConsecutive> broken) {
        return broken.fold(Result::unitResult, RecordsNotConsecutive::result);
    }

    /// Passes the records of `[firstOffset, fromOffset)` without copying a payload; the first one at another offset ends it.
    private static Option<RecordsNotConsecutive> skipTo(ByteBuffer records, long firstOffset, long fromOffset) {
        for (var expected = firstOffset; expected < fromOffset; expected++) {
            var actual = records.getLong(records.position());

            if (actual != expected) {
                return Option.some(recordsNotConsecutive(expected, actual));
            }

            records.position(records.position() + RECORD_FIXED_BYTES - Integer.BYTES);
            payloadWindow(records);
        }

        return Option.none();
    }

    private static List<RawFrame> readWanted(ByteBuffer records, Wanted wanted) {
        var frames = new ArrayList<RawFrame>();
        var bytes = 0L;

        while (frames.size() < wanted.maxRecords() && (frames.isEmpty() || bytes + nextPayloadLength(records) <= wanted.maxBytes())) {
            var frame = readFrame(records);

            bytes += frame.payload().length;
            frames.add(frame);
        }

        return frames;
    }

    private static int nextPayloadLength(ByteBuffer records) {
        return records.getInt(records.position() + RECORD_FIXED_BYTES - Integer.BYTES);
    }

    private static Result<List<RawFrame>> consecutive(List<RawFrame> frames, long fromOffset) {
        return Option.from(IntStream.range(0,
                                           frames.size())
                                    .filter(index -> frames.get(index)
                                                           .offset() != fromOffset + index)
                                    .boxed()
                                    .findFirst()).fold(() -> Result.success(frames),
                                                       index -> recordsNotConsecutive(fromOffset + index,
                                                                                      frames.get(index).offset()).result());
    }

    // ---- decode: reading fields
    private static <T> Result<T> unreadable(ThrowingFn0<T> reader) {
        return Result.lift(thrown -> BlockUnreadable.FACTORY.apply(Causes.fromThrowable(thrown)),
                           reader);
    }

    private static RawHeader readHeaderFields(ByteBuffer buffer) {
        return RawHeader.rawHeader(StreamUid.streamUid(buffer.getLong(), buffer.getLong()),
                                   buffer.getInt(),
                                   buffer.getLong(),
                                   buffer.getLong(),
                                   buffer.getLong(),
                                   buffer.getInt());
    }

    private static List<RawFrame> readFrames(ByteBuffer buffer, int count) {
        var frames = new ArrayList<RawFrame>();

        for (var index = 0; index < count; index++) {
            frames.add(readFrame(buffer));
        }

        return frames;
    }

    private static RawFrame readFrame(ByteBuffer buffer) {
        return RawFrame.rawFrame(buffer.getLong(),
                                 buffer.getLong(),
                                 buffer.getLong(),
                                 buffer.getLong(),
                                 readPayload(buffer));
    }

    private static byte[] readPayload(ByteBuffer buffer) {
        var window = payloadWindow(buffer);
        var payload = new byte[window.remaining()];

        window.get(payload);

        return payload;
    }

    /// The payload whose length field is next, and `buffer` moved past it. `slice` refuses a negative length or one past the
    /// frame before anything is allocated.
    private static ByteBuffer payloadWindow(ByteBuffer buffer) {
        var length = buffer.getInt();
        var window = buffer.slice(buffer.position(), length);

        buffer.position(buffer.position() + length);

        return window;
    }

    private static List<MiniIndexEntry> readMiniIndex(ByteBuffer buffer) {
        var count = buffer.getInt();
        var entries = new ArrayList<MiniIndexEntry>();

        for (var index = 0; index < count; index++) {
            entries.add(MiniIndexEntry.miniIndexEntry(buffer.getLong(), buffer.getInt()));
        }

        return entries;
    }

    /// What a page read asks for.
    private record Wanted(long fromOffset, int maxRecords, int maxBytes) {
        static Wanted wanted(long fromOffset, int maxRecords, int maxBytes) {
            return new Wanted(fromOffset, maxRecords, maxBytes);
        }

        /// This request with no more records than the block has from `fromOffset` on.
        Wanted within(StreamBlockHeader header) {
            return wanted(fromOffset,
                          (int) Math.min(maxRecords, header.endOffset() - fromOffset + 1),
                          maxBytes);
        }
    }

    /// A record frame as read, before [OwnerEpoch#ownerEpoch] checks its epoch: an epoch below 1, which no writer
    /// produces, is refused there as a typed cause instead of a throw.
    private record RawFrame(long offset, long term, long seq, long timestampMs, byte[] payload) {
        static RawFrame rawFrame(long offset, long term, long seq, long timestampMs, byte[] payload) {
            return new RawFrame(offset, term, seq, timestampMs, payload);
        }

        Result<StoredRecord> storedRecord() {
            return OwnerEpoch.ownerEpoch(term, seq).map(epoch -> StoredRecord.storedRecord(offset,
                                                                                           epoch,
                                                                                           timestampMs,
                                                                                           payload));
        }
    }

    /// The header's fields as read, before [StreamBlockHeader#streamBlockHeader] checks them.
    private record RawHeader(StreamUid streamUid,
                             int partition,
                             long baseOffset,
                             long endOffset,
                             long maxTimestampMs,
                             int miniIndexStride) {
        static RawHeader rawHeader(StreamUid streamUid,
                                   int partition,
                                   long baseOffset,
                                   long endOffset,
                                   long maxTimestampMs,
                                   int miniIndexStride) {
            return new RawHeader(streamUid, partition, baseOffset, endOffset, maxTimestampMs, miniIndexStride);
        }

        Result<StreamBlockHeader> header() {
            return StreamBlockHeader.streamBlockHeader(streamUid,
                                                       partition,
                                                       baseOffset,
                                                       endOffset,
                                                       maxTimestampMs,
                                                       miniIndexStride);
        }
    }
}
