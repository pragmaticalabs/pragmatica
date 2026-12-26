// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.node.assembly;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

import org.pragmatica.aether.deployment.cluster.ClusterTopologyManager;
import org.pragmatica.aether.deployment.cluster.DrainReason;
import org.pragmatica.aether.deployment.membership.fsm.MembershipFsm;
import org.pragmatica.aether.environment.AutoHealConfig;
import org.pragmatica.aether.metrics.DrainCommandRegistry;
import org.pragmatica.aether.slice.kvstore.DrainLedgerTransitions.EndKind;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.drain.AcceptId;
import org.pragmatica.consensus.drain.OpenDrain;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.io.TimeSpan;
import org.pragmatica.statemachine.FsmObserver;
import org.pragmatica.swim.SwimObservation;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import static org.pragmatica.aether.node.assembly.LedgerIssuerHarness.A;
import static org.pragmatica.aether.node.assembly.LedgerIssuerHarness.B;
import static org.pragmatica.aether.node.assembly.LedgerIssuerHarness.BOUND;
import static org.pragmatica.aether.node.assembly.LedgerIssuerHarness.C;
import static org.pragmatica.aether.node.assembly.LedgerIssuerHarness.LEADER;
import static org.pragmatica.aether.node.assembly.LedgerIssuerHarness.queueTargets;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;


/// The commanded head of the drain queue whose membership holds it as MEMBER, so no DEPARTING timer bounds its drain (#4457): the head a new
/// leader inherits, and a queued entry whose request was withdrawn before it became the head. Each test asks whether the next entry can be
/// commanded while the acknowledged head may still answer and push.
class DrainQueueUntimedHeadTest {
    private static final long TOKEN = 7L;
    /// Not a voter, so the quorum budget of this three-core fixture admits its drain beside A's.
    private static final NodeId W = NodeId.nodeId("worker-1").unwrap();
    /// Cannot fire during a test.
    private static final TimeSpan NEVER = TimeSpan.timeSpan(10).minutes();
    private static final TimeSpan DEPARTURE_TIMEOUT = TimeSpan.timeSpan(100).millis();
    private static final TimeSpan DRAIN_GRACE = TimeSpan.timeSpan(200).millis();

    private final LedgerIssuerHarness h = new LedgerIssuerHarness(MembershipFsm.membershipFsm(FsmObserver.noop(),
                                                                                              System::currentTimeMillis,
                                                                                              Long.MAX_VALUE,
                                                                                              NEVER,
                                                                                              DEPARTURE_TIMEOUT,
                                                                                              DRAIN_GRACE,
                                                                                              NEVER));
    /// The nodes whose reap the manager began ([#drainedByTheManager]).
    private final Set<NodeId> reapAsked = ConcurrentHashMap.newKeySet();
    private ClusterTopologyManager manager;

    @AfterEach
    void tearDown() {
        Option.option(manager).onPresent(ClusterTopologyManager::deactivate);
    }

    /// The new leader's state machine never saw the request. No timer ends the head, so the next entry waits for death evidence, without a bound.
    @Test
    void newLeader_acknowledgedHead_keepsTheNextDrainQueued_untilDeathEvidence() {
        var registry = DrainCommandRegistry.drainCommandRegistry();

        registry.bindSubject(DrainAssembly.drainSubject(h.fsm));
        var writer = DrainLedgerWriter.drainLedgerWriter(h::ledger,
                                                         () -> Option.some(LEADER),
                                                         h.applier(),
                                                         h.tokens,
                                                         registry,
                                                         h.membership());

        List.of(A, B).forEach(this::joinedCore);
        accepted(A);
        accepted(B);
        h.fsm.onTransition(edge -> DrainAssembly.clearOperatorDrainOnDeath(writer, edge));
        writer.rederiveGone(writer.beginTenure(), Map::of);
        assertThat(registry.drainTargets()).as("instrument: the new leader commands the inherited head")
                  .containsExactly(A);
        acknowledged(A);
        pastEveryTimer();
        assertThat(h.fsm.memberStates()).as("no DEPARTING timer on the new leader").containsEntry(A, "Member");
        assertThat(registry.drainTargets()).as("A may still push: B is not commanded").containsExactly(A);
        dead(A);
        await().atMost(BOUND.millis(),
                       TimeUnit.MILLISECONDS)
             .untilAsserted(() -> assertThat(registry.drainTargets()).containsExactly(B));
    }

    /// B is an operator's: nothing but its death ends its entry.
    @Test
    void withdrawnThenCommandedHead_keepsTheNextDrainQueued_untilDeathEvidence() {
        List.of(A, B, C).forEach(this::joinedCore);
        accepted(A);
        accepted(B);
        accepted(C);
        withdrawnThenCommandedAndAcknowledged(B);
        pastEveryTimer();
        assertThat(h.fsm.memberStates()).as("no DEPARTING timer on B").containsEntry(B, "Member");
        assertThat(h.registry.drainTargets()).as("B may still push: C is not commanded").containsExactly(B);
        dead(B);
        awaitOnlyCommanded(C);
    }

    /// The manager's expiry ends the entry, which commands the next drain. Its time counts from the command: W waited behind A for longer than the whole
    /// grace, and still gets all of it.
    @Test
    void managersHead_requestedLongBeforeItsCommand_keepsItsWholeGraceFromTheCommand() {
        managersDrainQueuedBehindA(TimeSpan.timeSpan(500).millis());
        pastEveryTimer();
        assertThat(queueTargets(h.ledger())).as("no time runs against W before its command").isEqualTo(List.of(A, W, C));
        assertThat(reapAsked).as("nor against its machine").isEmpty();
        assertThat(millisFromTheDeathOfAToTheCommandOfC()).as("W may still push for its whole grace").isGreaterThanOrEqualTo(500L);
        assertThat(reapAsked).as("the expiry reaps the machine of W").contains(W);
        assertThat(h.fsm.memberStates()).as("instrument: no death evidence for W").containsEntry(W, "Member");
    }

    /// The provisioning timeout is an operator's setting and may be shorter than the time a node may drain.
    @Test
    void managersHead_provisioningTimeoutShorterThanTheDrain_keepsTheNextDrainQueuedForTheDrainGraceAndItsMargin() {
        managersDrainQueuedBehindA(TimeSpan.timeSpan(20).millis());
        assertThat(millisFromTheDeathOfAToTheCommandOfC()).as("W may still push: C is not commanded")
                  .isGreaterThanOrEqualTo(DRAIN_GRACE.plus(DEPARTURE_TIMEOUT).millis());
    }

    /// The next leader does not know when the command was given, so it gives the inherited head the full time again.
    @Test
    void newLeader_managersHead_startsTheFullGraceAgain() {
        var grace = TimeSpan.timeSpan(1500).millis();

        List.of(A, C).forEach(this::joinedCore);
        joined(W, "worker");
        manager = managerOver(h.writer(), grace);
        drainedByTheManager();
        accepted(C);
        pause(TimeSpan.timeSpan(750).millis());
        manager.deactivate();
        assertThat(queueTargets(h.ledger())).as("instrument: the entry of W outlives its leader").isEqualTo(List.of(W, C));
        var start = System.nanoTime();

        manager = managerOver(writerOverTheSameLedger(), grace);
        awaitQueue(List.of(C));
        assertThat(millisSince(start)).as("the full grace, not what the first leader left of it").isGreaterThanOrEqualTo(grace.millis());
    }

    /// W dies in the queue. Its attempt ends at its death, its machine is reaped then and not by a timer (the grace here is ten minutes), and a later
    /// drain of the same id is an attempt of its own.
    @Test
    void queuedManagersDrain_nodeDiesWhileWaiting_endsItsAttemptAtTheDeath() {
        managersDrainQueuedBehindA(NEVER);
        dead(W);
        awaitQueue(List.of(A, C));
        await().atMost(BOUND.millis(),
                       TimeUnit.MILLISECONDS)
             .untilAsserted(() -> assertThat(reapAsked).as("the machine of W is reaped at the death").contains(W));
        h.fsm.onSwimHealthy(W, 5L);
        h.labelled(W, "worker");
        assertThat(h.fsm.memberStates()).as("instrument: W is back").doesNotContainEntry(W, "Dead");
        drainedByTheManager();
        assertThat(queueTargets(h.ledger())).as("the later drain opened its own entry").isEqualTo(List.of(A, C, W));
    }

    /// The entry of W is cleared in the queue. Its attempt ends, nothing is reaped, and a later drain of W is an attempt of its own.
    @Test
    void queuedManagersDrain_clearedWhileWaiting_endsItsAttemptAndReapsNothing() {
        managersDrainQueuedBehindA(TimeSpan.timeSpan(500).millis());
        assertThat(h.writer()
                    .end(W, EndKind.CLEARED, openAttemptOf(W), h.writer().lifeOf(W))
                    .await(BOUND)
                    .isSuccess()).as("instrument: the clear committed").isTrue();
        assertThat(queueTargets(h.ledger())).as("instrument: W left the queue").isEqualTo(List.of(A, C));
        pastEveryTimer();
        assertThat(reapAsked).as("a cancelled drain reaps nothing").isEmpty();
        drainedByTheManager();
        assertThat(queueTargets(h.ledger())).as("the later drain opened its own entry").isEqualTo(List.of(A, C, W));
    }

    /// The queue is [A, W, C]: A and C are an operator's, W is the manager's, requested through the real manager, and nothing is commanded but A.
    private void managersDrainQueuedBehindA(TimeSpan provisioningTimeout) {
        List.of(A, C).forEach(this::joinedCore);
        joined(W, "worker");
        h.fsm.onTransition(edge -> DrainAssembly.clearOperatorDrainOnDeath(h.writer(), edge));
        manager = managerOver(h.writer(), provisioningTimeout);
        accepted(A);
        drainedByTheManager();
        accepted(C);
        assertThat(queueTargets(h.ledger())).as("instrument: the queue").isEqualTo(List.of(A, W, C));
    }

    /// The manager asks for the refusal once when it is asked for the drain and once when it reaps, so what is recorded after this is the reap's.
    private void drainedByTheManager() {
        assertThat(manager.drainNode(W, DrainReason.OPERATOR_COMMAND)
                          .await(BOUND)
                          .isSuccess()).as("instrument: the manager's drain of W is accepted").isTrue();
        reapAsked.clear();
    }

    /// The attempt that opened the entry of `node`: a clear ends an entry only for the attempt it names.
    private AcceptId openAttemptOf(NodeId node) {
        return h.ledger()
                .flatMap(ledger -> Option.from(ledger.queue().stream().filter(entry -> entry.target().equals(node)).findFirst()))
                .map(OpenDrain::acceptId)
                .unwrap();
    }

    private ClusterTopologyManager managerOver(DrainLedgerWriter writer, TimeSpan provisioningTimeout) {
        var built = DrainLeaderChangeRedsTest.manager(AutoHealConfig.DEFAULT.withProvisioningTimeout(provisioningTimeout),
                                                      h.topologyDrainsOver(writer),
                                                      h.fsm::onDrainRequested);

        built.setRetirementRefusal(this::neverRefused);
        built.setDrainLedgerReader(h::ledger);
        built.activate();

        return built;
    }

    private Option<String> neverRefused(NodeId node) {
        reapAsked.add(node);

        return Option.none();
    }

    private DrainLedgerWriter writerOverTheSameLedger() {
        return DrainLedgerWriter.drainLedgerWriter(h::ledger,
                                                   () -> Option.some(LEADER),
                                                   h.applier(),
                                                   h.tokens,
                                                   h.registry,
                                                   h.membership());
    }

    /// The clock starts before the death of A, which commands W, so the answer is never less than the time W was given.
    private long millisFromTheDeathOfAToTheCommandOfC() {
        var start = System.nanoTime();

        dead(A);
        awaitOnlyCommanded(C);

        return millisSince(start);
    }

    private static long millisSince(long start) {
        return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
    }

    private void awaitQueue(List<NodeId> targets) {
        await().pollInterval(10,
                             TimeUnit.MILLISECONDS)
             .atMost(BOUND.millis(),
                     TimeUnit.MILLISECONDS)
             .untilAsserted(() -> assertThat(queueTargets(h.ledger())).isEqualTo(targets));
    }

    /// The queue is [A, queued, C]. The test tells membership of `queued` itself while A is the head (production tells it only at the command), and
    /// that is withdrawn; then A dies, `queued` becomes the head and acknowledges.
    private void withdrawnThenCommandedAndAcknowledged(NodeId queued) {
        assertThat(queueTargets(h.ledger())).as("instrument: the queue").isEqualTo(List.of(A, queued, C));
        h.fsm.onTransition(edge -> DrainAssembly.clearOperatorDrainOnDeath(h.writer(), edge));
        h.fsm.onDrainRequested(queued);
        assertThat(h.fsm.memberStates()).as("instrument: the queued drain requested").containsEntry(queued, "Departing");
        await().atMost(BOUND.millis(),
                       TimeUnit.MILLISECONDS)
             .untilAsserted(() -> assertThat(h.fsm.memberStates()).as("instrument: the queued drain withdrawn")
                                            .containsEntry(queued, "Member"));
        assertThat(h.registry.drainTargets()).as("instrument: A is still the head").containsExactly(A);
        dead(A);
        awaitOnlyCommanded(queued);
        acknowledged(queued);
    }

    private void acknowledged(NodeId node) {
        DrainAssembly.drainReportListener(h.fsm,
                                          _ -> {},
                                          _ -> {}).accept(node);
    }

    /// SWIM's death pair, through the production route.
    private void dead(NodeId node) {
        MembershipAssembly.routeSwimEdgeToMembershipFsm(new SwimObservation.FaultyObserved(node, 1L), h.fsm);
        MembershipAssembly.routeSwimEdgeToMembershipFsm(new SwimObservation.DepartedObserved(node, 1L), h.fsm);
        assertThat(h.fsm.memberStates()).as("instrument: death evidence").containsEntry(node, "Dead");
    }

    private void awaitOnlyCommanded(NodeId node) {
        await().pollInterval(10,
                             TimeUnit.MILLISECONDS)
             .atMost(BOUND.millis(),
                     TimeUnit.MILLISECONDS)
             .untilAsserted(() -> assertThat(h.registry.drainTargets()).containsExactly(node));
    }

    private static void pastEveryTimer() {
        pause(TimeSpan.timeSpan(DRAIN_GRACE.plus(DEPARTURE_TIMEOUT).millis() * 4).millis());
    }

    private static void pause(TimeSpan time) {
        await().pollDelay(time.millis(),
                          TimeUnit.MILLISECONDS)
             .atMost(BOUND.millis(),
                     TimeUnit.MILLISECONDS)
             .until(() -> true);
    }

    private void accepted(NodeId node) {
        assertThat(h.operatorAccept(node).await(BOUND).isSuccess()).as("instrument: ACCEPT of %s", node).isTrue();
    }

    private void joinedCore(NodeId node) {
        joined(node, "core");
    }

    private void joined(NodeId node, String role) {
        h.admitted(node, TOKEN);
        h.labelled(node, role);
    }
}
