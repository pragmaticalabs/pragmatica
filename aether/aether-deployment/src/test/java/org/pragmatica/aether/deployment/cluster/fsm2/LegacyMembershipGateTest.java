// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.cluster.fsm2;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.pragmatica.aether.config.TimeoutsConfig.ClusterTimeouts;
import org.pragmatica.aether.config.WorkerConfig.SwimSettings;
import org.pragmatica.aether.deployment.cluster.DeploymentAtomicity;
import org.pragmatica.aether.deployment.cluster.fsm2.ClusterInput.DeadSet;
import org.pragmatica.aether.deployment.cluster.fsm2.ClusterInput.KvPut;
import org.pragmatica.aether.deployment.membership.MembershipConfig;
import org.pragmatica.aether.slice.kvstore.AetherKey.ActivationDirectiveKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.NodeDepartureKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.NodeRecordKey;
import org.pragmatica.aether.slice.kvstore.AetherValue.ActivationDirectiveValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.DepartureCause;
import org.pragmatica.aether.slice.kvstore.AetherValue.DepartureState;
import org.pragmatica.aether.slice.kvstore.AetherValue.NodeDepartureValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.NodeRecordValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.ProcessIncarnation;
import org.pragmatica.aether.slice.kvstore.BootToken;
import org.pragmatica.aether.slice.kvstore.NodePhase;
import org.pragmatica.aether.slice.kvstore.NodeRecordRole;
import org.pragmatica.cluster.state.kvstore.LeaderValue;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.lang.io.TimeSpan;
import org.pragmatica.swim.SwimConfig;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;
import static org.pragmatica.lang.Option.none;
import static org.pragmatica.lang.Option.some;

/// A node whose committed membership record says it departed is never a member again for the legacy departure path: no join, liveness window or
/// rebuild re-admits it, and the path records the departure of what it still holds of the node.
class LegacyMembershipGateTest {
    private static final NodeId SELF = node("core-1");
    private static final NodeId B = node("core-2");
    private static final NodeId D = node("core-4");
    private static final NodeId WORKER = node("worker-5");
    private static final LeaderValue LEADER = LeaderValue.leaderValue(SELF, 7L);
    private static final ProcessIncarnation P1 = new ProcessIncarnation(1L, 0x0AL);
    private static final String REFUSED = "join-refused-departed";
    private static final long WALL = 1_760_000_000_000L;

    // -- joins -----------------------------------------------------------------------------------------------------------
    /// Failing input: the same process joins again after its record reached `phase`, and the join supersedes its DEPARTED row.
    @ParameterizedTest
    @EnumSource(value = NodePhase.class, names = {"DEPARTED", "TERMINATED", "FREED"})
    void departedNode_sameProcessJoin_isRefused(NodePhase phase) {
        var rig = Rig.activated(record(SELF, NodePhase.ACTIVE), record(D, phase), departedRow(D, DepartureCause.NODE_REMOVED));

        rig.step(new ClusterInput.NodeJoined(D, Admission.admission(P1)));
        rig.step(new ClusterInput.Reconcile());

        assertThat(rig.rowsOf(D)).as("no row is written for the refused join").isEmpty();
        assertThat(rig.model().departed.contains(D)).as("the node stays departed").isTrue();
        assertThat(rig.model().joined.contains(D)).as("a refused join joins nothing").isFalse();
        assertThat(rig.warnings(REFUSED)).isEqualTo(1);
    }

    /// Control: the refusal reads the committed phase, so a node whose record is live is admitted as before.
    @Test
    void liveNode_sameProcessJoin_isAdmitted() {
        var rig = Rig.activated(record(SELF, NodePhase.ACTIVE), record(D, NodePhase.ACTIVE), departedRow(D, DepartureCause.NODE_REMOVED));

        rig.step(new ClusterInput.NodeJoined(D, Admission.admission(P1)));

        assertThat(rig.rowsOf(D)).extracting(NodeDepartureValue::state).containsExactly(DepartureState.ADMITTED);
        assertThat(rig.warnings(REFUSED)).isZero();
    }

    /// Failing input: a worker's join is deferred when its record departs; the refused join stays pending and is refused, with a warning, by
    /// every later pass.
    @Test
    void deferredJoin_ofANodeThatDeparts_isRefusedOnce() {
        var rig = Rig.activated(record(SELF, NodePhase.ACTIVE), record(WORKER, NodePhase.ACTIVE), departedRow(WORKER, DepartureCause.WORKER_LEAVE));

        rig.step(new ClusterInput.WorkerJoin(WORKER, Admission.admission(P1), none()));
        assertThat(rig.model().pendingJoins.containsKey(WORKER)).as("precondition: the join is deferred").isTrue();

        rig.step(record(WORKER, NodePhase.DEPARTED));
        for (var pass = 0; pass < 3; pass++) {
            rig.step(new ClusterInput.Reconcile());
        }

        assertThat(rig.model().pendingJoins.containsKey(WORKER)).as("the refused join is over").isFalse();
        assertThat(rig.warnings(REFUSED)).isEqualTo(1);
    }

    // -- supersession ----------------------------------------------------------------------------------------------------
    /// Failing input: the core view lists a departed node for a whole liveness window, which supersedes its DEPARTED row.
    @Test
    void departedNode_listedForALivenessWindow_isNotSuperseded() {
        var rig = Rig.activated(record(SELF, NodePhase.ACTIVE), record(D, NodePhase.DEPARTED), departedRow(D, DepartureCause.NODE_REMOVED));
        var listed = new ClusterInput.SeamsRefreshed(Seams.UNWIRED.withCoreView(some(Set.of(SELF, B, D))));

        rig.step(listed);
        rig.advance(bounds().coreSuspicion());
        rig.step(listed);
        rig.step(new ClusterInput.Reconcile());

        assertThat(rig.model().joined.contains(D)).as("precondition: the window completed").isTrue();
        assertThat(rig.model().departed.contains(D)).as("the node stays departed").isTrue();
        assertThat(rig.rowsOf(D)).as("its DEPARTED row is not rewritten").isEmpty();
    }

    // -- the committed record departs the node ---------------------------------------------------------------------------
    /// Failing input: only the membership record departs the node, and the legacy path keeps counting it.
    @ParameterizedTest
    @EnumSource(value = NodePhase.class, names = {"DEPARTED", "TERMINATED", "FREED"})
    void departedRecord_isRecordedAsARemoval(NodePhase phase) {
        var rig = Rig.activated(record(SELF, NodePhase.ACTIVE), record(D, NodePhase.ACTIVE));

        rig.step(record(D, phase));

        assertThat(rig.rowsOf(D)).extracting(NodeDepartureValue::state, NodeDepartureValue::cause)
                                 .containsExactly(tuple(DepartureState.DEPARTED, some(DepartureCause.NODE_REMOVED)));
    }

    /// Failing input: the record departs the node while its re-admission is in flight; the admission lands and nothing opposes it.
    @Test
    void departedRecord_duringAReadmission_outlivesTheLateAdmission() {
        var rig = Rig.activated(record(SELF, NodePhase.ACTIVE), record(D, NodePhase.ACTIVE), departedRow(D, DepartureCause.NODE_REMOVED));

        rig.step(new ClusterInput.NodeJoined(D, Admission.admission(P1)));
        assertThat(rig.rowsOf(D)).as("precondition: the admission is in flight")
                                 .extracting(NodeDepartureValue::state)
                                 .containsExactly(DepartureState.ADMITTED);
        var admission = rig.rowsOf(D).getFirst();

        rig.step(record(D, NodePhase.DEPARTED));
        rig.step(new KvPut(NodeDepartureKey.nodeDepartureKey(D), admission));

        assertThat(rig.model().departing.containsKey(D)).as("the removal is still owed").isTrue();
        assertThat(rig.model().joined.contains(D)).isFalse();
    }

    // -- rebuild ---------------------------------------------------------------------------------------------------------
    /// Failing input: a new leader reads a departed record and a directive the legacy path still holds of that node.
    @Test
    void rebuild_departedRecordWithResidue_recordsTheRemoval() {
        var rig = Rig.activated(record(SELF, NodePhase.ACTIVE),
                                record(D, NodePhase.TERMINATED),
                                new KvPut(ActivationDirectiveKey.activationDirectiveKey(D), ActivationDirectiveValue.core()));

        assertThat(rig.rowsOf(D)).extracting(NodeDepartureValue::state).containsExactly(DepartureState.DEPARTED);
    }

    /// Failing input: every rebuild writes a new DEPARTED row for a node the legacy path holds nothing of.
    @Test
    void rebuild_departedRecordWithoutResidue_writesNothing() {
        var rig = Rig.activated(record(SELF, NodePhase.ACTIVE), record(D, NodePhase.TERMINATED));

        rig.step(new ClusterInput.Reconcile());

        assertThat(rig.rowsOf(D)).isEmpty();
    }

    // -- fixtures --------------------------------------------------------------------------------------------------------
    private static NodeId node(String id) {
        return NodeId.nodeId(id).unwrap();
    }

    private static KvPut departedRow(NodeId node, DepartureCause cause) {
        return new KvPut(NodeDepartureKey.nodeDepartureKey(node),
                         new NodeDepartureValue(DepartureState.DEPARTED, 1L, P1, some(cause), WALL));
    }

    private static KvPut record(NodeId node, NodePhase phase) {
        return new KvPut(NodeRecordKey.nodeRecordKey(node),
                         NodeRecordValue.nodeRecordValue(1L,
                                                         phase,
                                                         NodeRecordRole.CORE,
                                                         none(),
                                                         none(),
                                                         none(),
                                                         some(BootToken.bootToken(7L)),
                                                         none(),
                                                         none(),
                                                         none(),
                                                         WALL,
                                                         0,
                                                         none()));
    }

    private static AbsenceBounds bounds() {
        var swim = SwimConfig.DEFAULT;

        return AbsenceBounds.derive(swim.suspectTimeout(),
                                    SwimSettings.swimSettings().suspectTimeout(),
                                    swim.lhmMaxScore(),
                                    SwimConfig.MAX_CLUSTER_SIZE_WINDOW_MULTIPLIER,
                                    TimeSpan.timeSpan(30).seconds(),
                                    ClusterTimeouts.clusterTimeouts().communityAbsence(),
                                    TimeSpan.timeSpan(5)
                                            .seconds()
                                            .plus(swim.period())
                                            .plus(MembershipConfig.membershipConfig().splitTimeout()))
                            .unwrap();
    }

    /// The leader `SELF`'s state machine, driven one input at a time; every input is its own mailbox drain, so a `Flush` follows it.
    private static final class Rig {
        private final List<ClusterEffect> effects = new ArrayList<>();
        private long monoNs = 1L;

        private final ClusterFsm fsm = ClusterFsm.clusterFsm(Settings.settings(SELF,
                                                                               DeploymentAtomicity.ALL_OR_NOTHING,
                                                                               Set.of(),
                                                                               bounds()),
                                                             () -> WALL,
                                                             () -> monoNs);

        private ClusterState state = new ClusterState.Dormant(0L);

        static Rig activated(KvPut... entries) {
            var rig = new Rig();

            rig.apply(new ClusterInput.Activate());
            rig.step(new ClusterInput.Rebuild(ClusterInput.Snapshot.snapshot(List.of(entries),
                                                                             Seams.UNWIRED,
                                                                             Map.of(),
                                                                             some(LEADER),
                                                                             DeadSet.NONE)));

            return rig;
        }

        void step(ClusterInput input) {
            apply(input);
            apply(new ClusterInput.Flush());
        }

        private void apply(ClusterInput input) {
            var stepped = fsm.step(state, input);

            state = stepped.state();
            effects.addAll(stepped.effects());
        }

        void advance(long ns) {
            monoNs += ns;
        }

        ClusterModel model() {
            return ((ClusterState.Active) state).model();
        }

        long warnings(String code) {
            return effects.stream()
                          .filter(ClusterEffect.Warn.class::isInstance)
                          .map(ClusterEffect.Warn.class::cast)
                          .filter(warning -> warning.code()
                                                    .equals(code))
                          .count();
        }

        /// The departure rows submitted for `node`, in submission order.
        List<NodeDepartureValue> rowsOf(NodeId node) {
            return effects.stream()
                          .filter(ClusterEffect.Submit.class::isInstance)
                          .map(ClusterEffect.Submit.class::cast)
                          .flatMap(submit -> submit.transaction()
                                                   .mutations()
                                                   .stream())
                          .filter(mutation -> mutation.key()
                                                      .equals(NodeDepartureKey.nodeDepartureKey(node)))
                          .flatMap(mutation -> mutation.replacement()
                                                       .stream())
                          .map(NodeDepartureValue.class::cast)
                          .toList();
        }
    }
}
