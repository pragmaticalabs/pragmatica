// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.node.assembly;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.regex.Pattern;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;
import org.pragmatica.aether.api.AlertManager;
import org.pragmatica.aether.artifact.Artifact;
import org.pragmatica.aether.config.TimeoutsConfig;
import org.pragmatica.aether.config.WorkerConfig;
import org.pragmatica.aether.deployment.membership.committed.DrainOutcome;
import org.pragmatica.aether.deployment.membership.committed.Effect;
import org.pragmatica.aether.deployment.membership.committed.NodePhase;
import org.pragmatica.aether.deployment.membership.committed.NodeRecord;
import org.pragmatica.aether.deployment.membership.committed.NodeRecordApplier;
import org.pragmatica.aether.deployment.membership.committed.NodeRecordApplier.NodeSide;
import org.pragmatica.aether.deployment.membership.committed.NodeSideHolder;
import org.pragmatica.aether.deployment.membership.committed.QuorumServingMonitor;
import org.pragmatica.aether.deployment.membership.committed.QuorumServingRule.QuorumTimeout;
import org.pragmatica.aether.deployment.membership.committed.RingId;
import org.pragmatica.aether.deployment.membership.fsm.MembershipFsm;
import org.pragmatica.aether.deployment.membership.ntt.DrainProcedure.DrainState;
import org.pragmatica.aether.deployment.membership.ntt.LeaderReconciler;
import org.pragmatica.aether.deployment.membership.ntt.QuorumLossDetector;
import org.pragmatica.aether.deployment.membership.ntt.QuorumLossIntent;
import org.pragmatica.aether.invoke.InvocationAdmission;
import org.pragmatica.aether.invoke.InvocationHandler;
import org.pragmatica.aether.invoke.InvocationMessage.InvokeRequest;
import org.pragmatica.aether.invoke.InvocationMessage.InvokeResponse;
import org.pragmatica.aether.metrics.ClusterSyncCollector;
import org.pragmatica.aether.metrics.ClusterSyncPongSignalFan;
import org.pragmatica.aether.metrics.DrainCommandRegistry;
import org.pragmatica.aether.metrics.NodeReportedStateHolder;
import org.pragmatica.aether.node.AetherNodeConfig;
import org.pragmatica.aether.node.health.CoreSwimHealthDetector;
import org.pragmatica.aether.slice.MethodName;
import org.pragmatica.aether.slice.SliceBridge;
import org.pragmatica.aether.slice.kvstore.AetherKey;
import org.pragmatica.aether.slice.kvstore.AetherValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.QuorumHeartbeatValue;
import org.pragmatica.aether.slice.kvstore.SliceRowSource;
import org.pragmatica.cluster.node.rabia.RabiaNode;
import org.pragmatica.cluster.state.kvstore.KVCommand;
import org.pragmatica.cluster.state.kvstore.KVStore;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.net.ClusterNetwork;
import org.pragmatica.consensus.rabia.VoterConfiguration;
import org.pragmatica.dht.DHTRebalancer;
import org.pragmatica.dht.DHTTopologyListener;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.utils.Causes;
import org.pragmatica.utility.warning.OperatorWarning;
import org.pragmatica.utility.warning.OperatorWarningCode;
import org.pragmatica.utility.warning.OperatorWarningSink;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;
import static org.pragmatica.lang.io.TimeSpan.timeSpan;

/// #4271 must-fail tests a-e: an armed FSM2 core's committed-heartbeat quorum loss closes a REVERSIBLE serving gate on slice
/// execution instead of driving the terminal QUORUM_LOSS drain. Driven through the production `drainInfrastructure` (which sets
/// the shared admission on a real `InvocationHandler`, the inter-node invoke path) and the production quorum-loss chain.
/// Local and forwarded app HTTP both run `InvocationAdmission.execute` on the same shared admission
/// (`SliceRuntimeAssembly.appHttpServer` builds it with the same `ServingGate.admission` call); an admission refusal
/// answers 503 there (`AppHttpServerLocalRouteFailureStatusTest`).
class ServingGateQuorumLossTest {
    private static final NodeId SELF = new NodeId("node-1");
    private static final NodeId PEER_A = new NodeId("node-2");
    private static final NodeId PEER_B = new NodeId("node-3");
    private static final NodeId REMOTE = new NodeId("caller");
    private static final Set<NodeId> VOTERS = Set.of(SELF, PEER_A, PEER_B);
    private static final Option<VoterConfiguration> WITHOUT_SELF = roster(PEER_A, PEER_B, REMOTE);
    private static final QuorumTimeout TIMEOUT = QuorumTimeout.quorumTimeout(3).unwrap();
    private static final Artifact ARTIFACT = Artifact.artifact("org.example:gated:1.0.0").unwrap();
    private static final MethodName METHOD = MethodName.methodName("handle").unwrap();

    /// a: QuorumTimeout ticks with no majority heartbeat close the armed gate: local and forwarded HTTP execution and an
    /// inter-node invoke are all refused with the gate's own constant, and no execution runs. Red without the gate predicate.
    @Test
    void armedCore_quorumTimeoutTicks_refuseLocalForwardedAndInterNodeExecution() {
        var fixture = Fixture.armed();

        fixture.tick(TIMEOUT.ticks());

        assertThat(fixture.gate.open()).as("QuorumTimeout ticks without a majority heartbeat close the armed gate").isFalse();
        assertThat(fixture.executeLocally()).as("local app HTTP execution is refused by the gate")
                                            .isEqualTo(InvocationAdmission.Error.QUORUM_UNAVAILABLE.result());
        assertThat(fixture.executeForwarded()).as("forwarded app HTTP execution is refused by the gate")
                                              .isEqualTo(InvocationAdmission.Error.QUORUM_UNAVAILABLE.result());
        var reply = fixture.invokeFromPeer();

        assertThat(reply.success()).as("an inter-node invoke is answered with an error reply").isFalse();
        assertThat(new String(reply.payload(), StandardCharsets.UTF_8)).as("the reply names the gate, not a drain")
                                                                     .contains(InvocationAdmission.Error.QUORUM_UNAVAILABLE.message());
        assertThat(fixture.executions.get()).as("no slice execution ran while the gate was closed").isZero();
        fixture.close();
    }

    /// b: the next majority heartbeat reopens the gate: all three paths run, the QUORUM_LOSS intent the detector raised meanwhile
    /// started no drain, and the node did not exit. Red under the latched-closed design (a drain or exit on the closing edge).
    @Test
    void armedCore_nextMajorityHeartbeat_reopensAllThreePaths_withTheDrainStillInactive() {
        var fixture = Fixture.armed();

        fixture.tick(TIMEOUT.ticks());
        fixture.quorumLossIntent();
        fixture.heartbeat(2);

        assertThat(fixture.infrastructure.drainProcedure().state()).as("no drain started on an armed core")
                                                                  .isEqualTo(DrainState.INACTIVE);
        assertThat(fixture.gate.open()).as("the next majority heartbeat reopens the gate").isTrue();
        assertThat(fixture.executeLocally()).as("local app HTTP runs again").isEqualTo(Result.success("ran"));
        assertThat(fixture.executeForwarded()).as("forwarded app HTTP runs again").isEqualTo(Result.success("ran"));
        assertThat(fixture.invokeFromPeer().success()).as("an inter-node invoke runs again").isTrue();
        assertThat(fixture.exits.get()).as("no exit").isZero();
        fixture.close();
    }

    /// c: an operator drain while the gate is closed wins: the next heartbeat reopens the gate, never the drained tracker.
    @Test
    void operatorDrainWhileClosed_thenAHeartbeat_staysRefused() {
        var fixture = Fixture.armed();

        fixture.tick(TIMEOUT.ticks());
        fixture.infrastructure.inFlightTrackerForDrain().setAcceptingNewWork(false);
        fixture.heartbeat(2);

        assertThat(fixture.gate.open()).isTrue();
        assertThat(fixture.executeLocally()).as("the drain's refusal stands after the gate reopens")
                                            .isEqualTo(InvocationAdmission.Error.DRAINING.result());
        assertThat(fixture.invokeFromPeer().success()).isFalse();
        fixture.close();
    }

    /// d: the intent drains everywhere except on an armed core: an FSM2 core that never served, a LEGACY core and a worker (both
    /// leave the gate unbound) drain as before. Red without the latch read at intent time.
    @Test
    void quorumLossIntent_armedCoreDoesNotDrain_neverServedLegacyAndWorkerDrain() {
        var armed = Fixture.armed();

        armed.quorumLossIntent();
        assertThat(armed.infrastructure.drainProcedure().state()).as("armed FSM2 core: the gate is its fence, no drain")
                                                                .isEqualTo(DrainState.INACTIVE);
        armed.close();

        var neverServed = Fixture.bound(monitorOver(activeSide()));

        neverServed.tick(TIMEOUT.ticks());
        neverServed.quorumLossIntent();
        assertThat(neverServed.infrastructure.drainProcedure().state()).as("FSM2 core that never served: drains")
                                                                      .isIn(DrainState.DRAINING, DrainState.EXITED);
        await().atMost(5, TimeUnit.SECONDS).untilAsserted(() -> assertThat(neverServed.exits.get()).isEqualTo(1));
        neverServed.close();

        var legacyOrWorker = Fixture.unbound();

        legacyOrWorker.quorumLossIntent();
        assertThat(legacyOrWorker.infrastructure.drainProcedure().state()).as("LEGACY core or worker (gate unbound): drains")
                                                                         .isIn(DrainState.DRAINING, DrainState.EXITED);
        await().atMost(5, TimeUnit.SECONDS).untilAsserted(() -> assertThat(legacyOrWorker.exits.get()).isEqualTo(1));
        legacyOrWorker.close();
    }

    /// e: an FSM2 core with no committed record never arms, so quorum timeouts never refuse its slices. Red without the latch.
    @Test
    void fsm2CoreWithNoCommittedRecord_quorumTimeoutTicks_slicesExecute() {
        var fixture = Fixture.bound(monitorOver(NodeSide.nodeSide(SELF, RingId.ringId(0))));

        fixture.tick(TIMEOUT.ticks() * 2);

        assertThat(fixture.gate.armed()).isFalse();
        assertThat(fixture.executeLocally()).as("a never-armed core executes").isEqualTo(Result.success("ran"));
        assertThat(fixture.invokeFromPeer().success()).isTrue();
        fixture.close();
    }

    /// CTO addition: every closing edge of the armed gate raises one operator warning naming the node and the action, and every
    /// reopening edge raises its resolved event. Two outages give two pairs; the ticks inside an outage add nothing.
    @Test
    void everyClosingEdge_raisesOneWarning_andEveryReopeningEdge_itsResolvedEvent() {
        var fixture = Fixture.armed();

        fixture.tick(TIMEOUT.ticks() + 2);
        fixture.heartbeat(2);
        fixture.tick(TIMEOUT.ticks() + 2);
        fixture.heartbeat(3);

        await().atMost(5, TimeUnit.SECONDS)
               .untilAsserted(() -> assertThat(fixture.warnings.stream().map(OperatorWarning::code).toList())
                                        .containsExactly(OperatorWarningCode.QUORUM_SERVING_GATE_CLOSED,
                                                         OperatorWarningCode.QUORUM_SERVING_GATE_REOPENED,
                                                         OperatorWarningCode.QUORUM_SERVING_GATE_CLOSED,
                                                         OperatorWarningCode.QUORUM_SERVING_GATE_REOPENED));
        var closed = fixture.warnings.getFirst();

        assertThat(closed.subject()).isEqualTo(SELF.id());
        assertThat(closed.message()).contains(SELF.id())
                                    .contains("no longer a voter stays closed and raises quorum-serving-gate-reopen-blocked")
                                    .doesNotContain("exits")
                                    .contains("resumes after the next majority heartbeat, once a consensus read of its own record");
        fixture.close();
    }

    /// A reopening whose own-record read is refused raises one warning with the reason and the action, and its recovery when the read
    /// is answered. The gate refuses in between although majority heartbeats arrive.
    @Test
    void refusedOwnRecordRead_raisesOneBlockedWarning_andTheAnswerRaisesItsRecovery() {
        var answer = new AtomicReference<Promise<Option<NodePhase>>>(Causes.cause("node is not a voter").promise());
        var monitor = QuorumServingMonitor.quorumServingMonitor(NodeSideHolder.nodeSideHolder(activeSide()), answer::get, Runnable::run);

        monitor.onDelivered(majority(1));
        var fixture = Fixture.bound(monitor);

        fixture.tick(TIMEOUT.ticks());
        for (var slot = 2; slot < 2 + TIMEOUT.ticks() * 2; slot++) {
            fixture.heartbeat(slot);
            fixture.tick(1);
        }
        assertThat(fixture.gate.open()).as("a refused read keeps the gate closed").isFalse();
        answer.set(Promise.success(Option.some(NodePhase.ACTIVE)));
        fixture.tick(1);

        assertThat(fixture.gate.open()).isTrue();
        await().atMost(5, TimeUnit.SECONDS)
               .untilAsserted(() -> assertThat(fixture.warnings.stream().map(OperatorWarning::code).toList())
                                        .containsExactly(OperatorWarningCode.QUORUM_SERVING_GATE_CLOSED,
                                                         OperatorWarningCode.QUORUM_SERVING_GATE_REOPEN_BLOCKED,
                                                         OperatorWarningCode.QUORUM_SERVING_GATE_REOPEN_UNBLOCKED,
                                                         OperatorWarningCode.QUORUM_SERVING_GATE_REOPENED));
        assertThat(fixture.warnings.get(1).subject()).isEqualTo(SELF.id());
        assertThat(fixture.warnings.get(1).message()).contains(SELF.id())
                                                     .contains("node is not a voter")
                                                     .contains("fresh NodeId: a restart under this NodeId is refused with exit code 78");
        fixture.close();
    }

    /// The blocked warning says where the node stands: out of the installed voter roster and which one, the phase of the record it
    /// applied, and since when it refuses. The record stays ACTIVE although the voters left the node behind.
    @Test
    void blockedReopening_ofACoreOutOfTheVoters_namesTheRosterTheRecordPhaseAndSinceWhen() {
        var monitor = QuorumServingMonitor.quorumServingMonitor(NodeSideHolder.nodeSideHolder(activeSide()),
                                                                () -> Causes.cause("node is inactive").promise(),
                                                                Runnable::run);

        monitor.onDelivered(majority(1));
        var fixture = Fixture.bound(monitor);

        fixture.installedVoters = WITHOUT_SELF;
        assertThat(fixture.installedVoters.isPresent()).isTrue();
        var before = Instant.now();

        fixture.tick(TIMEOUT.ticks());
        var after = Instant.now();

        for (var slot = 2; slot < 2 + TIMEOUT.ticks() * 2; slot++) {
            fixture.heartbeat(slot);
            fixture.tick(1);
        }
        await().atMost(5, TimeUnit.SECONDS).until(() -> fixture.warnings.size() == 2);
        var blocked = fixture.warnings.get(1);

        assertThat(blocked.code()).isEqualTo(OperatorWarningCode.QUORUM_SERVING_GATE_REOPEN_BLOCKED);
        assertThat(blocked.message()).contains("out of the installed voter roster (epoch 7)")
                                     .contains("applied record is ACTIVE")
                                     .contains("node is inactive");
        assertThat(refusingSince(blocked.message())).isBetween(before, after);
        fixture.close();
    }

    /// The removal reached the engine's roster before the record: the read answers ACTIVE and majority heartbeats arrive, but the
    /// node is no voter. Its closed gate stays closed, and opens once an installed roster names the node again.
    @Test
    void closedGate_ofACoreOutOfTheInstalledRoster_staysClosed_andOpensOnceItVotesAgain() {
        var fixture = Fixture.armed();

        fixture.installedVoters = WITHOUT_SELF;
        fixture.tick(TIMEOUT.ticks());
        healedFor(fixture, 2, TIMEOUT.ticks() * 2);

        assertThat(fixture.gate.open()).as("a closed gate does not reopen unless the node is a voter then").isFalse();
        assertThat(fixture.executeLocally()).isEqualTo(InvocationAdmission.Error.QUORUM_UNAVAILABLE.result());
        assertThat(fixture.executions.get()).as("no slice execution ran out of the voters").isZero();
        fixture.installedVoters = roster(SELF, PEER_A, PEER_B);
        fixture.tick(1);

        assertThat(fixture.gate.open()).as("a voter again").isTrue();
        assertThat(fixture.executeLocally()).isEqualTo(Result.success("ran"));
        fixture.close();
    }

    /// Without an installed roster the node is not known to vote, so a closed gate stays closed.
    @Test
    void closedGate_withoutAnInstalledRoster_staysClosed() {
        var fixture = Fixture.armed();

        fixture.installedVoters = Option.none();
        fixture.tick(TIMEOUT.ticks());
        healedFor(fixture, 2, 2);

        assertThat(fixture.gate.open()).isFalse();
        fixture.close();
    }

    /// Leaving the roster does not close an open gate: a leaver that never lost the majority serves until its record departs.
    @Test
    void openGate_ofACoreThatLeavesTheRoster_keepsServing() {
        var fixture = Fixture.armed();

        fixture.installedVoters = WITHOUT_SELF;
        healedFor(fixture, 2, TIMEOUT.ticks() * 2);

        assertThat(fixture.gate.open()).isTrue();
        assertThat(fixture.executeLocally()).isEqualTo(Result.success("ran"));
        assertThat(fixture.warnings).isEmpty();
        fixture.close();
    }

    /// The named limit: the removal applies after the gate reopened, so the node serves until its DEPARTED record applies.
    @Test
    void removalAppliedAfterTheReopening_servesUntilTheDepartedRecordApplies() {
        var side = NodeSideHolder.nodeSideHolder(activeSide());
        var fixture = reopenedThenRemoved(side);

        assertThat(fixture.gate.open()).as("the removal alone does not close the gate").isTrue();
        side.onRecord(Effect.RecordUpdate.recordUpdate(SELF, record(NodePhase.DEPARTED, 3)));

        assertThat(fixture.gate.open()).isFalse();
        healedFor(fixture, 4, 2);
        assertThat(fixture.gate.open()).isFalse();
        fixture.close();
    }

    /// The other end of the same limit: the node serves until it loses the heartbeats, and then does not reopen.
    @Test
    void removalAppliedAfterTheReopening_servesUntilTheHeartbeatsAreLost_andDoesNotReopen() {
        var fixture = reopenedThenRemoved(NodeSideHolder.nodeSideHolder(activeSide()));

        assertThat(fixture.gate.open()).as("the removal alone does not close the gate").isTrue();
        fixture.tick(TIMEOUT.ticks());
        assertThat(fixture.gate.open()).isFalse();
        healedFor(fixture, 4, 2);

        assertThat(fixture.gate.open()).isFalse();
        fixture.close();
    }

    /// A joiner that has no roster yet: its gate is open before and after its first majority heartbeat, which needs no roster.
    @Test
    void joinerBeforeItsFirstRoster_serves() {
        assertServesWithoutVoting(Option.none());
    }

    /// An FSM2 core that observes and never votes: its gate never closed, so nothing asks whether it is a voter.
    @Test
    void observerThatNeverVoted_serves() {
        assertServesWithoutVoting(WITHOUT_SELF);
    }

    private static void assertServesWithoutVoting(Option<VoterConfiguration> roster) {
        var fixture = Fixture.bound(monitorOver(activeSide()));

        fixture.installedVoters = roster;
        fixture.tick(TIMEOUT.ticks() + 1);
        assertThat(fixture.gate.armed()).isFalse();
        assertThat(fixture.gate.open()).as("not armed").isTrue();
        healedFor(fixture, 1, TIMEOUT.ticks() * 2);

        assertThat(fixture.gate.armed()).isTrue();
        assertThat(fixture.gate.open()).isTrue();
        assertThat(fixture.executeLocally()).isEqualTo(Result.success("ran"));
        fixture.close();
    }

    /// Closed, reopened as a voter on the heartbeat of slot 2, and then dropped from the roster while heartbeats go on.
    private static Fixture reopenedThenRemoved(NodeSideHolder side) {
        var monitor = QuorumServingMonitor.quorumServingMonitor(side,
                                                                () -> Promise.success(Option.some(NodePhase.ACTIVE)),
                                                                Runnable::run);

        monitor.onDelivered(majority(1));
        var fixture = Fixture.bound(monitor);

        fixture.tick(TIMEOUT.ticks());
        assertThat(fixture.gate.open()).as("precondition: the gate closed").isFalse();
        fixture.heartbeat(2);
        assertThat(fixture.gate.open()).as("precondition: a voter reopens").isTrue();
        fixture.installedVoters = WITHOUT_SELF;
        healedFor(fixture, 3, 1);
        return fixture;
    }

    /// `rounds` majority heartbeats from `slot` on, each followed by one tick.
    private static void healedFor(Fixture fixture, int slot, int rounds) {
        for (var next = slot; next < slot + rounds; next++) {
            fixture.heartbeat(next);
            fixture.tick(1);
        }
    }

    private static Option<VoterConfiguration> roster(NodeId... members) {
        return Option.some(VoterConfiguration.voterConfiguration(7, List.of(members)).unwrap());
    }

    private static Instant refusingSince(String message) {
        var matcher = Pattern.compile("since (\\S+Z)").matcher(message);

        assertThat(matcher.find()).as("the warning says since when: %s", message).isTrue();
        return Instant.parse(matcher.group(1));
    }

    static NodeSide activeSide() {
        return NodeRecordApplier.applyRecord(NodeSide.nodeSide(SELF, RingId.ringId(0)),
                                             Effect.RecordUpdate.recordUpdate(SELF, record(NodePhase.ACTIVE, 2)));
    }

    private static NodeRecord record(NodePhase phase, long epoch) {
        return NodeRecord.nodeRecord(phase, epoch, 1, 0xB1L, RingId.ringId(0), 0, DrainOutcome.NONE, Option.none(), Set.of());
    }

    /// The monitor of a core whose own-record read answers ACTIVE at once, on the stepping thread.
    static QuorumServingMonitor monitorOver(NodeSide side) {
        return QuorumServingMonitor.quorumServingMonitor(NodeSideHolder.nodeSideHolder(side),
                                                         () -> Promise.success(Option.some(NodePhase.ACTIVE)),
                                                         Runnable::run);
    }

    static QuorumHeartbeatValue majority(long slot) {
        return QuorumHeartbeatValue.quorumHeartbeatValue(slot, VOTERS, Set.of(SELF, PEER_A));
    }

    /// The production drain infrastructure and quorum-loss chain over a real invocation handler and one serving gate.
    private static final class Fixture {
        final NodeReportedStateHolder holder = NodeReportedStateHolder.nodeReportedStateHolder(() -> true);
        final AtomicInteger exits = new AtomicInteger();
        final AtomicInteger executions = new AtomicInteger();
        final List<OperatorWarning> warnings = new CopyOnWriteArrayList<>();
        final ClusterNetwork network = Mockito.mock(ClusterNetwork.class);
        final InvocationHandler handler = InvocationHandler.invocationHandler(SELF, network);
        final QuorumLossDetector detector = Mockito.mock(QuorumLossDetector.class);
        final ServingGate gate = ServingGate.servingGate(SELF);
        final Option<QuorumServingMonitor> monitor;
        final DrainAssembly.Infrastructure infrastructure;
        final DrainAssembly.QuorumLossDrain drain;
        final InvocationAdmission httpAdmission;
        int requests;
        volatile Option<VoterConfiguration> installedVoters = roster(SELF, PEER_A, PEER_B);

        private Fixture(Option<QuorumServingMonitor> monitor) {
            this.monitor = monitor;
            monitor.onPresent(bound -> gate.bind(bound, () -> installedVoters, OperatorWarningSink.handingOffTo(warnings::add)));
            when(network.send(any(NodeId.class), any())).thenReturn(Promise.promise());
            handler.registerSlice(ARTIFACT, countingBridge());
            infrastructure = DrainAssembly.drainInfrastructure(infrastructureInputs());
            drain = quorumLossDrain();
            httpAdmission = gate.admission(infrastructure.inFlightTrackerForDrain(), () -> true);
        }

        /// An FSM2 core that served on the majority heartbeat of slot 1: armed.
        static Fixture armed() {
            var monitor = monitorOver(activeSide());

            monitor.onDelivered(majority(1));
            return bound(monitor);
        }

        static Fixture bound(QuorumServingMonitor monitor) {
            return new Fixture(Option.some(monitor));
        }

        static Fixture unbound() {
            return new Fixture(Option.none());
        }

        void tick(int count) {
            monitor.onPresent(bound -> IntStream.range(0, count).forEach(_ -> bound.onTick(TIMEOUT)));
        }

        void heartbeat(long slot) {
            monitor.onPresent(bound -> bound.onDelivered(majority(slot)));
        }

        /// What the detector delivers: the listener `quorumLossDrain` registered, the production chain.
        @SuppressWarnings("unchecked")
        void quorumLossIntent() {
            var listener = (ArgumentCaptor<Consumer<QuorumLossIntent>>) (ArgumentCaptor<?>) ArgumentCaptor.forClass(Consumer.class);

            Mockito.verify(detector).setQuorumLossListener(listener.capture());
            listener.getValue().accept(new QuorumLossIntent(0L, 1, 2));
        }

        /// `AppHttpServer.invokeLocalRouter`: `invocationAdmission.execute(router.handle(...))`.
        Result<String> executeLocally() {
            return httpAdmission.execute(this::run).await();
        }

        /// `AppHttpServer.serveForwarded`: the same `invocationAdmission.execute` on the executing node.
        Result<String> executeForwarded() {
            return httpAdmission.execute(this::run).await();
        }

        private Promise<String> run() {
            executions.incrementAndGet();
            return Promise.success("ran");
        }

        /// An `InvokeRequest` from a peer, answered through `AdmittedSliceBridge.invokeWithReply` on the handler
        /// `drainInfrastructure` set the shared admission on; returns the reply it sends.
        InvokeResponse invokeFromPeer() {
            var correlation = "corr-" + ++requests;

            handler.onInvokeRequest(InvokeRequest.invokeRequest(REMOTE, correlation, "req-" + correlation, ARTIFACT, METHOD, new byte[0], true));
            await().atMost(5, TimeUnit.SECONDS).until(() -> replyTo(correlation).isPresent());
            return replyTo(correlation).unwrap();
        }

        private Option<InvokeResponse> replyTo(String correlation) {
            return Option.from(Mockito.mockingDetails(network)
                                      .getInvocations()
                                      .stream()
                                      .flatMap(call -> call.getArguments().length > 1 && call.getArguments()[1] instanceof InvokeResponse response
                                                       ? Stream.of(response)
                                                       : Stream.<InvokeResponse>empty())
                                      .filter(response -> response.correlationId().equals(correlation))
                                      .findFirst());
        }

        void close() {
            drain.coreAbsenceDetector().stop();
        }

        private SliceBridge countingBridge() {
            return new SliceBridge() {
                @Override
                public Promise<byte[]> invoke(String methodName, byte[] input) {
                    executions.incrementAndGet();
                    return Promise.success("ok".getBytes(StandardCharsets.UTF_8));
                }

                @Override
                public Promise<Unit> start() {
                    return Promise.unitPromise();
                }

                @Override
                public Promise<Unit> stop() {
                    return Promise.unitPromise();
                }

                @Override
                public ClassLoader classLoader() {
                    return ServingGateQuorumLossTest.class.getClassLoader();
                }

                @Override
                public List<String> methodNames() {
                    return List.of(METHOD.name());
                }
            };
        }

        private DrainAssembly.QuorumLossDrain quorumLossDrain() {
            return DrainAssembly.quorumLossDrain(new DrainAssembly.QuorumLossInputs(config(),
                                                                                    clusterNode(),
                                                                                    Mockito.mock(LeaderReconciler.class),
                                                                                    detector,
                                                                                    Mockito.mock(MembershipFsm.class),
                                                                                    Mockito.mock(CoreSwimHealthDetector.class),
                                                                                    () -> false,
                                                                                    Mockito.mock(ClusterSyncCollector.class),
                                                                                    holder,
                                                                                    infrastructure.drainProcedure(),
                                                                                    Mockito.mock(AlertManager.class),
                                                                                    Mockito.mock(DrainCommandRegistry.class),
                                                                                    Mockito.mock(DrainLedgerWriter.class),
                                                                                    OperatorWarningSink.logOnly(),
                                                                                    kvStore(),
                                                                                    Mockito.mock(SliceRowSource.class),
                                                                                    Mockito.mock(ClusterSyncPongSignalFan.class),
                                                                                    gate));
        }

        private DrainAssembly.InfrastructureInputs infrastructureInputs() {
            return new DrainAssembly.InfrastructureInputs(config(),
                                                          kvStore(),
                                                          clusterNode(),
                                                          handler,
                                                          new AtomicReference<BooleanSupplier>(() -> true),
                                                          new AtomicReference<Predicate<NodeId>>(_ -> false),
                                                          Mockito.mock(ClusterSyncCollector.class),
                                                          Mockito.mock(DHTRebalancer.class),
                                                          Mockito.mock(DHTTopologyListener.class),
                                                          holder,
                                                          Map.of(),
                                                          exits::incrementAndGet,
                                                          gate);
        }

        private static AetherNodeConfig config() {
            var config = Mockito.mock(AetherNodeConfig.class);
            var timeouts = Mockito.mock(TimeoutsConfig.class);
            var cluster = Mockito.mock(TimeoutsConfig.ClusterTimeouts.class);

            when(cluster.coreAbsence()).thenReturn(timeSpan(1).hours());
            when(cluster.pingInterval()).thenReturn(timeSpan(1).seconds());
            when(timeouts.cluster()).thenReturn(cluster);
            when(config.self()).thenReturn(SELF);
            when(config.timeouts()).thenReturn(timeouts);
            when(config.workerConfig()).thenReturn(Option.<WorkerConfig>none());
            return config;
        }

        @SuppressWarnings("unchecked")
        private static KVStore<AetherKey, AetherValue> kvStore() {
            return (KVStore<AetherKey, AetherValue>) Mockito.mock(KVStore.class);
        }

        @SuppressWarnings("unchecked")
        private static RabiaNode<KVCommand<AetherKey>> clusterNode() {
            var node = (RabiaNode<KVCommand<AetherKey>>) Mockito.mock(RabiaNode.class);

            when(node.network()).thenReturn(Mockito.mock(ClusterNetwork.class));
            return node;
        }
    }
}
