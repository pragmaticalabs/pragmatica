// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.dht.holder;

import java.nio.channels.Channels;
import java.nio.channels.FileChannel;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;

import org.pragmatica.dht.holder.JournalCodec.Ending;
import org.pragmatica.dht.holder.JournalCodec.Scan;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Functions.Fn1;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.io.FileOps;
import org.pragmatica.lang.utils.Causes;

import static org.pragmatica.dht.holder.HolderError.CheckpointDamaged.checkpointDamaged;
import static org.pragmatica.dht.holder.HolderError.JournalDamaged.journalDamaged;
import static org.pragmatica.dht.holder.HolderError.JournalOlderFormat.journalOlderFormat;
import static org.pragmatica.lang.Unit.unit;


/// The durable journal of one partition's holder (dht.md section 5; D9b-1, ruling G1): one append-only file of
/// [StateRecord] frames ([JournalCodec]), the one total order of every change to the partition's holder state. [#append]
/// of a forced record returns only after the frame was written and forced, so an acknowledged change survives a crash;
/// an unforced record (PEER, G4 (b)) becomes durable with the next forced one. A record whose force failed may still be
/// on the disk: the caller treats such an append as of unknown outcome.
///
/// A failed append ends this journal: every later append is refused, and the position it would have written at is never
/// reused. The holder goes down on that outcome, and only a replay over a newly opened journal ([#reopened]) writes
/// again, after the frame that may have landed (G11; map section 2 step 6).
///
/// Opening cuts a torn tail and refuses damage ([HolderError.JournalDamaged]), leaving a damaged file as it is, so no
/// later acknowledged record is cut. A file in the layout without header checksums is refused by name
/// ([HolderError.JournalOlderFormat]) and left as it is. The file name carries the partition and the generation (C-D9-LAYOUT-1, C-D9B-2 G2).
///
/// Opening makes what it replays durable. A record can be whole in the file and yet not on the device: the process died
/// before the force, or the force failed. The holder may answer from the replayed state without appending anything, so the
/// records after the snapshot are written again in place, the same bytes at the same offsets, and forced before the journal
/// is returned; if either step fails, the open fails. A force alone is not enough: after a failed force the kernel may hold
/// the page as clean, and then no later force writes it. The snapshot needs none of this, because its anchor was written
/// only after the snapshot was forced.
///
/// **Snapshot bound (G2).** A generation after the first starts with a snapshot whose extent its anchor names
/// ([SnapshotBound]). Opening checks the bound BEFORE the torn-tail rule: a file holding fewer whole records than the
/// snapshot, or whose snapshot does not end where the anchor says, is [HolderError.CheckpointDamaged] and is left as it
/// is, never cut as a tear, because the snapshot was forced before its anchor was written. The torn-tail rule applies only
/// after the snapshot.
final class StampJournal {
    /// Makes what was written to the journal file durable: `FileChannel.force(true)` in production, a test seam otherwise.
    interface Forcer extends Fn1<Result<Unit>, FileChannel> {}

    /// The extent of a generation's snapshot at the head of its file, as its anchor names it.
    record SnapshotBound(long records, long end) {
        static SnapshotBound snapshotBound(long records, long end) {
            return new SnapshotBound(records, end);
        }

        /// The scan holds at least `records` whole records, the last of them ending at `end`.
        boolean coveredBy(Scan scan) {
            return records == 0
                   ? end == 0
                   : scan.ends()
                         .size() >= records && scan.ends()
                                                   .get((int)(records - 1)) == end;
        }
    }

    /// A file with no snapshot: the first generation, or one being written.
    static final SnapshotBound NO_SNAPSHOT = SnapshotBound.snapshotBound(0, 0);

    private static final Cause JOURNAL_ENDED = Causes.cause("Journal refuses appends after a failed append; replay reopens it");

    private final Path file;
    private final FileChannel channel;
    private final Forcer forcer;
    private final SnapshotBound bound;
    private final List<StateRecord> replayed;
    private long end;
    private boolean ended;

    private StampJournal(Path file,
                         FileChannel channel,
                         Forcer forcer,
                         SnapshotBound bound,
                         List<StateRecord> replayed,
                         long end) {
        this.file = file;
        this.channel = channel;
        this.forcer = forcer;
        this.bound = bound;
        this.replayed = replayed;
        this.end = end;
    }

    /// The production forcer: the file's bytes and metadata to the device.
    static Forcer forcing() {
        return channel -> Result.lift(Causes::fromThrowable, () -> channel.force(true));
    }

    /// The journal at `file`: created durably when missing, replayed otherwise, a torn tail cut off, damage refused.
    static Result<StampJournal> open(Path file, Forcer forcer) {
        return open(file, forcer, NO_SNAPSHOT);
    }

    /// The same for a file that starts with a snapshot of extent `bound`; a shorter snapshot is refused, never cut.
    static Result<StampJournal> open(Path file, Forcer forcer, SnapshotBound bound) {
        return FileOps.createDirectoriesDurable(file.toAbsolutePath().getParent())
                      .flatMap(_ -> openChannel(file))
                      .flatMap(channel -> replayed(file, channel, forcer, bound))
                      .flatMap(journal -> withDirectoryForced(file, journal));
    }

    private static Result<StampJournal> withDirectoryForced(Path file, StampJournal journal) {
        return FileOps.forceDirectory(file.toAbsolutePath().getParent()).map(_ -> journal);
    }

    private static Result<FileChannel> openChannel(Path file) {
        return Result.lift(Causes::fromThrowable,
                           () -> FileChannel.open(file,
                                                  StandardOpenOption.CREATE,
                                                  StandardOpenOption.READ,
                                                  StandardOpenOption.WRITE));
    }

    private static Result<StampJournal> replayed(Path file, FileChannel channel, Forcer forcer, SnapshotBound bound) {
        return Result.lift(Causes::fromThrowable,
                           () -> Channels.newInputStream(channel).readAllBytes())
                     .flatMap(content -> scanned(file, channel, forcer, bound, content))
                     .map(scan -> new StampJournal(file,
                                                   channel,
                                                   forcer,
                                                   bound,
                                                   scan.records(),
                                                   scan.validEnd()));
    }

    /// Both refusals come first, so a refused file is never written.
    private static Result<Scan> scanned(Path file,
                                        FileChannel channel,
                                        Forcer forcer,
                                        SnapshotBound bound,
                                        byte[] content) {
        return intact(file,
                      channel,
                      JournalCodec.scan(content)).flatMap(scan -> snapshotWhole(file, channel, scan, bound))
                     .flatMap(scan -> cutTail(channel, forcer, scan))
                     .flatMap(scan -> tailDurable(channel, forcer, bound, scan, content));
    }

    /// Damage is refused before anything is written. The channel is then abandoned; a failed close is absorbed (design-out:
    /// nothing reads the channel again, and the refusal is the outcome whatever the close does).
    private static Result<Scan> intact(Path file, FileChannel channel, Scan scan) {
        return switch (scan.ending()) {
            case DAMAGED -> refused(channel,
                                    journalDamaged(file.toString(), scan.validEnd(), scan.size()));
            case OLDER_FORMAT -> refused(channel, journalOlderFormat(file.toString()));
            case CLEAN, TORN_TAIL -> Result.success(scan);
        };
    }

    private static Result<Scan> refused(FileChannel channel, Cause cause) {
        return cause.<Scan> result()
                    .onFailure(_ -> abandoned(channel));
    }

    /// The snapshot check precedes [#cutTail]: a snapshot cut short reads like a torn tail, but it was forced before its
    /// anchor, so it is damage (G2). The channel is abandoned as in [#intact].
    private static Result<Scan> snapshotWhole(Path file, FileChannel channel, Scan scan, SnapshotBound bound) {
        return bound.coveredBy(scan)
               ? Result.success(scan)
               : checkpointDamaged(file.toString(),
                                   String.format(Locale.ROOT,
                                                 "its anchor names %d snapshot records ending at byte %d, the file holds %d whole records ending at byte %d",
                                                 bound.records(),
                                                 bound.end(),
                                                 scan.records().size(),
                                                 scan.validEnd())).<Scan> result()
                                  .onFailure(_ -> abandoned(channel));
    }

    private static Unit abandoned(FileChannel channel) {
        return Result.lift(Causes::fromThrowable, channel::close).fold(_ -> unit(), _ -> unit());
    }

    /// Only a torn tail is cut; [#tailDurable] then writes the whole records again, which leaves their bytes identical.
    private static Result<Scan> cutTail(FileChannel channel, Forcer forcer, Scan scan) {
        return scan.ending() == Ending.TORN_TAIL
               ? truncated(channel, forcer, scan.validEnd()).map(_ -> scan)
               : Result.success(scan);
    }

    private static Result<Unit> truncated(FileChannel channel, Forcer forcer, long validEnd) {
        return Result.lift(Causes::fromThrowable,
                           () -> channel.truncate(validEnd))
                     .flatMap(_ -> forcer.apply(channel));
    }

    /// The records after the snapshot written again and forced. The bytes are the scanned ones, not read a second time: a
    /// page the kernel dropped after a failed force would read back without the record. With no record after the snapshot
    /// there is nothing to write. On a failure the channel is abandoned as in [#intact].
    private static Result<Scan> tailDurable(FileChannel channel,
                                            Forcer forcer,
                                            SnapshotBound bound,
                                            Scan scan,
                                            byte[] content) {
        return scan.validEnd() == bound.end()
               ? Result.success(scan)
               : writtenAt(channel,
                           bound.end(),
                           Arrays.copyOfRange(content,
                                              (int) bound.end(),
                                              (int) scan.validEnd())).flatMap(_ -> forcer.apply(channel))
                          .onFailure(_ -> abandoned(channel))
                          .map(_ -> scan);
    }

    /// The records the journal held when it was opened, in order.
    List<StateRecord> replayed() {
        return replayed;
    }

    /// The byte position the next record is written at.
    synchronized long end() {
        return end;
    }

    /// What was appended so far forced to the device. A failure ends the journal, as a failed append does.
    synchronized Result<Unit> forced() {
        return ended
               ? JOURNAL_ENDED.result()
               : forcer.apply(channel)
                       .onFailure(_ -> endJournal());
    }

    /// This journal ended and its channel closed. A failed close is absorbed (design-out: the journal is ended first, so
    /// nothing writes the channel again, and nothing reads it).
    synchronized Unit closed() {
        endJournal();

        return abandoned(channel);
    }

    /// Append the record, forced when `forced`. The position advances only when every step succeeded; any failure ends
    /// the journal ([#JOURNAL_ENDED] for every later append), because a frame whose force failed may be on the disk.
    synchronized Result<Unit> append(StateRecord record, boolean forced) {
        return ended
               ? JOURNAL_ENDED.result()
               : JournalCodec.frame(record)
                             .flatMap(frame -> appended(frame, forced))
                             .onFailure(_ -> endJournal());
    }

    private Result<Unit> appended(byte[] frame, boolean forced) {
        return writtenAt(channel, end, frame).flatMap(_ -> forcedWhen(forced))
                        .map(_ -> advanced(frame.length));
    }

    private Result<Unit> forcedWhen(boolean forced) {
        return forced
               ? forcer.apply(channel)
               : Result.unitResult();
    }

    private static Result<Unit> writtenAt(FileChannel channel, long position, byte[] bytes) {
        return Result.lift(Causes::fromThrowable,
                           () -> channel.position(position))
                     .flatMap(_ -> Result.lift(Causes::fromThrowable,
                                               () -> Channels.newOutputStream(channel).write(bytes)));
    }

    private Unit advanced(int length) {
        end += length;

        return unit();
    }

    private Unit endJournal() {
        ended = true;

        return unit();
    }

    /// This journal closed and the same file opened again, under the same snapshot bound: a new journal at the end of what
    /// the file holds, never at this one's position. A failed close is absorbed (design-out: this journal is ended first, so nothing writes the old
    /// channel again, and the new channel is what every later append uses).
    synchronized Result<StampJournal> reopened() {
        endJournal();
        abandoned(channel);

        return open(file, forcer, bound);
    }
}
