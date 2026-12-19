// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.dht.holder;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;
import java.util.function.Supplier;
import java.util.stream.IntStream;
import java.util.zip.CRC32;

import org.pragmatica.consensus.NodeId;
import org.pragmatica.dht.api.CommunityId;
import org.pragmatica.dht.api.DelSeq;
import org.pragmatica.dht.api.GcStamp;
import org.pragmatica.dht.api.RingId;
import org.pragmatica.dht.api.RingView;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.utils.Causes;
import org.pragmatica.storage.BlockId;


/// The frame of the holder journal (C-D9B-MECH, G13): `length (4) | body (length) | CRC32 over length and body (4)`, big
/// endian, at most [#MAX_FRAME] bytes in all. The body is a one-byte kind and the record's fields.
///
/// Reading a journal ([#scan]) stops at the first invalid frame and judges it. An invalid frame that ends at the end of
/// the file within [#MAX_FRAME] bytes is a torn tail, the one frame a crash cut short; anything else invalid is damage:
///
/// - fewer than 4 bytes left: torn;
/// - a length out of range: its end cannot be found, so it is torn only when every byte from it to the end of the file is
///   zero (a tail the file system extended but never wrote) and that tail is within [#MAX_FRAME]; otherwise damage;
/// - a frame running past the end of the file: torn only when its start is within [#MAX_FRAME] of the end and no whole,
///   CRC-valid frame starts anywhere after its start; otherwise damage (B2: a corrupt length in the middle runs past the
///   end too, but the frames written after it are still there, and the search finds them). The search tries every
///   offset of a tail of at most [#MAX_FRAME] bytes; a CRC32 match by chance at one offset has odds of 2^-32;
/// - a complete frame whose CRC fails: torn only when it ends exactly at the end of the file; otherwise damage (F-1);
/// - a frame whose CRC holds but whose body does not decode: damage (it was written whole, so no crash explains it).
///
/// **Limit (C-D9B-TAIL).** The guarantee is crash-stop: a record that was forced and acknowledged survives any crash, and
/// damage anywhere before the tail with a valid frame after it is refused loudly ([HolderError.JournalDamaged], file
/// untouched). Media corruption of the final frame's length field is NOT detected: that record reads as a torn write and is
/// lost. At the true tail a length that runs past the end of the file is byte-for-byte a torn final write, so the length
/// alone cannot separate them. Detection is #4200 (a CRC over each frame header, length included).
///
/// There is no reader for D9a's fixed 53-byte frames: D9a never ran in production and no compatibility is owed (G13).
final class JournalCodec {
    /// The largest frame, header and CRC included. A record that would not fit is refused at [#frame].
    static final int MAX_FRAME = 64 * 1024;
    private static final int LENGTH_BYTES = 4;
    private static final int CRC_BYTES = 4;
    private static final int MAX_BODY = MAX_FRAME - LENGTH_BYTES - CRC_BYTES;
    private static final int HASH_LENGTH = 32;
    private static final HexFormat HEX = HexFormat.of();
    private static final byte PUT = 1;
    private static final byte BUMP = 2;
    private static final byte DROP = 3;
    private static final byte DELETE = 4;
    private static final byte INC_CLOSE = 5;
    private static final byte COLLECT = 6;
    private static final byte VIEW = 7;
    private static final byte PEER = 8;
    private static final byte TOMB = 9;
    private static final byte DSTAMP = 10;
    private static final byte NOT_COLLECTED = 0;
    private static final byte COLLECTED = 1;
    private static final byte GLOBAL_RING = 0;
    private static final byte COMMUNITY_RING = 1;

    private static final Cause IMPOSSIBLE_COUNT = Causes.cause("Journal record has a node count its body cannot hold");

    private static final Cause TRAILING_BYTES = Causes.cause("Journal record has bytes after its last field");

    private static final Cause UNKNOWN_COLLECTED_FLAG = Causes.cause("Checkpoint anchor has an unknown collected-stamp flag");

    private JournalCodec() {}

    /// How reading a journal ended.
    enum Ending {
        CLEAN,
        TORN_TAIL,
        DAMAGED
    }

    /// The records of a journal in order, the offset each one ends at, the end of the last valid frame, the file size, and
    /// how reading ended.
    record Scan(List<StateRecord> records, List<Long> ends, long validEnd, long size, Ending ending) {
        static Scan scan(List<StateRecord> records, List<Long> ends, long validEnd, long size, Ending ending) {
            return new Scan(List.copyOf(records), List.copyOf(ends), validEnd, size, ending);
        }
    }

    /// One frame read at an offset: a record and the offset after it, or an invalid frame judged torn or not.
    private sealed interface FrameRead {
        record Valid(StateRecord record, int end) implements FrameRead {
            static Valid valid(StateRecord record, int end) {
                return new Valid(record, end);
            }
        }

        record Invalid(boolean torn) implements FrameRead {
            static Invalid invalid(boolean torn) {
                return new Invalid(torn);
            }
        }
    }

    // --- writing
    /// The frame of `record`, or a refusal when its body exceeds [#MAX_FRAME].
    static Result<byte[]> frame(StateRecord record) {
        return Result.lift(Causes::fromThrowable, () -> body(record)).map(JournalCodec::framed);
    }

    private static byte[] framed(byte[] body) {
        var frame = ByteBuffer.allocate(LENGTH_BYTES + body.length + CRC_BYTES);

        frame.putInt(body.length).put(body);
        frame.putInt((int) crcOf(frame.array(), 0, LENGTH_BYTES + body.length));

        return frame.array();
    }

    private static long crcOf(byte[] content, int offset, int length) {
        var crc = new CRC32();

        crc.update(content, offset, length);

        return crc.getValue();
    }

    /// The body: a kind byte and the fields. Throws on a body over [#MAX_BODY] (lifted by [#frame]).
    private static byte[] body(StateRecord record) {
        var body = ByteBuffer.allocate(MAX_BODY);

        switch (record) {
            case StateRecord.Put put -> putStamped(body.put(PUT), put.blockId(), put.stamp());
            case StateRecord.Bump bump -> putStamped(body.put(BUMP), bump.blockId(), bump.stamp());
            case StateRecord.Drop drop -> body.put(DROP).put(drop.blockId().hash());
            case StateRecord.Delete delete -> putDelete(body.put(DELETE), delete);
            case StateRecord.IncarnationClose close -> body.put(INC_CLOSE).putLong(close.nextInc());
            case StateRecord.Collect collect -> putDelSeq(body.put(COLLECT), collect.target());
            case StateRecord.View view -> putView(body.put(VIEW), view.view());
            case StateRecord.Peer peer -> putDelSeq(putString(body.put(PEER),
                                                              peer.node().id()),
                                                    peer.prefix());
            case StateRecord.Tomb tomb -> putStamp(putDelSeq(body.put(TOMB).put(tomb.blockId().hash()),
                                                             tomb.tombstone().delSeq()),
                                                   tomb.tombstone().gcStamp());
            case StateRecord.DelStamp delStamp -> putStamp(body.put(DSTAMP), delStamp.stamp());
        }

        return written(body);
    }

    private static byte[] written(ByteBuffer body) {
        var bytes = new byte[body.position()];

        body.flip().get(bytes);

        return bytes;
    }

    // --- the checkpoint anchor's value (C-D9B-2 G2, G6, G8)
    /// The value of `anchor`: `generation (8) | snapshotRecords (8) | snapshotEnd (8) | view | appliedDelPrefix (16) |
    /// gcFloor (16) | collected flag (1) [| collectedGcStamp (16)]`, the view and the sequences in the journal's own
    /// encoding. The tier frames it (version, length, CRC32C), so it carries no frame of its own. Refused when it exceeds
    /// [#MAX_BODY].
    static Result<byte[]> anchorValue(PartitionCheckpointAnchor anchor) {
        return Result.lift(Causes::fromThrowable, () -> anchorBytes(anchor));
    }

    private static byte[] anchorBytes(PartitionCheckpointAnchor anchor) {
        var body = ByteBuffer.allocate(MAX_BODY);

        putCollected(putDelSeq(putDelSeq(putView(body.putLong(anchor.generation())
                                                     .putLong(anchor.snapshotRecords())
                                                     .putLong(anchor.snapshotEnd()),
                                                 anchor.view()),
                                         anchor.appliedDelPrefix()),
                               anchor.gcFloor()),
                     anchor.collectedGcStamp());

        return written(body);
    }

    private static ByteBuffer putCollected(ByteBuffer body, Option<GcStamp> collected) {
        return collected.fold(() -> body.put(NOT_COLLECTED), stamp -> putStamp(body.put(COLLECTED), stamp));
    }

    /// The anchor `value` holds; refused when any field does not decode or bytes follow the last one.
    static Result<PartitionCheckpointAnchor> anchor(byte[] value) {
        var body = ByteBuffer.wrap(value);

        return Result.all(lifted(body::getLong),
                          lifted(body::getLong),
                          lifted(body::getLong),
                          view(body),
                          delSeq(body),
                          delSeq(body),
                          collected(body))
                     .map(PartitionCheckpointAnchor::partitionCheckpointAnchor)
                     .flatMap(anchor -> consumed(body, anchor));
    }

    private static Result<Option<GcStamp>> collected(ByteBuffer body) {
        return lifted(body::get).flatMap(flag -> collectedOf(flag, body));
    }

    private static Result<Option<GcStamp>> collectedOf(byte flag, ByteBuffer body) {
        return switch (flag) {
            case NOT_COLLECTED -> Result.success(Option.none());
            case COLLECTED -> stamp(body).map(Option::some);
            default -> UNKNOWN_COLLECTED_FLAG.result();
        };
    }

    private static ByteBuffer putStamped(ByteBuffer body, BlockId blockId, GcStamp stamp) {
        return putStamp(body.put(blockId.hash()),
                        stamp);
    }

    private static ByteBuffer putDelete(ByteBuffer body, StateRecord.Delete delete) {
        return putStamp(putDelSeq(body.put(delete.blockId().hash()),
                                  delete.delSeq()),
                        delete.gcStamp());
    }

    private static ByteBuffer putStamp(ByteBuffer body, GcStamp stamp) {
        return body.putLong(stamp.authInc())
                   .putLong(stamp.gcEpoch());
    }

    private static ByteBuffer putDelSeq(ByteBuffer body, DelSeq delSeq) {
        return body.putLong(delSeq.authInc())
                   .putLong(delSeq.delIdx());
    }

    private static ByteBuffer putView(ByteBuffer body, RingView view) {
        putRingId(body,
                  view.ringId()).putLong(view.authInc())
                 .putLong(view.ringEpoch())
                 .putLong(view.gcEpoch())
                 .putInt(view.rf())
                 .putInt(view.cf());

        return putNodes(putNodes(body, view.writeView()), view.readView());
    }

    private static ByteBuffer putRingId(ByteBuffer body, RingId ringId) {
        return switch (ringId) {
            case RingId.Global _ -> body.put(GLOBAL_RING);
            case RingId.Community community -> putString(body.put(COMMUNITY_RING),
                                                         community.communityId().value());
        };
    }

    /// The nodes sorted by id, so one view always encodes to the same bytes.
    private static ByteBuffer putNodes(ByteBuffer body, Set<NodeId> nodes) {
        body.putInt(nodes.size());
        nodes.stream().sorted().forEach(node -> putString(body, node.id()));

        return body;
    }

    private static ByteBuffer putString(ByteBuffer body, String value) {
        var bytes = value.getBytes(StandardCharsets.UTF_8);

        return body.putInt(bytes.length)
                   .put(bytes);
    }

    // --- reading
    /// Every valid frame of `content` in order, up to the first invalid one, judged as above.
    static Scan scan(byte[] content) {
        var records = new ArrayList<StateRecord>();
        var ends = new ArrayList<Long>();
        var offset = 0;
        var ending = Ending.CLEAN;

        while (offset < content.length) {
            var read = frameAt(content, offset);

            if (read instanceof FrameRead.Valid valid) {
                records.add(valid.record());
                ends.add((long) valid.end());
                offset = valid.end();
            } else {
                ending = ((FrameRead.Invalid) read).torn()
                         ? Ending.TORN_TAIL
                         : Ending.DAMAGED;
                break;
            }
        }

        return Scan.scan(records, ends, offset, content.length, ending);
    }

    private static FrameRead frameAt(byte[] content, int offset) {
        var remaining = content.length - offset;

        if (remaining < LENGTH_BYTES) {
            return FrameRead.Invalid.invalid(true);
        }

        var length = ByteBuffer.wrap(content).getInt(offset);

        if (length < 1 || length > MAX_BODY) {
            return FrameRead.Invalid.invalid(remaining <= MAX_FRAME && zeroFrom(content, offset));
        }

        var end = offset + LENGTH_BYTES + length + CRC_BYTES;

        if (end > content.length) {
            return FrameRead.Invalid.invalid(remaining <= MAX_FRAME && !wholeFrameFrom(content, offset + 1));
        }

        return crcHolds(content, offset, length, end)
               ? decoded(content, offset + LENGTH_BYTES, length, end)
               : FrameRead.Invalid.invalid(end == content.length);
    }

    private static boolean crcHolds(byte[] content, int offset, int length, int end) {
        return crcOf(content, offset, LENGTH_BYTES + length) == Integer.toUnsignedLong(ByteBuffer.wrap(content).getInt(end - CRC_BYTES));
    }

    /// Whether a whole, CRC-valid frame starts at any offset from `from` to the end of `content` (B2).
    private static boolean wholeFrameFrom(byte[] content, int from) {
        return IntStream.range(from, content.length).anyMatch(start -> wholeFrameAt(content, start));
    }

    private static boolean wholeFrameAt(byte[] content, int start) {
        if (content.length - start < LENGTH_BYTES + 1 + CRC_BYTES) {
            return false;
        }

        var length = ByteBuffer.wrap(content).getInt(start);
        var end = (long) start + LENGTH_BYTES + length + CRC_BYTES;

        return length >= 1
               && length <= MAX_BODY
               && end <= content.length
               && crcHolds(content, start, length, (int) end);
    }

    private static boolean zeroFrom(byte[] content, int offset) {
        for (var i = offset; i < content.length; i++) {
            if (content[i] != 0) {
                return false;
            }
        }

        return true;
    }

    private static FrameRead decoded(byte[] content, int bodyOffset, int length, int end) {
        return record(ByteBuffer.wrap(content, bodyOffset, length).slice()).fold(_ -> FrameRead.Invalid.invalid(false),
                                                                                 record -> FrameRead.Valid.valid(record,
                                                                                                                 end));
    }

    private static Result<StateRecord> record(ByteBuffer body) {
        return lifted(body::get).flatMap(kind -> recordOf(kind, body))
                     .flatMap(record -> consumed(body, record));
    }

    private static <T> Result<T> consumed(ByteBuffer body, T decoded) {
        return body.hasRemaining()
               ? TRAILING_BYTES.result()
               : Result.success(decoded);
    }

    private static Result<StateRecord> recordOf(byte kind, ByteBuffer body) {
        return switch (kind) {
            case PUT -> Result.all(blockId(body), stamp(body)).map(StateRecord.Put::put);
            case BUMP -> Result.all(blockId(body), stamp(body)).map(StateRecord.Bump::bump);
            case DROP -> blockId(body).map(StateRecord.Drop::drop);
            case DELETE -> Result.all(blockId(body), delSeq(body), stamp(body)).map(StateRecord.Delete::delete);
            case INC_CLOSE -> lifted(body::getLong).map(StateRecord.IncarnationClose::incarnationClose);
            case COLLECT -> delSeq(body).map(StateRecord.Collect::collect);
            case VIEW -> view(body).map(StateRecord.View::view);
            case PEER -> Result.all(nodeId(body), delSeq(body)).map(StateRecord.Peer::peer);
            case TOMB -> Result.all(blockId(body), delSeq(body), stamp(body)).map(StateRecord.Tomb::tomb);
            case DSTAMP -> stamp(body).map(StateRecord.DelStamp::delStamp);
            default -> Causes.cause("Unknown journal record kind " + kind).result();
        };
    }

    private static Result<BlockId> blockId(ByteBuffer body) {
        return lifted(() -> bytes(body, HASH_LENGTH)).flatMap(hash -> BlockId.fromHex(HEX.formatHex(hash)));
    }

    private static Result<GcStamp> stamp(ByteBuffer body) {
        return Result.all(lifted(body::getLong), lifted(body::getLong)).map(GcStamp::gcStamp);
    }

    private static Result<DelSeq> delSeq(ByteBuffer body) {
        return Result.all(lifted(body::getLong), lifted(body::getLong)).map(DelSeq::delSeq);
    }

    private static Result<RingView> view(ByteBuffer body) {
        return Result.all(ringId(body),
                          lifted(body::getLong),
                          lifted(body::getLong),
                          lifted(body::getLong),
                          lifted(body::getInt),
                          lifted(body::getInt),
                          nodes(body),
                          nodes(body)).map(RingView::ringView);
    }

    private static Result<RingId> ringId(ByteBuffer body) {
        return lifted(body::get).flatMap(tag -> ringIdOf(tag, body));
    }

    private static Result<RingId> ringIdOf(byte tag, ByteBuffer body) {
        return switch (tag) {
            case GLOBAL_RING -> Result.success(RingId.Global.global());
            case COMMUNITY_RING -> string(body).map(CommunityId::communityId).map(RingId.Community::community);
            default -> Causes.cause("Unknown ring id tag " + tag).result();
        };
    }

    /// A count no body could hold (each node takes at least its 4-byte length) is refused before any is read.
    private static Result<Set<NodeId>> nodes(ByteBuffer body) {
        return lifted(body::getInt).filter(IMPOSSIBLE_COUNT,
                                           count -> count >= 0 && count <= body.remaining() / 4)
                     .flatMap(count -> nodeIds(body, count));
    }

    private static Result<Set<NodeId>> nodeIds(ByteBuffer body, int count) {
        var nodes = new ArrayList<Result<NodeId>>();

        for (var i = 0; i < count; i++) {
            nodes.add(nodeId(body));
        }

        return Result.allOf(nodes).map(Set::copyOf);
    }

    private static Result<NodeId> nodeId(ByteBuffer body) {
        return string(body).flatMap(NodeId::nodeId);
    }

    private static Result<String> string(ByteBuffer body) {
        return lifted(body::getInt).flatMap(length -> lifted(() -> bytes(body, length)))
                     .map(bytes -> new String(bytes, StandardCharsets.UTF_8));
    }

    /// Throws (lifted by the callers) on a length the body cannot hold, before allocating it.
    private static byte[] bytes(ByteBuffer body, int length) {
        var bytes = new byte[Math.min(length, body.remaining() + 1)];

        body.get(bytes);

        return bytes;
    }

    private static <T> Result<T> lifted(Supplier<T> read) {
        return Result.lift(Causes::fromThrowable, read::get);
    }
}
