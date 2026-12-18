// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.dht.holder;

import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

import org.pragmatica.dht.Partition;
import org.pragmatica.dht.api.GcStamp;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Functions.Fn0;
import org.pragmatica.lang.Functions.Fn1;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.io.CoreError;
import org.pragmatica.lang.io.TimeSpan;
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


/// The `dht-global` [BlockStore]: a partition's block payloads on a disk tier, and every change to the partition's holder
/// state in one forced [StampJournal] (dht.md section 5; D9b-1, ruling G1). The payload is the tier's block; the stamp,
/// and whether the partition lists the block at all, are the journal's. The journal is the authority on which blocks are
/// live: a tier file the journal does not list is an orphan a failed call left behind, and nothing reads it (C-D9-LAYOUT-1;
/// G12 accepts the leak).
///
/// **Per-call atomicity (C-D9-PORT-1, NIT-2 of v4165b), the assumption [GlobalHolder] relies on.** Every call settles at
/// one await point, [#awaited], bounded by the timeout the store was built with, and ends in exactly one of: success;
/// [HolderError.StoreFailed], only where the operation is all-or-nothing and failed explicitly, so the call changed
/// nothing; [HolderError.OutcomeUnknown], which includes every timeout. A timeout is never a failure: the tier may still
/// apply the call later. The operations, with their evidence in `LocalDiskTier`:
///
/// - `put`: all-or-nothing only when the tier refuses for capacity ([StorageError.TierFull], before any byte is written);
///   any other failure may follow the rename that published the block (a directory-force failure), so it is unknown.
/// - `delete`: after the record (below); an explicit failure leaves an orphan and fails nothing, a timeout is unknown.
/// - `get`, `exists`: no effect, so any failure is a plain one.
/// - journal append: a record whose force failed may still be on the disk, so a failed append is unknown.
///
/// So `put` (tier write, then journal PUT record) ends unknown when the second step fails, every journal-only call
/// (`bump`, `drop`, [#journal]) ends unknown on any failure, and `drop` or a covering DELETE ends unknown when its unlink
/// times out.
///
/// **Journal-first drop (C-D9B-G3, #4188; C-D9B-UNLINK).** A DROP or DELETE record is appended and forced BEFORE the
/// block file is unlinked. An explicit unlink failure leaves an orphan file with no entry, never a failed call. A timed-out
/// unlink is [HolderError.OutcomeUnknown]: the tier may still unlink later, after a re-put of the same block, so the
/// holder must await replay before it accepts one. The reverse order would leave, after a crash between the two steps, an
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

    private final StorageTier disk;
    private final StampJournal journal;
    private final ConcurrentMap<BlockId, GcStamp> stamps;
    private final TimeSpan callTimeout;
    /// Every tier call this store issued that has not settled, a timed-out one included (C-D9B-UNLINK.am1).
    private final Set<Promise<?>> inFlight = ConcurrentHashMap.newKeySet();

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
            case StateRecord.IncarnationClose _, StateRecord.Collect _, StateRecord.View _, StateRecord.Peer _ -> {}
        }

        return Unit.unit();
    }

    /// A durable name: `Locale.ROOT` keeps a restart under another default locale (non-ASCII digits) on the same file.
    private static String journalName(Partition partition) {
        return String.format(Locale.ROOT, "p%03d.stamps", partition.value());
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
        return awaited(PUT, blockId.toString(), () -> disk.put(blockId, payload), GlobalBlockStore::refusedForCapacity).flatMap(_ -> journaled(StateRecord.Put.put(blockId,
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

    /// The unlink after a forced DROP or DELETE (C-D9B-UNLINK). Only a timeout is unknown: the tier may still unlink the
    /// file later, after a re-put of the same block, so [HolderError.OutcomeUnknown] takes the holder to replay before the
    /// region returns. An explicit failure is absorbed (design-out, C-D9B-G3): the tier answered that it did not unlink,
    /// the record already says the block is gone, so the file left behind is an orphan with no entry, which no replay
    /// reads (C-D9-LAYOUT-1) and G12 accepts as a leak. Pinned by `HolderReplayTest` (MF-4) and
    /// `GlobalHolderUnknownOutcomeTest` (the timeout and the explicit-failure control).
    private Result<Unit> unlinked(BlockId blockId) {
        return awaited(UNLINK, blockId.toString(), () -> disk.delete(blockId), GlobalBlockStore::answered).fold(GlobalBlockStore::orphanedUnlessUnknown,
                                                                                                                Result::success);
    }

    /// Whether the tier answered the unlink: every failure but a timeout is the tier's own explicit answer.
    private static boolean answered(Cause cause) {
        return ! (cause instanceof CoreError.Timeout);
    }

    private static Result<Unit> orphanedUnlessUnknown(Cause cause) {
        return cause instanceof HolderError.OutcomeUnknown
               ? cause.result()
               : unitResult();
    }

    @Override
    public List<StateRecord> replayed() {
        return journal.replayed();
    }

    @Override
    public Result<Boolean> exists(BlockId blockId) {
        return awaited(EXISTS, blockId.toString(), () -> disk.exists(blockId), _ -> true);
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
    /// timeout scheduler's threads.
    @Override
    public Result<Unit> quiesced() {
        return refuseOnTierExecutor(QUIESCE).flatMap(_ -> settledWithin(callTimeout));
    }

    private Result<Unit> settledWithin(TimeSpan bound) {
        return Promise.allOf(inFlight.stream().map(Promise::mapToUnit).toList())
                      .await(bound)
                      .fold(_ -> storeNotQuiesced(inFlight.size()).<Unit> result(),
                            _ -> unitResult());
    }

    /// Registers `call` as in flight until it settles (C-D9B-UNLINK.am1).
    private <T> Promise<T> tracked(Promise<T> call) {
        inFlight.add(call);

        return call.onResultRun(() -> inFlight.remove(call));
    }

    @Override
    public Result<byte[]> read(BlockId blockId) {
        return stampOf(blockId).fold(() -> blockMissing(blockId).<byte[]> result(), _ -> readListed(blockId));
    }

    private Result<byte[]> readListed(BlockId blockId) {
        return awaited(READ, blockId.toString(), () -> disk.get(blockId), _ -> true).flatMap(content -> content.toResult(blockMissing(blockId)));
    }

    /// The journal step of a call: the record is appended (and forced when `forced`), then the in-memory listing follows
    /// it. A failed append is unknown, never plain: its record may be on the disk.
    private Result<Unit> journaled(StateRecord record, boolean forced) {
        return awaited(kindOf(record),
                       record.toString(),
                       () -> Promise.promise(() -> journal.append(record, forced)),
                       _ -> false).map(_ -> listedAfter(stamps, record));
    }

    private static String kindOf(StateRecord record) {
        return record.getClass()
                     .getSimpleName()
                     .toLowerCase(Locale.ROOT);
    }

    /// A capacity refusal is raised before the tier writes anything; every other put failure may follow the rename.
    private static boolean refusedForCapacity(Cause cause) {
        return cause instanceof StorageError.TierFull;
    }

    /// THE await point of the store's tier calls ([#quiesced] is the other await, on calls this one let go of). `committedNothing` says, for a failure of this call, whether the operation is
    /// all-or-nothing (the failure is [HolderError.StoreFailed]) or not (it is [HolderError.OutcomeUnknown]); the timeout
    /// the store was built with is the only bound, and a timeout is judged by `committedNothing` like any other failure
    /// cause, which makes every effectful call's timeout unknown.
    private <T> Result<T> awaited(String operation,
                                  String subject,
                                  Fn0<Promise<T>> call,
                                  Fn1<Boolean, Cause> committedNothing) {
        return refuseOnTierExecutor(operation).flatMap(_ -> tracked(call.apply()).await(callTimeout))
                                   .fold(cause -> classified(operation, subject, cause, committedNothing),
                                         Result::success);
    }

    private static Result<Unit> refuseOnTierExecutor(String operation) {
        return Promise.onTimeoutScheduler()
               ? storeCalledOnTierExecutor(operation).result()
               : unitResult();
    }

    private static <T> Result<T> classified(String operation,
                                            String subject,
                                            Cause cause,
                                            Fn1<Boolean, Cause> committedNothing) {
        return cause instanceof HolderError.StoreCalledOnTierExecutor
               ? cause.<T> result()
               : committedNothing.apply(cause)
                 ? storeFailed(operation, subject, cause.message()).<T> result()
                 : outcomeUnknown(operation, subject, cause.message()).<T> result();
    }
}
