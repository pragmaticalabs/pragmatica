// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.cluster;

import java.util.Set;

import org.junit.jupiter.api.Test;

import org.pragmatica.consensus.NodeId;
import org.pragmatica.lang.Option;

import java.util.Arrays;
import java.util.function.ToLongFunction;

import static org.assertj.core.api.Assertions.assertThat;
import static org.pragmatica.consensus.NodeId.nodeId;

/// #1050 / #1062 — the liveness predicates, pinned term by term and deterministically (no scheduler, no timing).
/// `live` is keyed on liveness EVIDENCE (raw SWIM, or the leader's transport), never on membership projection
/// (verify-1058). `demonstrablyLive` adds a counted membership. `replayProtected` adds tracked and in-flight.
class MembershipLivenessTest {
    private static final NodeId TARGET = nodeId("node-d").unwrap();

    private static MembershipLiveness liveness(Set<NodeId> counted,
                                               Set<NodeId> tracked,
                                               Set<NodeId> swimAlive,
                                               Set<NodeId> transport,
                                               Set<NodeId> inFlight) {
        return MembershipLiveness.membershipLiveness(() -> counted,
                                                     () -> tracked,
                                                     swimAlive::contains,
                                                     transport::contains,
                                                     () -> inFlight,
                                                     () -> 5,
                                                     _ -> Option.none());
    }

    /// A DEPARTING target (not counted) that raw SWIM still sees alive is live.
    @Test
    void live_departingButSwimAlive_isLive() {
        assertThat(liveness(Set.of(), Set.of(TARGET), Set.of(TARGET), Set.of(), Set.of()).live(TARGET)).isTrue();
    }

    /// A DEPARTING target (not counted) that the leader's transport still reaches is live.
    @Test
    void live_departingButTransportConnected_isLive() {
        assertThat(liveness(Set.of(), Set.of(TARGET), Set.of(), Set.of(TARGET), Set.of()).live(TARGET)).isTrue();
    }

    /// Counted membership alone is NOT liveness evidence: SWIM-dead and disconnected means not live.
    @Test
    void live_countedButSwimDeadAndDisconnected_isNotLive() {
        assertThat(liveness(Set.of(TARGET), Set.of(TARGET), Set.of(), Set.of(), Set.of()).live(TARGET)).isFalse();
    }

    @Test
    void demonstrablyLive_countedOnly_isLive() {
        assertThat(liveness(Set.of(TARGET), Set.of(), Set.of(), Set.of(), Set.of()).demonstrablyLive(TARGET)).isTrue();
    }

    @Test
    void demonstrablyLive_noEvidence_isNotLive() {
        assertThat(liveness(Set.of(), Set.of(TARGET), Set.of(), Set.of(), Set.of(TARGET)).demonstrablyLive(TARGET)).isFalse();
    }

    @Test
    void replayProtected_trackedOnly_isProtected() {
        assertThat(liveness(Set.of(), Set.of(TARGET), Set.of(), Set.of(), Set.of()).replayProtected(TARGET)).isTrue();
    }

    @Test
    void replayProtected_inFlightOnly_isProtected() {
        assertThat(liveness(Set.of(), Set.of(), Set.of(), Set.of(), Set.of(TARGET)).replayProtected(TARGET)).isTrue();
    }

    @Test
    void replayProtected_noEvidence_isUnprotected() {
        assertThat(liveness(Set.of(), Set.of(), Set.of(), Set.of(), Set.of()).replayProtected(TARGET)).isFalse();
    }

    /// SF-1: protected by raw SWIM life and nothing else — the shape the replay parks.
    @Test
    void swimOnlyProtected_swimAliveAlone_isTrue() {
        assertThat(liveness(Set.of(), Set.of(), Set.of(TARGET), Set.of(), Set.of()).swimOnlyProtected(TARGET)).isTrue();
    }

    /// Any second protection — tracked, counted, in flight, or the link up — is not SWIM-only; nor is no SWIM life.
    @Test
    void swimOnlyProtected_anyOtherProtection_orNoSwimLife_isFalse() {
        assertThat(liveness(Set.of(), Set.of(TARGET), Set.of(TARGET), Set.of(), Set.of()).swimOnlyProtected(TARGET)).as("tracked").isFalse();
        assertThat(liveness(Set.of(TARGET), Set.of(), Set.of(TARGET), Set.of(), Set.of()).swimOnlyProtected(TARGET)).as("counted").isFalse();
        assertThat(liveness(Set.of(), Set.of(), Set.of(TARGET), Set.of(), Set.of(TARGET)).swimOnlyProtected(TARGET)).as("in flight").isFalse();
        assertThat(liveness(Set.of(), Set.of(), Set.of(TARGET), Set.of(TARGET), Set.of()).swimOnlyProtected(TARGET)).as("link up").isFalse();
        assertThat(liveness(Set.of(), Set.of(), Set.of(), Set.of(), Set.of()).swimOnlyProtected(TARGET)).as("no SWIM life").isFalse();
    }

    private static final long T0 = 11L;
    private static final long T1 = 12L;

    private static MembershipLiveness.ProcessLiveness processLiveness(Set<NodeId> counted, ToLongFunction<NodeId> tokenOf) {
        return liveness(counted, Set.of(), Set.of(), Set.of(), Set.of()).withTokenOf(tokenOf);
    }

    /// R15 row 18 (a): the node is demonstrably live and the leader's recorded token is the entry's: the process is live.
    @Test
    void processLive_liveAndSameToken_isLive() {
        assertThat(processLiveness(Set.of(TARGET), _ -> T0).processLive(TARGET, T0)).isTrue();
    }

    /// R15 row 18 (b): the leader has recorded no token (`0`, a restarted leader): UNKNOWN is not "different", so it still refuses.
    @Test
    void processLive_liveAndLeaderTokenUnknown_isLive() {
        assertThat(processLiveness(Set.of(TARGET), _ -> 0L).processLive(TARGET, T0)).isTrue();
    }

    /// The entry's own token is unknown: UNKNOWN on that side too.
    @Test
    void processLive_liveAndEntryTokenUnknown_isLive() {
        assertThat(processLiveness(Set.of(TARGET), _ -> T1).processLive(TARGET, 0L)).isTrue();
    }

    /// R15 row 18 (c): live, but the leader KNOWS another process runs under the id: that process is not live.
    @Test
    void processLive_liveAndKnownDifferentToken_isNotLive() {
        assertThat(processLiveness(Set.of(TARGET), _ -> T1).processLive(TARGET, T0)).isFalse();
    }

    /// No evidence of life is not live, whatever the tokens say.
    @Test
    void processLive_notDemonstrablyLive_isNotLive() {
        assertThat(processLiveness(Set.of(), _ -> T0).processLive(TARGET, T0)).isFalse();
        assertThat(processLiveness(Set.of(), _ -> 0L).processLive(TARGET, T0)).isFalse();
    }

    /// The token is read for the asked node, not for a fixed one.
    @Test
    void processLive_readsTheTokenOfTheAskedNode() {
        var other = nodeId("node-e").unwrap();
        var both = liveness(Set.of(TARGET, other), Set.of(), Set.of(), Set.of(), Set.of()).withTokenOf(node -> node.equals(TARGET) ? T0 : T1);

        assertThat(both.processLive(TARGET, T0)).isTrue();
        assertThat(both.processLive(other, T0)).isFalse();
    }

    /// G22 item 2, R15 row 19 (the definition half): `processLive` has ONE definition, and only on the type a `tokenOf`-taking
    /// factory returns. A liveness built without a token source does not offer it (the API is the enforcer; this pins it).
    @Test
    void processLive_isOnlyOnTheTokenBoundType() {
        assertThat(Arrays.stream(MembershipLiveness.class.getDeclaredMethods()).map(java.lang.reflect.Method::getName)).doesNotContain("processLive");
        assertThat(Arrays.stream(MembershipLiveness.ProcessLiveness.class.getDeclaredMethods()).filter(method -> method.getName().equals("processLive"))).hasSize(1);
    }
}
