// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.membership.committed;

import java.util.Set;

import org.pragmatica.aether.deployment.membership.committed.NodeRecordApplier.AppliedRecord;
import org.pragmatica.aether.deployment.membership.committed.NodeRecordApplier.NodeSide;
import org.pragmatica.lang.Option;

import org.junit.jupiter.api.Test;

import static org.pragmatica.aether.deployment.membership.committed.NodeSideFixture.A;
import static org.pragmatica.aether.deployment.membership.committed.NodeSideFixture.B;
import static org.pragmatica.aether.deployment.membership.committed.NodeSideFixture.BOOT;
import static org.pragmatica.aether.deployment.membership.committed.NodeSideFixture.D;
import static org.pragmatica.aether.deployment.membership.committed.NodeSideFixture.N;
import static org.pragmatica.aether.deployment.membership.committed.NodeSideFixture.NEXT_BOOT;
import static org.pragmatica.aether.deployment.membership.committed.NodeSideFixture.OTHER_RING;
import static org.pragmatica.aether.deployment.membership.committed.NodeSideFixture.RING;
import static org.pragmatica.aether.deployment.membership.committed.NodeSideFixture.applied;
import static org.pragmatica.aether.deployment.membership.committed.NodeSideFixture.fresh;
import static org.pragmatica.aether.deployment.membership.committed.NodeSideFixture.record;
import static org.pragmatica.aether.deployment.membership.committed.NodeSideFixture.serving;
import static org.pragmatica.aether.deployment.membership.committed.NodeSideFixture.update;
import static org.assertj.core.api.Assertions.assertThat;


/// The node's record and ring-view apply against the model's `NodeApplyRecord`, `NodeApplyRingView` and
/// `NodeSendNodeReady`. Failing inputs: an older record applied after a newer one (latest-only); a record apply with no
/// heartbeat (the apply never sets serving, NoServingWithoutQuorum); a read view that drops a DRAINING copy holder
/// (CopyHolderInCommittedReadView), directly and through an older view delivered after a newer one.
class NodeRecordApplierTest {
    // --- NodeApplyRecord ---------------------------------------------------------------------------------------------
    @Test
    void applyRecord_admittedRecordOnFreshNode_appliesTheRecordAndStartsTheProcess() {
        var node = NodeRecordApplier.applyRecord(fresh(), update(record(NodePhase.ADMITTED, 1, BOOT)));

        assertThat(node.applied()).isEqualTo(AppliedRecord.appliedRecord(true,
                                                                         false,
                                                                         BOOT,
                                                                         1,
                                                                         Option.some(NodePhase.ADMITTED),
                                                                         0,
                                                                         false,
                                                                         0,
                                                                         false));
        assertThat(node.quorum().serving()).isFalse();
    }

    /// NoServingWithoutQuorum's failing input: an ACTIVE (or DRAINING) record arrives and no heartbeat does. A
    /// `RecordUpdate` carries no quorum proof, so the node must not serve.
    @Test
    void applyRecord_servePhaseRecordWithNoHeartbeat_neverServes() {
        var active = NodeRecordApplier.applyRecord(applied(NodePhase.ADMITTED, 1), update(record(NodePhase.ACTIVE, 2, BOOT)));
        var draining = NodeRecordApplier.applyRecord(applied(NodePhase.ADMITTED, 1),
                                                     update(record(NodePhase.DRAINING, 2, BOOT)));

        assertThat(active.applied().phase()).isEqualTo(Option.some(NodePhase.ACTIVE));
        assertThat(draining.applied().phase()).isEqualTo(Option.some(NodePhase.DRAINING));
        assertThat(active.quorum().serving()).isFalse();
        assertThat(draining.quorum().serving()).isFalse();
    }

    /// Latest-only's failing input: the ADMITTED record (ep 1) is delivered after the ACTIVE one (ep 2).
    @Test
    void applyRecord_olderRecordAfterNewer_isRefused() {
        var active = NodeRecordApplier.applyRecord(applied(NodePhase.ADMITTED, 1),
                                                   update(record(NodePhase.ACTIVE, 2, BOOT)));
        var node = NodeRecordApplier.applyRecord(active, update(record(NodePhase.ADMITTED, 1, BOOT)));

        assertThat(node).isEqualTo(active);
    }

    @Test
    void applyRecord_recordOfTheAppliedEpoch_isRefused() {
        var admitted = applied(NodePhase.ADMITTED, 1);
        var node = NodeRecordApplier.applyRecord(admitted, update(record(NodePhase.DEPARTED, 1, BOOT)));

        assertThat(node).isEqualTo(admitted);
    }

    @Test
    void applyRecord_recordOfAnotherNode_isRefused() {
        var node = NodeRecordApplier.applyRecord(fresh(),
                                                 Effect.RecordUpdate.recordUpdate(A, record(NodePhase.ADMITTED, 1, BOOT)));

        assertThat(node).isEqualTo(fresh());
    }

    /// N-1(b): a newer life's record does not land on a running older life; that life halts first.
    @Test
    void applyRecord_newerLifeOverRunningLife_isRefused() {
        var running = applied(NodePhase.ACTIVE, 2);
        var node = NodeRecordApplier.applyRecord(running, update(record(NodePhase.ADMITTED, 3, NEXT_BOOT)));

        assertThat(node).isEqualTo(running);
    }

    /// A crashed process applies only a new live life, which clears the crash, the push and the push-lease expiry
    /// fence, and keeps the volume.
    @Test
    void applyRecord_crashedProcess_refusesItsOwnLifeAndAppliesANewLiveLife() {
        var crashed = crashed(applied(NodePhase.ACTIVE, 2));
        var sameLife = NodeRecordApplier.applyRecord(crashed, update(record(NodePhase.DEPARTED, 3, BOOT)));
        var newLife = NodeRecordApplier.applyRecord(crashed, update(record(NodePhase.ADMITTED, 3, NEXT_BOOT)));

        assertThat(sameLife).isEqualTo(crashed);
        assertThat(newLife.applied()).isEqualTo(AppliedRecord.appliedRecord(true,
                                                                            false,
                                                                            NEXT_BOOT,
                                                                            3,
                                                                            Option.some(NodePhase.ADMITTED),
                                                                            0,
                                                                            false,
                                                                            0,
                                                                            true));
    }

    /// The apply clears serving outside ACTIVE and DRAINING: a serving node that applies its DEPARTED record stops
    /// serving and its process stops.
    @Test
    void applyRecord_departedRecordOnServingNode_stopsServingAndTheProcess() {
        var node = NodeRecordApplier.applyRecord(serving(), update(record(NodePhase.DEPARTED, 3, BOOT)));

        assertThat(node.quorum().serving()).isFalse();
        assertThat(node.applied().alive()).isFalse();
    }

    @Test
    void applyRecord_drainingRecordOnServingNode_keepsServing() {
        var node = NodeRecordApplier.applyRecord(serving(), update(record(NodePhase.DRAINING, 3, BOOT)));

        assertThat(node.quorum().serving()).isTrue();
    }

    @Test
    void applyRecord_departedSafeHalt_releasesTheCopy_andAtRiskRetainsIt() {
        var holder = withCopy(applied(NodePhase.DRAINING, 3));
        var safe = NodeRecordApplier.applyRecord(holder,
                                                 update(record(NodePhase.DEPARTED, 4, BOOT, DrainOutcome.SAFE_HALT)));
        var atRisk = NodeRecordApplier.applyRecord(holder,
                                                   update(record(NodePhase.DEPARTED, 4, BOOT, DrainOutcome.AT_RISK)));

        assertThat(safe.applied().hasCopy()).isFalse();
        assertThat(atRisk.applied().hasCopy()).isTrue();
    }

    // --- NodeApplyRingView -------------------------------------------------------------------------------------------
    /// CopyHolderInCommittedReadView's failing input: the committed read view keeps DRAINING `D`, the write view does
    /// not. The node keeps the read view as committed.
    @Test
    void ringView_committedView_keepsTheDrainingCopyHolderInTheReadView() {
        var node = NodeRecordApplier.ringView(applied(NodePhase.ACTIVE, 2),
                                              Effect.RingViewUpdate.ringViewUpdate(RING,
                                                                                   1,
                                                                                   Set.of(N, A),
                                                                                   Set.of(N, A, D)));

        assertThat(node.view().readView()).containsExactlyInAnyOrder(N, A, D);
        assertThat(node.view().writeView()).containsExactlyInAnyOrder(N, A);
        assertThat(node.view().ringEpoch()).isEqualTo(1);
    }

    /// The same failing input through delivery order: the view of ring epoch 1 (before `D` joined) arrives after the
    /// view of ring epoch 2 that holds DRAINING `D`.
    @Test
    void ringView_olderViewAfterNewer_isRefused() {
        var current = NodeRecordApplier.ringView(applied(NodePhase.ACTIVE, 2),
                                                 Effect.RingViewUpdate.ringViewUpdate(RING,
                                                                                      2,
                                                                                      Set.of(N, A),
                                                                                      Set.of(N, A, D)));
        var node = NodeRecordApplier.ringView(current,
                                              Effect.RingViewUpdate.ringViewUpdate(RING, 1, Set.of(N, A), Set.of(N, A)));

        assertThat(node).isEqualTo(current);
    }

    @Test
    void ringView_viewOfAnotherRing_isRefused() {
        var active = applied(NodePhase.ACTIVE, 2);
        var node = NodeRecordApplier.ringView(active,
                                              Effect.RingViewUpdate.ringViewUpdate(OTHER_RING, 1, Set.of(B), Set.of(B)));

        assertThat(node).isEqualTo(active);
    }

    @Test
    void ringView_nodeNotRunning_isRefused() {
        var node = NodeRecordApplier.ringView(fresh(),
                                              Effect.RingViewUpdate.ringViewUpdate(RING, 1, Set.of(N), Set.of(N)));

        assertThat(node).isEqualTo(fresh());
    }

    // --- NodeSendNodeReady -------------------------------------------------------------------------------------------
    @Test
    void nodeReady_admittedRunningNode_reportsItsBootAndAppliedEpoch() {
        assertThat(NodeRecordApplier.nodeReady(applied(NodePhase.ADMITTED, 1))).isEqualTo(Option.some(Input.NodeReady.nodeReady(N,
                                                                                                                                BOOT,
                                                                                                                                1)));
    }

    @Test
    void nodeReady_activeOrFreshOrCrashedNode_reportsNothing() {
        assertThat(NodeRecordApplier.nodeReady(applied(NodePhase.ACTIVE, 2))).isEqualTo(Option.none());
        assertThat(NodeRecordApplier.nodeReady(fresh())).isEqualTo(Option.none());
        assertThat(NodeRecordApplier.nodeReady(crashed(applied(NodePhase.ADMITTED, 1)))).isEqualTo(Option.none());
    }

    private static NodeSide crashed(NodeSide node) {
        var applied = node.applied();

        return node.withApplied(AppliedRecord.appliedRecord(false,
                                                            true,
                                                            applied.boot(),
                                                            applied.ep(),
                                                            applied.phase(),
                                                            applied.drainSeq(),
                                                            true,
                                                            5,
                                                            true));
    }

    private static NodeSide withCopy(NodeSide node) {
        var applied = node.applied();

        return node.withApplied(AppliedRecord.appliedRecord(applied.alive(),
                                                            applied.crashed(),
                                                            applied.boot(),
                                                            applied.ep(),
                                                            applied.phase(),
                                                            applied.drainSeq(),
                                                            applied.pushing(),
                                                            applied.expiredSeq(),
                                                            true));
    }
}
