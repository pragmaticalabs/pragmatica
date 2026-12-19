// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.dht.holder;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.pragmatica.dht.api.RingViewError.StaleView;
import org.pragmatica.dht.holder.HolderError.CollectNotEnabled;
import org.pragmatica.dht.holder.HolderError.ContentHashMismatch;
import org.pragmatica.dht.holder.HolderError.DeleteOutOfOrder;
import org.pragmatica.dht.holder.HolderError.DigestRefused;
import org.pragmatica.dht.holder.HolderError.IncarnationNotClosable;
import org.pragmatica.dht.holder.HolderError.NotInWriteView;
import org.pragmatica.dht.holder.HolderError.PutStaleGcEpoch;
import org.pragmatica.dht.holder.HolderError.RepairChangedNothing;
import org.pragmatica.dht.holder.HolderError.WrongEpoch;
import org.pragmatica.dht.holder.HolderError.WrongRing;
import org.pragmatica.dht.holder.HolderFixtures.Node;
import org.pragmatica.dht.holder.StorageOutcome.Collected;
import org.pragmatica.dht.holder.StorageOutcome.DeleteApplied;
import org.pragmatica.dht.holder.StorageOutcome.IncarnationCrossed;
import org.pragmatica.dht.holder.StorageOutcome.PutAck;
import org.pragmatica.dht.holder.StorageOutcome.Repaired;
import org.pragmatica.lang.Unit;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.pragmatica.dht.api.CommunityId.communityId;
import static org.pragmatica.dht.api.DelSeq.delSeq;
import static org.pragmatica.dht.api.RingId.Community.community;
import static org.pragmatica.dht.api.RingView.ringView;
import static org.pragmatica.dht.holder.HolderError.General.HOLDER_DOWN;
import static org.pragmatica.dht.holder.HolderError.General.HOLDER_UP;
import static org.pragmatica.dht.holder.HolderFixtures.A;
import static org.pragmatica.dht.holder.HolderFixtures.B;
import static org.pragmatica.dht.holder.HolderFixtures.C;
import static org.pragmatica.dht.holder.HolderFixtures.D;
import static org.pragmatica.dht.holder.HolderFixtures.assertRefused;
import static org.pragmatica.dht.holder.HolderFixtures.block;
import static org.pragmatica.dht.holder.HolderFixtures.bytes;
import static org.pragmatica.dht.holder.HolderFixtures.deleteOf;
import static org.pragmatica.dht.holder.HolderFixtures.digestFrom;
import static org.pragmatica.dht.holder.HolderFixtures.ds;
import static org.pragmatica.dht.holder.HolderFixtures.gs;
import static org.pragmatica.dht.holder.HolderFixtures.liveOf;
import static org.pragmatica.dht.holder.HolderFixtures.putOf;
import static org.pragmatica.dht.holder.HolderFixtures.rv;
import static org.pragmatica.dht.holder.HolderFixtures.succeeded;
import static org.pragmatica.dht.holder.HolderFixtures.view;
import static org.pragmatica.dht.holder.StorageMutation.Collect.collect;
import static org.pragmatica.dht.holder.StorageMutation.IncarnationClose.incarnationClose;
import static org.pragmatica.dht.holder.StorageMutation.Put.put;

/// One test per guard conjunct of the model's nine `Holder*` actions (DhtDataPlane.tla); the table mapping each conjunct
/// to its test is oss `s58/facts-d4hold1.md`. The holder is A; the genesis write view is {A, B, C} unless a test says
/// otherwise.
class GlobalHolderTest {
    private static final Set<org.pragmatica.consensus.NodeId> ABC = Set.of(A, B, C);

    private static Node holderA(long gcEpoch) {
        return Node.node(A, view(1, gcEpoch, ABC));
    }

    /// B and C report applied prefix `(1, delIdx)` through digests that carry no blocks.
    private static Unit peersReport(Node node, long ringEpoch, long delIdx) {
        succeeded(node.apply(digestFrom(B, ringEpoch, delIdx, Map.of())));
        succeeded(node.apply(digestFrom(C, ringEpoch, delIdx, Map.of())));

        return Unit.unit();
    }

    // --- HolderReceivePut

    @Test
    void receivePut_storesAndAcksAtEffectiveStamp_whenFresh() {
        var a = holderA(2);

        var ack = (PutAck) succeeded(a.apply(putOf("x", 1, 1)));

        assertThat(ack.effStamp()).isEqualTo(gs(2));
        assertThat(ack.reqGcStamp()).isEqualTo(gs(1));
        assertThat(a.state().liveStamp(block("x")).unwrap()).isEqualTo(gs(2));
        assertThat(a.store().stored(block("x")).unwrap().stamp()).isEqualTo(gs(2));
        assertThat(a.store().stored(block("x")).unwrap().payload()).isEqualTo(bytes("x"));
    }

    /// D-I8 (DP:375): Put(blockId = sha256("a"), bytes = "b") stores nothing and acks nothing.
    @Test
    void receivePut_storesNothingAndAcksNothing_whenPayloadDoesNotHashToBlockId() {
        var a = holderA(1);

        assertRefused(a.apply(put(rv(1), gs(1), block("a"), bytes("b"))), ContentHashMismatch.class);
        assertThat(a.state().live()).isEmpty();
        assertThat(a.store().blocks()).isEmpty();
    }

    /// D-I2b (DP:377): a put whose effective stamp is at or below the collected stamp is stale. Reached through a view
    /// of a higher ring version at a lower sweep, which the D-I9 fence accepts.
    @Test
    void receivePut_answersPutStaleGcEpoch_whenEffectiveStampAtOrBelowCollectedGcStamp() {
        var a = holderA(2);

        succeeded(a.apply(deleteOf(1, "x", 1)));
        peersReport(a, 1, 1);
        succeeded(a.apply(collect(ds(1))));
        succeeded(a.holder().applyRingView(view(2, 1, ABC)));

        assertThat(a.state().collectedGcStamp().unwrap()).isEqualTo(gs(1));
        assertThat(a.state().tombstones()).isEmpty();
        assertRefused(a.apply(putOf("y", 2, 1)), PutStaleGcEpoch.class);
        assertThat(a.holdsLive("y")).isFalse();
    }

    /// D-I2b (DP:378): a put whose effective stamp is at or below the block's tombstone is stale.
    @Test
    void receivePut_answersPutStaleGcEpoch_whenEffectiveStampAtOrBelowTombstoneStamp() {
        var a = holderA(1);

        succeeded(a.apply(deleteOf(1, "x", 1)));

        assertThat(a.state().collectedGcStamp().isEmpty()).isTrue();
        assertRefused(a.apply(putOf("x", 1, 1)), PutStaleGcEpoch.class);
        assertThat(a.holdsLive("x")).isFalse();
    }

    /// D-I2b, D2-N1 (DP:386-394): AlreadyPresent with effStamp > stored leaves stored = effStamp before the ack.
    @Test
    void receivePut_bumpsStoredStampBeforeAck_whenAlreadyPresentAtLowerStamp() {
        var a = holderA(1);

        succeeded(a.apply(putOf("x", 1, 1)));
        succeeded(a.holder().applyRingView(view(1, 2, ABC)));

        var ack = (PutAck) succeeded(a.apply(putOf("x", 1, 1)));

        assertThat(ack.effStamp()).isEqualTo(gs(2));
        assertThat(a.state().liveStamp(block("x")).unwrap()).isEqualTo(gs(2));
        assertThat(a.store().stored(block("x")).unwrap().stamp()).isEqualTo(gs(2));
    }

    @Test
    void receivePut_keepsStoredStamp_whenAlreadyPresentAtHigherStamp() {
        var a = holderA(1);

        succeeded(a.apply(putOf("x", 1, 3)));

        var ack = (PutAck) succeeded(a.apply(putOf("x", 1, 1)));

        assertThat(ack.effStamp()).isEqualTo(gs(1));
        assertThat(a.state().liveStamp(block("x")).unwrap()).isEqualTo(gs(3));
        assertThat(a.store().stored(block("x")).unwrap().stamp()).isEqualTo(gs(3));
    }

    /// D-I4 (DP:373): a put at another ring version answers WrongEpoch(localView) and never stores.
    @Test
    void receivePut_answersWrongEpochAndStoresNothing_whenRingVersionDiffers() {
        var a = holderA(1);

        var refusal = HolderFixtures.refusal(a.apply(putOf("x", 2, 1)));

        assertThat(refusal).isInstanceOf(WrongEpoch.class);
        assertThat(((WrongEpoch) refusal).localView()).isEqualTo(view(1, 1, ABC));
        assertThat(a.holdsLive("x")).isFalse();
    }

    /// D-I4 (DP:374): a holder outside its own write view answers WrongEpoch(localView) and never stores.
    @Test
    void receivePut_answersWrongEpochAndStoresNothing_whenSelfNotInWriteView() {
        var a = Node.node(A, view(1, 1, Set.of(B, C, D)));

        assertRefused(a.apply(putOf("x", 1, 1)), WrongEpoch.class);
        assertThat(a.holdsLive("x")).isFalse();
    }

    // --- HolderApplyDelete

    /// D-I2b (DP:410): Delete(inc=1, idx=3) after applied (1,1) is not applied.
    @Test
    void applyDelete_isNotApplied_whenItLeavesAGap() {
        var a = holderA(1);

        succeeded(a.apply(putOf("y", 1, 1)));
        succeeded(a.apply(deleteOf(1, "x", 1)));

        assertRefused(a.apply(deleteOf(3, "y", 1)), DeleteOutOfOrder.class);
        assertThat(a.state().appliedDelPrefix()).isEqualTo(ds(1));
        assertThat(a.holdsLive("y")).isTrue();
        assertThat(a.state().tombstone(block("y")).isEmpty()).isTrue();
    }

    @Test
    void applyDelete_isNotApplied_whenIncarnationDiffers() {
        var a = holderA(1);

        assertRefused(a.apply(StorageMutation.Delete.delete(delSeq(2, 1), block("x"), gs(1))), DeleteOutOfOrder.class);
        assertThat(a.state().appliedDelPrefix()).isEqualTo(ds(0));
    }

    @Test
    void applyDelete_dropsLiveBlockAndRecordsTombstone_whenNextInOrder() {
        var a = holderA(1);

        succeeded(a.apply(putOf("x", 1, 1)));

        assertThat(succeeded(a.apply(deleteOf(1, "x", 1)))).isEqualTo(DeleteApplied.deleteApplied(ds(1)));
        assertThat(a.holdsLive("x")).isFalse();
        assertThat(a.state().tombstone(block("x")).unwrap()).isEqualTo(Tombstone.tombstone(ds(1), gs(1)));
        assertThat(a.state().appliedDelPrefix()).isEqualTo(ds(1));
        assertThat(a.state().peerPrefix(A)).isEqualTo(ds(1));
        assertThat(a.state().delLogStamps()).containsExactly(gs(1));
    }

    @Test
    void applyDelete_keepsLiveBlock_whenStoredStampAboveDeleteStamp() {
        var a = holderA(3);

        succeeded(a.apply(putOf("x", 1, 3)));
        succeeded(a.apply(deleteOf(1, "x", 2)));

        assertThat(a.state().liveStamp(block("x")).unwrap()).isEqualTo(gs(3));
        assertThat(a.store().stored(block("x")).isPresent()).isTrue();
        assertThat(a.state().tombstone(block("x")).unwrap()).isEqualTo(Tombstone.tombstone(ds(1), gs(2)));
    }

    @Test
    void applyDelete_keepsNewerTombstone_whenDeleteStampIsLower() {
        var a = holderA(1);

        succeeded(a.apply(deleteOf(1, "x", 3)));
        succeeded(a.apply(deleteOf(2, "x", 2)));

        assertThat(a.state().tombstone(block("x")).unwrap()).isEqualTo(Tombstone.tombstone(ds(1), gs(3)));
        assertThat(a.state().appliedDelPrefix()).isEqualTo(ds(2));
    }

    // --- HolderApplyIncarnationClose

    /// D-I2b (DP:359): IncarnationClose(1, last=2) at applied (1,1) is not crossed.
    @Test
    void applyIncarnationClose_isNotCrossed_whenAppliedIndexBelowLast() {
        var a = holderA(1);

        succeeded(a.apply(deleteOf(1, "x", 1)));

        assertRefused(a.apply(incarnationClose(1, 2, 2)), IncarnationNotClosable.class);
        assertThat(a.state().appliedDelPrefix()).isEqualTo(ds(1));
    }

    /// D4-N1 (DP:359): crossing is at appliedIdx >= lastIdx, never == only.
    @Test
    void applyIncarnationClose_crosses_whenAppliedIndexAboveLast() {
        var a = holderA(1);

        succeeded(a.apply(deleteOf(1, "x", 1)));
        succeeded(a.apply(deleteOf(2, "y", 1)));
        succeeded(a.apply(deleteOf(3, "z", 1)));

        assertThat(succeeded(a.apply(incarnationClose(1, 2, 2)))).isEqualTo(IncarnationCrossed.incarnationCrossed(2));
        assertThat(a.state().appliedDelPrefix()).isEqualTo(delSeq(2, 0));
    }

    @Test
    void applyIncarnationClose_crosses_whenAppliedIndexEqualsLast() {
        var a = holderA(1);

        succeeded(a.apply(deleteOf(1, "x", 1)));
        succeeded(a.apply(deleteOf(2, "y", 1)));

        succeeded(a.apply(incarnationClose(1, 2, 2)));

        assertThat(a.state().appliedDelPrefix()).isEqualTo(delSeq(2, 0));
        assertThat(a.state().delLogStamps()).isEmpty();
        assertThat(a.state().peerPrefix(A)).isEqualTo(delSeq(2, 0));
        assertThat(succeeded(a.apply(StorageMutation.Delete.delete(delSeq(2, 1), block("z"), gs(1)))))
            .isEqualTo(DeleteApplied.deleteApplied(delSeq(2, 1)));
    }

    @Test
    void applyIncarnationClose_isNotCrossed_whenPrevIncDiffers() {
        var a = holderA(1);

        assertRefused(a.apply(incarnationClose(2, 0, 3)), IncarnationNotClosable.class);
        assertThat(a.state().appliedDelPrefix()).isEqualTo(ds(0));
    }

    // --- HolderApplyRingView

    @Test
    void applyRingView_isRefused_whenNotNewer() {
        var a = holderA(2);

        assertRefused(a.holder().applyRingView(view(1, 2, ABC)), StaleView.class);
        assertRefused(a.holder().applyRingView(view(1, 1, ABC)), StaleView.class);
        assertThat(a.state().view()).isEqualTo(view(1, 2, ABC));
    }

    @Test
    void applyRingView_adopts_whenSameVersionAndHigherGcStamp() {
        var a = holderA(1);

        succeeded(a.holder().applyRingView(view(1, 2, Set.of(A, B, D))));

        assertThat(a.state().ringVersion()).isEqualTo(rv(1));
        assertThat(a.state().currGcStamp()).isEqualTo(gs(2));
        assertThat(a.state().writeView()).containsExactlyInAnyOrder(A, B, D);
    }

    /// DP:345-349 moves the incarnation on a view only under the mutant MutSkipIncClose; the code never does.
    @Test
    void applyRingView_keepsAppliedIncarnation() {
        var a = holderA(1);

        succeeded(a.holder().applyRingView(ringView(org.pragmatica.dht.api.RingId.Global.global(), 2, 1, 1, 3, 2, ABC, ABC)));

        assertThat(a.state().ringVersion()).isEqualTo(org.pragmatica.dht.api.RingVersion.ringVersion(2, 1));
        assertThat(a.state().appliedDelPrefix()).isEqualTo(ds(0));
    }

    @Test
    void applyRingView_isRefused_whenOfAnotherRing() {
        var a = holderA(1);

        assertRefused(a.holder().applyRingView(ringView(community(communityId("c1")), 1, 2, 1, 3, 2, ABC, ABC)),
                      WrongRing.class);
        assertThat(a.state().view()).isEqualTo(view(1, 1, ABC));
    }

    // --- HolderSendDigest

    @Test
    void sendDigest_carriesAppliedPrefixAndLiveBlocks() {
        var a = holderA(1);

        succeeded(a.apply(putOf("x", 1, 1)));
        succeeded(a.apply(deleteOf(1, "y", 1)));

        var digest = succeeded(a.holder().sendDigest());

        assertThat(digest.from()).isEqualTo(A);
        assertThat(digest.ringVersion()).isEqualTo(rv(1));
        assertThat(digest.delSeq()).isEqualTo(ds(1));
        assertThat(digest.live()).containsOnlyKeys(block("x"));
        assertThat(digest.live().get(block("x")).stamp()).isEqualTo(gs(1));
        assertThat(digest.live().get(block("x")).payload()).isEqualTo(bytes("x"));
    }

    @Test
    void sendDigest_isRefused_whenSelfNotInWriteView() {
        var a = Node.node(A, view(1, 1, Set.of(B, C, D)));

        assertRefused(a.holder().sendDigest(), NotInWriteView.class);
    }

    // --- HolderApplyRepair

    /// D-I2b (DP:451): a digest whose sender prefix is below the local GC floor adopts nothing; the sender's prefix is
    /// still recorded. D joins after A collected to (1,1) and offers a block from prefix (1,0).
    @Test
    void applyRepair_adoptsNothing_whenSenderPrefixBelowLocalGcFloor() {
        var a = holderA(2);

        succeeded(a.apply(deleteOf(1, "x", 1)));
        peersReport(a, 1, 1);
        succeeded(a.apply(collect(ds(1))));
        succeeded(a.holder().applyRingView(view(2, 2, Set.of(A, B, C, D))));

        assertThat(a.state().gcFloor()).isEqualTo(ds(1));

        var repaired = (Repaired) succeeded(a.apply(digestFrom(D, 2, 0, liveOf("y", 1))));

        assertThat(repaired.adopted()).isEmpty();
        assertThat(a.state().peerPrefix(D)).isEqualTo(ds(0));
        assertThat(a.holdsLive("y")).isFalse();
    }

    @Test
    void applyRepair_adoptsMissingBlock_whenSenderPrefixAtOrAboveGcFloor() {
        var a = holderA(1);

        var repaired = (Repaired) succeeded(a.apply(digestFrom(B, 1, 0, liveOf("x", 1))));

        assertThat(repaired.adopted()).containsExactly(block("x"));
        assertThat(a.state().liveStamp(block("x")).unwrap()).isEqualTo(gs(1));
        assertThat(a.store().stored(block("x")).unwrap().payload()).isEqualTo(bytes("x"));
    }

    /// D-I8: every block a repair adopts is verified; a block whose payload does not hash to its id is not adopted.
    @Test
    void applyRepair_skipsBlock_whenPayloadDoesNotHash() {
        var a = holderA(1);

        var corrupt = Map.of(block("x"), Digest.LiveBlock.liveBlock(gs(1), bytes("y")));

        assertRefused(a.apply(digestFrom(B, 1, 0, corrupt)), RepairChangedNothing.class);
        assertThat(a.holdsLive("x")).isFalse();
        assertThat(a.store().blocks()).isEmpty();
    }

    @Test
    void applyRepair_skipsBlock_whenTombstoneAtOrAboveDigestStamp() {
        var a = holderA(1);

        succeeded(a.apply(deleteOf(1, "x", 2)));

        var repaired = (Repaired) succeeded(a.apply(digestFrom(B, 1, 1, liveOf("x", 2))));

        assertThat(repaired.adopted()).isEmpty();
        assertThat(repaired.peerPrefix()).isEqualTo(ds(1));
        assertThat(a.holdsLive("x")).isFalse();
    }

    @Test
    void applyRepair_isRefused_whenDigestIsOwn() {
        var a = holderA(1);

        assertRefused(a.apply(digestFrom(A, 1, 0, liveOf("x", 1))), DigestRefused.class);
        assertThat(a.holdsLive("x")).isFalse();
    }

    @Test
    void applyRepair_isRefused_whenSenderNotInWriteView() {
        var a = holderA(1);

        assertRefused(a.apply(digestFrom(D, 1, 0, liveOf("x", 1))), DigestRefused.class);
        assertThat(a.holdsLive("x")).isFalse();
    }

    @Test
    void applyRepair_isRefused_whenRingVersionDiffers() {
        var a = holderA(1);

        assertRefused(a.apply(digestFrom(B, 2, 0, liveOf("x", 1))), DigestRefused.class);
        assertThat(a.holdsLive("x")).isFalse();
    }

    @Test
    void applyRepair_isRefused_whenSelfNotInWriteView() {
        var a = Node.node(A, view(1, 1, Set.of(B, C, D)));

        assertRefused(a.apply(digestFrom(B, 1, 0, liveOf("x", 1))), NotInWriteView.class);
        assertThat(a.holdsLive("x")).isFalse();
    }

    @Test
    void applyRepair_isRefused_whenNothingChanges() {
        var a = holderA(1);

        assertRefused(a.apply(digestFrom(B, 1, 0, Map.of())), RepairChangedNothing.class);
    }

    // --- HolderCollectTombstones

    /// D-I2b, `unchecked` conjunct (dht.md:110, no model mutant covers it): Collect drops only tombstones <= T, never a
    /// live block.
    @Test
    void collectTombstones_dropsOnlyTombstonesAtOrBelowTarget_andNeverALiveBlock() {
        var a = holderA(3);

        succeeded(a.apply(putOf("live", 1, 1)));
        succeeded(a.apply(deleteOf(1, "x", 1)));
        succeeded(a.apply(deleteOf(2, "y", 2)));
        peersReport(a, 1, 2);

        assertThat(succeeded(a.apply(collect(ds(1))))).isEqualTo(Collected.collected(ds(1)));
        assertThat(a.state().tombstone(block("x")).isEmpty()).isTrue();
        assertThat(a.state().tombstone(block("y")).unwrap()).isEqualTo(Tombstone.tombstone(ds(2), gs(2)));
        assertThat(a.state().liveStamp(block("live")).unwrap()).isEqualTo(gs(3));
        assertThat(a.store().stored(block("live")).isPresent()).isTrue();
        assertThat(a.state().gcFloor()).isEqualTo(ds(1));
        assertThat(a.state().collectedGcStamp().unwrap()).isEqualTo(gs(1));

        succeeded(a.apply(collect(ds(2))));

        assertThat(a.state().tombstones()).isEmpty();
        assertThat(a.state().collectedGcStamp().unwrap()).isEqualTo(gs(2));
        assertThat(a.state().liveStamp(block("live")).unwrap()).isEqualTo(gs(3));
    }

    @Test
    void collectTombstones_isRefused_whenAPeerPrefixIsBelowTarget() {
        var a = holderA(2);

        succeeded(a.apply(deleteOf(1, "x", 1)));
        succeeded(a.apply(digestFrom(B, 1, 1, Map.of())));

        assertRefused(a.apply(collect(ds(1))), CollectNotEnabled.class);
        assertThat(a.state().tombstone(block("x")).isPresent()).isTrue();
        assertThat(a.state().gcFloor()).isEqualTo(ds(0));
    }

    @Test
    void collectTombstones_isRefused_whenADeleteStampIsNotBelowCurrGcStamp() {
        var a = holderA(1);

        succeeded(a.apply(deleteOf(1, "x", 1)));
        peersReport(a, 1, 1);

        assertRefused(a.apply(collect(ds(1))), CollectNotEnabled.class);
        assertThat(a.state().tombstone(block("x")).isPresent()).isTrue();
    }

    @Test
    void collectTombstones_isRefused_whenTargetNotAboveGcFloor() {
        var a = holderA(2);

        succeeded(a.apply(deleteOf(1, "x", 1)));
        peersReport(a, 1, 1);
        succeeded(a.apply(collect(ds(1))));

        assertRefused(a.apply(collect(ds(1))), CollectNotEnabled.class);
        assertRefused(a.apply(collect(ds(0))), CollectNotEnabled.class);
    }

    @Test
    void collectTombstones_isRefused_whenTargetNotApplied() {
        var a = holderA(2);

        succeeded(a.apply(deleteOf(1, "x", 1)));
        peersReport(a, 1, 2);

        assertRefused(a.apply(collect(ds(2))), CollectNotEnabled.class);
        assertThat(a.state().gcFloor()).isEqualTo(ds(0));
    }

    @Test
    void collectTombstones_isRefused_whenTargetNotOfAppliedIncarnation() {
        var a = holderA(2);

        succeeded(a.apply(deleteOf(1, "x", 1)));
        peersReport(a, 1, 1);

        assertRefused(a.apply(collect(delSeq(2, 1))), CollectNotEnabled.class);
        assertThat(a.state().gcFloor()).isEqualTo(ds(0));
    }

    @Test
    void collectTombstones_isRefused_whenSelfNotInWriteView() {
        var a = Node.node(A, view(1, 2, Set.of(B, C, D)));

        succeeded(a.apply(deleteOf(1, "x", 1)));

        assertRefused(a.apply(collect(ds(1))), NotInWriteView.class);
    }

    // --- HolderCrash, HolderRestart

    @Test
    void crash_refusesEveryActionUntilRestart() {
        var a = holderA(1);

        succeeded(a.holder().crash());

        assertThat(a.holder().isUp()).isFalse();
        assertRefused(a.apply(putOf("x", 1, 1)), HOLDER_DOWN);
        assertRefused(a.apply(deleteOf(1, "x", 1)), HOLDER_DOWN);
        assertRefused(a.apply(incarnationClose(1, 0, 2)), HOLDER_DOWN);
        assertRefused(a.apply(digestFrom(B, 1, 0, liveOf("x", 1))), HOLDER_DOWN);
        assertRefused(a.apply(collect(ds(1))), HOLDER_DOWN);
        assertRefused(a.holder().applyRingView(view(1, 2, ABC)), HOLDER_DOWN);
        assertRefused(a.holder().sendDigest(), HOLDER_DOWN);

        succeeded(a.holder().restart());

        assertThat(succeeded(a.apply(putOf("x", 1, 1)))).isInstanceOf(PutAck.class);
    }

    @Test
    void crash_isRefused_whenDown() {
        var a = holderA(1);

        succeeded(a.holder().crash());

        assertRefused(a.holder().crash(), HOLDER_DOWN);
    }

    @Test
    void restart_isRefused_whenUp() {
        var a = holderA(1);

        assertRefused(a.holder().restart(), HOLDER_UP);
    }

    @Test
    void restart_keepsTheState() {
        var a = holderA(1);

        succeeded(a.apply(putOf("x", 1, 1)));
        succeeded(a.apply(deleteOf(1, "y", 1)));

        var before = a.state();

        succeeded(a.holder().crash());
        succeeded(a.holder().restart());

        assertThat(a.state()).isEqualTo(before);
        assertThat(a.holdsLive("x")).isTrue();
    }

    // --- trace hook

    @Test
    void traceTo_recordsOneEventPerStep_andNothingForARefusal() {
        var a = holderA(1);
        var events = new ArrayList<List<Object>>();

        a.holder().traceTo(event -> record(events, event));

        succeeded(a.apply(putOf("x", 1, 1)));
        assertRefused(a.apply(put(rv(1), gs(1), block("a"), bytes("b"))), ContentHashMismatch.class);
        assertRefused(a.apply(deleteOf(2, "x", 1)), DeleteOutOfOrder.class);
        succeeded(a.apply(deleteOf(1, "x", 1)));
        succeeded(a.holder().sendDigest());
        succeeded(a.holder().applyRingView(view(1, 2, ABC)));
        succeeded(a.holder().crash());
        succeeded(a.holder().restart());

        assertThat(events).containsExactly(List.of("HolderReceivePut", A),
                                           List.of("HolderApplyDelete", A),
                                           List.of("HolderSendDigest", A),
                                           List.of("HolderApplyRingView", A),
                                           List.of("HolderCrash", A),
                                           List.of("HolderRestart", A));
    }

    /// A stale put is a model step: the model answers PutStaleGcEpoch (DP:380-385).
    @Test
    void traceTo_recordsAStalePutAsAStep() {
        var a = holderA(1);
        var events = new ArrayList<List<Object>>();

        succeeded(a.apply(deleteOf(1, "x", 1)));
        a.holder().traceTo(event -> record(events, event));

        assertRefused(a.apply(putOf("x", 1, 1)), PutStaleGcEpoch.class);
        assertThat(events).containsExactly(List.of("HolderReceivePut", A));
    }

    private static Unit record(List<List<Object>> events, Object... event) {
        events.add(List.of(event));

        return Unit.unit();
    }
}
