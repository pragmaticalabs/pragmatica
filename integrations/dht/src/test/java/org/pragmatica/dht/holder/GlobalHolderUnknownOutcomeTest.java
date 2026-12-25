// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.dht.holder;

import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.io.TempDir;
import org.pragmatica.dht.Partition;
import org.pragmatica.dht.holder.Digest.LiveBlock;
import org.pragmatica.dht.holder.HolderError.OutcomeUnknown;
import org.pragmatica.dht.holder.HolderError.StoreFailed;
import org.pragmatica.lang.Contract;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.io.FileError;
import org.pragmatica.lang.io.TimeSpan;
import org.pragmatica.lang.utils.Causes;
import org.pragmatica.lang.utils.SharedScheduler;
import org.pragmatica.storage.BlockId;
import org.pragmatica.storage.StorageError;
import org.pragmatica.storage.TierLevel;
import org.pragmatica.testing.ControlledTime;

import static org.assertj.core.api.Assertions.assertThat;
import static org.pragmatica.dht.holder.FakeTier.fakeTier;
import static org.pragmatica.dht.holder.HolderError.General.HOLDER_DOWN;
import static org.pragmatica.dht.holder.HolderFixtures.A;
import static org.pragmatica.dht.holder.HolderFixtures.B;
import static org.pragmatica.dht.holder.HolderFixtures.C;
import static org.pragmatica.dht.holder.HolderFixtures.assertRefused;
import static org.pragmatica.dht.holder.HolderFixtures.block;
import static org.pragmatica.dht.holder.HolderFixtures.bytes;
import static org.pragmatica.dht.holder.HolderFixtures.deleteOf;
import static org.pragmatica.dht.holder.HolderFixtures.digestFrom;
import static org.pragmatica.dht.holder.HolderFixtures.liveOf;
import static org.pragmatica.dht.holder.HolderFixtures.putOf;
import static org.pragmatica.dht.holder.HolderFixtures.refusal;
import static org.pragmatica.dht.holder.HolderFixtures.succeeded;
import static org.pragmatica.dht.holder.HolderFixtures.view;
import static org.pragmatica.lang.Unit.unit;
import static org.pragmatica.lang.io.TimeSpan.timeSpan;

/// C-D9-PORT-1 at the holder: a block store call of unknown outcome takes the holder DOWN, and only a replay from the disk
/// ([GlobalHolder#restart], G11) brings it up; an all-or-nothing failure leaves it up and changed nothing. Holder A over a [GlobalBlockStore] over a
/// [FakeTier].
class GlobalHolderUnknownOutcomeTest {
    /// 10 s because a real forced journal write has taken over 300 ms on a loaded runner. The unlink tests wait it out:
    /// their journal write and timed-out unlink run on one store, and the bound is per store.
    private static final TimeSpan CALL_TIMEOUT = timeSpan(10).seconds();

    /// Only for a tier put that answers late, on a store reopened over a written journal: the late put forces no record
    /// (the reopen writes the genesis record again and forces it while opening, outside the call timeout).
    private static final TimeSpan LATE_PUT_TIMEOUT = timeSpan(300).millis();

    /// The call limits above and the restart bound run on this clock: a test that waits one out moves time instead of
    /// waiting, and a journal write on a library task is waited for, never counted against a limit.
    @RegisterExtension
    final ControlledTime time = ControlledTime.controlledTime();

    @TempDir
    Path dir;

    private GlobalHolder holderOver(FakeTier tier) {
        return holderOver(tier, StampJournal.forcing());
    }

    private GlobalHolder holderOver(FakeTier tier, StampJournal.Forcer forcer) {
        return holderOver(tier, forcer, CALL_TIMEOUT);
    }

    /// The first boot forces the genesis record under [#CALL_TIMEOUT]; the reopen replays it, writes it again and
    /// forces it while opening, outside the call timeout.
    private GlobalHolder latePutHolderOver(FakeTier tier) {
        holderOver(tier);

        return holderOver(tier, StampJournal.forcing(), LATE_PUT_TIMEOUT);
    }

    private GlobalHolder holderOver(FakeTier tier, StampJournal.Forcer forcer, TimeSpan bound) {
        var store = GlobalBlockStore.globalBlockStore(Partition.partition(7).unwrap(),
                                                      dir.resolve("journal"),
                                                      tier,
                                                      bound,
                                                      forcer)
                                    .unwrap();

        return GlobalHolder.globalHolder(A, view(1, 1, Set.of(A, B, C)), store).unwrap();
    }

    @Test
    void lateTierWrite_takesTheHolderDown_untilARestartReplaysTheDisk() {
        var late = Promise.<Unit> promise();
        var tier = fakeTier().whenPut((_, _) -> late);
        var holder = latePutHolderOver(tier);

        assertThat(refusal(holder.applyStorageMutation(putOf("x", 1, 1)))).isInstanceOf(OutcomeUnknown.class);
        succeeded(tier.applyPut(block("x"), bytes("x")).await());
        late.resolve(Result.success(unit()));

        assertThat(holder.isUp()).isFalse();
        assertRefused(holder.applyStorageMutation(putOf("y", 1, 1)), HOLDER_DOWN);
        succeeded(holder.restart());
        assertThat(holder.isUp()).isTrue();
        assertThat(holder.state().live()).as("the PUT record was never appended").isEmpty();
    }

    @Test
    void lateTierWrite_fromAVirtualThread_isOutcomeUnknownAndAwaitsReplay() {
        var late = Promise.<Unit> promise();
        var tier = fakeTier().whenPut((_, _) -> late);
        var holder = latePutHolderOver(tier);

        var outcome = Promise.promise(() -> holder.applyStorageMutation(putOf("x", 1, 1))).await();
        late.resolve(Result.success(unit()));

        assertThat(refusal(outcome)).isInstanceOf(OutcomeUnknown.class);
        assertThat(holder.isUp()).isFalse();
        assertRefused(holder.applyStorageMutation(putOf("y", 1, 1)), HOLDER_DOWN);
    }

    /// The other half of C-D9-PORT-1 failing input (1): after replay, the holder state equals the disk. The disk is the
    /// journal (C-D9-LAYOUT-1): the late file has no entry, so it is an orphan and the block is not live (D9b map section 2).
    @Test
    void replayEqualsDisk() {
        var late = Promise.<Unit> promise();
        var tier = fakeTier().whenPut((_, _) -> late);
        var holder = latePutHolderOver(tier);

        assertThat(refusal(holder.applyStorageMutation(putOf("x", 1, 1)))).isInstanceOf(OutcomeUnknown.class);
        succeeded(tier.applyPut(block("x"), bytes("x")).await());
        late.resolve(Result.success(unit()));
        succeeded(holder.restart());

        assertThat(holder.isUp()).isTrue();
        assertThat(holder.state().live()).isEmpty();
        assertThat(holder.state()).isEqualTo(holderOver(tier).state());
    }

    @Test
    void tierFailureOnANonAtomicOperation_takesTheHolderDown() {
        var tier = fakeTier().whenPut((_, _) -> Causes.cause("directory force failed after the rename").promise());
        var holder = holderOver(tier);

        assertThat(refusal(holder.applyStorageMutation(putOf("x", 1, 1)))).isInstanceOf(OutcomeUnknown.class);
        assertThat(holder.isUp()).isFalse();
        assertRefused(holder.applyStorageMutation(putOf("y", 1, 1)), HOLDER_DOWN);
    }

    @Test
    void tierFailureOnAnAtomicOperation_commitsNothingAndLeavesTheHolderUp() {
        var full = new StorageError.TierFull(TierLevel.LOCAL_DISK, 1, 1);
        var tier = fakeTier();

        tier.whenPut((id, content) -> id.equals(block("x"))
                                      ? full.promise()
                                      : tier.applyPut(id, content));

        var holder = holderOver(tier);

        assertThat(refusal(holder.applyStorageMutation(putOf("x", 1, 1)))).isInstanceOf(StoreFailed.class);
        assertThat(holder.isUp()).isTrue();
        assertThat(holder.state().live()).isEmpty();
        succeeded(holder.applyStorageMutation(putOf("y", 1, 1)));
        assertThat(holder.state().live().keySet()).isEqualTo(Set.of(block("y")));
    }

    /// C-D9-PORT-1, C-D9B-2: the disk guard's `StorageFull` is atomic as well; the holder stays up and a retry after space
    /// frees succeeds.
    @Test
    void storageFullOnAPut_commitsNothingAndLeavesTheHolderUp_andARetrySucceeds() {
        var full = new StorageError.StorageFull(1, 1, 1);
        var refusing = new AtomicBoolean(true);
        var tier = fakeTier();

        tier.whenPut((id, content) -> refusing.get() && id.equals(block("x"))
                                      ? full.promise()
                                      : tier.applyPut(id, content));

        var holder = holderOver(tier);

        assertThat(refusal(holder.applyStorageMutation(putOf("x", 1, 1)))).isInstanceOf(StoreFailed.class);
        assertThat(holder.isUp()).isTrue();
        assertThat(holder.state().live()).isEmpty();

        refusing.set(false);
        succeeded(holder.applyStorageMutation(putOf("x", 1, 1)));
        assertThat(holder.state().live().keySet()).isEqualTo(Set.of(block("x")));
    }

    // --- the invariant: an unknown outcome of ANY store call, in ANY region, takes the holder down

    @Test
    void repair_withAnUnknownPut_takesTheHolderDown() {
        var puts = new AtomicInteger();
        var tier = fakeTier().whenPut((_, _) -> {
            puts.incrementAndGet();
            return Causes.cause("directory force failed after the rename").promise();
        });
        var holder = holderOver(tier);

        var cause = refusal(holder.applyStorageMutation(digestFrom(B, 1, 0, liveOf("x", 1))));

        assertThat(puts.get()).as("the repair reached the store put").isEqualTo(1);
        assertThat(holder.isUp()).as("repair put of unknown outcome left the holder UP; cause: " + cause.message()).isFalse();
        assertRefused(holder.applyStorageMutation(putOf("y", 1, 1)), HOLDER_DOWN);
    }

    @Test
    void repair_withAnAtomicPutFailure_leavesTheHolderUp() {
        var tier = fakeTier().whenPut((_, _) -> new StorageError.TierFull(TierLevel.LOCAL_DISK, 1, 1).promise());
        var holder = holderOver(tier);

        refusal(holder.applyStorageMutation(digestFrom(B, 1, 0, liveOf("x", 1))));

        assertThat(holder.isUp()).isTrue();
        assertThat(holder.state().live()).isEmpty();
    }

    /// The undo's DROP record is the journal step, so its unknown outcome takes the holder down: forces 1 and 2 are the
    /// genesis VIEW and x's PUT, force 3 is x's DROP.
    @Test
    void repair_withAnUnknownDropRecordWhileUndoing_takesTheHolderDown() {
        var forces = new AtomicInteger();
        StampJournal.Forcer forcer = channel -> forces.incrementAndGet() == 3
                                                ? Causes.cause("force of the DROP failed").result()
                                                : StampJournal.forcing().apply(channel);
        var tier = fakeTier();

        tier.whenPut((id, content) -> id.equals(block("y"))
                                      ? new StorageError.TierFull(TierLevel.LOCAL_DISK, 1, 1).promise()
                                      : tier.applyPut(id, content));
        var holder = holderOver(tier, forcer);

        var cause = refusal(holder.applyStorageMutation(digestFrom(B, 1, 0, liveOfXY())));

        assertThat(forces.get()).as("the undo reached the DROP record").isEqualTo(3);
        assertThat(holder.isUp()).as("undo DROP of unknown outcome left the holder UP; cause: " + cause.message()).isFalse();
        assertRefused(holder.applyStorageMutation(putOf("w", 1, 1)), HOLDER_DOWN);
    }

    // --- C-D9B-UNLINK: a timed-out unlink is an unknown outcome (the tier may unlink a later re-put of the same block), so
    // the holder awaits replay before the region returns; an explicit unlink failure leaves an orphan and the holder up.

    /// C-D9B-UNLINK (ii): the DELETE is forced, its unlink answers after the timeout; the re-put is refused until replay.
    @Test
    void delete_whoseUnlinkTimesOut_takesTheHolderDown_andARePutIsRefusedUntilReplay() {
        var late = Promise.<Unit> promise();
        var tier = fakeTier();
        var holder = holderOver(tier);

        succeeded(holder.applyStorageMutation(putOf("x", 1, 1)));
        tier.whenDelete(_ -> late);

        assertThat(refusal(holder.applyStorageMutation(deleteOf(1, "x", 1)))).isInstanceOf(OutcomeUnknown.class);
        assertThat(holder.isUp()).as("a timed-out unlink must not leave the holder up").isFalse();
        assertRefused(holder.applyStorageMutation(putOf("x", 1, 1)), HOLDER_DOWN);

        succeeded(tier.applyDelete(block("x")).await());
        late.resolve(Result.success(unit()));
        succeeded(holder.restart());

        assertThat(holder.isUp()).isTrue();
        assertThat(holder.state().live()).isEmpty();
        assertThat(holder.state().tombstone(block("x")).isPresent()).as("the forced DELETE replays").isTrue();
    }

    /// C-D9B-UNLINK (iii): the repair undo's DROP is forced, its unlink answers after the timeout; the holder awaits replay.
    @Test
    void repair_withALateUnlinkWhileUndoing_takesTheHolderDown_andARePutIsRefusedUntilReplay() {
        var late = Promise.<Unit> promise();
        var tier = fakeTier();

        tier.whenPut((id, content) -> id.equals(block("y"))
                                      ? new StorageError.TierFull(TierLevel.LOCAL_DISK, 1, 1).promise()
                                      : tier.applyPut(id, content));
        tier.whenDelete(_ -> late);
        var holder = holderOver(tier);

        refusal(holder.applyStorageMutation(digestFrom(B, 1, 0, liveOfXY())));

        assertThat(holder.isUp()).as("a timed-out undo unlink must not leave the holder up").isFalse();
        assertRefused(holder.applyStorageMutation(putOf("x", 1, 1)), HOLDER_DOWN);

        succeeded(tier.applyDelete(block("x")).await());
        late.resolve(Result.success(unit()));
        succeeded(holder.restart());

        assertThat(holder.isUp()).isTrue();
        assertThat(holder.state().live()).as("the forced DROP replays").isEmpty();
    }

    /// C-D9B-UNLINK (iv), control: an explicit unlink failure after the forced DELETE leaves an orphan, not a down holder.
    @Test
    void delete_whoseUnlinkFailsExplicitly_leavesTheHolderUp_andTheOrphanNotLive() {
        var tier = fakeTier();
        var holder = holderOver(tier);

        succeeded(holder.applyStorageMutation(putOf("x", 1, 1)));
        tier.whenDelete(_ -> new FileError.DeleteFailed(Path.of("x"), "unlink failed").promise());

        succeeded(holder.applyStorageMutation(deleteOf(1, "x", 1)));

        assertThat(holder.isUp()).isTrue();
        assertThat(holder.state().live()).isEmpty();
        assertThat(tier.holds(block("x")).await().unwrap()).as("x's file is an orphan").isTrue();
        assertThat(holderOver(tier).state().live()).as("the orphan is not live after a reopen").isEmpty();
        succeeded(holder.applyStorageMutation(putOf("w", 1, 1)));
    }

    /// C-D9B-UNLINK (iv), control for the undo: an explicit unlink failure leaves the holder up and the orphan not live.
    @Test
    void repair_withAnExplicitUnlinkFailureWhileUndoing_leavesTheHolderUp_andTheOrphanNotLive() {
        var tier = fakeTier();

        tier.whenPut((id, content) -> id.equals(block("y"))
                                      ? new StorageError.TierFull(TierLevel.LOCAL_DISK, 1, 1).promise()
                                      : tier.applyPut(id, content));
        tier.whenDelete(_ -> new FileError.DeleteFailed(Path.of("x"), "unlink failed").promise());
        var holder = holderOver(tier);

        assertThat(refusal(holder.applyStorageMutation(digestFrom(B, 1, 0, liveOfXY()))).message()).contains("tier full");

        assertThat(holder.isUp()).isTrue();
        assertThat(holder.state().live()).isEmpty();
        assertThat(tier.holds(block("x")).await().unwrap()).as("x's file is an orphan").isTrue();
        assertThat(holderOver(tier).state().live()).as("the DROP is in the journal").isEmpty();
    }

    // --- C-D9B-UNLINK.am1: restart replays only after the old store's in-flight tier calls settled; when one does not
    // settle within the restart bound, restart is refused as retryable and the holder stays awaiting replay.

    /// The undo's unlink times out and is still pending when restart runs; it lands within the restart bound, so the
    /// replay runs after it, and the re-put of the same block survives the late unlink.
    @Test
    void restart_whileATimedOutUnlinkIsPending_replaysAfterIt_andTheRePutSurvivesTheLateUnlink() {
        var landing = Promise.<Unit> promise();
        var tier = undoTier().whenDelete(_ -> landing);
        var holder = holderOver(tier);

        refusal(holder.applyStorageMutation(digestFrom(B, 1, 0, liveOfXY())));
        assertThat(holder.isUp()).isFalse();
        SharedScheduler.schedule(() -> landed(tier, landing), timeSpan(150).millis());

        var restarted = holder.restart();
        var rePut = holder.applyStorageMutation(putOf("x", 1, 1));

        landing.await();

        assertThat(restarted.isSuccess()).as("restart, got " + restarted).isTrue();
        assertThat(rePut.isSuccess()).as("re-put, got " + rePut).isTrue();
        assertThat(holder.state().live()).containsKey(block("x"));
        assertThat(tier.holds(block("x")).await().unwrap()).as("the late unlink removed the re-put's file").isTrue();
    }

    /// Control: the pending unlink never settles within the restart bound, so restart is refused as retryable, the holder
    /// stays awaiting replay, and a restart after the unlink settled replays.
    @Test
    void restart_whileAnUnlinkNeverSettles_isRefusedAsRetryable_andTheHolderStaysAwaitingReplay() {
        var landing = Promise.<Unit> promise();
        var tier = undoTier().whenDelete(_ -> landing);
        var holder = holderOver(tier);

        refusal(holder.applyStorageMutation(digestFrom(B, 1, 0, liveOfXY())));

        var refused = refusal(holder.restart());

        assertThat(refused.isTransient()).as("a restart refused for in-flight I/O is retryable, got " + refused.message())
                                         .isTrue();
        assertThat(holder.isUp()).isFalse();
        assertRefused(holder.applyStorageMutation(putOf("x", 1, 1)), HOLDER_DOWN);

        succeeded(tier.applyDelete(block("x")).await());
        landing.resolve(Result.success(unit()));
        succeeded(holder.restart());
        succeeded(holder.applyStorageMutation(putOf("x", 1, 1)));

        assertThat(tier.holds(block("x")).await().unwrap()).isTrue();
    }

    // --- C-D9B-UNLINK.am2: a tier call's failure is known only when it is on the tier contract's list; every other
    // failure (interrupt, cancellation, timeout, executor rejection, any unlisted exception) is unknown.

    /// The tier call raises the interrupt on the calling thread and never answers: the store's await ends by interrupt.
    private static Promise<Unit> interruptedThen(Promise<Unit> pending) {
        Thread.currentThread().interrupt();

        return pending;
    }

    private static Promise<Unit> unlinkOfX(FakeTier tier, BlockId id, Promise<Unit> pending) {
        return id.equals(block("x"))
               ? interruptedThen(pending)
               : tier.applyDelete(id);
    }

    private Result<GlobalHolder> bootOver(FakeTier tier) {
        return GlobalBlockStore.globalBlockStore(Partition.partition(7).unwrap(),
                                                 dir.resolve("journal"),
                                                 tier,
                                                 CALL_TIMEOUT,
                                                 StampJournal.forcing())
                               .flatMap(store -> GlobalHolder.globalHolder(A, view(1, 1, Set.of(A, B, C)), store));
    }

    /// v4193a: the undo's unlink wait is interrupted; the tier never answered, so the holder must not stay up.
    @Test
    void repair_withAnInterruptedUnlinkWhileUndoing_takesTheHolderDown() {
        var pending = Promise.<Unit> promise();
        var tier = undoTier();

        tier.whenDelete(id -> unlinkOfX(tier, id, pending));
        var holder = holderOver(tier);

        refusal(holder.applyStorageMutation(digestFrom(B, 1, 0, liveOfXY())));
        Thread.interrupted();

        var upAfterUndo = holder.isUp();
        var rePut = holder.applyStorageMutation(putOf("x", 1, 1));

        succeeded(tier.applyDelete(block("x")).await());
        pending.resolve(Result.success(unit()));

        assertThat(upAfterUndo).as("holder UP after an interrupted undo unlink; re-put " + rePut).isFalse();
        assertRefused(rePut, HOLDER_DOWN);
    }

    /// v4193a: a covering DELETE's unlink wait is interrupted; the holder must not stay up.
    @Test
    void delete_withAnInterruptedUnlink_takesTheHolderDown() {
        var pending = Promise.<Unit> promise();
        var tier = fakeTier();
        var holder = holderOver(tier);

        succeeded(holder.applyStorageMutation(putOf("x", 1, 1)));
        tier.whenDelete(_ -> interruptedThen(pending));

        var outcome = holder.applyStorageMutation(deleteOf(1, "x", 1));

        Thread.interrupted();

        assertThat(holder.isUp()).as("holder UP after an interrupted unlink wait; delete returned " + outcome).isFalse();
        assertThat(refusal(outcome)).isInstanceOf(OutcomeUnknown.class);
    }

    /// v4193a, the full C-D9B-UNLINK.am2 failing input: an interrupted unlink, a re-put of the same block, the late unlink
    /// lands, then boot. The re-put must be refused until replay, so boot finds no entry without its file.
    @Test
    void delete_withAnInterruptedUnlink_refusesTheRePut_soBootAfterTheLateUnlinkIsClean() {
        var pending = Promise.<Unit> promise();
        var tier = fakeTier();
        var holder = holderOver(tier);

        succeeded(holder.applyStorageMutation(putOf("x", 1, 1)));
        tier.whenDelete(_ -> interruptedThen(pending));

        var deleted = holder.applyStorageMutation(deleteOf(1, "x", 1));

        Thread.interrupted();
        tier.whenDelete(tier::applyDelete);

        var rePut = holder.applyStorageMutation(putOf("x", 1, 2));

        succeeded(tier.applyDelete(block("x")).await());
        pending.resolve(Result.success(unit()));

        assertThat(rePut.isFailure()).as("re-put accepted after an interrupted unlink: delete " + deleted + ", re-put " + rePut)
                                     .isTrue();
        assertThat(bootOver(tier).isSuccess()).as("boot after the late unlink").isTrue();
    }

    /// F2 (v4193d p4): a tier put that throws on the calling thread is an unknown outcome, not a throw to the caller: the
    /// holder awaits replay and refuses a put, the store's marker is released, so restart quiesces, replays and comes UP.
    @Test
    void put_whoseTierCallThrowsSynchronously_awaitsReplay_andRestartComesUp() {
        var tier = fakeTier();
        var holder = holderOver(tier);

        tier.whenPut(GlobalHolderUnknownOutcomeTest::thrownOnTheCallingThread);

        assertThat(refusal(holder.applyStorageMutation(putOf("x", 1, 1)))).isInstanceOf(OutcomeUnknown.class);
        assertRefused(holder.applyStorageMutation(putOf("y", 1, 1)), HOLDER_DOWN);

        tier.whenPut(tier::applyPut);
        succeeded(holder.restart());

        assertThat(holder.isUp()).as("restart quiesced the store and replayed").isTrue();
        succeeded(holder.applyStorageMutation(putOf("y", 1, 1)));
    }

    private static Promise<Unit> thrownOnTheCallingThread(BlockId id, byte[] payload) {
        throw new IllegalStateException("thrown before a promise for " + id);
    }

    /// A cancelled unlink is not on the list: unknown.
    @Test
    void delete_whoseUnlinkIsCancelled_takesTheHolderDown() {
        var tier = fakeTier();
        var holder = holderOver(tier);

        succeeded(holder.applyStorageMutation(putOf("x", 1, 1)));
        tier.whenDelete(_ -> Promise.<Unit> promise().cancel());

        assertThat(refusal(holder.applyStorageMutation(deleteOf(1, "x", 1)))).isInstanceOf(OutcomeUnknown.class);
        assertThat(holder.isUp()).isFalse();
    }

    /// An executor rejection, like any exception the tier contract does not list, is unknown.
    @Test
    void delete_whoseUnlinkFailsWithAnUnlistedException_takesTheHolderDown() {
        var tier = fakeTier();
        var holder = holderOver(tier);

        succeeded(holder.applyStorageMutation(putOf("x", 1, 1)));
        tier.whenDelete(_ -> Causes.fromThrowable(new RejectedExecutionException("executor shut down")).<Unit> promise());

        assertThat(refusal(holder.applyStorageMutation(deleteOf(1, "x", 1)))).isInstanceOf(OutcomeUnknown.class);
        assertThat(holder.isUp()).isFalse();
    }

    /// A tier whose put of y is refused for capacity, so a repair adopting x and y undoes x.
    private static FakeTier undoTier() {
        var tier = fakeTier();

        return tier.whenPut((id, content) -> id.equals(block("y"))
                                             ? new StorageError.TierFull(TierLevel.LOCAL_DISK, 1, 1).promise()
                                             : tier.applyPut(id, content));
    }

    /// The late unlink: the tier really removes x's file, then answers the store's call. Scheduled on purpose: the unlink
    /// lands at a time inside the restart bound, whatever the restart is doing then.
    @Contract
    private static void landed(FakeTier tier, Promise<Unit> landing) {
        tier.applyDelete(block("x")).await();
        landing.resolve(Result.success(unit()));
    }

    private static Map<BlockId, LiveBlock> liveOfXY() {
        var live = new HashMap<>(liveOf("x", 1));

        live.putAll(liveOf("y", 1));

        return live;
    }
}
