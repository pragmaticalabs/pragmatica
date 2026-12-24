// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.ember;

import java.time.Duration;
import java.util.List;
import java.util.Set;

import org.pragmatica.aether.ember.ServingGateRig.GateLog;
import org.pragmatica.aether.node.AetherNode;
import org.pragmatica.aether.slice.kvstore.AetherValue.NodeRecordValue;
import org.pragmatica.aether.slice.kvstore.NodePhase;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.lang.Contract;
import org.pragmatica.lang.Option;
import org.pragmatica.testing.PollUntil;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import static org.pragmatica.aether.ember.ServingGateRig.awaitTrue;
import static org.pragmatica.aether.ember.ServingGateRig.elapsedMs;
import static org.pragmatica.aether.ember.ServingGateRig.probe;
import static org.pragmatica.aether.ember.ServingGateRig.records;
import static org.pragmatica.aether.ember.ServingGateRig.refusedByGate;
import static org.pragmatica.lang.Option.none;
import static org.pragmatica.lang.Option.option;
import static org.pragmatica.lang.Option.some;
import static org.assertj.core.api.Assertions.assertThat;


/// #4271: a core that lost the majority does not serve after its link heals until it is a consensus voter again.
///
/// The majority takes a cut-off core out of the voters before that core's gate closes (about 14 s after the cut), and commits its DEPARTED
/// node record later (about 23 s). The first test heals in between: the core hears the majority again, is no voter, and nothing told it
/// that it was removed. A gate that reopens on a heartbeat alone serves there within a second.
///
/// The test must not pass because the slice is gone, so the same probe succeeds on that core before the cut, every refusal carries the
/// gate's own reason, and the gate's edges are read from its log.
@PortBudget
class EmberRemovedCoreNeverServesTest {
    private static final int MAJORITY = ServingGateRig.CORES / 2 + 1;
    private static final Duration FORMED_DEADLINE = Duration.ofSeconds(120);
    /// Past AetherNode.COLD_BOOT_CONVERGENCE_WINDOW_MS (75 s), measured from the formed cluster.
    private static final Duration COLD_BOOT_CLEARANCE = Duration.ofSeconds(80);
    /// The gate closes one quorum timeout (15 s) after the last applied heartbeat.
    private static final Duration CLOSED_DEADLINE = Duration.ofSeconds(60);
    /// The roster change commits before the gate closes; this only bridges a loaded host.
    private static final Duration ROSTER_DEADLINE = Duration.ofSeconds(8);
    /// The record needs `Dead` at a majority plus the eviction backstop (15 s) and the suspicion hold.
    private static final Duration RECORD_DEADLINE = Duration.ofSeconds(60);
    /// Past the blocked-reopening warning, which came 19 s after the heal.
    private static final Duration HEALED_WINDOW = Duration.ofSeconds(60);
    private static final Duration EXIT_DEADLINE = Duration.ofSeconds(120);
    private static final Duration RESTART_WINDOW = Duration.ofSeconds(150);

    private final GateLog gateLog = new GateLog();
    private Option<EmberCluster> cluster = none();

    @AfterEach
    void tearDown() {
        cluster.onPresent(ServingGateRig::stopHealed);
        gateLog.close();
    }

    @Test
    @Timeout(660)
    void cutOffCore_outOfTheVoters_doesNotServeAfterTheHeal() {
        var cut = cutUntilTheGateCloses(formedCluster());

        awaitTrue("a majority holds a voter roster without " + cut.id(),
                  ROSTER_DEADLINE,
                  () -> cut.survivorsWithoutItAsVoter() >= MAJORITY);
        var last = healAndProbe(cut, HEALED_WINDOW);

        assertNothingServed(cut, last);
        assertThat(cut.survivorsWithoutItAsVoter()).as("%s is still no voter at the end of the window",
                                                       cut.id())
                  .isGreaterThanOrEqualTo(MAJORITY);
    }

    @Test
    @Timeout(660)
    void stuckCore_restartedUnderItsNodeId_isObserved() {
        var cut = cutUntilTheGateCloses(formedCluster());
        var last = healAndProbe(cut, HEALED_WINDOW);

        assertNothingServed(cut, last);
        assertThat(last.exited()).as("precondition: %s is stuck, not gone", cut.id()).isFalse();
        cut.running().killNode(cut.id().id()).await(ServingGateRig.STOP_BOUND).unwrap();
        cut.running().relaunchNode(cut.id().id(),
                                   true).await(ServingGateRig.STOP_BOUND).unwrap();
        var restartedAt = System.nanoTime();
        var restarted = cut.running().getNode(cut.id().id()).unwrap();

        ServingGateRig.registerProbe(restarted);
        var after = CutCore.cutCore(cut.running(), restarted, cut.survivors(), cut.cutAt());
        var probing = PollUntil.pollUntil(() -> attempt(after),
                                          sample -> sample.exited() || sample.served(),
                                          RESTART_WINDOW,
                                          ServingGateRig.POLL_INTERVAL);

        System.out.println("restarted core: ended " + elapsedMs(restartedAt)
                          + " ms after the restart, last " + probing.finalValue()
                          + ", exit code " + cut.running().exitCodeOf(cut.id().id()));
        report("restart end", after);
    }

    /// The exit is not reached in every run: a core healed after its record committed learns the record only when it counts a majority of
    /// its old voters again.
    @Disabled("#4502: a core healed after its DEPARTED record committed does not always learn the record and exit")
    @Test
    @Timeout(660)
    void removedCore_healedAfterItsRecordCommitted_exits() {
        var cut = cutUntilTheGateCloses(formedCluster());

        awaitTrue("a majority holds the DEPARTED record of " + cut.id(),
                  RECORD_DEADLINE,
                  () -> cut.survivors()
                           .stream()
                           .filter(node -> holdsDepartedRecord(node,
                                                               cut.id()))
                           .count() >= MAJORITY);
        var last = healAndProbe(cut, EXIT_DEADLINE);

        assertNothingServed(cut, last);
        assertThat(gateLog.removedAt(cut.id())).as("%s applied its own DEPARTED record", cut.id()).hasSize(1);
        assertThat(last.exited()).as("%s exits within %s", cut.id(), EXIT_DEADLINE).isTrue();
        assertThat(cut.running().exitCodeOf(cut.id().id())).as("exit code of %s",
                                                               cut.id())
                  .isEqualTo(some(AetherNode.EXIT_IDENTITY_REFUSED));
    }

    /// One core cut off from its cluster, and the cores that stayed together.
    private record CutCore(EmberCluster running, AetherNode target, List<AetherNode> survivors, long cutAt) {
        static CutCore cutCore(EmberCluster running, AetherNode target, List<AetherNode> survivors, long cutAt) {
            return new CutCore(running, target, survivors, cutAt);
        }

        NodeId id() {
            return target.self();
        }

        long survivorsWithoutItAsVoter() {
            return survivors.stream()
                            .filter(node -> !votersOf(node).contains(id()))
                            .count();
        }
    }

    private CutCore cutUntilTheGateCloses(EmberCluster running) {
        var target = ServingGateRig.follower(running);
        var id = target.self();
        var survivors = running.allNodes().stream().filter(node -> !node.self()
                                                                        .equals(id)).toList();

        ServingGateRig.registerProbe(target);
        assertThat(probe(target).isSuccess()).as("(a) %s executes the probe slice before the cut", id).isTrue();
        var cut = CutCore.cutCore(running, target, survivors, System.currentTimeMillis());

        target.blackhole(true);
        awaitTrue("the gate of " + id + " closed", CLOSED_DEADLINE, () -> refusedByGate(probe(target)));
        assertThat(gateLog.closedAt(id)).as("precondition: the closing edge of %s was recorded", id).isNotEmpty();
        assertThat(running.exitCodeOf(id.id())).as("precondition: %s has not exited", id).isEqualTo(none());
        report("gate closed", cut);

        return cut;
    }

    private Attempt healAndProbe(CutCore cut, Duration window) {
        report("heal", cut);
        var healed = System.nanoTime();

        cut.target().blackhole(false);
        var probing = PollUntil.pollUntil(() -> attempt(cut),
                                          sample -> sample.served() || sample.exited(),
                                          window,
                                          ServingGateRig.POLL_INTERVAL);

        System.out.println("cut-off core " + cut.id().id()
                          + ": ended " + elapsedMs(healed)
                          + " ms after the heal, polls " + probing.polls()
                          + ", last " + probing.finalValue()
                          + ", reopened " + gateLog.reopenedAt(cut.id())
                          + ", removed " + gateLog.removedAt(cut.id())
                          + ", own record " + phaseHeldBy(cut.target(), cut.id()));
        report("end", cut);
        assertThat(probing.polls()).as("the probe ran after the heal").isPositive();

        return probing.finalValue();
    }

    private void assertNothingServed(CutCore cut, Attempt last) {
        assertThat(last.served()).as("%s executes no slice after the heal", cut.id()).isFalse();
        assertThat(last.refusedOtherwise()).as("(b) every refusal before an exit carries QUORUM_UNAVAILABLE").isFalse();
        assertThat(after(gateLog.reopenedAt(cut.id()),
                         cut.cutAt())).as("(c) no edge reopens the gate of %s after the cut",
                                          cut.id())
                  .isEmpty();
    }

    /// One probe after the heal. `refusedOtherwise` latches a refusal without the gate's reason seen before the exit began.
    private record Attempt(boolean served, boolean refusedOtherwise, boolean exited) {
        static Attempt attempt(boolean served, boolean refusedOtherwise, boolean exited) {
            return new Attempt(served, refusedOtherwise, exited);
        }
    }

    private volatile boolean sawOtherRefusal;

    private Attempt attempt(CutCore cut) {
        var outcome = probe(cut.target());
        var exiting = !gateLog.removedAt(cut.id()).isEmpty();

        sawOtherRefusal |= !exiting && outcome.isFailure() && !refusedByGate(outcome);

        return Attempt.attempt(outcome.isSuccess(),
                               sawOtherRefusal,
                               cut.running().exitCodeOf(cut.id().id()).isPresent());
    }

    private static List<Long> after(List<Long> edges, long momentMs) {
        return edges.stream()
                    .filter(at -> at >= momentMs)
                    .toList();
    }

    /// What each survivor holds about the cut-off core, so a run shows whether the heal came before its DEPARTED record.
    @Contract
    private void report(String moment, CutCore cut) {
        System.out.println("cut-off core " + cut.id().id()
                          + ": " + moment
                          + " " + (System.currentTimeMillis() - cut.cutAt())
                          + " ms after the cut, gate closed after " + gateLog.closedAt(cut.id())
                                                                             .stream()
                                                                             .map(at -> at - cut.cutAt())
                                                                             .toList()
                          + " ms, survivors " + cut.survivors().stream().map(node -> heldBy(node, cut.id())).toList());
    }

    private static String heldBy(AetherNode holder, NodeId subject) {
        return holder.self()
                     .id()
             + " record=" + phaseHeldBy(holder, subject)
             + " voter=" + votersOf(holder).contains(subject);
    }

    private static Option<NodePhase> phaseHeldBy(AetherNode holder, NodeId subject) {
        return option(records(holder).get(subject)).map(NodeRecordValue::phase);
    }

    private static Set<NodeId> votersOf(AetherNode node) {
        return EmberAmnesiacRestartTest.runtime(node)
                                       .voterConfiguration()
                                       .map(configuration -> Set.copyOf(configuration.members()))
                                       .or(Set.of());
    }

    private static boolean holdsDepartedRecord(AetherNode holder, NodeId subject) {
        return phaseHeldBy(holder, subject).filter(phase -> phase == NodePhase.DEPARTED)
                          .isPresent();
    }

    private EmberCluster formedCluster() {
        var running = ServingGateRig.startedCluster("srcut");

        cluster = some(running);
        awaitTrue("a leader is elected and every core connected",
                  FORMED_DEADLINE,
                  () -> running.currentLeader()
                               .isPresent() && running.allNodes()
                                                      .stream()
                                                      .allMatch(node -> node.connectedPeerIds()
                                                                            .size() == ServingGateRig.CORES - 1));
        PollUntil.pollUntil(() -> false, met -> met, COLD_BOOT_CLEARANCE, Duration.ofSeconds(1));

        return running;
    }
}
