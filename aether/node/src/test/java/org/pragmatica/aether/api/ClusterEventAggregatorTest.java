// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.api;

import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.pragmatica.aether.artifact.Artifact;
import org.pragmatica.aether.artifact.Version;
import org.pragmatica.aether.controller.RollbackEvent;
import org.pragmatica.aether.controller.ScalingEvent;
import org.pragmatica.aether.invoke.SliceFailureEvent;
import org.pragmatica.aether.metrics.deployment.ReconciliationAdjustment;
import org.pragmatica.aether.node.NodeCodecs;
import org.pragmatica.aether.slice.MethodName;
import org.pragmatica.aether.slice.ConsistencyMode;
import org.pragmatica.aether.slice.RetentionMode;
import org.pragmatica.aether.slice.RetentionPolicy;
import org.pragmatica.aether.slice.StreamConfig;
import org.pragmatica.aether.slice.stream.FrameworkStreamConsumer;
import org.pragmatica.aether.slice.PublishOutcomeUnknown;
import org.pragmatica.aether.slice.stream.FrameworkStreamPublisher;
import org.pragmatica.aether.slice.stream.FrameworkStreamPublishers;
import org.pragmatica.aether.slice.stream.SystemStreams;
import org.pragmatica.aether.stream.StreamPartitionManager;
import org.pragmatica.aether.stream.StreamPartitionManager.Exhaustion;
import org.pragmatica.aether.stream.SystemStreamFactories;
import org.pragmatica.aether.node.DhtDeparturePush;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.net.NetworkServiceMessage;
import org.pragmatica.consensus.leader.LeaderNotification;
import org.pragmatica.consensus.topology.ClusterStateNotification;
import org.pragmatica.consensus.topology.ObserverResumedNotification;
import org.pragmatica.consensus.topology.MembershipDecision;
import org.pragmatica.consensus.topology.TransportObservation;
import org.pragmatica.consensus.topology.TransportObservation.ObservationSource;
import org.pragmatica.hlc.HlcClock;
import org.pragmatica.aether.slice.generation.Epoch;
import org.pragmatica.aether.slice.SliceState;
import org.pragmatica.aether.slice.kvstore.AetherKey.NodeArtifactKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.SliceObservedKey;
import org.pragmatica.aether.slice.kvstore.AetherValue.Generation;
import org.pragmatica.aether.slice.kvstore.AetherValue.ProcessIncarnation;
import org.pragmatica.aether.slice.kvstore.AetherValue.SliceObservedState;
import org.pragmatica.aether.slice.kvstore.AetherValue.SliceObservedValue;
import org.pragmatica.aether.slice.kvstore.AetherKey.StreamPartitionOwnershipKey;
import org.pragmatica.aether.slice.kvstore.AetherValue.NodeArtifactValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.StreamPartitionOwnershipValue;
import org.pragmatica.cluster.state.kvstore.KVCommand;
import org.pragmatica.cluster.state.kvstore.KVStoreNotification.ValuePut;
import org.pragmatica.hlc.HlcTimestamp;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.utils.Causes;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.io.TimeSpan;
import org.pragmatica.serialization.FrameworkCodecs;
import org.pragmatica.serialization.SliceCodec;
import org.pragmatica.utility.warning.OperatorWarning;
import org.pragmatica.utility.warning.OperatorWarningCode;

import java.time.Instant;
import java.util.concurrent.TimeUnit;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;


/// B5b — cluster-events migrated onto the replicated partition transport. The aggregator now
/// publishes/consumes through a REAL single-partition `system:cluster-events:1.0.0` stream managed
/// by a {@link StreamPartitionManager}, encoded with the node {@link SliceCodec} (which carries the
/// generated `ApiCodecsNode.CODECS`, B5a), and wired via {@link SystemStreamFactories}. This drives
/// the full create -> publish -> codec -> store -> fetch path, plus the owner-gated emit (folds B3)
/// and the production count/byte/age retention.
@Timeout(value = 60, unit = TimeUnit.SECONDS)
class ClusterEventAggregatorTest {

    private static final NodeId SELF = new NodeId("self-node");
    private static final Artifact ROLLBACK_ARTIFACT = Artifact.artifact("org.example:svc:1.0.0").unwrap();

    /// Node runtime codec, built exactly as production builds it. Includes the generated
    /// ClusterEvent codecs, so it can encode/decode the sealed hierarchy over the byte[] transport.
    private static final SliceCodec CODEC = NodeCodecs.nodeCodecs(FrameworkCodecs.frameworkCodecs());

    private static final BooleanSupplier OWNER = () -> true;
    private static final BooleanSupplier NOT_OWNER = () -> false;
    private static final BooleanSupplier LEADER = () -> true;
    private static final BooleanSupplier NOT_LEADER = () -> false;

    private record Harness(ClusterEventAggregator aggregator,
                           HlcClock hlc,
                           StreamPartitionManager manager,
                           AtomicReference<FrameworkStreamPublisher<ClusterEvent>> publisher) {
        static Harness create(RetentionPolicy retention, BooleanSupplier ownerCheck) {
            return create(retention, ownerCheck, () -> false);
        }

        static Harness create(RetentionPolicy retention, BooleanSupplier ownerCheck, BooleanSupplier replayingCheck) {
            return create(retention, ownerCheck, replayingCheck, LEADER);
        }

        static Harness create(RetentionPolicy retention,
                              BooleanSupplier ownerCheck,
                              BooleanSupplier replayingCheck,
                              BooleanSupplier leaderCheck) {
            return create(retention, ownerCheck, replayingCheck, leaderCheck, HlcClock.hlcClock(SELF));
        }

        static Harness create(RetentionPolicy retention,
                              BooleanSupplier ownerCheck,
                              BooleanSupplier replayingCheck,
                              BooleanSupplier leaderCheck,
                              HlcClock hlc) {
            // Generous memory budget so calculateStreamBytes (64 + 24*maxCount + maxBytes) fits.
            var manager = StreamPartitionManager.streamPartitionManager(Long.MAX_VALUE);
            var config = StreamConfig.streamConfig(SystemStreams.CLUSTER_EVENTS.asString(),
                                                   1,
                                                   retention,
                                                   "earliest",
                                                   64L * 1024,
                                                   ConsistencyMode.EVENTUAL,
                                                   1);
            var publisher = SystemStreamFactories.<ClusterEvent>systemStreamPublisher(SystemStreams.CLUSTER_EVENTS,
                                                                                      manager,
                                                                                      CODEC,
                                                                                      config).unwrap();
            var consumer = SystemStreamFactories.<ClusterEvent>systemStreamConsumer(SystemStreams.CLUSTER_EVENTS,
                                                                                    manager,
                                                                                    CODEC,
                                                                                    CODEC,
                                                                                    config).unwrap();
            var pubRef = new AtomicReference<FrameworkStreamPublisher<ClusterEvent>>(publisher);
            var conRef = new AtomicReference<FrameworkStreamConsumer<ClusterEvent>>(consumer);
            var aggregator = ClusterEventAggregator.clusterEventAggregator(pubRef::get,
                                                                           conRef::get,
                                                                           ownerCheck,
                                                                           SELF,
                                                                           hlc,
                                                                           () -> 1,
                                                                           replayingCheck,
                                                                           leaderCheck);
            return new Harness(aggregator, hlc, manager, pubRef);
        }

        static Harness create() {
            return create(defaultRetention(), OWNER);
        }

        static RetentionPolicy defaultRetention() {
            return RetentionPolicy.retentionPolicy(10_000, 64L * 1024 * 1024, Long.MAX_VALUE, RetentionMode.ANY);
        }

        List<ClusterEvent> events() {
            return aggregator.events().await().or(List.of());
        }
    }

    private static TransportObservation.PeerJoined peerJoined(String id, List<NodeId> view) {
        return TransportObservation.peerJoined(new NodeId(id), view, ObservationSource.QUIC);
    }

    // --- round-trip through the partition transport ---------------------------------------------

    @Test
    void emittedEvent_surfacesInEvents() {
        var h = Harness.create();
        h.aggregator().onPeerJoined(peerJoined("peer-1", List.of(SELF, new NodeId("peer-1"))));

        var events = h.events();
        assertThat(events).hasSize(1);
        assertThat(events.getFirst()).isInstanceOf(ClusterEvent.NodeJoined.class);
        assertThat(events.getFirst().details()).containsEntry("nodeId", "peer-1");
    }

    @Test
    void replayingNode_suppressesEmit() {
        // 7b: while this node is re-applying a snapshot/resync (KVStore.isReplaying() == true), replayed
        // subscribers must NOT re-publish historical cluster-events. Owner-check is true here, so only the
        // replay gate can suppress — proving the gate is independent of ownership.
        var h = Harness.create(Harness.defaultRetention(), OWNER, () -> true);
        h.aggregator().onPeerJoined(peerJoined("peer-1", List.of(SELF, new NodeId("peer-1"))));
        h.aggregator().onConfirmedDeparture(new NodeId("dead-1"));

        assertThat(h.events()).isEmpty();
    }

    @Test
    void membershipDecision_mapsToDepartureEvents() {
        var h = Harness.create();
        // #210: NodeRemoved is now a no-op here — NODE_FAILED moved to the FSM DEAD edge
        // (onConfirmedDeparture). Only the graceful NODE_LEFT decisions emit from onMembershipDecision.
        h.aggregator().onMembershipDecision(MembershipDecision.nodeRemoved(new NodeId("dead-1"), List.of(SELF)));
        h.aggregator().onMembershipDecision(MembershipDecision.nodeDecommissioned(new NodeId("gone-2"), List.of(SELF)));
        h.aggregator().onMembershipDecision(MembershipDecision.nodeDraining(new NodeId("drain-3"), List.of(SELF)));
        // Non-departure variants are ignored.
        h.aggregator().onMembershipDecision(MembershipDecision.nodeJoined(new NodeId("join-4"), List.of(SELF)));

        var events = h.events();
        assertThat(events).hasSize(2);
        assertThat(events.get(0)).isInstanceOf(ClusterEvent.NodeLeft.class);
        assertThat(events.get(0).details()).containsEntry("nodeId", "gone-2");
        assertThat(events.get(1)).isInstanceOf(ClusterEvent.NodeLeft.class);
        assertThat(events.get(1).details()).containsEntry("nodeId", "drain-3");
    }

    /// #210: NODE_FAILED is sourced from the ungated FSM DEAD edge (onConfirmedDeparture) — the same
    /// confirmed-death signal that drives auto-heal — NOT the quorum-gated MembershipDecision.NodeRemoved,
    /// which the projector drops during post-kill churn so the event never reached /api/events on cloud.
    @Test
    void confirmedDeparture_emitsNodeFailed() {
        var h = Harness.create();
        h.aggregator().onConfirmedDeparture(new NodeId("crashed-1"));

        var events = h.events();
        assertThat(events).hasSize(1);
        assertThat(events.getFirst()).isInstanceOf(ClusterEvent.NodeFailed.class);
        assertThat(events.getFirst().severity()).isEqualTo(ClusterEvent.Severity.CRITICAL);
        assertThat(events.getFirst().details()).containsEntry("nodeId", "crashed-1");
    }

    @Test
    void eventsSince_filtersByTimestamp() throws InterruptedException {
        var h = Harness.create();
        h.aggregator().onPeerJoined(peerJoined("early", List.of(SELF)));
        Thread.sleep(5);
        var cutoff = Instant.now();
        Thread.sleep(5);
        h.aggregator().onPeerJoined(peerJoined("late", List.of(SELF)));

        var since = h.aggregator().eventsSince(cutoff).await().or(List.of());
        assertThat(since).hasSize(1);
        assertThat(since.getFirst().details()).containsEntry("nodeId", "late");
    }

    /// Codec-through-transport: a populated `details` map must survive encode -> store -> decode via
    /// the partition stream (not an in-heap object ring). Proves the byte[] codec path is live.
    @Test
    void populatedDetailsMap_survivesPartitionTransportRoundTrip() {
        var h = Harness.create();
        h.aggregator().onConfigChanged(OperationalEvent.ConfigChanged.configChanged("retention", "node", "update", RequestOrigin.requestOrigin("operator-x", "req-1")));

        var events = h.events();
        assertThat(events).hasSize(1);
        var decoded = events.getFirst();
        assertThat(decoded).isInstanceOf(ClusterEvent.ConfigChanged.class);
        assertThat(decoded.details()).containsEntry("key", "retention")
                                     .containsEntry("scope", "node")
                                     .containsEntry("action", "update")
                                     .containsEntry("requestedBy", "operator-x")
                                     .containsEntry("requestId", "req-1");
    }

    /// #2356: every management event carries the request correlation id into its details.
    @Test
    void managementEvents_carryTheRequestCorrelationId() {
        var h = Harness.create();
        var origin = RequestOrigin.requestOrigin("op", "req-1");

        raiseDeploy(h);
        raiseDelete(h);
        raiseAccessDenied(h);
        h.aggregator()
         .onNodeLifecycleChanged(OperationalEvent.NodeLifecycleChanged.nodeLifecycleChanged("n1", "DRAINING", origin));

        assertThat(h.events()).hasSize(4)
                  .allSatisfy(event -> assertThat(event.details()).containsEntry("requestId", "req-1"));
    }

    /// #1777 R1b (owner rule): a DHT replication change entering and leaving the overdue condition reaches the
    /// cluster-events stream as the typed pair, with the change, its factors and the reason, through the codec transport.
    @Test
    void dhtReplicationUnsettledAndSettled_reachTheEventStream_withTheirDetails() {
        var h = Harness.create();
        h.aggregator().onDhtReplicationUnsettled(OperationalEvent.DhtReplicationUnsettled.dhtReplicationUnsettled(9,
                                                                                                                   3,
                                                                                                                   1,
                                                                                                                   "APPLYING",
                                                                                                                   1000,
                                                                                                                   "unsettled for longer than 5 minutes"));
        h.aggregator().onDhtReplicationSettled(OperationalEvent.DhtReplicationSettled.dhtReplicationSettled(9, 3, 1, 1000, "settled"));

        var events = h.events();

        assertThat(events).hasSize(2);
        assertThat(events.get(0)).isInstanceOf(ClusterEvent.DhtReplicationUnsettled.class);
        assertThat(events.get(0).type()).isEqualTo("DHT_REPLICATION_UNSETTLED");
        assertThat(events.get(0).severity()).isEqualTo(ClusterEvent.Severity.WARNING);
        assertThat(events.get(0).details()).containsEntry("changeVersion", "9")
                                           .containsEntry("replicationFactor", "3")
                                           .containsEntry("confirmationFactor", "1")
                                           .containsEntry("stage", "APPLYING")
                                           .containsEntry("since", "1000");
        assertThat(events.get(1)).isInstanceOf(ClusterEvent.DhtReplicationSettled.class);
        assertThat(events.get(1).type()).isEqualTo("DHT_REPLICATION_SETTLED");
        assertThat(events.get(1).details()).containsEntry("reason", "settled");
    }

    /// #1777 (owner rule): a stale DHT writer's own announcement and its resolution reach the stream as the typed pair.
    @Test
    void dhtWriterStaleAndResolved_reachTheEventStream_withTheirDetails() {
        var h = Harness.create();
        h.aggregator().onDhtWriterStale(OperationalEvent.DhtWriterStale.dhtWriterStale("writer-1", 5, 1000));
        h.aggregator().onDhtWriterStaleResolved(OperationalEvent.DhtWriterStaleResolved.dhtWriterStaleResolved("writer-1", 5, 1000));

        var events = h.events();

        assertThat(events).hasSize(2);
        assertThat(events.get(0).type()).isEqualTo("DHT_WRITER_STALE");
        assertThat(events.get(0).severity()).isEqualTo(ClusterEvent.Severity.WARNING);
        assertThat(events.get(0).details()).containsEntry("nodeId", "writer-1")
                                           .containsEntry("fence", "5")
                                           .containsEntry("since", "1000");
        assertThat(events.get(1).type()).isEqualTo("DHT_WRITER_STALE_RESOLVED");
    }

    /// #1730 owner ruling: the stream failover refusal and its resolution reach the cluster-events stream as typed
    /// events carrying the stream, partition, owner, ISR, live set and reason, through the codec transport.
    @Test
    void streamFailoverRefusedAndResolved_reachTheEventStream_withTheirDetails() {
        var h = Harness.create();
        h.aggregator().onStreamFailoverRefused(OperationalEvent.StreamFailoverRefused.streamFailoverRefused("orders",
                                                                                                              2,
                                                                                                              "node-a",
                                                                                                              java.util.List.of("node-a", "node-b"),
                                                                                                              java.util.List.of("node-c"),
                                                                                                              "no live ISR",
                                                                                                              "refused-id"));
        h.aggregator().onStreamFailoverResolved(OperationalEvent.StreamFailoverResolved.streamFailoverResolved("orders",
                                                                                                                2,
                                                                                                                "node-b",
                                                                                                                java.util.List.of("node-b"),
                                                                                                                java.util.List.of("node-b", "node-c"),
                                                                                                                "elected",
                                                                                                                "resolved-id"));

        var events = h.events();

        assertThat(events).hasSize(2);
        assertThat(events.get(0)).isInstanceOf(ClusterEvent.StreamFailoverRefused.class);
        assertThat(events.get(0).type()).isEqualTo("STREAM_FAILOVER_REFUSED");
        assertThat(events.get(0).severity()).isEqualTo(ClusterEvent.Severity.CRITICAL);
        assertThat(events.get(0).details()).containsEntry("stream", "orders")
                                           .containsEntry("partition", "2")
                                           .containsEntry("owner", "node-a")
                                           .containsEntry("isr", "node-a,node-b")
                                           .containsEntry("live", "node-c")
                                           .containsEntry("reason", "no live ISR")
                                           .containsEntry("eventId", "refused-id");
        assertThat(events.get(1)).isInstanceOf(ClusterEvent.StreamFailoverResolved.class);
        assertThat(events.get(1).details()).containsEntry("owner", "node-b");
    }

    /// #1883: the in-sync-set events reach the cluster-events stream as typed events, WARNING for the breach and INFO for
    /// the restoration, carrying the stream, partition, owner, ISR, fenced set and factor.
    @Test
    void streamIsrBelowMinimumAndRestored_reachTheEventStream_withTheirDetails() {
        var h = Harness.create();
        h.aggregator().onStreamIsrBelowMinimum(OperationalEvent.StreamIsrBelowMinimum.streamIsrBelowMinimum("orders",
                                                                                                            2,
                                                                                                            "node-a",
                                                                                                            java.util.List.of("node-a"),
                                                                                                            java.util.List.of("node-b"),
                                                                                                            2,
                                                                                                            "below-id"));
        h.aggregator().onStreamIsrRestored(OperationalEvent.StreamIsrRestored.streamIsrRestored("orders",
                                                                                                2,
                                                                                                "node-a",
                                                                                                java.util.List.of("node-a", "node-b"),
                                                                                                java.util.List.of(),
                                                                                                2,
                                                                                                "restored-id"));

        var events = h.events();

        assertThat(events).hasSize(2);
        assertThat(events.get(0)).isInstanceOf(ClusterEvent.StreamIsrBelowMinimum.class);
        assertThat(events.get(0).type()).isEqualTo("STREAM_ISR_BELOW_MINIMUM");
        assertThat(events.get(0).severity()).isEqualTo(ClusterEvent.Severity.WARNING);
        assertThat(events.get(0).details()).containsEntry("stream", "orders")
                                           .containsEntry("partition", "2")
                                           .containsEntry("owner", "node-a")
                                           .containsEntry("isr", "node-a")
                                           .containsEntry("fenced", "node-b")
                                           .containsEntry("confirmationFactor", "2")
                                           .containsEntry("eventId", "below-id");
        assertThat(events.get(1)).isInstanceOf(ClusterEvent.StreamIsrRestored.class);
        assertThat(events.get(1).type()).isEqualTo("STREAM_ISR_RESTORED");
        assertThat(events.get(1).severity()).isEqualTo(ClusterEvent.Severity.INFO);
    }

    /// #1873: a ring rebuilt under an unchanged owner reaches the stream as an INFO event (the commit proves a restart, not a
    /// loss), with the epochs and the offset the new epoch began at.
    @Test
    void streamLineageRestarted_reachesTheEventStream_asInfo_withTheEpochsAndTheStartOffset() {
        var h = Harness.create();
        h.aggregator().onStreamLineageRestarted(OperationalEvent.StreamLineageRestarted.streamLineageRestarted("orders", 2, "node-a", "1:1:1", "1:1:2", 7L));

        var events = h.events();

        assertThat(events).hasSize(1);
        assertThat(events.get(0)).isInstanceOf(ClusterEvent.StreamLineageRestarted.class);
        assertThat(events.get(0).type()).isEqualTo("STREAM_LINEAGE_RESTARTED");
        assertThat(events.get(0).severity()).isEqualTo(ClusterEvent.Severity.INFO);
        assertThat(events.get(0).details()).containsEntry("stream", "orders")
                                           .containsEntry("partition", "2")
                                           .containsEntry("owner", "node-a")
                                           .containsEntry("oldEpoch", "1:1:1")
                                           .containsEntry("newEpoch", "1:1:2")
                                           .containsEntry("startOffset", "7");
    }

    /// #1730 owner ruling, the cluster-wide path: EVERY node derives the failover event from the same committed
    /// ownership Put, and only the cluster-events partition owner publishes. The LEADER (which committed the refusal)
    /// is NOT that owner here, and the event still reaches the stream exactly once — on the owner.
    @Test
    void streamFailoverRefused_derivedOnEveryNode_publishedOnceByTheEventsOwner_notTheLeader() {
        var leader = Harness.create(Harness.defaultRetention(), NOT_OWNER);
        var eventsOwner = Harness.create(Harness.defaultRetention(), OWNER);
        var third = Harness.create(Harness.defaultRetention(), NOT_OWNER);
        var key = org.pragmatica.aether.slice.kvstore.AetherKey.StreamPartitionOwnershipKey.streamPartitionOwnershipKey("orders", 0);
        var before = org.pragmatica.aether.slice.kvstore.AetherValue.StreamPartitionOwnershipValue.streamPartitionOwnershipValue(new NodeId("node-a"),
                                                                                                                             org.pragmatica.aether.slice.generation.Epoch.ZERO,
                                                                                                                             1L,
                                                                                                                             org.pragmatica.hlc.HlcTimestamp.ZERO,
                                                                                                                             List.of(new NodeId("node-a"), new NodeId("node-b")),
                                                                                                                             2L);
        var committed = new org.pragmatica.cluster.state.kvstore.KVStoreNotification.ValuePut<>(new org.pragmatica.cluster.state.kvstore.KVCommand.Put<>(key,
                                                                                                                                                         before.withFailoverRefused(true)),
                                                                                                    org.pragmatica.lang.Option.some(before));

        for (var node : List.of(leader, eventsOwner, third)) {
            org.pragmatica.aether.node.StreamFailoverAnnouncer.streamFailoverAnnouncer(() -> List.of(new NodeId("node-c")),
                                                                                       event -> node.aggregator()
                                                                                                    .onStreamFailoverRefused((OperationalEvent.StreamFailoverRefused) event))
                                                         .onOwnershipPut(committed);
        }

        assertThat(leader.events()).as("the leader is not the events owner: it publishes nothing").isEmpty();
        assertThat(third.events()).isEmpty();
        assertThat(eventsOwner.events()).as("exactly one copy, on the events owner")
                                        .singleElement()
                                        .isInstanceOf(ClusterEvent.StreamFailoverRefused.class);
    }

    /// v1877's probe (round 3), adapted to the fix: it was red at `5b32414b5`, when only the committing leader announced
    /// and the owner gate dropped it there (0 published). Now the committed ownership Put reaches BOTH nodes — as every
    /// node's KV router delivers it — and the one that owns the events partition publishes it: exactly 1.
    @Test
    void v1877_failoverRefusal_committedByALeaderThatIsNotTheEventsOwner_isPublishedExactlyOnce() {
        var leaderNotOwner = Harness.create(Harness.defaultRetention(), NOT_OWNER);
        var ownerNotLeader = Harness.create(Harness.defaultRetention(), OWNER);

        for (var node : List.of(leaderNotOwner, ownerNotLeader)) {
            announcerInto(node).onOwnershipPut(committedRefusal());
        }

        assertThat(leaderNotOwner.events().size() + ownerNotLeader.events().size())
            .as("STREAM_FAILOVER_REFUSED published across the leader (not owner) and the owner (not leader)")
            .isEqualTo(1);
    }

    /// Control: a single node that is both leader and events owner publishes it.
    @Test
    void v1877_control_leaderIsTheEventsOwner_publishesIt() {
        var leaderOwner = Harness.create(Harness.defaultRetention(), OWNER);

        announcerInto(leaderOwner).onOwnershipPut(committedRefusal());

        assertThat(leaderOwner.events()).hasSize(1);
    }

    private static org.pragmatica.aether.node.StreamFailoverAnnouncer announcerInto(Harness node) {
        return org.pragmatica.aether.node.StreamFailoverAnnouncer.streamFailoverAnnouncer(() -> List.of(new NodeId("node-c")),
                                                                                          event -> node.aggregator()
                                                                                                       .onStreamFailoverRefused((OperationalEvent.StreamFailoverRefused) event));
    }

    private static org.pragmatica.cluster.state.kvstore.KVStoreNotification.ValuePut<org.pragmatica.aether.slice.kvstore.AetherKey.StreamPartitionOwnershipKey, org.pragmatica.aether.slice.kvstore.AetherValue.StreamPartitionOwnershipValue> committedRefusal() {
        var a = new NodeId("node-a");
        var before = org.pragmatica.aether.slice.kvstore.AetherValue.StreamPartitionOwnershipValue.streamPartitionOwnershipValue(a,
                                                                                                                             org.pragmatica.aether.slice.generation.Epoch.epoch(1L, 1L, 1L),
                                                                                                                             1L,
                                                                                                                             org.pragmatica.hlc.HlcTimestamp.ZERO,
                                                                                                                             List.of(a),
                                                                                                                             1L);
        var key = org.pragmatica.aether.slice.kvstore.AetherKey.StreamPartitionOwnershipKey.streamPartitionOwnershipKey("orders", 0);

        return new org.pragmatica.cluster.state.kvstore.KVStoreNotification.ValuePut<>(new org.pragmatica.cluster.state.kvstore.KVCommand.Put<>(key,
                                                                                                                                                before.withFailoverRefused(true)),
                                                                                           org.pragmatica.lang.Option.some(before));
    }

    /// The ISR events are derived on EVERY node from one committed Put and published once, by the events
    /// owner only (the leader and a third node publish nothing). Both legs: the breach and the restoration.
    @Test
    void streamIsrBelowAndRestored_derivedOnEveryNode_publishedOnceByTheEventsOwner() {
        var leader = Harness.create(Harness.defaultRetention(), NOT_OWNER);
        var eventsOwner = Harness.create(Harness.defaultRetention(), OWNER);
        var third = Harness.create(Harness.defaultRetention(), NOT_OWNER);
        var a = new NodeId("node-a");
        var b = new NodeId("node-b");
        var key = StreamPartitionOwnershipKey.streamPartitionOwnershipKey("orders", 0);
        var healthy = StreamPartitionOwnershipValue.streamPartitionOwnershipValue(a, Epoch.ZERO, 1L, HlcTimestamp.ZERO, List.of(a, b), 2L);
        var below = healthy.withIsrAndFenced(List.of(a), List.of(b));
        var restored = below.withIsrAndFenced(List.of(a, b), List.of());
        var breach = new ValuePut<>(new KVCommand.Put<>(key, below), Option.some(healthy));
        var resolution = new ValuePut<>(new KVCommand.Put<>(key, restored), Option.some(below));

        for (var node : List.of(leader, eventsOwner, third)) {
            var announcer = org.pragmatica.aether.node.StreamIsrAnnouncer.streamIsrAnnouncer(_ -> 2, _ -> 2, _ -> Option.none(), (_, _) -> Option.none(), event -> {
                switch (event) {
                    case OperationalEvent.StreamIsrBelowMinimum e -> node.aggregator().onStreamIsrBelowMinimum(e);
                    case OperationalEvent.StreamIsrRestored e -> node.aggregator().onStreamIsrRestored(e);
                    default -> throw new AssertionError("unexpected " + event);
                }
            });

            announcer.onOwnershipPut(breach);
            announcer.onOwnershipPut(resolution);
        }

        assertThat(leader.events()).as("not the events owner: publishes nothing").isEmpty();
        assertThat(third.events()).isEmpty();
        assertThat(eventsOwner.events()).as("exactly one breach and one restoration, on the events owner")
                                        .extracting(ClusterEvent::type)
                                        .containsExactly("STREAM_ISR_BELOW_MINIMUM", "STREAM_ISR_RESTORED");
    }

    @Test
    void streamConfigChangeNotApplied_reachesTheEventStream_asAWarning_withItsDetails() {
        var h = Harness.create();

        h.aggregator().onStreamConfigChangeNotApplied(OperationalEvent.StreamConfigChangeNotApplied.streamConfigChangeNotApplied("orders",
                                                                                                                                 1,
                                                                                                                                 3,
                                                                                                                                 "replication factors of an existing stream cannot change",
                                                                                                                                 "cfg-id"));

        assertThat(h.events()).singleElement().satisfies(event -> {
            assertThat(event).isInstanceOf(ClusterEvent.StreamConfigChangeNotApplied.class);
            assertThat(event.type()).isEqualTo("STREAM_CONFIG_CHANGE_NOT_APPLIED");
            assertThat(event.severity()).isEqualTo(ClusterEvent.Severity.WARNING);
            assertThat(event.details()).containsEntry("stream", "orders")
                                       .containsEntry("requestedConfirmationFactor", "1")
                                       .containsEntry("effectiveConfirmationFactor", "3")
                                       .containsEntry("reason", "replication factors of an existing stream cannot change")
                                       .containsEntry("eventId", "cfg-id");
        });
    }

    /// STREAM_CONFIG_CHANGE_NOT_APPLIED is derived on every node from the committed config Put, so it is
    /// published by the events owner only: a non-owner (the leader, a third node) publishes nothing.
    @Test
    void streamConfigChangeNotApplied_derivedOnEveryNode_publishedOnlyByTheEventsOwner() {
        var eventsOwner = Harness.create(Harness.defaultRetention(), OWNER);
        var notOwner = Harness.create(Harness.defaultRetention(), NOT_OWNER);

        for (var node : List.of(eventsOwner, notOwner)) {
            node.aggregator().onStreamConfigChangeNotApplied(OperationalEvent.StreamConfigChangeNotApplied.streamConfigChangeNotApplied("orders",
                                                                                                                                      1,
                                                                                                                                      3,
                                                                                                                                      "replication factors of an existing stream cannot change",
                                                                                                                                      "cfg-id"));
        }

        assertThat(notOwner.events()).as("not the events owner: publishes nothing").isEmpty();
        assertThat(eventsOwner.events()).singleElement().isInstanceOf(ClusterEvent.StreamConfigChangeNotApplied.class);
    }

    @Test
    void streamRetentionChanged_reachesTheEventStream_asInfo_withItsDetailsAndCommittedFactsSummary() {
        var h = Harness.create();

        h.aggregator().onStreamRetentionChanged(OperationalEvent.StreamRetentionChanged.streamRetentionChanged("orders",
                                                                                                               "age=7d",
                                                                                                               "age=1d",
                                                                                                               "ret-id"));

        assertThat(h.events()).singleElement().satisfies(event -> {
            assertThat(event).isInstanceOf(ClusterEvent.StreamRetentionChanged.class);
            assertThat(event.type()).isEqualTo("STREAM_RETENTION_CHANGED");
            assertThat(event.severity()).isEqualTo(ClusterEvent.Severity.INFO);
            assertThat(event.summary()).isEqualTo("Stream orders retention bounds changed: committed age=7d -> age=1d");
            assertThat(event.details()).containsEntry("stream", "orders")
                                       .containsEntry("oldBounds", "age=7d")
                                       .containsEntry("newBounds", "age=1d")
                                       .containsEntry("eventId", "ret-id");
        });
    }

    /// STREAM_RETENTION_CHANGED is derived on every node from the committed config Put, so it is published by the
    /// events owner only: a non-owner publishes nothing.
    @Test
    void streamRetentionChanged_derivedOnEveryNode_publishedOnlyByTheEventsOwner() {
        var eventsOwner = Harness.create(Harness.defaultRetention(), OWNER);
        var notOwner = Harness.create(Harness.defaultRetention(), NOT_OWNER);

        for (var node : List.of(eventsOwner, notOwner)) {
            node.aggregator().onStreamRetentionChanged(OperationalEvent.StreamRetentionChanged.streamRetentionChanged("orders",
                                                                                                                      "age=7d",
                                                                                                                      "age=1d",
                                                                                                                      "ret-id"));
        }

        assertThat(notOwner.events()).as("not the events owner: publishes nothing").isEmpty();
        assertThat(eventsOwner.events()).singleElement().isInstanceOf(ClusterEvent.StreamRetentionChanged.class);
    }

    /// #1883 F3: during a membership change two nodes can both pass the events-owner gate and each publish the event
    /// derived from one committed Put. The event carries a deterministic `eventId` that the aggregator keeps, so the read
    /// collapses the two copies; an event with another id (another transition) stays.
    @Test
    void twoCopiesOfOneDerivedEvent_shareTheirPresetEventId_andReadAsOne() {
        var h = Harness.create();
        var isr = java.util.List.of("node-a");
        var fenced = java.util.List.of("node-b");

        h.aggregator().onStreamIsrBelowMinimum(OperationalEvent.StreamIsrBelowMinimum.streamIsrBelowMinimum("orders", 2, "node-a", isr, fenced, 2, "same-put"));
        h.aggregator().onStreamIsrBelowMinimum(OperationalEvent.StreamIsrBelowMinimum.streamIsrBelowMinimum("orders", 2, "node-a", isr, fenced, 2, "same-put"));
        h.aggregator().onStreamIsrBelowMinimum(OperationalEvent.StreamIsrBelowMinimum.streamIsrBelowMinimum("orders", 2, "node-a", isr, fenced, 2, "next-put"));
        h.aggregator().onStreamFailoverRefused(OperationalEvent.StreamFailoverRefused.streamFailoverRefused("orders", 2, "node-a", isr, fenced, "r", "refusal"));
        h.aggregator().onStreamFailoverRefused(OperationalEvent.StreamFailoverRefused.streamFailoverRefused("orders", 2, "node-a", isr, fenced, "r", "refusal"));

        assertThat(h.events()).extracting(e -> e.details().get("eventId"))
                              .as("same id read once, different id kept, failover events the same")
                              .containsExactlyInAnyOrder("same-put", "next-put", "refusal");
    }

    // --- owner-gated emit (facts every node computes for itself) ----------------------------------

    @Test
    void owner_emits() {
        var h = Harness.create(Harness.defaultRetention(), OWNER);
        h.aggregator().onConfigChanged(OperationalEvent.ConfigChanged.configChanged("retention", "node", "update", RequestOrigin.requestOrigin("op", "req-1")));
        assertThat(h.events()).hasSize(1);
    }

    @Test
    void nonOwner_suppressesEmit() {
        var h = Harness.create(Harness.defaultRetention(), NOT_OWNER);
        h.aggregator().emit(new ClusterEvent.ThresholdBreached(h.hlc().now(), ClusterEvent.Severity.WARNING, "cpu", Map.of()));
        // A fact every node computes for itself is published by the partition owner only.
        // (Cluster-canonical events — membership/leader/quorum/generation/lifecycle — are LEADER-gated;
        //  covered by the leader-gate tests below.)
        assertThat(h.events()).isEmpty();
    }

    /// Scaling and reconciliation are decided on the leader and routed in process there, so no other node raises them:
    /// an owner gate drops them whenever the leader does not own the events partition. Red on that gate.
    @Test
    void scalingFacts_raisedByLeaderThatDoesNotOwnEventsPartition_reachLogOnce() {
        var h = Harness.create(Harness.defaultRetention(), NOT_OWNER);

        h.aggregator().onScaledUp(ScalingEvent.ScaledUp.scaledUp(ROLLBACK_ARTIFACT, 1, 2));
        h.aggregator().onScaledDown(ScalingEvent.ScaledDown.scaledDown(ROLLBACK_ARTIFACT, 2, 1));
        h.aggregator().onScaleCapped(ScalingEvent.ScaleCapped.scaleCapped(ROLLBACK_ARTIFACT, 5, 3, "max-instances"));
        h.aggregator().onReconciliationAdjustment(ReconciliationAdjustment.reconciliationAdjustment(ROLLBACK_ARTIFACT, 1, 3));

        assertThat(h.events()).extracting(event -> event.getClass().getSimpleName())
                              .containsExactlyInAnyOrder("ScaleUp", "ScaleDown", "ScaleCapped", "ScaleUp");
    }

    // --- #2503: a fact raised only on the serving node is published by that node, owner or not ----

    @Test
    void configSet_servedByNonOwner_reachesLogOnce() {
        assertReachesLogOnce(NOT_OWNER, ClusterEventAggregatorTest::raiseConfigSet, ClusterEvent.ConfigChanged.class);
    }

    @Test
    void configSet_servedByOwner_reachesLogOnce() {
        assertReachesLogOnce(OWNER, ClusterEventAggregatorTest::raiseConfigSet, ClusterEvent.ConfigChanged.class);
    }

    @Test
    void configRemove_servedByNonOwner_reachesLogOnce() {
        assertReachesLogOnce(NOT_OWNER, ClusterEventAggregatorTest::raiseConfigRemove, ClusterEvent.ConfigChanged.class);
    }

    @Test
    void configRemove_servedByOwner_reachesLogOnce() {
        assertReachesLogOnce(OWNER, ClusterEventAggregatorTest::raiseConfigRemove, ClusterEvent.ConfigChanged.class);
    }

    @Test
    void blueprintDeploy_servedByNonOwner_reachesLogOnce() {
        assertReachesLogOnce(NOT_OWNER, ClusterEventAggregatorTest::raiseDeploy, ClusterEvent.BlueprintDeployed.class);
    }

    @Test
    void blueprintDeploy_servedByOwner_reachesLogOnce() {
        assertReachesLogOnce(OWNER, ClusterEventAggregatorTest::raiseDeploy, ClusterEvent.BlueprintDeployed.class);
    }

    @Test
    void blueprintDelete_servedByNonOwner_reachesLogOnce() {
        assertReachesLogOnce(NOT_OWNER, ClusterEventAggregatorTest::raiseDelete, ClusterEvent.BlueprintDeleted.class);
    }

    @Test
    void blueprintDelete_servedByOwner_reachesLogOnce() {
        assertReachesLogOnce(OWNER, ClusterEventAggregatorTest::raiseDelete, ClusterEvent.BlueprintDeleted.class);
    }

    @Test
    void accessDenied_servedByNonOwner_reachesLogOnce() {
        assertReachesLogOnce(NOT_OWNER, ClusterEventAggregatorTest::raiseAccessDenied, ClusterEvent.AccessDenied.class);
    }

    @Test
    void injectedAlert_servedByNonOwner_reachesLogOnce() {
        assertReachesLogOnce(NOT_OWNER, ClusterEventAggregatorTest::raiseInjectedAlert, ClusterEvent.AlertInjected.class);
    }

    @Test
    void injectedTrace_servedByNonOwner_reachesLogOnce() {
        assertReachesLogOnce(NOT_OWNER, ClusterEventAggregatorTest::raiseInjectedTrace, ClusterEvent.TraceInjected.class);
    }

    /// An API request served during a snapshot/resync replay is a new fact, not a replayed one.
    @Test
    void configSet_servedDuringReplay_reachesLogOnce() {
        var h = Harness.create(Harness.defaultRetention(), NOT_OWNER, () -> true);

        raiseConfigSet(h);

        assertThat(h.events()).hasSize(1);
    }

    /// The request path may name a configuration key: the record, the summary and the details show its printed form.
    @Test
    void accessDenied_masksTheSecretSegmentOfThePath() {
        var h = Harness.create();
        var denied = OperationalEvent.AccessDenied.accessDenied("viewer",
                                                                "DELETE",
                                                                "/api/config/app-http.api-keys.planted-segment",
                                                                "VIEWER",
                                                                "ADMIN",
                                                                "req-1");

        h.aggregator().onAccessDenied(denied);

        var event = h.events().getFirst();

        assertThat(denied.toString() + event.summary() + event.details()).doesNotContain("planted-segment");
        assertThat(event.summary()).contains("/api/config/app-http.api-keys.<redacted>");
        assertThat(event.details()).containsEntry("path", "/api/config/app-http.api-keys.<redacted>");
    }

    private static void assertReachesLogOnce(BooleanSupplier ownership,
                                             Consumer<Harness> raise,
                                             Class<? extends ClusterEvent> type) {
        var h = Harness.create(Harness.defaultRetention(), ownership);

        raise.accept(h);

        assertThat(h.events()).hasSize(1);
        assertThat(h.events().getFirst()).isInstanceOf(type);
    }

    private static void raiseConfigSet(Harness h) {
        h.aggregator().onConfigChanged(OperationalEvent.ConfigChanged.configChanged("retention", "node", "set", RequestOrigin.requestOrigin("api", "req-1")));
    }

    private static void raiseConfigRemove(Harness h) {
        h.aggregator().onConfigChanged(OperationalEvent.ConfigChanged.configChanged("retention", "cluster", "remove", RequestOrigin.requestOrigin("api", "req-1")));
    }

    private static void raiseDeploy(Harness h) {
        h.aggregator().onBlueprintDeployed(OperationalEvent.BlueprintDeployed.blueprintDeployed("org.example:app:1.0.0", RequestOrigin.requestOrigin("api", "req-1")));
    }

    private static void raiseDelete(Harness h) {
        h.aggregator().onBlueprintDeleted(OperationalEvent.BlueprintDeleted.blueprintDeleted("org.example:app:1.0.0", RequestOrigin.requestOrigin("api", "req-1")));
    }

    private static void raiseAccessDenied(Harness h) {
        h.aggregator().onAccessDenied(OperationalEvent.AccessDenied.accessDenied("viewer", "POST", "/api/config", "role", "viewer", "req-1"));
    }

    private static void raiseInjectedAlert(Harness h) {
        h.aggregator().emit(new ClusterEvent.AlertInjected(h.hlc().now(), ClusterEvent.Severity.INFO, "injected", Map.of()));
    }

    private static void raiseInjectedTrace(Harness h) {
        h.aggregator().emit(new ClusterEvent.TraceInjected(h.hlc().now(), ClusterEvent.Severity.INFO, "injected", Map.of()));
    }

    // --- leader-gated departure emit (#94: NODE_FAILED delivery for replacement deaths) ----------

    /// Membership FAILURES route through {@link ClusterEventAggregator#onConfirmedDeparture}. Since
    /// #926 that path is UN-gated ({@code emitLocal}); this test additionally pins that the OWNER gate
    /// does not suppress it either. The just-failed node is frequently the cluster-events partition
    /// owner, so owner-gating would suppress its own `NODE_FAILED`.
    @Test
    void leader_emitsDeparture_evenWhenNotOwner() {
        var h = Harness.create(Harness.defaultRetention(), NOT_OWNER, () -> false, LEADER);
        h.aggregator().onConfirmedDeparture(new NodeId("dead"));
        var events = h.events();
        assertThat(events).hasSize(1);
        assertThat(events.getFirst()).isInstanceOf(ClusterEvent.NodeFailed.class);
        assertThat(events.getFirst().details()).containsEntry("nodeId", "dead");
    }

    /// #926 — THE ticket, and the direct reversal of the contract this test file previously pinned.
    ///
    /// The replaced test (`nonLeader_suppressesDepartureEmit`) asserted that a non-leader observer must
    /// NOT emit `NODE_FAILED`, on the reasoning that the leader gate "is what collapses the fan-out to a
    /// single emit". That reasoning was correct about the fan-out and wrong about the cost: the FSM DEAD
    /// edge fires on EVERY node, so when NO node is leader the gate holds everywhere at once and the
    /// event is emitted NOWHERE. Measured on a five-node cluster over ten days: SWIM confirmed 8 faulty
    /// members, 1,297,717 leader-election lines were logged, and `NodeFailed` appeared 0 times.
    ///
    /// This test models the failing condition honestly. Every observer's `leaderCheck` is the CONSTANT
    /// `NOT_LEADER`, so "the cluster has no leader" is not merely true at the instant of one assertion —
    /// it holds by construction for every call in the window under test, and no election can complete
    /// behind the test's back. Owner-checks are deliberately mixed so that neither gate can be the one
    /// letting the event through.
    @Test
    void noLeaderAnywhere_stillEmitsNodeFailed_onEveryObserver() {
        var observers = List.of(Harness.create(Harness.defaultRetention(), OWNER, () -> false, NOT_LEADER),
                                Harness.create(Harness.defaultRetention(), NOT_OWNER, () -> false, NOT_LEADER),
                                Harness.create(Harness.defaultRetention(), NOT_OWNER, () -> false, NOT_LEADER));

        observers.forEach(h -> h.aggregator().onConfirmedDeparture(new NodeId("dead")));

        for (var h : observers) {
            var events = h.events();
            assertThat(events).hasSize(1);
            assertThat(events.getFirst()).isInstanceOf(ClusterEvent.NodeFailed.class);
            assertThat(events.getFirst().details()).containsEntry("nodeId", "dead");
            // `observedBy` is what makes the bounded duplication collapsible by a consumer.
            assertThat(events.getFirst().details()).containsEntry("observedBy", SELF.id());
        }
    }

    /// #926 — the replay gate is the ONE suppression that must survive un-gating. Without this, moving
    /// `NODE_FAILED` to `emitLocal` would re-publish historical departures on every snapshot/resync.
    /// `emitLocal` keeps `replayingCheck`; this pins that it still does, with no leader involved.
    @Test
    void noLeader_stillSuppressesDepartureDuringReplay() {
        var h = Harness.create(Harness.defaultRetention(), OWNER, () -> true, NOT_LEADER);
        h.aggregator().onConfirmedDeparture(new NodeId("dead"));
        assertThat(h.events()).isEmpty();
    }

    /// #926 — `LEADER_LOST` was unreachable by construction. It is emitted from the branch where
    /// `leaderId()` is EMPTY, and it went through `emitAsLeader`, so the event announcing "there is no
    /// leader" required the emitter to BE the leader. No node could ever satisfy both at once.
    @Test
    void noLeader_stillEmitsLeaderLost() {
        var h = Harness.create(Harness.defaultRetention(), NOT_OWNER, () -> false, NOT_LEADER);
        h.aggregator().onLeaderChange(LeaderNotification.leaderChange(Option.none(), false));

        var events = h.events();
        assertThat(events).hasSize(1);
        assertThat(events.getFirst()).isInstanceOf(ClusterEvent.LeaderLost.class);
        assertThat(events.getFirst().details()).containsEntry("observedBy", SELF.id());
    }

    /// `LEADER_ELECTED` stays leader-gated — the new leader is the authoritative emitter of its own
    /// election and the gate holds for it. Pinned so the #926 change is not read as "un-gate everything".
    @Test
    void nonLeader_stillSuppressesLeaderElected() {
        var h = Harness.create(Harness.defaultRetention(), OWNER, () -> false, NOT_LEADER);
        h.aggregator().onLeaderChange(LeaderNotification.leaderChange(Option.some(new NodeId("other")), false));
        assertThat(h.events()).isEmpty();
    }

    /// R5.8 (D1-react G2b): the LEADER_ELECTED verdict is the notification's `localNodeIsLeader`, not a re-read of the
    /// leader check. The check is stale (says not leader); the fresh payload says this node leads: the event is emitted.
    /// Reverting `emitAsLeader(event, localNodeIsLeader)` to the `leaderCheck` form turns this red.
    @Test
    void onLeaderChange_emitsLeaderElected_whenPayloadSaysLocalLeaderButCheckIsStale() {
        var h = Harness.create(Harness.defaultRetention(), OWNER, () -> false, NOT_LEADER);
        h.aggregator().onLeaderChange(LeaderNotification.leaderChange(Option.some(SELF), true));

        assertThat(h.events()).hasSize(1);
        assertThat(h.events().getFirst()).isInstanceOf(ClusterEvent.LeaderElected.class);
    }

    /// The mirror: the check is stale the other way (still says leader) while the payload says another node leads.
    @Test
    void onLeaderChange_suppressesLeaderElected_whenPayloadSaysNotLeaderButCheckIsStale() {
        var h = Harness.create(Harness.defaultRetention(), OWNER, () -> false, LEADER);
        h.aggregator().onLeaderChange(LeaderNotification.leaderChange(Option.some(new NodeId("other")), false));

        assertThat(h.events()).isEmpty();
    }

    /// R3 (v-2653 F3): a LeaderChange raised inside a replay burst reaches this receiver on the react executor, where
    /// `replayingCheck` reads false; the change's own `replayed` bit suppresses the historical LEADER_ELECTED. The live
    /// control is [#onLeaderChange_emitsLeaderElected_whenPayloadSaysLocalLeaderButCheckIsStale].
    @Test
    void onLeaderChange_replayedSelfElection_announcesNothing() {
        var h = Harness.create(Harness.defaultRetention(), OWNER, () -> false, LEADER);
        h.aggregator().onLeaderChange(LeaderNotification.leaderChange(Option.some(SELF), true, true));

        assertThat(h.events()).as("a replayed election is history: no LEADER_ELECTED").isEmpty();
    }

    /// R3 (v-2653 F3): the same for LEADER_LOST, which is not leader-gated, so only the replay bit can suppress it. The
    /// live control is [#noLeader_stillEmitsLeaderLost].
    @Test
    void onLeaderChange_replayedLeaderLoss_announcesNothing() {
        var h = Harness.create(Harness.defaultRetention(), NOT_OWNER, () -> false, NOT_LEADER);
        h.aggregator().onLeaderChange(LeaderNotification.leaderChange(Option.none(), false, true));

        assertThat(h.events()).as("a replayed leader loss is history: no LEADER_LOST").isEmpty();
    }

    /// #926 — `QUORUM_LOST` is the most severe event this class emits and was the least emittable: a
    /// cluster that has gone PASSIVE cannot commit through consensus and so cannot sustain a leader
    /// lease, meaning `leaderCheck` is false on every node exactly when quorum is lost.
    @Test
    void noLeader_stillEmitsQuorumLost() {
        var h = Harness.create(Harness.defaultRetention(), NOT_OWNER, () -> false, NOT_LEADER);
        h.aggregator().onQuorumStateChange(ClusterStateNotification.passive());

        var events = h.events();
        assertThat(events).hasSize(1);
        assertThat(events.getFirst()).isInstanceOf(ClusterEvent.QuorumLost.class);
        assertThat(events.getFirst().severity()).isEqualTo(ClusterEvent.Severity.CRITICAL);
    }

    /// #2014 — a node removed from the electorate by a voter reconfiguration is demoted to an observer of a
    /// live quorum. That is planned work, not quorum loss: no CRITICAL `QuorumLost`. Reverting the
    /// `demoted()` branch in `onQuorumStateChange` turns this red.
    @Test
    void demotedByReconfiguration_emitsNoQuorumLost() {
        var h = Harness.create(Harness.defaultRetention(), NOT_OWNER, () -> false, NOT_LEADER);
        h.aggregator().onQuorumStateChange(ClusterStateNotification.demotion());

        assertThat(h.events()).noneMatch(e -> e instanceof ClusterEvent.QuorumLost);
        assertThat(h.events()).isEmpty();
    }

    /// #2014 — the DRAINEE of a leader-commanded drain goes passive through its own `DrainProcedure`; that is planned
    /// work, not quorum loss. Reverting the `selfCommandedDrain` branch turns this red.
    @Test
    void commandedSelfDrain_passive_emitsNoQuorumLost() {
        var h = Harness.create(Harness.defaultRetention(), NOT_OWNER, () -> false, NOT_LEADER);
        h.aggregator().bindSelfCommandedDrain(() -> true);
        h.aggregator().onQuorumStateChange(ClusterStateNotification.passive());

        assertThat(h.events()).noneMatch(e -> e instanceof ClusterEvent.QuorumLost);
    }

    /// #2014 — the counterpart: a REAL quorum loss on a node that is NOT draining by command (a survivor during
    /// someone else's drain, or a QUORUM_LOSS self-drain) still raises CRITICAL `QuorumLost`. Blanket
    /// suppression turns this red.
    @Test
    void realQuorumLoss_whileNotSelfDrainingByCommand_stillEmitsCriticalQuorumLost() {
        var h = Harness.create(Harness.defaultRetention(), NOT_OWNER, () -> false, NOT_LEADER);
        h.aggregator().bindSelfCommandedDrain(() -> false);
        h.aggregator().onQuorumStateChange(ClusterStateNotification.passive());

        var events = h.events();
        assertThat(events).hasSize(1);
        assertThat(events.getFirst()).isInstanceOf(ClusterEvent.QuorumLost.class);
        assertThat(events.getFirst().severity()).isEqualTo(ClusterEvent.Severity.CRITICAL);
    }

    /// #2306 — an observer (a node outside the voter roster) that goes passive, for example on a catch-up resync after
    /// `triggerResync`, is not a quorum loss: QUORUM_LOST is a statement about voters. It gets a distinct WARNING
    /// instead. Counting observers (dropping the `selfIsVoter` branch) turns this red.
    @Test
    void observerPassive_emitsNoQuorumLost_butAWarningObserverLagEvent() {
        var h = Harness.create(Harness.defaultRetention(), NOT_OWNER, () -> false, NOT_LEADER);
        h.aggregator().bindSelfIsVoter(() -> false);
        h.aggregator().onQuorumStateChange(ClusterStateNotification.passive());

        var events = h.events();
        assertThat(events).noneMatch(e -> e instanceof ClusterEvent.QuorumLost);
        assertThat(events).hasSize(1);
        assertThat(events.getFirst()).isInstanceOf(ClusterEvent.OperatorWarning.class);
        assertThat(events.getFirst().severity()).isEqualTo(ClusterEvent.Severity.WARNING);
        assertThat(events.getFirst().details()).containsEntry("code", "observer-consensus-lagging");
    }

    /// #2306 — the counterpart: a voter that goes passive still raises CRITICAL `QuorumLost` and no observer-lag event.
    /// Suppressing quorum loss for every node turns this red.
    @Test
    void voterPassive_stillEmitsCriticalQuorumLost_andNoObserverLagEvent() {
        var h = Harness.create(Harness.defaultRetention(), NOT_OWNER, () -> false, NOT_LEADER);
        h.aggregator().bindSelfIsVoter(() -> true);
        h.aggregator().onQuorumStateChange(ClusterStateNotification.passive());

        var events = h.events();
        assertThat(events).hasSize(1);
        assertThat(events.getFirst()).isInstanceOf(ClusterEvent.QuorumLost.class);
        assertThat(events.getFirst().severity()).isEqualTo(ClusterEvent.Severity.CRITICAL);
    }

    /// #2306 — the roster probe is read at the time of the notification, not once at bind time.
    @Test
    void passive_readsRosterMembershipAtNotificationTime() {
        var h = Harness.create(Harness.defaultRetention(), NOT_OWNER, () -> false, NOT_LEADER);
        var voter = new java.util.concurrent.atomic.AtomicBoolean(true);
        h.aggregator().bindSelfIsVoter(voter::get);
        h.aggregator().onQuorumStateChange(ClusterStateNotification.passive());
        voter.set(false);
        h.aggregator().onQuorumStateChange(ClusterStateNotification.active());
        h.aggregator().onQuorumStateChange(ClusterStateNotification.passive());

        var events = h.events();
        assertThat(events.stream().filter(e -> e instanceof ClusterEvent.QuorumLost).count()).isEqualTo(1);
        assertThat(events.stream().filter(e -> e instanceof ClusterEvent.OperatorWarning).count()).isEqualTo(1);
    }

    /// #2306 — a voter removed by reconfiguration is already out of the roster when its demoted PASSIVE arrives (the roster
    /// is installed before the engine publishes the demotion). That is planned work and publishes nothing: gating the
    /// `demoted()` branch on voter status would let it fall through to the lag warning.
    @Test
    void demotedPassive_onANodeAlreadyOutOfTheRoster_publishesNothing() {
        var h = Harness.create(Harness.defaultRetention(), NOT_OWNER, () -> false, NOT_LEADER);
        h.aggregator().bindSelfIsVoter(() -> false);
        h.aggregator().onQuorumStateChange(ClusterStateNotification.demotion());

        assertThat(h.events()).isEmpty();
    }

    /// #2306 — same for the commanded-drain branch: a drained node that has already left the roster publishes no lag warning.
    @Test
    void commandedDrainPassive_onANodeAlreadyOutOfTheRoster_publishesNothing() {
        var h = Harness.create(Harness.defaultRetention(), NOT_OWNER, () -> false, NOT_LEADER);
        h.aggregator().bindSelfIsVoter(() -> false);
        h.aggregator().bindSelfCommandedDrain(() -> true);
        h.aggregator().onQuorumStateChange(ClusterStateNotification.passive());

        assertThat(h.events()).isEmpty();
    }

    /// #2439 — a worker that fenced itself on core absence is dissolving, not catching up: its PASSIVE raises no lag
    /// warning, so the CRITICAL `core-absence-fence` stays the last raised warning. Removing the `selfCoreAbsenceDrain`
    /// guard in `onObserverPassive` turns this red.
    @Test
    void coreAbsenceDrainPassive_onAnObserver_raisesNoLagWarning_andTheFenceStaysLastRaised() {
        var h = Harness.create(Harness.defaultRetention(), NOT_OWNER, () -> false, NOT_LEADER);
        h.aggregator().bindSelfIsVoter(() -> false);
        h.aggregator().bindSelfCoreAbsenceDrain(() -> true);
        h.aggregator().onOperatorWarning(coreAbsenceFence());
        h.aggregator().onQuorumStateChange(ClusterStateNotification.passive());

        assertThat(codes(h)).containsExactly("core-absence-fence");
        assertThat(h.aggregator().lastRaisedOperatorWarning().map(e -> e.details().get("code"))).isEqualTo(Option.some("core-absence-fence"));
    }

    /// #2439 — the control: an observer that is NOT dissolving on core absence still raises the lag warning on PASSIVE,
    /// and it does become the last raised warning. Blanket suppression of the lag warning turns this red.
    @Test
    void observerPassive_whileNotCoreAbsenceDraining_stillRaisesTheLagWarning() {
        var h = Harness.create(Harness.defaultRetention(), NOT_OWNER, () -> false, NOT_LEADER);
        h.aggregator().bindSelfIsVoter(() -> false);
        h.aggregator().bindSelfCoreAbsenceDrain(() -> false);
        h.aggregator().onOperatorWarning(coreAbsenceFence());
        h.aggregator().onQuorumStateChange(ClusterStateNotification.passive());

        assertThat(codes(h)).containsExactly("core-absence-fence", "observer-consensus-lagging");
        assertThat(h.aggregator().lastRaisedOperatorWarning().map(e -> e.details().get("code"))).isEqualTo(Option.some("observer-consensus-lagging"));
    }

    /// #3403 — the raised history keeps an earlier warning after a later one replaced it in the single most-recent slot; this
    /// is what tests that wait for a specific code read. Reading the slot here instead of the history turns this red.
    @Test
    void raisedOperatorWarnings_keepsTheEarlierWarning_whenALaterOneReplacesTheLastRaisedSlot() {
        var h = Harness.create(Harness.defaultRetention(), NOT_OWNER, () -> false, NOT_LEADER);
        h.aggregator().bindSelfIsVoter(() -> false);
        h.aggregator().bindSelfCoreAbsenceDrain(() -> false);
        h.aggregator().onOperatorWarning(coreAbsenceFence());
        h.aggregator().onQuorumStateChange(ClusterStateNotification.passive());

        assertThat(h.aggregator().lastRaisedOperatorWarning().map(e -> e.details().get("code"))).isEqualTo(Option.some("observer-consensus-lagging"));
        assertThat(h.aggregator().raisedOperatorWarnings().stream().map(e -> e.details().get("code")).toList())
            .containsExactly("core-absence-fence", "observer-consensus-lagging");
    }

    /// #2439 — the exemption is scoped to the observer branch: a VOTER whose PASSIVE arrives during a core-absence drain
    /// still raises CRITICAL `QuorumLost`. Hoisting the guard above the voter check turns this red.
    @Test
    void voterPassive_whileCoreAbsenceDraining_stillEmitsCriticalQuorumLost() {
        var h = Harness.create(Harness.defaultRetention(), NOT_OWNER, () -> false, NOT_LEADER);
        h.aggregator().bindSelfIsVoter(() -> true);
        h.aggregator().bindSelfCoreAbsenceDrain(() -> true);
        h.aggregator().onQuorumStateChange(ClusterStateNotification.passive());

        var events = h.events();
        assertThat(events).hasSize(1);
        assertThat(events.getFirst()).isInstanceOf(ClusterEvent.QuorumLost.class);
        assertThat(events.getFirst().severity()).isEqualTo(ClusterEvent.Severity.CRITICAL);
    }

    private static OperatorWarning coreAbsenceFence() {
        return OperatorWarning.operatorWarning(OperatorWarningCode.CORE_ABSENCE_FENCE, "core", "CORE ABSENCE fence firing");
    }

    /// #2306 — the recovery of the lag warning: an observer that lagged and is observing again publishes an INFO
    /// `observer-consensus-resumed`. Without it the operator sees the warning enter and never leave.
    @Test
    void observerResumed_afterALagWarning_publishesTheInfoRecovery() {
        var h = Harness.create(Harness.defaultRetention(), NOT_OWNER, () -> false, NOT_LEADER);
        h.aggregator().bindSelfIsVoter(() -> false);
        h.aggregator().onQuorumStateChange(ClusterStateNotification.passive());
        h.aggregator().onObserverResumed(ObserverResumedNotification.observerResumed(SELF));

        var events = h.events();
        assertThat(events).hasSize(2);
        assertThat(events.getLast()).isInstanceOf(ClusterEvent.OperatorWarning.class);
        assertThat(events.getLast().severity()).isEqualTo(ClusterEvent.Severity.INFO);
        assertThat(events.getLast().details()).containsEntry("code", "observer-consensus-resumed");
    }

    /// #2306 — the lag warning also closes when the lagging observer is PROMOTED to a voter (Passive -> ACTIVE): the ACTIVE
    /// branch only reported QuorumEstablished before, leaving the warning open until restart. Removing the close from the
    /// ACTIVE branch turns this red.
    @Test
    void lagWarning_isClosed_whenTheObserverIsPromotedAndPublishesActive() {
        var h = Harness.create(Harness.defaultRetention(), NOT_OWNER, () -> false, NOT_LEADER);
        h.aggregator().bindSelfIsVoter(() -> false);
        h.aggregator().onQuorumStateChange(ClusterStateNotification.passive());
        h.aggregator().onQuorumStateChange(ClusterStateNotification.active());

        assertThat(codes(h)).containsExactly("observer-consensus-lagging", "observer-consensus-resumed", null);
        assertThat(h.events().getLast()).isInstanceOf(ClusterEvent.QuorumEstablished.class);
    }

    /// #2306 — an ACTIVE on a node that never lagged publishes QuorumEstablished only, no recovery.
    @Test
    void activeWithoutALagWarning_publishesNoObserverRecovery() {
        var h = Harness.create(Harness.defaultRetention(), NOT_OWNER, () -> false, NOT_LEADER);
        h.aggregator().onQuorumStateChange(ClusterStateNotification.active());

        assertThat(h.events()).hasSize(1);
        assertThat(h.events().getFirst()).isInstanceOf(ClusterEvent.QuorumEstablished.class);
    }

    /// #2306 — the lag warning closes when the lagging node is removed from the cluster; the removal of ANOTHER node does not close it.
    @Test
    void lagWarning_isClosed_whenTheNodeItselfIsRemoved_notWhenAnotherIs() {
        var h = Harness.create(Harness.defaultRetention(), NOT_OWNER, () -> false, NOT_LEADER);
        h.aggregator().bindSelfIsVoter(() -> false);
        h.aggregator().onQuorumStateChange(ClusterStateNotification.passive());
        h.aggregator().onMembershipDecision(new MembershipDecision.NodeRemoved(new NodeId("another"), List.of(), 1L, h.hlc().now()));
        assertThat(codes(h)).as("control: another node's removal leaves the warning open").containsExactly("observer-consensus-lagging");

        h.aggregator().onMembershipDecision(new MembershipDecision.NodeRemoved(SELF, List.of(), 2L, h.hlc().now()));

        assertThat(codes(h)).containsExactly("observer-consensus-lagging", "observer-consensus-resumed");
    }

    /// #2306 — a cold-start observer adopts state without ever lagging: the engine still signals `Observing`, and the
    /// recovery layer drops it because no warning is open.
    @Test
    void observerResumed_withoutALagWarning_publishesNothing() {
        var h = Harness.create(Harness.defaultRetention(), NOT_OWNER, () -> false, NOT_LEADER);
        h.aggregator().onObserverResumed(ObserverResumedNotification.observerResumed(SELF));

        assertThat(h.events()).isEmpty();
    }

    /// #926 — the recovery half. Quorum forms BEFORE a leader is elected, so the old gate dropped this
    /// notice at the one moment it was guaranteed false. Un-gating the loss while leaving the recovery
    /// gated would be worse than fixing neither: an operator would watch the cluster enter "quorum lost"
    /// and never see it leave. A failure signal is only usable if its recovery signal is as reachable.
    @Test
    void noLeader_stillEmitsQuorumEstablished() {
        var h = Harness.create(Harness.defaultRetention(), NOT_OWNER, () -> false, NOT_LEADER);
        h.aggregator().onQuorumStateChange(ClusterStateNotification.active());

        var events = h.events();
        assertThat(events).hasSize(1);
        assertThat(events.getFirst()).isInstanceOf(ClusterEvent.QuorumEstablished.class);
    }

    /// NODE_JOINED is now LEADER-gated too (the join analog of the departure fix). The transport
    /// `PeerJoined` handshake is the source (the membership delta does not fire for a not-yet-counted
    /// JOINING replacement), but a replacement's join must not be lost just because the cluster-events
    /// partition owner did not observe its handshake — the leader (which dials every core member) emits.
    @Test
    void leader_emitsNodeJoined_evenWhenNotOwner() {
        var h = Harness.create(Harness.defaultRetention(), NOT_OWNER, () -> false, LEADER);
        h.aggregator().onPeerJoined(peerJoined("replacement", List.of(SELF, new NodeId("replacement"))));
        var events = h.events();
        assertThat(events).hasSize(1);
        assertThat(events.getFirst()).isInstanceOf(ClusterEvent.NodeJoined.class);
        assertThat(events.getFirst().details()).containsEntry("nodeId", "replacement");
    }

    @Test
    void nonLeader_suppressesNodeJoinedEmit() {
        var h = Harness.create(Harness.defaultRetention(), OWNER, () -> false, NOT_LEADER);
        h.aggregator().onPeerJoined(peerJoined("replacement", List.of(SELF, new NodeId("replacement"))));
        assertThat(h.events()).isEmpty();
    }

    /// #1573 B2: the automatic-rollback events are produced on the leader only. Under the owner gate they
    /// were lost whenever another node owned the cluster-events partition (v1608: 2 of 6 clusters).
    @Test
    void leader_emitsAutoRollbackAndSliceFailure_evenWhenNotOwner() {
        var h = Harness.create(Harness.defaultRetention(), NOT_OWNER, () -> false, LEADER);

        h.aggregator().onSliceFailure(allInstancesFailed());
        h.aggregator().onAutoRollback(autoRollbackExecuted());

        assertThat(h.events()).hasSize(2)
                              .anyMatch(ClusterEvent.SliceFailure.class::isInstance)
                              .anyMatch(ClusterEvent.AutoRollback.class::isInstance);
    }

    @Test
    void nonLeader_suppressesAutoRollbackAndSliceFailure_evenWhenOwner() {
        var h = Harness.create(Harness.defaultRetention(), OWNER, () -> false, NOT_LEADER);

        h.aggregator().onSliceFailure(allInstancesFailed());
        h.aggregator().onAutoRollback(autoRollbackExecuted());

        assertThat(h.events()).isEmpty();
    }

    /// H-3: the reconciliation event lives beside `DeploymentEvent`, so either cluster FSM can raise it. Red when the
    /// aggregator stops mapping it: an increase is SCALE_UP, a decrease SCALE_DOWN, each with its counts and trigger.
    @Test
    void reconciliationAdjustment_mapsToScaleUpAndScaleDown_withItsCounts() {
        var h = Harness.create();

        h.aggregator().onReconciliationAdjustment(ReconciliationAdjustment.reconciliationAdjustment(ROLLBACK_ARTIFACT, 1, 3));
        h.aggregator().onReconciliationAdjustment(ReconciliationAdjustment.reconciliationAdjustment(ROLLBACK_ARTIFACT, 3, 2));

        var events = h.events();

        assertThat(events).hasSize(2);
        assertThat(events.get(0)).isInstanceOf(ClusterEvent.ScaleUp.class);
        assertThat(events.get(0).details()).containsEntry("artifact", ROLLBACK_ARTIFACT.asString())
                                           .containsEntry("previousInstances", "1")
                                           .containsEntry("desiredInstances", "3")
                                           .containsEntry("trigger", "reconciliation");
        assertThat(events.get(1)).isInstanceOf(ClusterEvent.ScaleDown.class);
        assertThat(events.get(1).details()).containsEntry("previousInstances", "3")
                                           .containsEntry("desiredInstances", "2");
    }

    private static SliceFailureEvent.AllInstancesFailed allInstancesFailed() {
        return SliceFailureEvent.AllInstancesFailed.allInstancesFailed("req-1",
                                                                       ROLLBACK_ARTIFACT,
                                                                       MethodName.methodName("ping").unwrap(),
                                                                       Option.none(),
                                                                       List.of(SELF),
                                                                       Map.of(SELF, 3L),
                                                                       30_000L);
    }

    private static RollbackEvent.AutoRollbackExecuted autoRollbackExecuted() {
        return new RollbackEvent.AutoRollbackExecuted("req-1",
                                                      ROLLBACK_ARTIFACT,
                                                      Version.version("0.9.0").unwrap(),
                                                      1,
                                                      Map.of(SELF, 3L),
                                                      30_000L);
    }

    /// Lifecycle (and leader/quorum/generation) events are cluster-canonical and LEADER-gated: a
    /// non-leader (even when partition owner) must not advertise them.
    @Test
    void nonLeader_suppressesCanonicalEvent() {
        var h = Harness.create(Harness.defaultRetention(), OWNER, () -> false, NOT_LEADER);
        h.aggregator().onNodeLifecycleChanged(OperationalEvent.NodeLifecycleChanged.nodeLifecycleChanged("n1", "READY", RequestOrigin.requestOrigin("op", "req-1")));
        assertThat(h.events()).isEmpty();
    }

    /// And the same lifecycle event DOES emit on the leader even when it is not the partition owner.
    @Test
    void leader_emitsCanonicalEvent_evenWhenNotOwner() {
        var h = Harness.create(Harness.defaultRetention(), NOT_OWNER, () -> false, LEADER);
        h.aggregator().onNodeLifecycleChanged(OperationalEvent.NodeLifecycleChanged.nodeLifecycleChanged("n1", "READY", RequestOrigin.requestOrigin("op", "req-1")));
        assertThat(h.events()).hasSize(1);
        assertThat(h.events().getFirst()).isInstanceOf(ClusterEvent.NodeLifecycleChanged.class);
    }

    // --- budget exhaustion (per-node, NOT owner-gated; reconciliation #13/#15) ------------------

    private static Exhaustion createFloorExhaustion(String streamName) {
        return new Exhaustion(streamName, 4, Exhaustion.Phase.CREATE_FLOOR, 2_097_152L, 1_153_433L,
                              134_217_728L, ConsistencyMode.EVENTUAL);
    }

    private static Exhaustion growthExhaustion(String streamName) {
        return new Exhaustion(streamName, 4, Exhaustion.Phase.GROWTH, 262_144L, 0L,
                              134_217_728L, ConsistencyMode.EVENTUAL);
    }

    /// Budget exhaustion is a per-node fact: even a NON-OWNER node must report its own exhaustion via
    /// the un-gated `emitLocal` path (mirrors SelfDrainInitiated). The owner gate that suppresses
    /// consensus-derived events does NOT apply here.
    @Test
    void onStreamMemoryExceeded_emitsLocal_notOwnerGated() {
        var h = Harness.create(Harness.defaultRetention(), NOT_OWNER);
        h.aggregator().onStreamMemoryExceeded(createFloorExhaustion("orders"));

        var events = h.events();
        assertThat(events).hasSize(1);
        assertThat(events.getFirst()).isInstanceOf(ClusterEvent.StreamMemoryExceeded.class);
        assertThat(events.getFirst().severity()).isEqualTo(ClusterEvent.Severity.WARNING);
        assertThat(events.getFirst().details()).containsEntry("streamName", "orders")
                                               .containsEntry("phase", "create-floor")
                                               .containsEntry("nodeId", SELF.id());
    }

    // --- self-drain (per-node, NOT owner-gated; #565) -------------------------------------------

    private static ClusterEvent selfDrainInitiated(Harness h) {
        return new ClusterEvent.SelfDrainInitiated(h.hlc().now(),
                                                   ClusterEvent.Severity.WARNING,
                                                   "Self-drain initiated on " + SELF.id() + " (reason=QUORUM_LOSS)",
                                                   Map.of("nodeId", SELF.id(), "reason", "QUORUM_LOSS"));
    }

    /// #565 — THE regression. A self-draining node is the ONLY authoritative source for "I am
    /// self-draining", and it is by definition NOT the owner of the cluster-events partition: it is
    /// fencing itself out of a cluster whose pre-partition placement typically put partition 0 on one of
    /// the nodes it just lost. So the one event that explains why a node left must travel the un-gated
    /// path. Four doc sites already named `SelfDrainInitiated` as the exemplar for exactly this
    /// (`ClusterEvent` x2, `emitLocal`, and the budget test above) — the wiring was the one place that
    /// did not follow it, and the suppression logged at DEBUG, invisible at default INFO.
    @Test
    void emitLocal_selfDrainInitiated_notOwner_isPublished() {
        var h = Harness.create(Harness.defaultRetention(), NOT_OWNER);
        h.aggregator().emitLocal(selfDrainInitiated(h));

        var events = h.events();
        assertThat(events).hasSize(1);
        assertThat(events.getFirst()).isInstanceOf(ClusterEvent.SelfDrainInitiated.class);
        assertThat(events.getFirst().severity()).isEqualTo(ClusterEvent.Severity.WARNING);
        assertThat(events.getFirst().details()).containsEntry("nodeId", SELF.id())
                                               .containsEntry("reason", "QUORUM_LOSS");
    }

    /// The trap this fix closes, pinned so it cannot be reintroduced by "simplifying" the call site back
    /// to `emit`. The owner gate is a DIFFERENT gate from the leader gate the wiring comment rules out,
    /// and it silently drops the event for precisely the node that needs to report it.
    @Test
    void emit_selfDrainInitiated_notOwner_isSuppressed_whichIsWhyWiringUsesEmitLocal() {
        var h = Harness.create(Harness.defaultRetention(), NOT_OWNER);
        h.aggregator().emit(selfDrainInitiated(h));

        assertThat(h.events()).isEmpty();
    }

    /// An OWNER self-draining must not double-publish: `emitLocal` bypasses the owner gate rather than
    /// adding a second path, so the owner case emits exactly once.
    @Test
    void emitLocal_selfDrainInitiated_owner_isPublishedExactlyOnce() {
        var h = Harness.create(Harness.defaultRetention(), OWNER);
        h.aggregator().emitLocal(selfDrainInitiated(h));

        assertThat(h.events()).hasSize(1);
    }

    /// Rate-limit: within the 60s window per (streamName, phase) the first growth-phase exhaustion
    /// emits and subsequent ones are suppressed (a saturated growing stream must not flood the log).
    @Test
    void onStreamMemoryExceeded_rateLimitsPerStreamPhase_withinWindow() {
        var h = Harness.create(Harness.defaultRetention(), OWNER);
        h.aggregator().onStreamMemoryExceeded(growthExhaustion("hot"));
        h.aggregator().onStreamMemoryExceeded(growthExhaustion("hot"));
        h.aggregator().onStreamMemoryExceeded(growthExhaustion("hot"));

        var events = h.events();
        assertThat(events).hasSize(1);
        assertThat(events.getFirst().details()).containsEntry("phase", "growth");
    }

    /// The throttle key includes the phase, so a create-floor exhaustion is NOT suppressed by a prior
    /// growth-phase exhaustion of the same stream (distinct operator-relevant signals).
    @Test
    void onStreamMemoryExceeded_distinctPhases_notMutuallyThrottled() {
        var h = Harness.create(Harness.defaultRetention(), OWNER);
        h.aggregator().onStreamMemoryExceeded(growthExhaustion("mixed"));
        h.aggregator().onStreamMemoryExceeded(createFloorExhaustion("mixed"));

        assertThat(h.events()).hasSize(2);
    }

    // --- #1640 redelivery -----------------------------------------------------------------------

    /// The owner gate is checked when the event is produced, never on redelivery: after a failover the producing
    /// node is typically no longer the owner, and re-checking would drop the event on its only producer. Here the
    /// first publish fails (publisher not yet bound), the node then stops being the owner, and the retry still
    /// lands the event.
    @Test
    void emit_firstPublishFails_ownershipMovesAway_retryStillLands() throws InterruptedException {
        var owner = new java.util.concurrent.atomic.AtomicBoolean(true);
        var h = Harness.create(Harness.defaultRetention(), owner::get);
        var publisher = h.publisher().getAndSet(null);

        h.aggregator().emit(selfDrainInitiated(h));
        assertThat(h.aggregator().redeliveryWaiting()).as("control: the failed publish is held").isEqualTo(1);
        assertThat(h.aggregator().redeliveryFailuresByCause()).as("the unbound publisher is counted by its typed name")
                                                              .containsEntry("PUBLISHER_NOT_BOUND", 1L);

        owner.set(false);
        h.publisher().set(publisher);
        Thread.sleep(ClusterEventRedelivery.INITIAL_BACKOFF_MS + 100);
        h.aggregator().redeliverDue();

        assertThat(h.events()).hasSize(1);
        assertThat(h.aggregator().redeliveryWaiting()).isZero();
    }

    /// An event can be in the log twice (an unknown outcome that landed, then its redelivery). Both copies carry
    /// the same `details.eventId`, and a read returns one.
    @Test
    void events_sameEventLandedTwice_isReadOnce() {
        var h = Harness.create();
        var event = new ClusterEvent.AlertInjected(h.hlc().now(),
                                                   ClusterEvent.Severity.INFO,
                                                   "landed twice",
                                                   Map.of(ClusterEventIdentity.EVENT_ID, "incarnation:1"));

        h.aggregator().emitLocal(event);
        h.aggregator().emitLocal(event);

        assertThat(h.events()).hasSize(1);
        assertThat(h.aggregator().lastReadDuplicates()).as("control: both copies are in the log").isEqualTo(1);
    }

    /// #1653: the id is stamped ONCE, when the aggregator accepts the event, before the first attempt. Here the first
    /// attempt LANDS and still fails (the unknown-outcome case), and the retry lands a second copy: both copies carry
    /// the same id, and a read returns one.
    @Test
    void emit_firstAttemptLandsButFails_retryCopyHasTheSameId_andIsReadOnce() {
        var h = Harness.create();
        var real = h.publisher().get();
        var calls = new java.util.concurrent.atomic.AtomicInteger();
        var landsThenFails = FrameworkStreamPublishers.<ClusterEvent>testPublisher(SystemStreams.CLUSTER_EVENTS,
                                                                                  event -> landThenFailFirst(real, event, calls))
                                                      .unwrap();

        h.publisher().set(landsThenFails);
        h.aggregator().emitLocal(new ClusterEvent.AlertInjected(h.hlc().now(), ClusterEvent.Severity.INFO, "once", Map.of()));
        assertThat(h.aggregator().redeliveryWaiting()).as("control: the first attempt failed and is held").isEqualTo(1);

        h.aggregator().onStreamPartitionOwnershipPut(ownershipPut(SystemStreams.CLUSTER_EVENTS.asString(), 0));

        assertThat(calls.get()).as("control: two attempts").isEqualTo(2);
        assertThat(h.events()).hasSize(1);
        assertThat(h.aggregator().lastReadDuplicates()).as("control: both copies landed").isEqualTo(1);
    }

    /// #1653: the feed's read starts at the offset it is given, not at the start of the retained log, and reports
    /// where the next read starts. A whole-log read would return all five events for every offset.
    @Test
    void eventsFrom_readsFromTheGivenOffset_andReportsTheNextOne() {
        var h = Harness.create();

        for (int i = 0; i < 5; i++) {
            h.aggregator().emitLocal(new ClusterEvent.AlertInjected(h.hlc().now(), ClusterEvent.Severity.INFO, "e" + i, Map.of()));
        }

        var all = h.aggregator().eventsFrom(0).await().unwrap();
        var tail = h.aggregator().eventsFrom(3).await().unwrap();
        var none = h.aggregator().eventsFrom(5).await().unwrap();

        assertThat(all.events()).as("control: every event from offset 0").extracting(landed -> landed.event().summary())
                                .containsExactly("e0", "e1", "e2", "e3", "e4");
        assertThat(all.nextOffset()).isEqualTo(5);
        assertThat(tail.events()).extracting(landed -> landed.event().summary()).containsExactly("e3", "e4");
        assertThat(tail.nextOffset()).isEqualTo(5);
        assertThat(none.events()).isEmpty();
        assertThat(none.nextOffset()).isEqualTo(5);
    }

    /// #1653 (v1640 V6): once retention has trimmed the head of the log, a read clamped up to the tail still reports
    /// the offset after the last event it read, not `from` plus the number of events.
    @Test
    void eventsFrom_belowTheRetainedTail_nextOffsetFollowsTheLastEventRead() {
        var h = Harness.create(RetentionPolicy.retentionPolicy(5, 64L * 1024 * 1024, Long.MAX_VALUE, RetentionMode.ANY), OWNER);

        for (int i = 0; i < 12; i++) {
            h.aggregator().emitLocal(new ClusterEvent.AlertInjected(h.hlc().now(), ClusterEvent.Severity.INFO, "e" + i, Map.of()));
        }

        var page = h.aggregator().eventsFrom(0).await().unwrap();

        assertThat(page.tailOffset()).as("control: retention trimmed the head").isPositive();
        assertThat(page.events().getLast().offset()).as("control").isEqualTo(11);
        assertThat(page.nextOffset()).isEqualTo(12);
    }

    /// #1653 (v1640 V2): the production feed wiring reads the node's aggregator from its cursor, not from offset 0.
    @Test
    void feed_wiredToTheAggregator_readsFromTheCursor() {
        var h = Harness.create();
        var broadcasts = new java.util.concurrent.CopyOnWriteArrayList<String>();
        var feed = EventWebSocketPublisher.eventWebSocketPublisher(new EventWebSocketPublisherTest.CapturingHandler(broadcasts),
                                                                   h::aggregator,
                                                                   events -> String.valueOf(events.size()));

        for (int i = 0; i < 30; i++) {
            h.aggregator().emitLocal(new ClusterEvent.AlertInjected(h.hlc().now(), ClusterEvent.Severity.INFO, "e" + i, Map.of()));
        }
        feed.publish();
        h.aggregator().emitLocal(new ClusterEvent.AlertInjected(h.hlc().now(), ClusterEvent.Severity.INFO, "e30", Map.of()));
        feed.publish();

        assertThat(broadcasts).as("control: 30, then the one new event").containsExactly("30", "1");
        assertThat(h.aggregator().lastEventsFrom()).isEqualTo(30 - EventWebSocketPublisher.OVERLAP);
    }

    /// #1653: an ownership change of the cluster-events partition is counted on the page, which is what makes the feed
    /// re-read a new owner's log.
    @Test
    void onStreamPartitionOwnershipPut_clusterEventsPartition_isCountedOnThePage() {
        var h = Harness.create();
        var before = h.aggregator().eventsFrom(0).await().unwrap().ownershipChanges();

        h.aggregator().onStreamPartitionOwnershipPut(ownershipPut(SystemStreams.CLUSTER_EVENTS.asString(), 0));

        assertThat(h.aggregator().eventsFrom(0).await().unwrap().ownershipChanges()).isEqualTo(before + 1);
    }

    /// #1653 (v1640 N3): stamping copies `details`, which throws on a null value. That throw stays inside the
    /// publish's isolation: the caller is not interrupted and the event is still published, without an id.
    @Test
    void emitLocal_detailsWithANullValue_doesNotThrow_andIsPublishedWithoutAnId() {
        var h = Harness.create();
        var details = new java.util.HashMap<String, String>();

        details.put("reason", null);
        h.aggregator().emitLocal(new ClusterEvent.AlertInjected(h.hlc().now(), ClusterEvent.Severity.INFO, "null detail", details));

        assertThat(h.aggregator().redeliveryCounters()).as("handed to redelivery").containsEntry("accepted", 1L);
    }

    /// #1653, the handover limit (CTO ruling on item 8): the owner gate is each node's own view of ownership, so
    /// across a handover the old and the new owner can both raise one fact. The guarantee pinned here is
    /// AT-LEAST-ONCE: the old owner's raise, whose publish failed during the handover, is still delivered, and so
    /// is the new owner's. How many copies a read shows is deliberately not asserted.
    @Test
    void emit_ownerHandover_bothOwnersRaiseOneFact_eachRaiseIsDeliveredAtLeastOnce() throws InterruptedException {
        var manager = StreamPartitionManager.streamPartitionManager(Long.MAX_VALUE);
        var config = StreamConfig.streamConfig(SystemStreams.CLUSTER_EVENTS.asString(),
                                               1,
                                               Harness.defaultRetention(),
                                               "earliest",
                                               64L * 1024,
                                               ConsistencyMode.EVENTUAL,
                                               1);
        var publisher = SystemStreamFactories.<ClusterEvent>systemStreamPublisher(SystemStreams.CLUSTER_EVENTS, manager, CODEC, config)
                                             .unwrap();
        var consumer = SystemStreamFactories.<ClusterEvent>systemStreamConsumer(SystemStreams.CLUSTER_EVENTS, manager, CODEC, CODEC, config)
                                            .unwrap();
        var oldOwnerPublisher = new AtomicReference<FrameworkStreamPublisher<ClusterEvent>>(null);
        var oldOwner = handoverSide("old-owner", oldOwnerPublisher, consumer);
        var newOwner = handoverSide("new-owner", new AtomicReference<>(publisher), consumer);

        oldOwner.aggregator().emit(deploymentStarted(oldOwner.hlc()));
        newOwner.aggregator().emit(deploymentStarted(newOwner.hlc()));
        assertThat(oldOwner.aggregator().redeliveryWaiting()).as("control: the old owner's publish failed and is held").isEqualTo(1);

        oldOwnerPublisher.set(publisher);
        Thread.sleep(ClusterEventRedelivery.INITIAL_BACKOFF_MS + 100);
        oldOwner.aggregator().redeliverDue();

        var raisedBy = newOwner.aggregator()
                               .events()
                               .await()
                               .unwrap()
                               .stream()
                               .filter(event -> event instanceof ClusterEvent.DeploymentStarted)
                               .map(event -> event.at().nodeId().id())
                               .toList();

        assertThat(raisedBy).as("the old owner's raise is delivered").contains("old-owner");
        assertThat(raisedBy).as("the new owner's raise is delivered").contains("new-owner");
    }

    private record HandoverSide(ClusterEventAggregator aggregator, HlcClock hlc) {}

    private static HandoverSide handoverSide(String node,
                                             AtomicReference<FrameworkStreamPublisher<ClusterEvent>> publisher,
                                             FrameworkStreamConsumer<ClusterEvent> consumer) {
        var hlc = HlcClock.hlcClock(new NodeId(node));
        var aggregator = ClusterEventAggregator.clusterEventAggregator(publisher::get,
                                                                       () -> consumer,
                                                                       OWNER,
                                                                       new NodeId(node),
                                                                       hlc,
                                                                       () -> 3,
                                                                       () -> false,
                                                                       LEADER);
        return new HandoverSide(aggregator, hlc);
    }

    private static ClusterEvent deploymentStarted(HlcClock hlc) {
        return new ClusterEvent.DeploymentStarted(hlc.now(),
                                                  ClusterEvent.Severity.INFO,
                                                  "Deploying x to n1",
                                                  Map.of("artifact", "x", "nodeId", "n1"));
    }

    private static void landThenFailFirst(FrameworkStreamPublisher<ClusterEvent> real,
                                          ClusterEvent event,
                                          java.util.concurrent.atomic.AtomicInteger calls) {
        real.publish(event)
            .await();
        if (calls.incrementAndGet() == 1) {
            throw new IllegalStateException("landed, then the outcome was lost");
        }
    }

    /// #1653 round 2: `at` is not an identity. Two DISTINCT events that share `at` (one node, one millisecond,
    /// for example after a restart with a clock step) are both kept, because each is stamped with its own id.
    @Test
    void events_twoDistinctEventsWithTheSameAt_areBothKept() {
        var h = Harness.create();
        var at = h.hlc().now();

        h.aggregator().emitLocal(new ClusterEvent.AlertInjected(at, ClusterEvent.Severity.INFO, "first", Map.of()));
        h.aggregator().emitLocal(new ClusterEvent.AlertInjected(at, ClusterEvent.Severity.INFO, "second", Map.of()));

        assertThat(h.events()).extracting(ClusterEvent::summary).containsExactlyInAnyOrder("first", "second");
        assertThat(h.events()).allMatch(event -> event.details().containsKey(ClusterEventIdentity.EVENT_ID));
    }

    /// #1653 round 2: a redelivered event lands after events produced later; a read is still a timeline.
    @Test
    void events_landedOutOfAtOrder_areReadInAtOrder() {
        var h = Harness.create();
        var earlier = h.hlc().now();
        var later = h.hlc().now();

        h.aggregator().emitLocal(new ClusterEvent.AlertInjected(later, ClusterEvent.Severity.INFO, "later", Map.of()));
        h.aggregator().emitLocal(new ClusterEvent.AlertInjected(earlier, ClusterEvent.Severity.INFO, "earlier", Map.of()));

        assertThat(h.events()).extracting(ClusterEvent::summary).containsExactly("earlier", "later");
    }

    /// #1653 round 2: an ownership put for cluster-events partition 0 re-sends every held event at once, without
    /// waiting for its backoff; a put for any other stream or partition does not.
    @Test
    void onStreamPartitionOwnershipPut_clusterEventsPartition0_drainsAtOnce_otherPutsDoNot() {
        var h = Harness.create();
        var publisher = h.publisher().getAndSet(null);

        h.aggregator().emitLocal(selfDrainInitiated(h));
        h.publisher().set(publisher);

        h.aggregator().onStreamPartitionOwnershipPut(ownershipPut("orders", 0));
        h.aggregator().onStreamPartitionOwnershipPut(ownershipPut(SystemStreams.CLUSTER_EVENTS.asString(), 1));
        assertThat(h.events()).as("control: other puts do not drain").isEmpty();

        h.aggregator().onStreamPartitionOwnershipPut(ownershipPut(SystemStreams.CLUSTER_EVENTS.asString(), 0));

        assertThat(h.events()).as("drained at once, well inside the 1 s backoff").hasSize(1);
    }

    /// #1653 round 2: `redeliverDue` is what the AetherNode 1 s tick calls; once an event's backoff has passed, it
    /// re-sends it.
    @Test
    void redeliverDue_afterTheBackoff_resends() throws InterruptedException {
        var h = Harness.create();
        var publisher = h.publisher().getAndSet(null);

        h.aggregator().emitLocal(selfDrainInitiated(h));
        h.publisher().set(publisher);
        h.aggregator().redeliverDue();
        assertThat(h.events()).as("control: not yet due").isEmpty();

        Thread.sleep(ClusterEventRedelivery.INITIAL_BACKOFF_MS + 100);
        h.aggregator().redeliverDue();

        assertThat(h.events()).hasSize(1);
    }

    private static ValuePut<StreamPartitionOwnershipKey, StreamPartitionOwnershipValue> ownershipPut(String stream, int partition) {
        var epoch = Epoch.epoch(0L, 7, 3);

        return new ValuePut<>(new KVCommand.Put<>(StreamPartitionOwnershipKey.streamPartitionOwnershipKey(stream, partition),
                                                  StreamPartitionOwnershipValue.streamPartitionOwnershipValue(SELF,
                                                                                                              epoch,
                                                                                                              epoch.localCounter(),
                                                                                                              HlcTimestamp.ZERO)),
                              Option.none());
    }

    // --- operator warnings (#1574) ---------------------------------------------------------------

    private static OperatorWarning fsyncFailed(String subject) {
        return OperatorWarning.operatorWarning(OperatorWarningCode.REPLICA_FSYNC_FAILED,
                                               subject,
                                               "durability sync failed for " + subject);
    }

    /// A warning is a per-node fact, so a NON-OWNER still publishes it. The event carries the code
    /// catalogue's severity, the logged message as its summary, and the filterable details.
    /// #1200 — a code whose subject is an UNAUTHENTICATED value (a UDP source address) must not let a spoofer grow the aggregator's open set or fill
    /// the retained ring: 10,000 distinct subjects publish at most the per-code cap, count the rest as dropped, and an unrelated event raised
    /// before the flood is still retained after it. The recovery of an open subject still publishes (control).
    @Test
    void onOperatorWarning_tenThousandSpoofedSubjects_areBoundedAtTheAggregator_andUnrelatedEventsSurvive() {
        var t = new AtomicLong(1_000_000L);
        var h = clocked(t);

        h.aggregator().onOperatorWarning(OperatorWarning.operatorWarning(OperatorWarningCode.CORE_ABSENCE_FENCE, "core", "unrelated, raised before the flood"));

        for (var i = 0; i < 10_000; i++) {
            h.aggregator().onOperatorWarning(OperatorWarning.operatorWarning(OperatorWarningCode.GOSSIP_KEY_UNKNOWN_FROM_PEER,
                                                                             "10." + (i / 65_536) + "." + (i / 256 % 256) + "." + (i % 256) + ":7000",
                                                                             "spoofed"));
        }

        var events = h.events();
        var gossip = events.stream().filter(event -> "gossip-key-unknown-from-peer".equals(event.details().get("code"))).toList();

        assertThat(gossip).as("at most the per-code cap").hasSize(ClusterEventAggregator.MAX_OPEN_RECOVERABLE_PER_CODE);
        assertThat(h.aggregator().openCapDropped()).isEqualTo(10_000L - ClusterEventAggregator.MAX_OPEN_RECOVERABLE_PER_CODE);
        assertThat(h.aggregator().openRecoverableCount()).isLessThanOrEqualTo(ClusterEventAggregator.MAX_OPEN_RECOVERABLE_PER_CODE);
        assertThat(events.stream().anyMatch(event -> "core-absence-fence".equals(event.details().get("code"))))
            .as("the unrelated event is still in the retained ring")
            .isTrue();

        h.aggregator().onOperatorWarning(OperatorWarning.operatorWarning(OperatorWarningCode.GOSSIP_KEY_PEER_DECRYPTED, "10.0.0.0:7000", "repaired"));

        assertThat(h.events().stream().anyMatch(event -> "gossip-key-peer-decrypted".equals(event.details().get("code"))))
            .as("control: an open subject still gets its recovery")
            .isTrue();
    }

    /// Spoofed subjects never recover, so their marks expire by age: with the cap full of them, a real sender is dropped until they expire and
    /// is admitted (and gets its recovery) once they have.
    @Test
    void onOperatorWarning_capFullOfSpoofedMarks_aRealSenderIsAdmittedOnceTheyExpire() {
        assertThat(ClusterEventAggregator.SPOOFABLE_OPEN_TTL_MS).as("ten observer windows, pinned as a number").isEqualTo(600_000L);
        assertThat(ClusterEventAggregator.MAX_OPEN_RECOVERABLE_PER_CODE).isEqualTo(256);
        var t = new AtomicLong(1_000_000L);
        var h = clocked(t);

        for (var i = 0; i < ClusterEventAggregator.MAX_OPEN_RECOVERABLE_PER_CODE; i++) {
            h.aggregator().onOperatorWarning(OperatorWarning.operatorWarning(OperatorWarningCode.GOSSIP_KEY_UNKNOWN_FROM_PEER, "10.1." + (i / 256) + "." + (i % 256) + ":7000", "spoofed"));
        }

        t.addAndGet(ClusterEventAggregator.SPOOFABLE_OPEN_TTL_MS - 1);
        h.aggregator().onOperatorWarning(OperatorWarning.operatorWarning(OperatorWarningCode.GOSSIP_KEY_UNKNOWN_FROM_PEER, "192.168.7.7:7000", "real"));

        assertThat(h.events().stream().noneMatch(event -> "192.168.7.7:7000".equals(event.details().get("subject"))))
            .as("control: just inside the expiry the cap still holds, so the lockout is bounded by the expiry, not removed")
            .isTrue();
        assertThat(h.aggregator().openCapDropped()).isEqualTo(1L);

        t.addAndGet(2L);
        h.aggregator().onOperatorWarning(OperatorWarning.operatorWarning(OperatorWarningCode.GOSSIP_KEY_UNKNOWN_FROM_PEER, "192.168.7.7:7000", "real"));

        assertThat(h.events().stream().anyMatch(event -> "192.168.7.7:7000".equals(event.details().get("subject"))))
            .as("the spoofed marks expired, so the real stranded sender raises its event")
            .isTrue();
        assertThat(h.aggregator().openRecoverableCount()).as("the expired marks left the open set").isLessThanOrEqualTo(1);

        h.aggregator().onOperatorWarning(OperatorWarning.operatorWarning(OperatorWarningCode.GOSSIP_KEY_PEER_DECRYPTED, "192.168.7.7:7000", "repaired"));

        assertThat(h.events().stream().anyMatch(event -> "gossip-key-peer-decrypted".equals(event.details().get("code")) && "192.168.7.7:7000".equals(event.details().get("subject"))))
            .as("and gets its recovery")
            .isTrue();
    }

    /// The cap is for NEW subjects only: with it full, an already-open subject that is raised again is not counted as dropped, and it keeps its recovery.
    @Test
    void onOperatorWarning_capFull_anAlreadyOpenSubjectIsNotDropped_andKeepsItsRecovery() {
        var t = new AtomicLong(1_000_000L);
        var h = clocked(t);
        var first = "10.1.0.0:7000";

        for (var i = 0; i < ClusterEventAggregator.MAX_OPEN_RECOVERABLE_PER_CODE; i++) {
            h.aggregator().onOperatorWarning(OperatorWarning.operatorWarning(OperatorWarningCode.GOSSIP_KEY_UNKNOWN_FROM_PEER, "10.1." + (i / 256) + "." + (i % 256) + ":7000", "spoofed"));
        }

        h.aggregator().onOperatorWarning(OperatorWarning.operatorWarning(OperatorWarningCode.GOSSIP_KEY_UNKNOWN_FROM_PEER, first, "raised again"));

        assertThat(h.aggregator().openCapDropped()).as("an open subject is not a new one").isZero();

        h.aggregator().onOperatorWarning(OperatorWarning.operatorWarning(OperatorWarningCode.GOSSIP_KEY_PEER_DECRYPTED, first, "repaired"));

        assertThat(h.events().stream().anyMatch(event -> "gossip-key-peer-decrypted".equals(event.details().get("code")) && first.equals(event.details().get("subject"))))
            .as("and its recovery publishes")
            .isTrue();
    }

    /// The cap is for the code whose subject can be forged and for no other: a recoverable code with a trustworthy subject still publishes its 300th
    /// open subject, and each of them still gets its recovery.
    @Test
    void onOperatorWarning_aNonSpoofableRecoverableCode_publishesItsThreeHundredthOpenSubject() {
        var t = new AtomicLong(1_000_000L);
        var h = clocked(t);

        for (var i = 0; i < 300; i++) {
            h.aggregator().onOperatorWarning(diverged("g:s[" + i + "]"));
        }

        var diverged = h.events().stream().filter(event -> "stream-consumer-state-diverged".equals(event.details().get("code"))).toList();

        assertThat(diverged).hasSize(300);
        assertThat(h.aggregator().openCapDropped()).isZero();

        h.aggregator().onOperatorWarning(repaired("g:s[299]"));

        assertThat(h.events().stream().anyMatch(event -> "stream-consumer-state-repaired".equals(event.details().get("code")) && "g:s[299]".equals(event.details().get("subject"))))
            .as("the 300th subject gets its recovery")
            .isTrue();
    }

    @Test
    void onOperatorWarning_notOwner_emitsEventCarryingCodeAndSubject() {
        var h = Harness.create(Harness.defaultRetention(), NOT_OWNER);

        h.aggregator().onOperatorWarning(OperatorWarning.operatorWarning(OperatorWarningCode.CORE_ABSENCE_FENCE,
                                                                         "core",
                                                                         "CORE ABSENCE fence firing"));

        var events = h.events();
        assertThat(events).hasSize(1);
        assertThat(events.getFirst()).isInstanceOf(ClusterEvent.OperatorWarning.class);
        assertThat(events.getFirst().type()).isEqualTo("OPERATOR_WARNING");
        assertThat(events.getFirst().severity()).isEqualTo(ClusterEvent.Severity.CRITICAL);
        assertThat(events.getFirst().summary()).isEqualTo("CORE ABSENCE fence firing");
        assertThat(events.getFirst().details()).containsAllEntriesOf(Map.of("code", "core-absence-fence",
                                                                            "subsystem", "worker-isolation",
                                                                            "subject", "core",
                                                                            "nodeId", SELF.id(),
                                                                            "suppressedSince", "0"))
                                                .as("#1653: stamped like every other event")
                                                .containsKey(ClusterEventIdentity.EVENT_ID)
                                                .hasSize(6);
    }

    /// The flood test. A thousand raises of one `(code, subject)` inside a window publish ONE event, a
    /// different subject is not starved by the flood, and the first event after the window closes
    /// reports how many were held back.
    @Test
    void onOperatorWarning_flood_emitsOncePerWindow_andReportsTheSuppressedCount() {
        var physicalMillis = new AtomicLong(1_000_000L);
        var h = Harness.create(Harness.defaultRetention(),
                               OWNER,
                               () -> false,
                               LEADER,
                               HlcClock.hlcClock(SELF, physicalMillis::get, Long.MAX_VALUE));

        for (int i = 0; i < 1_000; i++) {
            h.aggregator().onOperatorWarning(fsyncFailed("orders[3]"));
        }
        h.aggregator().onOperatorWarning(fsyncFailed("orders[4]"));

        assertThat(h.events()).hasSize(2);

        physicalMillis.addAndGet(60_000L);
        h.aggregator().onOperatorWarning(fsyncFailed("orders[3]"));

        var events = h.events();
        assertThat(events).hasSize(3);
        assertThat(events.stream().map(event -> event.details().get("subject")).toList())
            .containsExactly("orders[3]", "orders[4]", "orders[3]");
        assertThat(events.getLast().details()).containsEntry("suppressedSince", "999");
        assertThat(events.getFirst().details()).containsEntry("suppressedSince", "0");
    }

    /// #1996: request frames the transport dropped at an offline-buffer flush reach the event stream, naming the peer, how many
    /// frames and of which message types. A point event with no recovery: the frames are already gone. A reattach flapping
    /// inside the throttle window folds into `suppressedSince` rather than flooding the stream.
    @Test
    void onOfflineFramesExpired_emitsAWarningNamingThePeerCountAndPath_andThrottlesPerPeer() {
        var h = Harness.create(Harness.defaultRetention(), NOT_OWNER);
        var peer = new NodeId("peer-1");

        h.aggregator().onOfflineFramesExpired(new NetworkServiceMessage.OfflineFramesExpired(peer, 3, Map.of("InvokeRequest", 3)));
        h.aggregator().onOfflineFramesExpired(new NetworkServiceMessage.OfflineFramesExpired(peer, 1, Map.of("HttpForwardRequest", 1)));
        h.aggregator().onOfflineFramesExpired(new NetworkServiceMessage.OfflineFramesExpired(new NodeId("peer-2"), 2, Map.of("PublishForward", 2)));

        var events = h.events();

        assertThat(events).as("one per peer per window; the second report for peer-1 is held back").hasSize(2);
        assertThat(events.getFirst()).isInstanceOf(ClusterEvent.OperatorWarning.class);
        assertThat(events.getFirst().severity()).isEqualTo(ClusterEvent.Severity.WARNING);
        assertThat(events.getFirst().details()).containsEntry("code", "offline-frames-expired")
                                               .containsEntry("subject", "peer-1");
        assertThat(events.getFirst().summary()).contains("3 buffered request frame(s)").contains("InvokeRequest=3");
        assertThat(events.getLast().details()).containsEntry("subject", "peer-2");
    }

    /// #2108: the connection-failure event reaches the cluster event stream (and its clients) with the failure's client text, never
    /// the `message()` that may carry what the cause hides.
    @Test
    void onConnectionFailed_summaryAndDetailsCarryTheCausesClientMessageNeverItsMessage() {
        var h = Harness.create(Harness.defaultRetention(), OWNER);

        h.aggregator().onConnectionFailed(new NetworkServiceMessage.ConnectionFailed(new NodeId("peer-1"), HidingCause.hidingCause()));

        var event = h.events().getFirst();

        assertThat(event).isInstanceOf(ClusterEvent.ConnectionFailed.class);
        assertThat(event.summary()).contains("inner redacted").doesNotContain(HidingCause.MARKER);
        assertThat(event.details().get("cause")).isEqualTo("inner redacted");
    }

    private record HidingCause() implements Cause {
        static final String MARKER = "SECRET-MARKER";

        static HidingCause hidingCause() {
            return new HidingCause();
        }

        @Override
        public String message() {
            return "inner " + MARKER;
        }

        @Override
        public String clientMessage() {
            return "inner redacted";
        }
    }

    private static OperatorWarning diverged(String subject) {
        return OperatorWarning.operatorWarning(OperatorWarningCode.STREAM_CONSUMER_STATE_DIVERGED, subject, "diverged " + subject);
    }

    private static OperatorWarning repaired(String subject) {
        return OperatorWarning.operatorWarning(OperatorWarningCode.STREAM_CONSUMER_STATE_REPAIRED, subject, "repaired " + subject);
    }

    /// #2306 -- the NodeDecommissioned arm of the self-leaves close; removing it leaves the lag warning open when the lagging node is
    /// decommissioned. Another node's decommission does not close it.
    @Test
    void lagWarning_isClosed_whenTheNodeItselfIsDecommissioned_notWhenAnotherIs() {
        var h = Harness.create(Harness.defaultRetention(), NOT_OWNER, () -> false, NOT_LEADER);
        h.aggregator().bindSelfIsVoter(() -> false);
        h.aggregator().onQuorumStateChange(ClusterStateNotification.passive());
        h.aggregator().onMembershipDecision(new MembershipDecision.NodeDecommissioned(new NodeId("another"), List.of(), 1L, h.hlc().now()));
        assertThat(codes(h).stream().filter(code -> code != null).toList()).as("control: another node's decommission leaves the warning open")
            .containsExactly("observer-consensus-lagging");

        h.aggregator().onMembershipDecision(new MembershipDecision.NodeDecommissioned(SELF, List.of(), 2L, h.hlc().now()));

        assertThat(codes(h).stream().filter(code -> code != null).toList()).containsExactly("observer-consensus-lagging", "observer-consensus-resumed");
    }

    // --- #2615: the three closes of a stream partition's WAL fail-stop (CTO ruling) -------------------------------------------

    private static OperatorWarning walFailStopped(String subject) {
        return OperatorWarning.operatorWarning(OperatorWarningCode.STORAGE_WAL_FAIL_STOPPED, subject, "The WAL of " + subject + " fail-stopped");
    }

    /// A replacement retires the old node through its own committed removal: the fail-stop it raised is closed by STORAGE_WAL_RETIRED,
    /// same subject, naming the departure. Another node's removal closes nothing.
    @Test
    void walFailStop_isRetired_whenTheNodeItselfIsRemoved_notWhenAnotherIs() {
        var h = Harness.create(Harness.defaultRetention(), NOT_OWNER, () -> false, NOT_LEADER);
        h.aggregator().onOperatorWarning(walFailStopped("orders[0]"));
        h.aggregator().onOperatorWarning(diverged("g:orders[0]"));
        // An open warning whose key is shorter than the fail-stop's code prefix: the retire must select by code, not cut every key.
        h.aggregator().onOperatorWarning(OperatorWarning.operatorWarning(OperatorWarningCode.STORAGE_TIER_FULL, "t1", "tier full"));
        h.aggregator().onMembershipDecision(new MembershipDecision.NodeRemoved(new NodeId("another"), List.of(), 1L, h.hlc().now()));
        assertThat(codes(h)).as("control: another node's removal leaves the fail-stop open")
                            .containsExactly("storage-wal-fail-stopped", "stream-consumer-state-diverged", "storage-tier-full");

        h.aggregator().onMembershipDecision(new MembershipDecision.NodeRemoved(SELF, List.of(), 2L, h.hlc().now()));

        assertThat(codes(h)).as("only the WAL fail-stop is retired; the unrelated open warnings are left to their own recoveries")
                            .containsExactly("storage-wal-fail-stopped",
                                             "stream-consumer-state-diverged",
                                             "storage-tier-full",
                                             "storage-wal-retired");
        var retired = h.events().getLast();
        assertThat(retired.details()).containsEntry("subject", "orders[0]");
        assertThat(retired.summary()).as("names the departure").contains(SELF.id()).contains("removed from the cluster");
    }

    /// A decommission retires every fail-stop still open on the node, each under its own subject.
    @Test
    void walFailStop_isRetired_whenTheNodeItselfIsDecommissioned_everyOpenPartition() {
        var h = Harness.create(Harness.defaultRetention(), NOT_OWNER, () -> false, NOT_LEADER);
        h.aggregator().onOperatorWarning(walFailStopped("orders[0]"));
        h.aggregator().onOperatorWarning(walFailStopped("orders[3]"));
        h.aggregator().onMembershipDecision(new MembershipDecision.NodeDecommissioned(new NodeId("another"), List.of(), 1L, h.hlc().now()));
        assertThat(codes(h)).as("control: another node's decommission retires nothing").doesNotContain("storage-wal-retired");

        h.aggregator().onMembershipDecision(new MembershipDecision.NodeDecommissioned(SELF, List.of(), 2L, h.hlc().now()));

        var retired = h.events().stream().filter(event -> "storage-wal-retired".equals(event.details().get("code"))).toList();
        assertThat(retired).extracting(event -> event.details().get("subject")).containsExactlyInAnyOrder("orders[0]", "orders[3]");
        assertThat(retired).allSatisfy(event -> assertThat(event.summary()).contains("decommissioned"));
    }

    /// A fail-stop whose first publish failed is still awaiting delivery when the node leaves: it is retired too, and the retirement
    /// follows the warning into the log once the retry lands (#752), never before it.
    @Test
    void walFailStop_awaitingDeliveryAtDeparture_isRetiredAfterTheWarningLands() throws InterruptedException {
        var h = Harness.create();
        var publisher = h.publisher().getAndSet(null);

        h.aggregator().onOperatorWarning(walFailStopped("orders[0]"));
        h.aggregator().onMembershipDecision(new MembershipDecision.NodeRemoved(SELF, List.of(), 2L, h.hlc().now()));
        h.publisher().set(publisher);
        assertThat(codes(h)).as("control: nothing is in the log yet").isEmpty();
        Thread.sleep(ClusterEventRedelivery.INITIAL_BACKOFF_MS + 100);
        h.aggregator().redeliverDue();

        assertThat(codes(h)).containsExactly("storage-wal-fail-stopped", "storage-wal-retired");
    }

    /// A crash: the crashed node publishes nothing, so its fail-stop gets no RETIRED; the NODE_FAILED its peers emit on the confirmed
    /// departure is the superseding event. A peer's own open fail-stop is not closed by it.
    @Test
    void walFailStop_crashOfTheRaisingNode_isSupersededByNodeFailed_notRetired() {
        var h = Harness.create();
        h.aggregator().onOperatorWarning(walFailStopped("orders[0]"));

        h.aggregator().onConfirmedDeparture(new NodeId("crashed-1"));

        assertThat(h.events().getLast()).isInstanceOf(ClusterEvent.NodeFailed.class);
        assertThat(h.events().getLast().details()).containsEntry("nodeId", "crashed-1");
        assertThat(codes(h)).as("no departure close for a crash, and this node's own fail-stop stays open").doesNotContain("storage-wal-retired");
    }

    /// After a restart the aggregator is new and holds no open state, yet the reopened log's STORAGE_WAL_WRITABLE must close the fail-stop
    /// the previous process raised: it closes across processes. Control: an ordinary recovery on the same fresh aggregator is refused.
    @Test
    void walWritable_onTheBootAfterARestart_isPublished_withoutTheWarningInThisProcess() {
        var booted = Harness.create();
        booted.aggregator().onOperatorWarning(OperatorWarning.operatorWarning(OperatorWarningCode.STORAGE_WAL_RETIRED, "orders[1]", "control"));
        assertThat(booted.events()).as("control: a recovery that does not close across processes is refused here").isEmpty();

        booted.aggregator().onOperatorWarning(OperatorWarning.operatorWarning(OperatorWarningCode.STORAGE_WAL_WRITABLE,
                                                                              "orders[0]",
                                                                              "the reopened WAL accepted a durable write"));

        assertThat(codes(booted)).containsExactly("storage-wal-writable");
        assertThat(booted.events().getFirst().details()).containsEntry("subject", "orders[0]");
    }

    private List<String> codes(Harness h) {
        return h.events().stream().map(event -> event.details().get("code")).toList();
    }

    /// #752: a WarningLevel.INFO code maps to ClusterEvent.Severity.INFO, not WARNING.
    @Test
    void onOperatorWarning_infoLevelCode_publishesAtInfoSeverity() {
        var h = Harness.create();

        h.aggregator().onOperatorWarning(diverged("g:orders[0]"));
        h.aggregator().onOperatorWarning(repaired("g:orders[0]"));

        assertThat(h.events().stream().map(ClusterEvent::severity).toList())
            .containsExactly(ClusterEvent.Severity.WARNING, ClusterEvent.Severity.INFO);
    }

    /// #752: a recovery with no published warning for its subject is refused, and a warning for a different subject
    /// does not stand in for it.
    @Test
    void onOperatorWarning_recoveryWithoutItsWarning_isNotPublished() {
        var h = Harness.create();

        h.aggregator().onOperatorWarning(repaired("g:orders[0]"));
        h.aggregator().onOperatorWarning(diverged("g:orders[1]"));
        h.aggregator().onOperatorWarning(repaired("g:orders[0]"));

        assertThat(codes(h)).containsExactly("stream-consumer-state-diverged");
    }

    /// #752: a recovery ends its warning's throttle window. D, R, then the condition recurs 10 s later: the recurrence is
    /// shown, and so is its recovery. The earlier version of this test expected [D, R] here: it held the recurrence back
    /// behind the first window, so a stuck recurrence left the feed's last word at "repaired" while the partition was
    /// consumed by nobody (a false all-clear), and it encoded that as the specification.
    @Test
    void onOperatorWarning_recurrenceAfterAShownRecovery_isShown_andSoIsItsRecovery() {
        var physicalMillis = new AtomicLong(1_000_000L);
        var h = Harness.create(Harness.defaultRetention(), OWNER, () -> false, LEADER,
                               HlcClock.hlcClock(SELF, physicalMillis::get, Long.MAX_VALUE));

        h.aggregator().onOperatorWarning(diverged("g:orders[0]"));
        physicalMillis.addAndGet(30_000L);
        h.aggregator().onOperatorWarning(repaired("g:orders[0]"));
        physicalMillis.addAndGet(10_000L);
        h.aggregator().onOperatorWarning(diverged("g:orders[0]"));
        physicalMillis.addAndGet(60_000L);
        h.aggregator().onOperatorWarning(repaired("g:orders[0]"));

        assertThat(codes(h)).containsExactly("stream-consumer-state-diverged",
                                             "stream-consumer-state-repaired",
                                             "stream-consumer-state-diverged",
                                             "stream-consumer-state-repaired");
    }

    /// #1720: the slice-floor pair through the REAL aggregator. refuse, admit 30 s later, refuse again 10 s after that:
    /// all three reach the feed. Without the recovery clearing the refusal's 60 s window the second refusal is held back
    /// and the feed's last word is "admitted" while the target is refused.
    @Test
    void onOperatorWarning_sliceFloorRefuseAdmitRefuse_allThreeAreShown() {
        var physicalMillis = new AtomicLong(1_000_000L);
        var h = Harness.create(Harness.defaultRetention(), OWNER, () -> false, LEADER,
                               HlcClock.hlcClock(SELF, physicalMillis::get, Long.MAX_VALUE));

        h.aggregator().onOperatorWarning(floor(OperatorWarningCode.SLICE_FLOOR_DRAIN_REFUSED, "node-2"));
        physicalMillis.addAndGet(30_000L);
        h.aggregator().onOperatorWarning(floor(OperatorWarningCode.SLICE_FLOOR_DRAIN_ADMITTED, "node-2"));
        physicalMillis.addAndGet(10_000L);
        h.aggregator().onOperatorWarning(floor(OperatorWarningCode.SLICE_FLOOR_DRAIN_REFUSED, "node-2"));

        assertThat(codes(h)).containsExactly("slice-floor-drain-refused", "slice-floor-drain-admitted", "slice-floor-drain-refused");
    }

    private static OperatorWarning floor(OperatorWarningCode code, String subject) {
        return OperatorWarning.operatorWarning(code, subject, code.code() + " " + subject);
    }

    /// #752: a repeat of an open warning is still throttled, and its one recovery is still published.
    @Test
    void onOperatorWarning_repeatOfAnOpenWarning_isThrottled_andClosedByOneRecovery() {
        var physicalMillis = new AtomicLong(1_000_000L);
        var h = Harness.create(Harness.defaultRetention(), OWNER, () -> false, LEADER,
                               HlcClock.hlcClock(SELF, physicalMillis::get, Long.MAX_VALUE));

        h.aggregator().onOperatorWarning(diverged("g:orders[0]"));
        physicalMillis.addAndGet(10_000L);
        h.aggregator().onOperatorWarning(diverged("g:orders[0]"));
        h.aggregator().onOperatorWarning(repaired("g:orders[0]"));

        assertThat(codes(h)).containsExactly("stream-consumer-state-diverged", "stream-consumer-state-repaired");
    }

    /// #752: the recovery is released only after its warning is in the log. Here the warning's first publish fails and
    /// the recovery arrives while it is held: the recovery waits, and follows the warning once the retry lands.
    @Test
    void onOperatorWarning_recoveryWhileItsWarningIsHeldForRedelivery_followsTheWarning() throws InterruptedException {
        var h = Harness.create();
        var publisher = h.publisher().getAndSet(null);

        h.aggregator().onOperatorWarning(diverged("g:orders[0]"));
        h.aggregator().onOperatorWarning(repaired("g:orders[0]"));
        h.publisher().set(publisher);
        assertThat(codes(h)).as("control: nothing is in the log yet").isEmpty();
        Thread.sleep(ClusterEventRedelivery.INITIAL_BACKOFF_MS + 100);
        h.aggregator().redeliverDue();

        assertThat(codes(h)).containsExactly("stream-consumer-state-diverged", "stream-consumer-state-repaired");
    }

    /// #752: a warning that redelivery gives up on was never shown, so a recovery held for it is dropped, and the log
    /// never carries a recovery without its warning. Without the hold, the recovery was published at once and the
    /// warning then lost to overflow.
    @Test
    void onOperatorWarning_recoveryWhoseWarningIsGivenUp_isNotPublished() throws InterruptedException {
        var h = Harness.create();
        var publisher = h.publisher().getAndSet(null);

        h.aggregator().onOperatorWarning(diverged("g:orders[0]"));
        h.aggregator().onOperatorWarning(repaired("g:orders[0]"));
        for (int i = 0; i < ClusterEventRedelivery.CAPACITY; i++) {
            h.aggregator().onOperatorWarning(fsyncFailed("orders[" + i + "]"));
        }
        assertThat(h.aggregator().redeliveryDropped()).as("control: the diverged event was dropped by overflow")
                                                      .containsEntry("overflow", 1L);
        h.publisher().set(publisher);
        Thread.sleep(ClusterEventRedelivery.INITIAL_BACKOFF_MS + 100);
        h.aggregator().redeliverDue();

        assertThat(codes(h)).as("the held fsync warnings landed (control), and neither diverged nor repaired did")
                            .isNotEmpty()
                            .doesNotContain("stream-consumer-state-diverged", "stream-consumer-state-repaired");
    }

    /// #752: the recovery of a published warning is published even when it comes late. Independent windows swallowed
    /// the second recovery here (its window, opened by the first, was still shut) though its warning was shown.
    @Test
    void onOperatorWarning_recoveryOfAPublishedWarning_isNotThrottledAway() {
        var physicalMillis = new AtomicLong(1_000_000L);
        var h = Harness.create(Harness.defaultRetention(), OWNER, () -> false, LEADER,
                               HlcClock.hlcClock(SELF, physicalMillis::get, Long.MAX_VALUE));

        h.aggregator().onOperatorWarning(diverged("g:orders[0]"));
        physicalMillis.addAndGet(30_000L);
        h.aggregator().onOperatorWarning(repaired("g:orders[0]"));
        physicalMillis.addAndGet(35_000L);
        h.aggregator().onOperatorWarning(diverged("g:orders[0]"));
        physicalMillis.addAndGet(5_000L);
        h.aggregator().onOperatorWarning(repaired("g:orders[0]"));

        assertThat(codes(h)).containsExactly("stream-consumer-state-diverged",
                                             "stream-consumer-state-repaired",
                                             "stream-consumer-state-diverged",
                                             "stream-consumer-state-repaired");
    }

    /// #752: one published warning allows one recovery.
    @Test
    void onOperatorWarning_secondRecoveryForOneWarning_isNotPublished() {
        var h = Harness.create();

        h.aggregator().onOperatorWarning(diverged("g:orders[0]"));
        h.aggregator().onOperatorWarning(repaired("g:orders[0]"));
        h.aggregator().onOperatorWarning(repaired("g:orders[0]"));

        assertThat(codes(h)).containsExactly("stream-consumer-state-diverged", "stream-consumer-state-repaired");
    }

    /// #752: a warning whose publish was dropped (replay) was never shown, so a recovery for it is refused.
    @Test
    void onOperatorWarning_recoveryOfAnUnpublishedWarning_isNotPublished() {
        var replaying = new java.util.concurrent.atomic.AtomicBoolean(true);
        var h = Harness.create(Harness.defaultRetention(), OWNER, replaying::get, LEADER, HlcClock.hlcClock(SELF, () -> 1_000_000L, Long.MAX_VALUE));

        h.aggregator().onOperatorWarning(diverged("g:orders[0]"));
        replaying.set(false);
        h.aggregator().onOperatorWarning(repaired("g:orders[0]"));

        assertThat(h.events()).isEmpty();
    }

    /// #2062 (ruling e9959fa6d(5)): the termination recovery closes a warning another node raised. A new leader inherits the open mark from the
    /// replicated store and confirms it; its own event layer never saw the warning, which the previous leader's published. The code says its open state is
    /// held by the cluster, so the recovery is published, once.
    @Test
    void onOperatorWarning_aClusterWideRecovery_isPublishedByANodeThatDidNotRaiseTheWarning() {
        var successor = Harness.create();

        successor.aggregator().onOperatorWarning(OperatorWarning.operatorWarning(OperatorWarningCode.INSTANCE_TERMINATION_CONFIRMED,
                                                                                "core-old",
                                                                                "confirmed"));

        assertThat(codes(successor)).containsExactly("instance-termination-confirmed");
    }

    /// #2825 (v3046 PROBE3): the abandoned-data warning is raised by boot N and the recovery by boot N+1, a fresh process whose aggregator never saw
    /// the warning. The code closes across nodes, so the fresh aggregator publishes the recovery, once.
    @Test
    void onOperatorWarning_anAbandonedStreamDataRecovery_isPublishedByAFreshAggregatorOfALaterBoot() {
        var laterBoot = Harness.create();

        laterBoot.aggregator().onOperatorWarning(OperatorWarning.operatorWarning(OperatorWarningCode.STREAM_DATA_ABANDONED_CLEARED,
                                                                                 "/data/root",
                                                                                 "clear"));

        assertThat(codes(laterBoot)).containsExactly("stream-data-abandoned-cleared");
    }

    /// #2825 (v3046c ruling 2): the key is code + subject and the subject carries the node id, so node B's clear closes only B's warning, even when
    /// both nodes use one data-root path; A's stays open until A's own clear.
    @Test
    void onOperatorWarning_anAbandonedStreamDataClearOfOneNode_leavesTheOtherNodesWarningOpen() {
        var h = Harness.create();

        h.aggregator().onOperatorWarning(abandoned(OperatorWarningCode.STREAM_DATA_ABANDONED, "node-a@/data/root"));
        h.aggregator().onOperatorWarning(abandoned(OperatorWarningCode.STREAM_DATA_ABANDONED, "node-b@/data/root"));
        h.aggregator().onOperatorWarning(abandoned(OperatorWarningCode.STREAM_DATA_ABANDONED_CLEARED, "node-b@/data/root"));

        assertThat(h.aggregator().openRecoverableCount()).as("node-a's warning stays open").isEqualTo(1);
        h.aggregator().onOperatorWarning(abandoned(OperatorWarningCode.STREAM_DATA_ABANDONED_CLEARED, "node-a@/data/root"));
        assertThat(h.aggregator().openRecoverableCount()).isZero();
    }

    private static OperatorWarning abandoned(OperatorWarningCode code, String subject) {
        return OperatorWarning.operatorWarning(code, subject, "text");
    }

    /// F1 (v2803): the owner of the cluster events may have moved or restarted since the ESCALATED was raised; the successor holds no open state
    /// but the committed run state closes the incident, so the recovery is published, once.
    @Test
    void onOperatorWarning_aWorkflowResolution_isPublishedByANodeThatDidNotRaiseTheEscalation() {
        var successor = Harness.create();

        successor.aggregator().onOperatorWarning(OperatorWarning.operatorWarning(OperatorWarningCode.WORKFLOW_RESOLVED,
                                                                                "wf-0123",
                                                                                "outcome FAILED"));

        assertThat(codes(successor)).containsExactly("workflow-resolved");
    }

    /// Control: only a code that says so is published without a warning of this node. Every other recovery still needs the warning it closes.
    @Test
    void onOperatorWarning_anOrdinaryRecovery_stillNeedsTheWarningItCloses() {
        var successor = Harness.create();

        successor.aggregator().onOperatorWarning(repaired("g:orders[0]"));

        assertThat(successor.events()).isEmpty();
        assertThat(java.util.Arrays.stream(OperatorWarningCode.values()).filter(OperatorWarningCode::closesAcrossNodes).toList())
            .containsExactlyInAnyOrder(new OperatorWarningCode[]{
                OperatorWarningCode.BACKUP_STOP_FLUSH_RECOVERED,
                OperatorWarningCode.INSTANCE_TERMINATION_CONFIRMED,
                OperatorWarningCode.INSTANCE_TERMINATION_REJOINED,
                OperatorWarningCode.INSTANCE_TERMINATION_CLEARED,
                OperatorWarningCode.COMMUNITY_PLACEMENT_RESUMED,
                OperatorWarningCode.COMMUNITY_PLACEMENT_CLEARED,
                OperatorWarningCode.STORAGE_WAL_WRITABLE,
                OperatorWarningCode.WORKFLOW_RESOLVED,
                // CTO ruling A2 on #2831 (O3): the FSM2 recoveries whose open condition is committed state
                OperatorWarningCode.DEPARTURE_INFERRED_REVERSED,
                OperatorWarningCode.DEPARTURE_INFERRED_CONFIRMED,
                OperatorWarningCode.SLICE_UNRESPONSIVE_EXPIRED,
                // #2834: the leader-local FSM2 families commit their open set (FsmWarningKey)
                OperatorWarningCode.DEPARTURE_BREAKER_CLEARED,
                OperatorWarningCode.PLACEMENT_VALID,
                OperatorWarningCode.JOIN_MATCHED,
                OperatorWarningCode.RETRY_EXHAUSTED_SETTLED,
                OperatorWarningCode.SCHEMA_HOLD_CLEARED,
                OperatorWarningCode.SCHEMA_STATUS_READABLE,
                OperatorWarningCode.SCHEMA_MIGRATION_PROGRESSED,
                OperatorWarningCode.STRAY_INSTANCE_REMOVED,
                OperatorWarningCode.WORKER_ABSENCE_JUDGEABLE,
                OperatorWarningCode.WORKER_COMMUNITY_POLICY_MATCHED,
                OperatorWarningCode.COMMUNITY_GROWTH_RESUMED,
                OperatorWarningCode.COMMUNITY_ASSIGNMENT_PLACED,
                OperatorWarningCode.APPLY_DEADLINE_CLEARED,
                OperatorWarningCode.PLACEMENT_AUDIENCE_AVAILABLE,
                // #2825: the warning belongs to an earlier boot; the raiser's marker file owns "is it open"
                OperatorWarningCode.STREAM_DATA_ABANDONED_CLEARED,
                // #2015: a new leader reads the open refusal from the retained event log
                OperatorWarningCode.SLICE_FLOOR_DRAIN_ADMITTED,
            });
    }

    /// #2015: the retained log answers whether a refusal is open: the LAST of the pair about the subject decides.
    @Test
    void openInLog_answersByTheLastEventOfThePairAboutTheSubject() {
        var physicalMillis = new AtomicLong(1_000_000L);
        var h = Harness.create(Harness.defaultRetention(), OWNER, () -> false, LEADER,
                               HlcClock.hlcClock(SELF, physicalMillis::get, Long.MAX_VALUE));

        assertThat(refusalOpen(h, "node-2")).as("nothing logged").isFalse();
        h.aggregator().onOperatorWarning(floor(OperatorWarningCode.SLICE_FLOOR_DRAIN_REFUSED, "node-2"));
        assertThat(refusalOpen(h, "node-2")).isTrue();
        assertThat(refusalOpen(h, "node-3")).as("another subject").isFalse();
        physicalMillis.addAndGet(1_000L);
        h.aggregator().onOperatorWarning(floor(OperatorWarningCode.SLICE_FLOOR_DRAIN_ADMITTED, "node-2"));
        assertThat(refusalOpen(h, "node-2")).isFalse();
    }

    /// #2015: another leader closed the refusal this node raised. After reading that, this node's own refusal window is gone, so
    /// its next refusal of the same target is published inside the 60 s of the first.
    @Test
    void openInLog_recoveryOfAnotherNode_dropsTheRefusalWindowOfThisOne() {
        var physicalMillis = new AtomicLong(1_000_000L);
        var h = Harness.create(Harness.defaultRetention(), OWNER, () -> false, LEADER,
                               HlcClock.hlcClock(SELF, physicalMillis::get, Long.MAX_VALUE));
        var otherLeader = ClusterEventAggregator.clusterEventAggregator(h.publisher()::get,
                                                                       () -> null,
                                                                       OWNER,
                                                                       SELF,
                                                                       h.hlc(),
                                                                       () -> 1,
                                                                       () -> false,
                                                                       LEADER);
        h.aggregator().onOperatorWarning(floor(OperatorWarningCode.SLICE_FLOOR_DRAIN_REFUSED, "node-2"));
        physicalMillis.addAndGet(10_000L);
        otherLeader.onOperatorWarning(floor(OperatorWarningCode.SLICE_FLOOR_DRAIN_ADMITTED, "node-2"));
        physicalMillis.addAndGet(10_000L);

        assertThat(refusalOpen(h, "node-2")).isFalse();
        h.aggregator().onOperatorWarning(floor(OperatorWarningCode.SLICE_FLOOR_DRAIN_REFUSED, "node-2"));

        assertThat(codes(h)).containsExactly("slice-floor-drain-refused", "slice-floor-drain-admitted", "slice-floor-drain-refused");
    }

    @Test
    void openInLog_beforeTheLogIsBound_fails() {
        var h = Harness.create();
        var unbound = ClusterEventAggregator.clusterEventAggregator(h.publisher()::get,
                                                                   () -> null,
                                                                   OWNER,
                                                                   SELF,
                                                                   h.hlc(),
                                                                   () -> 1,
                                                                   () -> false,
                                                                   LEADER);

        assertThat(unbound.openInLog(OperatorWarningCode.SLICE_FLOOR_DRAIN_REFUSED,
                                     OperatorWarningCode.SLICE_FLOOR_DRAIN_ADMITTED,
                                     "node-2")
                          .await()
                          .isFailure()).isTrue();
    }

    /// #4398: a leader closes the stored-configuration warning that the node of the earlier leader raised. It never raised the warning
    /// itself, so the log shows the warning twice and then ends in the recovery.
    @Test
    void raiseClosing_storedConfigWarningOfAnotherNode_theLogEndsInTheRecovery() {
        var physicalMillis = new AtomicLong(1_000_000L);
        var h = Harness.create(Harness.defaultRetention(), OWNER, () -> false, LEADER,
                               HlcClock.hlcClock(SELF, physicalMillis::get, Long.MAX_VALUE));
        var earlierLeader = ClusterEventAggregator.clusterEventAggregator(h.publisher()::get,
                                                                         () -> null,
                                                                         OWNER,
                                                                         SELF,
                                                                         h.hlc(),
                                                                         () -> 1,
                                                                         () -> false,
                                                                         LEADER);
        var warning = storedConfig(OperatorWarningCode.STORED_CLUSTER_CONFIG_UNREADABLE);
        earlierLeader.onOperatorWarning(warning);
        assertThat(storedConfigWarningOpen(h)).as("control").isTrue();

        assertThat(h.aggregator()
                    .raiseClosing(warning, storedConfig(OperatorWarningCode.STORED_CLUSTER_CONFIG_READABLE))
                    .await()
                    .unwrap()).isTrue();

        assertThat(storedConfigWarningOpen(h)).isFalse();
        assertThat(codes(h)).containsExactly("stored-cluster-config-unreadable", "stored-cluster-config-unreadable", "stored-cluster-config-readable");
    }

    private static OperatorWarning storedConfig(OperatorWarningCode code) {
        return OperatorWarning.operatorWarning(code, "cluster-config", "text");
    }

    private static boolean storedConfigWarningOpen(Harness h) {
        return h.aggregator()
                .openInLog(OperatorWarningCode.STORED_CLUSTER_CONFIG_UNREADABLE,
                           OperatorWarningCode.STORED_CLUSTER_CONFIG_READABLE,
                           "cluster-config")
                .await()
                .unwrap();
    }

    private static boolean refusalOpen(Harness h, String subject) {
        return h.aggregator()
                .openInLog(OperatorWarningCode.SLICE_FLOOR_DRAIN_REFUSED, OperatorWarningCode.SLICE_FLOOR_DRAIN_ADMITTED, subject)
                .await()
                .unwrap();
    }

    /// #241: a parked placement operation is kept by the next leader, so either of its recoveries may come from a node that never raised the
    /// warning, and each is its own event.
    @Test
    void onOperatorWarning_theParkedPlacementRecoveries_arePublishedByANodeThatDidNotRaiseTheWarning() {
        var successor = Harness.create();

        successor.aggregator().onOperatorWarning(OperatorWarning.operatorWarning(OperatorWarningCode.COMMUNITY_PLACEMENT_CLEARED, "stable", "cleared by alice"));
        successor.aggregator().onOperatorWarning(OperatorWarning.operatorWarning(OperatorWarningCode.COMMUNITY_PLACEMENT_RESUMED, "other", "left DRAIN_UNCERTAIN"));

        assertThat(codes(successor)).containsExactly("community-placement-cleared", "community-placement-resumed");
    }

    /// Amendment B: the rejoin resolution closes the previous leader's warning the same way, and is a different event from a confirmation.
    @Test
    void onOperatorWarning_theRejoinResolution_isPublishedByANodeThatDidNotRaiseTheWarning() {
        var successor = Harness.create();

        successor.aggregator().onOperatorWarning(OperatorWarning.operatorWarning(OperatorWarningCode.INSTANCE_TERMINATION_REJOINED, "core-old", "rejoined"));

        assertThat(codes(successor)).containsExactly("instance-termination-rejoined");
    }

    /// An operator clear closes the open warning cluster-wide: a node that never raised the warning publishes the clear, and it is its own event.
    @Test
    void onOperatorWarning_theOperatorClear_isPublishedByANodeThatDidNotRaiseTheWarning() {
        var successor = Harness.create();

        successor.aggregator().onOperatorWarning(OperatorWarning.operatorWarning(OperatorWarningCode.INSTANCE_TERMINATION_CLEARED, "core-old", "cleared by alice"));

        assertThat(codes(successor)).containsExactly("instance-termination-cleared");
    }

    private static final String CRON_TASK = "cache/org.example:my-slice:1.0.0/cleanup";

    private static OperationalEvent.ScheduledTaskOutcomeUnknown unknownOutcome(String eventId, long fireAt) {
        return OperationalEvent.ScheduledTaskOutcomeUnknown.scheduledTaskOutcomeUnknown(CRON_TASK, "node-a", fireAt, eventId);
    }

    private static OperationalEvent.ScheduledTaskOutcomeRestored restoredOutcome(String eventId, String outcome) {
        return OperationalEvent.ScheduledTaskOutcomeRestored.scheduledTaskOutcomeRestored(CRON_TASK, "node-a", outcome, "late-answer", eventId);
    }

    private Harness harnessWithClock(AtomicLong physicalMillis) {
        return Harness.create(Harness.defaultRetention(),
                              OWNER,
                              () -> false,
                              LEADER,
                              HlcClock.hlcClock(SELF, physicalMillis::get, Long.MAX_VALUE));
    }

    /// #1723: an UNKNOWN and its RESTORED reach the stream as typed events: WARNING, then INFO carrying the late
    /// outcome and the fire time of the UNKNOWN it closes.
    @Test
    void scheduledTaskOutcome_unknownThenRestored_reachTheStream_withTaskFireTimeAndLateOutcome() {
        var h = Harness.create();

        h.aggregator().onScheduledTaskOutcomeUnknown(unknownOutcome("unknown-id", 777L));
        h.aggregator().onScheduledTaskOutcomeRestored(restoredOutcome("restored-id", "executed"));

        var events = h.events();

        assertThat(events).hasSize(2);
        assertThat(events.get(0)).isInstanceOf(ClusterEvent.ScheduledTaskOutcomeUnknown.class);
        assertThat(events.get(0).type()).isEqualTo("SCHEDULED_TASK_OUTCOME_UNKNOWN");
        assertThat(events.get(0).severity()).isEqualTo(ClusterEvent.Severity.WARNING);
        assertThat(events.get(0).details()).containsEntry("task", CRON_TASK)
                                           .containsEntry("node", "node-a")
                                           .containsEntry("fireAt", "777")
                                           .containsEntry("eventId", "unknown-id");
        assertThat(events.get(1)).isInstanceOf(ClusterEvent.ScheduledTaskOutcomeRestored.class);
        assertThat(events.get(1).type()).isEqualTo("SCHEDULED_TASK_OUTCOME_RESTORED");
        assertThat(events.get(1).severity()).isEqualTo(ClusterEvent.Severity.INFO);
        assertThat(events.get(1).details()).containsEntry("task", CRON_TASK)
                                           .containsEntry("fireAt", "777")
                                           .containsEntry("outcome", "executed")
                                           .containsEntry("late", "true")
                                           .containsEntry("eventId", "restored-id");
    }

    /// #1723 no false all-clear: a RESTORED whose UNKNOWN the window held back is never announced, and neither is the
    /// held UNKNOWN once the sweep runs: the operator is told nothing about a condition that came and went inside the
    /// window.
    @Test
    void scheduledTaskOutcome_unknownHeldByTheWindow_thenResolved_announcesNothing() {
        var physicalMillis = new AtomicLong(1_000_000L);
        var h = harnessWithClock(physicalMillis);

        h.aggregator().onScheduledTaskOutcomeUnknown(unknownOutcome("first", 1L));
        h.aggregator().onScheduledTaskOutcomeRestored(restoredOutcome("first-restored", "executed"));
        physicalMillis.addAndGet(10_000L);
        h.aggregator().onScheduledTaskOutcomeUnknown(unknownOutcome("second", 2L));
        h.aggregator().onScheduledTaskOutcomeRestored(restoredOutcome("second-restored", "failed"));
        physicalMillis.addAndGet(60_000L);
        h.aggregator().announceHeldScheduledOutcomes();

        assertThat(h.events()).as("the first pair only: the second was held, then resolved").hasSize(2);
        assertThat(h.events().stream().map(event -> event.details().get("eventId")).toList())
            .containsExactly("first", "first-restored");
    }

    /// #1723: an UNKNOWN the window held back that PERSISTS is announced once the window has closed, and its RESTORED
    /// then follows. Before the window closes the sweep announces nothing.
    @Test
    void scheduledTaskOutcome_unknownHeldByTheWindow_stillUnknownAfterIt_isAnnouncedBySweep() {
        var physicalMillis = new AtomicLong(1_000_000L);
        var h = harnessWithClock(physicalMillis);

        h.aggregator().onScheduledTaskOutcomeUnknown(unknownOutcome("first", 1L));
        h.aggregator().onScheduledTaskOutcomeRestored(restoredOutcome("first-restored", "executed"));
        physicalMillis.addAndGet(10_000L);
        h.aggregator().onScheduledTaskOutcomeUnknown(unknownOutcome("second", 2L));
        h.aggregator().announceHeldScheduledOutcomes();

        assertThat(h.events()).as("inside the window the second UNKNOWN stays held").hasSize(2);

        physicalMillis.addAndGet(50_000L);
        h.aggregator().announceHeldScheduledOutcomes();
        h.aggregator().announceHeldScheduledOutcomes();

        var events = h.events();

        assertThat(events).as("announced once the window closed, and only once").hasSize(3);
        assertThat(events.getLast().details()).containsEntry("eventId", "second").containsEntry("fireAt", "2");

        h.aggregator().onScheduledTaskOutcomeRestored(restoredOutcome("second-restored", "failed"));

        assertThat(h.events()).hasSize(4);
        assertThat(h.events().getLast().details()).containsEntry("outcome", "failed").containsEntry("fireAt", "2");
    }

    /// #1723 N1: the periodic edge. `AetherNode` schedules `evictIdleThrottleWindows` once a minute; it is what runs the
    /// sweep that announces a held UNKNOWN, so the sweep must be reachable through it, not only when called directly.
    @Test
    void scheduledTaskOutcome_heldUnknown_isAnnouncedByThePeriodicEvictionTick() {
        var physicalMillis = new AtomicLong(1_000_000L);
        var h = harnessWithClock(physicalMillis);

        h.aggregator().onScheduledTaskOutcomeUnknown(unknownOutcome("first", 1L));
        h.aggregator().onScheduledTaskOutcomeRestored(restoredOutcome("first-restored", "executed"));
        physicalMillis.addAndGet(10_000L);
        h.aggregator().onScheduledTaskOutcomeUnknown(unknownOutcome("second", 2L));
        physicalMillis.addAndGet(50_000L);
        h.aggregator().evictIdleThrottleWindows();

        assertThat(h.events()).hasSize(3);
        assertThat(h.events().getLast().details()).containsEntry("eventId", "second");
    }

    /// A RESTORED because a LATER fire completed says so: `late` is false.
    @Test
    void scheduledTaskOutcome_restoredByALaterFire_isNotMarkedLate() {
        var h = Harness.create();

        h.aggregator().onScheduledTaskOutcomeUnknown(unknownOutcome("u", 5L));
        h.aggregator().onScheduledTaskOutcomeRestored(OperationalEvent.ScheduledTaskOutcomeRestored.scheduledTaskOutcomeRestored(CRON_TASK,
                                                                                                                                   "node-a",
                                                                                                                                   "failed",
                                                                                                                                   "later-fire",
                                                                                                                                   "r"));

        assertThat(h.events().getLast().details()).containsEntry("late", "false").containsEntry("outcome", "failed");
        assertThat(h.events().getLast().summary()).contains("a later fire completed");
    }

    /// A RESTORED because the task was removed closes the operator's UNKNOWN, and frees the aggregator's entry: a task
    /// registered again starts with nothing tracked (no inherited UNKNOWN, no unbounded growth).
    @Test
    void scheduledTaskOutcome_taskRemoved_closesTheUnknown_andFreesTheEntry() {
        var physicalMillis = new AtomicLong(1_000_000L);
        var h = harnessWithClock(physicalMillis);

        h.aggregator().onScheduledTaskOutcomeUnknown(unknownOutcome("u1", 5L));
        h.aggregator().onScheduledTaskOutcomeRestored(OperationalEvent.ScheduledTaskOutcomeRestored.scheduledTaskOutcomeRestored(CRON_TASK,
                                                                                                                                   "node-a",
                                                                                                                                   "unknown",
                                                                                                                                   "task-removed",
                                                                                                                                   "r1"));

        assertThat(h.events()).hasSize(2);
        assertThat(h.events().getLast().details()).containsEntry("reason", "task-removed").containsEntry("fireAt", "5");
        assertThat(h.events().getLast().summary()).contains("removed");
        assertThat(h.aggregator().trackedScheduledOutcomes()).as("nothing left tracked for the removed task").isZero();

        physicalMillis.addAndGet(61_000L);
        h.aggregator().onScheduledTaskOutcomeUnknown(unknownOutcome("u2", 99L));

        assertThat(h.events()).as("the re-registered task's first UNKNOWN is announced afresh").hasSize(3);
    }

    private static OperationalEvent.ScheduledTaskFireHeld fireHeld(String eventId, long fireAt) {
        return OperationalEvent.ScheduledTaskFireHeld.scheduledTaskFireHeld(CRON_TASK, "node-a", fireAt, 1_200L, eventId);
    }

    private static OperationalEvent.ScheduledTaskFireReleased fireReleased(String eventId, long fireAt, String outcome) {
        return OperationalEvent.ScheduledTaskFireReleased.scheduledTaskFireReleased(CRON_TASK, "node-a", fireAt, 9_000L, outcome, eventId);
    }

    /// #1930: a fire still in flight while its ticks are skipped, and its resolution, reach the stream as typed events with
    /// their details. The fact belongs to the node whose scheduler holds the fire, so it is published from there even when
    /// that node is NOT the cluster-events owner (the owner gate would drop it on every node but one).
    @Test
    void scheduledFire_heldThenReleased_reachTheStream_evenOnANonOwner() {
        var h = Harness.create(Harness.defaultRetention(), () -> false);

        h.aggregator().onScheduledTaskFireHeld(fireHeld("held-id", 5L));
        h.aggregator().onScheduledTaskFireReleased(fireReleased("released-id", 5L, "executed"));

        var events = h.events();

        assertThat(events).hasSize(2);
        assertThat(events.get(0)).isInstanceOf(ClusterEvent.ScheduledTaskFireHeld.class);
        assertThat(events.get(0).type()).isEqualTo("SCHEDULED_TASK_FIRE_HELD");
        assertThat(events.get(0).severity()).isEqualTo(ClusterEvent.Severity.WARNING);
        assertThat(events.get(0).details()).containsEntry("task", CRON_TASK)
                                           .containsEntry("node", "node-a")
                                           .containsEntry("fireAt", "5")
                                           .containsEntry("inFlightMs", "1200")
                                           .containsEntry("eventId", "held-id");
        assertThat(events.get(1)).isInstanceOf(ClusterEvent.ScheduledTaskFireReleased.class);
        assertThat(events.get(1).type()).isEqualTo("SCHEDULED_TASK_FIRE_RELEASED");
        assertThat(events.get(1).severity()).isEqualTo(ClusterEvent.Severity.INFO);
        assertThat(events.get(1).details()).containsEntry("outcome", "executed")
                                           .containsEntry("inFlightMs", "9000")
                                           .containsEntry("fireAt", "5");
        assertThat(h.aggregator().trackedScheduledFires()).as("nothing left tracked").isZero();
    }

    /// No recovery without the event: a release nobody was told the hold for is not announced.
    @Test
    void scheduledFire_releasedWithoutAHeld_isNotAnnounced() {
        var h = Harness.create();

        h.aggregator().onScheduledTaskFireReleased(fireReleased("orphan", 5L, "executed"));

        assertThat(h.events()).isEmpty();
    }

    /// One event per FIRE, not per tick: a second hold of the same task inside the window is held back, and when that fire
    /// resolves inside the window neither it nor its release is announced.
    @Test
    void scheduledFire_secondFireHeldInsideTheWindow_thenResolved_announcesNothing() {
        var physicalMillis = new AtomicLong(1_000_000L);
        var h = harnessWithClock(physicalMillis);

        h.aggregator().onScheduledTaskFireHeld(fireHeld("first", 1L));
        h.aggregator().onScheduledTaskFireReleased(fireReleased("first-released", 1L, "executed"));
        physicalMillis.addAndGet(10_000L);
        h.aggregator().onScheduledTaskFireHeld(fireHeld("second", 2L));
        h.aggregator().onScheduledTaskFireReleased(fireReleased("second-released", 2L, "failed"));
        physicalMillis.addAndGet(60_000L);
        h.aggregator().announceHeldFires();

        assertThat(h.events().stream().map(event -> event.details().get("eventId")).toList()).containsExactly("first", "first-released");
    }

    /// A hold the window held back that is STILL in flight when the window closes is announced, by the periodic tick that
    /// also evicts idle windows (not only when the sweep is called directly), and only once.
    @Test
    void scheduledFire_heldInsideTheWindow_stillInFlightAfterIt_isAnnouncedByThePeriodicTick() {
        var physicalMillis = new AtomicLong(1_000_000L);
        var h = harnessWithClock(physicalMillis);

        h.aggregator().onScheduledTaskFireHeld(fireHeld("first", 1L));
        h.aggregator().onScheduledTaskFireReleased(fireReleased("first-released", 1L, "executed"));
        physicalMillis.addAndGet(10_000L);
        h.aggregator().onScheduledTaskFireHeld(fireHeld("second", 2L));
        h.aggregator().evictIdleThrottleWindows();

        assertThat(h.events()).as("inside the window the second hold stays held").hasSize(2);

        physicalMillis.addAndGet(50_000L);
        h.aggregator().evictIdleThrottleWindows();
        h.aggregator().evictIdleThrottleWindows();

        assertThat(h.events()).hasSize(3);
        assertThat(h.events().getLast().details()).containsEntry("eventId", "second");

        h.aggregator().onScheduledTaskFireReleased(fireReleased("second-released", 2L, "unknown"));

        assertThat(h.events()).hasSize(4);
        assertThat(h.events().getLast().details()).containsEntry("outcome", "unknown");
    }

    /// #1206: the collision and its recovery reach the stream as typed events with the route and the claiming artifacts, on the
    /// cluster-events owner only.
    @Test
    void routePrefixCollision_andItsRecovery_reachTheStream_withTheirDetails() {
        var h = Harness.create();

        h.aggregator().onRoutePrefixCollision(OperationalEvent.RoutePrefixCollision.routePrefixCollision("GET",
                                                                                                         "/api/x/",
                                                                                                         java.util.List.of("org.a:one", "org.b:two"),
                                                                                                         "collision-id"));
        h.aggregator().onRoutePrefixCollisionCleared(OperationalEvent.RoutePrefixCollisionCleared.routePrefixCollisionCleared("GET",
                                                                                                                              "/api/x/",
                                                                                                                              java.util.List.of("org.a:one", "org.b:two"),
                                                                                                                              "cleared-id"));

        var events = h.events();

        assertThat(events).hasSize(2);
        assertThat(events.get(0)).isInstanceOf(ClusterEvent.RoutePrefixCollision.class);
        assertThat(events.get(0).type()).isEqualTo("ROUTE_PREFIX_COLLISION");
        assertThat(events.get(0).severity()).isEqualTo(ClusterEvent.Severity.WARNING);
        assertThat(events.get(0).details()).containsEntry("method", "GET")
                                           .containsEntry("prefix", "/api/x/")
                                           .containsEntry("artifacts", "org.a:one,org.b:two")
                                           .containsEntry("eventId", "collision-id");
        assertThat(events.get(1)).isInstanceOf(ClusterEvent.RoutePrefixCollisionCleared.class);
        assertThat(events.get(1).type()).isEqualTo("ROUTE_PREFIX_COLLISION_CLEARED");
        assertThat(events.get(1).severity()).isEqualTo(ClusterEvent.Severity.INFO);
    }

    @Test
    void routePrefixCollision_isPublishedByTheEventsOwnerOnly() {
        var h = Harness.create(Harness.defaultRetention(), () -> false);

        h.aggregator().onRoutePrefixCollision(OperationalEvent.RoutePrefixCollision.routePrefixCollision("GET",
                                                                                                         "/api/x/",
                                                                                                         java.util.List.of("org.a:one", "org.b:two"),
                                                                                                         "collision-id"));

        assertThat(h.events()).as("every node derives it; only the owner publishes").isEmpty();
    }

    /// #1723: a RESTORED nobody was told the UNKNOWN for is not an all-clear.
    @Test
    void scheduledTaskOutcome_restoredWithNoUnknown_isNotAnnounced() {
        var h = Harness.create();

        h.aggregator().onScheduledTaskOutcomeRestored(restoredOutcome("orphan", "executed"));

        assertThat(h.events()).isEmpty();
    }

    /// Tasks are throttled independently: a flapping task does not hold back another's UNKNOWN.
    @Test
    void scheduledTaskOutcome_windowIsPerTask() {
        var h = Harness.create();

        h.aggregator().onScheduledTaskOutcomeUnknown(unknownOutcome("a", 1L));
        h.aggregator().onScheduledTaskOutcomeUnknown(OperationalEvent.ScheduledTaskOutcomeUnknown.scheduledTaskOutcomeUnknown("cache/org.example:other:1.0.0/sweep",
                                                                                                                              "",
                                                                                                                              2L,
                                                                                                                              "b"));

        assertThat(h.events()).hasSize(2);
    }

    /// One millisecond short of the window is still inside it.
    @Test
    void onOperatorWarning_justInsideTheWindow_isStillSuppressed() {
        var physicalMillis = new AtomicLong(1_000_000L);
        var h = Harness.create(Harness.defaultRetention(),
                               OWNER,
                               () -> false,
                               LEADER,
                               HlcClock.hlcClock(SELF, physicalMillis::get, Long.MAX_VALUE));

        h.aggregator().onOperatorWarning(fsyncFailed("orders[3]"));
        physicalMillis.addAndGet(59_999L);
        h.aggregator().onOperatorWarning(fsyncFailed("orders[3]"));

        assertThat(h.events()).hasSize(1);
    }

    /// #1617 R3: throttle keys are evicted once idle for twice the window, so an open key space (peers,
    /// `stream[partition]` subjects) cannot grow without bound. 100k keys, then an idle interval past the
    /// eviction age: the map is empty again.
    @Test
    void evictIdleThrottleWindows_afterTwiceTheWindowIdle_emptiesTheOperatorWarningThrottle() {
        var physicalMillis = new AtomicLong(1_000_000L);
        var h = Harness.create(Harness.defaultRetention(),
                               OWNER,
                               () -> false,
                               LEADER,
                               HlcClock.hlcClock(SELF, physicalMillis::get, Long.MAX_VALUE));

        for (int i = 0; i < 100_000; i++) {
            h.aggregator().onOperatorWarning(fsyncFailed("orders[" + i + "]"));
        }

        assertThat(h.aggregator().operatorWarningThrottleKeys()).isEqualTo(100_000);

        // The HLC's logical counter carries into its physical component under 100k reads in one millisecond,
        // so the keys' last-seen times spread over a few ms. The margins below are far wider than that.
        physicalMillis.addAndGet(60_000L);
        h.aggregator().evictIdleThrottleWindows();

        assertThat(h.aggregator().operatorWarningThrottleKeys()).as("not yet idle for twice the window")
                                                                .isEqualTo(100_000);

        physicalMillis.addAndGet(70_000L);
        h.aggregator().evictIdleThrottleWindows();

        assertThat(h.aggregator().operatorWarningThrottleKeys()).as("idle for twice the window").isZero();
    }

    /// #1617 R3: a key that is still being raised is not evicted, however old its window is.
    @Test
    void evictIdleThrottleWindows_keyRaisedRecently_isKept() {
        var physicalMillis = new AtomicLong(1_000_000L);
        var h = Harness.create(Harness.defaultRetention(),
                               OWNER,
                               () -> false,
                               LEADER,
                               HlcClock.hlcClock(SELF, physicalMillis::get, Long.MAX_VALUE));

        h.aggregator().onOperatorWarning(fsyncFailed("orders[3]"));
        physicalMillis.addAndGet(119_000L);
        h.aggregator().onOperatorWarning(fsyncFailed("orders[3]"));
        physicalMillis.addAndGet(1_000L);
        h.aggregator().evictIdleThrottleWindows();

        assertThat(h.aggregator().operatorWarningThrottleKeys()).isEqualTo(1);
    }

    /// #1617 R4: a window is consumed only by an event that is published. The first occurrence is not
    /// published (replay in progress); a second occurrence inside the same window is then admitted, and
    /// reports the one that was lost.
    @Test
    void onOperatorWarning_firstPublishFails_retryInTheSameWindowIsAdmitted() {
        var replaying = new java.util.concurrent.atomic.AtomicBoolean(true);
        var physicalMillis = new AtomicLong(1_000_000L);
        var h = Harness.create(Harness.defaultRetention(),
                               OWNER,
                               replaying::get,
                               LEADER,
                               HlcClock.hlcClock(SELF, physicalMillis::get, Long.MAX_VALUE));

        h.aggregator().onOperatorWarning(fsyncFailed("orders[3]"));
        assertThat(h.events()).as("control: the first occurrence was not published").isEmpty();

        replaying.set(false);
        physicalMillis.addAndGet(ClusterEventAggregator.OPERATOR_WARNING_RETRY_MS);
        h.aggregator().onOperatorWarning(fsyncFailed("orders[3]"));

        var events = h.events();
        assertThat(events).as("the retry inside the same window is admitted").hasSize(1);
        assertThat(events.getFirst().details()).containsEntry("suppressedSince", "1");
    }

    /// #1617 R4 (v1562): while publishing keeps failing, a key is attempted at most once per retry window, not once
    /// per occurrence. 1,000 raises spread over one 60 s window, every publish failing, make at most
    /// ceil(60 s / 5 s) = 12 attempts. Releasing the window outright made 1,000.
    /// #1617 with #1653: a publish that fails transiently is HELD and re-sent by redelivery, so it is not a loss and
    /// does not shorten the window. A second occurrence inside the window stays suppressed while the first is being
    /// delivered, and the first lands once the publisher is back: one event for the window, not two.
    @Test
    void onOperatorWarning_transientPublishFailure_isRedelivered_andDoesNotReopenTheWindow() throws InterruptedException {
        var physicalMillis = new AtomicLong(1_000_000L);
        var h = Harness.create(Harness.defaultRetention(),
                               OWNER,
                               () -> false,
                               LEADER,
                               HlcClock.hlcClock(SELF, physicalMillis::get, Long.MAX_VALUE));
        var publisher = h.publisher().getAndSet(null);

        h.aggregator().onOperatorWarning(fsyncFailed("orders[3]"));
        assertThat(h.aggregator().redeliveryWaiting()).as("control: the failed publish is held, not dropped").isEqualTo(1);

        physicalMillis.addAndGet(ClusterEventAggregator.OPERATOR_WARNING_RETRY_MS);
        h.aggregator().onOperatorWarning(fsyncFailed("orders[3]"));
        assertThat(h.aggregator().redeliveryCounters()).as("the second occurrence was suppressed, not admitted")
                                                       .containsEntry("accepted", 1L);
        h.publisher().set(publisher);
        Thread.sleep(ClusterEventRedelivery.INITIAL_BACKOFF_MS + 100);
        h.aggregator().redeliverDue();

        assertThat(h.events()).as("the held event lands; the second occurrence stayed suppressed").hasSize(1);
    }

    /// #1617 with #1653: an event redelivery finally DROPS is a loss, so its key reopens the short retry window. Here
    /// the drop is an overflow: with the publisher unbound, one more distinct key than the redelivery capacity pushes
    /// the first key's event out.
    @Test
    void onOperatorWarning_eventRedeliveryGivesUpOn_reopensTheShortWindow() {
        var physicalMillis = new AtomicLong(1_000_000L);
        var h = Harness.create(Harness.defaultRetention(),
                               OWNER,
                               () -> false,
                               LEADER,
                               HlcClock.hlcClock(SELF, physicalMillis::get, Long.MAX_VALUE));

        h.publisher().set(null);
        for (int i = 0; i <= ClusterEventRedelivery.CAPACITY; i++) {
            h.aggregator().onOperatorWarning(fsyncFailed("orders[" + i + "]"));
        }
        assertThat(h.aggregator().redeliveryDropped()).as("control: the first key's event was dropped by overflow")
                                                      .containsEntry("overflow", 1L);

        physicalMillis.addAndGet(ClusterEventAggregator.OPERATOR_WARNING_RETRY_MS);
        h.aggregator().onOperatorWarning(fsyncFailed("orders[0]"));
        assertThat(h.aggregator().redeliveryCounters()).as("the lost key is admitted again after the short window")
                                                       .containsEntry("accepted", (long) ClusterEventRedelivery.CAPACITY + 2);

        // orders[5] is still held by redelivery (only orders[0] and then orders[1] were pushed out), so its full window
        // stands and the occurrence is suppressed.
        h.aggregator().onOperatorWarning(fsyncFailed("orders[5]"));
        assertThat(h.aggregator().redeliveryCounters()).as("a key whose event is still held is not admitted")
                                                       .containsEntry("accepted", (long) ClusterEventRedelivery.CAPACITY + 2);
    }

    @Test
    void onOperatorWarning_publishAlwaysFails_attemptsAreBoundedByTheRetryWindow() {
        var attempts = new java.util.concurrent.atomic.AtomicInteger();
        var physicalMillis = new AtomicLong(1_000_000L);
        var h = Harness.create(Harness.defaultRetention(),
                               OWNER,
                               () -> attempts.incrementAndGet() > 0,
                               LEADER,
                               HlcClock.hlcClock(SELF, physicalMillis::get, Long.MAX_VALUE));

        for (int i = 0; i < 1_000; i++) {
            h.aggregator().onOperatorWarning(fsyncFailed("orders[3]"));
            physicalMillis.addAndGet(60);
        }

        var bound = (int) Math.ceil(60_000.0 / ClusterEventAggregator.OPERATOR_WARNING_RETRY_MS);

        // v1617-r3 nit: the exact bound, not a range, so a retry window other than OPERATOR_WARNING_RETRY_MS fails here too.
        assertThat(attempts.get()).as("publish attempts for 1,000 raises in one window, all failing")
                                  .isEqualTo(bound);
        assertThat(h.events()).as("control: nothing was published").isEmpty();
    }

    /// After failed attempts, the first success restores the full window.
    @Test
    void onOperatorWarning_afterAFailedPublish_successRestoresTheFullWindow() {
        var replaying = new java.util.concurrent.atomic.AtomicBoolean(true);
        var physicalMillis = new AtomicLong(1_000_000L);
        var h = Harness.create(Harness.defaultRetention(),
                               OWNER,
                               replaying::get,
                               LEADER,
                               HlcClock.hlcClock(SELF, physicalMillis::get, Long.MAX_VALUE));

        h.aggregator().onOperatorWarning(fsyncFailed("orders[3]"));
        replaying.set(false);
        physicalMillis.addAndGet(ClusterEventAggregator.OPERATOR_WARNING_RETRY_MS);
        h.aggregator().onOperatorWarning(fsyncFailed("orders[3]"));
        assertThat(h.events()).as("control: the retry after the short window landed").hasSize(1);

        physicalMillis.addAndGet(ClusterEventAggregator.OPERATOR_WARNING_RETRY_MS);
        h.aggregator().onOperatorWarning(fsyncFailed("orders[3]"));

        assertThat(h.events()).as("a success restores the 60 s window: 5 s later is still suppressed").hasSize(1);
    }

    /// #1617 R5: the stream-memory throttle's own window edge. One millisecond short of the window is still
    /// suppressed, and the window's end admits.
    @Test
    void onStreamMemoryExceeded_windowEdge_suppressesJustInside_admitsAtTheEdge() {
        var physicalMillis = new AtomicLong(1_000_000L);
        var h = Harness.create(Harness.defaultRetention(),
                               OWNER,
                               () -> false,
                               LEADER,
                               HlcClock.hlcClock(SELF, physicalMillis::get, Long.MAX_VALUE));

        h.aggregator().onStreamMemoryExceeded(growthExhaustion("edge"));
        physicalMillis.addAndGet(59_999L);
        h.aggregator().onStreamMemoryExceeded(growthExhaustion("edge"));

        assertThat(h.events()).as("59,999 ms: still inside the window").hasSize(1);

        physicalMillis.addAndGet(1L);
        h.aggregator().onStreamMemoryExceeded(growthExhaustion("edge"));

        assertThat(h.events()).as("60,000 ms: the window has ended").hasSize(2);
    }

    // --- slice failure on a node -----------------------------------------------------------------

    /// #1660: the operator surface for a node that stopped hosting a slice after a failed reactivation is
    /// the committed FAILED `NodeArtifactValue` `NodeDeploymentState.handleReactivationFailure` now writes.
    /// One committed put, one WARNING `DeploymentFailed`, naming the node, the artifact and the reason.
    @Test
    void committedFailedNodeArtifactPut_emitsOneWarningDeploymentFailed_namingNodeArtifactAndReason() {
        var h = Harness.create();
        var key = NodeArtifactKey.nodeArtifactKey(new NodeId("node-2"), ROLLBACK_ARTIFACT);
        var value = new NodeArtifactValue(SliceState.FAILED,
                                          Option.some("Reactivation after quorum restore failed: consensus timeout"),
                                          false,
                                          0,
                                          List.of(),
                                          0L);

        h.aggregator().onNodeArtifactPut(new ValuePut<>(new KVCommand.Put<>(key, value), Option.none()));

        var events = h.events();
        assertThat(events).hasSize(1);
        assertThat(events.getFirst()).isInstanceOf(ClusterEvent.DeploymentFailed.class);
        assertThat(events.getFirst().severity()).isEqualTo(ClusterEvent.Severity.WARNING);
        assertThat(events.getFirst().summary()).contains("node-2")
                                               .contains(ROLLBACK_ARTIFACT.asString())
                                               .contains("Reactivation after quorum restore failed");
    }

    /// FSM2 (deployment state machine spec 1.6.1): the aggregator reads the observed rows the state feed shows. A FAILED observed row is one
    /// WARNING `DeploymentFailed` with the row's reason. Red if the aggregator reads only `NodeArtifactKey` puts.
    @Test
    void observedFailedRow_emitsOneWarningDeploymentFailed_namingNodeArtifactAndReason() {
        var h = Harness.create();
        var key = SliceObservedKey.sliceObservedKey(new NodeId("node-2"), ROLLBACK_ARTIFACT);

        h.aggregator().onObservedSlice(key, observedRow(SliceObservedState.FAILED, Option.some("activation timed out")));

        var events = h.events();
        assertThat(events).hasSize(1);
        assertThat(events.getFirst()).isInstanceOf(ClusterEvent.DeploymentFailed.class);
        assertThat(events.getFirst().severity()).isEqualTo(ClusterEvent.Severity.WARNING);
        assertThat(events.getFirst().summary()).contains("node-2")
                                               .contains(ROLLBACK_ARTIFACT.asString())
                                               .contains("activation timed out");
    }

    /// FSM2: the first observed write of a chain is LOADING (there is no observed LOAD), so LOADING starts the deployment and ACTIVE completes
    /// it; the states between raise nothing, and a row gone raises nothing.
    @Test
    void observedLoadingThenActive_emitsStartedThenCompleted_andNothingElse() {
        var h = Harness.create();
        var key = SliceObservedKey.sliceObservedKey(new NodeId("node-3"), ROLLBACK_ARTIFACT);

        h.aggregator().onObservedSlice(key, observedRow(SliceObservedState.LOADING, Option.none()));
        h.aggregator().onObservedSlice(key, observedRow(SliceObservedState.LOADED, Option.none()));
        h.aggregator().onObservedSlice(key, observedRow(SliceObservedState.ACTIVATING, Option.none()));
        h.aggregator().onObservedSlice(key, observedRow(SliceObservedState.ACTIVE, Option.none()));
        h.aggregator().onObservedSliceGone(key);

        assertThat(h.events()).extracting(event -> event.getClass().getSimpleName())
                              .containsExactly("DeploymentStarted", "DeploymentCompleted");
    }

    private static SliceObservedValue observedRow(SliceObservedState state, Option<String> reason) {
        return new SliceObservedValue(state, 1L, new Generation(1L, 1L), new ProcessIncarnation(1L, 0L), reason, false, 0, List.of(), 0L);
    }

    // --- production retention -------------------------------------------------------------------

    /// Count bound: with maxCount=3 the partition evicts oldest-on-append; only the newest 3 remain.
    @Test
    void retention_dropsOldestBeyondMaxCount() {
        var retention = RetentionPolicy.retentionPolicy(3, 64L * 1024 * 1024, Long.MAX_VALUE, RetentionMode.ANY);
        var h = Harness.create(retention, OWNER);
        for (int i = 0; i < 6; i++) {
            h.aggregator().onPeerJoined(peerJoined("peer-" + i, List.of(SELF)));
        }
        var events = h.events();
        assertThat(events).hasSize(3);
        assertThat(events.stream().map(e -> e.details().get("nodeId")).toList())
                .containsExactly("peer-3", "peer-4", "peer-5");
    }

    /// The production retention carries all three OOM-guard dimensions (count + byte cap + age) in
    /// ANY mode — a unit assertion that the policy the node wires is genuinely bounded on bytes/age,
    /// not just count.
    @Test
    void retentionPolicy_carriesByteAndAgeCaps() {
        var retention = RetentionPolicy.retentionPolicy(10_000, 64L * 1024 * 1024, 24L * 60 * 60 * 1000, RetentionMode.ANY);
        assertThat(retention.maxCount()).isEqualTo(10_000);
        assertThat(retention.maxBytes()).isEqualTo(64L * 1024 * 1024);
        assertThat(retention.maxAgeMs()).isEqualTo(24L * 60 * 60 * 1000);
        assertThat(retention.mode()).isEqualTo(RetentionMode.ANY);
    }

    // --- pins from the #1923 verification (#752) ---------------------------------------
    private Harness clocked(AtomicLong physicalMillis) {
        return Harness.create(Harness.defaultRetention(), OWNER, () -> false, LEADER,
                              HlcClock.hlcClock(SELF, physicalMillis::get, Long.MAX_VALUE));
    }

    /// PA1: diverged, repaired (shown), diverged again 10 s later and NOT repaired (stuck). The operator's feed must not
    /// end on "repaired" while the subject is diverged. Expected RED at head if the throttle hides the second diverged.
    @Test
    void onOperatorWarning_divergedAgainAfterAShownRepair_isShown() {
        var t = new AtomicLong(1_000_000L);
        var h = clocked(t);

        h.aggregator().onOperatorWarning(diverged("g:orders[0]"));
        t.addAndGet(1_000L);
        h.aggregator().onOperatorWarning(repaired("g:orders[0]"));
        t.addAndGet(10_000L);
        h.aggregator().onOperatorWarning(diverged("g:orders[0]"));

        assertThat(codes(h)).as("feed after D, R, D(stuck)").last().isEqualTo("stream-consumer-state-diverged");
    }

    /// PA2: two subjects interleaved, across a window boundary: each recovery pairs with its own subject only.
    @Test
    void onOperatorWarning_twoSubjects_pairIndependently() {
        var t = new AtomicLong(1_000_000L);
        var h = clocked(t);

        h.aggregator().onOperatorWarning(diverged("g:s[0]"));
        h.aggregator().onOperatorWarning(diverged("g:s[1]"));
        h.aggregator().onOperatorWarning(repaired("g:s[1]"));
        h.aggregator().onOperatorWarning(repaired("g:s[1]"));
        h.aggregator().onOperatorWarning(repaired("g:s[0]"));
        t.addAndGet(70_000L);
        h.aggregator().onOperatorWarning(diverged("g:s[0]"));
        h.aggregator().onOperatorWarning(repaired("g:s[1]"));
        h.aggregator().onOperatorWarning(repaired("g:s[0]"));

        assertThat(h.events().stream().map(e -> e.details().get("code") + "@" + e.details().get("subject")).toList())
            .containsExactly("stream-consumer-state-diverged@g:s[0]",
                             "stream-consumer-state-diverged@g:s[1]",
                             "stream-consumer-state-repaired@g:s[1]",
                             "stream-consumer-state-repaired@g:s[0]",
                             "stream-consumer-state-diverged@g:s[0]",
                             "stream-consumer-state-repaired@g:s[0]");
    }

    /// PA3: diverged re-raised while open and inside its window (throttled), then repaired: exactly one recovery.
    @Test
    void onOperatorWarning_divergedReRaisedWhileOpen_thenOneRepair() {
        var t = new AtomicLong(1_000_000L);
        var h = clocked(t);

        h.aggregator().onOperatorWarning(diverged("g:orders[0]"));
        t.addAndGet(10_000L);
        h.aggregator().onOperatorWarning(diverged("g:orders[0]"));
        t.addAndGet(10_000L);
        h.aggregator().onOperatorWarning(repaired("g:orders[0]"));
        h.aggregator().onOperatorWarning(repaired("g:orders[0]"));

        assertThat(codes(h)).containsExactly("stream-consumer-state-diverged", "stream-consumer-state-repaired");
    }

    /// #1337: the tier-mismatch refusal is paired like the other conditions: its recovery is published after it, once, and a
    /// recovery for a subject that was never refused publishes nothing.
    @Test
    void onOperatorWarning_topicTierMismatch_isFollowedByItsRecoveryOnce_andAStrayRecoveryIsDropped() {
        var t = new AtomicLong(1_000_000L);
        var h = clocked(t);
        var subject = "default:orders:1.0.0/org.example:sub:1.0.0:onOrder";

        h.aggregator().onOperatorWarning(OperatorWarning.operatorWarning(OperatorWarningCode.TOPIC_TIER_MISMATCH_RESOLVED, "never-refused", "stray"));
        h.aggregator().onOperatorWarning(OperatorWarning.operatorWarning(OperatorWarningCode.TOPIC_TIER_MISMATCH, subject, "refused"));
        h.aggregator().onOperatorWarning(OperatorWarning.operatorWarning(OperatorWarningCode.TOPIC_TIER_MISMATCH_RESOLVED, subject, "reached again"));
        h.aggregator().onOperatorWarning(OperatorWarning.operatorWarning(OperatorWarningCode.TOPIC_TIER_MISMATCH_RESOLVED, subject, "reached again"));

        assertThat(codes(h)).containsExactly("topic-tier-mismatch", "topic-tier-mismatch-resolved");
    }

    /// FDB-2a (#2591): each schema-migration fence warning is followed by its recovery once, on the same datasource only; a recovery for a
    /// datasource that never raised the warning, or a second one, publishes nothing.
    @Test
    void onOperatorWarning_schemaMigrationFenceWarnings_areFollowedByTheirRecoveriesOnce_forTheSameDatasourceOnly() {
        var t = new AtomicLong(1_000_000L);
        var h = clocked(t);

        for (var pair : List.of(List.of(OperatorWarningCode.SCHEMA_MIGRATION_FENCE_HELD, OperatorWarningCode.SCHEMA_MIGRATION_FENCE_RELEASED),
                                List.of(OperatorWarningCode.SCHEMA_MIGRATION_UNFENCED, OperatorWarningCode.SCHEMA_MIGRATION_FENCED))) {
            h.aggregator().onOperatorWarning(OperatorWarning.operatorWarning(pair.get(1), "database.billing", "stray"));
            h.aggregator().onOperatorWarning(OperatorWarning.operatorWarning(pair.get(0), "database.orders", "raised"));
            h.aggregator().onOperatorWarning(OperatorWarning.operatorWarning(pair.get(1), "database.billing", "other datasource"));
            h.aggregator().onOperatorWarning(OperatorWarning.operatorWarning(pair.get(1), "database.orders", "closed"));
            h.aggregator().onOperatorWarning(OperatorWarning.operatorWarning(pair.get(1), "database.orders", "closed twice"));
        }

        assertThat(codes(h)).containsExactly("schema-migration-fence-held",
                                             "schema-migration-fence-released",
                                             "schema-migration-unfenced",
                                             "schema-migration-fenced");
    }

    /// PA4: the recovery arrives after the warning's throttle window was evicted as idle: still published.
    @Test
    void onOperatorWarning_repairAfterTheThrottleKeyWasEvicted_isPublished() {
        var t = new AtomicLong(1_000_000L);
        var h = clocked(t);

        h.aggregator().onOperatorWarning(diverged("g:orders[0]"));
        t.addAndGet(130_000L);
        h.aggregator().evictIdleThrottleWindows();
        assertThat(h.aggregator().operatorWarningThrottleKeys()).as("control: the window was evicted").isZero();
        h.aggregator().onOperatorWarning(repaired("g:orders[0]"));

        assertThat(codes(h)).containsExactly("stream-consumer-state-diverged", "stream-consumer-state-repaired");
    }

    /// #2201 C-16: the consumer codes of a read below the ring tail reach the event log with their severities, the two
    /// episodes close with their recoveries on the same subject, and a second episode re-raised inside the throttle window
    /// is shown, because its recovery ended the window. The expiry is CRITICAL (owner ruling Q11) and is closed by
    /// `stream-consumer-cursor-resumed` on its own subject (owner ruling 2026-10-28 on Q11).
    @Test
    void onOperatorWarning_consumerBehindTheRingCodes_pairAndCarryTheirSeverities() {
        var t = new AtomicLong(1_000_000L);
        var h = clocked(t);
        var subject = "orders[0]/g";

        h.aggregator().onOperatorWarning(OperatorWarning.operatorWarning(OperatorWarningCode.STREAM_CONSUMER_BEHIND_RING, subject, "behind"));
        h.aggregator().onOperatorWarning(OperatorWarning.operatorWarning(OperatorWarningCode.STREAM_CONSUMER_BACK_IN_RING, subject, "back"));
        t.addAndGet(1_000L);
        h.aggregator().onOperatorWarning(OperatorWarning.operatorWarning(OperatorWarningCode.STREAM_CONSUMER_BEHIND_RING, subject, "behind again"));
        h.aggregator().onOperatorWarning(OperatorWarning.operatorWarning(OperatorWarningCode.STREAM_CONSUMER_SEALED_RANGE_MISSING,
                                                                         subject + "@5",
                                                                         "hole"));
        h.aggregator().onOperatorWarning(OperatorWarning.operatorWarning(OperatorWarningCode.STREAM_CONSUMER_SEALED_RANGE_RESTORED,
                                                                         subject + "@5",
                                                                         "filled"));
        h.aggregator().onOperatorWarning(OperatorWarning.operatorWarning(OperatorWarningCode.STREAM_CONSUMER_CURSOR_EXPIRED,
                                                                         subject + "@10",
                                                                         "skipped"));
        h.aggregator().onOperatorWarning(OperatorWarning.operatorWarning(OperatorWarningCode.STREAM_CONSUMER_CURSOR_RESUMED,
                                                                         subject + "@10",
                                                                         "resumed"));

        assertThat(h.events().stream().map(e -> e.details().get("code") + "@" + e.details().get("subject") + ":" + e.severity()).toList())
            .containsExactly("stream-consumer-behind-ring@orders[0]/g:WARNING",
                             "stream-consumer-back-in-ring@orders[0]/g:INFO",
                             "stream-consumer-behind-ring@orders[0]/g:WARNING",
                             "stream-consumer-sealed-range-missing@orders[0]/g@5:WARNING",
                             "stream-consumer-sealed-range-restored@orders[0]/g@5:INFO",
                             "stream-consumer-cursor-expired@orders[0]/g@10:CRITICAL",
                             "stream-consumer-cursor-resumed@orders[0]/g@10:INFO");
    }

    /// The pairing touches exactly the declared pairs of codes (the two consumer pairs #752/#1935, the three consumer pairs of #2201
    /// C-16 (behind the ring, the hole, and the cursor expiry), the held detach flush of #1960, the 13 FSM2 recoveries of the D.6 ruling (#2761) and the schema-migration stall pair (#2773), the oversized-event refusal and the
    /// members-unreachable wait of #1937, the slice-floor refusal of #1720, the node-replacement and rolling-upgrade conditions of #1543, the HTTP-listener TLS rotation refusal, the storage promotion stall and the refused live JSON settings of #2378, the corrupt durable anchor of #2450, the refused consensus restore of #2316, a stream partition's WAL fail-stop of #2201, the stuck-SYNCING core voter of #2136); every other code keeps the plain 60 s throttle.
    /// members-unreachable wait of #1937, the slice-floor refusal of #1720, the node-replacement and rolling-upgrade conditions of #1543, the HTTP-listener TLS rotation refusal, the storage promotion stall and the refused live JSON settings of #2378, the corrupt durable anchor of #2450, the departure sole-copy pair of #2034); every other code keeps the plain 60 s throttle.
    /// members-unreachable wait of #1937, the slice-floor refusal of #1720, the node-replacement and rolling-upgrade conditions of #1543, the HTTP-listener TLS rotation refusal, the storage promotion stall and the refused live JSON settings of #2378, the corrupt durable anchor of #2450, the refused consensus restore of #2316); every other code keeps the plain 60 s throttle.
    @Test
    void onOperatorWarning_onlyTheDeclaredPairsArePaired_otherCodesUnchanged() {
        assertThat(java.util.Arrays.stream(OperatorWarningCode.values()).filter(c -> c.recoveryOf().isPresent()).toList())
            .containsExactlyInAnyOrder(new OperatorWarningCode[]{
                OperatorWarningCode.BACKUP_STOP_FLUSH_RECOVERED,
                OperatorWarningCode.STORAGE_STREAM_WAL_RELEASED,
                OperatorWarningCode.NODE_REPLACEMENT_COMPLETED,
                OperatorWarningCode.NODE_REPLACEMENT_ROLLED_BACK,
                OperatorWarningCode.NODE_REPLACEMENT_JOINED,
                OperatorWarningCode.NODE_REPLACEMENT_DRAIN_UNBLOCKED,
                OperatorWarningCode.NODE_REPLACEMENT_SETTLED,
                OperatorWarningCode.UPGRADE_COMPLETED,
                OperatorWarningCode.UPGRADE_ABORTED,
                OperatorWarningCode.UPGRADE_RESUMED,
                OperatorWarningCode.UPGRADE_PAUSE_ENDED,
                OperatorWarningCode.SLICE_FLOOR_DRAIN_ADMITTED,
                OperatorWarningCode.AUTO_HEAL_SCALING_RESUMED,
                OperatorWarningCode.STREAM_CONSUMER_STATE_REPAIRED,
                OperatorWarningCode.STREAM_CONSUMER_CANDIDATE_RESTORED,
                OperatorWarningCode.STREAM_CONSUMER_REGISTERED_AGAIN,
                OperatorWarningCode.STREAM_CONSUMER_DRAIN_RESTORED,
                OperatorWarningCode.STREAM_CONSUMER_BACK_IN_RING,
                OperatorWarningCode.STREAM_CONSUMER_SEALED_RANGE_RESTORED,
                OperatorWarningCode.STREAM_CONSUMER_CURSOR_RESUMED,
                OperatorWarningCode.STREAM_CONSUMER_DETACH_WAIT_SETTLED,
                OperatorWarningCode.STREAM_CONSUMER_CURSOR_READABLE,
                OperatorWarningCode.STREAM_RETENTION_RESUMED,
                OperatorWarningCode.STREAM_SEGMENT_UNREADABLE_RECLAIMED,
                OperatorWarningCode.STREAM_SEGMENT_DELETE_RECOVERED,
                OperatorWarningCode.STREAM_SEGMENT_DHT_NEAR_FULL_CLEARED,
                OperatorWarningCode.STREAM_SEGMENT_DHT_FULL_CLEARED,
                OperatorWarningCode.STREAM_SEGMENT_DISK_PRESSURE_RELIEVED,
                OperatorWarningCode.STREAM_EVENT_EXCEEDS_READ_CAP_RESOLVED,
                OperatorWarningCode.STREAM_OWNER_PROMOTION_HOLDERS_ANSWERING,
                OperatorWarningCode.STREAM_OWNER_LINEAGE_COMMITTED,
                OperatorWarningCode.STREAM_OWNER_LEASE_RESTORED,
                OperatorWarningCode.NODE_CLOCK_RATE_NORMAL,
                OperatorWarningCode.STREAM_TRUNCATION_QUARANTINE_CLEARED,
                OperatorWarningCode.STREAM_OWNER_CATCHUP_PROGRESSING,
                OperatorWarningCode.STREAM_DIVERGENT_TAIL_CUT_RESUMED,
                OperatorWarningCode.STREAM_CATCHUP_SOURCE_ANSWERING_RESTORED,
                OperatorWarningCode.STREAM_CATALOG_ENTRY_ACCEPTED,
                OperatorWarningCode.STREAM_SETTINGS_CHANGE_SETTLED,
                OperatorWarningCode.STREAM_CATALOG_WRITE_RESUMED,
                OperatorWarningCode.HTTP_TLS_ROTATION_RESTORED,
                OperatorWarningCode.CLUSTER_TLS_RENEWAL_RESTORED,
                OperatorWarningCode.CONSENSUS_QUORUM_COMPLETE,
                OperatorWarningCode.IDENTITY_LEDGER_DURABLE,
                OperatorWarningCode.BACKUP_CONFIG_RESTORED,
                OperatorWarningCode.GENESIS_SEAT_REACHABLE,
                OperatorWarningCode.BACKUP_RESTORE_UNBLOCKED,
                OperatorWarningCode.INSTANCE_TERMINATION_CONFIRMED,
                OperatorWarningCode.TERMINATION_RETIREMENT_RESOLVED,
                OperatorWarningCode.INSTANCE_TERMINATION_REJOINED,
                OperatorWarningCode.INSTANCE_TERMINATION_CLEARED,
                OperatorWarningCode.INSTANCE_REAP_RELEASED,
                OperatorWarningCode.SLICE_START_DEFERRAL_ENDED,
                OperatorWarningCode.PROVISION_ADMISSION_RESUMED,
                OperatorWarningCode.CORE_CAPACITY_DURABLE_RESOLVED,
                OperatorWarningCode.CORE_REPLACEMENT_SOURCE_RESOLVED,
                OperatorWarningCode.STORED_CLUSTER_CONFIG_READABLE,
                OperatorWarningCode.WORKFLOW_RESOLVED,
                OperatorWarningCode.OBSERVER_CONSENSUS_RESUMED,
                OperatorWarningCode.CORE_VOTER_SYNCING_ENDED,
                OperatorWarningCode.COMMUNITY_GROWTH_RESUMED,
                OperatorWarningCode.COMMUNITY_PLACEMENT_RESUMED,
                OperatorWarningCode.COMMUNITY_PLACEMENT_CLEARED,
                OperatorWarningCode.COMMUNITY_ASSIGNMENT_PLACED,
                OperatorWarningCode.STORAGE_PROMOTION_RESUMED,
                OperatorWarningCode.GOSSIP_KEY_PEER_DECRYPTED,
                OperatorWarningCode.STORAGE_DEMOTION_RESUMED,
                OperatorWarningCode.STORAGE_SNAPSHOT_WRITE_RECOVERED,
                OperatorWarningCode.STORAGE_TIER_WRITABLE,
                OperatorWarningCode.STORAGE_WAL_WRITABLE,
                OperatorWarningCode.STORAGE_WAL_RETIRED,
                OperatorWarningCode.STORAGE_DHT_MARKER_VERIFIED,
                OperatorWarningCode.STORAGE_MAINTENANCE_STARTED,
                OperatorWarningCode.STORAGE_MAINTENANCE_STOPPED,
                OperatorWarningCode.STORAGE_MAINTENANCE_PASS_RECOVERED,
                OperatorWarningCode.STORAGE_MAINTENANCE_PASS_COMPLETED,
                OperatorWarningCode.STORAGE_PREFETCH_STARTED,
                OperatorWarningCode.STORAGE_WRITE_BEHIND_FLUSHED,
                OperatorWarningCode.STORAGE_ANCHOR_READABLE,
                OperatorWarningCode.WORKER_ASSIGNED,
                OperatorWarningCode.TOPIC_TIER_MISMATCH_RESOLVED,
                OperatorWarningCode.UPLOAD_NODE_CAP_RESTORED,
                OperatorWarningCode.UPLOAD_BYTE_BUDGET_RESTORED,
                OperatorWarningCode.JSON_CONFIG_APPLIED,
                OperatorWarningCode.CONFIG_WATCH_CALLBACK_RECOVERED,
                OperatorWarningCode.DEPLOYMENT_FSM_BACKLOG_CLEARED,
                OperatorWarningCode.DEPLOYMENT_FSM_STEP_RECOVERED,
                OperatorWarningCode.ROLLBACK_RECORD_RECONCILED,
                OperatorWarningCode.CONSENSUS_RESTORE_RECOVERED,
                OperatorWarningCode.SCHEMA_MIGRATION_FENCE_RELEASED,
                OperatorWarningCode.SCHEMA_MIGRATION_FENCED,
                OperatorWarningCode.KV_DISPATCH_CAUGHT_UP,
                OperatorWarningCode.KV_DISPATCH_SLOW_HANDLER_RETURNED,
                OperatorWarningCode.STREAM_DATA_ABANDONED_CLEARED,
                OperatorWarningCode.DHT_DEPARTURE_SOLE_COPY_DELIVERED,
                // the hold closer of #3345
                OperatorWarningCode.DHT_DEPARTURE_HOLD_ENDED,
                // the unpublish-bound recovery of #3174 (H3b)
                OperatorWarningCode.ROUTE_UNPUBLISH_AWAIT_SETTLED,
                // the kept worker that never joined holds its slot no more (#2360)
                OperatorWarningCode.WORKER_NEVER_JOINED_RESOLVED,
                // the datasource recoveries of #2973: demand back within the server limit, a refused server answering again
                OperatorWarningCode.DATASOURCE_DEMAND_WITHIN_SERVER_LIMIT,
                OperatorWarningCode.DATASOURCE_SERVER_ACCEPTING_CONNECTIONS,
                // the resource health recovery of #3943
                OperatorWarningCode.RESOURCE_HEALTHY,
                // the 13 FSM2 recoveries of the D.6 ruling (#2761, know 7cc9e79f61)
                OperatorWarningCode.DEPARTURE_INFERRED_REVERSED,
                OperatorWarningCode.SCHEMA_HOLD_CLEARED,
                OperatorWarningCode.SLICE_UNRESPONSIVE_EXPIRED,
                OperatorWarningCode.DEPLOYMENT_ENGINE_MATCHED,
                OperatorWarningCode.DEPARTURE_INFERRED_CONFIRMED,
                OperatorWarningCode.DEPARTURE_BREAKER_CLEARED,
                OperatorWarningCode.PLACEMENT_VALID,
                OperatorWarningCode.JOIN_MATCHED,
                OperatorWarningCode.RETRY_EXHAUSTED_SETTLED,
                OperatorWarningCode.SCHEMA_STATUS_READABLE,
                OperatorWarningCode.SCHEMA_MIGRATION_PROGRESSED,
                OperatorWarningCode.STRAY_INSTANCE_REMOVED,
                OperatorWarningCode.WORKER_ABSENCE_JUDGEABLE,
                OperatorWarningCode.WORKER_COMMUNITY_POLICY_MATCHED,
                OperatorWarningCode.APPLY_DEADLINE_CLEARED,
                OperatorWarningCode.PLACEMENT_AUDIENCE_AVAILABLE,
            });
        assertThat(java.util.Arrays.stream(OperatorWarningCode.values()).filter(OperatorWarningCode::hasRecovery).toList())
            .containsExactlyInAnyOrder(new OperatorWarningCode[]{
                OperatorWarningCode.GOSSIP_KEY_UNKNOWN_FROM_PEER,
                OperatorWarningCode.STORED_CLUSTER_CONFIG_UNREADABLE,
                OperatorWarningCode.BACKUP_STOP_FLUSH_FAILED,
                OperatorWarningCode.STREAM_DATA_ABANDONED,
                OperatorWarningCode.STORAGE_STREAM_WAL_ORPHANED,
                OperatorWarningCode.NODE_REPLACEMENT_STARTED,
                OperatorWarningCode.NODE_REPLACEMENT_JOIN_OVERDUE,
                OperatorWarningCode.NODE_REPLACEMENT_DRAIN_BLOCKED,
                OperatorWarningCode.NODE_REPLACEMENT_FAILED_KEPT_BOTH,
                OperatorWarningCode.INSTANCE_TERMINATION_UNCONFIRMED,
                OperatorWarningCode.INSTANCE_REAP_HELD,
                OperatorWarningCode.TERMINATION_RETIREMENT_OVERDUE,
                OperatorWarningCode.UPGRADE_STARTED,
                OperatorWarningCode.UPGRADE_PAUSED,
                OperatorWarningCode.SLICE_FLOOR_DRAIN_REFUSED,
                OperatorWarningCode.STREAM_CONSUMER_STATE_DIVERGED,
                OperatorWarningCode.STREAM_CONSUMER_NO_LIVE_CANDIDATE,
                OperatorWarningCode.STREAM_CONSUMER_NOT_REGISTERED,
                OperatorWarningCode.STREAM_CONSUMER_DRAIN_FAILING,
                OperatorWarningCode.STREAM_CONSUMER_BEHIND_RING,
                OperatorWarningCode.STREAM_CONSUMER_SEALED_RANGE_MISSING,
                OperatorWarningCode.STREAM_CONSUMER_CURSOR_EXPIRED,
                OperatorWarningCode.STREAM_CONSUMER_DETACH_WAIT_EXCEEDED,
                OperatorWarningCode.STREAM_CONSUMER_CURSOR_UNREADABLE,
                OperatorWarningCode.STREAM_RETENTION_WITHHELD,
                OperatorWarningCode.STREAM_SEGMENT_UNREADABLE,
                OperatorWarningCode.STREAM_SEGMENT_DELETE_FAILING,
                OperatorWarningCode.STREAM_SEGMENT_DHT_NEAR_FULL,
                OperatorWarningCode.STREAM_SEGMENT_DHT_FULL,
                OperatorWarningCode.STREAM_SEGMENT_DISK_PRESSURE,
                OperatorWarningCode.PROVISION_ADMISSION_DEFERRED,
                OperatorWarningCode.AUTO_HEAL_SCALING_HELD,
                OperatorWarningCode.WORKER_NEVER_JOINED,
                OperatorWarningCode.CORE_CAPACITY_AWAITING_DURABLE,
                OperatorWarningCode.CORE_REPLACEMENT_SOURCE_UNRESOLVED,
                OperatorWarningCode.CORE_VOTER_SYNCING_STUCK,
                OperatorWarningCode.WORKFLOW_ESCALATED,
                OperatorWarningCode.STREAM_EVENT_EXCEEDS_READ_CAP,
                OperatorWarningCode.STREAM_OWNER_PROMOTION_HOLDERS_UNREACHABLE,
                OperatorWarningCode.STREAM_OWNER_LINEAGE_REFUSED,
                OperatorWarningCode.STREAM_OWNER_LEASE_LAPSED,
                OperatorWarningCode.NODE_CLOCK_RATE_DIVERGENCE,
                OperatorWarningCode.STREAM_TRUNCATION_REFUSED,
                OperatorWarningCode.STREAM_OWNER_CATCHUP_STALLED,
                OperatorWarningCode.STREAM_DIVERGENT_TAIL_CUT_REFUSED,
                OperatorWarningCode.STREAM_CATCHUP_SOURCE_NOT_ANSWERING,
                OperatorWarningCode.STREAM_CATALOG_ENTRY_REFUSED,
                OperatorWarningCode.STREAM_SETTINGS_CHANGE_REFUSED,
                OperatorWarningCode.STREAM_CATALOG_WRITE_STALLED,
                OperatorWarningCode.HTTP_TLS_ROTATION_REFUSED,
                OperatorWarningCode.CLUSTER_TLS_RENEWAL_REFUSED,
                OperatorWarningCode.CONSENSUS_QUORUM_INCOMPLETE,
                OperatorWarningCode.IDENTITY_LEDGER_NOT_DURABLE,
                OperatorWarningCode.BACKUP_CONFIG_MISSING,
                OperatorWarningCode.BACKUP_RESTORE_BLOCKED,
                OperatorWarningCode.GENESIS_SEAT_UNREACHABLE,
                OperatorWarningCode.SLICE_START_AWAITING_TARGET,
                OperatorWarningCode.OBSERVER_CONSENSUS_LAGGING,
                OperatorWarningCode.COMMUNITY_GROWTH_BLOCKED,
                OperatorWarningCode.APPLY_DEADLINE_EXCEEDED,
                OperatorWarningCode.COMMUNITY_PLACEMENT_PARKED,
                OperatorWarningCode.COMMUNITY_ASSIGNMENT_UNPLACED,
                OperatorWarningCode.STORAGE_PROMOTION_STALLED,
                OperatorWarningCode.STORAGE_DEMOTION_REFUSED,
                OperatorWarningCode.STORAGE_SNAPSHOT_WRITE_FAILED,
                OperatorWarningCode.STORAGE_TIER_FULL,
                OperatorWarningCode.STORAGE_WAL_FAIL_STOPPED,
                OperatorWarningCode.STORAGE_DHT_MARKER_UNVERIFIED,
                OperatorWarningCode.STORAGE_MAINTENANCE_NOT_STARTED,
                OperatorWarningCode.STORAGE_MAINTENANCE_NOT_STOPPED,
                OperatorWarningCode.STORAGE_MAINTENANCE_PASS_FAILED,
                OperatorWarningCode.STORAGE_MAINTENANCE_PASS_OVERDUE,
                OperatorWarningCode.STORAGE_PREFETCH_NOT_STARTED,
                OperatorWarningCode.STORAGE_WRITE_BEHIND_FLUSH_FAILED,
                OperatorWarningCode.STORAGE_ANCHOR_CORRUPT,
                OperatorWarningCode.WORKER_ASSIGNMENT_OVERDUE,
                OperatorWarningCode.TOPIC_TIER_MISMATCH,
                OperatorWarningCode.JSON_CONFIG_REJECTED,
                OperatorWarningCode.UPLOAD_NODE_CAP_SATURATED,
                OperatorWarningCode.UPLOAD_BYTE_BUDGET_EXHAUSTED,
                OperatorWarningCode.CONFIG_WATCH_CALLBACK_FAILED,
                OperatorWarningCode.DEPLOYMENT_FSM_BACKLOG,
                OperatorWarningCode.DEPLOYMENT_FSM_STEP_FAILED,
                OperatorWarningCode.ROLLBACK_RECORD_RECONCILE_EXHAUSTED,
                OperatorWarningCode.CONSENSUS_RESTORE_REFUSED,
                OperatorWarningCode.SCHEMA_MIGRATION_FENCE_HELD,
                OperatorWarningCode.SCHEMA_MIGRATION_UNFENCED,
                OperatorWarningCode.KV_DISPATCH_LAGGING,
                OperatorWarningCode.KV_DISPATCH_SLOW_HANDLER,
                OperatorWarningCode.DHT_DEPARTURE_SOLE_COPY_AT_RISK,
                OperatorWarningCode.ROUTE_UNPUBLISH_AWAIT_EXPIRED,
                OperatorWarningCode.DATASOURCE_DEMAND_EXCEEDS_SERVER_LIMIT,
                OperatorWarningCode.DATASOURCE_SERVER_REFUSED_CONNECTION,
                // the resource health warning of #3943
                OperatorWarningCode.RESOURCE_UNHEALTHY,
                // the 12 FSM2 openers the D.6 recoveries close (#2761)
                OperatorWarningCode.DEPARTURE_INFERRED,
                OperatorWarningCode.DEPARTURE_INFERRED_SUPPRESSED,
                OperatorWarningCode.DEPLOYMENT_ENGINE_MISMATCH,
                OperatorWarningCode.INVALID_PLACEMENT,
                OperatorWarningCode.PLACEMENT_AUDIENCE_EMPTY,
                OperatorWarningCode.JOIN_UNMATCHED,
                OperatorWarningCode.RETRY_EXHAUSTED_UNSETTLED,
                OperatorWarningCode.SCHEMA_HOLD,
                OperatorWarningCode.SCHEMA_STATUS_UNKNOWN,
                OperatorWarningCode.SCHEMA_MIGRATION_STALLED,
                OperatorWarningCode.SLICE_UNRESPONSIVE,
                OperatorWarningCode.STRAY_INSTANCE,
                OperatorWarningCode.WORKER_ABSENCE_UNJUDGEABLE,
                OperatorWarningCode.WORKER_NO_COMMUNITY_POLICY,
            });
        var recoveries = java.util.Arrays.stream(OperatorWarningCode.values()).filter(c -> c.recoveryOf().isPresent()).count();
        var t = new AtomicLong(1_000_000L);
        var h = clocked(t);

        for (var code : OperatorWarningCode.values()) {
            if (code.recoveryOf().isPresent()) {
                continue;
            }
            h.aggregator().onOperatorWarning(OperatorWarning.operatorWarning(code, "x", "m"));
            t.addAndGet(1_000L);
            h.aggregator().onOperatorWarning(OperatorWarning.operatorWarning(code, "x", "m"));
        }
        assertThat(h.events()).as("one event per non-recovery code, the repeat throttled")
                              .hasSize(OperatorWarningCode.values().length - (int) recoveries);
    }

    /// #752: a detach-found divergence is a POINT event with no recovery. Sharing the pass-found code, it opened a
    /// record and consumed the window: a pass-found divergence 10 s later was throttled (never shown) and its repair was
    /// then published against the detach event. As its own code it opens no record and has its own window.
    @Test
    void onOperatorWarning_detachFoundDivergence_opensNoRecord_andHidesNoPassDivergence() {
        var t = new AtomicLong(1_000_000L);
        var h = clocked(t);

        h.aggregator().onOperatorWarning(OperatorWarning.operatorWarning(OperatorWarningCode.STREAM_CONSUMER_DETACH_FOUND_NOTHING,
                                                                         "g:orders[0]",
                                                                         "Detach ... found no subscription"));
        t.addAndGet(10_000L);
        h.aggregator().onOperatorWarning(OperatorWarning.operatorWarning(OperatorWarningCode.STREAM_CONSUMER_STATE_DIVERGED,
                                                                         "g:orders[0]",
                                                                         "held as attached, but the consumer runtime has no subscription"));
        h.aggregator().onOperatorWarning(repaired("g:orders[0]"));

        assertThat(h.events().stream().map(ClusterEvent::summary).toList())
            .as("the repair must follow the pass-found divergence it closes, which must be shown")
            .containsExactly("Detach ... found no subscription",
                             "held as attached, but the consumer runtime has no subscription",
                             "repaired g:orders[0]");
    }

    // --- pins from the #1923 round-2 verification (#752) ---------------------------------------------
    /// A shown diverged, then its repair arrives during a snapshot/resync replay. The repaired of a shown diverged is not
    /// swallowed: replay used to suppress the repair after it had consumed the open mark, so the diverged stayed open
    /// for good.
    @Test
    void onOperatorWarning_repairDuringReplay_ofAShownWarning_isNotSwallowed() {
        var replaying = new java.util.concurrent.atomic.AtomicBoolean(false);
        var h = Harness.create(Harness.defaultRetention(), OWNER, replaying::get, LEADER,
                               HlcClock.hlcClock(SELF, () -> 1_000_000L, Long.MAX_VALUE));

        h.aggregator().onOperatorWarning(diverged("g:orders[0]"));
        assertThat(codes(h)).as("control: the warning is shown").containsExactly("stream-consumer-state-diverged");
        replaying.set(true);
        h.aggregator().onOperatorWarning(repaired("g:orders[0]"));
        replaying.set(false);
        h.aggregator().onOperatorWarning(repaired("g:orders[0]"));

        assertThat(codes(h)).as("a shown diverged is eventually closed").contains("stream-consumer-state-repaired");
    }

    /// A repair raised during replay is released exactly once on the first tick after it, with no second raise needed.
    @Test
    void onOperatorWarning_repairDuringReplay_isReleasedOnTheNextTickAfterIt_once() {
        var replaying = new java.util.concurrent.atomic.AtomicBoolean(false);
        var h = Harness.create(Harness.defaultRetention(), OWNER, replaying::get, LEADER,
                               HlcClock.hlcClock(SELF, () -> 1_000_000L, Long.MAX_VALUE));

        h.aggregator().onOperatorWarning(diverged("g:orders[0]"));
        replaying.set(true);
        h.aggregator().onOperatorWarning(repaired("g:orders[0]"));
        h.aggregator().redeliverDue();
        assertThat(codes(h)).as("control: still replaying, so the repair is held").containsExactly("stream-consumer-state-diverged");
        replaying.set(false);
        h.aggregator().redeliverDue();
        h.aggregator().redeliverDue();
        assertThat(codes(h)).as("released by the tick alone").containsExactly("stream-consumer-state-diverged", "stream-consumer-state-repaired");

        h.aggregator().onOperatorWarning(repaired("g:orders[0]"));

        assertThat(codes(h)).as("once: a later raise finds the warning closed")
                            .containsExactly("stream-consumer-state-diverged", "stream-consumer-state-repaired");
    }

    /// D1 held for redelivery, its repair held (clearing the window), then a recurrence D2 is admitted before D1
    /// lands. The held repair is overwritten. The feed must not END on a false state: it ends on diverged, which is true.
    @Test
    void onOperatorWarning_recurrenceWhileTheRepairIsHeld_feedEndsTruthfully() throws InterruptedException {
        var h = Harness.create();
        var publisher = h.publisher().getAndSet(null);

        h.aggregator().onOperatorWarning(diverged("g:orders[0]"));
        h.aggregator().onOperatorWarning(repaired("g:orders[0]"));
        h.aggregator().onOperatorWarning(diverged("g:orders[0]"));
        h.publisher().set(publisher);
        Thread.sleep(ClusterEventRedelivery.INITIAL_BACKOFF_MS + 100);
        h.aggregator().redeliverDue();
        var afterLanding = codes(h);
        h.aggregator().onOperatorWarning(repaired("g:orders[0]"));

        assertThat(afterLanding).as("never ends on repaired while diverged").last().isEqualTo("stream-consumer-state-diverged");
        assertThat(codes(h)).as("the later repair still closes it").last().isEqualTo("stream-consumer-state-repaired");
    }

    private void expireRedelivery(Harness h, AtomicLong clock) {
        for (long elapsed = 0; elapsed <= ClusterEventRedelivery.RETRY_HORIZON_MS; elapsed += ClusterEventRedelivery.MAX_BACKOFF_MS) {
            clock.addAndGet(ClusterEventRedelivery.MAX_BACKOFF_MS);
            h.aggregator().redeliverDue();
        }
    }

    /// A warning whose publish outcome was UNKNOWN may be in the log; when redelivery gives up on it, its held repair is
    /// released rather than dropped, so the alarm is not left open for good.
    @Test
    void onOperatorWarning_warningGivenUpAfterAnUnknownOutcome_releasesItsHeldRepair() {
        var clock = new AtomicLong(1_000_000L);
        var h = Harness.create(Harness.defaultRetention(), OWNER, () -> false, LEADER,
                               HlcClock.hlcClock(SELF, clock::get, Long.MAX_VALUE));
        var unknown = PublishOutcomeUnknown.FACTORY.apply(Causes.cause("owner died"));

        h.aggregator().interceptPublish(_ -> unknown.promise());

        h.aggregator().onOperatorWarning(diverged("g:orders[0]"));
        h.aggregator().onOperatorWarning(repaired("g:orders[0]"));
        assertThat(h.aggregator().redeliveryWaiting()).as("control: both are held").isEqualTo(1);
        expireRedelivery(h, clock);
        h.aggregator().interceptPublish(event -> h.publisher().get().publish(event));
        clock.addAndGet(ClusterEventRedelivery.MAX_BACKOFF_MS);
        h.aggregator().redeliverDue();

        assertThat(h.aggregator().redeliveryDropped()).as("control: the warning was given up on").containsEntry("expired", 1L);
        assertThat(codes(h)).as("the repair of a possibly-shown warning is published").containsExactly("stream-consumer-state-repaired");
    }

    /// The same give-up after a DEFINITE non-delivery drops the held repair: the warning was never in the log.
    @Test
    void onOperatorWarning_warningGivenUpAfterADefiniteFailure_dropsItsHeldRepair() {
        var clock = new AtomicLong(1_000_000L);
        var h = Harness.create(Harness.defaultRetention(), OWNER, () -> false, LEADER,
                               HlcClock.hlcClock(SELF, clock::get, Long.MAX_VALUE));
        h.aggregator().interceptPublish(_ -> Causes.cause("refused").promise());

        h.aggregator().onOperatorWarning(diverged("g:orders[0]"));
        h.aggregator().onOperatorWarning(repaired("g:orders[0]"));
        expireRedelivery(h, clock);
        h.aggregator().interceptPublish(event -> h.publisher().get().publish(event));
        clock.addAndGet(ClusterEventRedelivery.MAX_BACKOFF_MS);
        h.aggregator().redeliverDue();

        assertThat(h.aggregator().redeliveryDropped()).as("control: the warning was given up on").containsEntry("expired", 1L);
        assertThat(codes(h)).isEmpty();
    }

    /// A repair held during replay is stale once the same subject's condition recurs before the tick: the tick must not
    /// publish it, or the feed would end on "repaired" while the partition is diverged again.
    @Test
    void onOperatorWarning_recurrenceBetweenReplayEndAndTick_discardsTheHeldRepair() {
        var replaying = new java.util.concurrent.atomic.AtomicBoolean(false);
        var t = new AtomicLong(1_000_000L);
        var h = Harness.create(Harness.defaultRetention(), OWNER, replaying::get, LEADER,
                               HlcClock.hlcClock(SELF, t::get, Long.MAX_VALUE));

        h.aggregator().onOperatorWarning(diverged("g:orders[0]"));
        t.addAndGet(5_000L);
        replaying.set(true);
        h.aggregator().onOperatorWarning(repaired("g:orders[0]"));
        replaying.set(false);
        t.addAndGet(500L);
        h.aggregator().onOperatorWarning(diverged("g:orders[0]"));
        t.addAndGet(500L);
        h.aggregator().redeliverDue();

        assertThat(codes(h)).as("feed after D, R(held in replay), D(recurs before the tick), tick")
                            .last().isEqualTo("stream-consumer-state-diverged");
    }

    /// The first attempt fails definitely and a RETRY reports an unknown outcome: the warning may still be in the log, so
    /// give-up releases the held repair. Redelivery must carry the unknown outcome from a retry, not only the first attempt.
    @Test
    void onOperatorWarning_unknownOutcomeOnlyOnARetry_stillReleasesItsHeldRepair() {
        var clock = new AtomicLong(1_000_000L);
        var h = Harness.create(Harness.defaultRetention(), OWNER, () -> false, LEADER,
                               HlcClock.hlcClock(SELF, clock::get, Long.MAX_VALUE));
        var unknown = PublishOutcomeUnknown.FACTORY.apply(Causes.cause("owner died"));
        var attempts = new java.util.concurrent.atomic.AtomicInteger();

        h.aggregator().interceptPublish(_ -> attempts.getAndIncrement() == 0
                                             ? Causes.cause("refused").promise()
                                             : unknown.<org.pragmatica.lang.Unit>promise());
        h.aggregator().onOperatorWarning(diverged("g:orders[0]"));
        h.aggregator().onOperatorWarning(repaired("g:orders[0]"));
        expireRedelivery(h, clock);
        h.aggregator().interceptPublish(event -> h.publisher().get().publish(event));
        clock.addAndGet(ClusterEventRedelivery.MAX_BACKOFF_MS);
        h.aggregator().redeliverDue();

        assertThat(codes(h)).containsExactly("stream-consumer-state-repaired");
    }

    /// #1941's registered-again is a recovery paired with not-registered: INFO, published only after a published
    /// not-registered for the same subject.
    @Test
    void onOperatorWarning_registeredAgain_followsAPublishedNotRegistered_only() {
        var h = Harness.create();
        var subject = "org.example:s:1.0.0.onGhost[streams.ghost]";
        var notRegistered = OperatorWarning.operatorWarning(OperatorWarningCode.STREAM_CONSUMER_NOT_REGISTERED, subject, "not registered");
        var registeredAgain = OperatorWarning.operatorWarning(OperatorWarningCode.STREAM_CONSUMER_REGISTERED_AGAIN, subject, "registered again");

        h.aggregator().onOperatorWarning(registeredAgain);
        assertThat(h.events()).as("control: no recovery without its warning").isEmpty();
        h.aggregator().onOperatorWarning(notRegistered);
        h.aggregator().onOperatorWarning(registeredAgain);
        h.aggregator().onOperatorWarning(registeredAgain);

        assertThat(codes(h)).containsExactly("stream-consumer-not-registered", "stream-consumer-registered-again");
        assertThat(h.events().stream().map(ClusterEvent::severity).toList())
            .containsExactly(ClusterEvent.Severity.CRITICAL, ClusterEvent.Severity.INFO);
    }

    /// #1730: the catch-up source's answering-restored is a recovery paired with not-answering: INFO, published only after a published
    /// not-answering for the same subject. Unpaired it was an ordinary WARNING that could publish with no visible warning before it.
    @Test
    void onOperatorWarning_catchupSourceAnsweringRestored_followsAPublishedNotAnswering_only() {
        var h = Harness.create();
        var subject = "orders[0]@node-b";
        var notAnswering = OperatorWarning.operatorWarning(OperatorWarningCode.STREAM_CATCHUP_SOURCE_NOT_ANSWERING, subject, "not answering");
        var restored = OperatorWarning.operatorWarning(OperatorWarningCode.STREAM_CATCHUP_SOURCE_ANSWERING_RESTORED, subject, "restored");

        h.aggregator().onOperatorWarning(restored);
        assertThat(h.events()).as("control: no recovery without its warning").isEmpty();
        h.aggregator().onOperatorWarning(notAnswering);
        h.aggregator().onOperatorWarning(restored);

        assertThat(codes(h)).containsExactly("stream-catchup-source-not-answering", "stream-catchup-source-answering-restored");
        assertThat(h.events().stream().map(ClusterEvent::severity).toList())
            .containsExactly(ClusterEvent.Severity.WARNING, ClusterEvent.Severity.INFO);
    }

    /// #2034 T20: [ClusterEventAggregator#raiseAwaited] completes when the event's life ends — landed, given up, throttled,
    /// suppressed by replay, or after a synchronous throw — never at the call while a publish is still in flight. A draining node
    /// waits on these before it halts, so a promise that never completes, or completes early, breaks that wait.
    @Nested
    class RaiseAwaited {
        private static final TimeSpan SETTLE = TimeSpan.timeSpan(2).seconds();

        @Test
        @Timeout(10)
        void heldDelivery_completesOnlyOnceTheEventLands() {
            var h = Harness.create();
            Promise<Unit> gate = Promise.promise();
            h.aggregator().interceptPublish(_ -> gate);

            var landed = h.aggregator().raiseAwaited(atRisk("n1@1"));

            assertThat(landed.isResolved()).as("the publish is still in flight").isFalse();
            gate.succeed(Unit.unit());
            assertThat(landed.await(SETTLE).isSuccess()).as("completes once the event lands").isTrue();
        }

        @Test
        @Timeout(10)
        void givenUpDelivery_completes() {
            var clock = new AtomicLong(1_000_000L);
            var h = clocked(clock);
            h.aggregator().interceptPublish(_ -> Causes.cause("refused").promise());

            var landed = h.aggregator().raiseAwaited(atRisk("n1@1"));

            assertThat(landed.isResolved()).as("control: held for redelivery").isFalse();
            expireRedelivery(h, clock);
            assertThat(h.aggregator().redeliveryDropped()).as("control: given up").containsEntry("expired", 1L);
            assertThat(landed.await(SETTLE).isSuccess()).as("a given-up event ends the wait").isTrue();
        }

        @Test
        @Timeout(10)
        void throttledRepeat_completesAtOnce() {
            var h = Harness.create();
            Promise<Unit> gate = Promise.promise();
            h.aggregator().interceptPublish(_ -> gate);

            var first = h.aggregator().raiseAwaited(atRisk("n1@1"));
            var repeat = h.aggregator().raiseAwaited(atRisk("n1@1"));

            assertThat(repeat.isResolved()).as("a throttled repeat publishes nothing to wait for").isTrue();
            assertThat(first.isResolved()).as("control: the first is still in flight").isFalse();
        }

        @Test
        @Timeout(10)
        void replay_completesAtOnce_andPublishesNothing() {
            var h = Harness.create(Harness.defaultRetention(), OWNER, () -> true);

            var warning = h.aggregator().raiseAwaited(atRisk("n1@1"));
            var report = h.aggregator().onDeparturePushIncompleteAwaited(SELF, 3, 1, List.of("k1"));

            assertThat(warning.await(SETTLE).isSuccess()).as("replay-suppressed warning").isTrue();
            assertThat(report.await(SETTLE).isSuccess()).as("replay-suppressed report (emitLocal path)").isTrue();
            assertThat(h.events()).isEmpty();
        }

        @Test
        @Timeout(10)
        void deliveredWhileAtRiskHeld_completesAfterBothLand() {
            var h = Harness.create();
            Promise<Unit> gate = Promise.promise();
            var published = new java.util.concurrent.CopyOnWriteArrayList<String>();
            h.aggregator().interceptPublish(event -> recordThen(published, event, gate));

            var atRisk = h.aggregator().raiseAwaited(atRisk("n1@1"));
            var delivered = h.aggregator().raiseAwaited(delivered("n1@1"));

            assertThat(delivered.isResolved()).as("the recovery is held behind its warning").isFalse();
            assertThat(published).as("control: only the warning is in flight").containsExactly("dht-departure-sole-copy-at-risk");
            gate.succeed(Unit.unit());
            assertThat(delivered.await(SETTLE).isSuccess()).as("completes once both landed").isTrue();
            assertThat(atRisk.await(SETTLE).isSuccess()).isTrue();
            assertThat(published).containsExactly("dht-departure-sole-copy-at-risk", "dht-departure-sole-copy-delivered");
        }

        /// #2684 N1: a second recovery for the subject while the warning is still in flight replaces the held one; the replaced
        /// recovery is never published, and its wait ends at the replacement instead of never.
        @Test
        @Timeout(10)
        void replacedHeldRecovery_completes() {
            var h = Harness.create();
            Promise<Unit> gate = Promise.promise();
            var published = new java.util.concurrent.CopyOnWriteArrayList<String>();
            h.aggregator().interceptPublish(event -> recordThen(published, event, gate));

            h.aggregator().raiseAwaited(atRisk("n1@1"));
            var first = h.aggregator().raiseAwaited(delivered("n1@1"));
            var second = h.aggregator().raiseAwaited(delivered("n1@1"));

            assertThat(first.await(SETTLE).isSuccess()).as("the replaced recovery's wait ends").isTrue();
            assertThat(second.isResolved()).as("control: the replacing recovery is still held").isFalse();
            gate.succeed(Unit.unit());
            assertThat(second.await(SETTLE).isSuccess()).isTrue();
            assertThat(published).containsExactly("dht-departure-sole-copy-at-risk", "dht-departure-sole-copy-delivered");
        }

        /// #2684 N1: a held recovery dropped because the warning it closes is raised again before the first delivery landed is never
        /// published, and its wait ends at the drop instead of never.
        @Test
        @Timeout(10)
        void heldRecoveryDroppedByARepeatedWarning_completes() {
            var h = Harness.create();
            Promise<Unit> gate = Promise.promise();
            var published = new java.util.concurrent.CopyOnWriteArrayList<String>();
            h.aggregator().interceptPublish(event -> recordThen(published, event, gate));

            h.aggregator().raiseAwaited(atRisk("n1@1"));
            var recovery = h.aggregator().raiseAwaited(delivered("n1@1"));
            h.aggregator().raiseAwaited(atRisk("n1@1"));

            assertThat(published).as("control: the repeated warning was delivered, not throttled")
                                 .containsExactly("dht-departure-sole-copy-at-risk", "dht-departure-sole-copy-at-risk");
            assertThat(recovery.await(SETTLE).isSuccess()).as("the dropped recovery's wait ends").isTrue();
        }

        /// E5: the awaited departure report (3-arg deliver) completes when it lands, not at the call.
        @Test
        @Timeout(10)
        void incompleteReport_heldDelivery_completesOnlyOnceItLands() {
            var h = Harness.create();
            Promise<Unit> gate = Promise.promise();
            var published = new java.util.concurrent.CopyOnWriteArrayList<ClusterEvent>();
            h.aggregator().interceptPublish(event -> captureThen(published, event, gate));

            var report = h.aggregator().onDeparturePushIncompleteAwaited(SELF, 3, 1, List.of("k1"));

            assertThat(report.isResolved()).as("the publish is still in flight").isFalse();
            gate.succeed(Unit.unit());
            assertThat(report.await(SETTLE).isSuccess()).isTrue();
            assertThat(published).singleElement()
                                 .satisfies(event -> assertThat(event.details()).containsEntry("soleCopyAtRisk", "1")
                                                                                .containsEntry("outcome", "COMPLETED_WITH_DATA_AT_RISK"));
            assertThat(published.getFirst().summary()).contains("completed with data at risk");
        }

        /// E5: a publish that throws synchronously ends the wait for both entries instead of leaving it open.
        @Test
        @Timeout(10)
        void synchronousThrow_completes() {
            var h = Harness.create();
            h.aggregator().interceptPublish(ClusterEventAggregatorTest::throwingPublish);

            var warning = h.aggregator().raiseAwaited(atRisk("n1@1"));
            var report = h.aggregator().onDeparturePushIncompleteAwaited(SELF, 3, 1, List.of("k1"));

            assertThat(warning.await(SETTLE).isSuccess()).isTrue();
            assertThat(report.await(SETTLE).isSuccess()).isTrue();
        }

        private static OperatorWarning atRisk(String subject) {
            return OperatorWarning.operatorWarning(OperatorWarningCode.DHT_DEPARTURE_SOLE_COPY_AT_RISK, subject, "at risk " + subject);
        }

        /// #3345: a recovery raised while the node replays is held until the first tick after the replay, and the wait ends with
        /// its final outcome there, never at the hold.
        @Test
        @Timeout(10)
        void replayHeldRecovery_completesOnlyOnceItLands() {
            var replaying = new AtomicBoolean(false);
            var h = Harness.create(Harness.defaultRetention(), OWNER, replaying::get);
            var published = new CopyOnWriteArrayList<String>();
            h.aggregator().interceptPublish(event -> recordThen(published, event, Promise.success(Unit.unit())));

            assertThat(h.aggregator().raiseAwaited(atRisk("n1@1")).await(SETTLE).isSuccess()).as("control: opened before the replay")
                                                                                                .isTrue();
            replaying.set(true);
            var delivered = h.aggregator().raiseAwaited(delivered("n1@1"));

            assertThat(delivered.isResolved()).as("held during replay: the wait does not end at the hold").isFalse();
            replaying.set(false);
            h.aggregator().redeliverDue();
            assertThat(delivered.await(SETTLE).isSuccess()).as("ends once it lands on the first tick after the replay").isTrue();
            assertThat(published).containsExactly("dht-departure-sole-copy-at-risk", "dht-departure-sole-copy-delivered");
        }

        private static OperatorWarning delivered(String subject) {
            return OperatorWarning.operatorWarning(OperatorWarningCode.DHT_DEPARTURE_SOLE_COPY_DELIVERED, subject, "delivered " + subject);
        }

        private static Promise<Unit> recordThen(List<String> published, ClusterEvent event, Promise<Unit> gate) {
            published.add(event.details().get("code"));

            return gate;
        }

        private static Promise<Unit> captureThen(List<ClusterEvent> published, ClusterEvent event, Promise<Unit> gate) {
            published.add(event);

            return gate;
        }
    }

    /// #3345: [ClusterEventAggregator#raiseLanded] completes `true` iff the event is in the log, so a leader can re-raise a hold record
    /// until it lands; [ClusterEventAggregator#raiseClosing] closes a warning this aggregator never saw open (a new leader).
    @Nested
    class RaiseLanded {
        private static final TimeSpan SETTLE = TimeSpan.timeSpan(2).seconds();

        @Test
        @Timeout(10)
        void raiseLandedTrueWhenLanded() {
            var h = Harness.create();

            assertThat(landed(h.aggregator().raiseLanded(atRisk("n1@1")))).isTrue();
            assertThat(codes(h)).containsExactly("dht-departure-sole-copy-at-risk");
        }

        @Test
        @Timeout(10)
        void raiseLandedFalseWhenThrottled() {
            var h = Harness.create();

            assertThat(landed(h.aggregator().raiseLanded(atRisk("n1@1")))).as("control: the first lands").isTrue();
            assertThat(landed(h.aggregator().raiseLanded(atRisk("n1@1")))).as("the repeat is throttled").isFalse();
            assertThat(codes(h)).containsExactly("dht-departure-sole-copy-at-risk");
        }

        @Test
        @Timeout(10)
        void raiseLandedFalseWhenSuppressedByReplay() {
            var h = Harness.create(Harness.defaultRetention(), OWNER, () -> true);

            assertThat(landed(h.aggregator().raiseLanded(atRisk("n1@1")))).isFalse();
            assertThat(h.events()).isEmpty();
        }

        @Test
        @Timeout(10)
        void raiseLandedFalseWhenGivenUp() {
            var clock = new AtomicLong(1_000_000L);
            var h = clocked(clock);
            h.aggregator().interceptPublish(_ -> Causes.cause("refused").promise());

            var landed = h.aggregator().raiseLanded(atRisk("n1@1"));

            assertThat(landed.isResolved()).as("control: held for redelivery").isFalse();
            expireRedelivery(h, clock);
            assertThat(h.aggregator().redeliveryDropped()).as("control: given up").containsEntry("expired", 1L);
            assertThat(landed(landed)).isFalse();
        }

        @Test
        @Timeout(10)
        void raiseLandedFalseOnThrow() {
            var h = Harness.create();
            h.aggregator().interceptPublish(ClusterEventAggregatorTest::throwingPublish);

            assertThat(landed(h.aggregator().raiseLanded(atRisk("n1@1")))).isFalse();
        }

        @Test
        @Timeout(10)
        void raiseLandedFalseWhenRecoveryRefused() {
            var h = Harness.create();

            assertThat(landed(h.aggregator().raiseLanded(delivered("n1@1")))).as("no open warning on this aggregator").isFalse();
            assertThat(h.events()).isEmpty();
        }

        @Test
        @Timeout(10)
        void raiseLandedFalseWhenDroppedByTheOpenCap() {
            var h = clocked(new AtomicLong(1_000_000L));

            for (var i = 0; i < ClusterEventAggregator.MAX_OPEN_RECOVERABLE_PER_CODE; i++) {
                assertThat(landed(h.aggregator().raiseLanded(gossipKeyUnknown("10.0.0." + i + ":7000")))).as("control: under the cap").isTrue();
            }

            assertThat(landed(h.aggregator().raiseLanded(gossipKeyUnknown("10.0.1.0:7000")))).isFalse();
            assertThat(h.aggregator().openCapDropped()).as("control: dropped by the cap").isEqualTo(1L);
        }

        @Test
        @Timeout(10)
        void raiseClosingOpensThenCloses() {
            var control = Harness.create();

            assertThat(landed(control.aggregator().raiseLanded(holdEnded("n1@1")))).as("control: the closer alone is refused").isFalse();
            assertThat(control.events()).as("control").isEmpty();

            var h = Harness.create();

            assertThat(landed(h.aggregator().raiseClosing(atRisk("n1@1"), holdEnded("n1@1")))).isTrue();
            assertThat(codes(h)).containsExactly("dht-departure-sole-copy-at-risk", "dht-departure-hold-ended");
        }

        @Test
        @Timeout(10)
        void raiseClosing_warningOpenHere_raisesOnlyTheCloser() {
            var h = Harness.create();

            assertThat(landed(h.aggregator().raiseLanded(atRisk("n1@1")))).as("control: opened here").isTrue();
            assertThat(landed(h.aggregator().raiseClosing(atRisk("n1@1"), holdEnded("n1@1")))).isTrue();
            assertThat(codes(h)).containsExactly("dht-departure-sole-copy-at-risk", "dht-departure-hold-ended");
        }

        /// The `landed` guard alone keeps the closer back: the warning's delivery is given up after an UNKNOWN outcome, which opens
        /// the mark (the closer WOULD land, see the control) yet answers `false`, so `raiseClosing` must not attempt the closer.
        @Test
        @Timeout(10)
        void raiseClosing_warningNotLanded_raisesNoCloser() {
            var clock = new AtomicLong(1_000_000L);
            var h = clocked(clock);
            var unknown = PublishOutcomeUnknown.FACTORY.apply(Causes.cause("owner died"));
            var attempted = new CopyOnWriteArrayList<String>();
            h.aggregator().interceptPublish(event -> attemptThen(attempted, event, unknown.promise()));

            var closing = h.aggregator().raiseClosing(atRisk("n1@1"), holdEnded("n1@1"));

            expireRedelivery(h, clock);
            assertThat(h.aggregator().redeliveryDropped()).as("control: the warning was given up on").containsEntry("expired", 1L);
            assertThat(answer(closing)).isFalse();
            h.aggregator().interceptPublish(event -> attemptThen(attempted, event, h.publisher().get().publish(event)));
            clock.addAndGet(ClusterEventRedelivery.MAX_BACKOFF_MS);
            h.aggregator().redeliverDue();
            assertThat(attempted).as("the closer was never attempted").doesNotContain("dht-departure-hold-ended").contains("dht-departure-sole-copy-at-risk");
            assertThat(landed(h.aggregator().raiseLanded(holdEnded("n1@1")))).as("control: in this state the closer lands").isTrue();
        }

        private static Promise<Unit> attemptThen(List<String> attempted, ClusterEvent event, Promise<Unit> outcome) {
            attempted.add(event.details().get("code"));

            return outcome;
        }

        @Test
        @Timeout(10)
        void lossAcceptedIsStandalone() {
            var h = Harness.create();

            assertThat(landed(h.aggregator().raiseLanded(lossAccepted("n1@1")))).as("no open warning: lands").isTrue();
            assertThat(landed(h.aggregator().raiseLanded(atRisk("n2@1")))).as("control").isTrue();
            assertThat(landed(h.aggregator().raiseLanded(lossAccepted("n2@1")))).isTrue();
            assertThat(landed(h.aggregator().raiseLanded(holdEnded("n2@1")))).as("the warning is still open: it closed nothing").isTrue();
            assertThat(codes(h)).containsExactly("dht-departure-loss-accepted",
                                                 "dht-departure-sole-copy-at-risk",
                                                 "dht-departure-loss-accepted",
                                                 "dht-departure-hold-ended");
        }

        @Test
        @Timeout(10)
        void holdEndedClosesAtRisk() {
            var h = Harness.create();

            assertThat(landed(h.aggregator().raiseLanded(holdEnded("n1@1")))).as("no open warning: refused").isFalse();
            assertThat(landed(h.aggregator().raiseLanded(atRisk("n1@1")))).as("control").isTrue();
            assertThat(landed(h.aggregator().raiseLanded(holdEnded("n1@1")))).as("closes the open warning").isTrue();
            assertThat(landed(h.aggregator().raiseLanded(holdEnded("n1@1")))).as("closed: a second closer is refused").isFalse();
            assertThat(landed(h.aggregator().raiseLanded(atRisk("n1@1")))).as("the closer ended the throttle window").isTrue();
            assertThat(codes(h)).containsExactly("dht-departure-sole-copy-at-risk",
                                                 "dht-departure-hold-ended",
                                                 "dht-departure-sole-copy-at-risk");
        }

        /// A closer raised while the node replays is held until the first tick after the replay; the caller's answer is its
        /// final outcome, so the promise stays pending at the hold and completes `true` when the closer lands.
        @Test
        @Timeout(10)
        void raiseLanded_closerDuringReplay_pendingAtTheHold_trueWhenItLands() {
            var replaying = new AtomicBoolean(false);
            var h = Harness.create(Harness.defaultRetention(), OWNER, replaying::get);

            assertThat(landed(h.aggregator().raiseLanded(atRisk("n1@1")))).as("control: opened before the replay").isTrue();
            replaying.set(true);
            var closer = h.aggregator().raiseLanded(holdEnded("n1@1"));

            assertThat(closer.isResolved()).as("held during replay: not answered at the hold").isFalse();
            h.aggregator().redeliverDue();
            assertThat(closer.isResolved()).as("control: still replaying, still held").isFalse();
            replaying.set(false);
            h.aggregator().redeliverDue();
            assertThat(landed(closer)).as("lands on the first tick after the replay").isTrue();
            assertThat(codes(h)).containsExactly("dht-departure-sole-copy-at-risk", "dht-departure-hold-ended");
        }

        /// Retries during the replay hold (a plain `raiseLanded` and a `raiseClosing`) replace the held closer rather than add one:
        /// each superseded promise completes `false` (its event is never published), the last one `true`, and the log shows the
        /// warning and its closer once each.
        @Test
        @Timeout(10)
        void raiseLanded_retriesDuringReplayHold_raiseNoSecondEvent() {
            var replaying = new AtomicBoolean(false);
            var h = Harness.create(Harness.defaultRetention(), OWNER, replaying::get);

            assertThat(landed(h.aggregator().raiseLanded(atRisk("n1@1")))).as("control: opened before the replay").isTrue();
            replaying.set(true);
            var first = h.aggregator().raiseLanded(holdEnded("n1@1"));
            var retry = h.aggregator().raiseLanded(holdEnded("n1@1"));

            assertThat(answer(first)).as("superseded by the retry: never published").isFalse();
            assertThat(retry.isResolved()).as("the retry is held in its place").isFalse();
            var closing = h.aggregator().raiseClosing(atRisk("n1@1"), holdEnded("n1@1"));

            assertThat(answer(retry)).as("superseded by raiseClosing: never published").isFalse();
            assertThat(closing.isResolved()).as("raiseClosing's closer is held in its place").isFalse();
            replaying.set(false);
            h.aggregator().redeliverDue();
            assertThat(landed(closing)).isTrue();
            assertThat(codes(h)).containsExactly("dht-departure-sole-copy-at-risk", "dht-departure-hold-ended");
        }

        /// The held-recovery arms of one invariant: a held closer's promise completes with its final outcome on every path that
        /// releases or drops it.
        @Test
        @Timeout(10)
        void raiseLanded_closerHeldBehindItsWarning_trueWhenReleasedAndLanded() {
            var h = Harness.create();
            Promise<Unit> gate = Promise.promise();
            h.aggregator().interceptPublish(_ -> gate);

            var warning = h.aggregator().raiseLanded(atRisk("n1@1"));
            var closer = h.aggregator().raiseLanded(holdEnded("n1@1"));

            assertThat(closer.isResolved()).as("held behind the warning in flight").isFalse();
            gate.succeed(Unit.unit());
            assertThat(landed(warning)).as("control: the warning landed").isTrue();
            assertThat(landed(closer)).as("released and landed").isTrue();
        }

        @Test
        @Timeout(10)
        void raiseLanded_closerHeldBehindAWarningNotDelivered_falseWhenDropped() {
            var clock = new AtomicLong(1_000_000L);
            var h = clocked(clock);
            h.aggregator().interceptPublish(_ -> Causes.cause("refused").promise());

            var warning = h.aggregator().raiseLanded(atRisk("n1@1"));
            var held = h.aggregator().raiseLanded(holdEnded("n1@1"));

            assertThat(held.isResolved()).as("held behind the warning in flight").isFalse();
            expireRedelivery(h, clock);
            assertThat(h.aggregator().redeliveryDropped()).as("control: the warning was given up on").containsEntry("expired", 1L);
            assertThat(answer(warning)).as("control: the warning did not land").isFalse();
            assertThat(answer(held)).as("dropped with its warning").isFalse();
        }

        @Test
        @Timeout(10)
        void raiseLanded_heldCloserReplaced_falseAndTheReplacementTrue() {
            var h = Harness.create();
            Promise<Unit> gate = Promise.promise();
            h.aggregator().interceptPublish(_ -> gate);

            h.aggregator().raiseLanded(atRisk("n1@1"));
            var replaced = h.aggregator().raiseLanded(holdEnded("n1@1"));
            var replacement = h.aggregator().raiseLanded(holdEnded("n1@1"));

            assertThat(answer(replaced)).as("superseded: never published").isFalse();
            assertThat(replacement.isResolved()).as("control: the replacement is held").isFalse();
            gate.succeed(Unit.unit());
            assertThat(landed(replacement)).isTrue();
        }

        @Test
        @Timeout(10)
        void raiseLanded_heldCloserOfAnExpiredSpoofableMark_false() {
            var clock = new AtomicLong(1_000_000L);
            var h = clocked(clock);
            Promise<Unit> gate = Promise.promise();
            h.aggregator().interceptPublish(_ -> gate);

            h.aggregator().raiseLanded(gossipKeyUnknown("10.0.0.1:7000"));
            var held = h.aggregator().raiseLanded(gossipKeyDecrypted("10.0.0.1:7000"));

            assertThat(held.isResolved()).as("control: held behind the warning in flight").isFalse();
            clock.addAndGet(ClusterEventAggregator.SPOOFABLE_OPEN_TTL_MS + 1);
            h.aggregator().raiseLanded(gossipKeyUnknown("10.0.0.2:7000"));
            assertThat(answer(held)).as("its mark expired: never published").isFalse();
        }

        @Test
        @Timeout(10)
        void raiseLanded_closerDuringReplayWithNoOpenWarning_falseAtOnce() {
            var h = Harness.create(Harness.defaultRetention(), OWNER, () -> true);

            assertThat(answer(h.aggregator().raiseLanded(holdEnded("n1@1")))).as("nothing would ever publish it").isFalse();
            assertThat(h.events()).isEmpty();
        }

        @Test
        @Timeout(10)
        void raiseLanded_replayHeldCloserOfARecurringCondition_false() {
            var replaying = new AtomicBoolean(false);
            var h = Harness.create(Harness.defaultRetention(), OWNER, replaying::get);

            assertThat(landed(h.aggregator().raiseLanded(atRisk("n1@1")))).as("control: opened before the replay").isTrue();
            replaying.set(true);
            var held = h.aggregator().raiseLanded(holdEnded("n1@1"));

            replaying.set(false);
            h.aggregator().raiseLanded(atRisk("n1@1"));
            h.aggregator().redeliverDue();
            assertThat(answer(held)).as("stale behind the recurrence: never published").isFalse();
            assertThat(codes(h)).containsExactly("dht-departure-sole-copy-at-risk");
        }

        @Test
        @Timeout(10)
        void raiseLanded_replayHeldCloserSupersededAfterTheReplay_falseAndTheNewOneTrue() {
            var replaying = new AtomicBoolean(false);
            var h = Harness.create(Harness.defaultRetention(), OWNER, replaying::get);

            assertThat(landed(h.aggregator().raiseLanded(atRisk("n1@1")))).as("control: opened before the replay").isTrue();
            replaying.set(true);
            var held = h.aggregator().raiseLanded(holdEnded("n1@1"));

            replaying.set(false);
            var newer = h.aggregator().raiseLanded(holdEnded("n1@1"));

            assertThat(answer(held)).as("superseded before the tick: never published").isFalse();
            assertThat(landed(newer)).isTrue();
            h.aggregator().redeliverDue();
            assertThat(codes(h)).containsExactly("dht-departure-sole-copy-at-risk", "dht-departure-hold-ended");
        }

        @Test
        @Timeout(10)
        void raiseLanded_replayHeldCloserWhoseMarkExpired_false() {
            var replaying = new AtomicBoolean(false);
            var clock = new AtomicLong(1_000_000L);
            var h = Harness.create(Harness.defaultRetention(), OWNER, replaying::get, LEADER,
                                   HlcClock.hlcClock(SELF, clock::get, Long.MAX_VALUE));

            assertThat(landed(h.aggregator().raiseLanded(gossipKeyUnknown("10.0.0.1:7000")))).as("control: opened before the replay").isTrue();
            replaying.set(true);
            var held = h.aggregator().raiseLanded(gossipKeyDecrypted("10.0.0.1:7000"));

            assertThat(held.isResolved()).as("control: held during replay").isFalse();
            clock.addAndGet(ClusterEventAggregator.SPOOFABLE_OPEN_TTL_MS + 1);
            h.aggregator().raiseLanded(gossipKeyUnknown("10.0.0.2:7000"));
            replaying.set(false);
            h.aggregator().redeliverDue();
            assertThat(answer(held)).as("its mark expired: never published").isFalse();
            assertThat(codes(h)).containsExactly("gossip-key-unknown-from-peer");
        }

        @Test
        @Timeout(10)
        void raiseLanded_replayHeldCloserOfAKeyTheOpenCapRefused_settlesFalseAtTheTick() {
            var replaying = new AtomicBoolean(false);
            var clock = new AtomicLong(1_000_000L);
            var h = Harness.create(Harness.defaultRetention(), OWNER, replaying::get, LEADER,
                                   HlcClock.hlcClock(SELF, clock::get, Long.MAX_VALUE));

            assertThat(landed(h.aggregator().raiseLanded(gossipKeyUnknown("10.0.0.1:7000")))).as("control: opened before the replay").isTrue();
            replaying.set(true);
            var held = h.aggregator().raiseLanded(gossipKeyDecrypted("10.0.0.1:7000"));

            assertThat(held.isResolved()).as("control: held during replay").isFalse();
            replaying.set(false);
            clock.addAndGet(ClusterEventAggregator.SPOOFABLE_OPEN_TTL_MS + 1);
            for (var i = 0; i < ClusterEventAggregator.MAX_OPEN_RECOVERABLE_PER_CODE; i++) {
                assertThat(landed(h.aggregator().raiseLanded(gossipKeyUnknown("10.1.0." + i + ":7000")))).as("control: the expired mark freed its slot").isTrue();
            }

            assertThat(answer(h.aggregator().raiseLanded(gossipKeyUnknown("10.0.0.1:7000")))).as("the recurrence is refused by the full cap").isFalse();
            assertThat(h.aggregator().openCapDropped()).as("control: refused by the cap").isEqualTo(1L);
            h.aggregator().redeliverDue();
            assertThat(answer(held)).as("the repair kept behind the refusal settles at the tick, never published").isFalse();
            assertThat(codes(h)).doesNotContain("gossip-key-peer-decrypted");
        }

        /// For a `false` expectation: an answer still pending after [#SETTLE] reads `true`, so only a completed `false` passes.
        private static boolean answer(Promise<Boolean> raised) {
            return raised.await(SETTLE)
                         .fold(_ -> true, landed -> landed);
        }

        /// The resolved answer; a promise still pending after [#SETTLE] (or failed) fails the test, so a `false` assertion cannot pass on a promise that never resolved.
        private static boolean landed(Promise<Boolean> raised) {
            return raised.await(SETTLE)
                         .fold(RaiseLanded::unresolved, landed -> landed);
        }

        private static boolean unresolved(Cause cause) {
            throw new AssertionError("the promise did not resolve to an answer: " + cause.message());
        }

        private static List<String> codes(Harness h) {
            return h.events()
                    .stream()
                    .map(event -> event.details().get("code"))
                    .toList();
        }

        private static OperatorWarning atRisk(String subject) {
            return OperatorWarning.operatorWarning(OperatorWarningCode.DHT_DEPARTURE_SOLE_COPY_AT_RISK, subject, "at risk " + subject);
        }

        private static OperatorWarning delivered(String subject) {
            return OperatorWarning.operatorWarning(OperatorWarningCode.DHT_DEPARTURE_SOLE_COPY_DELIVERED, subject, "delivered " + subject);
        }

        private static OperatorWarning holdEnded(String subject) {
            return OperatorWarning.operatorWarning(OperatorWarningCode.DHT_DEPARTURE_HOLD_ENDED, subject, "hold ended " + subject);
        }

        private static OperatorWarning lossAccepted(String subject) {
            return OperatorWarning.operatorWarning(OperatorWarningCode.DHT_DEPARTURE_LOSS_ACCEPTED, subject, "loss accepted " + subject);
        }

        private static OperatorWarning gossipKeyUnknown(String subject) {
            return OperatorWarning.operatorWarning(OperatorWarningCode.GOSSIP_KEY_UNKNOWN_FROM_PEER, subject, "unknown key " + subject);
        }

        private static OperatorWarning gossipKeyDecrypted(String subject) {
            return OperatorWarning.operatorWarning(OperatorWarningCode.GOSSIP_KEY_PEER_DECRYPTED, subject, "decrypted " + subject);
        }
    }

    /// #2034 T22: the observer a drain episode binds turns the push's callbacks into this node's events. The at-risk warning
    /// carries the episode subject `<node>@<drainStartMillis>`; the final report names its sole-copy share and the outcome.
    @Nested
    class DepartureEventsBinding {
        private static final long DRAIN_START_MILLIS = 1_700_000_000_123L;
        private static final TimeSpan SETTLE = TimeSpan.timeSpan(2).seconds();

        @Test
        @Timeout(10)
        void soleCopyAtRisk_raisesTheWarningForTheDrainEpisodeSubject() {
            var h = Harness.create();
            var observer = DhtDeparturePush.departureEvents(h.aggregator(), SELF, DhtDeparturePush.subject(SELF, DRAIN_START_MILLIS));

            assertThat(observer.onSoleCopyAtRisk(2, List.of("k1", "k2")).await(SETTLE).isSuccess()).isTrue();

            assertThat(h.events()).singleElement()
                                  .satisfies(event -> assertThat(event.details()).containsEntry("code", "dht-departure-sole-copy-at-risk")
                                                                                 .containsEntry("subject", "self-node@1700000000123"));
        }

        @Test
        @Timeout(10)
        void soleCopyDelivered_raisesTheRecoveryCodeForTheSameSubject() {
            var h = Harness.create();
            var observer = DhtDeparturePush.departureEvents(h.aggregator(), SELF, DhtDeparturePush.subject(SELF, DRAIN_START_MILLIS));

            assertThat(observer.onSoleCopyAtRisk(2, List.of("k1", "k2")).await(SETTLE).isSuccess()).isTrue();
            assertThat(observer.onSoleCopyDelivered(2).await(SETTLE).isSuccess()).isTrue();

            assertThat(h.events()).hasSize(2);
            assertThat(h.events().get(1).details()).containsEntry("code", "dht-departure-sole-copy-delivered")
                                                   .containsEntry("subject", "self-node@1700000000123");
        }

        @Test
        @Timeout(10)
        void incompleteReportWithSoleKeys_isTheDataAtRiskDepartureReport() {
            var h = Harness.create();
            var observer = DhtDeparturePush.departureEvents(h.aggregator(), SELF, DhtDeparturePush.subject(SELF, DRAIN_START_MILLIS));

            assertThat(observer.onIncompleteReport(5, 2, List.of("k1")).await(SETTLE).isSuccess()).isTrue();

            assertThat(h.events()).singleElement()
                                  .satisfies(event -> assertThat(event.details()).containsEntry("soleCopyAtRisk", "2")
                                                                                 .containsEntry("keysAtRisk", "5")
                                                                                 .containsEntry("outcome", "COMPLETED_WITH_DATA_AT_RISK"));
            assertThat(h.events().getFirst().summary()).contains("completed with data at risk");
        }

        @Test
        @Timeout(10)
        void incompleteReportWithoutSoleKeys_isAPlainIncompletePush() {
            var h = Harness.create();
            var observer = DhtDeparturePush.departureEvents(h.aggregator(), SELF, DhtDeparturePush.subject(SELF, DRAIN_START_MILLIS));

            observer.onIncompleteReport(5, 0, List.of("k1")).await(SETTLE);

            assertThat(h.events()).singleElement()
                                  .satisfies(event -> assertThat(event.details()).containsEntry("outcome", "COMPLETED"));
            assertThat(h.events().getFirst().summary()).doesNotContain("data at risk");
        }
    }

    private static Promise<Unit> throwingPublish(ClusterEvent event) {
        throw new IllegalStateException("publish threw for " + event.type());
    }
}
