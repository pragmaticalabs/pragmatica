// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.membership.committed;

import java.util.Set;

import org.pragmatica.aether.deployment.membership.committed.NodeRecordApplier.NodeSide;
import org.pragmatica.aether.deployment.membership.committed.QuorumServingRule.DeliveredHeartbeat;
import org.pragmatica.aether.deployment.membership.committed.QuorumServingRule.QuorumTimeout;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;


/// Node-side states and messages for the `NodeRecordApplier` and `QuorumServingRule` tests (lane L4b's own fixture):
/// node `N` in ring 0, voters `N`, `A`, `B`.
sealed interface NodeSideFixture {
    RingId RING = RingId.ringId(0);
    RingId OTHER_RING = RingId.ringId(1);
    NodeId N = node("n");
    NodeId A = node("a");
    NodeId B = node("b");
    NodeId D = node("d");
    NodeId X = node("x");
    NodeId Y = node("y");
    long BOOT = 0xB1L;
    long NEXT_BOOT = 0xB2L;
    Set<NodeId> VOTERS = Set.of(N, A, B);
    QuorumTimeout TIMEOUT = QuorumTimeout.quorumTimeout(3).unwrap();

    static NodeId node(String id) {
        return NodeId.nodeId(id).unwrap();
    }

    static NodeRecord record(NodePhase phase, long ep, long boot) {
        return record(phase, ep, boot, DrainOutcome.NONE);
    }

    static NodeRecord record(NodePhase phase, long ep, long boot, DrainOutcome outcome) {
        return NodeRecord.nodeRecord(phase, ep, 1, boot, RING, 0, outcome, Option.none(), Set.of());
    }

    static Effect.RecordUpdate update(NodeRecord record) {
        return Effect.RecordUpdate.recordUpdate(N, record);
    }

    static NodeSide fresh() {
        return NodeSide.nodeSide(N, RING);
    }

    /// A fresh `N` that applied its record `phase`(`ep`) of life `BOOT`, no heartbeat observed.
    static NodeSide applied(NodePhase phase, long ep) {
        return NodeRecordApplier.applyRecord(fresh(), update(record(phase, ep, BOOT)));
    }

    /// `N` ACTIVE at ep 2 and serving on the majority heartbeat of slot 1.
    static NodeSide serving() {
        return QuorumServingRule.onHeartbeat(applied(NodePhase.ACTIVE, 2), majority(1));
    }

    /// Ballots of `N` and `A`: two of the three voters.
    static DeliveredHeartbeat majority(long slot) {
        return DeliveredHeartbeat.deliveredHeartbeat(slot, VOTERS, Set.of(N, A));
    }

    /// The ballot of `N` alone: one of the three voters.
    static DeliveredHeartbeat minority(long slot) {
        return DeliveredHeartbeat.deliveredHeartbeat(slot, VOTERS, Set.of(N));
    }

    static NodeSide ticks(NodeSide node, int count) {
        var ticked = node;

        for (var i = 0; i < count; i++) {
            ticked = QuorumServingRule.tick(ticked, TIMEOUT);
        }

        return ticked;
    }

    /// The node's conjuncts of NoServingWithoutQuorum: `procServing[n] => NodeBallotsShowMajority(n)` for an observed
    /// slot (`DeliveredMajorityForSlot` reads `msgs`, the environment).
    static boolean servesOnlyWithObservedMajority(NodeSide node) {
        var quorum = node.quorum();

        return ! quorum.serving() || quorum.lastBallotSlot() > 0
                                     && quorum.noProgressTicks() < TIMEOUT.ticks()
                                     && QuorumServingRule.isMajority(quorum.observedBallots(), quorum.observedVoters());
    }

    /// The monitor of a voter over `side` whose own-record read answers ACTIVE at once, on the stepping thread: a live core's reopening.
    static QuorumServingMonitor monitorOver(NodeSide side) {
        var monitor = QuorumServingMonitor.quorumServingMonitor(NodeSideHolder.nodeSideHolder(side),
                                                                () -> Promise.success(Option.some(NodePhase.ACTIVE)),
                                                                Runnable::run);

        monitor.votesWhen(() -> true);
        return monitor;
    }

    record unused() implements NodeSideFixture {}
}
