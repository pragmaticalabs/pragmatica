// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.dht.holder;

import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.pragmatica.dht.Partition;
import org.pragmatica.dht.holder.Digest.LiveBlock;
import org.pragmatica.dht.holder.HolderError.OutcomeUnknown;
import org.pragmatica.dht.holder.HolderError.StoreFailed;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.io.TimeSpan;
import org.pragmatica.lang.utils.Causes;
import org.pragmatica.storage.BlockId;
import org.pragmatica.storage.StorageError;
import org.pragmatica.storage.TierLevel;

import static org.assertj.core.api.Assertions.assertThat;
import static org.pragmatica.dht.holder.FakeTier.fakeTier;
import static org.pragmatica.dht.holder.HolderError.General.HOLDER_DOWN;
import static org.pragmatica.dht.holder.HolderFixtures.A;
import static org.pragmatica.dht.holder.HolderFixtures.B;
import static org.pragmatica.dht.holder.HolderFixtures.C;
import static org.pragmatica.dht.holder.HolderFixtures.assertRefused;
import static org.pragmatica.dht.holder.HolderFixtures.block;
import static org.pragmatica.dht.holder.HolderFixtures.bytes;
import static org.pragmatica.dht.holder.HolderFixtures.digestFrom;
import static org.pragmatica.dht.holder.HolderFixtures.liveOf;
import static org.pragmatica.dht.holder.HolderFixtures.onVirtualThread;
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
    private static final TimeSpan CALL_TIMEOUT = timeSpan(300).millis();

    @TempDir
    Path dir;

    private GlobalHolder holderOver(FakeTier tier) {
        return holderOver(tier, StampJournal.forcing());
    }

    private GlobalHolder holderOver(FakeTier tier, StampJournal.Forcer forcer) {
        var store = GlobalBlockStore.globalBlockStore(Partition.partition(7).unwrap(),
                                                      dir.resolve("journal"),
                                                      tier,
                                                      CALL_TIMEOUT,
                                                      forcer)
                                    .unwrap();

        return GlobalHolder.globalHolder(A, view(1, 1, Set.of(A, B, C)), store).unwrap();
    }

    @Test
    void lateTierWrite_takesTheHolderDown_untilARestartReplaysTheDisk() {
        var late = Promise.<Unit> promise();
        var tier = fakeTier().whenPut((_, _) -> late);
        var holder = holderOver(tier);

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
        var holder = holderOver(tier);

        var outcome = onVirtualThread(() -> holder.applyStorageMutation(putOf("x", 1, 1)));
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
        var holder = holderOver(tier);

        holder.applyStorageMutation(putOf("x", 1, 1));
        succeeded(tier.applyPut(block("x"), bytes("x")).await());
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

    /// Journal-first drop (#4188): the undo's unlink is best-effort after the forced DROP, so a late unlink is absorbed,
    /// the holder stays up and the file is an orphan with no entry.
    @Test
    void repair_withALateUnlinkWhileUndoing_leavesTheHolderUp_andTheFileAnOrphan() {
        var unlinks = new AtomicInteger();
        var tier = fakeTier();

        tier.whenPut((id, content) -> id.equals(block("y"))
                                      ? new StorageError.TierFull(TierLevel.LOCAL_DISK, 1, 1).promise()
                                      : tier.applyPut(id, content));
        tier.whenDelete(_ -> {
            unlinks.incrementAndGet();
            return Promise.<Unit> promise();
        });
        var holder = holderOver(tier);

        assertThat(refusal(holder.applyStorageMutation(digestFrom(B, 1, 0, liveOfXY())))).isInstanceOf(StoreFailed.class);

        assertThat(unlinks.get()).as("the undo reached the unlink").isGreaterThan(0);
        assertThat(holder.isUp()).isTrue();
        assertThat(holder.state().live()).isEmpty();
        assertThat(tier.holds(block("x")).await().unwrap()).as("x's file is an orphan").isTrue();
        assertThat(holderOver(tier).state().live()).as("the DROP is in the journal").isEmpty();
    }

    private static Map<BlockId, LiveBlock> liveOfXY() {
        var live = new HashMap<>(liveOf("x", 1));

        live.putAll(liveOf("y", 1));

        return live;
    }
}
