// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.dht.api;

import java.util.Set;

import org.pragmatica.consensus.NodeId;

import org.junit.jupiter.api.Test;

import static org.pragmatica.dht.api.DelSeq.delSeq;
import static org.pragmatica.dht.api.GcStamp.gcStamp;
import static org.pragmatica.dht.api.RingId.Global.global;
import static org.pragmatica.dht.api.RingVersion.ringVersion;
import static org.pragmatica.dht.api.RingView.ringView;
import static org.assertj.core.api.Assertions.assertThat;


/// `GcStamp`, `DelSeq` and `RingVersion` order lexicographically: the authority incarnation first, then the counter
/// under it, so a later incarnation dominates any counter of an earlier one.
class StampOrderTest {
    @Test
    void gcStamp_ordersByAuthIncThenGcEpoch() {
        assertThat(gcStamp(1, 2)).isLessThan(gcStamp(1, 3));
        assertThat(gcStamp(1, 9)).isLessThan(gcStamp(2, 0));
        assertThat(gcStamp(2, 4)).isEqualByComparingTo(gcStamp(2, 4));
    }

    @Test
    void delSeq_ordersByAuthIncThenDelIdx() {
        assertThat(delSeq(1, 2)).isLessThan(delSeq(1, 3));
        assertThat(delSeq(1, 9)).isLessThan(delSeq(2, 0));
        assertThat(delSeq(2, 4)).isEqualByComparingTo(delSeq(2, 4));
    }

    @Test
    void ringVersion_ordersByAuthIncThenRingEpoch() {
        assertThat(ringVersion(1, 2)).isLessThan(ringVersion(1, 3));
        assertThat(ringVersion(1, 9)).isLessThan(ringVersion(2, 0));
        assertThat(ringVersion(2, 4)).isEqualByComparingTo(ringVersion(2, 4));
    }

    @Test
    void ringView_projectsItsVersionAndSweep() {
        var view = ringView(global(),
                            4,
                            7,
                            2,
                            3,
                            2,
                            Set.of(NodeId.randomNodeId()),
                            Set.of());

        assertThat(view.version()).isEqualTo(ringVersion(4, 7));
        assertThat(view.gcStamp()).isEqualTo(gcStamp(4, 2));
    }
}
