// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// See LICENSE in the repository root for full terms.
package org.pragmatica.cluster.metrics;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import org.pragmatica.cluster.metrics.ClusterSyncMessage.ClusterSyncPing;
import org.pragmatica.consensus.ConsensusCodecs;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.drain.AcceptId;
import org.pragmatica.consensus.drain.DrainCodecs;
import org.pragmatica.consensus.drain.DrainView;
import org.pragmatica.consensus.drain.OpenDrain;
import org.pragmatica.consensus.drain.Origin;
import org.pragmatica.lang.Option;
import org.pragmatica.serialization.SliceCodec;

import io.netty.buffer.Unpooled;
import org.junit.jupiter.api.Test;

import static org.pragmatica.serialization.FrameworkCodecs.frameworkCodecs;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;


/// `ClusterSyncPing` carries the leader's GLOBAL `drainNodes` set alongside the global
/// `evictionHints` set. The compact constructor defensively copies both (null → empty); the
/// legacy factory defaults `drainNodes` to the empty set.
class ClusterSyncPingTest {
    private static final NodeId SENDER = NodeId.nodeId("sender").unwrap();
    private static final NodeId PEER_A = NodeId.nodeId("peer-a").unwrap();
    private static final NodeId PEER_B = NodeId.nodeId("peer-b").unwrap();

    @Test
    void constructor_drainNodes_isPreserved() {
        var ping = new ClusterSyncPing(SENDER,
                                       Map.of(),
                                       1L,
                                       0L,
                                       1L,
                                       0L,
                                       Set.of(),
                                       Map.of(PEER_A, 11L, PEER_B, 12L),
                                       Map.of(),
                                       Set.of(),
                                       true,
                                       true);

        assertThat(ping.drainNodes()).containsExactlyInAnyOrderEntriesOf(Map.of(PEER_A, 11L, PEER_B, 12L));
    }

    @Test
    void constructor_drainNodes_isDefensivelyCopied() {
        var mutable = new HashMap<NodeId, Long>();

        mutable.put(PEER_A, 0L);
        var ping = new ClusterSyncPing(SENDER, Map.of(), 1L, 0L, 1L, 0L, Set.of(), mutable, Map.of(), Set.of(), true, true);

        mutable.put(PEER_B, 0L);
        assertThat(ping.drainNodes()).containsOnlyKeys(PEER_A);
    }

    @Test
    void constructor_drainNodes_isImmutable() {
        var ping = new ClusterSyncPing(SENDER,
                                       Map.of(),
                                       1L,
                                       0L,
                                       1L,
                                       0L,
                                       Set.of(),
                                       Map.of(PEER_A, 0L),
                                       Map.of(),
                                       Set.of(),
                                       true,
                                       true);

        assertThatThrownBy(() -> ping.drainNodes()
                                     .put(PEER_B, 0L)).isInstanceOf(UnsupportedOperationException.class);
    }

    /// Codec round-trip: a `ClusterSyncPing` carrying a non-empty `dispatchedNodes` set serializes
    /// and deserializes to an equal value through the generated `@Codec` machinery (mirrors how the
    /// existing `drainNodes` / `evictionHints` `Set<NodeId>` fields are encoded). Proves the new
    /// field crosses the wire.
    @Test
    void codecRoundTrip_dispatchedNodes_preservedAcrossSerialization() {
        var codec = pingCodec();
        var original = new ClusterSyncPing(SENDER,
                                           Map.of(PEER_A, new MetricObservation(4L, 9L, 12345L, Map.of("cpu", 0.5))),
                                           7L,
                                           0L,
                                           7L,
                                           3L,
                                           Set.of(PEER_A),
                                           Map.of(PEER_B, 0L),
                                           Map.of(),
                                           Set.of(PEER_A, PEER_B),
                                           true,
                                           true);
        var buffer = Unpooled.buffer();

        codec.write(buffer, original);
        ClusterSyncPing decoded = codec.read(buffer);

        assertThat(decoded.dispatchedNodes()).containsExactlyInAnyOrder(PEER_A, PEER_B);
        assertThat(decoded).isEqualTo(original);
    }

    /// Codec round-trip with an EMPTY dispatched set still deserializes to an equal value (the empty
    /// set is the steady-state on followers and on a leader with nothing in flight).
    @Test
    void codecRoundTrip_emptyDispatchedNodes_preserved() {
        var codec = pingCodec();
        var original = new ClusterSyncPing(SENDER,
                                           Map.of(),
                                           2L,
                                           0L,
                                           2L,
                                           0L,
                                           Set.of(),
                                           Map.of(),
                                           Map.of(),
                                           Set.of(),
                                           true,
                                           true);
        var buffer = Unpooled.buffer();

        codec.write(buffer, original);
        ClusterSyncPing decoded = codec.read(buffer);

        assertThat(decoded.dispatchedNodes()).isEmpty();
        assertThat(decoded).isEqualTo(original);
    }

    /// #3413 P10b: the drain view crosses the wire. A ping carrying a view with an open drain decodes to an equal value, and a ping built
    /// through the pre-view constructor carries `none`, so the older call sites stay senders that stamp nothing.
    @Test
    void codecRoundTrip_drainView_preservedAcrossSerialization() {
        var codec = pingCodec();
        var open = OpenDrain.openDrain(PEER_B, AcceptId.acceptId(UUID.randomUUID()), 3L, Origin.OPERATOR, true, Option.none(), 0L);
        var view = DrainView.drainView(41L, List.of(open), List.of());
        var original = new ClusterSyncPing(SENDER,
                                           Map.of(),
                                           2L,
                                           0L,
                                           2L,
                                           0L,
                                           Set.of(),
                                           Map.of(PEER_B, 0L),
                                           Map.of(),
                                           Set.of(),
                                           true,
                                           true,
                                           DirectoryVersion.NONE,
                                           Option.none(),
                                           Option.some(view));
        var buffer = Unpooled.buffer();

        codec.write(buffer, original);
        ClusterSyncPing decoded = codec.read(buffer);

        assertThat(decoded.drainView()).isEqualTo(Option.some(view));
        assertThat(decoded).isEqualTo(original);
    }

    @Test
    void constructor_withoutDrainView_carriesNone() {
        var ping = new ClusterSyncPing(SENDER, Map.of(), 2L, 0L, 2L, 0L, Set.of(), Map.of(), Map.of(), Set.of(), true, true);

        assertThat(ping.drainView()).isEqualTo(Option.none());
    }

    /// Codec resolved over the framework codecs + the consensus codecs (`NodeId`) + the drain codecs (`DrainView`) + the metrics
    /// module codecs (`ClusterSyncPing`), mirroring how the production wire serializer is assembled.
    private static SliceCodec pingCodec() {
        var codecs = new ArrayList<SliceCodec.TypeCodec<?>>();

        codecs.addAll(ConsensusCodecs.CODECS);
        codecs.addAll(DrainCodecs.CODECS);
        codecs.addAll(MetricsCodecs.CODECS);

        return SliceCodec.sliceCodec(frameworkCodecs(), codecs);
    }
}
