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
/// (`ClusterModel.unplannedInFlight`). Two departures counted against the same committed voters could together take a
/// majority of them, so the second waits until the first has left the voter set this leader counts.
///
/// The slot is taken when the departure is queued. It is given back when the transaction is refused, fails, or is dropped
/// unsent by a suspension, when a `Rebuild` builds a new model, and, once accepted, only when the node's committed DEPARTED
/// record reaches the model: acceptance alone changes nothing in the mirror the next tally counts. It is kept
/// - across a refusal under this node's own stale leader witness, which queues the same transaction again, and
/// - when a submission expires with no outcome: the departure may still commit, so nothing else departs until its record or a
///   `Rebuild` arrives.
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

    /// `draft` ended without committing. Only a departure's transaction names a node among the membership ones.
    static ClusterModel release(ClusterModel m, TxDraft draft) {
        if (draft.kind() == SubmitKind.MEMBERSHIP && draft.node().isPresent()) {
            m.unplannedInFlight = m.unplannedInFlight.filter(node -> !draft.node()
                                                                           .equals(Option.some(node)));
        }

        return m;
    }

    /// The committed record of `node` reached the model.
    static ClusterModel recordCommitted(ClusterModel m, NodeId node, NodeRecordValue value) {
        if (value.phase() == NodePhase.DEPARTED) {
            m.unplannedInFlight = m.unplannedInFlight.filter(inFlight -> !inFlight.equals(node));
        }

        return m;
    }

    record unused() implements Suspicions {}
}
