// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.wiring;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.pragmatica.aether.deployment.cluster.fsm2.Admission;
import org.pragmatica.aether.deployment.cluster.fsm2.ClusterInput;
import org.pragmatica.aether.deployment.cluster.fsm2.MembershipSlice;
import org.pragmatica.aether.deployment.cluster.fsm2.Timing;
import org.pragmatica.aether.deployment.membership.committed.DrainOutcome;
import org.pragmatica.aether.deployment.membership.committed.Effect;
import org.pragmatica.aether.deployment.membership.committed.Input;
import org.pragmatica.aether.deployment.membership.committed.NodeReadyMessage;
import org.pragmatica.aether.deployment.membership.committed.NodeRecordApplier.NodeSide;
import org.pragmatica.aether.deployment.membership.committed.NodeSideHolder;
import org.pragmatica.aether.slice.kvstore.AetherKey.NodeRecordKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.RingStateKey;
import org.pragmatica.aether.slice.kvstore.AetherValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.NodeRecordValue;
import org.pragmatica.aether.slice.kvstore.NodePhase;
import org.pragmatica.cluster.state.kvstore.KVCommand;
import org.pragmatica.cluster.state.kvstore.KVStoreNotification;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Unit;
import org.pragmatica.testlogging.SourceWalk;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.pragmatica.aether.deployment.wiring.MembershipSliceRebuildTest.active;
import static org.pragmatica.aether.deployment.wiring.MembershipSliceRebuildTest.admitted;
import static org.pragmatica.aether.deployment.wiring.MembershipSliceRebuildTest.admittedAt;
import static org.pragmatica.aether.deployment.wiring.MembershipSliceRebuildTest.GLOBAL_RING_STATE;
import static org.pragmatica.aether.deployment.wiring.MembershipSliceRebuildTest.commit;
import static org.pragmatica.aether.deployment.wiring.MembershipSliceRebuildTest.commitRing;
import static org.pragmatica.aether.deployment.wiring.MembershipSliceRebuildTest.fencedRingState;
import static org.pragmatica.aether.deployment.wiring.MembershipSliceRebuildTest.model;
import static org.pragmatica.aether.deployment.wiring.WiringFixtures.SELF;
import static org.pragmatica.lang.Option.none;
import static org.pragmatica.lang.Option.some;

/// Ruling C-L5A-1: every node-originated membership input (AdmitStatic, NodeReady, JoinTimeout) is handled by the slice, and lane L7c arms
/// the join path in production with the node sender in the same change: a core's `NodeReadySender` reports its admitted life, and the
/// leader arms `join_timeout` on every committed `ADMITTED` record. Arming the timeout without a sender departs live legacy-joined nodes
/// (no `NodeReady` ever arrives), which is exactly what the first test below now shows for a joiner whose node half is absent; the
/// twin beside it gives the joiner its node half and reaches ACTIVE. `AdmitStatic` stays unproduced until lane L7e2. Lane L5b2 extends it to the drain
/// (ruling C-L5B-1 am.1): no `RingStateKey` write and no `DRAINING` record, even with a committed fence the activation reads. Production
/// constructors of the nine drain `Input`s: 0 (they are built only in tests until L6b/L7). Lane L6b extends it to the node half of
/// the drain (ruling C-L5B-1 am.2): no production source constructs or names `NodeDrainRunner`, so no `NodeDrainGate`-driven push
/// runs in production; and no production source implements, binds or reads the GLOBAL-epoch port `AppliedGlobalEpoch` beyond the
/// drain types that declare it as a dependency (CTO 12-19: DHT W2a binds it and flips that check). The leader half (C-L6B-1):
/// no production source constructs `DrainCommandSender` or `DrainCommandMessage`, so no core `DrainCommand` is sent. Lane L9 extends it
/// to the quorum-serving path (ruling C-L9-1): no production source constructs `HeartbeatTick`, so the leader commits no
/// `QuorumHeartbeatKey` heartbeat, and none constructs `QuorumServingMonitor`, so no node reads one; and the monitor reaches no serving
/// halt, so `QuorumLossDetector` stays the only production halt authority until lane L7 flips this.
class MembershipStepUnarmedTripwireTest {
    private static final NodeId JOINER = NodeId.nodeId("member-7").unwrap();
    private static final AetherValue.ProcessIncarnation JOINER_PROCESS = new AetherValue.ProcessIncarnation(3L, 0x0BL);
    private static final int TICKS_PAST_JOIN_TIMEOUT = 10;

    /// Flipped in lane L7c (C-L5A-1), must-fail (b): the join path is armed, and this joiner has no node half, so its `NodeReady`
    /// never arrives and `join_timeout` departs it `NONE_NEVER_JOINED`: the one record transaction of the run. The drain asserts
    /// below stay ENABLED tripwires until lane L7e.
    @Test
    void productionAssembly_activationRebuildLegacyJoinAndDeparture_departsOnlyTheSilentJoiner() {
        try (var rig = new ClusterRig()) {
            commit(rig, SELF, none(), some(active(7L)));
            commit(rig, JOINER, none(), some(admitted(41L)));
            commitRing(rig, none(), fencedRingState());
            rig.activate();

            assertThat(model(rig).membership()
                                 .state()
                                 .leaderReady()).as("the slice is ready to act: only the missing arming keeps it inert")
                                                .isTrue();
            assertThat(model(rig).membership()
                                 .committedRing(GLOBAL_RING_STATE)).as("activation read the committed fence")
                                                                   .isEqualTo(some(fencedRingState()));

            rig.interpreter.deliver(new ClusterInput.NodeJoined(JOINER, Admission.admission(JOINER_PROCESS)));
            rig.settle();
            rig.interpreter.deliver(new ClusterInput.NodeRemoved(ClusterRig.CORE_2));
            rig.settle();
            rig.interpreter.deliver(new ClusterInput.Flush());
            rig.settle();
            pastAnyJoinTimeout(rig);

            assertThat(nodeRecordTransactions(rig)).as("flipped in L7c: join_timeout departs the joiner whose NodeReady never arrived, and nothing else")
                                                   .hasSize(1);
            assertThat(recordOf(rig, JOINER).map(NodeRecordValue::phase)).isEqualTo(some(NodePhase.DEPARTED));
            assertThat(recordOf(rig, JOINER).map(value -> MembershipSlice.toRecord(value)
                                                                         .unwrap()
                                                                         .drainOutcome())).isEqualTo(some(DrainOutcome.NONE_NEVER_JOINED));
            assertThat(appliedMutations(rig).filter(mutation -> mutation.key() instanceof RingStateKey)
                                            .count()).as("no RingStateKey write, though activation read a committed fence: the drain is unarmed until L7")
                                                     .isZero();
            assertThat(appliedMutations(rig).flatMap(mutation -> mutation.replacement()
                                                                         .stream())
                                       .filter(NodeRecordValue.class::isInstance)
                                       .map(NodeRecordValue.class::cast)
                                       .filter(value -> value.phase() == NodePhase.DRAINING)
                                       .toList()).as("no DRAINING record: the drain is unarmed until L7")
                                                .isEmpty();
            assertThat(rig.drainCommands()).as("no DrainCommand projected (C-L6B-1): nothing is commanded without a DRAINING record, until L7")
                                           .isEmpty();
        }
    }

    /// Enabled in lane L7c (C-L5A-1), must-fail (a) and the acceptance through the production assembly (d): a legacy-joined node's
    /// admitted record reaches ACTIVE through the `NodeReady` its node half sends, before `join_timeout`, and the armed timeout then
    /// leaves the ACTIVE record alone. The record was committed before activation, when no leader FSM was active to take a report:
    /// the resend carries it.
    @Test
    void productionAssembly_legacyJoin_recordReachesActiveThroughNodeReady() {
        try (var rig = new ClusterRig()) {
            var joiner = joinerSide(rig);

            commit(rig, SELF, none(), some(active(7L)));
            commit(rig, JOINER, none(), some(admitted(41L)));
            joiner.start();
            rig.activate();
            rig.interpreter.deliver(new ClusterInput.NodeJoined(JOINER, Admission.admission(JOINER_PROCESS)));
            rig.settle();
            rig.clock.advance(Timing.DEFAULT.nodeReadyResend());
            rig.settle();

            await().untilAsserted(() -> assertThat(recordOf(rig, JOINER).map(NodeRecordValue::phase)).isEqualTo(some(NodePhase.ACTIVE)));
            assertThat(rig.clock.nowMs).as("ACTIVE before join_timeout")
                                       .isLessThan(Timing.DEFAULT.joinTimeout());

            pastAnyJoinTimeout(rig);
            joiner.stop();

            assertThat(recordOf(rig, JOINER).map(NodeRecordValue::phase)).as("the armed join_timeout leaves the ACTIVE record alone")
                                                                        .isEqualTo(some(NodePhase.ACTIVE));
        }
    }

    /// v4275a F3: the join deadline is the committed record's `phaseEnteredAtMs + join_timeout`, not the arming time. A joiner
    /// admitted at wall time P, most of a `join_timeout` before this leader's activation, and never reporting `NodeReady`, is
    /// departed once the wall clock passes P + `join_timeout`, not a full `join_timeout` after the activation (a deadline taken from
    /// `ctx.nowMs()` would restart the joiner's clock at every `Rebuild`).
    @Test
    void productionAssembly_joinDeadlineFromCommittedPhaseEntry_departsAtAdmissionPlusJoinTimeout() {
        try (var rig = new ClusterRig()) {
            var admittedAtMs = ClusterRig.START_WALL - Timing.DEFAULT.joinTimeout() + 4 * Timing.DEFAULT.nodeReadyResend();

            commit(rig, SELF, none(), some(active(7L)));
            commit(rig, JOINER, none(), some(admittedAt(41L, admittedAtMs)));
            rig.activate();
            advanceWallTo(rig, admittedAtMs + Timing.DEFAULT.joinTimeout() - 1);

            assertThat(recordOf(rig, JOINER).map(NodeRecordValue::phase)).as("F3: not departed before the committed deadline")
                                                                        .isEqualTo(some(NodePhase.ADMITTED));

            advanceWallTo(rig, admittedAtMs + Timing.DEFAULT.joinTimeout() + 1);

            awaitDepartedNeverJoined(rig, "F3: departed once the wall clock passes the committed phaseEnteredAtMs + join_timeout");
        }
    }

    /// v4275a F3: a second activation (`Rebuild`) between the admission P and P + `join_timeout` - 2 x `nodeReadyResend` re-arms the
    /// timer from the same committed `phaseEnteredAtMs`, so it does not extend the deadline: the silent joiner still departs at
    /// P + `join_timeout`. The `Rebuild` lands before the floor window of C-4275-REBUILD-FLOOR, which would legitimately move it.
    @Test
    void productionAssembly_rebuildBeforeTheJoinDeadline_doesNotRestartTheJoinClock() {
        try (var rig = new ClusterRig()) {
            var admittedAtMs = ClusterRig.START_WALL - Timing.DEFAULT.joinTimeout() + 4 * Timing.DEFAULT.nodeReadyResend();

            commit(rig, SELF, none(), some(active(7L)));
            commit(rig, JOINER, none(), some(admittedAt(41L, admittedAtMs)));
            rig.activate();
            advanceWallTo(rig, ClusterRig.START_WALL + Timing.DEFAULT.nodeReadyResend());
            rig.interpreter.deactivate();
            rig.settle();
            rig.activate();

            assertThat(rig.countOf("Rebuild")).as("control: the second activation rebuilt the model")
                                              .isEqualTo(2);

            advanceWallTo(rig, admittedAtMs + Timing.DEFAULT.joinTimeout() + 1);

            awaitDepartedNeverJoined(rig, "F3: a Rebuild before the deadline does not extend it");
        }
    }

    /// v4275a F1, ruling C-4275-REBUILD-FLOOR (b): a new leader whose wall clock is already past the record's deadline at activation
    /// arms `join_timeout` no sooner than 2 x `nodeReadyResend` after its `Rebuild`, so a joiner whose node half reports within that
    /// window reaches ACTIVE instead of being departed at once.
    @Test
    void productionAssembly_rebuildPastTheJoinDeadline_joinerReportingWithinTheFloorReachesActive() {
        try (var rig = new ClusterRig()) {
            var joiner = joinerSide(rig);
            var admittedAtMs = ClusterRig.START_WALL - Timing.DEFAULT.joinTimeout() - Timing.DEFAULT.nodeReadyResend();

            commit(rig, SELF, none(), some(active(7L)));
            commit(rig, JOINER, none(), some(admittedAt(41L, admittedAtMs)));
            joiner.start();
            rig.activate();
            advanceWallTo(rig, ClusterRig.START_WALL + Timing.DEFAULT.nodeReadyResend());

            await().untilAsserted(() -> assertThat(recordOf(rig, JOINER).map(NodeRecordValue::phase)).as("F1: a joiner reporting within the Rebuild floor reaches ACTIVE, not DEPARTED")
                                                                                                     .isEqualTo(some(NodePhase.ACTIVE)));

            advanceWallTo(rig, ClusterRig.START_WALL + 2 * Timing.DEFAULT.nodeReadyResend() + 1);
            joiner.stop();

            assertThat(recordOf(rig, JOINER).map(NodeRecordValue::phase)).as("the floored join_timeout leaves the ACTIVE record alone")
                                                                        .isEqualTo(some(NodePhase.ACTIVE));
        }
    }

    /// v4275a F1, ruling C-4275-REBUILD-FLOOR (b): the floor delays a past deadline, never cancels it. With no `NodeReady`, the
    /// joiner is still ADMITTED just before 2 x `nodeReadyResend` after the `Rebuild` and DEPARTED once it has passed.
    @Test
    void productionAssembly_rebuildPastTheJoinDeadline_silentJoinerDepartsOnceTheFloorHasPassed() {
        try (var rig = new ClusterRig()) {
            var admittedAtMs = ClusterRig.START_WALL - Timing.DEFAULT.joinTimeout() - Timing.DEFAULT.nodeReadyResend();

            commit(rig, SELF, none(), some(active(7L)));
            commit(rig, JOINER, none(), some(admittedAt(41L, admittedAtMs)));
            rig.activate();
            advanceWallTo(rig, ClusterRig.START_WALL + 2 * Timing.DEFAULT.nodeReadyResend() - 1);

            assertThat(recordOf(rig, JOINER).map(NodeRecordValue::phase)).as("F1: the Rebuild floor delays the departure")
                                                                        .isEqualTo(some(NodePhase.ADMITTED));

            advanceWallTo(rig, ClusterRig.START_WALL + 2 * Timing.DEFAULT.nodeReadyResend() + 1);

            awaitDepartedNeverJoined(rig, "F1: the Rebuild floor never cancels the departure");
        }
    }

    /// v4275b G1, ruling C-4275-REBUILD-FLOOR (b), restated as one table: the `join_timeout` of an `ADMITTED` record fires at
    /// now + max(F(path), D - now), where D = `phaseEnteredAtMs + join_timeout`, F(put) = 0 and F(`Rebuild`) = 2 x
    /// `nodeReadyResend` (enforcer `Lifecycle.armJoinTimeoutAtLeast`; the floor comes from `armJoinTimeout` on a committed put
    /// and from `armJoinTimeouts` at `Rebuild`). Both paths arm at wall time `START_WALL`: a put row commits the record after
    /// `rig.activate()`, a `Rebuild` row before it. Each row's silent joiner is not departed 1 ms before its fire time and is
    /// departed `NONE_NEVER_JOINED` 1 ms after it. P1 fires at the arming instant itself, so it has no earlier instant to check.
    @ParameterizedTest(name = "{0}")
    @MethodSource("joinArmingTable")
    void productionAssembly_joinTimeoutArming_firesAtNowPlusTheLargerOfFloorAndDeadline(JoinArmingRow row) {
        try (var rig = new ClusterRig()) {
            commit(rig, SELF, none(), some(active(7L)));
            armOnPath(rig, row);

            if (row.firesFromArmingMs() > 0) {
                advanceWallTo(rig, ClusterRig.START_WALL + row.firesFromArmingMs() - 1);

                assertThat(recordOf(rig, JOINER).map(NodeRecordValue::phase)).as(row.id() + ": not departed 1 ms before its fire time")
                                                                            .isEqualTo(some(NodePhase.ADMITTED));
            }

            advanceWallTo(rig, ClusterRig.START_WALL + row.firesFromArmingMs() + 1);

            awaitDepartedNeverJoined(rig, row.id() + ": departed NONE_NEVER_JOINED 1 ms after its fire time");
        }
    }

    /// The arming table, offsets from the arming instant (`START_WALL`), nrr = `nodeReadyResend`. The fire times are written out,
    /// not computed, so the table is an oracle independent of the arming code.
    static Stream<JoinArmingRow> joinArmingTable() {
        var nrr = Timing.DEFAULT.nodeReadyResend();

        return Stream.of(JoinArmingRow.joinArmingRow("P1 put, deadline past: fires at once", true, -nrr, 0),
                         JoinArmingRow.joinArmingRow("P2 put, deadline inside the floor: fires at the deadline", true, nrr, nrr),
                         JoinArmingRow.joinArmingRow("P3 put, deadline beyond the floor: fires at the deadline", true, 4 * nrr, 4 * nrr),
                         JoinArmingRow.joinArmingRow("R1 Rebuild, deadline past: fires at the floor", false, -nrr, 2 * nrr),
                         JoinArmingRow.joinArmingRow("R2 Rebuild, deadline inside the floor: fires at the floor", false, nrr, 2 * nrr),
                         JoinArmingRow.joinArmingRow("R3 Rebuild, deadline beyond the floor: fires at the deadline", false, 4 * nrr, 4 * nrr));
    }

    /// One row of the `join_timeout` arming table: its id, the arming path (a committed put after activation, or `Rebuild`), the
    /// record's deadline D and the expected fire time, both relative to the arming instant.
    record JoinArmingRow(String id, boolean put, long deadlineFromArmingMs, long firesFromArmingMs) {
        static JoinArmingRow joinArmingRow(String id, boolean put, long deadlineFromArmingMs, long firesFromArmingMs) {
            return new JoinArmingRow(id, put, deadlineFromArmingMs, firesFromArmingMs);
        }

        @Override
        public String toString() {
            return id;
        }
    }

    /// Commits `JOINER`'s `ADMITTED` record with deadline `START_WALL + row.deadlineFromArmingMs()` so the row's path arms it: after
    /// activation the committed put arms it (settled, so the timer exists before the clock moves); before activation `Rebuild` does.
    private static void armOnPath(ClusterRig rig, JoinArmingRow row) {
        var record = admittedAt(41L, ClusterRig.START_WALL - Timing.DEFAULT.joinTimeout() + row.deadlineFromArmingMs());

        if (row.put()) {
            rig.activate();
            commit(rig, JOINER, none(), some(record));
            rig.settle();
        } else {
            commit(rig, JOINER, none(), some(record));
            rig.activate();
        }
    }

    /// Lane L7c, must-fail (c), through the production assembly: a `NodeReady` that does not name the admitted life (a previous
    /// life's boot token, or this life at an older record epoch) does not activate it (`isCurrentAdmittedLife`), and writes nothing.
    @Test
    void productionAssembly_nodeReadyOfAnotherLife_doesNotActivateTheAdmittedLife() {
        try (var rig = new ClusterRig()) {
            commit(rig, SELF, none(), some(active(7L)));
            commit(rig, JOINER, none(), some(admitted(41L)));
            rig.activate();

            report(rig, 40L, 1L);
            report(rig, 41L, 0L);

            assertThat(recordOf(rig, JOINER).map(NodeRecordValue::phase)).as("a report of another life activates nothing")
                                                                        .isEqualTo(some(NodePhase.ADMITTED));
            assertThat(nodeRecordTransactions(rig)).isEmpty();
        }
    }

    /// Lane L7c, must-fail (Q3 iii), through the production assembly: the resend means a leader can receive the same `NodeReady`
    /// after it has already activated that life. The duplicate is refused (`isCurrentAdmittedLife`): the record stays ACTIVE and no
    /// second node-record commit is written.
    @Test
    void productionAssembly_duplicateNodeReadyAfterActive_writesNoSecondCommit() {
        try (var rig = new ClusterRig()) {
            commit(rig, SELF, none(), some(active(7L)));
            commit(rig, JOINER, none(), some(admitted(41L)));
            rig.activate();

            report(rig, 41L, 1L);
            await().untilAsserted(() -> assertThat(recordOf(rig, JOINER).map(NodeRecordValue::phase)).isEqualTo(some(NodePhase.ACTIVE)));
            assertThat(nodeRecordTransactions(rig)).as("the first report activates the admitted life").hasSize(1);

            report(rig, 41L, 1L);

            assertThat(recordOf(rig, JOINER).map(NodeRecordValue::phase)).isEqualTo(some(NodePhase.ACTIVE));
            assertThat(nodeRecordTransactions(rig)).as("a duplicate report of an already-ACTIVE life commits nothing").hasSize(1);
        }
    }

    /// A4 (v4174a): the join span reaches past `join_timeout`, so the departure the first test asserts is the armed timer's, and
    /// the twin's ACTIVE record has outlived the timer.
    @Test
    void joinSpan_reachesPastTheJoinTimeout() {
        assertThat(TICKS_PAST_JOIN_TIMEOUT * Timing.DEFAULT.tick()).isGreaterThan(Timing.DEFAULT.joinTimeout());
    }

    /// The joiner's node half as a core assembles it (lane L7c): its holder fed its own committed record (the core's record route in
    /// `Fsm2Routes`), and its sender, whose report the leader's route hands to the cluster FSM (`DeploymentWiring`'s
    /// `NodeReadyMessage` route).
    private static NodeReadySender joinerSide(ClusterRig rig) {
        var holder = NodeSideHolder.nodeSideHolder(NodeSide.nodeSide(JOINER, MembershipSlice.GLOBAL_RING));

        rig.router.addRoute(KVStoreNotification.ValuePut.class, put -> ownRecord(holder, put));

        return NodeReadySender.nodeReadySender(holder,
                                               message -> rig.interpreter.deliver(ClusterInput.NodeReady.nodeReady(message)),
                                               rig.clock,
                                               Timing.DEFAULT.nodeReadyResend());
    }

    @SuppressWarnings("rawtypes")
    private static Unit ownRecord(NodeSideHolder holder, KVStoreNotification.ValuePut put) {
        return Option.some(put.cause())
                     .filter(cause -> cause.key() instanceof NodeRecordKey key && key.nodeId().equals(JOINER))
                     .map(cause -> cause.value())
                     .filter(NodeRecordValue.class::isInstance)
                     .map(NodeRecordValue.class::cast)
                     .flatMap(value -> MembershipSlice.toRecord(value).option())
                     .map(record -> holder.onRecord(Effect.RecordUpdate.recordUpdate(JOINER, record)))
                     .or(Unit.unit());
    }

    /// A `NodeReady` of `JOINER` for the life `(boot, ep)`, delivered as the leader's route delivers a received report.
    private static void report(ClusterRig rig, long boot, long ep) {
        rig.interpreter.deliver(ClusterInput.NodeReady.nodeReady(NodeReadyMessage.nodeReadyMessage(Input.NodeReady.nodeReady(JOINER, boot, ep))));
        rig.settle();
        rig.interpreter.deliver(new ClusterInput.Flush());
        rig.settle();
    }

    private static Option<NodeRecordValue> recordOf(ClusterRig rig, NodeId node) {
        return rig.store.get(NodeRecordKey.nodeRecordKey(node))
                        .map(NodeRecordValue.class::cast);
    }

    /// The production sources that may name the node half of the drain: its own declaration. Every other production
    /// mention is a caller, and there is none until lane L7 arms the node-originated drain.
    private static final Set<String> NODE_HALF_DECLARATIONS = Set.of("NodeDrainRunner.java");

    /// The production sources that may name the GLOBAL-epoch port: the port and the drain types taking it as a dependency.
    /// A binding (an implementation, a lambda or method reference handed to them) lives in an assembly file, and there is none
    /// until DHT W2a binds `GlobalRingAuthority`'s applied view.
    private static final Set<String> GLOBAL_EPOCH_PORT_DECLARATIONS = Set.of("AppliedGlobalEpoch.java",
                                                                             "NodeDrainRunner.java",
                                                                             "DrainCommandSender.java");

    /// The production sources that may name the leader's DrainCommand transport: its own declaration. Every other production
    /// mention constructs it, and there is none until lane L7 arms the transport.
    private static final Set<String> SENDER_DECLARATIONS = Set.of("DrainCommandSender.java");

    /// The production sources that may name the DrainCommand message: its declaration, the sender that builds it, and the
    /// wire-tag table that pins it (3150). Every other production mention sends or routes it, and there is none until L7.
    private static final Set<String> MESSAGE_DECLARATIONS = Set.of("DrainCommandMessage.java",
                                                                   "DrainCommandSender.java",
                                                                   "SystemTags.java");

    /// The production sources that may name the leader's heartbeat input: its declaration. Every other mention would construct
    /// it (`HeartbeatTick.heartbeatTick()`, `new HeartbeatTick()`, or the factory by a static import); the slice and the lifecycle
    /// handle the input by its pattern and never name the factory.
    private static final Set<String> HEARTBEAT_TICK_DECLARATIONS = Set.of("Input.java");
    /// Lane L7h: the leader's `HEARTBEAT` timer arm, the one production producer of `HeartbeatTick`.
    private static final String HEARTBEAT_TICK_PRODUCER = "Lifecycle.java";

    /// The production sources that may name the node-side quorum monitor: its own declaration. Every other mention constructs it.
    private static final Set<String> QUORUM_MONITOR_DECLARATIONS = Set.of("QuorumServingMonitor.java");
    /// Lane L7h: the core's wiring, the one production constructor of the monitor.
    private static final String QUORUM_MONITOR_CONSTRUCTOR = "DeploymentWiring.java";
    /// Lane L7h: the production sources naming the monitor: its constructor and the heartbeat route it registers; #4271: the
    /// node's serving gate, which reads it.
    private static final Set<String> QUORUM_MONITOR_READERS = Set.of("DeploymentWiring.java", "Fsm2Routes.java", "ServingGate.java");

    /// The node-side quorum path: the monitor and the pure rule it drives.
    private static final List<String> QUORUM_PATH_SOURCES = List.of("QuorumServingMonitor.java", "QuorumServingRule.java");
    /// #4271: the quorum path plus the serving gate it drives: a reversible gate, never a halt.
    private static final List<String> SERVING_GATE_PATH_SOURCES = List.of("QuorumServingMonitor.java",
                                                                          "QuorumServingRule.java",
                                                                          "ServingGate.java");
    /// #4271: the production sources reading the serving gate: the two shared-admission sites, the quorum-loss chain (which
    /// skips the drain on an armed core), the consumer fence (`setServingGate`), and the node assembly that constructs and binds it.
    private static final List<String> SERVING_GATE_READERS = List.of("AetherNode.java",
                                                                     "DrainAssembly.java",
                                                                     "ServingGate.java",
                                                                     "SliceRuntimeAssembly.java",
                                                                     "StreamAssembly.java",
                                                                     "StreamConsumerManager.java");

    /// The serving halts of the production node: the quorum-loss drain assembly and what it drives and is driven by.
    private static final List<String> SERVING_HALT_SYMBOLS = List.of("DrainAssembly",
                                                                     "quorumLossDrain",
                                                                     "DrainProcedure",
                                                                     "DrainReason",
                                                                     "QuorumLossDetector",
                                                                     "QuorumLossIntent");

    /// Flipped in L7h (C-L9-1): the leader's `HEARTBEAT` timer (`Lifecycle.onTimer`) is the one production producer of
    /// `HeartbeatTick`. When it fails, a second producer appeared or the timer arm was removed.
    @Test
    void productionSources_produceHeartbeatTickOnlyFromTheLeaderTimer() {
        assertThat(productionFilesNaming("HeartbeatTick.heartbeatTick(", HEARTBEAT_TICK_DECLARATIONS)).as("armed in L7h: the leader heartbeat timer")
                  .containsExactly(HEARTBEAT_TICK_PRODUCER);
        assertThat(productionFilesNaming("new HeartbeatTick(", HEARTBEAT_TICK_DECLARATIONS)).as("only the factory constructs it")
                  .isEmpty();
        assertThat(productionFilesNaming("HeartbeatTick::", HEARTBEAT_TICK_DECLARATIONS)).as("only the factory constructs it")
                  .isEmpty();
        assertThat(productionFilesNaming("heartbeatTick(", HEARTBEAT_TICK_DECLARATIONS)).as("armed in L7h: the leader heartbeat timer")
                  .containsExactly(HEARTBEAT_TICK_PRODUCER);
    }

    /// Flipped in L7h (C-L9-1): the core's deployment wiring is the one production constructor of `QuorumServingMonitor`
    /// (over its one `NodeSideHolder`), and the KV routes that deliver the committed heartbeat are the only other production
    /// source naming it. When it fails, a second monitor (a second node side) or an unlisted reader appeared.
    @Test
    void productionSources_constructTheQuorumServingMonitorOnlyInTheWiring() {
        assertThat(productionFilesNaming("QuorumServingMonitor.quorumServingMonitor(", QUORUM_MONITOR_DECLARATIONS)).as("armed in L7h: one monitor per core")
                  .containsExactly(QUORUM_MONITOR_CONSTRUCTOR);
        assertThat(productionFilesNaming("QuorumServingMonitor", QUORUM_MONITOR_DECLARATIONS)).as("armed in L7h: the wiring and its heartbeat route")
                  .containsExactlyInAnyOrderElementsOf(QUORUM_MONITOR_READERS);
    }

    /// ENABLED tripwire, flipped by #4271 (was `quorumServingPath_namesNoServingHalt`): the quorum-serving path now drives a
    /// reversible serving gate, read where slice execution and stream delivery are admitted and by the quorum-loss chain, and it
    /// still names no serving halt: the monitor, the rule and the gate drain nothing and exit nothing. When it fails, either the
    /// gate path names a halt (the latched-closed design) or a new plane reads the gate (a new gated class).
    @Test
    void quorumServingPath_drivesAReversibleGate_andNamesNoServingHalt() {
        SERVING_HALT_SYMBOLS.forEach(symbol -> assertThat(productionFilesNaming(symbol, Set.of())).as("the serving gate path halts nothing: " + symbol)
                  .doesNotContainAnyElementsOf(SERVING_GATE_PATH_SOURCES));
        assertThat(productionFilesNaming("ServingGate", Set.of())).as("the serving gate's readers")
                  .containsExactlyElementsOf(SERVING_GATE_READERS);
    }

    /// ENABLED tripwire (C-L5B-1 am.2): no production path reaches the node half of the drain. When it fails, a production
    /// assembly constructs `NodeDrainRunner`: flip it in L7 with the node drain sender.
    @Test
    void productionSources_constructNoNodeDrainRunner() {
        assertThat(productionFilesNaming("NodeDrainRunner", NODE_HALF_DECLARATIONS)).as("flip in L7 with the node drain sender")
                  .isEmpty();
    }

    /// ENABLED tripwire (CTO 12-19): nothing in production binds or reads the GLOBAL-epoch port. When it fails, a production
    /// source binds `AppliedGlobalEpoch`: flip it in DHT W2a with `GlobalRingAuthority`.
    @Test
    void productionSources_bindNoAppliedGlobalEpoch() {
        assertThat(productionFilesNaming("AppliedGlobalEpoch", GLOBAL_EPOCH_PORT_DECLARATIONS)).as("flip in DHT W2a with GlobalRingAuthority")
                  .isEmpty();
    }

    /// ENABLED tripwire (C-L6B-1): no production path sends a core DrainCommand. When it fails, a production assembly
    /// constructs the DrainCommand transport or routes its message: flip it in L7 with the leader's drain sender.
    @Test
    void productionSources_constructNoDrainCommandSender() {
        assertThat(productionFilesNaming("DrainCommandSender", SENDER_DECLARATIONS)).as("flip in L7 with the DrainCommand transport")
                  .isEmpty();
        assertThat(productionFilesNaming("DrainCommandMessage", MESSAGE_DECLARATIONS)).as("flip in L7 with the DrainCommand route")
                  .isEmpty();
    }

    /// The scan is live: it finds the declarations it exempts, so an empty result is not a scan of nothing.
    @Test
    void productionScan_findsTheExemptDeclarations() {
        assertThat(productionFilesNaming("NodeDrainRunner", Set.of())).containsAll(NODE_HALF_DECLARATIONS);
        assertThat(productionFilesNaming("AppliedGlobalEpoch", Set.of())).containsAll(GLOBAL_EPOCH_PORT_DECLARATIONS);
        assertThat(productionFilesNaming("DrainCommandSender", Set.of())).containsAll(SENDER_DECLARATIONS);
        assertThat(productionFilesNaming("DrainCommandMessage", Set.of())).containsAll(MESSAGE_DECLARATIONS);
        assertThat(productionFilesNaming("heartbeatTick(", Set.of())).containsAll(HEARTBEAT_TICK_DECLARATIONS);
        assertThat(productionFilesNaming("QuorumServingMonitor", Set.of())).containsAll(QUORUM_MONITOR_DECLARATIONS);
        assertThat(productionFilesNaming("QuorumServingRule", Set.of())).containsAll(QUORUM_PATH_SOURCES);
        assertThat(productionFilesNaming("quorumLossDrain", Set.of())).contains("DrainAssembly.java");
        assertThat(productionFilesNaming("QuorumLossDetector", Set.of())).contains("AetherNode.java");
    }

    private static List<String> productionFilesNaming(String symbol, Set<String> exempt) {
        try {
            return SourceWalk.files(repoRoot())
                             .stream()
                             .filter(MembershipStepUnarmedTripwireTest::isMainSource)
                             .filter(path -> !exempt.contains(path.getFileName().toString()))
                             .filter(path -> code(path).contains(symbol))
                             .map(path -> path.getFileName().toString())
                             .sorted()
                             .toList();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static Path repoRoot() {
        var dir = Path.of("").toAbsolutePath();

        while (dir != null && !(Files.isDirectory(dir.resolve("aether")) && Files.isDirectory(dir.resolve("integrations")))) {
            dir = dir.getParent();
        }

        return dir;
    }

    private static boolean isMainSource(Path path) {
        return path.toString()
                   .endsWith(".java")
               && path.toString()
                      .contains("/src/main/java/")
               && !path.toString()
                       .contains("/target/");
    }

    /// The source without its comment lines, so a javadoc mention is not a caller.
    private static String code(Path path) {
        try {
            return Files.readAllLines(path)
                        .stream()
                        .filter(line -> !line.stripLeading()
                                             .startsWith("//"))
                        .reduce("",
                                (all, line) -> all + line + "\n");
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /// Verifier v4137a m1: a `JOIN_TIMEOUT` armed by any timer would leave the assertion green if the clock never moved. The spec gives
    /// `join_timeout` no value (membership.md:262-263); lane L7c set `Timing.joinTimeout` to 2 min, and the span is
    /// [#TICKS_PAST_JOIN_TIMEOUT] reconcile ticks (5 min at the 30 s default), past it ([#joinSpan_reachesPastTheJoinTimeout] pins
    /// that). It advances one tick at a time and settles after each, because
    /// `ManualTimerService.advance` runs only the entries present when called, so a timer scheduled in reaction to a tick fires on a later call.
    private static void pastAnyJoinTimeout(ClusterRig rig) {
        for (var tick = 0; tick < TICKS_PAST_JOIN_TIMEOUT; tick++) {
            rig.clock.advance(Timing.DEFAULT.tick());
            rig.settle();
        }
    }

    /// Moves the rig's clock to wall time `wallMs` in one advance (every timer due by then runs, in due order), then settles and
    /// flushes, as [#report] does.
    private static void advanceWallTo(ClusterRig rig, long wallMs) {
        rig.clock.advance(wallMs - ClusterRig.START_WALL - rig.clock.nowMs);
        rig.settle();
        rig.interpreter.deliver(new ClusterInput.Flush());
        rig.settle();
    }

    /// `JOINER`'s committed record reaches `DEPARTED` with `NONE_NEVER_JOINED`: the `join_timeout` departure.
    private static void awaitDepartedNeverJoined(ClusterRig rig, String description) {
        await().untilAsserted(() -> assertThat(recordOf(rig, JOINER).map(MembershipStepUnarmedTripwireTest::phaseAndOutcome)).as(description)
                                                                                                                     .isEqualTo(some(List.of(NodePhase.DEPARTED,
                                                                                                                                             DrainOutcome.NONE_NEVER_JOINED))));
    }

    private static List<Object> phaseAndOutcome(NodeRecordValue value) {
        return List.of(value.phase(),
                       MembershipSlice.toRecord(value)
                                      .unwrap()
                                      .drainOutcome());
    }

    private static List<KVCommand.LeaderTransaction<?, ?>> nodeRecordTransactions(ClusterRig rig) {
        return rig.cluster.applied.stream()
                                  .flatMap(List::stream)
                                  .filter(KVCommand.LeaderTransaction.class::isInstance)
                                  .<KVCommand.LeaderTransaction<?, ?>> map(KVCommand.LeaderTransaction.class::cast)
                                  .filter(MembershipStepUnarmedTripwireTest::writesNodeRecord)
                                  .toList();
    }

    private static Stream<KVCommand.Mutation<?, ?>> appliedMutations(ClusterRig rig) {
        return rig.cluster.applied.stream()
                                  .flatMap(List::stream)
                                  .filter(KVCommand.LeaderTransaction.class::isInstance)
                                  .<KVCommand.LeaderTransaction<?, ?>> map(KVCommand.LeaderTransaction.class::cast)
                                  .flatMap(transaction -> transaction.mutations()
                                                                     .stream());
    }

    private static boolean writesNodeRecord(KVCommand.LeaderTransaction<?, ?> transaction) {
        return transaction.mutations()
                          .stream()
                          .anyMatch(mutation -> mutation.key() instanceof NodeRecordKey);
    }
}
