// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.node;

import java.util.Set;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.stream.Stream;

import org.pragmatica.aether.deployment.cluster.CapacityView;
import org.pragmatica.aether.slice.kvstore.AetherValue.AdmissionState;
import org.pragmatica.aether.slice.kvstore.AetherValue.CapacityReservationPhase;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Unit;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;


/// Which of the nodes that report ready may be given work or a vote, and the leader's step that lets a new one in. Voter candidates, community
/// placement and slice placement all read readiness through this record, so a node whose reservation says NOT_ADMITTED is a candidate for none of
/// them until the leader's ADMITTED is committed.
public record NodeAdmission(Supplier<Set<NodeId>> reportingReady,
                            Supplier<Set<NodeId>> members,
                            CapacityView reservations,
                            BooleanSupplier leader,
                            Function<NodeId, Promise<Unit>> admit) {
    private static final Logger LOG = LoggerFactory.getLogger(NodeAdmission.class);

    public static NodeAdmission nodeAdmission(Supplier<Set<NodeId>> reportingReady,
                                              Supplier<Set<NodeId>> members,
                                              CapacityView reservations,
                                              BooleanSupplier leader,
                                              Function<NodeId, Promise<Unit>> admit) {
        return new NodeAdmission(reportingReady, members, reservations, leader, admit);
    }

    /// The nodes that report ready and may be given work.
    public Set<NodeId> ready() {
        return candidates(reportingReady.get());
    }

    /// Those of `reporting` that may be given work.
    public Set<NodeId> candidates(Set<NodeId> reporting) {
        return reservations.takingWork(reporting);
    }

    /// One pass of the leader: every node it sees, as a member or by its READY report, that is not admitted yet is admitted. A new leader's first
    /// pass thereby completes what the previous leader left open.
    public Promise<Unit> admitSeen() {
        return leader.getAsBoolean()
               ? Promise.allOf(seen().filter(this::isAwaitingAdmission).map(this::admitOne).toList()).mapToUnit()
               : Promise.unitPromise();
    }

    private Stream<NodeId> seen() {
        return Stream.concat(members.get().stream(),
                             reportingReady.get().stream())
                     .distinct();
    }

    /// A reservation in phase RELEASED was given up: its node is not let in on it.
    private boolean isAwaitingAdmission(NodeId node) {
        return reservations.reservation(node)
                           .filter(reservation -> reservation.admission() == AdmissionState.NOT_ADMITTED)
                           .filter(reservation -> reservation.phase() != CapacityReservationPhase.RELEASED)
                           .isPresent();
    }

    /// FER: a refused step leaves the node without work, and the next pass asks again while the leader sees the node.
    private Promise<Unit> admitOne(NodeId node) {
        return admit.apply(node)
                    .onFailure(cause -> LOG.warn("Node {} is not admitted: {}",
                                                 node.id(),
                                                 cause.message()));
    }
}
