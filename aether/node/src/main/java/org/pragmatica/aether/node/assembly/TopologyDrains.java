// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.node.assembly;

import java.util.UUID;
import java.util.function.Consumer;

import org.pragmatica.aether.deployment.cluster.DrainSink;
import org.pragmatica.aether.slice.kvstore.DrainLedgerTransitions.EndKind;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.drain.AcceptId;
import org.pragmatica.consensus.drain.Origin;
import org.pragmatica.lang.Contract;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Unit;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;


/// The cluster topology manager's drains, written to the drain ledger through the [DrainLedgerWriter] (#3413 P11a).
///
/// The manager asks for a drain with a node id: [#request] is the ledger's ACCEPT with origin MANAGER, and the membership state machine is
/// told only once the ACCEPT is committed ([#sink]). When its grace-terminate or withdrawal ends the drain, [#clear] is the ledger's END
/// CLEARED: the ledger decides, so an entry that has already started (or is no longer queued) is left as it is, and a node id needs no
/// held id. An attempt that ends leaving its command ([DrainSink#release], the default no-op) has no ledger step: the entry stays in the ledger
/// until the node's DEAD edge ends it (P11c).
final class TopologyDrains {
    private static final Logger log = LoggerFactory.getLogger(TopologyDrains.class);

    private final DrainLedgerWriter writer;
    private final DrainRoster roster;

    private TopologyDrains(DrainLedgerWriter writer, DrainRoster roster) {
        this.writer = writer;
        this.roster = roster;
    }

    static TopologyDrains topologyDrains(DrainLedgerWriter writer, DrainRoster roster) {
        return new TopologyDrains(writer, roster);
    }

    /// The sink the topology manager requests its drains through: the ledger's ACCEPT by [#request], then the membership state machine
    /// through `fsmCall`. One place binds the two, so the wiring is the one the tests drive.
    DrainSink sink(Consumer<NodeId> fsmCall) {
        return DrainSink.acknowledging(this::request, fsmCall);
    }

    /// ACCEPT of `target` as the manager's drain; fails with the refusal that kept it from the ledger.
    Promise<Unit> request(NodeId target) {
        return writer.accept(target,
                             Origin.MANAGER,
                             AcceptId.acceptId(UUID.randomUUID()),
                             roster.roleOf(target),
                             roster::budget,
                             () -> roster.floorFor(target));
    }

    /// END CLEARED of the entry of `target`. A refused or failed END is absorbed: FER (degrade forward). The entry stays in the ledger and
    /// ends at its own next END (a supersede, the node's DEAD edge in P11c), which is what a manager that never cleared would leave; the
    /// failure is logged with its cause. `TopologyDrainsLedgerTest` pins that a failing clear neither throws nor changes the ledger.
    @Contract
    void clear(NodeId target) {
        writer.end(target, EndKind.CLEARED)
              .onFailure(cause -> log.warn("Clear of the drain of {} did not commit: {}",
                                           target,
                                           cause.message()));
    }
}
