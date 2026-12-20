// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.dht.holder;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import org.pragmatica.dht.Partition;
import org.pragmatica.dht.api.GcStamp;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Functions.Fn0;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.io.FileError;
import org.pragmatica.lang.io.FileOps;
import org.pragmatica.lang.io.TimeSpan;
import org.pragmatica.lang.utils.Causes;
import org.pragmatica.storage.Anchor;
import org.pragmatica.storage.AnchorError;
import org.pragmatica.storage.AnchorName;
import org.pragmatica.storage.BlockId;
import org.pragmatica.storage.LocalDiskTier;
import org.pragmatica.storage.MemoryTier;
import org.pragmatica.storage.RemoteTier;
import org.pragmatica.storage.StorageError;
import org.pragmatica.storage.StorageTier;

import static org.pragmatica.dht.holder.HolderError.BlockMissing.blockMissing;
import static org.pragmatica.dht.holder.HolderError.CheckpointDamaged.checkpointDamaged;
import static org.pragmatica.dht.holder.HolderError.OutcomeUnknown.outcomeUnknown;
import static org.pragmatica.dht.holder.HolderError.StoreCalledOnTierExecutor.storeCalledOnTierExecutor;
import static org.pragmatica.dht.holder.HolderError.StoreFailed.storeFailed;
import static org.pragmatica.dht.holder.HolderError.StoreNotQuiesced.storeNotQuiesced;
import static org.pragmatica.dht.holder.HolderError.TierListRefused.tierListRefused;
import static org.pragmatica.lang.Option.option;
import static org.pragmatica.lang.Result.success;
import static org.pragmatica.lang.Result.unitResult;
import static org.pragmatica.lang.Unit.unit;


/// The `dht-global` [BlockStore]: a partition's block payloads on a disk tier, and every change to the partition's holder
/// state in one forced [StampJournal] (dht.md section 5; D9b-1, ruling G1). The payload is the tier's block; the stamp,
/// and whether the partition lists the block at all, are the journal's. The journal is the authority on which blocks are
/// live: a tier file the journal does not list is an orphan a failed call left behind, and nothing reads it (C-D9-LAYOUT-1;
/// G12 accepts the leak).
///
/// **Per-call atomicity (C-D9-PORT-1, NIT-2 of v4165b; C-D9B-UNLINK.am2), the assumption [GlobalHolder] relies on.**
/// Every call settles at one await point, [#awaited], bounded by the timeout the store was built with, and ends in
/// exactly one of: success; [HolderError.StoreFailed], only when the failure is on the tier contract's list
/// ([#KNOWN_FAILURES]), so the call changed nothing; [HolderError.OutcomeUnknown], every other failure: interrupt,
/// cancellation, timeout, executor rejection and any unlisted exception, because the tier may still apply the call later.
/// One classifier ([#classified]) judges every tier call and every journal append; a journal append has no entry on the
/// list (a record whose force failed may still be on the disk), so its every failure is unknown.
///
/// So `put` (tier write, then journal PUT record) ends unknown when the second step fails, every journal-only call
/// (`bump`, `drop`, [#journal]) ends unknown on any failure, and `drop` or a covering DELETE ends unknown when its unlink
/// fails outside the list.
///
/// **Journal-first drop (C-D9B-G3, #4188; C-D9B-UNLINK).** A DROP or DELETE record is appended and forced BEFORE the
/// block file is unlinked. An unlink failure on the list leaves an orphan file with no entry, never a failed call. Every
/// other unlink failure is [HolderError.OutcomeUnknown]: the tier may still unlink later, after a re-put of the same
/// block, so the holder must await replay before it accepts one (C-D9B-UNLINK.am2). The reverse order would leave, after a crash between the two steps, an
/// entry whose file is gone, which boot replay must report as damage ([HolderError.BlockFileMissing]).
///
/// **Deadlock guard (C-D9-PORT-1 am.1).** The await blocks the calling thread, so it must not run on a thread whose
/// blocking stops the awaited result or its timeout from completing: the promise timeout scheduler's threads, which fire
/// every timeout inline. A call from one is refused with [HolderError.StoreCalledOnTierExecutor] before the tier is touched.
/// The scheduler's threads are identified by the marker its own thread factory sets ([Promise#onTimeoutScheduler()]), never
/// by a thread name. Virtual threads are not refused: tier work runs on a virtual-thread-per-task executor and cannot
/// starve, so an await from one completes, and its timeout still fires as [HolderError.OutcomeUnknown].
///
/// **Block file layout (C-D9-LAYOUT-1; supersedes dht.md:196's `p<NNN>/<blockId>` directories).** A block file lives where
/// `LocalDiskTier.blockPath` puts it, hex-sharded from the block id alone (`hex[0:2]/hex[2:4]/hex`; Q5-frozen). The
/// partition appears only in the journal file names (`p<NNN>.<g>.stamps`), so the journal is the one partition authority:
/// no code derives a partition from a block path, and replay reaches blocks only through journal entries, never
/// directories.
///
/// **Checkpoint and generations (dht.md section 5; C-D9B-2 G2, G6, G9; map section 3).** The journal is a sequence of
/// generation files `p<NNN>.<g>.stamps`; the anchor `dht/global/p<NNN>.ckpt` at version g ([PartitionCheckpointAnchor])
/// names generation g and the extent of the snapshot generation g starts with. Opening reads the NEWEST anchor only (an
/// undecodable one is damage, never a fallback to an older version), re-puts it (C-D9B-2.F2, [#rePut]: before its
/// generation is adopted or appended to, so a rename whose directory force failed is made durable or the open fails),
/// opens its generation under the snapshot bound
/// ([StampJournal.SnapshotBound]), and deletes every generation above it, which no committed anchor names. No anchor
/// stands for generation 0 with an empty snapshot; no anchor with only later generations, or an anchor without its
/// generation file, is [HolderError.CheckpointDamaged]. The D9b-1 file name `p<NNN>.stamps` is not read (no compatibility
/// is owed before GA).
///
/// A compaction ([#compacted]) is one region under the holder's monitor: (1) generation g forced; (2) generation g+1
/// written with the snapshot, forced, the directory forced; (3) the anchor at version g+1 written, the commit point;
/// (4) appends switched to g+1; (5) anchors and generations below g+1-7 removed, so 8 of each are retained. A crash before
/// (3) leaves g+1 above the newest anchor, deleted at the next open; a crash after it opens g+1. Steps (1) to (3) settle
/// at [#awaited] as an operation with no entry on [#KNOWN_FAILURES], so each of their failures is
/// [HolderError.OutcomeUnknown] (an anchor whose directory force failed after the rename may be the newest one) and the
/// holder awaits replay, which resolves the generation from the newest anchor. The trigger is [#compactionDue]
/// (C-D9B-MECH G10).
///
/// **Tier list.** Only [MemoryTier], [LocalDiskTier] and [RemoteTier] are accepted, with exactly one [LocalDiskTier]; a
/// `DhtStorageTier` is never underneath a DHT holder (dht.md:195). This store reads and writes the [LocalDiskTier] only.
public final class GlobalBlockStore implements BlockStore {
    private static final String PUT = "put";
    private static final String READ = "read";
    private static final String EXISTS = "exists";
    private static final String UNLINK = "unlink";
    private static final String QUIESCE = "quiesce";
    private static final String JOURNAL = "journal ";
    /// The tail floor of the compaction trigger (C-D9B-MECH G10). A marked guess: 4096 records of at most ~60 B each keep
    /// a tail replay well under a second while compacting a small partition rarely; no measurement chose it.
    static final long COMPACTION_TAIL_FLOOR = 4096;
    /// Anchor versions and generation files kept: the newest and 7 forensic copies (dht.md section 5, G9).
    static final long RETAINED_VERSIONS = 8;
    /// Anchor versions a prune examines from the newest end. A marked guess: a prune runs after every compaction, so one
    /// version is normally below the bound; 64 also covers a run of failed prunes.
    private static final int PRUNE_SCAN_LIMIT = 64;
    private static final String OPEN = "open";
    private static final String COMPACT_FORCE = "compact force";
    private static final String COMPACT_SNAPSHOT = "compact snapshot";
    private static final String COMPACT_ANCHOR = "compact anchor";
    private static final String COMPACT_PRUNE = "compact prune";

    /// THE tier contract's list (C-D9B-UNLINK.am2): per tier operation, the failures after which the tier provably changed
    /// nothing on the disk. It is the classifier's only known branch; every failure not on it is unknown. The classes are the
    /// ones `LocalDiskTier` really returns (v4193d F1): its lifts map only a THROWN exception (to `StorageError.WriteError` or
    /// `ReadError`, which no path of it throws), while a `Result` failure passes through `Promise::resolved` unmapped, as the
    /// `FileOps` type. Evidence (read-only, Q5):
    ///
    /// - `put`: every other put failure may follow the rename that published the block; only these two refusals precede it:
    ///   - [StorageError.TierFull], refused by the capacity reservation before any byte is written (LocalDiskTier
    ///     `put` :227-230, `refuseFull` :252-264).
    ///   - [StorageError.StorageFull], refused by the disk guard's `admit` (LocalDiskTier `put` :262-270, #4211) before the
    ///     cap reservation and before any directory, partial or block file exists; it passes through `flatMap` unmapped.
    /// - `unlink` (`delete` :292-295 runs `deleteBlock` :658-666, `FileOps.size(path).flatMap(_ -> FileOps.delete(path))`):
    ///   - [FileError.SizeFailed] (FileOps :350-353, `Files.size`, a stat): the size read fails first, so `FileOps.delete`
    ///     never runs; the call removed nothing.
    ///   - [FileError.DeleteFailed] (FileOps :339-346, `Files.delete`): the one disk effect of the call is that delete's
    ///     final unlink (or rmdir) system call, which either removes the entry or fails and throws, so a throw means the call
    ///     removed nothing. Nothing runs after it but the in-memory used-bytes count (:665, on success only).
    ///
    ///   Either may come back for a file that is already gone (`NoSuchFileException`, another remover first), but this call
    ///   did not remove it and, settled, removes nothing later; the record already says the block is gone.
    /// - `read`: [FileError.ReadFailed] (`get` :216-224, `readFailure` :594-598); a read has no effect.
    /// - `exists`: nothing; it never fails (`exists` :297-300).
    private static final Map<String, Set<Class<? extends Cause>>> KNOWN_FAILURES = Map.of(PUT,
                                                                                          Set.of(StorageError.TierFull.class,
                                                                                                 StorageError.StorageFull.class),
                                                                                          UNLINK,
                                                                                          Set.of(FileError.SizeFailed.class,
                                                                                                 FileError.DeleteFailed.class),
                                                                                          READ,
                                                                                          Set.of(FileError.ReadFailed.class));

    /// Where a partition's store lives and how it is reached: fixed for the life of the files, so a reopened store has the
    /// same.
    private record Site(Partition partition,
                        AnchorName anchor,
                        Path journalDirectory,
                        StorageTier disk,
                        TimeSpan callTimeout,
                        StampJournal.Forcer forcer,
                        long tailFloor) {
        static Site site(Partition partition,
                         AnchorName anchor,
                         Path journalDirectory,
                         StorageTier disk,
                         TimeSpan callTimeout,
                         StampJournal.Forcer forcer,
                         long tailFloor) {
            return new Site(partition, anchor, journalDirectory, disk, callTimeout, forcer, tailFloor);
        }

        Path generationFile(long generation) {
            return journalDirectory.resolve(generationName(partition, generation));
        }
    }

    /// The generation appends go to: its journal, its number, and how many records its snapshot holds.
    private record Generation(StampJournal journal, long number, long snapshotRecords) {
        static Generation generation(StampJournal journal, long number, long snapshotRecords) {
            return new Generation(journal, number, snapshotRecords);
        }
    }

    private final Site site;
    private final StorageTier disk;
    private final ConcurrentMap<BlockId, GcStamp> stamps;
    private final TimeSpan callTimeout;
    private final Option<Checkpoint> checkpoint;
    private final List<StateRecord> replayed;
    private volatile Generation current;
    /// Records appended after the current generation's snapshot: the tail of the compaction trigger.
    private final AtomicLong tailRecords;
    /// Every tier call this store issued that has not settled, a timed-out one included (C-D9B-UNLINK.am1).
    private final Set<Promise<Unit>> inFlight = ConcurrentHashMap.newKeySet();

    private GlobalBlockStore(Site site,
                             Generation current,
                             Option<Checkpoint> checkpoint,
                             List<StateRecord> replayed,
                             ConcurrentMap<BlockId, GcStamp> stamps) {
        this.site = site;
        this.disk = site.disk();
        this.callTimeout = site.callTimeout();
        this.current = current;
        this.checkpoint = checkpoint;
        this.replayed = replayed;
        this.stamps = stamps;
        this.tailRecords = new AtomicLong(replayed.size());
    }

    /// The store of `partition` over `tiers`, its stamp journal under `journalDirectory`, each tier call awaited at most
    /// `callTimeout`. Refused with [HolderError.TierListRefused] for a tier list that is not the allowed one.
    public static Result<GlobalBlockStore> globalBlockStore(Partition partition,
                                                            Path journalDirectory,
                                                            List<StorageTier> tiers,
                                                            TimeSpan callTimeout) {
        return allowedTiers(tiers).flatMap(GlobalBlockStore::theDiskTier)
                           .flatMap(disk -> globalBlockStore(partition,
                                                             journalDirectory,
                                                             disk,
                                                             callTimeout,
                                                             StampJournal.forcing()));
    }

    /// The same over one tier of any type with the journal's forcer injectable: the seam of tests, which stand a fake tier
    /// in where the public factory refuses it.
    static Result<GlobalBlockStore> globalBlockStore(Partition partition,
                                                     Path journalDirectory,
                                                     StorageTier disk,
                                                     TimeSpan callTimeout,
                                                     StampJournal.Forcer forcer) {
        return globalBlockStore(partition, journalDirectory, disk, callTimeout, forcer, COMPACTION_TAIL_FLOOR);
    }

    /// The same with the compaction trigger's tail floor injectable ([#compactionDue]).
    static Result<GlobalBlockStore> globalBlockStore(Partition partition,
                                                     Path journalDirectory,
                                                     StorageTier disk,
                                                     TimeSpan callTimeout,
                                                     StampJournal.Forcer forcer,
                                                     long tailFloor) {
        return anchorName(partition).map(anchor -> Site.site(partition,
                                                             anchor,
                                                             journalDirectory,
                                                             disk,
                                                             callTimeout,
                                                             forcer,
                                                             tailFloor))
                         .flatMap(GlobalBlockStore::opened);
    }

    /// The newest anchor and the generation files decide what is opened (the replay decision table, map section 3). In
    /// sequence, so a refusal reaches the caller as its own cause, never folded into a composite.
    private static Result<GlobalBlockStore> opened(Site site) {
        return newestAnchor(site).flatMap(anchor -> openedWith(site, anchor));
    }

    private static Result<GlobalBlockStore> openedWith(Site site, Option<PartitionCheckpointAnchor> anchor) {
        return generationsOf(site).flatMap(generations -> openedAt(site, anchor, generations));
    }

    /// G9: only the newest version is read. One the tier cannot read back, or that does not decode, is damage; an older
    /// version is never read in its place. A decoded one is re-put before it is returned ([#rePut]).
    private static Result<Option<PartitionCheckpointAnchor>> newestAnchor(Site site) {
        return refuseOnTierExecutor(OPEN).flatMap(_ -> site.disk()
                                                           .latestAnchor(site.anchor())
                                                           .await(site.callTimeout()))
                                   .mapError(GlobalBlockStore::damagedWhenCorrupt)
                                   .flatMap(anchor -> durableAnchor(site, anchor));
    }

    /// The held cause's client text, never its message (#2108): the damage stays legible without handing on what it hides.
    private static Cause damagedWhenCorrupt(Cause cause) {
        return cause instanceof AnchorError.AnchorCorrupt
               ? checkpointDamaged("the newest anchor", cause.clientMessage())
               : cause;
    }

    private static Result<Option<PartitionCheckpointAnchor>> durableAnchor(Site site, Option<Anchor> anchor) {
        return anchor.fold(() -> success(Option.none()),
                           found -> PartitionCheckpointAnchor.decoded(found.version(),
                                                                      found.value())
                                                             .flatMap(decoded -> rePut(site, found, decoded))
                                                             .map(Option::some));
    }

    /// C-D9B-2.F2: the newest anchor written again, the same version and bytes, through the tier's [StorageTier#putAnchor]
    /// (a fresh partial forced, one rename, the directory forced) BEFORE its generation is opened, so no append reaches
    /// that generation until the re-put returned success. An anchor renamed before a directory force that failed is
    /// visible but may not survive power loss, and a retried directory force can report success for a lost entry; the
    /// re-put makes the entry durable or fails the open. A failed re-put fails the open: a cold boot is refused and a
    /// reopen leaves the holder AWAITING_REPLAY. It runs on EVERY open that finds an anchor, unconditionally (C-D9B-2.F2,
    /// no switch): the process that saw the failed force may be gone, so no open can know it is not needed. A re-put that
    /// times out and lands late writes the same bytes at the same version, so it changes nothing an open reads.
    private static Result<PartitionCheckpointAnchor> rePut(Site site, Anchor found, PartitionCheckpointAnchor decoded) {
        return site.disk()
                   .putAnchor(site.anchor(),
                              found.version(),
                              found.value())
                   .await(site.callTimeout())
                   .map(_ -> decoded);
    }

    /// The generations of the site's partition in its journal directory, ascending; none when the directory is missing.
    /// `File.list` answers null only on an I/O error here, the directory being checked first.
    private static Result<List<Long>> generationsOf(Site site) {
        var directory = site.journalDirectory();

        return Files.isDirectory(directory)
               ? Option.option(directory.toFile().list())
                       .toResult(Causes.cause("Journal directory " + directory + " could not be listed"))
                       .map(names -> generationsIn(names,
                                                   generationPattern(site.partition())))
               : success(List.of());
    }

    private static List<Long> generationsIn(String[] names, Pattern pattern) {
        return Stream.of(names)
                     .map(name -> generationOf(pattern, name))
                     .flatMap(Option::stream)
                     .sorted()
                     .toList();
    }

    private static Option<Long> generationOf(Pattern pattern, String name) {
        var matcher = pattern.matcher(name);

        return matcher.matches()
               ? Option.some(Long.parseLong(matcher.group(1)))
               : Option.none();
    }

    /// The partition's own spelling ([#partitionSegment]) and canonical generation numbers only (no leading zero, at most
    /// 18 digits, so the parse never overflows): a file named otherwise (`p0007.0.stamps` or `p7.0.stamps` for partition 7)
    /// is no generation of this partition and is never read or deleted.
    private static Pattern generationPattern(Partition partition) {
        return Pattern.compile(Pattern.quote(partitionSegment(partition)) + "\\.(0|[1-9][0-9]{0,17})\\.stamps");
    }

    private static Result<GlobalBlockStore> openedAt(Site site,
                                                     Option<PartitionCheckpointAnchor> anchor,
                                                     List<Long> generations) {
        return anchor.fold(() -> unanchored(site, generations), found -> anchored(site, found, generations));
    }

    /// No anchor stands for generation 0 with an empty snapshot: generation 0 (or none yet) is opened. Only later
    /// generations without an anchor is damage: the anchor that named one of them is gone.
    private static Result<GlobalBlockStore> unanchored(Site site, List<Long> generations) {
        return generations.isEmpty() || generations.getFirst() == 0
               ? openedGeneration(site, Option.none(), generations)
               : checkpointDamaged("partition " + site.partition().value(),
                                   "no anchor names its generations " + generations).result();
    }

    private static Result<GlobalBlockStore> anchored(Site site,
                                                     PartitionCheckpointAnchor anchor,
                                                     List<Long> generations) {
        return generations.contains(anchor.generation())
               ? openedGeneration(site, Option.some(anchor), generations)
               : checkpointDamaged("anchor version " + anchor.generation(),
                                   "its generation file " + generationName(site.partition(), anchor.generation())
                                  + " is missing").result();
    }

    /// The anchored generation opened under its snapshot bound, then the generations above it deleted: only after every
    /// check passed, so a refused open deletes nothing.
    private static Result<GlobalBlockStore> openedGeneration(Site site,
                                                             Option<PartitionCheckpointAnchor> anchor,
                                                             List<Long> generations) {
        var number = anchor.map(PartitionCheckpointAnchor::generation).or(0L);

        return StampJournal.open(site.generationFile(number),
                                 site.forcer(),
                                 boundOf(anchor))
                           .flatMap(journal -> withoutLaterGenerations(site, journal, anchor, generations));
    }

    private static StampJournal.SnapshotBound boundOf(Option<PartitionCheckpointAnchor> anchor) {
        return anchor.map(found -> StampJournal.SnapshotBound.snapshotBound(found.snapshotRecords(),
                                                                            found.snapshotEnd()))
                     .or(StampJournal.NO_SNAPSHOT);
    }

    private static Result<GlobalBlockStore> withoutLaterGenerations(Site site,
                                                                    StampJournal journal,
                                                                    Option<PartitionCheckpointAnchor> anchor,
                                                                    List<Long> generations) {
        var number = anchor.map(PartitionCheckpointAnchor::generation).or(0L);

        return generationsDeleted(site,
                                  generations.stream().filter(generation -> generation > number).toList()).onFailure(_ -> journal.closed())
                                 .map(_ -> overJournal(site, journal, anchor));
    }

    /// Each generation file deleted, then the directory forced so the deletions are durable.
    private static Result<Unit> generationsDeleted(Site site, List<Long> generations) {
        return generations.isEmpty()
               ? unitResult()
               : Result.allOf(generations.stream()
                                         .map(generation -> FileOps.deleteIfExists(site.generationFile(generation)))
                                         .toList()).flatMap(_ -> FileOps.forceDirectory(site.journalDirectory()));
    }

    /// The records split at the anchor's snapshot: the checkpoint is the anchor and the first `snapshotRecords` records,
    /// the replayed tail is the rest. The listing folds both, in order.
    private static GlobalBlockStore overJournal(Site site,
                                                StampJournal journal,
                                                Option<PartitionCheckpointAnchor> anchor) {
        var records = journal.replayed();
        var snapshotRecords = anchor.map(PartitionCheckpointAnchor::snapshotRecords).or(0L).intValue();

        return new GlobalBlockStore(site,
                                    Generation.generation(journal,
                                                          anchor.map(PartitionCheckpointAnchor::generation).or(0L),
                                                          snapshotRecords),
                                    anchor.map(found -> Checkpoint.checkpoint(found, records.subList(0, snapshotRecords))),
                                    records.subList(snapshotRecords, records.size()),
                                    listed(records));
    }

    /// The listing the records leave, folded in order: the store's own view of which blocks are live, at which stamp.
    private static ConcurrentMap<BlockId, GcStamp> listed(List<StateRecord> records) {
        var stamps = new ConcurrentHashMap<BlockId, GcStamp>();

        records.forEach(record -> listedAfter(stamps, record));

        return stamps;
    }

    private static Unit listedAfter(ConcurrentMap<BlockId, GcStamp> stamps, StateRecord record) {
        switch (record) {
            case StateRecord.Put put -> stamps.put(put.blockId(), put.stamp());
            case StateRecord.Bump bump -> stamps.put(bump.blockId(), bump.stamp());
            case StateRecord.Drop drop -> stamps.remove(drop.blockId());
            case StateRecord.Delete delete -> option(stamps.get(delete.blockId())).filter(delete::covers).onPresent(_ -> stamps.remove(delete.blockId()));
            case StateRecord.IncarnationClose _, StateRecord.Collect _, StateRecord.View _, StateRecord.Peer _, StateRecord.Tomb _, StateRecord.DelStamp _ -> {}
        }

        return Unit.unit();
    }

    /// The first tier outside the allowlist refuses the whole list, as one [HolderError.TierListRefused].
    private static Result<List<StorageTier>> allowedTiers(List<StorageTier> tiers) {
        return Option.from(tiers.stream().filter(GlobalBlockStore::notAllowed).findFirst()).fold(() -> success(tiers),
                                                                                                 tier -> tierListRefused("tier " + tier.getClass()
                                                                                                                                       .getName()
                                                                                                                        + " is not a memory, local disk or remote tier").<List<StorageTier>> result());
    }

    private static boolean notAllowed(StorageTier tier) {
        return ! (tier instanceof MemoryTier || tier instanceof LocalDiskTier || tier instanceof RemoteTier);
    }

    private static Result<StorageTier> theDiskTier(List<StorageTier> tiers) {
        var disks = tiers.stream().filter(LocalDiskTier.class::isInstance).toList();

        return disks.size() == 1
               ? success(disks.getFirst())
               : tierListRefused("expected exactly one local disk tier, got " + disks.size()).result();
    }

    /// The stamp of block `blockId`, as the journal holds it.
    public Option<GcStamp> stampOf(BlockId blockId) {
        return option(stamps.get(blockId));
    }

    @Override
    public Result<Unit> put(BlockId blockId, byte[] payload, GcStamp stamp) {
        return awaited(PUT, blockId.toString(), () -> disk.put(blockId, payload)).flatMap(_ -> journaled(StateRecord.Put.put(blockId,
                                                                                                                             stamp),
                                                                                                         true));
    }

    @Override
    public Result<Unit> bump(BlockId blockId, GcStamp stamp) {
        return stampOf(blockId).fold(() -> blockMissing(blockId).<Unit> result(),
                                     _ -> journaled(StateRecord.Bump.bump(blockId, stamp), true));
    }

    /// Journal-first (#4188): a listed block's DROP is forced, then its file is unlinked ([#unlinked]). An unlisted block
    /// has no entry to drop; its file, if any, is unlinked the same way.
    @Override
    public Result<Unit> drop(BlockId blockId) {
        return stampOf(blockId).fold(() -> unitResult(),
                                     _ -> journaled(StateRecord.Drop.drop(blockId),
                                                    true))
                      .flatMap(_ -> unlinked(blockId));
    }

    /// A DELETE that covers the listed block drops it: the record is forced first, then the file is unlinked
    /// ([#unlinked], #4188). A PEER record is appended unforced (G4 (b)); every other record is forced.
    @Override
    public Result<Unit> journal(StateRecord.Direct record) {
        return switch (record) {
            case StateRecord.Delete delete -> deleted(delete);
            case StateRecord.Peer peer -> journaled(peer, false);
            case StateRecord.IncarnationClose _, StateRecord.Collect _, StateRecord.View _ -> journaled(record, true);
        };
    }

    private Result<Unit> deleted(StateRecord.Delete delete) {
        var covered = stampOf(delete.blockId()).filter(delete::covers).isPresent();

        return journaled(delete, true).flatMap(_ -> unlinkedWhen(covered, delete.blockId()));
    }

    private Result<Unit> unlinkedWhen(boolean covered, BlockId blockId) {
        return covered
               ? unlinked(blockId)
               : unitResult();
    }

    /// The unlink after a forced DROP or DELETE (C-D9B-UNLINK, am2). A failure on the list ([#KNOWN_FAILURES]) is absorbed
    /// (design-out, C-D9B-G3): the tier answered that it did not unlink, the record already says the block is gone, so the
    /// file left behind is an orphan with no entry, which no replay reads (C-D9-LAYOUT-1) and G12 accepts as a leak. Every
    /// other failure is unknown, because the tier may still unlink the file later, after a re-put of the same block: it
    /// takes the holder to replay before the region returns. Pinned by `HolderReplayTest` (MF-4) and
    /// `GlobalHolderUnknownOutcomeTest` (timeout, interrupt, cancellation, unlisted exception, and the listed control).
    private Result<Unit> unlinked(BlockId blockId) {
        return awaited(UNLINK, blockId.toString(), () -> disk.delete(blockId)).fold(GlobalBlockStore::orphanedWhenKnown,
                                                                                    Result::success);
    }

    private static Result<Unit> orphanedWhenKnown(Cause cause) {
        return cause instanceof HolderError.StoreFailed
               ? unitResult()
               : cause.result();
    }

    /// The records after the checkpoint's snapshot, or every record when there is no checkpoint.
    @Override
    public List<StateRecord> replayed() {
        return replayed;
    }

    @Override
    public Option<Checkpoint> checkpoint() {
        return checkpoint;
    }

    @Override
    public boolean compactionDue() {
        return compactionDue(tailRecords.get(), current.snapshotRecords(), site.tailFloor());
    }

    /// The compaction of the class doc, steps (1) to (5). Steps (1) to (3) settle as unknown on any failure; a new
    /// generation whose anchor was not written is closed and left above the newest anchor, which the next open deletes.
    @Override
    public Result<Unit> compacted(HolderState state) {
        var from = current;
        var next = from.number() + 1;
        var snapshot = state.snapshot();

        return awaited(COMPACT_FORCE,
                       generationName(site.partition(),
                                      from.number()),
                       () -> Promise.promise(() -> from.journal()
                                                       .forced())).flatMap(_ -> awaited(COMPACT_SNAPSHOT,
                                                                                        generationName(site.partition(),
                                                                                                       next),
                                                                                        () -> Promise.promise(() -> snapshotWritten(next,
                                                                                                                                    snapshot))))
                      .flatMap(journal -> committed(from,
                                                    Generation.generation(journal,
                                                                          next,
                                                                          snapshot.size()),
                                                    state));
    }

    /// Step (2): a leftover file of the generation (above the newest anchor, so never read) is replaced; the snapshot is
    /// appended, forced, and the directory forced, before any anchor names it.
    private Result<StampJournal> snapshotWritten(long generation, List<StateRecord> snapshot) {
        var file = site.generationFile(generation);

        return FileOps.deleteIfExists(file)
                      .flatMap(_ -> StampJournal.open(file,
                                                      site.forcer()))
                      .flatMap(journal -> snapshotForced(journal, snapshot));
    }

    private Result<StampJournal> snapshotForced(StampJournal journal, List<StateRecord> snapshot) {
        return appendedAll(journal, snapshot).flatMap(_ -> journal.forced())
                          .flatMap(_ -> FileOps.forceDirectory(site.journalDirectory()))
                          .onFailure(_ -> journal.closed())
                          .map(_ -> journal);
    }

    private static Result<Unit> appendedAll(StampJournal journal, List<StateRecord> snapshot) {
        var appended = unitResult();

        for (var record : snapshot) {
            appended = appended.flatMap(_ -> journal.append(record, false));
        }

        return appended;
    }

    /// Steps (3) to (5): the anchor commits generation `to`; only then do appends switch to it.
    private Result<Unit> committed(Generation from, Generation to, HolderState state) {
        return anchorWritten(to, state).onFailure(_ -> to.journal()
                                                         .closed())
                            .map(_ -> switched(from, to))
                            .map(_ -> pruned(to.number()));
    }

    /// Step (3), the commit point. The encoding runs inside the await, so its failure is unknown like the write's.
    private Result<Unit> anchorWritten(Generation to, HolderState state) {
        var anchor = PartitionCheckpointAnchor.partitionCheckpointAnchor(to.number(),
                                                                         to.snapshotRecords(),
                                                                         to.journal().end(),
                                                                         state);

        return awaited(COMPACT_ANCHOR,
                       site.anchor().value() + " version " + to.number(),
                       () -> anchor.encoded()
                                   .fold(Cause::<Unit> promise,
                                         value -> disk.putAnchor(site.anchor(),
                                                                 to.number(),
                                                                 value)));
    }

    /// Step (4): a reference swap, which cannot fail; the tail count restarts at 0, so the next trigger is measured from the
    /// new snapshot (F3); the old generation's journal is closed.
    private Unit switched(Generation from, Generation to) {
        current = to;
        tailRecords.set(0);

        return from.journal()
                   .closed();
    }

    /// Step (5). Design-out (map section 3): a prune or deletion removes only versions below the newest 8, none of which
    /// any open reads (G9: the newest anchor and its generation only), so a failure here leaves surplus forensic copies and
    /// loses nothing; the next compaction's prune removes them (it deletes every generation below its bound and prunes from
    /// the newest end). Both steps run (their arguments are evaluated before either result is read), so one failure does not
    /// stop the other step. Pinned by
    /// `CheckpointCompactionTest` (a failing prune keeps 9 versions, replays the state, and the next compaction prunes).
    private Unit pruned(long generation) {
        var below = generation - (RETAINED_VERSIONS - 1);

        return Result.allOf(anchorsPruned(below), generationsPruned(below)).fold(_ -> unit(), _ -> unit());
    }

    private Result<Unit> anchorsPruned(long below) {
        return awaited(COMPACT_PRUNE,
                       site.anchor().value() + " below " + below,
                       () -> disk.pruneAnchors(site.anchor(), below, PRUNE_SCAN_LIMIT));
    }

    private Result<Unit> generationsPruned(long below) {
        return generationsOf(site).flatMap(generations -> generationsDeleted(site,
                                                                             generations.stream()
                                                                                        .filter(generation -> generation < below)
                                                                                        .toList()));
    }

    /// The generation appends go to.
    long generation() {
        return current.number();
    }

    /// C-D9B-MECH G10: compact when the tail exceeds `max(tailFloor, 2 x snapshotRecords)`, so a compaction's cost is
    /// paid at most once per tail at least twice its snapshot, and a small partition compacts only past the floor.
    static boolean compactionDue(long tailRecords, long snapshotRecords, long tailFloor) {
        return tailRecords > Math.max(tailFloor, 2 * snapshotRecords);
    }

    /// THE spelling of a partition in every durable name (D9a's shipped `p%03d`): at least 3 digits, `p000` to `p999`, then
    /// `p1000` to `p1023`, so each partition has exactly one spelling. `Locale.ROOT` keeps a restart under another default
    /// locale (non-ASCII digits) on the same names. No parser exists: names are only ever formatted from a partition, and
    /// the generation listing matches this exact spelling ([#generationPattern]).
    static String partitionSegment(Partition partition) {
        return String.format(Locale.ROOT, "p%03d", partition.value());
    }

    /// The journal file of generation `generation` of `partition`.
    static String generationName(Partition partition, long generation) {
        return partitionSegment(partition) + "." + Long.toString(generation) + ".stamps";
    }

    /// The name of `partition`'s checkpoint anchor, `dht/global/p<NNN>.ckpt` (dht.md section 5, the anchor-name ruling: the
    /// frozen [AnchorName] holds at most 3 segments, so the partition joins the last one).
    static Result<AnchorName> anchorName(Partition partition) {
        return AnchorName.anchorName("dht/global/" + partitionSegment(partition) + ".ckpt");
    }

    @Override
    public Result<Boolean> exists(BlockId blockId) {
        return awaited(EXISTS, blockId.toString(), () -> disk.exists(blockId));
    }

    /// This store's journal closed and the store opened again from the newest anchor and the files; the new store's
    /// listing is folded from what the files hold, never copied from this one's (G11). The newest anchor decides the
    /// generation, re-put before it is opened ([#rePut]), so a compaction whose anchor write was of unknown outcome resolves
    /// here.
    @Override
    public Result<BlockStore> reopened() {
        current.journal().closed();

        return opened(site).map(BlockStore.class::cast);
    }

    /// C-D9B-UNLINK.am1: waits until every tier call this store issued has settled, a timed-out one included, so no late
    /// unlink of this store can land after a replay and remove a re-put's file. Settling is the only evidence: the tier's
    /// executor is not this store's to stop, so abandonment is never assumed. The bound is the store's call timeout; a call
    /// still in flight after it is the retryable [HolderError.StoreNotQuiesced]. Like [#awaited], refused on the promise
    /// timeout scheduler's threads. The guarantee is the store's own, whoever calls it: every call is registered before it
    /// is issued ([#issued], NIT-1), so a quiesce concurrent with an issuing call never reports this store quiesced while
    /// that call is pending. A second store instance over the same files is outside it: its calls are its own.
    @Override
    public Result<Unit> quiesced() {
        return refuseOnTierExecutor(QUIESCE).flatMap(_ -> settledWithin(callTimeout));
    }

    private Result<Unit> settledWithin(TimeSpan bound) {
        return Promise.allOf(List.copyOf(inFlight))
                      .await(bound)
                      .fold(_ -> storeNotQuiesced(inFlight.size()).<Unit> result(),
                            _ -> unitResult());
    }

    /// Issues `call` registered as in flight until it settles (C-D9B-UNLINK.am1). The registration precedes the issue
    /// (NIT-1): a marker joins [#inFlight] first, then the call is issued, and the call's settling resolves the marker,
    /// which leaves the set on any result.
    private <T> Promise<T> issued(Fn0<Promise<T>> call) {
        var settled = registered(Promise.<Unit> promise());

        return issuedOrThrown(call).onResultRun(() -> settled.succeed(unit()));
    }

    /// F2 (v4193d): a tier call that throws on the calling thread, instead of returning a failed promise, becomes a failed
    /// promise here, so its marker is released like any settled call's, and [#classified] judges the thrown cause, which no
    /// tier lists, unknown (C-D9B-UNLINK.am2): the holder awaits replay, the caller never sees the throw. Nothing is absorbed.
    private static <T> Promise<T> issuedOrThrown(Fn0<Promise<T>> call) {
        return Result.lift(Causes::fromThrowable,
                           () -> call.apply())
                     .fold(Cause::<T> promise, promise -> promise);
    }

    private Promise<Unit> registered(Promise<Unit> settled) {
        inFlight.add(settled);

        return settled.onResultRun(() -> inFlight.remove(settled));
    }

    @Override
    public Result<byte[]> read(BlockId blockId) {
        return stampOf(blockId).fold(() -> blockMissing(blockId).<byte[]> result(), _ -> readListed(blockId));
    }

    private Result<byte[]> readListed(BlockId blockId) {
        return awaited(READ, blockId.toString(), () -> disk.get(blockId)).flatMap(content -> content.toResult(blockMissing(blockId)));
    }

    /// The journal step of a call: the record is appended (and forced when `forced`), then the in-memory listing follows
    /// it. A failed append is unknown, never plain: its record may be on the disk.
    private Result<Unit> journaled(StateRecord record, boolean forced) {
        var journal = current.journal();

        return awaited(JOURNAL + kindOf(record),
                       record.toString(),
                       () -> Promise.promise(() -> journal.append(record, forced))).map(_ -> listedAfter(stamps, record))
                      .map(_ -> counted());
    }

    private Unit counted() {
        tailRecords.incrementAndGet();

        return unit();
    }

    private static String kindOf(StateRecord record) {
        return record.getClass()
                     .getSimpleName()
                     .toLowerCase(Locale.ROOT);
    }

    /// THE await point of the store's tier calls and journal appends ([#quiesced] is the other await, on calls this one let
    /// go of): refused on the promise timeout scheduler's threads before anything is issued; otherwise the call is issued
    /// ([#issued]), awaited for the timeout the store was built with, and its failure judged by [#classified].
    private <T> Result<T> awaited(String operation, String subject, Fn0<Promise<T>> call) {
        return refuseOnTierExecutor(operation).flatMap(_ -> settled(operation, subject, call));
    }

    private <T> Result<T> settled(String operation, String subject, Fn0<Promise<T>> call) {
        return issued(call).await(callTimeout)
                     .fold(cause -> classified(operation, subject, cause),
                           Result::success);
    }

    private static Result<Unit> refuseOnTierExecutor(String operation) {
        return Promise.onTimeoutScheduler()
               ? storeCalledOnTierExecutor(operation).result()
               : unitResult();
    }

    /// THE classifier (C-D9B-UNLINK.am2), the one judgement of every tier call's and journal append's failure: known
    /// ([HolderError.StoreFailed]) only when the operation's entry in [#KNOWN_FAILURES] lists it; unknown
    /// ([HolderError.OutcomeUnknown]) otherwise.
    private static <T> Result<T> classified(String operation, String subject, Cause cause) {
        return KNOWN_FAILURES.getOrDefault(operation,
                                           Set.of())
                             .contains(cause.getClass())
               ? storeFailed(operation, subject, cause.message()).<T> result()
               : outcomeUnknown(operation, subject, cause.message()).<T> result();
    }
}
