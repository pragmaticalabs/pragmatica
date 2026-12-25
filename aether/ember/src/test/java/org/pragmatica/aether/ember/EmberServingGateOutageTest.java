// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.ember;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.stream.Collectors;

import org.pragmatica.aether.deployment.cluster.fsm2.Timing;
import org.pragmatica.aether.deployment.membership.ntt.QuorumLossSnapshot;
import org.pragmatica.aether.ember.ServingGateRig.GateLog;
import org.pragmatica.aether.node.AetherNode;
import org.pragmatica.aether.slice.kvstore.NodePhase;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.lang.Contract;
import org.pragmatica.lang.Option;
import org.pragmatica.testing.PollUntil;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import static org.pragmatica.aether.ember.ServingGateRig.CORES;
import static org.pragmatica.aether.ember.ServingGateRig.POLL_INTERVAL;
import static org.pragmatica.aether.ember.ServingGateRig.STOP_BOUND;
import static org.pragmatica.aether.ember.ServingGateRig.awaitTrue;
import static org.pragmatica.aether.ember.ServingGateRig.elapsedMs;
import static org.pragmatica.aether.ember.ServingGateRig.probe;
import static org.pragmatica.aether.ember.ServingGateRig.records;
import static org.pragmatica.aether.ember.ServingGateRig.refusedByGate;
import static org.pragmatica.lang.Option.none;
import static org.pragmatica.lang.Option.some;
import static org.assertj.core.api.Assertions.assertThat;


/// #4271: an outage that removed nobody ends with every core serving again. Two outages: every core cut from every other one for longer than
/// the eviction backstop, and a short cut of a replacement core that holds no node record and therefore has no armed gate.
///
/// Every precondition fails the test when it is not met. A test that skipped would report nothing about the outage it did not produce.
@PortBudget
class EmberServingGateOutageTest {
    private static final Duration FORMED_DEADLINE = Duration.ofSeconds(120);
    /// Past AetherNode.COLD_BOOT_CONVERGENCE_WINDOW_MS (75 s), measured from the formed cluster.
    private static final Duration COLD_BOOT_CLEARANCE = Duration.ofSeconds(80);
    private static final Duration DEAD_DEADLINE = Duration.ofSeconds(120);
    /// Past the 15 s eviction backstop, counted from the moment every core holds every other one Dead.
    private static final Duration BEYOND_BACKSTOP = Duration.ofSeconds(20);
    private static final Duration HOLD = Duration.ofMillis(Timing.DEFAULT.suspicionHold());

    /// Three suspicion holds, plus the time a report counts, so a report sent at the end of the third hold is evaluated inside the window.
    private static final Duration HEAL_WINDOW = HOLD.multipliedBy(3).plusMillis(Timing.DEFAULT.suspicionExpiry());

    private static final Duration REPLACED_DEADLINE = Duration.ofSeconds(180);
    /// The split timeout after which a core without an armed gate drains on quorum loss.
    private static final long SPLIT_TIMEOUT_MS = 15_000L;
    /// Leaves the heal a margin before [#SPLIT_TIMEOUT_MS].
    private static final Duration SHORT_OUTAGE_DEADLINE = Duration.ofSeconds(12);
    private static final Duration SERVING_WINDOW = Duration.ofSeconds(45);

    /// Keeps the samples of every repeated run in one workspace: a sealed log holds only its last part.
    private static final Path HISTORY = Path.of("target", "all-core-outage-history.txt");

    private final GateLog gateLog = new GateLog();
    private Option<EmberCluster> cluster = none();

    @AfterEach
    void tearDown() {
        cluster.onPresent(ServingGateRig::stopHealed);
        gateLog.close();
    }

    @Test
    @Timeout(900)
    void everyCoreCutOff_beyondTheBackstop_departsNobody_andEveryGateReopens() throws IOException {
        var running = formedCluster("sgout");
        var cores = List.copyOf(running.allNodes());

        cores.forEach(ServingGateRig::registerProbe);
        assertThat(cores).as("control: every core executes the probe slice before the outage")
                  .allSatisfy(core -> assertThat(probe(core).isSuccess()).isTrue());
        var cut = System.nanoTime();

        cores.forEach(core -> core.blackhole(true));
        awaitTrue("every core holds every other one Dead",
                  DEAD_DEADLINE,
                  () -> cores.stream()
                             .allMatch(core -> holdsOthersDead(core, cores)));
        pause(BEYOND_BACKSTOP);
        assertThat(cores).as("precondition at the heal: alive, every other core Dead, gate closed")
                  .allSatisfy(core -> assertCutOff(running, core, cores));
        var outageMs = elapsedMs(cut);
        var healed = System.nanoTime();

        cores.forEach(core -> core.blackhole(false));
        var timeline = new ClearingTimeline(cores, healed);
        var clearing = PollUntil.pollUntil(() -> timeline.sampled(departed(cores)),
                                           gone -> !gone.isEmpty() || cores.stream()
                                                                           .allMatch(core -> core.membershipFsm()
                                                                                                 .deadMembers()
                                                                                                 .isEmpty()),
                                           HEAL_WINDOW,
                                           POLL_INTERVAL);
        var clearingMs = elapsedMs(healed);
        var window = PollUntil.pollUntil(() -> departed(cores),
                                         gone -> !gone.isEmpty(),
                                         HEAL_WINDOW.minusMillis(Math.min(clearingMs, HEAL_WINDOW.toMillis() - 1)),
                                         POLL_INTERVAL);

        System.out.println("all-core outage: lasted " + outageMs
                          + " ms, Dead verdicts cleared " + clearingMs
                          + " ms after the heal (hold " + HOLD.toMillis()
                          + " ms), window " + elapsedMs(healed)
                          + " ms, reopened " + cores.stream()
                                                    .map(core -> core.self() + "=" + gateLog.reopenedAt(core.self()))
                                                    .toList());
        System.out.println("all-core outage timeline (ms after the heal): " + timeline.summary());
        Files.writeString(HISTORY, clearingMs + " ms " + timeline.summary() + "\n", StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        System.out.println("all-core outage history: " + Files.readString(HISTORY));
        assertThat(clearing.finalValue()).as("cores with a DEPARTED record while the verdicts cleared").isEmpty();
        assertThat(window.finalValue()).as("cores with a DEPARTED record within three holds of the heal").isEmpty();
        assertThat(clearing.met()).as("every Dead verdict clears after the heal").isTrue();
        assertThat(clearingMs).as("clearing time against the suspicion hold; timeline (ms after the heal): %s", timeline.summary())
                  .isLessThan(HOLD.toMillis());
        assertThat(cores).as("every core serves again").allSatisfy(core -> assertServesAgain(running, core));
    }

    @Test
    @Timeout(900)
    void replacementCoreWithoutRecord_servesAgainAfterHeal() {
        var running = formedCluster("sgrep");
        var originals = running.allNodes().stream().map(AetherNode::self).collect(Collectors.toUnmodifiableSet());
        var victim = ServingGateRig.follower(running).self();

        running.killNode(victim.id(), false).await(STOP_BOUND);
        awaitTrue("a replacement core joined with an armed quorum-loss detector",
                  REPLACED_DEADLINE,
                  () -> replacementOf(running, originals).filter(EmberServingGateOutageTest::isJoined)
                                     .isPresent());
        var replacement = replacementOf(running, originals).unwrap();
        var id = replacement.self();

        ServingGateRig.registerProbe(replacement);
        assertThat(probe(replacement).isSuccess()).as("control: %s executes the probe slice before the outage", id)
                  .isTrue();
        assertNoRecord(running, id);
        var cut = System.nanoTime();

        replacement.blackhole(true);
        var lost = PollUntil.pollUntil(() -> isBelowQuorum(replacement),
                                       below -> below,
                                       SHORT_OUTAGE_DEADLINE,
                                       POLL_INTERVAL);

        replacement.blackhole(false);
        var outageMs = elapsedMs(cut);

        assertThat(lost.met()).as("precondition: %s saw the quorum lost: %s", id, lost).isTrue();
        assertThat(outageMs).as("precondition: the outage is shorter than the split timeout")
                  .isLessThan(SPLIT_TIMEOUT_MS);
        awaitTrue(id + " sees a quorum again", SERVING_WINDOW, () -> !isBelowQuorum(replacement));
        var window = PollUntil.pollUntil(() -> probe(replacement).isSuccess() && running.getNode(id.id())
                                                                                        .isPresent(),
                                         serves -> !serves,
                                         SERVING_WINDOW,
                                         POLL_INTERVAL);

        System.out.println("replacement " + id + ": outage " + outageMs + " ms, window " + window);
        assertThat(window.met()).as("%s serves for the whole window after the heal: %s", id, window).isFalse();
        assertThat(running.exitCodeOf(id.id())).as("%s did not exit", id).isEqualTo(none());
        assertThat(gateLog.closedAt(id)).as("the gate of %s never armed, so it never closed", id).isEmpty();
        assertNoRecord(running, id);
    }

    private static void assertCutOff(EmberCluster running, AetherNode core, List<AetherNode> cores) {
        assertThat(running.getNode(core.self().id()).isPresent()).as("%s is alive", core.self()).isTrue();
        assertThat(running.exitCodeOf(core.self().id())).as("%s has not exited", core.self()).isEqualTo(none());
        assertThat(holdsOthersDead(core, cores)).as("%s holds every other core Dead", core.self()).isTrue();
        assertThat(refusedByGate(probe(core))).as("the gate of %s is closed", core.self()).isTrue();
    }

    private void assertServesAgain(EmberCluster running, AetherNode core) {
        assertThat(running.exitCodeOf(core.self().id())).as("%s did not exit", core.self()).isEqualTo(none());
        assertThat(gateLog.reopenedAt(core.self())).as("the gate of %s reopened", core.self()).isNotEmpty();
        assertThat(probe(core).isSuccess()).as("%s executes the probe slice", core.self()).isTrue();
    }

    private static boolean holdsOthersDead(AetherNode core, List<AetherNode> cores) {
        var dead = core.membershipFsm().deadMembers().keySet();

        return cores.stream()
                    .map(AetherNode::self)
                    .filter(id -> !id.equals(core.self()))
                    .allMatch(dead::contains);
    }

    /// The cores some node holds a DEPARTED record for.
    private static Set<NodeId> departed(List<AetherNode> cores) {
        return cores.stream()
                    .flatMap(core -> records(core).entrySet()
                                            .stream())
                    .filter(entry -> entry.getValue()
                                          .phase() == NodePhase.DEPARTED)
                    .map(entry -> entry.getKey())
                    .collect(Collectors.toUnmodifiableSet());
    }

    private static void assertNoRecord(EmberCluster running, NodeId id) {
        assertThat(running.allNodes()).as("nodes holding a node record for %s", id)
                  .noneMatch(node -> records(node).containsKey(id));
    }

    private static Option<AetherNode> replacementOf(EmberCluster running, Set<NodeId> originals) {
        return Option.from(running.allNodes().stream().filter(node -> !originals.contains(node.self())).findFirst());
    }

    private static boolean isJoined(AetherNode node) {
        return node.leader()
                   .isPresent()
               && node.connectedPeerIds()
                      .size() >= CORES - 1
               && node.quorumLossSnapshot()
                      .filter(QuorumLossSnapshot::armed)
                      .filter(loss -> !loss.belowThreshold())
                      .isPresent();
    }

    private static boolean isBelowQuorum(AetherNode node) {
        return node.quorumLossSnapshot()
                   .map(QuorumLossSnapshot::belowThreshold)
                   .or(false);
    }

    private EmberCluster formedCluster(String prefix) {
        var running = ServingGateRig.startedCluster(prefix);

        cluster = some(running);
        awaitTrue("a leader is elected and every core holds an ACTIVE record for all five on every node",
                  FORMED_DEADLINE,
                  () -> running.currentLeader()
                               .isPresent() && running.allNodes()
                                                      .stream()
                                                      .allMatch(EmberServingGateOutageTest::isFormedAt));
        pause(COLD_BOOT_CLEARANCE);

        return running;
    }

    private static boolean isFormedAt(AetherNode node) {
        var held = records(node);

        return node.connectedPeerIds()
                   .size() == CORES - 1
               && held.size() == CORES
               && held.values()
                      .stream()
                      .allMatch(value -> value.phase() == NodePhase.ACTIVE);
    }

    private static void pause(Duration length) {
        PollUntil.pollUntil(() -> false, met -> met, length, Duration.ofSeconds(1));
    }

    /// Test-only measurement of the heal: per observer, when it regained its quorum and when it dropped each Dead verdict, to the poll interval.
    private static final class ClearingTimeline {
        private final List<AetherNode> cores;
        private final long healed;
        private final Map<String, Long> firstSeenAt = new TreeMap<>();

        private ClearingTimeline(List<AetherNode> cores, long healed) {
            this.cores = cores;
            this.healed = healed;
        }

        private Set<NodeId> sampled(Set<NodeId> departed) {
            cores.forEach(this::sample);

            return departed;
        }

        @Contract
        private void sample(AetherNode core) {
            var dead = core.membershipFsm().deadMembers().keySet();
            var at = elapsedMs(healed);

            if (!isBelowQuorum(core)) {
                firstSeenAt.putIfAbsent(core.self().id() + " quorum", at);
            }

            cores.stream()
                 .map(AetherNode::self)
                 .filter(id -> !id.equals(core.self()) && !dead.contains(id))
                 .forEach(id -> firstSeenAt.putIfAbsent(core.self().id() + " clears " + id.id(), at));
        }

        private String summary() {
            return firstSeenAt.toString();
        }
    }
}
