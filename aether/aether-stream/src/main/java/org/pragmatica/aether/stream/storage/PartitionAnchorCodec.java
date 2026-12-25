// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.stream.storage;

import java.nio.ByteBuffer;
import java.util.Arrays;

import org.pragmatica.aether.slice.stream.OwnerEpoch;
import org.pragmatica.aether.stream.storage.LogMark.CatchUpUnfinished;
import org.pragmatica.aether.stream.storage.LogMark.Unrecognized;
import org.pragmatica.aether.stream.storage.PartitionAnchor.IndexOnly;
import org.pragmatica.aether.stream.storage.PartitionAnchor.Restarting;
import org.pragmatica.aether.stream.storage.PartitionAnchor.Settled;
import org.pragmatica.aether.stream.storage.PartitionStorageError.IndexTooLarge;
import org.pragmatica.aether.stream.storage.PartitionStorageError.IndexUnreadable;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Verify;
import org.pragmatica.lang.utils.Causes;

import static org.pragmatica.aether.stream.storage.PartitionStorageError.General.OFFSET_BELOW_ZERO;
import static org.pragmatica.aether.stream.storage.PartitionStorageError.Truncated.truncated;
import static org.pragmatica.lang.Option.none;
import static org.pragmatica.lang.Option.some;


/// The persisted form of a [PartitionAnchor], the payload of the partition's durable anchor. LEVEL A, as
/// [AnchorBlockIndexCodec]: a decode returns the anchor or a typed refusal, never a partial value.
///
/// **Frame** (big-endian), format 2:
/// ```
/// format (1, = 2) | kind (1: 0 settled, 1 restarting) | low offset (8) | epoch term (8) | epoch seq (8)
/// mark length (2, 0 = no mark) | mark
/// the index, as the complete format 1 frame of [AnchorBlockIndexCodec]
/// CRC32C of everything before it (4)
/// ```
/// An absent epoch is term 0, seq 0, which no [OwnerEpoch] is; a settled anchor has none.
///
/// **Mark** ([LogMark]): `version (1, = 1) | reason (1, 1 = catch-up unfinished) | epoch term (8) | epoch seq (8)`. The version comes
/// first, so that a later one can change all that follows. Any other image is a mark too, [LogMark.Unrecognized], and is written
/// back unchanged: an anchor is never refused, and a log never read as unmarked, because of a mark this build does not know. A
/// restarting anchor without a mark is refused.
///
/// Format 1 is the index frame alone ([IndexOnly]): anchors written before format 2 are still read.
///
/// **Inverse pair.** `decode` re-encodes what it read and compares it with the frame, so it accepts exactly what `encode` writes;
/// `encode` takes validated values and refuses only a frame too large for a Java array.
final class PartitionAnchorCodec {
    static final String ARTIFACT = "partition anchor";
    static final byte FORMAT = 2;
    private static final byte SETTLED = 0;
    private static final byte RESTARTING = 1;
    private static final int HEADER_BYTES = 1 + 1 + 8 + 8 + 8 + 2;
    private static final int MINIMUM_BYTES = HEADER_BYTES + FrameIntegrity.CRC_BYTES;
    private static final byte MARK_VERSION = 1;
    private static final byte CATCH_UP_UNFINISHED = 1;
    private static final int MARK_BYTES = 1 + 1 + 8 + 8;
    private static final long MAX_BYTES = Integer.MAX_VALUE - 8L;

    private static final Cause NOT_THE_ENCODERS_IMAGE = Causes.cause("The frame is not the image the encoder writes for the anchor it holds");

    private static final Cause RESTART_WITHOUT_MARK = Causes.cause("The anchor of an unfinished restart holds no mark");

    private PartitionAnchorCodec() {}

    static Result<byte[]> encode(PartitionAnchor anchor) {
        return AnchorBlockIndexCodec.encode(anchor.index()).flatMap(index -> framed(anchor, index));
    }

    static Result<PartitionAnchor> decode(byte[] bytes) {
        return bytes.length > 0 && bytes[0] == AnchorBlockIndexCodec.FORMAT
               ? AnchorBlockIndexCodec.decode(bytes).map(IndexOnly::indexOnly)
               : decodeFramed(bytes);
    }

    // ---- encode
    private static Result<byte[]> framed(PartitionAnchor anchor, byte[] index) {
        return switch (anchor) {
            case IndexOnly _ -> Result.success(index);
            case Settled settled -> frame(SETTLED, settled.lowFloor(), none(), settled.mark(), index);
            case Restarting restarting -> frame(RESTARTING,
                                                restarting.start().lowOffset(),
                                                restarting.start().lastEpoch(),
                                                some(restarting.mark()),
                                                index);
        };
    }

    private static Result<byte[]> frame(byte kind,
                                        long lowOffset,
                                        Option<OwnerEpoch> epoch,
                                        Option<LogMark> mark,
                                        byte[] index) {
        var markImage = mark.map(PartitionAnchorCodec::markImage).or(new byte[0]);

        return Verify.ensure((long) MINIMUM_BYTES + markImage.length + index.length,
                             Verify.Is::lessThanOrEqualTo,
                             MAX_BYTES,
                             IndexTooLarge.FACTORY).map(size -> write(ByteBuffer.allocate(size.intValue()),
                                                                      kind,
                                                                      lowOffset,
                                                                      epoch,
                                                                      markImage,
                                                                      index));
    }

    private static byte[] write(ByteBuffer buffer,
                                byte kind,
                                long lowOffset,
                                Option<OwnerEpoch> epoch,
                                byte[] mark,
                                byte[] index) {
        buffer.put(FORMAT)
              .put(kind)
              .putLong(lowOffset)
              .putLong(epoch.map(OwnerEpoch::term).or(0L))
              .putLong(epoch.map(OwnerEpoch::seq).or(0L))
              .putShort((short) mark.length)
              .put(mark)
              .put(index);

        return buffer.putInt(FrameIntegrity.crcOf(buffer.array(),
                                                  buffer.position()))
                     .array();
    }

    private static byte[] markImage(LogMark mark) {
        return switch (mark) {
            case CatchUpUnfinished(var orderedBy) -> ByteBuffer.allocate(MARK_BYTES).put(MARK_VERSION).put(CATCH_UP_UNFINISHED).putLong(orderedBy.term()).putLong(orderedBy.seq()).array();
            case Unrecognized unrecognized -> unrecognized.image();
        };
    }

    // ---- decode
    private static Result<PartitionAnchor> decodeFramed(byte[] bytes) {
        return FrameIntegrity.longEnough(bytes, MINIMUM_BYTES, ARTIFACT)
                             .flatMap(found -> FrameIntegrity.knownFormat(found, FORMAT, ARTIFACT))
                             .flatMap(found -> FrameIntegrity.intact(found, ARTIFACT))
                             .flatMap(PartitionAnchorCodec::parse)
                             .flatMap(anchor -> theEncodersImage(bytes, anchor));
    }

    /// Reads the header, which [FrameIntegrity#longEnough] has seen whole; the mark after it has a length of its own.
    private static Result<PartitionAnchor> parse(byte[] bytes) {
        var header = ByteBuffer.wrap(bytes, 1, HEADER_BYTES - 1);
        var kind = header.get();
        var lowOffset = header.getLong();
        var term = header.getLong();
        var seq = header.getLong();
        var indexAt = HEADER_BYTES + Short.toUnsignedInt(header.getShort());

        return Verify.ensure(bytes,
                             found -> indexAt <= found.length - FrameIntegrity.CRC_BYTES,
                             found -> truncated(ARTIFACT, found.length))
                     .flatMap(found -> indexFrom(found, indexAt))
                     .flatMap(index -> anchorOf(kind,
                                                lowOffset,
                                                term,
                                                seq,
                                                markOf(Arrays.copyOfRange(bytes, HEADER_BYTES, indexAt)),
                                                index));
    }

    private static Result<AnchorBlockIndex> indexFrom(byte[] bytes, int indexAt) {
        return AnchorBlockIndexCodec.decode(Arrays.copyOfRange(bytes, indexAt, bytes.length - FrameIntegrity.CRC_BYTES));
    }

    private static Option<LogMark> markOf(byte[] image) {
        return image.length == 0
               ? none()
               : some(knownMark(image).or(Unrecognized.unrecognized(image)));
    }

    private static Option<LogMark> knownMark(byte[] image) {
        return image.length == MARK_BYTES && image[0] == MARK_VERSION && image[1] == CATCH_UP_UNFINISHED
               ? catchUpUnfinished(ByteBuffer.wrap(image, 2, MARK_BYTES - 2))
               : none();
    }

    private static Option<LogMark> catchUpUnfinished(ByteBuffer epoch) {
        return OwnerEpoch.ownerEpoch(epoch.getLong(),
                                     epoch.getLong())
                         .option()
                         .map(CatchUpUnfinished::catchUpUnfinished);
    }

    /// Any kind but `RESTARTING` is read as settled; the image check then refuses every kind the encoder does not write.
    private static Result<PartitionAnchor> anchorOf(byte kind,
                                                    long lowOffset,
                                                    long term,
                                                    long seq,
                                                    Option<LogMark> mark,
                                                    AnchorBlockIndex index) {
        return kind == RESTARTING
               ? restartingOf(lowOffset, term, seq, mark, index)
               : Verify.ensure(lowOffset, Verify.Is::nonNegative, OFFSET_BELOW_ZERO).map(floor -> Settled.settled(index,
                                                                                                                  floor,
                                                                                                                  mark));
    }

    private static Result<PartitionAnchor> restartingOf(long lowOffset,
                                                        long term,
                                                        long seq,
                                                        Option<LogMark> mark,
                                                        AnchorBlockIndex index) {
        return mark.toResult(IndexUnreadable.indexUnreadable(RESTART_WITHOUT_MARK))
                   .flatMap(set -> markedRestart(lowOffset, term, seq, set, index));
    }

    private static Result<PartitionAnchor> markedRestart(long lowOffset,
                                                         long term,
                                                         long seq,
                                                         LogMark mark,
                                                         AnchorBlockIndex index) {
        return epochOf(term, seq).flatMap(epoch -> LogStart.logStart(lowOffset, epoch))
                      .map(start -> Restarting.restarting(index, start, mark));
    }

    private static Result<Option<OwnerEpoch>> epochOf(long term, long seq) {
        return term == 0 && seq == 0
               ? Result.success(none())
               : OwnerEpoch.ownerEpoch(term, seq).map(Option::some);
    }

    private static Result<PartitionAnchor> theEncodersImage(byte[] bytes, PartitionAnchor anchor) {
        return encode(anchor).flatMap(image -> Verify.ensure(anchor,
                                                             _ -> Arrays.equals(image, bytes),
                                                             _ -> IndexUnreadable.FACTORY.apply(NOT_THE_ENCODERS_IMAGE)));
    }
}
