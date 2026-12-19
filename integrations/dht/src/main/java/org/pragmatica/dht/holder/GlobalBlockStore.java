// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.dht.holder;

import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

import org.pragmatica.dht.Partition;
import org.pragmatica.dht.api.GcStamp;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Functions.Fn0;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.io.FileError;
import org.pragmatica.lang.io.TimeSpan;
import org.pragmatica.lang.utils.Causes;
import org.pragmatica.storage.AnchorName;
import org.pragmatica.storage.BlockId;
import org.pragmatica.storage.LocalDiskTier;
import org.pragmatica.storage.MemoryTier;
import org.pragmatica.storage.RemoteTier;
import org.pragmatica.storage.StorageError;
import org.pragmatica.storage.StorageTier;

import static org.pragmatica.dht.holder.HolderError.BlockMissing.blockMissing;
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
/// partition appears only in the journal file name (`p<NNN>.stamps`), so the journal is the one partition authority: no
/// code derives a partition from a block path, and replay reaches blocks only through journal entries, never directories.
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

    /// THE tier contract's list (C-D9B-UNLINK.am2): per tier operation, the failures after which the tier provably changed
    /// nothing on the disk. It is the classifier's only known branch; every failure not on it is unknown. The classes are the
    /// ones `LocalDiskTier` really returns (v4193d F1): its lifts map only a THROWN exception (to `StorageError.WriteError` or
    /// `ReadError`, which no path of it throws), while a `Result` failure passes through `Promise::resolved` unmapped, as the
    /// `FileOps` type. Evidence (read-only, Q5):
    ///
    /// - `put`: [StorageError.TierFull], refused by the capacity reservation before any byte is written (LocalDiskTier
    ///   `put` :227-230, `refuseFull` :252-264). Every other put failure may follow the rename that published the block.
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
    ///
    /// StorageFull joins the `put` entry with D9b-2 (A3).
    private static final Map<String, Set<Class<? extends Cause>>> KNOWN_FAILURES = Map.of(PUT,
                                                                                          Set.of(StorageError.TierFull.class),
                                                                                          UNLINK,
                                                                                          Set.of(FileError.SizeFailed.class,
                                                                                                 FileError.DeleteFailed.class),
                                                                                          READ,
                                                                                          Set.of(FileError.ReadFailed.class));

    private final StorageTier disk;
    private final StampJournal journal;
    private final ConcurrentMap<BlockId, GcStamp> stamps;
    private final TimeSpan callTimeout;
    /// Every tier call this store issued that has not settled, a timed-out one included (C-D9B-UNLINK.am1).
    private final Set<Promise<Unit>> inFlight = ConcurrentHashMap.newKeySet();

    private GlobalBlockStore(StorageTier disk,
                             StampJournal journal,
                             ConcurrentMap<BlockId, GcStamp> stamps,
                             TimeSpan callTimeout) {
        this.disk = disk;
        this.journal = journal;
        this.stamps = stamps;
        this.callTimeout = callTimeout;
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
                                                     StampJournal.Forcer forcer,
                                                     long tailFloor) {
        return globalBlockStore(partition, journalDirectory, disk, callTimeout, forcer);
    }

    static Result<GlobalBlockStore> globalBlockStore(Partition partition,
                                                     Path journalDirectory,
                                                     StorageTier disk,
                                                     TimeSpan callTimeout,
                                                     StampJournal.Forcer forcer) {
        return StampJournal.open(journalDirectory.resolve(journalName(partition)),
                                 forcer)
                           .map(journal -> overJournal(disk, journal, callTimeout));
    }

    private static GlobalBlockStore overJournal(StorageTier disk, StampJournal journal, TimeSpan callTimeout) {
        return new GlobalBlockStore(disk, journal, listed(journal.replayed()), callTimeout);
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

    /// A durable name: `Locale.ROOT` keeps a restart under another default locale (non-ASCII digits) on the same file.
    private static String journalName(Partition partition) {
        return generationName(partition, 0);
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

    @Override
    public List<StateRecord> replayed() {
        return journal.replayed();
    }

    @Override
    public Option<Checkpoint> checkpoint() {
        return Option.none();
    }

    @Override
    public boolean compactionDue() {
        return false;
    }

    @Override
    public Result<Unit> compacted(HolderState state) {
        return unitResult();
    }

    /// The generation appends go to.
    long generation() {
        return 0;
    }

    /// C-D9B-MECH G10: compact when the tail exceeds `max(tailFloor, 2 x snapshotRecords)`.
    static boolean compactionDue(long tailRecords, long snapshotRecords, long tailFloor) {
        return false;
    }

    /// The journal file of generation `generation` of `partition`.
    static String generationName(Partition partition, long generation) {
        return String.format(Locale.ROOT, "p%03d.%d.stamps", partition.value(), generation);
    }

    /// The name of `partition`'s checkpoint anchor.
    static AnchorName anchorName(Partition partition) {
        return AnchorName.anchorName(String.format(Locale.ROOT, "dht/global/p%03d/ckpt", partition.value())).unwrap();
    }

    @Override
    public Result<Boolean> exists(BlockId blockId) {
        return awaited(EXISTS, blockId.toString(), () -> disk.exists(blockId));
    }

    /// This store's journal closed and reopened over the same file; the new store's listing is folded from what the file
    /// holds, never copied from this one's (G11).
    @Override
    public Result<BlockStore> reopened() {
        return journal.reopened()
                      .map(reopenedJournal -> overJournal(disk, reopenedJournal, callTimeout));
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
        return awaited(JOURNAL + kindOf(record),
                       record.toString(),
                       () -> Promise.promise(() -> journal.append(record, forced))).map(_ -> listedAfter(stamps, record));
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
