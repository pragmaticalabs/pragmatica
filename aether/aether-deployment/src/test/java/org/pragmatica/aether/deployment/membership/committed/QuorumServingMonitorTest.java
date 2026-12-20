// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.membership.committed;

import java.util.Set;
import java.util.stream.IntStream;

import org.pragmatica.aether.deployment.membership.committed.QuorumServingRule.RequestClass;
import org.pragmatica.aether.slice.kvstore.AetherValue.QuorumHeartbeatValue;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static org.pragmatica.aether.deployment.membership.committed.NodeSideFixture.A;
import static org.pragmatica.aether.deployment.membership.committed.NodeSideFixture.N;
import static org.pragmatica.aether.deployment.membership.committed.NodeSideFixture.TIMEOUT;
import static org.pragmatica.aether.deployment.membership.committed.NodeSideFixture.VOTERS;
import static org.pragmatica.aether.deployment.membership.committed.NodeSideFixture.applied;
import static org.assertj.core.api.Assertions.assertThat;


/// The node side of the quorum monitor, driven with delivered [QuorumHeartbeatValue]s and timer ticks. Failing inputs: a
/// value whose ballots are one of three voters (its voters are a majority, its ballots are not), `QuorumTimeout` ticks
/// without a heartbeat and the heal after them, and a value replayed or reinstalled at or below the last observed slot
/// (C-L9-2 must-fail 2).
class QuorumServingMonitorTest {
    @Test
    void onDelivered_majorityBallots_serves() {
        var monitor = activeMonitor();

        monitor.onDelivered(majority(1));
        assertThat(monitor.serves(RequestClass.ORDINARY)).isTrue();
        assertThat(monitor.nodeSide().quorum().lastBallotSlot()).isEqualTo(1);
        assertThat(monitor.nodeSide().quorum().observedBallots()).containsExactlyInAnyOrder(N, A);
    }

    /// The ballots are read from the value, never from its voters: a value over three voters carrying one ballot is a
    /// minority however many voters it names.
    @Test
    void onDelivered_minorityBallots_doesNotServe() {
        var monitor = activeMonitor();

        monitor.onDelivered(minority(1));
        assertThat(monitor.serves(RequestClass.ORDINARY)).isFalse();
        assertThat(monitor.nodeSide().quorum().lastBallotSlot()).isEqualTo(1);
        assertThat(monitor.nodeSide().quorum().observedBallots()).containsExactly(N);
    }

    @Test
    void onTick_quorumTimeoutTicksWithoutHeartbeat_haltsThenHealsOnAHigherMajority() {
        var monitor = servingMonitor();

        tick(monitor, TIMEOUT.ticks() - 1);
        assertThat(monitor.serves(RequestClass.ORDINARY)).isTrue();
        tick(monitor, 1);
        assertThat(monitor.serves(RequestClass.ORDINARY)).isFalse();
        monitor.onDelivered(majority(2));
        assertThat(monitor.serves(RequestClass.ORDINARY)).isTrue();
        assertThat(monitor.nodeSide().quorum().noProgressTicks()).isZero();
    }

    /// C-L9-2 must-fail 2: a halted node receives the last observed value again (replayed after a snapshot install)
    /// and an older one (a snapshot reinstalling a stale heartbeat). Neither advances the slot, so neither counts.
    @Test
    void onDelivered_slotAtOrBelowLastObserved_doesNotCount() {
        var monitor = servingMonitor();

        monitor.onDelivered(majority(5));
        tick(monitor, TIMEOUT.ticks());
        assertThat(monitor.serves(RequestClass.ORDINARY)).isFalse();
        monitor.onDelivered(majority(5));
        assertThat(monitor.serves(RequestClass.ORDINARY)).isFalse();
        monitor.onDelivered(majority(4));
        assertThat(monitor.serves(RequestClass.ORDINARY)).isFalse();
        assertThat(monitor.nodeSide().quorum().lastBallotSlot()).isEqualTo(5);
        assertThat(monitor.nodeSide().quorum().noProgressTicks()).isEqualTo(TIMEOUT.ticks());
    }

    @ParameterizedTest
    @CsvSource({"VERIFIED_IMMUTABLE_GLOBAL_GET, true", "ORDINARY, false"})
    void serves_whileHalted_servesOnlyVerifiedImmutableGlobalGets(RequestClass requestClass, boolean served) {
        var monitor = servingMonitor();

        tick(monitor, TIMEOUT.ticks());
        assertThat(monitor.serves(requestClass)).isEqualTo(served);
    }

    /// `N` ACTIVE at ep 2, no heartbeat observed.
    private static QuorumServingMonitor activeMonitor() {
        return QuorumServingMonitor.quorumServingMonitor(applied(NodePhase.ACTIVE, 2));
    }

    /// `N` ACTIVE at ep 2 and serving on the majority heartbeat of slot 1.
    private static QuorumServingMonitor servingMonitor() {
        var monitor = activeMonitor();

        monitor.onDelivered(majority(1));

        return monitor;
    }

    /// Ballots of `N` and `A`: two of the three voters.
    private static QuorumHeartbeatValue majority(long slot) {
        return QuorumHeartbeatValue.quorumHeartbeatValue(slot, VOTERS, Set.of(N, A));
    }

    /// The ballot of `N` alone: one of the three voters.
    private static QuorumHeartbeatValue minority(long slot) {
        return QuorumHeartbeatValue.quorumHeartbeatValue(slot, VOTERS, Set.of(N));
    }

    private static void tick(QuorumServingMonitor monitor, int count) {
        IntStream.range(0, count).forEach(_ -> monitor.onTick(TIMEOUT));
    }
}
