// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.dht.holder;

import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

import org.pragmatica.dht.Partition;
import org.pragmatica.dht.api.GcStamp;
import org.pragmatica.dht.holder.StampJournal.Entry;
import org.pragmatica.dht.holder.StampJournal.Kind;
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
import static org.pragmatica.dht.holder.HolderError.TierListRefused.tierListRefused;
import static org.pragmatica.lang.Option.option;
import static org.pragmatica.lang.Result.success;
import static org.pragmatica.lang.Result.unitResult;


/// The `dht-global` [BlockStore]: a partition's block payloads on a disk tier, their stamps in a forced
/// [StampJournal] (dht.md section 5). The payload is the tier's block; the stamp, and whether the partition lists the block
/// at all, are the journal's. The journal is the authority on which blocks are live: a tier file the journal does not list
/// is an orphan a failed call left behind.
///
/// **Per-call atomicity (C-D9-PORT-1, NIT-2 of v4165b), the assumption [GlobalHolder] relies on.** Every call settles at
/// one await point, [#awaited], bounded by the timeout the store was built with, and ends in exactly one of: success;
/// [HolderError.StoreFailed], only where the operation is all-or-nothing and failed explicitly, so the call changed
/// nothing; [HolderError.OutcomeUnknown], which includes every timeout. A timeout is never a failure: the tier may still
/// apply the call later. The operations, with their evidence in `LocalDiskTier`:
///
/// - `put`: all-or-nothing only when the tier refuses for capacity ([StorageError.TierFull], before any byte is written);
///   any other failure may follow the rename that published the block (a directory-force failure), so it is unknown.
/// - `delete`: one unlink, all-or-nothing on an explicit failure.
/// - `get`: no effect, so any failure is a plain one.
/// - journal append: a record whose force failed may still be on the disk, so a failed append is unknown.
///
/// So `put` (tier write, then journal PUT record) and `drop` (tier delete, then journal DROP record) end unknown when the
/// second step fails, and `bump` (one journal record) ends unknown on any failure.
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
/// code derives a partition from a block path, and the boot scan of D9b reads the journals, never directories.
///
/// **Tier list.** Only [MemoryTier], [LocalDiskTier] and [RemoteTier] are accepted, with exactly one [LocalDiskTier]; a
/// `DhtStorageTier` is never underneath a DHT holder (dht.md:195). This store reads and writes the [LocalDiskTier] only.
public final class GlobalBlockStore implements BlockStore {
    private static final String PUT = "put";
    private static final String BUMP = "bump";
    private static final String DROP = "drop";
    private static final String READ = "read";

    private final StorageTier disk;
    private final StampJournal journal;
    private final ConcurrentMap<BlockId, GcStamp> stamps;
    private final TimeSpan callTimeout;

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
                           .map(journal -> new GlobalBlockStore(disk,
                                                                journal,
                                                                new ConcurrentHashMap<>(journal.replayed()),
                                                                callTimeout));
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
        return awaited(PUT, blockId, () -> disk.put(blockId, payload), GlobalBlockStore::refusedForCapacity).flatMap(_ -> journaled(PUT,
                                                                                                                                    Entry.entry(Kind.PUT,
                                                                                                                                                blockId,
                                                                                                                                                stamp)));
    }

    @Override
    public Result<Unit> bump(BlockId blockId, GcStamp stamp) {
        return stampOf(blockId).fold(() -> blockMissing(blockId).<Unit> result(),
                                     _ -> journaled(BUMP, Entry.entry(Kind.BUMP, blockId, stamp)));
    }

    @Override
    public Result<Unit> drop(BlockId blockId) {
        return awaited(DROP, blockId, () -> disk.delete(blockId), GlobalBlockStore::failedExplicitly).flatMap(_ -> dropListed(blockId));
    }

    private Result<Unit> dropListed(BlockId blockId) {
        return stampOf(blockId).fold(() -> unitResult(),
                                     stamp -> journaled(DROP, Entry.entry(Kind.DROP, blockId, stamp)));
    }

    @Override
    public Result<byte[]> read(BlockId blockId) {
        return stampOf(blockId).fold(() -> blockMissing(blockId).<byte[]> result(), _ -> readListed(blockId));
    }

    private Result<byte[]> readListed(BlockId blockId) {
        return awaited(READ, blockId, () -> disk.get(blockId), _ -> true).flatMap(content -> content.toResult(blockMissing(blockId)));
    }

    /// The journal step of a call: the record is appended and forced, then the in-memory stamps follow it. A failed append
    /// is unknown, never plain: its record may be on the disk.
    private Result<Unit> journaled(String operation, Entry entry) {
        return awaited(operation,
                       entry.blockId(),
                       () -> Promise.promise(() -> journal.append(entry)),
                       _ -> false).map(_ -> recorded(entry));
    }

    private Unit recorded(Entry entry) {
        switch (entry.kind()) {
            case PUT, BUMP -> stamps.put(entry.blockId(), entry.stamp());
            case DROP -> stamps.remove(entry.blockId());
        }

        return Unit.unit();
    }

    /// A capacity refusal is raised before the tier writes anything; every other put failure may follow the rename.
    private static boolean refusedForCapacity(Cause cause) {
        return cause instanceof StorageError.TierFull;
    }

    /// An explicit tier failure, as opposed to a wait that ended without the tier settling.
    private static boolean failedExplicitly(Cause cause) {
        return ! (cause instanceof CoreError.Timeout || cause instanceof CoreError.Interrupted);
    }

    /// THE await point of the store. `committedNothing` says, for a failure of this call, whether the operation is
    /// all-or-nothing (the failure is [HolderError.StoreFailed]) or not (it is [HolderError.OutcomeUnknown]); the timeout
    /// the store was built with is the only bound, and a timeout is judged by `committedNothing` like any other failure
    /// cause, which makes every effectful call's timeout unknown.
    private <T> Result<T> awaited(String operation,
                                  BlockId blockId,
                                  Fn0<Promise<T>> call,
                                  Fn1<Boolean, Cause> committedNothing) {
        return refuseOnTierExecutor(operation).flatMap(_ -> call.apply()
                                                                .await(callTimeout))
                                   .fold(cause -> classified(operation, blockId, cause, committedNothing),
                                         Result::success);
    }

    private static Result<Unit> refuseOnTierExecutor(String operation) {
        return Promise.onTimeoutScheduler()
               ? storeCalledOnTierExecutor(operation).result()
               : unitResult();
    }

    private static <T> Result<T> classified(String operation,
                                            BlockId blockId,
                                            Cause cause,
                                            Fn1<Boolean, Cause> committedNothing) {
        return cause instanceof HolderError.StoreCalledOnTierExecutor
               ? cause.<T> result()
               : committedNothing.apply(cause)
                 ? storeFailed(operation, blockId, cause.message()).<T> result()
                 : outcomeUnknown(operation, blockId, cause.message()).<T> result();
    }
}
