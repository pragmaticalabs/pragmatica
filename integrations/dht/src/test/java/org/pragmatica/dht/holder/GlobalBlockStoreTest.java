// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.dht.holder;

import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.pragmatica.dht.Partition;
import org.pragmatica.dht.holder.HolderError.BlockMissing;
import org.pragmatica.dht.holder.HolderError.OutcomeUnknown;
import org.pragmatica.dht.holder.HolderError.StoreCalledOnTierExecutor;
import org.pragmatica.dht.holder.HolderError.StoreFailed;
import org.pragmatica.dht.holder.HolderError.StoreNotQuiesced;
import org.pragmatica.dht.holder.HolderError.TierListRefused;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.io.FileError;
import org.pragmatica.lang.io.TimeSpan;
import org.pragmatica.lang.utils.Causes;
import org.pragmatica.storage.Anchor;
import org.pragmatica.storage.AhseDiskGuard;
import org.pragmatica.storage.AnchorName;
import org.pragmatica.storage.BlockId;
import org.pragmatica.storage.LocalDiskTier;
import org.pragmatica.storage.MemoryTier;
import org.pragmatica.storage.StorageError;
import org.pragmatica.storage.StorageTier;
import org.pragmatica.storage.TierLevel;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeFalse;
import static org.pragmatica.dht.holder.FakeTier.fakeTier;
import static org.pragmatica.dht.holder.HolderFixtures.block;
import static org.pragmatica.dht.holder.HolderFixtures.bytes;
import static org.pragmatica.dht.holder.HolderFixtures.gs;
import static org.pragmatica.dht.holder.HolderFixtures.onSchedulerThread;
import static org.pragmatica.dht.holder.HolderFixtures.onVirtualThread;
import static org.pragmatica.dht.holder.HolderFixtures.refusal;
import static org.pragmatica.dht.holder.HolderFixtures.succeeded;
import static org.pragmatica.lang.Option.some;
import static org.pragmatica.lang.Unit.unit;
import static org.pragmatica.lang.io.TimeSpan.timeSpan;

/// [GlobalBlockStore]: the `dht-global` block store over a tier and a stamp journal. Tests over a real [LocalDiskTier]
/// where a disk is the point, over [FakeTier] where a tier must fail or answer late. The tier-list builder is public and
/// refuses every tier but three; the seam taking any one tier is package-private and exists for these tests.
class GlobalBlockStoreTest {
    private static final Partition P7 = Partition.partition(7).unwrap();

    /// 10 s because a real forced journal write has taken over 300 ms on a loaded runner.
    private static final TimeSpan CALL_TIMEOUT = timeSpan(10).seconds();

    /// Only for a tier put that answers late: the journal is never reached, so nothing is forced under this bound.
    private static final TimeSpan LATE_PUT_TIMEOUT = timeSpan(300).millis();

    /// For the late-unlink and quiesce tests, which wait it out in full. Their journal writes are forced under the same
    /// bound, so it stays well above the slowest force seen.
    private static final TimeSpan WAITED_OUT_TIMEOUT = timeSpan(2).seconds();
    private static final BlockId X = block("x");
    private static final long GUARD_BLOCK = 1_000;
    private static final long GUARD_ANCHOR = 100;
    private static final long GUARD_HARD_FLOOR = 10_000;
    private static final long GUARD_CRITICAL = GUARD_HARD_FLOOR + 3 * GUARD_BLOCK + 2 * GUARD_ANCHOR;
    private static final long GUARD_LOW = 50_000;

    @TempDir
    Path dir;

    private LocalDiskTier disk() {
        return LocalDiskTier.localDiskTier(dir.resolve("disk"), 1 << 24)
                            .flatMap(LocalDiskTier::open)
                            .unwrap();
    }

    private GlobalBlockStore storeOver(StorageTier tier) {
        return storeOver(tier, StampJournal.forcing());
    }

    private GlobalBlockStore storeOver(StorageTier tier, StampJournal.Forcer forcer) {
        return storeOver(tier, forcer, CALL_TIMEOUT);
    }

    private GlobalBlockStore latePutStoreOver(StorageTier tier) {
        return storeOver(tier, StampJournal.forcing(), LATE_PUT_TIMEOUT);
    }

    private GlobalBlockStore waitedOutStoreOver(StorageTier tier) {
        return storeOver(tier, StampJournal.forcing(), WAITED_OUT_TIMEOUT);
    }

    private GlobalBlockStore storeOver(StorageTier tier, StampJournal.Forcer forcer, TimeSpan bound) {
        return GlobalBlockStore.globalBlockStore(P7, dir.resolve("journal"), tier, bound, forcer).unwrap();
    }

    private Result<GlobalBlockStore> built(List<StorageTier> tiers) {
        return GlobalBlockStore.globalBlockStore(P7, dir.resolve("journal"), tiers, CALL_TIMEOUT);
    }

    // --- plan D9: the AlreadyPresent bump is durable before the ack

    @Test
    void bump_survivesReopen_whenAcknowledged() {
        var store = storeOver(disk());

        succeeded(store.put(X, bytes("x"), gs(1)));
        succeeded(store.bump(X, gs(2)));

        var reopened = storeOver(disk());

        assertThat(reopened.stampOf(X)).isEqualTo(some(gs(2)));
        assertThat(succeeded(reopened.read(X))).isEqualTo(bytes("x"));
    }

    @Test
    void bump_forcesTheJournal_beforeItReturns() {
        var forces = new AtomicInteger();
        var store = storeOver(disk(), countingForcer(forces));

        succeeded(store.put(X, bytes("x"), gs(1)));

        var beforeBump = forces.get();

        succeeded(store.bump(X, gs(2)));

        assertThat(forces.get()).as("a bump acknowledged without a forced journal record").isGreaterThan(beforeBump);
    }

    @Test
    void bump_isRefusedAsBlockMissing_whenTheBlockIsNotStored() {
        var store = storeOver(disk());

        assertThat(refusal(store.bump(X, gs(2)))).isInstanceOf(BlockMissing.class);
    }

    private static StampJournal.Forcer countingForcer(AtomicInteger forces) {
        return channel -> forced(forces, channel);
    }

    private static Result<Unit> forced(AtomicInteger forces, FileChannel channel) {
        forces.incrementAndGet();

        return StampJournal.forcing().apply(channel);
    }

    // --- the journal's name is a durable name: a restart under another default locale must look for the same file

    @Test
    void journalName_isLocaleIndependent_underADefaultLocaleWithNonAsciiDigits() throws Exception {
        var saved = Locale.getDefault();

        try {
            Locale.setDefault(Locale.forLanguageTag("ar-EG"));
            succeeded(storeOver(disk()).put(X, bytes("x"), gs(1)));
        } finally {
            Locale.setDefault(saved);
        }

        assertThat(Files.exists(dir.resolve("journal").resolve("p007.0.stamps"))).isTrue();
    }

    // --- plan D9: no nested DHT tier (dht.md:195). DhtStorageTier lives in aether/aether-storage, which integrations/dht
    // cannot see, so the builder is an allowlist and FakeTier stands in for it.

    @Test
    void builder_acceptsMemoryAndLocalDiskTiers() {
        assertThat(built(List.of(MemoryTier.memoryTier(1 << 20), disk())).isSuccess()).isTrue();
    }

    @Test
    void builder_refusesAnyOtherTier() {
        assertThat(refusal(built(List.of(disk(), fakeTier())))).isInstanceOf(TierListRefused.class);
        assertThat(refusal(built(List.of(fakeTier())))).isInstanceOf(TierListRefused.class);
    }

    @Test
    void builder_refusesAListWithoutADiskTier() {
        assertThat(refusal(built(List.of(MemoryTier.memoryTier(1 << 20))))).isInstanceOf(TierListRefused.class);
    }

    // --- dht.md exit test: anchor bytes written per put = 0

    @Test
    void putsAndBumps_writeNoAnchors() {
        var anchors = new AtomicInteger();
        var store = storeOver(new AnchorCountingTier(disk(), anchors));

        succeeded(store.put(X, bytes("x"), gs(1)));
        succeeded(store.bump(X, gs(2)));
        succeeded(store.put(block("y"), bytes("y"), gs(1)));
        succeeded(store.drop(X));

        assertThat(anchors.get()).isZero();
    }

    /// A decorator over a tier counting the anchors written through it.
    record AnchorCountingTier(LocalDiskTier inner, AtomicInteger anchors) implements StorageTier {
        @Override
        public Promise<Option<byte[]>> get(BlockId id) {
            return inner.get(id);
        }

        @Override
        public Promise<Unit> put(BlockId id, byte[] content) {
            return inner.put(id, content);
        }

        @Override
        public Promise<Unit> delete(BlockId id) {
            return inner.delete(id);
        }

        @Override
        public Promise<Boolean> exists(BlockId id) {
            return inner.exists(id);
        }

        @Override
        public TierLevel level() {
            return inner.level();
        }

        @Override
        public long usedBytes() {
            return inner.usedBytes();
        }

        @Override
        public long maxBytes() {
            return inner.maxBytes();
        }

        @Override
        public boolean isDurable() {
            return inner.isDurable();
        }

        @Override
        public Promise<Unit> putAnchor(AnchorName name, long version, byte[] value) {
            anchors.incrementAndGet();

            return inner.putAnchor(name, version, value);
        }

        @Override
        public Promise<Option<Anchor>> latestAnchor(AnchorName name) {
            return inner.latestAnchor(name);
        }

        @Override
        public Promise<Unit> pruneAnchors(AnchorName name, long below, int scanLimit) {
            return inner.pruneAnchors(name, below, scanLimit);
        }
    }

    // --- C-D9-PORT-1 (1): a timeout is not a failure

    @Test
    void put_isOutcomeUnknown_whenTheTierAnswersAfterTheTimeout() {
        var late = Promise.<Unit> promise();
        var tier = fakeTier().whenPut((_, _) -> late);
        var store = latePutStoreOver(tier);

        assertThat(refusal(store.put(X, bytes("x"), gs(1)))).isInstanceOf(OutcomeUnknown.class);

        succeeded(tier.applyPut(X, bytes("x")).await());
        late.resolve(Result.success(unit()));

        assertThat(store.stampOf(X)).as("the journal never listed the block").isEqualTo(Option.none());
    }

    /// C-D9B-UNLINK (i): the DROP is forced before the unlink (#4188); an unlink that answers after the timeout may still
    /// remove a later re-put of the block, so the drop is an unknown outcome (the holder awaits replay), with the DROP
    /// durable.
    @Test
    void drop_isOutcomeUnknown_whenTheUnlinkAnswersAfterTheTimeout_andTheDropIsInTheJournal() {
        var late = Promise.<Unit> promise();
        var tier = fakeTier();
        var store = waitedOutStoreOver(tier);

        succeeded(store.put(X, bytes("x"), gs(1)));
        tier.whenDelete(_ -> late);

        assertThat(refusal(store.drop(X))).isInstanceOf(OutcomeUnknown.class);
        assertThat(storeOver(tier).stampOf(X)).as("the DROP is in the journal").isEqualTo(Option.none());
    }

    @Test
    void drop_isOutcomeUnknown_whenTheDropRecordForceFails() {
        var failing = new AtomicInteger();
        var tier = fakeTier();
        var store = storeOver(tier, channel -> failingAfterFirst(failing, channel));

        succeeded(store.put(X, bytes("x"), gs(1)));

        assertThat(refusal(store.drop(X))).isInstanceOf(OutcomeUnknown.class);
        assertThat(succeeded(tier.holds(X).await())).as("no unlink before the record is forced").isTrue();
    }

    // --- C-D9-PORT-1 (2): a failure of a non-atomic operation is not "nothing committed"

    @Test
    void put_isOutcomeUnknown_whenTheTierFailsOtherThanByRefusingForCapacity() {
        var tier = fakeTier().whenPut((_, _) -> Causes.cause("directory force failed after the rename").promise());
        var store = storeOver(tier);

        assertThat(refusal(store.put(X, bytes("x"), gs(1)))).isInstanceOf(OutcomeUnknown.class);
    }

    @Test
    void put_isOutcomeUnknown_whenAStepAfterTheTierWriteFails() {
        var tier = fakeTier();
        var store = storeOver(tier, _ -> Causes.cause("journal force failed").result());

        assertThat(refusal(store.put(X, bytes("x"), gs(1)))).isInstanceOf(OutcomeUnknown.class);
        assertThat(succeeded(tier.holds(X).await())).as("the tier write the failed call left behind").isTrue();
    }

    @Test
    void bump_isOutcomeUnknown_whenTheJournalForceFails() {
        var failing = new AtomicInteger();
        var store = storeOver(fakeTier(), channel -> failingAfterFirst(failing, channel));

        succeeded(store.put(X, bytes("x"), gs(1)));

        assertThat(refusal(store.bump(X, gs(2)))).isInstanceOf(OutcomeUnknown.class);
    }

    private static Result<Unit> failingAfterFirst(AtomicInteger calls, FileChannel channel) {
        return calls.incrementAndGet() > 1
               ? Causes.cause("journal force failed").result()
               : StampJournal.forcing().apply(channel);
    }

    // --- C-D9-PORT-1 (3): a failure of an all-or-nothing operation committed nothing

    @Test
    void put_isFailedAndChangesNothing_whenTheTierRefusesForCapacity() {
        var full = new StorageError.TierFull(TierLevel.LOCAL_DISK, 1, 1);
        var tier = fakeTier().whenPut((_, _) -> full.promise());
        var store = storeOver(tier);

        assertThat(refusal(store.put(X, bytes("x"), gs(1)))).isInstanceOf(StoreFailed.class);
        assertThat(store.stampOf(X)).isEqualTo(Option.none());
        assertThat(succeeded(tier.holds(X).await())).isFalse();
    }

    /// C-D9-PORT-1, C-D9B-2: the disk guard's refusal (`LocalDiskTier` `put`, before the cap reservation) is atomic too.
    @Test
    void put_isFailedAndChangesNothing_whenTheTierRefusesForStorageFull() {
        var full = new StorageError.StorageFull(1, 1, 1);
        var tier = fakeTier().whenPut((_, _) -> full.promise());
        var store = storeOver(tier);

        assertThat(refusal(store.put(X, bytes("x"), gs(1)))).isInstanceOf(StoreFailed.class);
        assertThat(store.stampOf(X)).isEqualTo(Option.none());
        assertThat(succeeded(tier.holds(X).await())).isFalse();
    }

    /// C-D9-PORT-1: over a REAL [LocalDiskTier] whose guard refuses, the tier returns `StorageFull` unmapped (the class the
    /// known-failure list names), the put is a failed call, and once space frees the same put succeeds.
    @Test
    void put_overARealDiskWhoseGuardRefuses_isFailed_andSucceedsOnceSpaceIsFreed() {
        var usable = new AtomicLong(GUARD_CRITICAL);
        var nanos = new AtomicLong();
        var guard = AhseDiskGuard.ahseDiskGuard(() -> Result.success(usable.get()),
                                                nanos::get,
                                                AhseDiskGuard.Watermarks.watermarks(GUARD_LOW, GUARD_CRITICAL, GUARD_HARD_FLOOR)
                                                                        .unwrap(),
                                                GUARD_BLOCK,
                                                GUARD_ANCHOR,
                                                (_, _) -> unit())
                               .unwrap();
        var tier = LocalDiskTier.localDiskTier(dir.resolve("guarded"), 1 << 24, guard)
                                .flatMap(LocalDiskTier::open)
                                .unwrap();
        var store = storeOver(tier);

        assertThat(refusal(store.put(X, bytes("x"), gs(1)))).isInstanceOf(StoreFailed.class);
        assertThat(store.stampOf(X)).isEqualTo(Option.none());

        usable.set(GUARD_LOW);
        nanos.addAndGet(TimeUnit.SECONDS.toNanos(2));

        succeeded(store.put(X, bytes("x"), gs(1)));
        assertThat(store.stampOf(X)).isEqualTo(some(gs(1)));
    }

    /// Journal-first (#4188): a failed unlink after the forced DROP leaves an orphan file, never a failed call.
    @Test
    void drop_succeedsAndLeavesAnOrphan_whenTheUnlinkFails() {
        var tier = fakeTier();
        var store = storeOver(tier);

        succeeded(store.put(X, bytes("x"), gs(1)));
        tier.whenDelete(_ -> new FileError.DeleteFailed(Path.of("x"), "unlink failed").promise());

        succeeded(store.drop(X));
        assertThat(store.stampOf(X)).isEqualTo(Option.none());
        assertThat(succeeded(tier.holds(X).await())).as("the orphan file").isTrue();
        assertThat(refusal(storeOver(tier).read(X))).isInstanceOf(BlockMissing.class);
    }

    /// F1 (v4193d): the size read before the unlink failed, so the unlink was never issued; on the list, an orphan.
    @Test
    void drop_succeedsAndLeavesAnOrphan_whenTheSizeBeforeTheUnlinkFails() {
        var tier = fakeTier();
        var store = storeOver(tier);

        succeeded(store.put(X, bytes("x"), gs(1)));
        tier.whenDelete(_ -> new FileError.SizeFailed(Path.of("x"), "stat failed").promise());

        succeeded(store.drop(X));
        assertThat(store.stampOf(X)).isEqualTo(Option.none());
        assertThat(succeeded(tier.holds(X).await())).as("the orphan file").isTrue();
    }

    /// F1 (v4193d p5), the real tier: an unlink the disk refuses (a read-only block directory) is `FileError.DeleteFailed`,
    /// on the list, so the drop succeeds, the entry is gone and the file stays as an orphan. Skipped where the directory
    /// mode does not stop the unlink (a privileged user).
    @Test
    void drop_onTheRealDiskTier_whoseUnlinkIsRefused_succeedsAndLeavesAnOrphan() throws Exception {
        var disk = disk();
        var store = storeOver(disk);

        succeeded(store.put(X, bytes("x"), gs(1)));
        var parent = blockDirectoryUnder(dir.resolve("disk"), X);

        assertThat(Files.isRegularFile(parent.resolve(X.hexString()))).as("the tier's documented layout").isTrue();

        Files.setPosixFilePermissions(parent, PosixFilePermissions.fromString("r-xr-xr-x"));
        Result<Unit> dropped;
        try {
            assumeFalse(Files.isWritable(parent), "the block directory is still writable (privileged user)");
            dropped = store.drop(X);
        } finally {
            Files.setPosixFilePermissions(parent, PosixFilePermissions.fromString("rwxr-xr-x"));
        }

        succeeded(dropped);
        assertThat(store.stampOf(X)).isEqualTo(Option.none());
        assertThat(succeeded(disk.exists(X).await())).as("the orphan file").isTrue();
    }

    /// LocalDiskTier's documented layout: `{basePath}/{hex[0:2]}/{hex[2:4]}/{fullHex}`.
    private static Path blockDirectoryUnder(Path root, BlockId id) {
        return root.resolve(id.hexString().substring(0, 2))
                   .resolve(id.hexString().substring(2, 4));
    }

    /// C-D9B-UNLINK.am2: the real tier's read failure is on the tier contract's list (a read has no effect).
    @Test
    void read_isFailed_whenTheTierReportsAReadError() {
        var tier = fakeTier();
        var store = storeOver(tier);

        succeeded(store.put(X, bytes("x"), gs(1)));
        tier.whenGet(_ -> new FileError.ReadFailed(Path.of("x"), "read failed").promise());

        assertThat(refusal(store.read(X))).isInstanceOf(StoreFailed.class);
    }

    /// C-D9B-UNLINK.am2: a read failure the tier contract does not list is unknown, like every unlisted failure.
    @Test
    void read_isOutcomeUnknown_whenTheReadFailsOutsideTheList() {
        var tier = fakeTier();
        var store = storeOver(tier);

        succeeded(store.put(X, bytes("x"), gs(1)));
        tier.whenGet(_ -> Causes.cause("read failed").promise());

        assertThat(refusal(store.read(X))).isInstanceOf(OutcomeUnknown.class);
    }

    /// C-D9B-UNLINK.am2: an interrupted unlink wait never answered, so a drop whose unlink is interrupted is unknown.
    @Test
    void drop_isOutcomeUnknown_whenTheUnlinkWaitIsInterrupted() {
        var tier = fakeTier();
        var store = storeOver(tier);

        succeeded(store.put(X, bytes("x"), gs(1)));
        tier.whenDelete(_ -> interruptedThen(Promise.promise()));

        var dropped = store.drop(X);

        Thread.interrupted();
        assertThat(refusal(dropped)).isInstanceOf(OutcomeUnknown.class);
    }

    private static Promise<Unit> interruptedThen(Promise<Unit> pending) {
        Thread.currentThread().interrupt();

        return pending;
    }

    /// F2 (v4193d p4): a tier call that throws on the calling thread, instead of returning a failed promise, is an unknown
    /// outcome, never a throw to the caller; its in-flight marker is released, so a later quiesce succeeds.
    @Test
    void put_whoseTierCallThrowsSynchronously_isOutcomeUnknown_andTheStoreStillQuiesces() {
        var tier = fakeTier().whenPut(GlobalBlockStoreTest::thrownOnTheCallingThread);
        var store = storeOver(tier);

        assertThat(refusal(store.put(X, bytes("x"), gs(1)))).isInstanceOf(OutcomeUnknown.class);
        succeeded(store.quiesced());
    }

    private static Promise<Unit> thrownOnTheCallingThread(BlockId id, byte[] payload) {
        throw new IllegalStateException("thrown before a promise for " + id);
    }

    /// NIT-1 (FINAL): a tier call is registered BEFORE it is issued, so a quiesce that runs while the call is being issued
    /// (here from inside the tier's own call, with no holder monitor) never reports the store quiesced.
    @Test
    void quiesce_whileATierCallIsBeingIssued_isNotQuiesced() {
        var tier = fakeTier();
        var store = waitedOutStoreOver(tier);
        var seen = new AtomicReference<Result<Unit>>();

        succeeded(store.put(X, bytes("x"), gs(1)));
        tier.whenDelete(id -> quiescedWhileIssuing(store, seen, tier, id));

        succeeded(store.drop(X));

        assertThat(seen.get()).as("the tier call ran").isNotNull();
        assertThat(refusal(seen.get())).as("quiesced while a call was being issued").isInstanceOf(StoreNotQuiesced.class);
    }

    private static Promise<Unit> quiescedWhileIssuing(GlobalBlockStore store,
                                                      AtomicReference<Result<Unit>> seen,
                                                      FakeTier tier,
                                                      BlockId id) {
        seen.set(store.quiesced());

        return tier.applyDelete(id);
    }

    @Test
    void read_isBlockMissing_whenTheBlockWasNeverStored() {
        assertThat(refusal(storeOver(disk()).read(X))).isInstanceOf(BlockMissing.class);
    }

    // --- C-D9-PORT-1 am.1 deadlock guard: the await is refused only on a thread whose blocking stops the result or its timeout

    @Test
    void storeCall_isRefusedWithoutHanging_whenIssuedFromATimeoutSchedulerThread() {
        var tier = fakeTier();
        var store = storeOver(tier);

        var outcome = onSchedulerThread(() -> store.put(X, bytes("x"), gs(1)));

        assertThat(refusal(outcome)).isInstanceOf(StoreCalledOnTierExecutor.class);
        assertThat(succeeded(tier.holds(X).await())).as("a refused call never reaches the tier").isFalse();
    }

    @Test
    void storeCall_completes_whenIssuedFromAVirtualThread() {
        var tier = fakeTier();
        var store = storeOver(tier);

        succeeded(onVirtualThread(() -> store.put(X, bytes("x"), gs(1))));

        assertThat(succeeded(tier.holds(X).await())).isTrue();
        assertThat(store.stampOf(X)).isEqualTo(some(gs(1)));
    }

    @Test
    void storeCall_isOutcomeUnknownAfterTheTimeout_whenIssuedFromAVirtualThreadOverALateTier() {
        var late = Promise.<Unit> promise();
        var store = latePutStoreOver(fakeTier().whenPut((_, _) -> late));

        var outcome = onVirtualThread(() -> store.put(X, bytes("x"), gs(1)));
        late.resolve(Result.success(unit()));

        assertThat(refusal(outcome)).isInstanceOf(OutcomeUnknown.class);
    }
}
