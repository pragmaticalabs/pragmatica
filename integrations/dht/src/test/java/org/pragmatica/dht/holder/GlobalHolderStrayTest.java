// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.dht.holder;

import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.dht.api.RingView;
import org.pragmatica.dht.holder.HolderFixtures.Node;

import static org.assertj.core.api.Assertions.assertThat;
import static org.pragmatica.dht.holder.Digest.digest;
import static org.pragmatica.dht.holder.HolderFixtures.A;
import static org.pragmatica.dht.holder.HolderFixtures.B;
import static org.pragmatica.dht.holder.HolderFixtures.C;
import static org.pragmatica.dht.holder.HolderFixtures.D;
import static org.pragmatica.dht.holder.HolderFixtures.deleteOf;
import static org.pragmatica.dht.holder.HolderFixtures.digestFrom;
import static org.pragmatica.dht.holder.HolderFixtures.ds;
import static org.pragmatica.dht.holder.HolderFixtures.liveOf;
import static org.pragmatica.dht.holder.HolderFixtures.putOf;
import static org.pragmatica.dht.holder.HolderFixtures.rv;
import static org.pragmatica.dht.holder.HolderFixtures.succeeded;
import static org.pragmatica.dht.holder.HolderFixtures.view;
import static org.pragmatica.dht.holder.StorageMutation.Collect.collect;
import static org.pragmatica.dht.holder.StorageMutation.Repair.repair;

/// The #3347 stray-currency routes (legacy `DHTStrayCurrencyTripwireTest`, `DHTRingChangeStrayResurrectionTest`, whose
/// tripwires assert today's resurrection and whose fixed-behaviour twins are `@Disabled`) re-expressed against the new
/// holder, ENABLED: a block deleted and collected on the holders stays deleted when a stray copy with a prefix below the
/// holders' GC floor reaches them (D-I2b(5)), and a stray applying the missed delete drops its copy. The routes are
/// holder-level: the delete order, the digests and the ring views are delivered by hand, the model's environment.
class GlobalHolderStrayTest {
    private static final Set<NodeId> ABCD = Set.of(A, B, C, D);
    private static final Set<NodeId> ABD = Set.of(A, B, D);
    private static final Set<NodeId> ABC = Set.of(A, B, C);

    /// A holder and its identity, so peers can report prefixes to each other.
    private record Member(NodeId id, Node node) {
        static Member member(NodeId id, RingView genesis) {
            return new Member(id, Node.node(id, genesis));
        }
    }

    // --- #3347 T3: C misses the delete, the holders collect, the holders restart, C is regained

    @Test
    void missedDelete_holdersRestartedAfterCollection_strayRegains_deletedBlockStaysDeleted() {
        var holders = List.of(Member.member(A, view(1, 1, ABCD)),
                              Member.member(B, view(1, 1, ABCD)),
                              Member.member(D, view(1, 1, ABCD)));
        var stray = Member.member(C, view(1, 1, ABCD));

        // x is live on A, B and C (D joins later), C is then cut off and misses the delete
        succeeded(holders.get(0).node().apply(putOf("x", 1, 1)));
        succeeded(holders.get(1).node().apply(putOf("x", 1, 1)));
        succeeded(stray.node().apply(putOf("x", 1, 1)));
        holders.forEach(member -> succeeded(member.node().holder().applyRingView(view(2, 1, ABD))));
        deleteCollectAndRestart(holders, 2, ABD);

        // C is regained: the ring has it again and its digest, still at prefix (1, 0), reaches every holder
        holders.forEach(member -> succeeded(member.node().holder().applyRingView(view(4, 2, ABCD))));
        holders.forEach(member -> member.node().apply(strayDigest(4)));

        holders.forEach(member -> assertThat(member.node().holdsLive("x")).as("x live on " + member.id()).isFalse());
        assertThat(holders.getFirst().node().state().tombstones()).isEmpty();
        assertThat(holders.getFirst().node().state().gcFloor()).isEqualTo(ds(1));
    }

    // --- #3347 T5: C is displaced from the write view and holds the stray

    @Test
    void displacedStray_holdersCollected_strayCopyIsNeverRepairedIntoTheHolders() {
        var holders = List.of(Member.member(A, view(1, 1, ABD)),
                              Member.member(B, view(1, 1, ABD)),
                              Member.member(D, view(1, 1, ABD)));
        var stray = Member.member(C, view(1, 1, ABC));

        succeeded(holders.get(0).node().apply(putOf("x", 1, 1)));
        succeeded(holders.get(1).node().apply(putOf("x", 1, 1)));
        succeeded(holders.get(2).node().apply(putOf("x", 1, 1)));
        succeeded(stray.node().apply(putOf("x", 1, 1)));
        deleteCollectAndRestart(holders, 1, ABD);

        holders.forEach(member -> HolderFixtures.assertRefused(member.node().apply(strayDigest(2)),
                                                                HolderError.DigestRefused.class));

        holders.forEach(member -> assertThat(member.node().holdsLive("x")).as("x live on " + member.id()).isFalse());
    }

    // --- #3347 T5b: the stray itself applies the missed delete

    @Test
    void displacedStray_strayItself_dropsItsCopyOnApplyingTheMissedDelete() {
        var stray = Member.member(C, view(1, 1, ABC));

        succeeded(stray.node().apply(putOf("x", 1, 1)));
        assertThat(stray.node().holdsLive("x")).isTrue();

        succeeded(stray.node().apply(deleteOf(1, "x", 1)));

        assertThat(stray.node().holdsLive("x")).isFalse();
        assertThat(stray.node().state().tombstone(HolderFixtures.block("x")).isPresent()).isTrue();
    }

    // --- #3347 ring route: C leaves K's replica set, D takes its place, the holders delete and collect, C comes back

    @Test
    void ringChangeOutAndBack_deletedBlockStaysDeleted() {
        assertDeletedBlockStaysDeleted(false);
    }

    @Test
    void ringChangeOutAndBack_holderRestartedBeforeTheDelete_deletedBlockStaysDeleted() {
        assertDeletedBlockStaysDeleted(true);
    }

    private static void assertDeletedBlockStaysDeleted(boolean restartBeforeDelete) {
        var a = Member.member(A, view(1, 1, ABC));
        var b = Member.member(B, view(1, 1, ABC));
        var c = Member.member(C, view(1, 1, ABC));
        var d = Member.member(D, view(1, 1, ABC));
        var holders = List.of(a, b, d);

        // (a) x is written to A, B, C
        succeeded(a.node().apply(putOf("x", 1, 1)));
        succeeded(b.node().apply(putOf("x", 1, 1)));
        succeeded(c.node().apply(putOf("x", 1, 1)));

        // (b) ring change: C leaves, D takes its place and catches up from A; C is cut off from then on
        holders.forEach(member -> succeeded(member.node().holder().applyRingView(view(2, 1, ABD))));
        succeeded(d.node().apply(repair(succeeded(a.node().holder().sendDigest()))));
        assertThat(d.node().holdsLive("x")).as("D holds x after catching up").isTrue();
        assertThat(c.node().holdsLive("x")).as("C still holds its copy").isTrue();

        if (restartBeforeDelete) {
            succeeded(a.node().holder().crash());
            succeeded(a.node().holder().restart());
        }

        // (c) the delete reaches the holders, who collect it
        deleteCollectAndRestart(holders, 2, ABD);

        // (d) ring change back: C is a holder again (D is out), C's digest reaches A and B, then C applies the missed delete
        var back = List.of(a, b);

        back.forEach(member -> succeeded(member.node().holder().applyRingView(view(4, 2, ABC))));
        back.forEach(member -> member.node().apply(strayDigest(4)));
        succeeded(c.node().apply(deleteOf(1, "x", 1)));

        List.of(a, b, c, d).forEach(member -> assertThat(member.node().holdsLive("x")).as("x live on " + member.id()).isFalse());
    }

    // --- shared steps

    /// The stray's digest at ring epoch `ringEpoch`: sender C, applied prefix still `(1, 0)`, x live at stamp 1.
    private static StorageMutation.Repair strayDigest(long ringEpoch) {
        return repair(digest(C, rv(ringEpoch), ds(0), liveOf("x", 1)));
    }

    /// Every holder applies delete 1 of x (stamp 1), the holders report prefix 1 to each other, the sweep advances to
    /// epoch 2 with ring epoch `ringEpoch + 1`, each holder collects the tombstones up to `(1, 1)` and crashes and
    /// restarts (the state is kept, DP:497-513).
    private static void deleteCollectAndRestart(List<Member> holders, long ringEpoch, Set<NodeId> writeView) {
        holders.forEach(member -> succeeded(member.node().apply(deleteOf(1, "x", 1))));
        holders.forEach(member -> reportPrefix(member, holders, ringEpoch));
        holders.forEach(member -> succeeded(member.node().holder().applyRingView(view(ringEpoch + 1, 2, writeView))));
        holders.forEach(member -> succeeded(member.node().apply(collect(ds(1)))));
        holders.forEach(member -> succeeded(member.node().holder().crash()));
        holders.forEach(member -> succeeded(member.node().holder().restart()));
    }

    private static void reportPrefix(Member to, List<Member> peers, long ringEpoch) {
        peers.stream()
             .filter(peer -> !peer.id().equals(to.id()))
             .forEach(peer -> succeeded(to.node().apply(digestFrom(peer.id(), ringEpoch, 1, Map.of()))));
    }
}
