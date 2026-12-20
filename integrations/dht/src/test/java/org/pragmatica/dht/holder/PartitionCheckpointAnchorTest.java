// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.dht.holder;

import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.Set;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.dht.api.CommunityId;
import org.pragmatica.dht.api.RingId;
import org.pragmatica.dht.api.RingView;
import org.pragmatica.dht.holder.HolderError.CheckpointDamaged;
import org.pragmatica.lang.Option;

import static org.assertj.core.api.Assertions.assertThat;
import static org.pragmatica.dht.api.DelSeq.delSeq;
import static org.pragmatica.dht.api.GcStamp.gcStamp;
import static org.pragmatica.dht.api.RingView.ringView;
import static org.pragmatica.dht.holder.HolderFixtures.refusal;
import static org.pragmatica.dht.holder.HolderFixtures.succeeded;

/// C6 (C-D9B-2 G2, G8): the anchor's size is MEASURED at real views, not assumed. A view's sets hold the ring's members
/// (RingView), the global ring's members are the core nodes, at most 9 (ConsensusTierBounds.MAXIMUM_CORE_NODES), and a
/// NodeId is as long as the code that mints it makes it: `node-<ulid>` 31 B, a cloud `aether-node-<ulid>` 38 B, a docker
/// core node `aether-<cluster>-node-<ulid>` up to 102 B with a 63-character cluster name (ClusterName's pattern). Each
/// size is printed as an `ANCHOR-SIZE` line for the report; the layout is pinned by the exact counts, the worst case
/// included as the upper bound. dht.md section 5 (C6 ruling (a)) states the size as `114 + 2n(4 + idLen)` bytes for n
/// members of idLen bytes each, plus the 17-byte frame on disk; every measured size is checked against that formula.
class PartitionCheckpointAnchorTest {
    private static final String LONGEST_CLUSTER = "c".repeat(63);
    private static final int FRAME_BYTES = 17;

    /// dht.md section 5: the anchor value for a view of `members` members whose ids are `idLength` bytes each.
    private static int specifiedSize(int members, int idLength) {
        return 114 + 2 * members * (4 + idLength);
    }

    private static RingView viewOf(int members, int rf, Supplier<NodeId> ids) {
        Set<NodeId> nodes = IntStream.range(0, members).mapToObj(_ -> ids.get()).collect(Collectors.toSet());

        return ringView(RingId.Global.global(), 1, 1, 1, rf, rf / 2 + 1, nodes, nodes);
    }

    private static PartitionCheckpointAnchor anchorOver(RingView view) {
        return PartitionCheckpointAnchor.partitionCheckpointAnchor(3,
                                                                   120,
                                                                   7_000,
                                                                   view,
                                                                   delSeq(1, 9),
                                                                   delSeq(1, 4),
                                                                   Option.some(gcStamp(1, 2)));
    }

    private static int measured(String label, int members, int rf, Supplier<NodeId> ids) {
        var size = succeeded(anchorOver(viewOf(members, rf, ids)).encoded()).length;
        var idLength = ids.get()
                          .id()
                          .getBytes(StandardCharsets.UTF_8).length;

        System.out.println(String.format(Locale.ROOT,
                                         "ANCHOR-SIZE %s members=%d idLen=%d value=%d onDisk=%d formula=%d",
                                         label,
                                         members,
                                         idLength,
                                         size,
                                         size + FRAME_BYTES,
                                         specifiedSize(members, idLength)));

        assertThat(size).as("%s: the spec's 114 + 2n(4 + idLen) at n=%d, idLen=%d", label, members, idLength)
                        .isEqualTo(specifiedSize(members, idLength));

        return size;
    }

    @Test
    void anchorSize_isMeasuredAtRealViews_andTheWorstCaseIsPinned() {
        assertThat(measured("rf3-node", 3, 3, NodeId::randomNodeId)).isEqualTo(324);
        assertThat(measured("rf3-cloud", 3, 3, () -> NodeId.randomNodeId("aether-node"))).isEqualTo(366);
        assertThat(measured("rf5-node", 5, 5, NodeId::randomNodeId)).isEqualTo(464);
        assertThat(measured("rf5-cloud", 5, 5, () -> NodeId.randomNodeId("aether-node"))).isEqualTo(534);
        assertThat(measured("core9-cloud", 9, 5, () -> NodeId.randomNodeId("aether-node"))).isEqualTo(870);
        assertThat(measured("core9-docker63", 9, 5, () -> NodeId.randomNodeId("aether-" + LONGEST_CLUSTER + "-node")))
            .as("the worst case the config allows for minted ids: an upper bound").isEqualTo(2022);
    }

    @Test
    void anchor_roundTrips_withAndWithoutACollectedStamp_andOnACommunityRing() {
        var global = anchorOver(viewOf(3, 3, NodeId::randomNodeId));
        var community = PartitionCheckpointAnchor.partitionCheckpointAnchor(5,
                                                                            0,
                                                                            0,
                                                                            ringView(RingId.Community.community(CommunityId.communityId("eu-1")),
                                                                                     2, 3, 4, 3, 2,
                                                                                     Set.of(NodeId.randomNodeId()),
                                                                                     Set.of()),
                                                                            delSeq(2, 0),
                                                                            delSeq(1, 0),
                                                                            Option.none());

        assertThat(succeeded(PartitionCheckpointAnchor.decoded(3, succeeded(global.encoded())))).isEqualTo(global);
        assertThat(succeeded(PartitionCheckpointAnchor.decoded(5, succeeded(community.encoded())))).isEqualTo(community);
    }

    @Test
    void decoded_refusesTrailingBytes_aTruncatedValue_andAnotherGeneration() {
        var value = succeeded(anchorOver(viewOf(3, 3, NodeId::randomNodeId)).encoded());
        var longer = new byte[value.length + 1];
        var shorter = new byte[value.length - 1];

        System.arraycopy(value, 0, longer, 0, value.length);
        System.arraycopy(value, 0, shorter, 0, shorter.length);

        assertThat(refusal(PartitionCheckpointAnchor.decoded(3, longer))).as("trailing bytes").isInstanceOf(CheckpointDamaged.class);
        assertThat(refusal(PartitionCheckpointAnchor.decoded(3, shorter))).as("truncated").isInstanceOf(CheckpointDamaged.class);
        assertThat(refusal(PartitionCheckpointAnchor.decoded(4, value))).as("another generation")
                                                                       .isInstanceOf(CheckpointDamaged.class);
    }
}
