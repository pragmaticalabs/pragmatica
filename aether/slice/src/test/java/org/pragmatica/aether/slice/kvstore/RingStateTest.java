// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.slice.kvstore;

import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.pragmatica.aether.slice.kvstore.AetherKey.ClusterStateKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.RingStateKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.RuntimeKey;
import org.pragmatica.aether.slice.kvstore.AetherValue.RingStateValue;
import org.pragmatica.cluster.state.kvstore.LeaderAuthorizedKey;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.dht.api.CommunityId;
import org.pragmatica.dht.api.RingId;
import org.pragmatica.lang.Option;

import static org.assertj.core.api.Assertions.assertThat;

/// Membership Wave 1, lane L5b1 (A-6): the per-ring state key and its value. The enforcer of C-L5B-3 am.1 (1)-(2) is pinned here:
/// [RingStateValue#ringStateValue] refuses a GLOBAL state that carries a `ringEpoch` (`GlobalRingAuthority` is the one writer of GLOBAL
/// ring epochs) and accepts one without; it refuses every community ring, which core KV never holds (C-L5B-5).
class RingStateTest {
    private static final RingId GLOBAL = RingId.Global.global();
    private static final RingId COMMUNITY = RingId.Community.community(CommunityId.communityId("eu-west"));
    private static final RingFence FENCE = RingFence.ringFence(NodeId.nodeId("core-7").unwrap(), BootToken.bootToken(42L), 3L);

    @Test
    void ringStateKey_global_buildsKey() {
        var key = RingStateKey.ringStateKey(GLOBAL);

        assertThat(key.ringId()).isEqualTo(GLOBAL);
        assertThat(key.asString()).isEqualTo("ring-state/global");
        assertThat(key.toString()).isEqualTo(key.asString());
    }

    @Test
    void ringStateKey_community_buildsKey() {
        var key = RingStateKey.ringStateKey(COMMUNITY);

        assertThat(key.ringId()).isEqualTo(COMMUNITY);
        assertThat(key.asString()).isEqualTo("ring-state/community/eu-west");
    }

    @Test
    void ringStateKey_parse_roundTrip_preservesGlobalRing() {
        var key = RingStateKey.ringStateKey(GLOBAL);

        RingStateKey.ringStateKey(key.asString())
                    .onFailureRun(Assertions::fail)
                    .onSuccess(parsed -> assertThat(parsed).isEqualTo(key));
    }

    @Test
    void ringStateKey_parse_roundTrip_preservesCommunityRing() {
        var key = RingStateKey.ringStateKey(COMMUNITY);

        RingStateKey.ringStateKey(key.asString())
                    .onFailureRun(Assertions::fail)
                    .onSuccess(parsed -> assertThat(parsed).isEqualTo(key));
    }

    @Test
    void ringStateKey_parse_wrongPrefix_fails() {
        assertThat(RingStateKey.ringStateKey("ring-states/global").isFailure()).isTrue();
        assertThat(RingStateKey.ringStateKey("node-record/global").isFailure()).isTrue();
    }

    @Test
    void ringStateKey_parse_unknownOrIncompleteRing_fails() {
        assertThat(RingStateKey.ringStateKey("ring-state/").isFailure()).isTrue();
        assertThat(RingStateKey.ringStateKey("ring-state/core").isFailure()).isTrue();
        assertThat(RingStateKey.ringStateKey("ring-state/community/").isFailure()).isTrue();
        assertThat(RingStateKey.ringStateKey("ring-state/globalx").isFailure()).isTrue();
    }

    @Test
    void ringStateKey_isRuntimeState_neverClusterState_andLeaderAuthorized() {
        var key = RingStateKey.ringStateKey(GLOBAL);

        assertThat(key).isInstanceOf(RuntimeKey.class)
                       .isNotInstanceOf(ClusterStateKey.class)
                       .isInstanceOf(LeaderAuthorizedKey.class);
    }

    @Test
    void ringStateKey_isExcludedFromTheWorkerReplica() {
        assertThat(ReplicaFilter.excludesAetherKey(RingStateKey.ringStateKey(GLOBAL))).as("GLOBAL ring state EXCLUDED").isTrue();
        assertThat(ReplicaFilter.excludesAetherKey(RingStateKey.ringStateKey(COMMUNITY))).as("community ring state EXCLUDED").isTrue();
    }

    @Test
    void ringStateValue_globalWithRingEpoch_isRefused() {
        RingStateValue.ringStateValue(GLOBAL, Option.some(7L), 2L, Option.none())
                      .onSuccess(value -> Assertions.fail("GLOBAL ring state accepted a ringEpoch: " + value))
                      .onFailure(cause -> assertThat(cause).isEqualTo(RingStateValue.GLOBAL_RING_EPOCH_REFUSED));
    }

    @Test
    void ringStateValue_globalWithoutRingEpoch_succeeds() {
        RingStateValue.ringStateValue(GLOBAL, Option.none(), 2L, Option.some(FENCE))
                      .onFailureRun(Assertions::fail)
                      .onSuccess(value -> assertThat(value.ringEpoch().isEmpty()).isTrue())
                      .onSuccess(value -> assertThat(value.lastDrainSeq()).isEqualTo(2L))
                      .onSuccess(value -> assertThat(value.fence()).isEqualTo(Option.some(FENCE)));
    }

    /// C-L5B-5: community `c`'s ring state lives in governor `c`'s star-commit log (Wave 4), never core KV. Failing input: a core write of
    /// `RingStateKey(Community c)`, with or without an epoch, is refused by the factory.
    @Test
    void ringStateValue_communityWithRingEpoch_isRefused() {
        RingStateValue.ringStateValue(COMMUNITY,
                                      Option.some(7L),
                                      2L,
                                      Option.none())
                      .onSuccess(value -> Assertions.fail("community ring state accepted in core KV: " + value))
                      .onFailure(cause -> assertThat(cause).isEqualTo(RingStateValue.COMMUNITY_RING_REFUSED));
    }

    @Test
    void ringStateValue_communityWithoutRingEpoch_isRefused() {
        RingStateValue.ringStateValue(COMMUNITY,
                                      Option.none(),
                                      2L,
                                      Option.some(FENCE))
                      .onSuccess(value -> Assertions.fail("community ring state accepted in core KV: " + value))
                      .onFailure(cause -> assertThat(cause).isEqualTo(RingStateValue.COMMUNITY_RING_REFUSED));
    }
}
