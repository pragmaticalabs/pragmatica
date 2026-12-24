// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.stream.storage;

import java.nio.ByteBuffer;
import java.util.Arrays;

import org.pragmatica.aether.slice.stream.OwnerEpoch;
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
import static org.pragmatica.lang.Option.none;


/// The persisted form of a [PartitionAnchor], the payload of the partition's durable anchor. LEVEL A, as
/// [AnchorBlockIndexCodec]: a decode returns the anchor or a typed refusal, never a partial value.
///
/// **Frame** (big-endian), format 2:
/// ```
/// format (1, = 2) | kind (1: 0 settled, 1 restarting) | low offset (8) | epoch term (8) | epoch seq (8)
/// the index, as the complete format 1 frame of [AnchorBlockIndexCodec]
/// CRC32C of everything before it (4)
/// ```
/// An absent epoch is term 0, seq 0, which no [OwnerEpoch] is; a settled anchor has none.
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
    private static final int HEADER_BYTES = 1 + 1 + 8 + 8 + 8;
    private static final int MINIMUM_BYTES = HEADER_BYTES + FrameIntegrity.CRC_BYTES;
    private static final long MAX_BYTES = Integer.MAX_VALUE - 8L;

    private static final Cause NOT_THE_ENCODERS_IMAGE = Causes.cause("The frame is not the image the encoder writes for the anchor it holds");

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
            case Settled settled -> frame(SETTLED, settled.lowFloor(), none(), index);
            case Restarting restarting -> frame(RESTARTING,
                                                restarting.start().lowOffset(),
                                                restarting.start().lastEpoch(),
                                                index);
        };
    }

    private static Result<byte[]> frame(byte kind, long lowOffset, Option<OwnerEpoch> epoch, byte[] index) {
        return Verify.ensure((long) MINIMUM_BYTES + index.length,
                             Verify.Is::lessThanOrEqualTo,
                             MAX_BYTES,
                             IndexTooLarge.FACTORY).map(size -> write(ByteBuffer.allocate(size.intValue()),
                                                                      kind,
                                                                      lowOffset,
                                                                      epoch,
                                                                      index));
    }

    private static byte[] write(ByteBuffer buffer, byte kind, long lowOffset, Option<OwnerEpoch> epoch, byte[] index) {
        buffer.put(FORMAT)
              .put(kind)
              .putLong(lowOffset)
              .putLong(epoch.map(OwnerEpoch::term).or(0L))
              .putLong(epoch.map(OwnerEpoch::seq).or(0L))
              .put(index);

        return buffer.putInt(FrameIntegrity.crcOf(buffer.array(),
                                                  buffer.position()))
                     .array();
    }

    // ---- decode
    private static Result<PartitionAnchor> decodeFramed(byte[] bytes) {
        return FrameIntegrity.longEnough(bytes, MINIMUM_BYTES, ARTIFACT)
                             .flatMap(found -> FrameIntegrity.knownFormat(found, FORMAT, ARTIFACT))
                             .flatMap(found -> FrameIntegrity.intact(found, ARTIFACT))
                             .flatMap(PartitionAnchorCodec::parse)
                             .flatMap(anchor -> theEncodersImage(bytes, anchor));
    }

    /// Total: [FrameIntegrity#longEnough] has seen the whole header.
    private static Result<PartitionAnchor> parse(byte[] bytes) {
        var header = ByteBuffer.wrap(bytes, 1, HEADER_BYTES - 1);
        var kind = header.get();
        var lowOffset = header.getLong();
        var term = header.getLong();
        var seq = header.getLong();

        return AnchorBlockIndexCodec.decode(Arrays.copyOfRange(bytes,
                                                               HEADER_BYTES,
                                                               bytes.length - FrameIntegrity.CRC_BYTES)).flatMap(index -> anchorOf(kind,
                                                                                                                                   lowOffset,
                                                                                                                                   term,
                                                                                                                                   seq,
                                                                                                                                   index));
    }

    /// Any kind but `RESTARTING` is read as settled; the image check then refuses every kind the encoder does not write.
    private static Result<PartitionAnchor> anchorOf(byte kind,
                                                    long lowOffset,
                                                    long term,
                                                    long seq,
                                                    AnchorBlockIndex index) {
        return kind == RESTARTING
               ? epochOf(term, seq).flatMap(epoch -> LogStart.logStart(lowOffset, epoch))
                        .map(start -> Restarting.restarting(index, start))
               : Verify.ensure(lowOffset, Verify.Is::nonNegative, OFFSET_BELOW_ZERO).map(floor -> Settled.settled(index,
                                                                                                                  floor));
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
