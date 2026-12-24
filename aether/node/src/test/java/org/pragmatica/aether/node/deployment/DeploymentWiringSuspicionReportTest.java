// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.node.deployment;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;

import org.pragmatica.aether.deployment.cluster.fsm2.ClusterState;
import org.pragmatica.aether.deployment.cluster.fsm2.Timing;
import org.pragmatica.aether.deployment.membership.committed.SuspicionReportMessage;
import org.pragmatica.aether.deployment.membership.fsm.MemberDescriptor;
import org.pragmatica.aether.deployment.membership.ntt.QuorumLossDetector;
import org.pragmatica.aether.slice.kvstore.AetherKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.NodeRecordKey;
import org.pragmatica.aether.slice.kvstore.AetherValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.DeploymentEngine;
import org.pragmatica.aether.slice.kvstore.AetherValue.NodeRecordValue;
import org.pragmatica.aether.slice.kvstore.BootToken;
import org.pragmatica.aether.slice.kvstore.NodePhase;
import org.pragmatica.aether.slice.kvstore.NodeRecordRole;
import org.pragmatica.cluster.state.kvstore.IncarnationTag;
import org.pragmatica.cluster.state.kvstore.KVCommand;
import org.pragmatica.cluster.state.kvstore.KVStore;
import org.pragmatica.cluster.state.kvstore.ReplicaEntry;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.leader.LeaderNotification;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.io.TimeSpan;
import org.pragmatica.messaging.Message;

import org.junit.jupiter.api.Test;

import static org.pragmatica.aether.deployment.membership.MembershipConfig.membershipConfig;
import static org.pragmatica.aether.node.deployment.Fsm2Harness.SELF;
import static org.assertj.core.api.Assertions.assertThat;


/// The suspicion reports through the real wiring ([DeploymentWiring#bindSuspicionReports]): what a core sends and to whom, and that a
/// departure is submitted only on a majority of committed voters, evaluated on the leader's own report. The sender runs on a manual
/// clock and a settable monotonic time; the cluster FSM runs on its own.
class DeploymentWiringSuspicionReportTest {
    private static final NodeId B = NodeId.nodeId("core-2").unwrap();
    private static final NodeId C = NodeId.nodeId("core-3").unwrap();
    private static final NodeId D = NodeId.nodeId("core-4").unwrap();
    private static final NodeId WORKER = NodeId.nodeId("worker-1").unwrap();
    private static final int CORES = 4;
    private static final long REPORT_MS = Timing.DEFAULT.suspicionReport();
    /// The own reports sent while the hold passes ([#passTheHold]), all of them empty.
    private static final long HOLD_REPORTS = Timing.DEFAULT.suspicionHold() / REPORT_MS;

    private static final Map<NodeId, MemberDescriptor> DEAD_CORE_AND_WORKER = Map.of(D,
                                                                                     withRole("core"),
                                                                                     WORKER,
                                                                                     withRole("worker"));

    private final ManualClock clock = new ManualClock();
    private final AtomicLong monoNs = new AtomicLong(1L);
    private final List<NodeId> receivers = Collections.synchronizedList(new ArrayList<>());
    private final List<SuspicionReportMessage> own = Collections.synchronizedList(new ArrayList<>());

    /// 3 of the 4 committed voters name D. The two peer reports alone submit nothing; the leader's own report does.
    @Test
    void majorityNamingACore_departsIt_onlyOnTheLeadersOwnReport() {
        try (var harness = new Fsm2Harness(DeploymentEngine.FSM2, false)) {
            bind(harness, armedDetector());
            harness.assembled();
            leadFourActiveCores(harness);
            passTheHold();
            harness.router.route(SuspicionReportMessage.suspicionReportMessage(B, 1L, Set.of(D)));
            harness.router.route(SuspicionReportMessage.suspicionReportMessage(C, 1L, Set.of(D)));
            // The mailbox is serial: once a later report is counted, whatever the earlier ones submit has been submitted.
            harness.router.route(SuspicionReportMessage.suspicionReportMessage(B, 2L, Set.of(D)));
            harness.awaitThat(() -> reportsCounted(harness) == HOLD_REPORTS + 3.0);
            assertThat(departures(harness)).as("two peers name D, the leader's own report naming it has not arrived")
                      .isEmpty();
            clock.advance(REPORT_MS);
            harness.awaitThat(() -> !departures(harness).isEmpty());
            assertThat(departures(harness)).as("only the named core departs").containsOnly(D);
        }
    }

    /// 2 of the 4 committed voters name D: no majority, also on the leader's own report.
    @Test
    void halfOfTheVotersNamingACore_departsNothing() {
        try (var harness = new Fsm2Harness(DeploymentEngine.FSM2, false)) {
            bind(harness, armedDetector());
            harness.assembled();
            leadFourActiveCores(harness);
            passTheHold();
            harness.router.route(SuspicionReportMessage.suspicionReportMessage(B, 1L, Set.of(D)));
            clock.advance(2 * REPORT_MS);
            harness.awaitThat(() -> reportsCounted(harness) == HOLD_REPORTS + 3.0);
            assertThat(own.getLast().suspected()).as("the leader itself names D").containsExactly(D);
            assertThat(departures(harness)).as("two of four voters are no majority").isEmpty();
        }
    }

    @Test
    void report_goesToConnectedCores_andToTheOwnNode() {
        try (var harness = Fsm2Harness.production(DeploymentEngine.FSM2)) {
            bind(harness, armedDetector());
            harness.assembled();
            clock.advance(REPORT_MS);
            assertThat(receivers).as("neither the unconnected core D nor the connected worker")
                      .containsExactlyInAnyOrder(B, C);
            assertThat(own).as("the own node gets the same report once").hasSize(1);
            assertThat(own.getFirst().sender()).isEqualTo(SELF);
        }
    }

    @Test
    void report_afterTheHold_namesTheDeadCore_andNotTheDeadWorker() {
        assertThat(namedAfterTheHold(armedDetector())).containsExactly(D);
    }

    @Test
    void report_ofAnObserver_namesNobody() {
        var detector = armedDetector();

        detector.onObserverResumed();
        assertThat(namedAfterTheHold(detector)).isEmpty();
    }

    @Test
    void report_ofANodeWhoseDetectorNeverArmed_namesNobody() {
        assertThat(namedAfterTheHold(detector())).isEmpty();
    }

    @Test
    void fsm2Worker_armsNothing_andSendsNothing() {
        assertSilent(new Fsm2Harness(DeploymentEngine.FSM2, true));
    }

    @Test
    void legacyCore_armsNothing_andSendsNothing() {
        assertSilent(Fsm2Harness.production(DeploymentEngine.LEGACY));
    }

    @Test
    void stop_cancelsTheReportTimer() {
        try (var harness = Fsm2Harness.production(DeploymentEngine.FSM2)) {
            bind(harness, armedDetector());
            harness.assembled();
            assertThat(clock.armedCount()).as("start() arms the report timer").isEqualTo(1L);
            harness.wiring.stop(TimeSpan.timeSpan(5).seconds());
            assertThat(clock.armedCount()).as("stop() cancels it").isZero();
        }
    }

    private void assertSilent(Fsm2Harness built) {
        try (var harness = built) {
            bind(harness, armedDetector());
            harness.assembled();
            assertThat(clock.armedCount()).as("no report timer").isZero();
            clock.advance(REPORT_MS);
            assertThat(receivers).isEmpty();
            assertThat(own).isEmpty();
        }
    }

    private Set<NodeId> namedAfterTheHold(QuorumLossDetector detector) {
        try (var harness = Fsm2Harness.production(DeploymentEngine.FSM2)) {
            bind(harness, detector);
            harness.assembled();
            passTheHold();
            clock.advance(REPORT_MS);

            return own.getLast()
                      .suspected();
        }
    }

    /// The whole hold, sampled every interval: the next report is the first that may name anybody.
    private void passTheHold() {
        for (var i = 0L; i < HOLD_REPORTS; i++) {
            clock.advance(REPORT_MS);
            monoNs.addAndGet(REPORT_MS * 1_000_000L);
        }
    }

    private void bind(Fsm2Harness harness, QuorumLossDetector detector) {
        harness.wiring.bindSuspicionReports(DeploymentWiring.suspicionFacts(detector,
                                                                            () -> DEAD_CORE_AND_WORKER,
                                                                            () -> Set.of(B, C),
                                                                            monoNs::get),
                                            DeploymentWiring.SuspicionLinks.suspicionLinks(() -> Set.of(SELF, B, C, D),
                                                                                           () -> Set.of(B, C, WORKER),
                                                                                           (peer, _) -> receivers.add(peer),
                                                                                           message -> deliverOwn(harness,
                                                                                                                 message)),
                                            clock);
    }

    private void deliverOwn(Fsm2Harness harness, Message message) {
        own.add((SuspicionReportMessage) message);
        harness.router.route(message);
    }

    private static QuorumLossDetector detector() {
        return QuorumLossDetector.quorumLossDetector(membershipConfig(), () -> CORES, () -> CORES - 1);
    }

    private static QuorumLossDetector armedDetector() {
        var detector = detector();

        detector.reevaluate();
        assertThat(detector.isArmed()).as("3 of 4 members is quorate").isTrue();

        return detector;
    }

    private static MemberDescriptor withRole(String role) {
        return new MemberDescriptor(Option.none(), role, "", "");
    }

    /// The harness must not be a production one: there the engine guard stays closed until a marker commits, and nobody leads.
    private static void leadFourActiveCores(Fsm2Harness harness) {
        List.of(SELF, B, C, D).forEach(node -> plant(harness, NodeRecordKey.nodeRecordKey(node), activeCore()));
        harness.commitLeader();
        harness.router.route(LeaderNotification.leaderChange(Option.some(SELF), true));
        harness.awaitThat(() -> harness.system.filter(DeploymentWiringSuspicionReportTest::leads)
                                              .isPresent());
    }

    private static boolean leads(Fsm2System system) {
        return system.clusterInterpreter()
                     .state() instanceof ClusterState.Active;
    }

    private static double reportsCounted(Fsm2Harness harness) {
        return harness.count("SuspicionReported", "applied", "cluster");
    }

    /// The nodes whose record some submitted leader transaction writes as DEPARTED.
    private static List<NodeId> departures(Fsm2Harness harness) {
        return List.copyOf(harness.cluster.applied)
                   .stream()
                   .flatMap(List::stream)
                   .filter(KVCommand.LeaderTransaction.class::isInstance)
                   .flatMap(command -> ((KVCommand.LeaderTransaction<?, ?>) command).mutations()
                                                                                    .stream())
                   .filter(DeploymentWiringSuspicionReportTest::writesDeparted)
                   .map(mutation -> ((NodeRecordKey) mutation.key()).nodeId())
                   .toList();
    }

    private static boolean writesDeparted(KVCommand.Mutation<?, ?> mutation) {
        return mutation.replacement()
                       .filter(value -> value instanceof NodeRecordValue written && written.phase() == NodePhase.DEPARTED)
                       .isPresent();
    }

    /// A committed value as the leader's effect reaches the store (`DeploymentWiringQuorumTickTest`'s plant).
    @SuppressWarnings({"unchecked", "rawtypes"})
    private static void plant(Fsm2Harness harness, AetherKey key, AetherValue value) {
        var raw = (KVStore) harness.store;
        var revision = raw.committedRevision();

        raw.applyEffects(new ReplicaEntry(IncarnationTag.NONE,
                                          revision,
                                          revision,
                                          "plant",
                                          List.of(new KVCommand.Put(key, value))));
    }

    private static NodeRecordValue activeCore() {
        return NodeRecordValue.nodeRecordValue(2L,
                                               NodePhase.ACTIVE,
                                               NodeRecordRole.CORE,
                                               Option.none(),
                                               Option.none(),
                                               Option.none(),
                                               Option.some(BootToken.bootToken(0xB1L)),
                                               Option.none(),
                                               Option.none(),
                                               Option.none(),
                                               0L,
                                               0,
                                               Option.none());
    }
}
