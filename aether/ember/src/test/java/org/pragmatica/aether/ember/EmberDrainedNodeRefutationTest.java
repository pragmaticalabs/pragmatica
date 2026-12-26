// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.ember;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BooleanSupplier;
import java.util.stream.Collectors;

import org.pragmatica.aether.deployment.drain.InFlightRequestTracker;
import org.pragmatica.aether.deployment.membership.ntt.DrainProcedure;
import org.pragmatica.aether.deployment.membership.ntt.DrainProcedure.DrainState;
import org.pragmatica.aether.metrics.NodeReportedState;
import org.pragmatica.aether.node.AetherNode;
import org.pragmatica.aether.slice.kvstore.AetherKey.NodeRecordKey;
import org.pragmatica.aether.slice.kvstore.AetherValue.NodeRecordValue;
import org.pragmatica.aether.slice.kvstore.NodePhase;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.io.TimeSpan;
import org.pragmatica.swim.SwimMember;
import org.pragmatica.swim.SwimMember.MemberState;
import org.pragmatica.swim.SwimProtocol;
import org.pragmatica.testing.PollUntil;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import static org.pragmatica.aether.ember.EmberCluster.emberCluster;
import static org.pragmatica.lang.Option.none;
import static org.pragmatica.lang.Option.option;
import static org.pragmatica.lang.Option.some;
import static org.assertj.core.api.Assertions.assertThat;


/// A core that is draining still runs, so it answers a suspicion with a higher incarnation, and a node that learns the newer incarnation by
/// gossip passes it on (#4643). These tests bring that incarnation to the leader while the leader already holds the core as leaving, and as
/// gone, and check that it changes nothing (#4648): the leader does not count the core again, and the core exits by itself.
///
/// **How the refutation is produced.** One request is held in flight, so the drain lasts its whole grace period. A leaving core is cut from
/// both others until both suspect it, then healed towards the follower alone. A gone core is suspected by the leader without help, because the
/// leader drops its connection, so only the link between the two is cut. Either way, what the leader learns comes through the follower.
///
/// **A suspicion need not end in a refutation.** An answer to a direct probe ends it at the unchanged incarnation, so one cut can pass without
/// a newer incarnation. While there is none, the gone core is cut from the follower as well until the follower suspects it, then healed, and
/// again. This only sets the scene: a run without a newer incarnation fails as "scene not reached".
///
/// **Auto-heal is off while a gone core drains.** Once a replacement is ready, the leader votes the gone core out and its failure detector
/// drops the core, so a refutation that comes later never reaches the leader. Without a replacement the core keeps its seat until the drain
/// has ended. Switched off, auto-heal also holds the leader's own removal of the core, so a core that the leader stops before its drain has
/// ended (#4761) is not covered here; it has a scene of its own with the fix of #4761.
///
/// **What these tests do not show.** Both also pass without the relay line. No run reached the state where the line changes the
/// outcome, the leader's SWIM holding the core FAULTY: the leader saw only SUSPECT or ALIVE. That case is not covered by a cluster
/// test; the simulated SWIM rows of `ReturnedNodeMembershipTest` cover it.
@PortBudget
class EmberDrainedNodeRefutationTest {
    private static final int CORES = 3;
    /// Auto-heal may start replacements beside the original cores.
    private static final int SLOTS = 2 * CORES;
    private static final int MGMT_OFFSET = 40;
    private static final int APP_HTTP_OFFSET = 80;

    private static final EmberTestPorts.Block PORTS = new EmberTestPorts.Block(EmberTestPorts.POOL_FIRST,
                                                                               EmberTestPorts.POOL_LAST,
                                                                               EmberTestPorts.POOL_STEP,
                                                                               SLOTS,
                                                                               MGMT_OFFSET,
                                                                               APP_HTTP_OFFSET);

    private static final TimeSpan START_BOUND = TimeSpan.timeSpan(180).seconds();
    private static final TimeSpan STOP_BOUND = TimeSpan.timeSpan(60).seconds();
    private static final Duration POLL_INTERVAL = Duration.ofMillis(50);
    private static final Duration FORMED_DEADLINE = Duration.ofSeconds(120);
    /// The drain grace (30 s) with margin for a loaded host.
    private static final Duration EXIT_DEADLINE = Duration.ofSeconds(90);
    /// SWIM detection (about 16 s) and the eviction backstop (15 s) with margin for a loaded host.
    private static final Duration GONE_DEADLINE = Duration.ofSeconds(150);

    /// How long one cut may take to bring a newer incarnation before the next one.
    private static final Duration REFUTATION_WAIT = Duration.ofSeconds(3);
    /// Below the suspicion time (10 s), so that no cut makes the leader declare the core dead.
    private static final Duration CUT_BOUND = Duration.ofSeconds(4);
    /// No new cut later than this after the first one. The drain ends about 15 s after the first cut (seen: 15.0 to 15.7 s), and the leader has
    /// to learn the incarnation before that.
    private static final Duration LAST_CUT = Duration.ofSeconds(7);

    private static final TimeSpan TOGGLE_BOUND = TimeSpan.timeSpan(60).seconds();
    private static final long TOGGLE_BUDGET_MS = 30_000L;
    private static final String AUTO_HEAL_REASON = "no replacement while the gone core drains";

    private static final String HELD = "held as ordered";

    private Option<EmberCluster> cluster = none();

    @AfterEach
    void tearDown() {
        cluster.onPresent(EmberDrainedNodeRefutationTest::stopHealed);
    }

    @Test
    @Timeout(480)
    void refutationWhileLeaving_drainStillEnds() {
        var scene = drainingScene(formedCluster("drleave"), "Departing");

        scene.cutFromBoth();
        awaitTrue(scene, "both others suspect the core", EXIT_DEADLINE, scene::isSuspectedByBoth);
        var suspected = scene.highestIncarnation();

        scene.healTowardsFollower();
        var learnedWhileDraining = exitedAfterRefutation(scene, suspected);

        goneAndNeverCounted(scene, learnedWhileDraining);
    }

    @Test
    @Timeout(480)
    void refutationWhileGone_drainStillEnds() {
        var running = formedCluster("drgone");

        assertThat(AutoHealToggle.disable(() -> AutoHealToggle.disableOnCurrentLeader(running.allNodes(), AUTO_HEAL_REASON),
                                          TOGGLE_BOUND,
                                          TOGGLE_BUDGET_MS)).as("auto-heal is off before the drain")
                  .isEqualTo(AutoHealToggle.DISABLED);
        var scene = drainingScene(running, "Dead");
        var suspected = scene.incarnationAtLeader();

        scene.cutFromLeader();
        refutationExists(scene, suspected);
        var learnedWhileDraining = exitedAfterRefutation(scene, suspected);

        assertThat(scene.drain().state()).as("the core's own drain ended it:%n%s", scene.text())
                  .isEqualTo(DrainState.EXITED);
        assertThat(AutoHealToggle.enable(() -> AutoHealToggle.enableOnCurrentLeader(running.allNodes(), AUTO_HEAL_REASON),
                                         TOGGLE_BOUND,
                                         TOGGLE_BUDGET_MS)).as("auto-heal is on again after the drain")
                  .isEqualTo(AutoHealToggle.ENABLED);
        scene.note("auto-heal on");
        goneAndNeverCounted(scene, learnedWhileDraining);
    }

    /// One core of the formed cluster draining, held in the drain by one request, once the leader's record of it is `leaderRecord`.
    private static Scene drainingScene(EmberCluster running, String leaderRecord) {
        var scene = Scene.scene(running);
        // Before its first sighting a core is held at incarnation 0, and that sighting alone withdraws a departure.
        awaitTrue(scene,
                  "the leader's view holds the core READY, and both others have seen it alive",
                  FORMED_DEADLINE,
                  () -> scene.reported() == NodeReportedState.READY && scene.isAliveAtBoth());
        scene.inFlight().enter();
        assertThat(drainStatus(scene.drained().self(),
                               running.getLeaderManagementPort().or(-1))).as("the drain route admits the drain")
                  .isEqualTo(200);
        // Without an acknowledgement the leader may withdraw the drain; from the report on, the drain only goes forward.
        awaitTrue(scene,
                  "the leader has the core's report that it drains",
                  EXIT_DEADLINE,
                  () -> option(scene.reported()).filter(NodeReportedState::isDraining).isPresent());
        awaitTrue(scene,
                  "the core drains and the leader holds it " + leaderRecord,
                  EXIT_DEADLINE,
                  () -> scene.drain()
                             .state() == DrainState.DRAINING && leaderRecord.equals(scene.leaderRecord()));
        scene.note(HELD);

        return scene;
    }

    /// Repeats the cut until one of the others holds an incarnation above `suspected`. The precondition of the test, not its claim.
    private static void refutationExists(Scene scene, long suspected) {
        var lastCut = System.nanoTime() + LAST_CUT.toNanos();
        BooleanSupplier refuted = () -> scene.highestIncarnation() > suspected;

        BooleanSupplier cutAllowed = () -> scene.isDraining() && System.nanoTime() < lastCut;

        while (!reached(scene, REFUTATION_WAIT, refuted) && cutAllowed.getAsBoolean()) {
            // Each cut starts from ALIVE, so the suspicion time starts anew.
            reached(scene, REFUTATION_WAIT, () -> refuted.getAsBoolean() || scene.isAliveAtBoth());
            if (scene.isAliveAtBoth() && !refuted.getAsBoolean() && cutAllowed.getAsBoolean()) {
                scene.cutFromBoth();
                reached(scene, CUT_BOUND, () -> refuted.getAsBoolean() || scene.isSuspectedByFollower());
                scene.healTowardsFollower();
            }
        }

        assertThat(refuted.getAsBoolean() && scene.isDraining()).as("scene not reached: no refutation above %s while the core was draining:%n%s",
                                                                    suspected,
                                                                    scene.text())
                  .isTrue();
    }

    /// Waits until the core has exited. Answers whether the leader learned an incarnation above `suspected` while the core was draining.
    private static boolean exitedAfterRefutation(Scene scene, long suspected) {
        awaitTrue(scene,
                  "the leader learned an incarnation above " + suspected + ", or the core exited",
                  EXIT_DEADLINE,
                  () -> scene.leaderHoldsAliveAbove(suspected) || scene.hasExited());
        var learnedWhileDraining = scene.leaderHoldsAliveAbove(suspected) && scene.drain().state() == DrainState.DRAINING;

        scene.note("incarnation above " + suspected + " at the leader while draining: " + learnedWhileDraining);
        awaitTrue(scene, "the core exited by itself", EXIT_DEADLINE, scene::hasExited);
        scene.note("exited");

        return learnedWhileDraining;
    }

    private static void goneAndNeverCounted(Scene scene, boolean learnedWhileDraining) {
        awaitTrue(scene, "the leader holds the core gone and does not count it", GONE_DEADLINE, scene::isGoneAtLeader);
        scene.note("gone at the leader");
        awaitTrue(scene, "both others hold the core's record DEPARTED", GONE_DEADLINE, scene::isDepartedOnBoth);
        scene.note("departed on both");
        assertThat(learnedWhileDraining).as("the newer incarnation reached the leader while the core was draining:%n%s",
                                            scene.text())
                  .isTrue();
        assertThat(scene.wasCountedSinceHeld()).as("the leader counted the draining core again:%n%s", scene.text())
                  .isFalse();
    }

    /// The three cores of one run, and what was seen of the drained one, one line per change.
    private record Scene(EmberCluster running,
                         AetherNode leader,
                         AetherNode drained,
                         AetherNode follower,
                         SwimProtocol leaderSwim,
                         SwimProtocol followerSwim,
                         DrainProcedure drain,
                         InFlightRequestTracker inFlight,
                         long startNanos,
                         List<String> lines) {
        static Scene scene(EmberCluster running) {
            var leader = leaderOf(running);
            var followers = followers(running);
            var drained = followers.getFirst();
            var follower = followers.getLast();
            var drain = partOf(drained, DrainProcedure.class);
            var scene = new Scene(running,
                                  leader,
                                  drained,
                                  follower,
                                  partOf(leader, SwimProtocol.class),
                                  partOf(follower, SwimProtocol.class),
                                  drain,
                                  partOf(drain, InFlightRequestTracker.class),
                                  System.nanoTime(),
                                  new ArrayList<>());

            assertThat(scene.leaderSwim()).as("each core has its own failure detector")
                      .isNotSameAs(scene.followerSwim());

            return scene;
        }

        void cutFromBoth() {
            drained.partitionFrom(Set.of(leader.self(), follower.self()));
            leader.partitionFrom(Set.of(drained.self()));
            follower.partitionFrom(Set.of(drained.self()));
            note("cut from both");
        }

        void cutFromLeader() {
            drained.partitionFrom(Set.of(leader.self()));
            leader.partitionFrom(Set.of(drained.self()));
            note("cut from the leader");
        }

        void healTowardsFollower() {
            follower.partitionFrom(Set.of());
            drained.partitionFrom(Set.of(leader.self()));
            note("healed towards the follower");
        }

        NodeReportedState reported() {
            return leader.metricsCollector()
                         .reportedStates()
                         .get(drained.self());
        }

        String leaderRecord() {
            return String.valueOf(leader.membershipFsm().memberStates().get(drained.self()));
        }

        boolean isDraining() {
            return drain.state() == DrainState.DRAINING;
        }

        boolean hasExited() {
            return running.getNode(drained.self().id())
                          .isEmpty();
        }

        boolean isGoneAtLeader() {
            return ! leader.membershipFsm()
                           .isCountedMember(drained.self()) && Set.of("Dead", "null").contains(leaderRecord());
        }

        boolean isDepartedOnBoth() {
            return phaseAt(leader).equals("DEPARTED") && phaseAt(follower).equals("DEPARTED");
        }

        boolean isAliveAtBoth() {
            return isAliveAbove(leaderSwim, 0) && isAliveAbove(followerSwim, 0);
        }

        boolean isSuspectedByBoth() {
            return isSuspectedAt(leaderSwim) && isSuspectedAt(followerSwim);
        }

        boolean isSuspectedByFollower() {
            return isSuspectedAt(followerSwim);
        }

        long highestIncarnation() {
            return Math.max(incarnationAt(leaderSwim), incarnationAt(followerSwim));
        }

        long incarnationAtLeader() {
            return incarnationAt(leaderSwim);
        }

        boolean leaderHoldsAliveAbove(long incarnation) {
            return isAliveAbove(leaderSwim, incarnation);
        }

        /// Records what is held now when it differs from the last recorded line.
        void sample() {
            var now = "leader record " + leaderRecord()
                    + " counted " + leader.membershipFsm().isCountedMember(drained.self())
                    + " reported " + reported()
                    + " phase " + phaseAt(leader)
                    + ", leader swim " + describe(leaderSwim)
                    + ", follower record " + follower.membershipFsm().memberStates().get(drained.self())
                    + " swim " + describe(followerSwim)
                    + ", drain " + drain.state();

            if (lines.stream()
                     .filter(line -> line.contains(" leader record "))
                     .reduce((_, last) -> last)
                     .filter(line -> line.endsWith(now))
                     .isEmpty()) {
                note(now);
            }
        }

        /// Whether a line recorded since the leader held the core as leaving or gone has it counted.
        boolean wasCountedSinceHeld() {
            return lines.stream()
                        .dropWhile(line -> !line.endsWith(HELD))
                        .anyMatch(line -> line.contains(" counted true "));
        }

        void note(String text) {
            var line = "+" + Duration.ofNanos(System.nanoTime() - startNanos).toMillis() + " ms " + text;

            lines.add(line);
            System.out.println("drained-node refutation: " + line);
        }

        String text() {
            return String.join(System.lineSeparator(), lines);
        }

        private Option<SwimMember> viewAt(SwimProtocol swim) {
            return option(swim.members().get(drained.self()));
        }

        private boolean isAliveAbove(SwimProtocol swim, long incarnation) {
            return viewAt(swim).filter(member -> member.state() == MemberState.ALIVE)
                         .filter(member -> member.incarnation() > incarnation)
                         .isPresent();
        }

        private boolean isSuspectedAt(SwimProtocol swim) {
            return viewAt(swim).map(SwimMember::state)
                         .filter(Set.of(MemberState.SUSPECT, MemberState.FAULTY)::contains)
                         .isPresent();
        }

        private long incarnationAt(SwimProtocol swim) {
            return viewAt(swim).map(SwimMember::incarnation)
                         .or(-1L);
        }

        private String describe(SwimProtocol swim) {
            return viewAt(swim).map(member -> member.state() + "@" + member.incarnation())
                         .or("absent");
        }

        private String phaseAt(AetherNode node) {
            return option(records(node).get(drained.self())).map(NodeRecordValue::phase)
                         .map(NodePhase::name)
                         .or("none");
        }

        private static <T> T partOf(Object root, Class<T> type) {
            return option(M1Instrument.find(root, type)).map(type::cast)
                         .unwrap();
        }
    }

    /// A cluster whose cores are all committed ACTIVE, on every node, under a leader every node names.
    private EmberCluster formedCluster(String prefix) {
        var running = EmberTestPorts.startedCluster(PORTS,
                                                    basePort -> emberCluster(CORES,
                                                                             basePort,
                                                                             basePort + MGMT_OFFSET,
                                                                             basePort + APP_HTTP_OFFSET,
                                                                             prefix),
                                                    START_BOUND);

        cluster = some(running);
        var report = PollUntil.pollUntil(() -> isFormed(running), met -> met, FORMED_DEADLINE, POLL_INTERVAL);

        assertThat(report.met()).as("every core is committed ACTIVE on every node, under one leader: %s", report)
                  .isTrue();

        return running;
    }

    private static boolean isFormed(EmberCluster running) {
        return running.currentLeader()
                      .isPresent() && running.allNodes()
                                             .stream()
                                             .allMatch(node -> isFormedAt(running, node));
    }

    private static boolean isFormedAt(EmberCluster running, AetherNode node) {
        var held = records(node);

        return node.leader()
                   .map(NodeId::id)
                   .equals(running.currentLeader())
               && held.size() == CORES
               && node.connectedNodeCount() == CORES - 1
               && held.values()
                      .stream()
                      .allMatch(value -> value.phase() == NodePhase.ACTIVE);
    }

    private static AetherNode leaderOf(EmberCluster running) {
        return running.currentLeader()
                      .flatMap(running::getNode)
                      .unwrap();
    }

    private static List<AetherNode> followers(EmberCluster running) {
        var leader = leaderOf(running).self();

        return running.allNodes()
                      .stream()
                      .filter(node -> !node.self()
                                           .equals(leader))
                      .toList();
    }

    private static Map<NodeId, NodeRecordValue> records(AetherNode node) {
        return node.kvStore()
                   .snapshot()
                   .entrySet()
                   .stream()
                   .filter(entry -> entry.getKey() instanceof NodeRecordKey)
                   .filter(entry -> entry.getValue() instanceof NodeRecordValue)
                   .collect(Collectors.toUnmodifiableMap(entry -> ((NodeRecordKey) entry.getKey()).nodeId(),
                                                         entry -> (NodeRecordValue) entry.getValue()));
    }

    private static int drainStatus(NodeId target, int port) {
        var request = HttpRequest.newBuilder()
                                 .uri(URI.create("http://127.0.0.1:" + port + "/api/v1/nodes/drain/" + target.id()))
                                 .timeout(Duration.ofSeconds(30))
                                 .header("Content-Type", "application/json")
                                 .POST(HttpRequest.BodyPublishers.noBody())
                                 .build();

        try (var client = HttpClient.newHttpClient()) {
            return Result.lift(() -> client.send(request,
                                                 HttpResponse.BodyHandlers.ofString())
                                           .statusCode()).or(-1);
        }
    }

    /// Waits for `condition`, recording every change on the way.
    private static void awaitTrue(Scene scene, String what, Duration deadline, BooleanSupplier condition) {
        var report = PollUntil.pollUntil(() -> sampled(scene, condition), met -> met, deadline, POLL_INTERVAL);

        scene.sample();
        assertThat(report.met()).as("%s within %s: %s%n%s", what, deadline, report, scene.text()).isTrue();
    }

    /// As [#awaitTrue], but answers whether `condition` was met instead of failing.
    private static boolean reached(Scene scene, Duration bound, BooleanSupplier condition) {
        return PollUntil.pollUntil(() -> sampled(scene, condition), met -> met, bound, POLL_INTERVAL)
                        .met();
    }

    private static boolean sampled(Scene scene, BooleanSupplier condition) {
        scene.sample();

        return condition.getAsBoolean();
    }

    private static void stopHealed(EmberCluster running) {
        running.allNodes().forEach(node -> node.partitionFrom(Set.of()));
        running.stop().await(STOP_BOUND);
    }
}
