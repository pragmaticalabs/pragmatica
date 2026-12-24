// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.ember;

import java.time.Duration;
import java.util.List;

import org.pragmatica.aether.ember.ServingGateRig.GateLog;
import org.pragmatica.aether.node.AetherNode;
import org.pragmatica.aether.slice.kvstore.AetherKey.NodeDepartureKey;
import org.pragmatica.aether.slice.kvstore.AetherValue.DepartureState;
import org.pragmatica.aether.slice.kvstore.AetherValue.NodeDepartureValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.NodeRecordValue;
import org.pragmatica.aether.slice.kvstore.NodePhase;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.lang.Contract;
import org.pragmatica.lang.Option;
import org.pragmatica.testing.PollUntil;

import org.junit.jupiter.api.AfterEach;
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


/// #4271: a core the majority removed while it was cut off never executes a slice again after its link heals. It applies its own
/// DEPARTED record and exits with [AetherNode#EXIT_IDENTITY_REFUSED].
///
/// The test must not pass because the slice is gone, so the same probe succeeds on that core before the cut, every refusal before the
/// exit carries the gate's own reason, and the gate's edges are read from its log: none reopens it after the cut. The exit can come
/// before the first probe that follows the heal; then the edges carry the claim.
///
/// The leader's departure row commits first (about 6 s after the cut), then the gate closes (about 14 s), then the DEPARTED node record
/// commits (about 23 s). The heal waits for the record, because a core whose link heals before it has not been removed yet. The wait is not
/// asserted: on a build that writes no record for an unplanned departure the heal still comes, and the probe shows whether the core serves.
@PortBudget
class EmberRemovedCoreNeverServesTest {
    private static final int MAJORITY = ServingGateRig.CORES / 2 + 1;
    private static final Duration FORMED_DEADLINE = Duration.ofSeconds(120);
    /// Past AetherNode.COLD_BOOT_CONVERGENCE_WINDOW_MS (75 s), measured from the formed cluster.
    private static final Duration COLD_BOOT_CLEARANCE = Duration.ofSeconds(80);
    /// SWIM detection (about 16 s), the eviction backstop (15 s) and the suspicion hold, with margin for a loaded host.
    private static final Duration REMOVED_DEADLINE = Duration.ofSeconds(150);
    /// The gate closes one quorum timeout (15 s) after the last applied heartbeat, which can be later than the removal.
    private static final Duration CLOSED_DEADLINE = Duration.ofSeconds(60);
    /// The record needs `Dead` at a majority plus the eviction backstop (15 s) and the suspicion hold.
    private static final Duration RECORD_DEADLINE = Duration.ofSeconds(60);
    private static final Duration EXIT_DEADLINE = Duration.ofSeconds(120);

    private final GateLog gateLog = new GateLog();
    private Option<EmberCluster> cluster = none();

    @AfterEach
    void tearDown() {
        cluster.onPresent(ServingGateRig::stopHealed);
        gateLog.close();
    }

    @Test
    @Timeout(660)
    void removedCore_afterHeal_neverServesAgain() {
        var running = formedCluster();
        var target = ServingGateRig.follower(running);
        var id = target.self();
        var survivors = running.allNodes().stream().filter(node -> !node.self()
                                                                        .equals(id)).toList();

        ServingGateRig.registerProbe(target);
        assertThat(probe(target).isSuccess()).as("(a) %s executes the probe slice before the cut", id).isTrue();
        var cutAt = System.currentTimeMillis();

        target.blackhole(true);
        awaitTrue("a majority committed the removal of " + id,
                  REMOVED_DEADLINE,
                  () -> survivors.stream()
                                 .filter(node -> holdsRemoved(node, id))
                                 .count() >= MAJORITY);
        report("removal committed", id, cutAt, survivors);
        awaitTrue("the gate of " + id + " closed", CLOSED_DEADLINE, () -> refusedByGate(probe(target)));
        PollUntil.pollUntil(() -> survivors.stream()
                                           .filter(node -> holdsDepartedRecord(node, id))
                                           .count() >= MAJORITY,
                            met -> met,
                            RECORD_DEADLINE,
                            ServingGateRig.POLL_INTERVAL);
        assertThat(refusedByGate(probe(target))).as("precondition: the gate of %s is closed", id).isTrue();
        assertThat(gateLog.closedAt(id)).as("precondition: the closing edge of %s was recorded", id).isNotEmpty();
        assertThat(running.getNode(id.id()).isPresent()).as("precondition: %s is alive", id).isTrue();
        assertThat(running.exitCodeOf(id.id())).as("precondition: %s has not exited", id).isEqualTo(none());
        assertThat(holdsRemoved(target, id)).as("precondition: %s has not applied its own removal", id).isFalse();
        report("heal", id, cutAt, survivors);
        var healed = System.nanoTime();

        target.blackhole(false);
        var probing = PollUntil.pollUntil(() -> attempt(running, target),
                                          sample -> sample.served() || sample.exited(),
                                          EXIT_DEADLINE,
                                          ServingGateRig.POLL_INTERVAL);
        var last = probing.finalValue();

        System.out.println("removed core " + id
                          + ": ended " + elapsedMs(healed)
                          + " ms after the heal, polls " + probing.polls()
                          + ", last " + last
                          + ", reopened " + gateLog.reopenedAt(id)
                          + ", removed " + gateLog.removedAt(id)
                          + ", record " + option(records(target).get(id)));
        report("end", id, cutAt, survivors);
        assertThat(probing.polls()).as("the probe ran after the heal").isPositive();
        assertThat(last.served()).as("%s never executes a slice after the heal", id).isFalse();
        assertThat(last.refusedOtherwise()).as("(b) every refusal before the exit carries QUORUM_UNAVAILABLE").isFalse();
        assertThat(after(gateLog.reopenedAt(id),
                         cutAt)).as("(c) no edge reopens the gate of %s after the cut",
                                    id)
                  .isEmpty();
        assertThat(gateLog.removedAt(id)).as("%s applied its own DEPARTED record", id).hasSize(1);
        assertThat(last.exited()).as("%s exits within %s", id, EXIT_DEADLINE).isTrue();
        assertThat(running.exitCodeOf(id.id())).as("exit code of %s", id)
                  .isEqualTo(some(AetherNode.EXIT_IDENTITY_REFUSED));
    }

    /// One probe after the heal. `refusedOtherwise` latches a refusal without the gate's reason seen before the exit began.
    private record Attempt(boolean served, boolean refusedOtherwise, boolean exited) {}

    private volatile boolean sawOtherRefusal;

    private Attempt attempt(EmberCluster running, AetherNode target) {
        var outcome = probe(target);
        var exiting = !gateLog.removedAt(target.self()).isEmpty();

        sawOtherRefusal |= !exiting && outcome.isFailure() && !refusedByGate(outcome);

        return new Attempt(outcome.isSuccess(),
                           sawOtherRefusal,
                           running.exitCodeOf(target.self().id()).isPresent());
    }

    private static List<Long> after(List<Long> edges, long momentMs) {
        return edges.stream()
                    .filter(at -> at >= momentMs)
                    .toList();
    }

    /// Which removal each survivor holds, so a run shows whether the heal came before the DEPARTED record or after it.
    @Contract
    private void report(String moment, NodeId subject, long cutAt, List<AetherNode> survivors) {
        System.out.println("removed core " + subject.id()
                          + ": " + moment
                          + " " + (System.currentTimeMillis() - cutAt)
                          + " ms after the cut, gate closed after " + gateLog.closedAt(subject)
                                                                             .stream()
                                                                             .map(at -> at - cutAt)
                                                                             .toList()
                          + " ms, survivors " + survivors.stream().map(node -> removalHeldBy(node, subject)).toList());
    }

    private static String removalHeldBy(AetherNode holder, NodeId subject) {
        return holder.self()
                     .id()
             + " record=" + option(records(holder).get(subject)).map(NodeRecordValue::phase)
             + " row=" + option(holder.kvStore().snapshot().get(NodeDepartureKey.nodeDepartureKey(subject)));
    }

    private static boolean holdsRemoved(AetherNode holder, NodeId subject) {
        return holdsDepartedRecord(holder, subject) || holdsDepartedRow(holder, subject);
    }

    private static boolean holdsDepartedRecord(AetherNode holder, NodeId subject) {
        return option(records(holder).get(subject)).filter(held -> held.phase() == NodePhase.DEPARTED)
                     .isPresent();
    }

    private static boolean holdsDepartedRow(AetherNode holder, NodeId subject) {
        return option(holder.kvStore().snapshot().get(NodeDepartureKey.nodeDepartureKey(subject))).filter(EmberRemovedCoreNeverServesTest::isDeparted)
                     .isPresent();
    }

    private static boolean isDeparted(Object row) {
        return row instanceof NodeDepartureValue departure && departure.state() == DepartureState.DEPARTED;
    }

    private EmberCluster formedCluster() {
        var running = ServingGateRig.startedCluster("srgone");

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
