// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.metrics;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.pragmatica.aether.metrics.DrainCommandPlumbingTest.RecordingNetwork;
import org.pragmatica.aether.slice.generation.Epoch;
import org.pragmatica.aether.slice.kvstore.AetherKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.DrainLedgerKey;
import org.pragmatica.aether.slice.kvstore.AetherValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.DrainLedger;
import org.pragmatica.cluster.metrics.ClusterSyncMessage.ClusterSyncPing;
import org.pragmatica.cluster.metrics.DirectoryVersion;
import org.pragmatica.cluster.state.kvstore.KVStore.RevisionedSnapshot;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.drain.AcceptId;
import org.pragmatica.consensus.drain.DrainView;
import org.pragmatica.consensus.drain.DrainViewHolder;
import org.pragmatica.consensus.drain.OpenDrain;
import org.pragmatica.consensus.drain.Origin;
import org.pragmatica.lang.Option;

import static org.assertj.core.api.Assertions.assertThat;
import static org.pragmatica.cluster.state.kvstore.KVStore.RevisionedSnapshot.revisionedSnapshot;

/// #3413 P10b behaviour (r3:189-217): INV-L4 (a view is stamped only from an exact snapshot), the leader offering its own stamp to its
/// own holder, every authority ping carrying the one stamp, and the receiver offering an authoritative ping's view to its holder.
class DrainViewStampTest {
    private static final NodeId SELF = NodeId.nodeId("self").unwrap();
    private static final NodeId LEADER = NodeId.nodeId("leader").unwrap();
    private static final NodeId PEER_A = NodeId.nodeId("peer-a").unwrap();
    private static final NodeId PEER_B = NodeId.nodeId("peer-b").unwrap();
    private static final NodeId DRAINED = NodeId.nodeId("drained").unwrap();
    private static final Epoch EPOCH = Epoch.epoch(0L, 1L, 0L);

    @Nested
    class Stamp {
        @Test
        void exactSnapshotWithLedger_stampsTheLedgerAtTheSnapshotRevision() {
            var open = open(DRAINED);
            var snapshot = snapshot(7L, true, ledgerOf(open));

            assertThat(DrainViewStamp.stamp(snapshot)).isEqualTo(Option.some(DrainView.drainView(7L, List.of(open), List.of())));
        }

        @Test
        void exactSnapshotWithoutLedgerRow_stampsTheEmptyLedgerAtTheRevision() {
            assertThat(DrainViewStamp.stamp(revisionedSnapshot(4L, true, Map.of())))
                .isEqualTo(Option.some(DrainView.drainView(4L, List.of(), List.of())));
        }

        @Test
        void inexactSnapshot_stampsNothing_evenWithALedgerRow() {
            assertThat(DrainViewStamp.stamp(snapshot(9L, false, ledgerOf(open(DRAINED))))).isEqualTo(Option.none());
        }
    }

    @Nested
    class Broadcast {
        /// G34 m2: the view is attached per recipient, so the one recipient of this harness (`RecordingNetwork` connects only `peer-a`, a
        /// non-core peer) is a drain target here; `DrainViewEditRoundTest.NonCoreRecipients` pins the non-target arm.
        @Test
        void leaderWithExactSnapshot_everyAuthorityPingCarriesTheOneStamp_andTheLeaderOffersItToItsOwnHolder() {
            var open = open(DRAINED);
            var holder = DrainViewHolder.drainViewHolder();
            var network = new RecordingNetwork();
            var ctx = DrainCommandPlumbingTest.buildContext(network, () -> Set.of(PEER_A), () -> true);

            ctx.setDrainViewStamp(() -> snapshot(12L, true, ledgerOf(open)), holder);
            ctx.broadcastPing(EPOCH, 1L);

            var stamped = DrainView.drainView(12L, List.of(open), List.of());

            assertThat(network.sentPings).isNotEmpty();
            assertThat(network.sentPings.stream().filter(ClusterSyncPing::carriesAuthority)).isNotEmpty()
                                                                                             .allSatisfy(ping -> assertThat(ping.drainView()).isEqualTo(Option.some(stamped)));
            assertThat(network.sentPings.stream().filter(ping -> !ping.carriesAuthority())).allSatisfy(ping -> assertThat(ping.drainView()).isEqualTo(Option.none()));
            assertThat(holder.current()).as("the leader never receives its own ping; it offers the stamp itself").isEqualTo(stamped);
        }

        @Test
        void leaderWithInexactSnapshot_stampsNothing_andLeavesItsHolderAlone() {
            var holder = DrainViewHolder.drainViewHolder();
            var network = new RecordingNetwork();
            var ctx = DrainCommandPlumbingTest.buildContext(network, Set::of, () -> true);

            ctx.setDrainViewStamp(() -> snapshot(12L, false, ledgerOf(open(DRAINED))), holder);
            ctx.broadcastPing(EPOCH, 1L);

            assertThat(network.sentPings).isNotEmpty().allSatisfy(ping -> assertThat(ping.drainView()).isEqualTo(Option.none()));
            assertThat(holder.current().revision()).isEqualTo(DrainViewHolder.NO_REVISION);
        }

        @Test
        void nonLeader_stampsNothing_andLeavesItsHolderAlone() {
            var holder = DrainViewHolder.drainViewHolder();
            var network = new RecordingNetwork();
            var ctx = DrainCommandPlumbingTest.buildContext(network, Set::of, () -> false);

            ctx.setDrainViewStamp(() -> snapshot(12L, true, ledgerOf(open(DRAINED))), holder);
            ctx.broadcastPing(EPOCH, 1L);

            assertThat(network.sentPings).isNotEmpty().allSatisfy(ping -> assertThat(ping.drainView()).isEqualTo(Option.none()));
            assertThat(holder.current().revision()).isEqualTo(DrainViewHolder.NO_REVISION);
        }

        @Test
        void unwiredContext_neverStamps() {
            var network = new RecordingNetwork();
            var ctx = DrainCommandPlumbingTest.buildContext(network, Set::of, () -> true);

            ctx.broadcastPing(EPOCH, 1L);

            assertThat(network.sentPings).isNotEmpty().allSatisfy(ping -> assertThat(ping.drainView()).isEqualTo(Option.none()));
        }
    }

    @Nested
    class Receive {
        @Test
        void authoritativePingWithView_isOfferedToTheHolder() {
            var holder = DrainViewHolder.drainViewHolder();
            var collector = collectorWith(holder);
            var view = DrainView.drainView(5L, List.of(open(DRAINED)), List.of());

            collector.onClusterSyncPing(ping(LEADER, Option.some(view)));

            assertThat(holder.current()).isEqualTo(view);
        }

        @Test
        void nonAuthoritativeSender_isNotOffered() {
            var holder = DrainViewHolder.drainViewHolder();
            var collector = collectorWith(holder);

            collector.onClusterSyncPing(ping(PEER_B, Option.some(DrainView.drainView(5L, List.of(open(DRAINED)), List.of()))));

            assertThat(holder.current().revision()).isEqualTo(DrainViewHolder.NO_REVISION);
        }

        @Test
        void pingWithoutView_leavesTheHolderAlone() {
            var holder = DrainViewHolder.drainViewHolder();
            var collector = collectorWith(holder);
            var held = DrainView.drainView(5L, List.of(open(DRAINED)), List.of());

            collector.onClusterSyncPing(ping(LEADER, Option.some(held)));
            collector.onClusterSyncPing(ping(LEADER, Option.none()));

            assertThat(holder.current()).isEqualTo(held);
        }

        @Test
        void olderRevision_doesNotReplaceANewerHeldView() {
            var holder = DrainViewHolder.drainViewHolder();
            var collector = collectorWith(holder);
            var newer = DrainView.drainView(8L, List.of(open(DRAINED)), List.of());

            collector.onClusterSyncPing(ping(LEADER, Option.some(newer)));
            collector.onClusterSyncPing(ping(LEADER, Option.some(DrainView.drainView(6L, List.of(), List.of()))));

            assertThat(holder.current()).isEqualTo(newer);
        }
    }

    private static ClusterSyncCollector collectorWith(DrainViewHolder holder) {
        var collector = ClusterSyncCollector.clusterSyncCollector(SELF, new RecordingNetwork());

        collector.setMetricsProducerEligibility(_ -> true);
        collector.setPingAuthority(LEADER::equals, LEADER::equals);
        collector.setDrainViewHolder(holder);
        return collector;
    }

    private static ClusterSyncPing ping(NodeId sender, Option<DrainView> view) {
        return new ClusterSyncPing(sender,
                                   Map.of(),
                                   0L,
                                   0L,
                                   0L,
                                   0L,
                                   Set.of(),
                                   Set.of(),
                                   Map.of(),
                                   Set.of(),
                                   true,
                                   true,
                                   DirectoryVersion.NONE,
                                   Option.none(),
                                   view);
    }

    private static RevisionedSnapshot<AetherKey, AetherValue> snapshot(long revision, boolean exact, DrainLedger ledger) {
        return revisionedSnapshot(revision, exact, Map.<AetherKey, AetherValue>of(DrainLedgerKey.INSTANCE, ledger));
    }

    private static DrainLedger ledgerOf(OpenDrain open) {
        return DrainLedger.drainLedger(List.of(open), List.of());
    }

    private static OpenDrain open(NodeId target) {
        return OpenDrain.openDrain(target, AcceptId.acceptId(UUID.randomUUID()), 0L, Origin.OPERATOR, false, Option.none(), 0L);
    }
}
