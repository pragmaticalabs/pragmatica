// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.stream.storage;

import java.nio.ByteBuffer;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import org.pragmatica.aether.stream.storage.PartitionStorageError.IndexTooLarge;
import org.pragmatica.aether.stream.storage.PartitionStorageError.IndexUnreadable;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Functions.ThrowingFn0;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Verify;
import org.pragmatica.lang.utils.Causes;
import org.pragmatica.storage.BlockId;

import static org.pragmatica.aether.stream.storage.PartitionStorageError.TrailingBytes.trailingBytes;


/// The persisted form of an [AnchorBlockIndex], the payload of the partition's durable anchor (streams spec 4.2). LEVEL
/// A: a wrong decode on a surviving volume is silent and irreversible, so a decode returns the index or a typed refusal,
/// never a partial value.
///
/// **Frame** (big-endian), the same CRC32C framing as [StreamBlockCodec]:
/// ```
/// format (1, = 1)
/// entry count (4), then each entry, in index order:
///         baseOffset (8) | endOffset (8) | maxTimestampMs (8) | block id hash (32)
///         | ref name length (4) | ref name (UTF-8) | blockBytes (4)
/// CRC32C of everything before it (4)
/// ```
/// An empty index is 9 bytes: the format, a count of 0 and the CRC32C.
///
/// **Enforcers.** The three frame checks are [FrameIntegrity]'s: the format byte first, so an unknown one is named and
/// never read as format 1; the CRC32C, the ONE integrity check, which a flipped byte anywhere fails; and a length floor.
/// Past them, each entry is built through [BlockIndexEntry#blockIndexEntry] and the list through
/// [AnchorBlockIndex#anchorBlockIndex], so invariant 1 (ordered, contiguous, non-overlapping) is the one the append
/// path enforces, with the same typed causes. The decoder accepts exactly the encoder's image (ruling C-STR-P1-3): at
/// the exit the decoded index is re-encoded and compared with the frame, and a ref name is read as strict UTF-8, so a
/// malformed name is refused and never decoded as U+FFFD.
///
/// **Inverse pair.** [#encode] and [#decode] carry the same disciplines on each side: `encode` refuses an index that
/// would not fit a Java array and decode refuses every other malformed frame; `encode` takes an [AnchorBlockIndex],
/// which cannot hold a broken order, so it re-checks nothing.
public final class AnchorBlockIndexCodec {
    static final String ARTIFACT = "anchor block index";
    static final byte FORMAT = 1;
    private static final int HEADER_BYTES = 1 + 4;
    private static final int ENTRY_FIXED_BYTES = 8 + 8 + 8 + BlockIndexEntry.HASH_BYTES + 4 + 4;
    private static final int CRC_BYTES = FrameIntegrity.CRC_BYTES;
    private static final int MINIMUM_BYTES = HEADER_BYTES + CRC_BYTES;
    private static final long MAX_INDEX_BYTES = Integer.MAX_VALUE - 8L;

    private static final Cause NOT_THE_ENCODERS_IMAGE = Causes.cause("The frame is not the image the encoder writes for the index it holds");

    private AnchorBlockIndexCodec() {}

    /// The index's bytes. Total for every index [AnchorBlockIndex] built; refuses only an index too large for a Java array.
    public static Result<byte[]> encode(AnchorBlockIndex index) {
        return Verify.ensure(sizeOf(index), Verify.Is::lessThanOrEqualTo, MAX_INDEX_BYTES, IndexTooLarge.FACTORY).map(size -> write(index,
                                                                                                                                    size.intValue()));
    }

    /// The index the `bytes` hold, or the reason they do not.
    public static Result<AnchorBlockIndex> decode(byte[] bytes) {
        return FrameIntegrity.longEnough(bytes, MINIMUM_BYTES, ARTIFACT)
                             .flatMap(found -> FrameIntegrity.knownFormat(found, FORMAT, ARTIFACT))
                             .flatMap(found -> FrameIntegrity.intact(found, ARTIFACT))
                             .flatMap(AnchorBlockIndexCodec::parse)
                             .flatMap(index -> theEncodersImage(bytes, index));
    }

    // ---- encode
    private static long sizeOf(AnchorBlockIndex index) {
        return HEADER_BYTES + index.entries()
                                   .stream()
                                   .mapToLong(entry -> ENTRY_FIXED_BYTES + nameOf(entry).length)
                                   .sum() + CRC_BYTES;
    }

    private static byte[] write(AnchorBlockIndex index, int size) {
        var buffer = ByteBuffer.allocate(size);

        buffer.put(FORMAT).putInt(index.entries().size());
        index.entries().forEach(entry -> putEntry(buffer, entry));

        return buffer.putInt(FrameIntegrity.crcOf(buffer.array(),
                                                  buffer.position()))
                     .array();
    }

    private static void putEntry(ByteBuffer buffer, BlockIndexEntry entry) {
        var name = nameOf(entry);

        buffer.putLong(entry.baseOffset())
              .putLong(entry.endOffset())
              .putLong(entry.maxTimestampMs())
              .put(entry.blockId().hash())
              .putInt(name.length)
              .put(name)
              .putInt(entry.blockBytes());
    }

    private static byte[] nameOf(BlockIndexEntry entry) {
        return entry.refName()
                    .getBytes(StandardCharsets.UTF_8);
    }

    // ---- decode: exit. The decoder accepts exactly the encoder's image (ruling C-STR-P1-3): the index is re-encoded and
    // compared with the frame, so a frame the encoder would never write (a negative count with no entries, any other
    // spelling of the same index) is refused here, whatever field produced it. The one check owns the class.
    private static Result<AnchorBlockIndex> theEncodersImage(byte[] bytes, AnchorBlockIndex index) {
        return encode(index).flatMap(image -> Verify.ensure(index,
                                                            found -> Arrays.equals(image, bytes),
                                                            found -> IndexUnreadable.FACTORY.apply(NOT_THE_ENCODERS_IMAGE)));
    }

    // ---- decode: fields. The reads below throw on a field that runs past the frame; `unreadable` is the boundary that
    // turns every such throw into a typed IndexUnreadable carrying the original failure.
    private static Result<AnchorBlockIndex> parse(byte[] bytes) {
        var buffer = ByteBuffer.wrap(bytes, 1, bytes.length - 1 - CRC_BYTES);

        return unreadable(() -> readRawEntries(buffer)).flatMap(AnchorBlockIndexCodec::toEntries)
                         .flatMap(entries -> fullyConsumed(buffer, entries))
                         .flatMap(AnchorBlockIndex::anchorBlockIndex);
    }

    private static Result<List<BlockIndexEntry>> toEntries(List<RawEntry> raws) {
        return Result.firstFailureOf(raws.stream().map(RawEntry::entry).toList());
    }

    private static Result<List<BlockIndexEntry>> fullyConsumed(ByteBuffer buffer, List<BlockIndexEntry> entries) {
        return Verify.ensure(entries,
                             found -> !buffer.hasRemaining(),
                             found -> trailingBytes(ARTIFACT, buffer.remaining()));
    }

    private static <T> Result<T> unreadable(ThrowingFn0<T> reader) {
        return Result.lift(thrown -> IndexUnreadable.FACTORY.apply(Causes.fromThrowable(thrown)),
                           reader);
    }

    private static List<RawEntry> readRawEntries(ByteBuffer buffer) {
        var count = buffer.getInt();
        var raws = new ArrayList<RawEntry>();

        for (var index = 0; index < count; index++) {
            raws.add(readEntry(buffer));
        }

        return raws;
    }

    private static RawEntry readEntry(ByteBuffer buffer) {
        return RawEntry.rawEntry(buffer.getLong(),
                                 buffer.getLong(),
                                 buffer.getLong(),
                                 readBytes(buffer, BlockIndexEntry.HASH_BYTES),
                                 readName(buffer),
                                 buffer.getInt());
    }

    private static byte[] readName(ByteBuffer buffer) {
        return readBytes(buffer, buffer.getInt());
    }

    /// `slice` refuses a negative length or one past the frame before anything is allocated.
    private static byte[] readBytes(ByteBuffer buffer, int length) {
        var window = buffer.slice(buffer.position(), length);
        var bytes = new byte[length];

        window.get(bytes);
        buffer.position(buffer.position() + length);

        return bytes;
    }

    /// An entry as read, before [BlockIndexEntry#blockIndexEntry] checks it: an `end < base`, a block size below 1 or a
    /// blank name, which no writer produces, is refused there as a typed cause instead of a throw.
    private record RawEntry(long baseOffset,
                            long endOffset,
                            long maxTimestampMs,
                            byte[] hash,
                            byte[] refName,
                            int blockBytes) {
        static RawEntry rawEntry(long baseOffset,
                                 long endOffset,
                                 long maxTimestampMs,
                                 byte[] hash,
                                 byte[] refName,
                                 int blockBytes) {
            return new RawEntry(baseOffset, endOffset, maxTimestampMs, hash, refName, blockBytes);
        }

        Result<BlockIndexEntry> entry() {
            return strictName().flatMap(name -> BlockIndexEntry.blockIndexEntry(baseOffset,
                                                                                endOffset,
                                                                                maxTimestampMs,
                                                                                new BlockId(hash),
                                                                                name,
                                                                                blockBytes));
        }

        /// Strict UTF-8: `new String(bytes, UTF_8)` would substitute U+FFFD for a malformed name, so the decoder reports
        /// it and the `unreadable` boundary refuses the frame.
        private Result<String> strictName() {
            return unreadable(() -> StandardCharsets.UTF_8.newDecoder()
                                                          .onMalformedInput(CodingErrorAction.REPORT)
                                                          .onUnmappableCharacter(CodingErrorAction.REPORT)
                                                          .decode(ByteBuffer.wrap(refName))
                                                          .toString());
        }
    }
}
