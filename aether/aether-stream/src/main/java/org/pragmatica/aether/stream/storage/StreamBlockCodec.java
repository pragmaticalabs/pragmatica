// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.stream.storage;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;

import org.pragmatica.aether.slice.stream.OwnerEpoch;
import org.pragmatica.aether.slice.stream.StreamUid;
import org.pragmatica.aether.stream.storage.PartitionStorageError.BlockTooLarge;
import org.pragmatica.aether.stream.storage.PartitionStorageError.BlockUnreadable;
import org.pragmatica.lang.Functions.ThrowingFn0;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Verify;
import org.pragmatica.lang.utils.Causes;

import static org.pragmatica.aether.stream.storage.PartitionStorageError.General.MINI_INDEX_MISMATCH;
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

    /// How many of `records`, from the first, one encoded block of at most `maxBytes` holds: all of them, a shorter prefix,
    /// or 0 when the first one alone does not fit. Never more than [#encode] accepts, whatever `maxBytes` is.
    static int fittingRecords(List<StoredRecord> records, int stride, long maxBytes) {
        var limit = Math.min(maxBytes, MAX_BLOCK_BYTES);
        var recordBytes = 0L;

        for (var index = 0; index < records.size(); index++) {
            recordBytes += frameBytes(records.get(index));
            if (blockBytes(index + 1, recordBytes, stride) > limit) {
                return index;
            }
        }

        return records.size();
    }

    /// The size of the encoded block that holds `record` alone.
    static long singleRecordBytes(StoredRecord record, int stride) {
        return blockBytes(1, frameBytes(record), stride);
    }

    // ---- encode
    private static long sizeOf(StreamBlock block) {
        return blockBytes(block.records().size(),
                          block.records().stream().mapToLong(StreamBlockCodec::frameBytes).sum(),
                          block.header().miniIndexStride());
    }

    private static long frameBytes(StoredRecord record) {
        return RECORD_FIXED_BYTES + (long) record.payloadLength();
    }

    private static long blockBytes(int records, long recordBytes, int stride) {
        var indexEntries = (records + (long) stride - 1) / stride;

        return HEADER_BYTES + recordBytes + COUNT_BYTES + indexEntries * MINI_INDEX_ENTRY_BYTES + CRC_BYTES;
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

    /// `slice` refuses a negative length or one past the frame before anything is allocated.
    private static byte[] readPayload(ByteBuffer buffer) {
        var length = buffer.getInt();
        var window = buffer.slice(buffer.position(), length);
        var payload = new byte[length];

        window.get(payload);
        buffer.position(buffer.position() + length);

        return payload;
    }

    private static List<MiniIndexEntry> readMiniIndex(ByteBuffer buffer) {
        var count = buffer.getInt();
        var entries = new ArrayList<MiniIndexEntry>();

        for (var index = 0; index < count; index++) {
            entries.add(MiniIndexEntry.miniIndexEntry(buffer.getLong(), buffer.getInt()));
        }

        return entries;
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
