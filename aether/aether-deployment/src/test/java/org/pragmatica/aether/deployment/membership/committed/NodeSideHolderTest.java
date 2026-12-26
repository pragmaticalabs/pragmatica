// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.membership.committed;

import java.util.Set;

import org.junit.jupiter.api.Test;
import org.pragmatica.aether.deployment.membership.committed.QuorumServingRule.RequestClass;
import org.pragmatica.aether.slice.kvstore.AetherValue.QuorumHeartbeatValue;
import org.pragmatica.lang.Option;

import static org.assertj.core.api.Assertions.assertThat;
import static org.pragmatica.aether.deployment.membership.committed.NodeSideFixture.A;
import static org.pragmatica.aether.deployment.membership.committed.NodeSideFixture.BOOT;
import static org.pragmatica.aether.deployment.membership.committed.NodeSideFixture.N;
import static org.pragmatica.aether.deployment.membership.committed.NodeSideFixture.VOTERS;
import static org.pragmatica.aether.deployment.membership.committed.NodeSideFixture.fresh;
import static org.pragmatica.aether.deployment.membership.committed.NodeSideFixture.record;
import static org.pragmatica.aether.deployment.membership.committed.NodeSideFixture.update;


/// The node's one [NodeSideHolder] (lane L7a, OneNodeSidePerNode), driven with this node's committed records and, through
/// the quorum monitor over the same holder, with delivered heartbeats. Failing inputs: a DEPARTED record after serving
/// (with a second copy the monitor keeps serving), a stale record after a newer one, the first record after a snapshot
/// install, and another node's record.
class NodeSideHolderTest {
    /// Must-fail: the record apply and the monitor share one copy. Were the monitor's side its own, the DEPARTED record
    /// would reach only the holder and the monitor would keep serving.
    @Test
    void onRecord_departedAfterServing_monitorOverTheHolderStopsServing() {
        var holder = NodeSideHolder.nodeSideHolder(fresh());
        var monitor = QuorumServingMonitor.quorumServingMonitor(holder, OwnRecordRead.unwired());

        holder.onRecord(update(record(NodePhase.ACTIVE, 2, BOOT)));
        monitor.onDelivered(majority(1));
        assertThat(monitor.serves(RequestClass.ORDINARY)).as("ACTIVE with a majority heartbeat").isTrue();

        holder.onRecord(update(record(NodePhase.DEPARTED, 3, BOOT)));
        assertThat(monitor.serves(RequestClass.ORDINARY)).as("DEPARTED").isFalse();
        assertThat(monitor.nodeSide()).isEqualTo(holder.nodeSide());
    }

    /// Must-fail: latest-only. A record with a lower `ep` delivered after a newer one leaves the holder unchanged.
    @Test
    void onRecord_staleAfterNewer_leavesTheHolderUnchanged() {
        var holder = NodeSideHolder.nodeSideHolder(fresh());

        holder.onRecord(update(record(NodePhase.ACTIVE, 5, BOOT)));
        var newer = holder.nodeSide();

        holder.onRecord(update(record(NodePhase.ADMITTED, 4, BOOT)));

        assertThat(holder.nodeSide()).isEqualTo(newer);
        assertThat(holder.nodeSide().applied().ep()).isEqualTo(5);
        assertThat(holder.nodeSide().applied().phase()).isEqualTo(Option.some(NodePhase.ACTIVE));
    }

    /// Must-fail: a snapshot install replays the committed record as an ordinary delivery, and the first one applies; the
    /// same record replayed again changes nothing.
    @Test
    void onRecord_firstDeliveryAfterSnapshotInstall_applies() {
        var holder = NodeSideHolder.nodeSideHolder(fresh());

        holder.onRecord(update(record(NodePhase.ACTIVE, 7, BOOT)));

        assertThat(holder.nodeSide().applied().ep()).isEqualTo(7);
        assertThat(holder.nodeSide().applied().phase()).isEqualTo(Option.some(NodePhase.ACTIVE));
        assertThat(holder.nodeSide().running()).isTrue();

        var installed = holder.nodeSide();

        holder.onRecord(update(record(NodePhase.ACTIVE, 7, BOOT)));
        assertThat(holder.nodeSide()).isEqualTo(installed);
    }

    /// Positive control: another node's record is refused (`m.to = n`), so the holder only ever applies its own.
    @Test
    void onRecord_anotherNodesRecord_isRefused() {
        var holder = NodeSideHolder.nodeSideHolder(fresh());

        holder.onRecord(Effect.RecordUpdate.recordUpdate(A, record(NodePhase.ACTIVE, 2, BOOT)));

        assertThat(holder.nodeSide()).isEqualTo(fresh());
    }

    /// Ballots of `N` and `A`: two of the three voters.
    private static QuorumHeartbeatValue majority(long slot) {
        return QuorumHeartbeatValue.quorumHeartbeatValue(slot, VOTERS, Set.of(N, A));
    }
}
