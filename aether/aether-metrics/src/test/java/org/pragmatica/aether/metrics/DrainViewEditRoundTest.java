// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.metrics;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import java.util.function.Supplier;

import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.pragmatica.aether.metrics.DirectoryFixtures.RecordingNetwork;
import org.pragmatica.aether.metrics.fsm.ClusterSyncContext;
import org.pragmatica.aether.metrics.fsm.ClusterSyncState;
import org.pragmatica.aether.metrics.observation.PeerObservationStore;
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
import org.pragmatica.consensus.fsm.ClusterFsmEvent;
import org.pragmatica.consensus.topology.ClusterStateNotification;
import org.pragmatica.consensus.topology.MembershipDecision;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.io.TimeSpan;
import org.pragmatica.statemachine.Fsm;

import static org.assertj.core.api.Assertions.assertThat;
import static org.pragmatica.aether.metrics.DirectoryFixtures.CORE;
import static org.pragmatica.aether.metrics.DirectoryFixtures.GOVERNOR;
import static org.pragmatica.aether.metrics.DirectoryFixtures.LEADER;
import static org.pragmatica.cluster.state.kvstore.KVStore.RevisionedSnapshot.revisionedSnapshot;

/// #3413 P10b edit round (G34), tests that pin the ping path's view. Each nested class names the finding it covers:
/// m2 (the view is attached per recipient, never on a non-target non-core ping), a15/a16 (the scheduler forwards the stamp inputs),
/// m3 (the receive-side offer sits behind all three authority checks). The harness drives the production order: the leader's
/// `broadcastPing` over the same recipient filters `MembershipAssembly` wires (every connected peer eligible, only a core is a metrics recipient).
class DrainViewEditRoundTest {
    private static final Epoch EPOCH = Epoch.epoch(1L, 5L, 0L);
    private static final NodeId WORKER = NodeId.nodeId("worker").unwrap();
    private static final NodeId TARGET = NodeId.nodeId("target").unwrap();
    private static final NodeId SELF = NodeId.nodeId("self").unwrap();

    /// m2 (G34): a governor is a non-voter and receives the view only as a drain target, like any worker. Facts:
    /// `oss/internal/s57/facts-i3413-p10e.md` (the view has no per-recipient filter: `ClusterSyncContext.broadcastPing` passes one `view` to
    /// the local ping that every non-core recipient receives).
    @Nested
    class NonCoreRecipients {
        @Test
        void aNonTargetGovernorAndAWorker_neverReceiveANonEmptyView() {
            var network = new RecordingNetwork(Set.of(CORE, GOVERNOR, WORKER, TARGET));
            var leader = leader(network, Set.of(TARGET));

            leader.broadcastPing(EPOCH, 5L);

            assertThat(network.sentTo(GOVERNOR, ClusterSyncPing.class)).as("the governor is pinged").isNotEmpty();
            assertThat(network.sentTo(WORKER, ClusterSyncPing.class)).as("the worker is pinged").isNotEmpty();
            assertThat(nonEmptyViewsSentTo(network, GOVERNOR)).as("a non-target governor never receives a non-empty view").isEmpty();
            assertThat(nonEmptyViewsSentTo(network, WORKER)).as("a non-target worker never receives a non-empty view").isEmpty();
        }

        @Test
        void aTargetNonCoreRecipient_receivesTheView() {
            var network = new RecordingNetwork(Set.of(CORE, GOVERNOR, TARGET));
            var leader = leader(network, Set.of(TARGET));

            leader.broadcastPing(EPOCH, 5L);

            assertThat(network.sentTo(TARGET, ClusterSyncPing.class)).isNotEmpty();
            assertThat(nonEmptyViewsSentTo(network, TARGET)).as("a drain target receives the view").isNotEmpty();
        }

        @Test
        void aCoreRecipient_receivesTheView() {
            var network = new RecordingNetwork(Set.of(CORE, GOVERNOR, TARGET));
            var leader = leader(network, Set.of(TARGET));

            leader.broadcastPing(EPOCH, 5L);

            assertThat(network.sentTo(CORE, ClusterSyncPing.class)).isNotEmpty();
            assertThat(nonEmptyViewsSentTo(network, CORE)).as("a core receives the view whether or not it is a target").isNotEmpty();
        }
    }

    /// m1 (G34), at the context: the leader never receives its own ping, so its broadcast offers the global drain set it carries to
    /// the collector's observer; a non-leader offers nothing. `DrainViewEditRoundNodeTest` pins the same feed through the scheduler and
    /// the real `AlertManager`. A non-leader does reach `broadcastPing` in production: `ClusterSyncScheduler.publishObservationsNow`
    /// calls it when `!isLeader()`, on every ping interval (`MembershipAssembly` schedules it). `NonLeaderProductionTick` pins that path;
    /// the direct non-leader call here pins the same gate at the context.
    @Nested
    class OwnObserverFeed {
        @Test
        void aLeadersBroadcast_offersItsDrainSetToItsOwnObserver() {
            var network = new RecordingNetwork(Set.of(CORE));
            var observed = new ArrayList<Set<NodeId>>();
            var collector = ClusterSyncCollector.clusterSyncCollector(LEADER, network);

            collector.setDrainSetObserver(observed::add);
            context(collector, network, Set.of(TARGET), true).broadcastPing(EPOCH, 5L);

            assertThat(observed).containsExactly(Set.of(TARGET));
        }

        @Test
        void aNonLeadersBroadcast_offersNothing() {
            var network = new RecordingNetwork(Set.of(CORE));
            var observed = new ArrayList<Set<NodeId>>();
            var collector = ClusterSyncCollector.clusterSyncCollector(LEADER, network);

            collector.setDrainSetObserver(observed::add);
            context(collector, network, Set.of(TARGET), false).broadcastPing(EPOCH, 5L);

            assertThat(observed).isEmpty();
        }
    }

    /// a15/a16: `ClusterSyncScheduler.setDrainViewStamp` is the only production entry to the context's stamp inputs
    /// (`ClusterSyncAssembly` calls it). Forwarding a `null` holder (a15) or a `null` snapshot supplier (a16) must turn a test red.
    @Nested
    class SchedulerForward {
        @Test
        void theSchedulersStampInputs_reachTheLeadersBroadcast_andTheLeadersHolder() {
            var network = new RecordingNetwork(Set.of(CORE));
            var scheduler = scheduler(network);
            var holder = DrainViewHolder.drainViewHolder();
            var open = open(TARGET);

            scheduler.setMetricsRecipient(CORE::equals);
            scheduler.setDrainViewStamp(() -> snapshot(12L, true, open), holder);
            scheduler.onMembershipDecision(MembershipDecision.nodeJoined(CORE, List.of(LEADER, CORE)));
            scheduler.onQuorumStateChange(ClusterStateNotification.active());
            scheduler.sendPingsNow();

            var stamped = DrainView.drainView(12L, List.of(open), List.of());
            var pings = network.sentTo(CORE, ClusterSyncPing.class);

            assertThat(pings).as("the leader pinged the core").isNotEmpty();
            assertThat(pings.getFirst().drainView()).as("a16: the snapshot supplier reached the context").isEqualTo(Option.some(stamped));
            assertThat(holder.current()).as("a15: the holder reached the context, the leader offered its stamp to it").isEqualTo(stamped);
        }
    }

    /// m3: the offer at `ClusterSyncCollector.onClusterSyncPing` sits behind `carriesAuthority && authoritySender && acceptPingFencing`.
    /// `DrainViewStampTest.Receive` pins the sender conjunct; these pin the other two. The held view is at revision 2 and the refused
    /// ping carries revision 9, so the holder's max-revision rule cannot mask an offer.
    @Nested
    class AuthorityChecks {
        @Test
        void aLeaderPingWithoutAuthority_isNotOffered() {
            var holder = DrainViewHolder.drainViewHolder();
            var collector = collector(holder);

            collector.onClusterSyncPing(ping(LEADER, 5L, 5L, false, view(9L)));

            assertThat(holder.current().revision()).isEqualTo(DrainViewHolder.NO_REVISION);
        }

        @Test
        void aFencedLeaderPing_lowerIncarnation_isNotOffered() {
            var holder = DrainViewHolder.drainViewHolder();
            var collector = collector(holder);

            collector.onClusterSyncPing(ping(LEADER, 5L, 5L, true, view(2L)));
            collector.onClusterSyncPing(ping(LEADER, 9L, 4L, true, view(9L)));

            assertThat(holder.current().revision()).as("the fenced ping's view is refused").isEqualTo(2L);
        }

        @Test
        void aFencedLeaderPing_sameIncarnationLowerTerm_isNotOffered() {
            var holder = DrainViewHolder.drainViewHolder();
            var collector = collector(holder);

            collector.onClusterSyncPing(ping(LEADER, 5L, 5L, true, view(2L)));
            collector.onClusterSyncPing(ping(LEADER, 4L, 5L, true, view(9L)));

            assertThat(holder.current().revision()).as("the fenced ping's view is refused").isEqualTo(2L);
        }

        @Test
        void anUnfencedAuthoritativeLeaderPing_isOffered_soTheRefusalsAboveAreNotVacuous() {
            var holder = DrainViewHolder.drainViewHolder();
            var collector = collector(holder);

            collector.onClusterSyncPing(ping(LEADER, 5L, 5L, true, view(2L)));
            collector.onClusterSyncPing(ping(LEADER, 6L, 5L, true, view(9L)));

            assertThat(holder.current().revision()).isEqualTo(9L);
        }
    }

    /// The production non-leader path (`MembershipAssembly` ping schedule -> `ClusterSyncScheduler.publishObservationsNow` -> `broadcastPing`):
    /// a non-leader pings, and feeds nothing to its own drain-set observer (the observer feed is the leader's alone).
    @Nested
    class NonLeaderProductionTick {
        @Test
        void aNonLeadersPublishObservationsNow_pingsButNeverFeedsItsObserver() {
            var network = new RecordingNetwork(Set.of(CORE));
            var observed = new ArrayList<Set<NodeId>>();
            var collector = ClusterSyncCollector.clusterSyncCollector(LEADER, network);
            var scheduler = ClusterSyncScheduler.clusterSyncScheduler(LEADER,
                                                                      network,
                                                                      collector,
                                                                      TimeSpan.timeSpan(1).seconds(),
                                                                      () -> 5L,
                                                                      3,
                                                                      () -> EPOCH,
                                                                      PeerObservationStore.peerObservationStore(),
                                                                      PeriodicObservationConfig.defaultConfig(),
                                                                      () -> false);

            scheduler.setDrainPins(() -> DrainPins.drainPins(1L, Map.of(TARGET, 0L)), () -> 1L);
            scheduler.setMetricsRecipient(CORE::equals);
            collector.setDrainSetObserver(observed::add);
            collector.setMetricsProducerEligibility(_ -> true);
            scheduler.publishObservationsNow();

            assertThat(network.sentTo(CORE, ClusterSyncPing.class)).as("control: the non-leader tick reached broadcastPing").isNotEmpty();
            assertThat(observed).as("a non-leader feeds nothing").isEmpty();
        }
    }

    /// One supplier snapshot per broadcast: the drain-set supplier is read once, and the observer feed and the per-recipient filter use
    /// that read. The supplier here changes after its first read (a drain command landing mid-tick), so a second read by either side shows.
    @Nested
    class OneSupplierSnapshot {
        @Test
        void aSupplierThatChangesAfterItsFirstRead_isReadOnce_feedAndFilterAgree() {
            var network = new RecordingNetwork(Set.of(CORE, TARGET));
            var observed = new ArrayList<Set<NodeId>>();
            var collector = ClusterSyncCollector.clusterSyncCollector(LEADER, network);
            var reads = new AtomicInteger();
            Supplier<DrainPins> flipping = () -> reads.getAndIncrement() == 0
                                                 ? DrainPins.drainPins(1L, Map.of(TARGET, 0L))
                                                 : DrainPins.drainPins(1L, Map.of());

            collector.setDrainSetObserver(observed::add);
            var ctx = context(collector, network, Set.of(), true);

            ctx.setDrainPins(flipping, () -> 1L);
            ctx.broadcastPing(EPOCH, 5L);

            assertThat(observed).as("the feed saw the first read").containsExactly(Set.of(TARGET));
            assertThat(nonEmptyViewsSentTo(network, TARGET)).as("the filter used the same first read").isNotEmpty();
        }
    }

    private static ClusterSyncContext leader(RecordingNetwork network, Set<NodeId> drainTargets) {
        return context(ClusterSyncCollector.clusterSyncCollector(LEADER, network), network, drainTargets, true);
    }

    private static ClusterSyncContext context(ClusterSyncCollector collector, RecordingNetwork network, Set<NodeId> drainTargets, boolean isLeader) {
        var ctxRef = new AtomicReference<ClusterSyncContext>();
        Function<Fsm<ClusterSyncState, ClusterFsmEvent>, ClusterSyncState> factory = fsm -> {
            var ctx = new ClusterSyncContext(fsm,
                                             LEADER,
                                             network,
                                             collector,
                                             TimeSpan.timeSpan(1).hours(),
                                             () -> 5L,
                                             3,
                                             () -> EPOCH,
                                             PeerObservationStore.peerObservationStore(),
                                             PeriodicObservationConfig.defaultConfig(),
                                             () -> isLeader,
                                             () -> DrainPins.drainPins(1L,
                                                                       drainTargets.stream()
                                                                                   .collect(java.util.stream.Collectors.toMap(node -> node, node -> 0L))),
                                             () -> 1L);

            ctxRef.set(ctx);

            return ctx.dormant();
        };

        Fsm.fsm("drain-view-edit-round-" + UUID.randomUUID(), factory);

        var context = ctxRef.get();

        collector.setMetricsProducerEligibility(_ -> true);
        context.setPingTargetEligibility(_ -> true);
        context.setMetricsRecipient(CORE::equals);
        context.setDrainViewStamp(() -> snapshot(12L, true, open(TARGET)), DrainViewHolder.drainViewHolder());

        return context;
    }

    private static ClusterSyncScheduler scheduler(RecordingNetwork network) {
        return ClusterSyncScheduler.clusterSyncScheduler(LEADER,
                                                         network,
                                                         ClusterSyncCollector.clusterSyncCollector(LEADER, network),
                                                         TimeSpan.timeSpan(1).seconds(),
                                                         () -> 5L,
                                                         3,
                                                         () -> EPOCH,
                                                         PeerObservationStore.peerObservationStore(),
                                                         PeriodicObservationConfig.defaultConfig(),
                                                         () -> true);
    }

    private static ClusterSyncCollector collector(DrainViewHolder holder) {
        var collector = ClusterSyncCollector.clusterSyncCollector(SELF, new RecordingNetwork(Set.of()));

        collector.setMetricsProducerEligibility(_ -> true);
        collector.setPingAuthority(LEADER::equals, LEADER::equals);
        collector.setDrainViewHolder(holder);

        return collector;
    }

    private static List<DrainView> nonEmptyViewsSentTo(RecordingNetwork network, NodeId peer) {
        var views = new ArrayList<DrainView>();

        network.sentTo(peer, ClusterSyncPing.class)
               .forEach(ping -> ping.drainView()
                                    .filter(view -> !view.queue().isEmpty() || !view.ends().isEmpty())
                                    .onPresent(views::add));

        return views;
    }

    private static ClusterSyncPing ping(NodeId sender, long rabiaTerm, long incarnation, boolean carriesAuthority, DrainView view) {
        return new ClusterSyncPing(sender,
                                   Map.of(),
                                   rabiaTerm,
                                   incarnation,
                                   0L,
                                   0L,
                                   Set.of(),
                                   Map.of(),
                                   Map.of(),
                                   Set.of(),
                                   true,
                                   carriesAuthority,
                                   DirectoryVersion.NONE,
                                   Option.none(),
                                   Option.some(view));
    }

    private static DrainView view(long revision) {
        return DrainView.drainView(revision, List.of(open(TARGET)), List.of());
    }

    private static RevisionedSnapshot<AetherKey, AetherValue> snapshot(long revision, boolean exact, OpenDrain open) {
        return revisionedSnapshot(revision,
                                  exact,
                                  Map.<AetherKey, AetherValue>of(DrainLedgerKey.INSTANCE, DrainLedger.drainLedger(List.of(open), List.of())));
    }

    private static OpenDrain open(NodeId target) {
        return OpenDrain.openDrain(target, AcceptId.acceptId(UUID.randomUUID()), 0L, Origin.OPERATOR, false, Option.none(), 0L);
    }
}
