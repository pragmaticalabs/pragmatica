// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.dht.holder;

import java.nio.ByteBuffer;
import java.nio.channels.Channels;
import java.nio.channels.FileChannel;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.Map;
import java.util.zip.CRC32;

import org.pragmatica.dht.api.GcStamp;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Functions.Fn1;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.io.FileOps;
import org.pragmatica.lang.utils.Causes;
import org.pragmatica.storage.BlockId;

import static org.pragmatica.dht.holder.HolderError.JournalDamaged.journalDamaged;
import static org.pragmatica.lang.Option.none;
import static org.pragmatica.lang.Option.some;
import static org.pragmatica.lang.Unit.unit;


/// The durable stamp journal of one partition of the `dht-global` store (dht.md section 5): one append-only file whose
/// records say which blocks the partition lists and at which stamp. A record is `kind, block hash, authInc, gcEpoch,
/// CRC32` (53 bytes); [#append] returns only after the record was written and forced, so an acknowledged stamp survives a
/// crash. A record whose force failed may still be on the disk: the caller treats such an append as of unknown outcome.
///
/// A tail the crash cut short (a short or CRC-failing record) ends the replay and is cut off when the journal is opened,
/// so the next record never follows garbage. A crash cuts at most the one frame being appended (each append is forced
/// before the next, and a failed append is overwritten in place), so more than one frame after the last valid record is
/// damage, not a tear: opening is refused ([HolderError.JournalDamaged]) and the file is left as it is, so no later
/// acknowledged record is cut. Compaction into the checkpoint anchor is D9b's.
final class StampJournal {
    private static final int HASH_LENGTH = 32;
    private static final int BODY_LENGTH = 1 + HASH_LENGTH + 8 + 8;
    private static final int FRAME_LENGTH = BODY_LENGTH + 4;
    private static final HexFormat HEX = HexFormat.of();

    /// Makes what was written to the journal file durable: `FileChannel.force(true)` in production, a test seam otherwise.
    interface Forcer extends Fn1<Result<Unit>, FileChannel> {}

    /// What a record says about a block.
    enum Kind {
        PUT((byte) 1),
        BUMP((byte) 2),
        DROP((byte) 3);
        private final byte code;
        Kind(byte code) {
            this.code = code;
        }
        static Option<Kind> ofCode(byte code) {
            for (var kind : values()) {
                if (kind.code == code) {
                    return some(kind);
                }
            }

            return none();
        }
    }

    /// One record: what happened to `blockId`, and the stamp it carries.
    record Entry(Kind kind, BlockId blockId, GcStamp stamp) {
        static Entry entry(Kind kind, BlockId blockId, GcStamp stamp) {
            return new Entry(kind, blockId, stamp);
        }
    }

    private record Replay(Map<BlockId, GcStamp> stamps, long validEnd, long size) {
        static Replay replay(Map<BlockId, GcStamp> stamps, long validEnd, long size) {
            return new Replay(stamps, validEnd, size);
        }

        boolean hasTornTail() {
            return validEnd < size;
        }

        boolean isDamaged() {
            return size - validEnd > FRAME_LENGTH;
        }
    }

    private final FileChannel channel;
    private final Forcer forcer;
    private final Map<BlockId, GcStamp> replayed;
    private long end;

    private StampJournal(FileChannel channel, Forcer forcer, Map<BlockId, GcStamp> replayed, long end) {
        this.channel = channel;
        this.forcer = forcer;
        this.replayed = replayed;
        this.end = end;
    }

    /// The production forcer: the file's bytes and metadata to the device.
    static Forcer forcing() {
        return channel -> Result.lift(Causes::fromThrowable, () -> channel.force(true));
    }

    /// The journal at `file`: created durably when missing, replayed otherwise, a torn tail cut off, damage refused.
    static Result<StampJournal> open(Path file, Forcer forcer) {
        return FileOps.createDirectoriesDurable(file.toAbsolutePath().getParent())
                      .flatMap(_ -> openChannel(file))
                      .flatMap(channel -> replayed(file, channel, forcer))
                      .flatMap(journal -> FileOps.forceDirectory(file.toAbsolutePath().getParent()).map(_ -> journal));
    }

    private static Result<FileChannel> openChannel(Path file) {
        return Result.lift(Causes::fromThrowable,
                           () -> FileChannel.open(file,
                                                  StandardOpenOption.CREATE,
                                                  StandardOpenOption.READ,
                                                  StandardOpenOption.WRITE));
    }

    private static Result<StampJournal> replayed(Path file, FileChannel channel, Forcer forcer) {
        return Result.lift(Causes::fromThrowable,
                           () -> Channels.newInputStream(channel).readAllBytes())
                     .map(content -> replayFrames(content, content.length))
                     .flatMap(replay -> intact(file, channel, replay))
                     .flatMap(replay -> cutTail(channel, forcer, replay).map(_ -> replay))
                     .map(replay -> new StampJournal(channel,
                                                     forcer,
                                                     replay.stamps(),
                                                     replay.validEnd()));
    }

    /// Damage is refused before anything is written. The channel is then abandoned; a failed close is absorbed (design-out:
    /// nothing reads the channel again, and the refusal is the outcome whatever the close does).
    private static Result<Replay> intact(Path file, FileChannel channel, Replay replay) {
        return replay.isDamaged()
               ? journalDamaged(file.toString(),
                                replay.validEnd(),
                                replay.size()).<Replay> result()
                               .onFailure(_ -> abandoned(channel))
               : Result.success(replay);
    }

    private static Unit abandoned(FileChannel channel) {
        return Result.lift(Causes::fromThrowable, channel::close).fold(_ -> unit(), _ -> unit());
    }

    /// Only a journal with a torn tail is written at open: a clean one is left byte-identical.
    private static Result<Unit> cutTail(FileChannel channel, Forcer forcer, Replay replay) {
        return replay.hasTornTail()
               ? Result.lift(Causes::fromThrowable,
                             () -> channel.truncate(replay.validEnd()))
                       .flatMap(_ -> forcer.apply(channel))
               : Result.unitResult();
    }

    private static Replay replayFrames(byte[] content, int length) {
        var stamps = new HashMap<BlockId, GcStamp>();
        var offset = 0;

        while (offset + FRAME_LENGTH <= length) {
            var decoded = decode(content, offset);

            if (!decoded.isPresent()) {
                break;
            }

            decoded.onPresent(entry -> applied(stamps, entry));
            offset += FRAME_LENGTH;
        }

        return Replay.replay(stamps, offset, length);
    }

    private static Unit applied(Map<BlockId, GcStamp> stamps, Entry entry) {
        switch (entry.kind()) {
            case PUT, BUMP -> stamps.put(entry.blockId(), entry.stamp());
            case DROP -> stamps.remove(entry.blockId());
        }

        return unit();
    }

    private static Option<Entry> decode(byte[] content, int offset) {
        var frame = ByteBuffer.wrap(content, offset, FRAME_LENGTH);
        var crc = new CRC32();

        crc.update(content, offset, BODY_LENGTH);

        return crc.getValue() == Integer.toUnsignedLong(frame.getInt(offset + BODY_LENGTH))
               ? decodeBody(frame, offset)
               : none();
    }

    private static Option<Entry> decodeBody(ByteBuffer frame, int offset) {
        return Kind.ofCode(frame.get(offset)).flatMap(kind -> blockIdAt(frame, offset).map(id -> Entry.entry(kind,
                                                                                                             id,
                                                                                                             stampAt(frame,
                                                                                                                     offset))));
    }

    private static Option<BlockId> blockIdAt(ByteBuffer frame, int offset) {
        var hash = new byte[HASH_LENGTH];

        frame.get(offset + 1, hash);

        return BlockId.fromHex(HEX.formatHex(hash)).option();
    }

    private static GcStamp stampAt(ByteBuffer frame, int offset) {
        return GcStamp.gcStamp(frame.getLong(offset + 1 + HASH_LENGTH), frame.getLong(offset + 9 + HASH_LENGTH));
    }

    /// The stamps the journal held when it was opened: its records folded in order.
    Map<BlockId, GcStamp> replayed() {
        return Map.copyOf(replayed);
    }

    /// Append the record and force it. The record's position advances only when both succeeded, so a failed append is
    /// overwritten by the next one; a failed force may still have left the record on the disk.
    synchronized Result<Unit> append(Entry entry) {
        return encode(entry).flatMap(frame -> written(frame).flatMap(_ -> forcer.apply(channel))
                                                     .onSuccess(_ -> advanced(frame.length)));
    }

    private Result<Unit> written(byte[] frame) {
        var position = end;

        return Result.lift(Causes::fromThrowable,
                           () -> channel.position(position))
                     .flatMap(_ -> Result.lift(Causes::fromThrowable,
                                               () -> Channels.newOutputStream(channel).write(frame)));
    }

    private Unit advanced(int length) {
        end += length;

        return unit();
    }

    private static Result<byte[]> encode(Entry entry) {
        var hash = entry.blockId().hash();

        return hash.length == HASH_LENGTH
               ? Result.success(frameOf(entry, hash))
               : notSha256(hash.length).result();
    }

    private static byte[] frameOf(Entry entry, byte[] hash) {
        var frame = ByteBuffer.allocate(FRAME_LENGTH);

        frame.put(entry.kind().code).put(hash).putLong(entry.stamp().authInc()).putLong(entry.stamp().gcEpoch());
        var crc = new CRC32();

        crc.update(frame.array(), 0, BODY_LENGTH);
        frame.putInt((int) crc.getValue());

        return frame.array();
    }

    private static Cause notSha256(int length) {
        return Causes.cause("Block hash is " + length + " bytes, not " + HASH_LENGTH);
    }
}
