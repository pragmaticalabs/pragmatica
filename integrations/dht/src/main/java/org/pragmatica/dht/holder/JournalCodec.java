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


/// The frame of the holder journal (C-D9B-MECH, G13): `length (4) | CRC32 of the length (4) | body (length) | CRC32 of the
/// body (4)`, big endian, at most [#MAX_FRAME] bytes in all. The first eight bytes are the frame's header. The body is a
/// one-byte kind and the record's fields.
///
/// Reading a journal ([#scan]) stops at the first invalid frame and judges it. A torn tail is the one frame a crash cut
/// short, and is cut; anything else invalid is damage:
///
/// - fewer than 8 bytes left: torn;
/// - a header whose CRC fails: its length cannot be trusted, so it is torn only when every byte after the 8 header bytes
///   to the end of the file is zero, whatever the header itself holds (an append whose header was only partly written
///   into a tail the file system extended), and the file ends within [#MAX_FRAME] of the frame's start; otherwise damage;
/// - a sound header with a length out of range: damage;
/// - a sound header whose frame runs past the end of the file: torn (the body or its CRC was cut short);
/// - a complete frame whose body CRC fails: torn only when it ends exactly at the end of the file; otherwise damage (F-1);
/// - a frame whose CRC holds but whose body does not decode: damage (it was written whole, so no crash explains it).
///
/// **Guarantee.** A record that was forced and acknowledged survives a crash, and corruption of its header, length
/// included, is refused loudly ([HolderError.JournalDamaged], file untouched) wherever the frame sits, with one
/// exception: when everything after a frame's header is zero through to the end of the file, and the file ends within
/// [#MAX_FRAME] of that frame's start, a header whose CRC fails is read as an append never completed, whatever it holds,
/// and the frame is cut with every frame zeroed behind it. A body as written starts with a non-zero kind byte, so a
/// forced frame whose header alone is corrupted is still refused.
///
/// **Limit.** Media corruption of the FINAL frame's body or body CRC, with its header sound, is byte-for-byte what a torn
/// final write can leave, so that record is cut without a signal. Before the last frame the same corruption is refused.
///
/// A file written without header checksums (`length | body | CRC32 over both`) is not read: it is refused by name
/// ([HolderError.JournalOlderFormat]) and left as it is (#4200).
final class JournalCodec {
    /// The largest frame, header and CRC included. A record that would not fit is refused at [#frame].
    static final int MAX_FRAME = 64 * 1024;
    private static final int LENGTH_BYTES = 4;
    private static final int CRC_BYTES = 4;
    private static final int HEADER_BYTES = LENGTH_BYTES + CRC_BYTES;
    private static final int MAX_BODY = MAX_FRAME - HEADER_BYTES - CRC_BYTES;
    private static final int OLDER_MAX_BODY = MAX_FRAME - LENGTH_BYTES - CRC_BYTES;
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
        DAMAGED,
        OLDER_FORMAT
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
        var frame = ByteBuffer.allocate(HEADER_BYTES + body.length + CRC_BYTES);

        frame.putInt(body.length);
        frame.putInt((int) crcOf(frame.array(), 0, LENGTH_BYTES)).put(body);
        frame.putInt((int) crcOf(frame.array(), HEADER_BYTES, body.length));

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
        return olderFormat(content)
               ? Scan.scan(List.of(), List.of(), 0, content.length, Ending.OLDER_FORMAT)
               : scanFrames(content);
    }

    /// Whether the file starts with a whole frame of the layout that had no header CRC.
    private static boolean olderFormat(byte[] content) {
        if (content.length < LENGTH_BYTES + 1 + CRC_BYTES) {
            return false;
        }

        var length = ByteBuffer.wrap(content).getInt(0);

        return length >= 1
               && length <= OLDER_MAX_BODY
               && LENGTH_BYTES + length + CRC_BYTES <= content.length
               && !headerHolds(content, 0)
               && crcHolds(content, 0, LENGTH_BYTES + length);
    }

    private static Scan scanFrames(byte[] content) {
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

        if (remaining < HEADER_BYTES) {
            return FrameRead.Invalid.invalid(true);
        }

        if (!headerHolds(content, offset)) {
            return FrameRead.Invalid.invalid(remaining <= MAX_FRAME && zeroFrom(content, offset + HEADER_BYTES));
        }

        var length = ByteBuffer.wrap(content).getInt(offset);

        if (length < 1 || length > MAX_BODY) {
            return FrameRead.Invalid.invalid(false);
        }

        var end = offset + HEADER_BYTES + length + CRC_BYTES;

        if (end > content.length) {
            return FrameRead.Invalid.invalid(true);
        }

        return crcHolds(content, offset + HEADER_BYTES, length)
               ? decoded(content, offset + HEADER_BYTES, length, end)
               : FrameRead.Invalid.invalid(end == content.length);
    }

    private static boolean headerHolds(byte[] content, int offset) {
        return content.length - offset >= HEADER_BYTES && crcHolds(content, offset, LENGTH_BYTES);
    }

    /// Whether the CRC32 stored right after the `length` bytes at `offset` is theirs.
    private static boolean crcHolds(byte[] content, int offset, int length) {
        return crcOf(content, offset, length) == Integer.toUnsignedLong(ByteBuffer.wrap(content).getInt(offset + length));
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
