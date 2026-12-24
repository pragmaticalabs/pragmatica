// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.cluster.fsm2;

import org.pragmatica.aether.deployment.cluster.fsm2.ClusterModel.SubmitKind;
import org.pragmatica.aether.deployment.cluster.fsm2.ClusterModel.TxDraft;
import org.pragmatica.aether.deployment.membership.committed.SuspicionTally.Departure;
import org.pragmatica.aether.deployment.membership.committed.SuspicionTally.Report;
import org.pragmatica.aether.slice.kvstore.AetherValue.NodeRecordValue;
import org.pragmatica.aether.slice.kvstore.NodePhase;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.lang.Option;


/// Failure departures: the suspicion reports the leader receives, and the one unplanned departure it may have in flight
/// (`ClusterModel.unplannedInFlight`).
///
/// Of the departures counted against one committed voter set, at most one commits: two could together take a majority of it.
/// The read witnesses of the transaction earn that (`MembershipSlice.onUnplannedDeparture`), not the slot: a submission whose
/// outcome is unknown may still commit after the slot is free. The slot only keeps the leader from submitting a departure
/// that would be refused.
///
/// The slot is taken when the departure is queued. It is given back when the transaction is refused, fails, expires with no
/// outcome, or is dropped unsent by a suspension, and when a `Rebuild` builds a new model. Once accepted it is given back when
/// the node's committed record leaves ACTIVE and DRAINING: acceptance alone changes nothing in the mirror the next tally counts.
public sealed interface Suspicions {
    /// One report arrived. It is always held; a departure it leads to is submitted only when none is in flight, and otherwise the
    /// next evaluation derives it again.
    static ClusterModel onReport(ClusterModel m, Ctx ctx, ClusterInput.SuspicionReported reported) {
        var arrival = m.suspicions.arrived(Report.report(reported.voter(), reported.seq(), reported.suspected()),
                                           ctx.self(),
                                           m.membership.state(),
                                           ctx.monoNs(),
                                           ctx.settings().timing().suspicionExpiry() * 1_000_000L);

        m.suspicions = arrival.tally();

        return arrival.departure()
                      .filter(_ -> m.unplannedInFlight.isEmpty())
                      .map(departure -> depart(m, ctx, departure))
                      .or(m);
    }

    private static ClusterModel depart(ClusterModel m, Ctx ctx, Departure departure) {
        return MembershipSlice.onUnplannedDeparture(m, ctx, departure.node(), departure.input());
    }

    /// Queues the departure of `node` and takes the slot.
    static ClusterModel submit(ClusterModel m, NodeId node, TxDraft draft) {
        m.unplannedInFlight = Option.some(node);

        return Outbox.direct(m, draft);
    }

    /// Only a failure departure's transaction names a node among the membership ones.
    static boolean isDeparture(TxDraft draft) {
        return draft.kind() == SubmitKind.MEMBERSHIP && draft.node()
                                                             .isPresent();
    }

    /// `draft`'s submission ended, or it was dropped unsent, with no acceptance seen.
    static ClusterModel release(ClusterModel m, TxDraft draft) {
        if (isDeparture(draft)) {
            m.unplannedInFlight = m.unplannedInFlight.filter(node -> !draft.node()
                                                                           .equals(Option.some(node)));
        }

        return m;
    }

    /// The committed record of `node` reached the model. A leader that catches up by snapshot may see a phase after DEPARTED first.
    static ClusterModel recordCommitted(ClusterModel m, NodeId node, NodeRecordValue value) {
        if (value.phase() != NodePhase.ACTIVE && value.phase() != NodePhase.DRAINING) {
            m.unplannedInFlight = m.unplannedInFlight.filter(inFlight -> !inFlight.equals(node));
        }

        return m;
    }

    record unused() implements Suspicions {}
}
