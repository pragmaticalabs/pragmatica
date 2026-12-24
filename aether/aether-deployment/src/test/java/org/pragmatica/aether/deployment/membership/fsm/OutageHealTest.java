// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.membership.fsm;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Delayed;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import java.util.stream.Collectors;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.pragmatica.aether.deployment.cluster.fsm2.Timing;
import org.pragmatica.aether.deployment.membership.MembershipConfig;
import org.pragmatica.aether.deployment.membership.committed.DrainOutcome;
import org.pragmatica.aether.deployment.membership.committed.Input;
import org.pragmatica.aether.deployment.membership.committed.MembershipState;
import org.pragmatica.aether.deployment.membership.committed.NodePhase;
import org.pragmatica.aether.deployment.membership.committed.NodeRecord;
import org.pragmatica.aether.deployment.membership.committed.RingId;
import org.pragmatica.aether.deployment.membership.committed.SuspicionReportMessage;
import org.pragmatica.aether.deployment.membership.committed.SuspicionTally;
import org.pragmatica.aether.deployment.membership.committed.SuspicionTally.Departure;
import org.pragmatica.aether.deployment.membership.committed.SuspicionTally.Report;
import org.pragmatica.aether.deployment.membership.ntt.QuorumLossDetector;
import org.pragmatica.aether.deployment.wiring.FsmTimers;
import org.pragmatica.aether.deployment.wiring.SuspicionReportSender;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.io.TimeSpan;
import org.pragmatica.statemachine.FsmObserver;
import org.pragmatica.swim.QuorumReport;

import static org.assertj.core.api.Assertions.assertThat;

/// A total outage in which every one of 5 voters held every other dead, then the heal of a majority (A, B, C). The heal must not depart
/// a node that heals with it, on the verdicts left over from the outage; a node that stays cut must still be departed.
///
/// Real parts: 5 membership FSMs, each with its quorum-loss detector and its suspicion report sender, and the tally of the leader A.
/// The test supplies the links, the SWIM verdicts and one manual clock. A departure the tally picks is committed at once.
///
/// E stays cut in every case, so each case also shows that the rule is live in that very run. [#outage()] and [#majorityHeals()] assert,
/// and never assume, that the stale verdicts alone would depart D. The process exit of a node that lost its quorum for the whole split
/// timeout is left out: here every process outlives the outage.
class OutageHealTest {
    private static final NodeId A = NodeId.nodeId("core-a").unwrap();
    private static final NodeId B = NodeId.nodeId("core-b").unwrap();
    private static final NodeId C = NodeId.nodeId("core-c").unwrap();
    private static final NodeId D = NodeId.nodeId("core-d").unwrap();
    private static final NodeId E = NodeId.nodeId("core-e").unwrap();
    private static final List<NodeId> VOTERS = List.of(A, B, C, D, E);
    private static final List<NodeId> MAJORITY = List.of(A, B, C);

    private static final Timing TIMING = Timing.DEFAULT;
    private static final long REPORT = TIMING.suspicionReport();
    private static final long HOLD = TIMING.suspicionHold();
    private static final long EXPIRY_NS = TimeUnit.MILLISECONDS.toNanos(TIMING.suspicionExpiry());
    /// The longest time the hold allows a healing node to clear the verdict on it: SWIM convergence and one rejoin re-offer.
    private static final long CLEARING = Timing.suspicionHoldFloor(REPORT) - TIMING.suspicionExpiry();
    private static final long SWIM_DETECTION = 5_000L;
    private static final long BACKSTOP = MembershipConfig.DEFAULT_SPLIT_TIMEOUT.millis();
    /// The FSM arms its timers on the process-wide scheduler. This keeps them from firing; the test runs their bodies when due here.
    private static final TimeSpan NEVER = TimeSpan.timeSpan(1).hours();
    private static final long BEFORE = 1L;
    private static final long REFUTED = 2L;

    private final ManualClock clock = new ManualClock();
    private final Map<NodeId, Core> cores = VOTERS.stream()
                                                  .collect(Collectors.toMap(Function.identity(), Core::new, (first, _) -> first, LinkedHashMap::new));
    private final Map<NodeId, NodePhase> phases = new LinkedHashMap<>();
    /// What was departed, and when.
    private final Map<NodeId, Long> departedAt = new LinkedHashMap<>();
    private SuspicionTally tally = SuspicionTally.emptyTally();

    @AfterEach
    void close() {
        cores.values().forEach(Core::close);
    }

    /// Failing input: D is still dead and unlinked for the majority when that regains quorum, and clears as late as the hold allows for.
    @Test
    void nodeHealingWithTheMajority_isNotDeparted() {
        formed();
        outage();
        majorityHeals();

        clock.advance(CLEARING);
        assertThat(rawSuspectsOf(A)).as("precondition: D had not cleared until now").contains(D);
        heals(D);
        clock.advance(3 * HOLD);

        assertThat(departedAt).containsOnlyKeys(E);
    }

    /// Failing input: D is linked again just before the hold ends, and its refutation has still not arrived when it has ended.
    @Test
    void nodeRelinkedWhileStillDead_isNotDeparted() {
        formed();
        outage();
        majorityHeals();

        clock.advance(HOLD - 2_000L);
        MAJORITY.forEach(peer -> link(peer, D));
        clock.advance(3 * HOLD);

        assertThat(MAJORITY).as("precondition: D stayed dead for the majority")
                            .allSatisfy(voter -> assertThat(deadOf(voter)).contains(D));
        assertThat(departedAt).containsOnlyKeys(E);
    }

    /// The rule is live: D stays cut, and is departed once the majority has held its quorum for the hold, not before.
    @Test
    void nodeThatStaysCut_isDepartedAfterTheHold() {
        formed();
        outage();
        majorityHeals();
        var healedAt = clock.nowMs;

        clock.advance(HOLD);
        assertThat(departedAt).as("inside the hold").isEmpty();
        clock.advance(3 * REPORT);

        assertThat(departedAt).as("after the hold").containsKey(D);
        assertThat(departedAt.get(D)).isGreaterThan(healedAt + HOLD);
    }

    /// Every voter is linked to every other, has held its quorum for longer than the hold, and names nobody.
    private void formed() {
        VOTERS.forEach(voter -> phases.put(voter, NodePhase.ACTIVE));
        pairsOf(VOTERS).forEach(pair -> link(pair.getFirst(), pair.getLast()));
        cores.values().forEach(Core::start);
        clock.advance(HOLD + 5 * REPORT);

        assertThat(cores.values()).as("precondition: qualified before the outage")
                                  .allSatisfy(core -> assertThat(core.detector.isArmed()).isTrue())
                                  .allSatisfy(core -> assertThat(core.detector.currentReport()).isEqualTo(QuorumReport.HELD));
        assertThat(tally.held()).as("precondition: every voter's reports arrive").containsOnlyKeys(VOTERS);
    }

    /// Every link drops, each voter confirms every other dead, and the outage goes on for two holds.
    private void outage() {
        pairsOf(VOTERS).forEach(pair -> unlink(pair.getFirst(), pair.getLast()));
        clock.advance(SWIM_DETECTION);
        cores.values().forEach(Core::losesEveryPeer);
        clock.advance(BACKSTOP);
        cores.values().forEach(core -> core.fsm.runDequeuedTimerTasks());
        clock.advance(2 * HOLD);

        assertThat(VOTERS).as("precondition: every voter holds the other four dead")
                          .allSatisfy(voter -> assertThat(deadOf(voter)).containsExactlyInAnyOrderElementsOf(othersOf(voter)));
        assertThat(2 * votersNamingD()).as("precondition: a majority names D before the hold is applied").isGreaterThan(VOTERS.size());
        assertThat(cores.values()).as("precondition: no voter has a quorum")
                                  .allSatisfy(core -> assertThat(core.detector.currentReport()).isEqualTo(QuorumReport.LOST));
        assertThat(departedAt).as("during the outage").isEmpty();
    }

    /// A, B and C link up and refute their deaths to each other. D and E are still cut.
    private void majorityHeals() {
        pairsOf(MAJORITY).forEach(pair -> link(pair.getFirst(), pair.getLast()));
        MAJORITY.forEach(voter -> cores.get(voter).seesHealthy(MAJORITY));

        assertThat(MAJORITY).as("precondition: the majority has its quorum back")
                            .allSatisfy(voter -> assertThat(cores.get(voter).detector.currentReport()).isEqualTo(QuorumReport.HELD));
        assertThat(departureOnRawSuspects()).as("precondition: without the hold the tally departs D now")
                                            .isEqualTo(Option.some(unplanned(D)));
    }

    /// `node` links to the majority and re-admits it, so its own quorum report clears first; then the majority re-admits `node`.
    private void heals(NodeId node) {
        MAJORITY.forEach(peer -> link(peer, node));
        cores.get(node).seesHealthy(MAJORITY);
        MAJORITY.forEach(peer -> cores.get(peer).seesHealthy(List.of(node)));

        assertThat(MAJORITY).as("precondition: re-admitted").allSatisfy(voter -> assertThat(deadOf(voter)).doesNotContain(node));
    }

    private void link(NodeId one, NodeId other) {
        cores.get(one).connected(other);
        cores.get(other).connected(one);
    }

    private void unlink(NodeId one, NodeId other) {
        cores.get(one).disconnected(other);
        cores.get(other).disconnected(one);
    }

    private Set<NodeId> deadOf(NodeId voter) {
        return cores.get(voter).dead();
    }

    /// What `voter` would name if it never had to hold a quorum.
    private Set<NodeId> rawSuspectsOf(NodeId voter) {
        var suspects = new HashSet<>(deadOf(voter));

        suspects.removeAll(cores.get(voter).links);

        return suspects;
    }

    private long votersNamingD() {
        return VOTERS.stream().filter(voter -> rawSuspectsOf(voter).contains(D)).count();
    }

    /// The leader's own report is the last one, because it is the one that evaluates the tally.
    private Option<Departure> departureOnRawSuspects() {
        var raw = SuspicionTally.emptyTally();

        for (var voter : List.of(B, C)) {
            raw = arrival(raw, Report.report(voter, 1, rawSuspectsOf(voter))).tally();
        }

        return arrival(raw, Report.report(A, 1, rawSuspectsOf(A))).departure();
    }

    /// The transport: a report reaches the leader over a live link, or on the leader itself.
    private void send(SuspicionReportMessage message) {
        if (message.sender().equals(A) || cores.get(A).links.contains(message.sender())) {
            var arrival = arrival(tally, Report.report(message.sender(), message.seq(), message.suspected()));

            tally = arrival.tally();
            arrival.departure().onPresent(this::commit);
        }
    }

    private void commit(Departure departure) {
        assertThat(departure).isEqualTo(unplanned(departure.node()));
        phases.put(departure.node(), NodePhase.DEPARTED);
        departedAt.put(departure.node(), clock.nowMs);
    }

    private SuspicionTally.Arrival arrival(SuspicionTally held, Report report) {
        return held.arrived(report, A, committed(), clock.nanoTime(), EXPIRY_NS);
    }

    private MembershipState committed() {
        var records = phases.entrySet()
                            .stream()
                            .collect(Collectors.toMap(Map.Entry::getKey, entry -> record(entry.getValue())));

        return MembershipState.membershipState(records, Set.of(), Option.some(A), 1, Map.of(), Map.of(), Map.of(), 0, Map.of(), Set.of());
    }

    private static NodeRecord record(NodePhase phase) {
        return NodeRecord.nodeRecord(phase, 2, 1, 1, RingId.ringId(0), 0, DrainOutcome.NONE, Option.none(), Set.of());
    }

    private static Departure unplanned(NodeId node) {
        return Departure.departure(node, Input.UnplannedDepart.unplannedDepart(node));
    }

    private static List<NodeId> othersOf(NodeId voter) {
        return VOTERS.stream().filter(node -> !node.equals(voter)).toList();
    }

    private static List<List<NodeId>> pairsOf(List<NodeId> nodes) {
        return nodes.stream()
                    .flatMap(one -> nodes.stream().filter(other -> one.compareTo(other) < 0).map(other -> List.of(one, other)))
                    .toList();
    }

    /// One voter, wired as the node wires it: the FSM feeds the detector's count, and both feed the sender.
    private final class Core {
        private final NodeId self;
        private final Set<NodeId> links = new HashSet<>();
        private final MembershipFsm fsm;
        private final QuorumLossDetector detector;
        private final SuspicionReportSender sender;

        private Core(NodeId self) {
            this.self = self;
            fsm = MembershipFsm.membershipFsm(FsmObserver.noop(), () -> clock.nowMs, Long.MAX_VALUE, NEVER, NEVER, NEVER);
            detector = QuorumLossDetector.quorumLossDetector(MembershipConfig.membershipConfig(),
                                                             VOTERS::size,
                                                             () -> fsm.strictCoreObservedVoterCount(self, VOTERS::contains),
                                                             clock::nanoTime,
                                                             (body, delay) -> clock.at(delay.millis(), body));
            sender = SuspicionReportSender.suspicionReportSender(self,
                                                                 SuspicionReportSender.Facts.facts(detector::isArmed,
                                                                                                   detector::currentReport,
                                                                                                   this::dead,
                                                                                                   () -> Set.copyOf(links),
                                                                                                   clock::nanoTime),
                                                                 OutageHealTest.this::send,
                                                                 clock,
                                                                 TIMING,
                                                                 () -> 0L);
            fsm.setMonotonicClock(clock::nanoTime);
            fsm.setQuorumLossReport(peer -> cores.get(peer).detector.reportsQuorumLoss());
            fsm.setSelfQuorumLoss(detector::reportsQuorumLoss);
            fsm.onTransition(_ -> detector.reevaluate());
            fsm.seed(Set.copyOf(VOTERS));
        }

        private void start() {
            othersOf(self).forEach(peer -> fsm.onSwimHealthy(peer, BEFORE));
            detector.reevaluate();
            sender.start();
        }

        private void close() {
            sender.stop();
            detector.stop();
            fsm.close();
        }

        private void connected(NodeId peer) {
            links.add(peer);
            fsm.onPeerConnected(peer);
        }

        private void disconnected(NodeId peer) {
            links.remove(peer);
            fsm.onPeerDisconnected(peer);
        }

        /// Both death planes confirm every peer; the eviction backstop is armed here and its body runs one split timeout later.
        private void losesEveryPeer() {
            othersOf(self).forEach(peer -> fsm.onSwimFaulty(peer, BEFORE));
            othersOf(self).forEach(fsm::onLivenessGone);
        }

        private void seesHealthy(List<NodeId> peers) {
            peers.stream().filter(peer -> !peer.equals(self)).forEach(peer -> fsm.onSwimHealthy(peer, REFUTED));
        }

        private Set<NodeId> dead() {
            return Set.copyOf(fsm.deadMembers().keySet());
        }
    }

    /// Bodies run on the calling thread, in due order and then in the order they were armed, also those armed while time advances.
    private static final class ManualClock implements FsmTimers.TimerService {
        private final List<Timer> timers = new ArrayList<>();
        private long nowMs = 1_000_000L;

        private long nanoTime() {
            return TimeUnit.MILLISECONDS.toNanos(nowMs);
        }

        @Override
        public Runnable schedule(Runnable body, long delayMs) {
            var timer = at(delayMs, body);

            return () -> timer.cancel(false);
        }

        private Timer at(long delayMs, Runnable body) {
            var timer = new Timer(body, nowMs + delayMs);

            timers.add(timer);

            return timer;
        }

        private void advance(long ms) {
            var target = nowMs + ms;

            for (var next = nextDue(target); next.isPresent(); next = nextDue(target)) {
                next.onPresent(this::fire);
            }

            nowMs = target;
        }

        private Option<Timer> nextDue(long target) {
            timers.removeIf(Timer::isDone);

            return Option.from(timers.stream().filter(timer -> timer.dueMs <= target).min(Comparator.comparingLong(timer -> timer.dueMs)));
        }

        private void fire(Timer timer) {
            nowMs = timer.dueMs;
            timer.fired = true;
            timer.body.run();
        }
    }

    private static final class Timer implements ScheduledFuture<Object> {
        private final Runnable body;
        private final long dueMs;
        private boolean cancelled;
        private boolean fired;

        private Timer(Runnable body, long dueMs) {
            this.body = body;
            this.dueMs = dueMs;
        }

        @Override
        public long getDelay(TimeUnit unit) {
            return unit.convert(dueMs, TimeUnit.MILLISECONDS);
        }

        @Override
        public int compareTo(Delayed other) {
            return Long.compare(dueMs, other.getDelay(TimeUnit.MILLISECONDS));
        }

        @Override
        public boolean cancel(boolean mayInterruptIfRunning) {
            cancelled = !fired;

            return cancelled;
        }

        @Override
        public boolean isCancelled() {
            return cancelled;
        }

        @Override
        public boolean isDone() {
            return cancelled || fired;
        }

        @Override
        public Object get() {
            return this;
        }

        @Override
        public Object get(long timeout, TimeUnit unit) {
            return this;
        }
    }
}
