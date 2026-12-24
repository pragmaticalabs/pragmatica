// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.

package org.pragmatica.aether.slice.kvstore;

import java.util.EnumSet;

import org.junit.jupiter.api.Test;
import org.pragmatica.aether.slice.kvstore.AetherValue.NodeRecordValue;
import org.pragmatica.cluster.state.kvstore.HolderFenced;
import org.pragmatica.lang.Option;

import static org.assertj.core.api.Assertions.assertThat;

/// The fence accessors of [NodeRecordValue] (membership plan lane L1): the version is the record epoch, the holder is the
/// live boot token while the phase holds a process life and a marker no token can equal otherwise, and the row never
/// releases.
class NodeRecordHolderFenceTest {
    private static final EnumSet<NodePhase> LIVE = EnumSet.of(NodePhase.ADMITTED, NodePhase.ACTIVE, NodePhase.DRAINING);

    private static NodeRecordValue record(long recordEpoch, NodePhase phase, Option<BootToken> bootToken) {
        return NodeRecordValue.nodeRecordValue(recordEpoch,
                                               phase,
                                               NodeRecordRole.CORE,
                                               Option.none(),
                                               Option.none(),
                                               Option.none(),
                                               bootToken,
                                               Option.none(),
                                               Option.none(),
                                               Option.none(),
                                               0L,
                                               0,
                                               Option.none());
    }

    @Test
    void record_isOnTheVersionChainAndHolderFenced() {
        assertThat(record(1, NodePhase.RESERVED, Option.none())).isInstanceOf(HolderFenced.class);
    }

    @Test
    void fenceVersion_isTheRecordEpoch() {
        assertThat(record(7, NodePhase.ACTIVE, Option.none()).fenceVersion()).isEqualTo(7L);
        assertThat(record(Long.MAX_VALUE, NodePhase.ACTIVE, Option.none()).fenceVersion()).isEqualTo(Long.MAX_VALUE);
    }

    @Test
    void fenceHolder_isTheLiveBootToken_inEveryPhaseThatHoldsALife() {
        for (var phase : LIVE) {
            assertThat(record(3, phase, Option.some(BootToken.bootToken(42L))).fenceHolder()).as(phase.name()).isEqualTo("42");
        }
    }

    @Test
    void fenceHolder_isTheDeadMarker_inEveryOtherPhase_evenWithATokenBound() {
        for (var phase : NodePhase.values()) {
            if (!LIVE.contains(phase)) {
                assertThat(record(3, phase, Option.some(BootToken.bootToken(42L))).fenceHolder()).as(phase.name())
                                                                                               .isEqualTo(NodeRecordValue.NO_HOLDER);
            }
        }
    }

    @Test
    void fenceHolder_isTheDeadMarker_whenALivePhaseHasNoToken() {
        for (var phase : LIVE) {
            assertThat(record(3, phase, Option.none()).fenceHolder()).as(phase.name()).isEqualTo(NodeRecordValue.NO_HOLDER);
        }
    }

    @Test
    void deadMarker_isNotTheTextOfAnyBootToken() {
        for (var value : new long[] {0L, 1L, -1L, Long.MIN_VALUE, Long.MAX_VALUE}) {
            assertThat(BootToken.bootToken(value).asHolderToken()).isNotEqualTo(NodeRecordValue.NO_HOLDER);
        }
    }

    @Test
    void fenceReleases_isAlwaysFalse() {
        for (var phase : NodePhase.values()) {
            assertThat(record(3, phase, Option.some(BootToken.bootToken(1L))).fenceReleases()).as(phase.name()).isFalse();
        }
    }
}
