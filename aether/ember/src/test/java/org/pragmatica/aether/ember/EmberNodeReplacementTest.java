// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.ember;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.pragmatica.aether.deployment.cluster.NodeReplacementPlanner;
import org.pragmatica.aether.node.AetherNode;
import org.pragmatica.aether.slice.kvstore.AetherKey;
import org.pragmatica.aether.slice.kvstore.AetherValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.NodeReplacementPhase;
import org.pragmatica.aether.slice.kvstore.AetherValue.NodeReplacementValue;
import org.pragmatica.cluster.node.rabia.RabiaNode;
import org.pragmatica.cluster.state.kvstore.KVCommand;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.rabia.VoterConfiguration;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.io.TimeSpan;

import static org.assertj.core.api.Assertions.assertThat;
import static org.pragmatica.aether.ember.EmberCluster.emberCluster;

/// #1543 part E on REAL in-JVM clusters: a core is replaced by a fresh-id node through the whole phase machine, while the
/// installed electorate is sampled on EVERY node and a writer keeps committing to the KV.
///
/// What each scenario pins:
/// - follower and LEADER replacement at 3 and 5 cores: every installed configuration differs from the previous one by exactly
///   one voter, so the roster goes N -> N+1 -> N (add the replacement, then remove the original; rabia.md :303), never a
///   shrink; every voting node ends on N voters with the replacement in and the old node out, the old node ends gone, a
///   successor leader is elected when the old one was the leader, and every ACKED write is in the final KV (a refused write is
///   retryable, never lost);
/// - the old node crashed SILENTLY (`blackhole`: the process stops answering, no SWIM leave; `killNode` is a graceful stop and is
///   not used for crashes) while the replacement is JOINING: the replacement still completes, and the dead old node
///   is never drained;
/// - the old LEADER crashed (blackhole) mid-swap: the cluster converges to a terminal record, with N voters and a leader, never stuck;
/// - a replacement that never boots: the record is ROLLED_BACK at its join deadline and the old node is untouched.
/// The phase budgets are shortened by the `aether.replacement.timings.ms` property so the never-joins case does not wait
/// ten minutes.
@PortBudget
class EmberNodeReplacementTest {
    private static final int SLOTS_3 = 2 * 3 + 4;
    private static final int MGMT_OFFSET = 40;
    private static final int APP_HTTP_OFFSET = 80;
    private static final EmberTestPorts.Block PORTS_3 = new EmberTestPorts.Block(EmberTestPorts.POOL_FIRST,
                                                                                  EmberTestPorts.POOL_LAST,
                                                                                  EmberTestPorts.POOL_STEP,
                                                                                  SLOTS_3,
                                                                                  MGMT_OFFSET,
                                                                                  APP_HTTP_OFFSET);
    private static final TimeSpan START_BOUND = TimeSpan.timeSpan(120).seconds();
    private static final TimeSpan STOP_BOUND = TimeSpan.timeSpan(60).seconds();
    private static final long DONE_BOUND_MS = 240_000L;
    /// The compute provider the cluster's lifecycle uses, captured by `start`: what a DONE replacement must be absent from.
    private volatile org.pragmatica.aether.environment.ComputeProvider providerInUse;

    private static final String TIMINGS_PROPERTY = NodeReplacementPlanner.Timings.OVERRIDE_PROPERTY;
    /// The roster invariant of a core replacement (rabia.md :303, C-RV-3), as an assertion description over (n, n+1).
    private static final String ROSTER_INVARIANT = "every installed roster: %d or %d voters, one voter per change, the removed original never returns";
    /// O-1219-R: an original whose death membership committed is removed BEFORE its replacement is added, so its replacement may pass
    /// through n-1; one that was added first (the death committed after the add) passes through n+1. Either way, one voter per change.
    private static final String DEAD_ORIGINAL_ROSTER_INVARIANT = "every installed roster: %d, %d or %d voters (O-1219-R: a committed-dead original is removed before its replacement is added), one voter per change, the removed original never returns";

    private EmberCluster cluster;
    private String priorTimings;
    private final Set<String> blackholed = java.util.concurrent.ConcurrentHashMap.newKeySet();

    @BeforeEach
    void shortBudgets() {
        priorTimings = System.getProperty(TIMINGS_PROPERTY);
        // provisioning, joining, swapping, canary, canaryWait, draining, retiring (ms)
        System.setProperty(TIMINGS_PROPERTY, "60000,60000,90000,60000,3000,90000,60000");
    }

    @AfterEach
    void tearDown() {
        if (priorTimings == null) {
            System.clearProperty(TIMINGS_PROPERTY);
        } else {
            System.setProperty(TIMINGS_PROPERTY, priorTimings);
        }

        if (cluster != null) {
            cluster.stop().await(STOP_BOUND);
        }
    }

    @Test
    @Timeout(600)
    void replaceAFollower_atThreeCores_addsThenRemovesOneVoterPerChange_andLosesNoAckedWrite() {
        replaceAndVerify(3, false, "rpf");
    }

    @Test
    @Timeout(600)
    void replaceTheLeader_atThreeCores_swapsItsSeat_electsASuccessor_andLosesNoAckedWrite() {
        replaceAndVerify(3, true, "rpl");
    }

    @Test
    @Timeout(900)
    void replaceAFollower_atFiveCores_addsThenRemovesOneVoterPerChange_andLosesNoAckedWrite() {
        replaceAndVerify(5, false, "rpf5");
    }

    @Test
    @Timeout(900)
    void replaceTheLeader_atFiveCores_swapsItsSeat_electsASuccessor_andLosesNoAckedWrite() {
        replaceAndVerify(5, true, "rpl5");
    }

    /// Replace one core (the leader or a follower) while sampling every voting node's installed electorate and committing
    /// writes; then check the outcome. `size` is the electorate size n: every sample holds n or n+1 voters, every change moves
    /// one voter, and every voting node ends on n voters with the replacement in the original's seat.
    private void replaceAndVerify(int size, boolean replaceLeader, String prefix) {
        start(size, prefix);
        var leader = awaitLeader();
        var victim = replaceLeader ? leader : followerOf(leader);
        var victimId = victim.self();
        var watch = Watch.replacing(this, size).watching(victimId);

        leader.nodeReplacementService().begin(victimId, "").await(START_BOUND).onFailure(cause -> throwBecause(cause.message()));
        awaitTerminal(victimId);
        var result = watch.finish();

        assertThat(recordOf(victimId).phase()).as("reason: %s", recordOf(victimId).reason()).isEqualTo(NodeReplacementPhase.DONE);
        assertThat(result.voterViolations()).as(ROSTER_INVARIANT, size, size + 1).isEmpty();
        assertThat(result.voterSamples()).as("the sampler really looked: voting-node samples").isGreaterThan(100);
        assertThat(result.voterSteps()).as("the sampler checked installed changes step by step").isGreaterThan(0);
        assertFinalRosterHoldsTheReplacement(watch, victimId);
        assertThat(result.phases()).as("the phases walked").contains(NodeReplacementPhase.SWAPPING, NodeReplacementPhase.CANARY, NodeReplacementPhase.DONE);
        assertThat(result.lostAckedWrites()).as("acked writes missing from the final KV").isEmpty();
        assertThat(result.acked()).as("the writer made progress").isGreaterThan(5);
        assertOldGone_newVotes(victimId, size);

        if (replaceLeader) {
            assertThat(awaitLeader().self()).as("a successor was elected").isNotEqualTo(victimId);
        }
    }

    /// The cold-boot crash's phase budgets: the same as every other scenario except DRAINING_OLD, 30 s instead of 90 s. How long the
    /// leader takes to read a blackholed old node as Dead after a cold-boot crash is bimodal (#2021): about 5-8 s when SWIM had already seen it
    /// healthy, otherwise later than even a 90 s DRAINING_OLD budget allows (4 of 4 default-budget runs never saw it Dead). The test below
    /// must hold on either outcome; it is about half DONE and half FAILED_KEPT_BOTH in the class runs.
    private static final String COLD_BOOT_TIMINGS = "60000,60000,90000,60000,3000,30000,60000";

    /// The assertion that is meant to hold once the leader reads a crashed old node as Dead within seconds in every case (#2021): the
    /// same crash always ends DONE. It cannot hold yet. Disabled until #2021 lands;
    /// `coldBootCrashOfTheOldNode_endsSafely_whicheverWayDeadnessIsDetected` states what must hold meanwhile.
    @Test
    @Disabled("enable when #2021 lands; coldBootCrashOfTheOldNode_endsSafely_whicheverWayDeadnessIsDetected holds the safety invariant meanwhile")
    @Timeout(600)
    void oldNodeKilledWhileTheReplacementIsJoining_stillCompletes_andTheCorpseIsNeverDrained() {
        var victimId = crashOldNodeWhileTheReplacementIsJoining("rpk", false);

        assertThat(recordOf(victimId).phase()).as("reason: %s", recordOf(victimId).reason()).isEqualTo(NodeReplacementPhase.DONE);
        assertOldGone_newVotes(victimId);
    }

    /// The safety invariant of the cold-boot crash, which holds on BOTH outcomes the timing of Dead detection allows (#2021): the record
    /// ends DONE or FAILED_KEPT_BOTH and nothing else; a kept-both record says the drain was never requested of the still-alive-looking
    /// corpse; a DONE record was reached only after the leader read the old node as not alive, and the replacement votes in its seat.
    /// Throughout: the leader never read the old node as alive while the record retired it, never accepted a drain for it while it read
    /// alive, and no sampled electorate ever had a lost seat or a double voter. The outcome and the kill-to-Dead latency are printed.
    @Test
    @Timeout(600)
    void coldBootCrashOfTheOldNode_endsSafely_whicheverWayDeadnessIsDetected() {
        assertColdBootCrashEndsSafely(COLD_BOOT_TIMINGS);
    }

    private void assertColdBootCrashEndsSafely(String timings) {
        System.setProperty(TIMINGS_PROPERTY, timings);
        var probe = new SafetyProbe(this);
        var watch = new Watch[1];
        var victimId = crashOldNodeWhileTheReplacementIsJoining("rpk",
                                                               false,
                                                               victim -> watch[0] = Watch.replacingADeadOriginal(this, 3).watching(victim),
                                                               probe::begin);
        var result = watch[0].finish();

        probe.finish();
        var record = recordOf(victimId);
        var deadAfter = probe.deadAfterMs() < 0 ? "never seen" : probe.deadAfterMs() + " ms";

        System.out.println("EMBER-REPLACEMENT cold-boot (timings " + timings + ") outcome=" + record.phase() + " leader read the old node as not alive: " + deadAfter + " after the kill");
        assertThat(record.phase()).as("a safe terminal outcome, reason: %s", record.reason())
                                  .isIn(NodeReplacementPhase.DONE, NodeReplacementPhase.FAILED_KEPT_BOTH);
        assertThat(probe.leaderLooks()).as("the safety sampler read a leader's view of the old node (a sampler that never ran proves nothing)").isGreaterThan(100);
        assertThat(result.voterSamples()).as("the electorate was sampled during the run").isGreaterThan(100);
        assertThat(probe.violations()).as("safety violations sampled during the run").isEmpty();
        // Flipped by O-1219-R (was ROSTER_INVARIANT 3 or 4): the crashed original is committed dead, so its seat may be removed first.
        assertThat(result.voterViolations()).as(DEAD_ORIGINAL_ROSTER_INVARIANT, 2, 3, 4).isEmpty();
        assertThat(result.voterSteps()).as("the sampler checked installed changes step by step").isGreaterThan(0);

        if (record.phase() == NodeReplacementPhase.FAILED_KEPT_BOTH) {
            // Two safe ways to keep both, each asserted as itself: the leader never saw the old node as dead and never asked it to drain, or
            // it retired the node but could not confirm the provider terminated it (named by node, never silently DONE).
            if (record.reason().startsWith("drain did not complete")) {
                assertThat(record.reason()).contains("oldAlive=true").contains("drain=NOT_REQUESTED");
            } else {
                assertThat(record.reason()).startsWith("old node retired but its instance is not confirmed terminated at the provider").contains(victimId.id());
            }
        } else {
            assertThat(probe.deadAfterMs()).as("DONE only after the leader read the old node as not alive").isGreaterThanOrEqualTo(0L);
            assertFinalRosterHoldsTheReplacement(watch[0], victimId);
            assertOldGone_newVotes(victimId);
        }
    }

    /// Samples the leader's own view of the crashed old node every 20 ms from the kill: when it first read it as not alive, and any
    /// moment the leader was seen retiring it, or holding an accepted drain for it, while it still read it alive. The record phase
    /// and the drain flag are read BEFORE the liveness (Dead is terminal), so a stale read can only hide a violation, never invent one.
    private static final class SafetyProbe {
        private final EmberNodeReplacementTest test;
        private final AtomicBoolean running = new AtomicBoolean(true);
        private final List<String> violations = new CopyOnWriteArrayList<>();
        private volatile long killedAtNanos;
        private volatile long deadAtNanos = -1L;
        private final AtomicInteger leaderLooks = new AtomicInteger();
        private volatile NodeId old;
        private Thread sampler;

        SafetyProbe(EmberNodeReplacementTest test) {
            this.test = test;
        }

        void begin(NodeId victim) {
            old = victim;
            killedAtNanos = System.nanoTime();
            sampler = Thread.ofPlatform().daemon().start(this::sample);
        }

        private void sample() {
            while (running.get()) {
                test.live().stream().filter(AetherNode::isLeader).findFirst().ifPresent(this::look);
                sleep(20);
            }
        }

        private void look(AetherNode leader) {
            if (!(leader.nodeReplacementService() instanceof org.pragmatica.aether.node.NodeReplacementWiring.Wired wired)) {
                violations.add("the node's replacement service does not expose its wiring");
                return;
            }
            leaderLooks.incrementAndGet();
            var record = test.recordOf(old);
            var retiring = record != null && (record.phase() == NodeReplacementPhase.RETIRING_OLD || record.phase() == NodeReplacementPhase.DONE);
            var drained = wired.drainRequested(old);
            var alive = wired.memberAlive(old);

            if (!alive && deadAtNanos < 0) {
                deadAtNanos = System.nanoTime();
            }

            if (alive && retiring) {
                violations.add("the record was " + record.phase() + " while the leader read " + old.id() + " as alive");
            }

            if (alive && drained) {
                violations.add("the leader accepted a drain of " + old.id() + " while it read it as alive");
            }
        }

        void finish() {
            running.set(false);

            try {
                sampler.join(2_000L);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }

        /// How many times the sampler found a leader and read its view of the old node.
        int leaderLooks() {
            return leaderLooks.get();
        }

        long deadAfterMs() {
            return deadAtNanos < 0 ? -1L : (deadAtNanos - killedAtNanos) / 1_000_000L;
        }

        List<String> violations() {
            return List.copyOf(violations);
        }
    }

    /// The same crash on a cluster that has run long enough for SWIM to have seen every member healthy. (SWIM does not declare a
    /// member dead that it never saw healthy until its cold-boot suppression ends, so the crash in the case above is detected late;
    /// this case separates that from the replacement's own behaviour.)
    @Test
    @Timeout(600)
    void oldNodeCrashedWhileJoining_onASettledCluster_stillCompletes_andTheCorpseIsNeverDrained() {
        var victimId = crashOldNodeWhileTheReplacementIsJoining("rpz", true);

        assertThat(recordOf(victimId).phase()).as("reason: %s", recordOf(victimId).reason()).isEqualTo(NodeReplacementPhase.DONE);
        assertOldGone_newVotes(victimId);
    }

    /// The leak the confirmed reap closes, made deterministic: an original node the lifecycle has never observed (no capacity
    /// reservation, as for a node bootstrapped outside the CTM until a listing sees it) crashes on a settled cluster. The CTM's own reap
    /// of the departed node is refused for want of a reservation and is not retried, so only the replacement's confirmed reap can
    /// remove the corpse: DONE must leave the old instance absent from the PROVIDER's listing.
    @Test
    @Timeout(600)
    void oldNodeCrashedWithoutAnObservedReservation_isStillReaped_andLeavesTheProviderListing() {
        var victimId = crashOldNodeWhileTheReplacementIsJoining("rpz", true, victim -> forgetReservation(victim), _ -> {});

        assertThat(recordOf(victimId).phase()).as("reason: %s", recordOf(victimId).reason()).isEqualTo(NodeReplacementPhase.DONE);
        assertOldGone_newVotes(victimId);
    }

    private void forgetReservation(NodeId node) {
        awaitLeader().<Object> apply(List.of(new KVCommand.Remove<AetherKey>(new AetherKey.CapacityReservationKey(node)))).await(START_BOUND);
    }

    /// Starts a replacement of a follower, crashes (blackholes) that follower while the record is in JOINING, waits for a terminal
    /// phase and returns the follower's id.
    private NodeId crashOldNodeWhileTheReplacementIsJoining(String prefix, boolean settled) {
        return crashOldNodeWhileTheReplacementIsJoining(prefix, settled, _ -> {}, _ -> {});
    }

    /// "Settled" is the state the tests that ask for it assert on: every other live node's SWIM has observed the victim healthy
    /// (`SwimProtocol.healthOf` is HEALTHY), so the cold-boot suppression (`everSeenHealthy`) no longer hides the victim's death. The
    /// membership FSM cannot say this: it counts every configured core node as a member from boot (`MembershipFsm.seed`), before SWIM
    /// has seen anything. A fixed park stood in for it (#3391). No capacity reservation is awaited: the originals are bootstrapped by
    /// Ember outside the capacity lifecycle, which commits a reservation only for an instance a provider listing or create observes,
    /// so none appeared in these runs.
    private void awaitSettled(NodeId victimId) {
        awaitCondition("every other live node's SWIM sees " + victimId.id() + " HEALTHY (cold-boot suppression over)",
                       () -> notSeenHealthyOn(victimId).isEmpty());
    }

    private List<String> notSeenHealthyOn(NodeId victimId) {
        return live().stream()
                     .filter(node -> !node.self().equals(victimId))
                     .filter(node -> !node.metricsCollector().peerLocallyAlive(victimId))
                     .map(node -> node.self().id())
                     .toList();
    }

    /// As above, with a hook run on the victim before the replacement begins and another run just before the crash.
    private NodeId crashOldNodeWhileTheReplacementIsJoining(String prefix,
                                                            boolean settled,
                                                            java.util.function.Consumer<NodeId> beforeBegin,
                                                            java.util.function.Consumer<NodeId> beforeKill) {
        start(3, prefix);
        var leader = awaitLeader();
        var victim = followerOf(leader);
        var victimId = victim.self();

        if (settled) {
            awaitSettled(victimId);
        }
        beforeBegin.accept(victimId);
        leader.nodeReplacementService().begin(victimId, "").await(START_BOUND).onFailure(cause -> throwBecause(cause.message()));
        awaitCondition("the replacement is JOINING", () -> recordOf(victimId).phase() == NodeReplacementPhase.JOINING);
        // The crash must land while the record is in JOINING: sample the phase at the moment of the crash, print it, and fail
        // the test if the window was missed, so a green result can never come from a crash after JOINING finished.
        var phaseAtKill = recordOf(victimId).phase();

        System.out.println("EMBER-REPLACEMENT kill of " + victimId.id() + " at record phase " + phaseAtKill + " (settled " + settled + ")");
        assertThat(phaseAtKill).as("the kill window (JOINING) was missed").isEqualTo(NodeReplacementPhase.JOINING);
        beforeKill.accept(victimId);
        blackhole(victimId);
        System.out.println("EMBER-REPLACEMENT kill landed; record phase now " + recordOf(victimId).phase());
        awaitTerminal(victimId);

        return victimId;
    }

    @Test
    @Timeout(600)
    void leaderKilledMidSwap_clusterConverges_toATerminalRecord_withThreeVoters_andALeader() {
        start(3, "rpm");
        var leader = awaitLeader();
        var oldLeader = leader.self();

        leader.nodeReplacementService().begin(oldLeader, "").await(START_BOUND).onFailure(cause -> throwBecause(cause.message()));
        awaitCondition("the replacement reached SWAPPING", () -> phaseIndex(recordOf(oldLeader).phase()) >= phaseIndex(NodeReplacementPhase.SWAPPING));
        blackhole(oldLeader);
        awaitTerminal(oldLeader);

        assertThat(recordOf(oldLeader).phase()).as("a terminal outcome, never stuck").isIn(NodeReplacementPhase.DONE,
                                                                                         NodeReplacementPhase.ROLLED_BACK,
                                                                                         NodeReplacementPhase.FAILED_KEPT_BOTH);
        var survivor = awaitLeader();

        awaitCondition("three voters again", () -> installedVoters(survivor).size() == 3);
    }

    @Test
    @Timeout(600)
    void aReplacementThatNeverBoots_isRolledBackAtItsJoinDeadline_andTheOldNodeIsUntouched() {
        cluster = EmberTestPorts.startedCluster(PORTS_3,
                                                basePort -> {
                                                    var built = emberCluster(3, basePort, basePort + MGMT_OFFSET, basePort + APP_HTTP_OFFSET, "rpn");

                                                    built.withComputeProviderDecorator(NeverBootsProvider::new);

                                                    return built;
                                                },
                                                START_BOUND);
        var leader = awaitLeader();
        var victim = followerOf(leader);

        leader.nodeReplacementService().begin(victim.self(), "").await(START_BOUND).onFailure(cause -> throwBecause(cause.message()));
        awaitTerminal(victim.self());

        assertThat(recordOf(victim.self()).phase()).isEqualTo(NodeReplacementPhase.ROLLED_BACK);
        assertThat(installedVoters(leader)).as("the old node still votes").contains(victim.self()).hasSize(3);
        assertThat(cluster.getNode(victim.self().id()).isPresent()).as("the old node is still running").isTrue();
    }

    /// #1543 E2: a WORKER is replaced with no voter swap at all. The electorate is sampled on every node and must stay the
    /// same three cores throughout, the phases never include SWAPPING, the old worker is retired and the replacement is a
    /// worker.
    @Test
    @Timeout(600)
    void replaceAWorker_swapsNoVoter_retiresTheOldWorker_andTheReplacementIsAWorker() {
        start(3, "rpw");
        var leader = awaitLeader();
        var worker = cluster.addWorkerNode().await(START_BOUND).unwrap();

        awaitCondition("the worker is ready", () -> cluster.getNode(worker.id()).filter(AetherNode::isReady).isPresent());
        var cores = installedVoters(leader);
        var watch = Watch.untouched(this, 3).watching(worker);

        leader.nodeReplacementService().begin(worker, "").await(START_BOUND).onFailure(cause -> throwBecause(cause.message()));
        awaitTerminal(worker);
        var result = watch.finish();
        var record = recordOf(worker);

        assertThat(record.phase()).as("reason: %s", record.reason()).isEqualTo(NodeReplacementPhase.DONE);
        assertThat(record.role()).isEqualTo("worker");
        assertThat(result.phases()).as("a worker never swaps a seat").doesNotContain(NodeReplacementPhase.SWAPPING);
        assertThat(result.phases()).contains(NodeReplacementPhase.CANARY, NodeReplacementPhase.DONE);
        assertThat(result.voterViolations()).as("the electorate is untouched on every sample").isEmpty();
        assertThat(installedVoters(awaitLeader())).as("the same cores vote").isEqualTo(cores);
        awaitCondition("the old worker is gone", () -> cluster.getNode(worker.id()).isEmpty());
        assertThat(cluster.getNode(record.replacement().id()).isPresent()).as("the replacement runs").isTrue();
        assertThat(installedVoters(awaitLeader())).as("the replacement is a worker, not a voter").doesNotContain(record.replacement());
        assertThat(awaitLeader().membershipFsm().memberDescriptor(record.replacement()).map(descriptor -> descriptor.role()).or("none"))
            .as("the replacement advertises the worker role").isEqualTo("worker");
    }

    /// #1543 E2, EXTERNAL mode: the operator names a fresh id and starts that core itself. The leader provisions nothing;
    /// the same phase machine swaps its seat in. An id that is already a member is refused.
    @Test
    @Timeout(600)
    void externalReplacement_operatorStartsTheChosenCore_andThePhasesCompleteWithoutTheLeaderProvisioning() {
        start(3, "rpx");
        var leader = awaitLeader();
        var victim = followerOf(leader).self();
        var chosen = NodeId.nodeId("rpx-ext-9").unwrap();
        var refusal = leader.nodeReplacementService().beginExternal(victim, leader.self(), "").await(START_BOUND);

        assertThat(refusal.isFailure()).as("a member id is not a fresh id").isTrue();
        var watch = Watch.replacing(this, 3).watching(victim);
        var begun = leader.nodeReplacementService().beginExternal(victim, chosen, "").await(START_BOUND);

        begun.onFailure(cause -> throwBecause(cause.message()));
        assertThat(begun.unwrap().mode()).isEqualTo(NodeReplacementValue.MODE_EXTERNAL);
        sleep(2_000);
        assertThat(cluster.getNode(chosen.id()).isEmpty()).as("the leader did not start the node itself").isTrue();
        cluster.addCoreNode(chosen.id()).await(START_BOUND).onFailure(cause -> throwBecause(cause.message()));
        awaitTerminal(victim);
        var result = watch.finish();

        assertThat(recordOf(victim).phase()).as("reason: %s", recordOf(victim).reason()).isEqualTo(NodeReplacementPhase.DONE);
        assertThat(recordOf(victim).replacement()).isEqualTo(chosen);
        assertThat(result.voterViolations()).as(ROSTER_INVARIANT, 3, 4).isEmpty();
        assertThat(result.voterSteps()).as("the sampler checked installed changes step by step").isGreaterThan(0);
        assertFinalRosterHoldsTheReplacement(watch, victim);
        assertOldGone_newVotes(victim, 3);
    }

    // ---- v-2008 round: events, canary death, slow provider ------------------------------------------------------------

    /// B3: the operator events of a replacement follow the COMMITTED transition and are raised by the cluster-events owner, so the
    /// recovery of "started" is published whichever node is leader when the replacement completes. A replaced LEADER is the case
    /// where the leader that raised "started" is gone by the time "completed" commits.
    @Test
    @Timeout(600)
    void followerReplacement_publishesStartedAndCompleted_control() {
        eventsScenario(false, "evf");
    }

    @Test
    @Timeout(600)
    void leaderReplacement_publishesStartedAndCompleted_acrossTheLeaderChange() {
        eventsScenario(true, "evl");
    }

    private void eventsScenario(boolean replaceLeader, String prefix) {
        start(3, prefix);
        var leader = awaitLeader();
        var victim = replaceLeader ? leader.self() : followerOf(leader).self();

        leader.nodeReplacementService().begin(victim, "").await(START_BOUND).onFailure(cause -> throwBecause(cause.message()));
        awaitTerminal(victim);
        assertThat(recordOf(victim).phase()).isEqualTo(NodeReplacementPhase.DONE);
        awaitCondition("the replacement's events reach the cluster-events stream", 60_000L, () -> replacementCodes(victim).contains("node-replacement-completed"));
        assertThat(replacementCodes(victim)).as("opened and closed, once each").containsExactly("node-replacement-started", "node-replacement-completed");
    }

    private List<String> replacementCodes(NodeId subject) {
        return awaitLeader().eventAggregator()
                            .events()
                            .await(TimeSpan.timeSpan(30).seconds())
                            .or(List.of())
                            .stream()
                            .filter(org.pragmatica.aether.api.ClusterEvent.OperatorWarning.class::isInstance)
                            .map(org.pragmatica.aether.api.ClusterEvent.OperatorWarning.class::cast)
                            .filter(event -> subject.id().equals(event.details().get("subject")))
                            .map(event -> event.details().get("code"))
                            .filter(code -> code.startsWith("node-replacement-"))
                            .toList();
    }

    /// B5: the replacement crashes silently in the canary, i.e. after the swap has added it and removed the original (C-RV-2: a
    /// core revert exists only before the remove is applied). The record ends FAILED_KEPT_BOTH and says why; it never walks
    /// REVERTING or ROLLED_BACK; the original's seat is gone and stays gone (the sampler keeps watching for its return after the
    /// terminal commit); the original itself was never drained and still runs.
    @Test
    @Timeout(900)
    void replacementThatCrashesInTheCanary_afterTheRemove_isKeptBothNeverReverted_andTheOriginalStaysOut() {
        System.setProperty(TIMINGS_PROPERTY, "60000,60000,90000,150000,60000,90000,60000");
        start(3, "rpy");
        var leader = awaitLeader();
        var victim = followerOf(leader).self();
        var watch = Watch.replacing(this, 3).watching(victim);

        leader.nodeReplacementService().begin(victim, "").await(START_BOUND).onFailure(cause -> throwBecause(cause.message()));
        awaitCondition("the swap is done and the canary runs", 180_000L, () -> phaseIndex(recordOf(victim).phase()) >= phaseIndex(NodeReplacementPhase.CANARY));
        var replacement = recordOf(victim).replacement();

        blackhole(replacement);
        awaitTerminal(victim);
        sleep(10_000);
        var result = watch.finish();
        var record = recordOf(victim);

        assertThat(record.phase()).as("reason: %s", record.reason()).isEqualTo(NodeReplacementPhase.FAILED_KEPT_BOTH);
        assertThat(record.reason()).startsWith("replacement died in canary").contains("the original's seat is removed and never returns");
        assertThat(result.phases()).as("after the remove there is no revert").doesNotContain(NodeReplacementPhase.REVERTING, NodeReplacementPhase.ROLLED_BACK);
        assertThat(result.phases()).as("the original was never drained").doesNotContain(NodeReplacementPhase.DRAINING_OLD, NodeReplacementPhase.RETIRING_OLD);
        assertThat(result.voterViolations()).as(ROSTER_INVARIANT, 3, 4).isEmpty();
        assertThat(result.lostAckedWrites()).isEmpty();
        assertThat(installedVoters(awaitLeader())).as("the original's seat stays removed").doesNotContain(victim);
        assertThat(cluster.getNode(victim.id()).isPresent()).as("the original is running").isTrue();
    }

    /// B4: a provider that takes 40 s to create the node. The reconciler must not run the provision again while the first is
    /// pending, must not roll back, and the replacement completes with exactly one create.
    @Test
    @Timeout(900)
    void slowProvider_isCalledOnce_andTheReplacementStillCompletes() {
        var creates = new AtomicInteger();

        start(3, "rps", delegate -> new SlowCreateProvider(delegate, creates));
        var leader = awaitLeader();
        var victim = followerOf(leader).self();

        leader.nodeReplacementService().begin(victim, "").await(START_BOUND).onFailure(cause -> throwBecause(cause.message()));
        awaitTerminal(victim);

        assertThat(recordOf(victim).phase()).as("reason: %s", recordOf(victim).reason()).isEqualTo(NodeReplacementPhase.DONE);
        assertThat(creates.get()).as("one create for one replacement").isEqualTo(1);
        assertOldGone_newVotes(victim, 3);
    }

    /// The instrument can fail: a sampler that never reports a violation proves nothing. Here the electorate is shrunk ON
    /// PURPOSE (a plain reconfiguration to two members, no replacement involved) under the sampler a three-core replacement uses
    /// (three or four voters), and the sampler must report it.
    @Test
    @Timeout(300)
    void controlTheVoterSamplerReportsADeliberatelyShrunkElectorate() {
        start(3, "rpc");
        var leader = awaitLeader();
        var watch = Watch.replacing(this, 3);
        var kept = new ArrayList<>(installedVoters(leader));

        kept.remove(followerOf(leader).self());
        runtime(leader).reconfigure(new org.pragmatica.consensus.rabia.ClusterConfig(kept)).await(START_BOUND);
        awaitCondition("the electorate shrank to two", () -> installedVoters(leader).size() == 2);
        sleep(500);
        var result = watch.finish();

        assertThat(result.voterViolations()).as("the sampler saw the shrink").isNotEmpty();
        assertThat(result.voterViolations().getFirst()).contains("2 voters");
    }

    // ---- scenario plumbing -------------------------------------------------------------------------------------------

    private void start(int size, String prefix) {
        start(size, prefix, null);
    }

    private void start(int size,
                       String prefix,
                       java.util.function.Function<org.pragmatica.aether.environment.ComputeProvider, org.pragmatica.aether.environment.ComputeProvider> decorator) {
        cluster = EmberTestPorts.startedCluster(new EmberTestPorts.Block(EmberTestPorts.POOL_FIRST,
                                                                          EmberTestPorts.POOL_LAST,
                                                                          EmberTestPorts.POOL_STEP,
                                                                          2 * size + 4,
                                                                          MGMT_OFFSET,
                                                                          APP_HTTP_OFFSET),
                                                basePort -> {
                                                    var built = emberCluster(size, basePort, basePort + MGMT_OFFSET, basePort + APP_HTTP_OFFSET, prefix);

                                                    built.withComputeProviderDecorator(provider -> {
                                                        var used = decorator == null ? provider : decorator.apply(provider);

                                                        providerInUse = used;

                                                        return used;
                                                    });

                                                    return built;
                                                },
                                                START_BOUND);
    }

    /// Abrupt death: the node stops answering, with no SWIM leave. (`killNode` is `stop()`, a graceful departure.)
    private void blackhole(NodeId id) {
        blackholed.add(id.id());
        cluster.blackhole(id.id()).await(START_BOUND);
    }

    private List<AetherNode> live() {
        return cluster.allNodes().stream().filter(node -> !blackholed.contains(node.self().id())).toList();
    }

    private AetherNode awaitLeader() {
        var found = new AetherNode[1];

        awaitCondition("a leader is elected", () -> {
            found[0] = live().stream().filter(AetherNode::isLeader).findFirst().orElse(null);

            return found[0] != null;
        });

        return found[0];
    }

    private AetherNode followerOf(AetherNode leader) {
        return live().stream().filter(node -> !node.self().equals(leader.self())).findFirst().orElseThrow();
    }

    /// The newest committed record for `original` any node knows: nodes apply the leader's commits at slightly different
    /// moments, and a node that is dying or dead still holds its last, older view, so the highest epoch wins.
    private NodeReplacementValue recordOf(NodeId original) {
        return ReplacementSignal.newestRecordOnAnyNode(live(), original).or((NodeReplacementValue) null);
    }

    private void awaitTerminal(NodeId original) {
        awaitCondition("the replacement of " + original.id() + " reaches a terminal phase",
                       DONE_BOUND_MS,
                       () -> Option.option(recordOf(original)).filter(record -> isTerminal(record.phase())).isPresent());
    }

    private static boolean isTerminal(NodeReplacementPhase phase) {
        return phase == NodeReplacementPhase.DONE || phase == NodeReplacementPhase.ROLLED_BACK || phase == NodeReplacementPhase.FAILED_KEPT_BOTH;
    }

    private static int phaseIndex(NodeReplacementPhase phase) {
        return phase.ordinal();
    }

    /// Every voting node, not only the leader, settles on the replacement's roster: size n, the replacement in, the original out.
    /// A node that applies the last change a little later than the terminal commit is waited for, within a bound.
    private void assertFinalRosterHoldsTheReplacement(Watch watch, NodeId original) {
        var replacement = recordOf(original).replacement();

        awaitUpTo(60_000L, () -> watch.finalRosterFaults(original, replacement).isEmpty());
        assertThat(watch.finalRosterFaults(original, replacement)).as("final rosters: n voters, %s in, %s out", replacement.id(), original.id())
                                                                  .isEmpty();
    }

    private void assertOldGone_newVotes(NodeId old) {
        assertOldGone_newVotes(old, 3);
    }

    private void assertOldGone_newVotes(NodeId old, int size) {
        var survivor = awaitLeader();
        var replacement = recordOf(old).replacement();

        awaitCondition("the replacement votes and the old node does not", () -> installedVoters(survivor).contains(replacement) && !installedVoters(survivor).contains(old));
        assertThat(installedVoters(survivor)).hasSize(size);
        awaitCondition("the old node is gone from the cluster", () -> cluster.getNode(old.id()).isEmpty());
        assertThat(providerInUse).as("the compute provider was captured by start()").isNotNull();
        awaitCondition("the old instance is absent from the PROVIDER's listing (terminated, not merely out of the membership)",
                       () -> providerInUse.listInstances()
                                          .await()
                                          .map(listed -> listed.stream().noneMatch(instance -> instance.nodeId().filter(old.id()::equals).isPresent()))
                                          .or(false));
    }

    static Set<NodeId> installedVoters(AetherNode node) {
        return runtime(node).voterConfiguration().map(configuration -> Set.copyOf(configuration.members())).or(Set.of());
    }

    static RabiaNode<?> runtime(AetherNode node) {
        return Result.lift(() -> {
            var accessor = node.getClass().getDeclaredMethod("clusterNode");

            accessor.setAccessible(true);

            return (RabiaNode<?>) accessor.invoke(node);
        }).unwrap();
    }

    private static void throwBecause(String message) {
        throw new AssertionError(message);
    }

    private void awaitCondition(String what, BooleanSupplier condition) {
        awaitCondition(what, 120_000L, condition);
    }

    private void awaitCondition(String what, long boundMs, BooleanSupplier condition) {
        if (!awaitUpTo(boundMs, condition)) {
            throw new AssertionError("timed out waiting: " + what);
        }
    }

    /// Polls `condition` until it holds or `boundMs` passes; returns whether it held.
    private static boolean awaitUpTo(long boundMs, BooleanSupplier condition) {
        var deadline = System.currentTimeMillis() + boundMs;

        while (!condition.getAsBoolean()) {
            if (System.currentTimeMillis() > deadline) {
                return false;
            }
            sleep(250);
        }

        return true;
    }

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /// Samples the installed electorate of every voting node and keeps a writer committing, for the life of a replacement.
    ///
    /// The roster invariant (rabia.md :303, C-RV-3): every installed configuration differs from its predecessor (epoch e -> e+1) by
    /// exactly one voter, so a core replacement at size n installs n -> n+1 -> n, and a removed original never returns. A sample
    /// whose epoch is more than one past the node's previous sample skipped a configuration and cannot be checked as a step;
    /// `voterSteps` counts the steps that were checked.
    private static final class Watch {
        record Result(List<String> voterViolations,
                      List<String> lostAckedWrites,
                      int acked,
                      int voterSamples,
                      int voterSteps,
                      List<NodeReplacementPhase> phases) {}

        private final EmberNodeReplacementTest test;
        private final int expectedVoters;
        private final Set<Integer> allowedSizes;
        private final AtomicBoolean running = new AtomicBoolean(true);
        private final List<String> violations = new CopyOnWriteArrayList<>();
        private final List<AetherKey.LogLevelKey> acked = new CopyOnWriteArrayList<>();
        private final AtomicInteger sequence = new AtomicInteger();
        private final AtomicInteger voterSamples = new AtomicInteger();
        private final AtomicInteger voterSteps = new AtomicInteger();
        private final Map<NodeId, VoterConfiguration> lastSeen = new ConcurrentHashMap<>();
        private final List<NodeReplacementPhase> phases = new CopyOnWriteArrayList<>();
        private volatile NodeId watched;
        private Thread sampler;
        private Thread writer;

        private Watch(EmberNodeReplacementTest test, int expectedVoters, Set<Integer> allowedSizes) {
            this.test = test;
            this.expectedVoters = expectedVoters;
            this.allowedSizes = allowedSizes;
        }

        /// A core replacement at size n: every installed roster holds n or n+1 voters (add, then remove).
        static Watch replacing(EmberNodeReplacementTest test, int size) {
            return begin(new Watch(test, size, Set.of(size, size + 1)));
        }

        /// A core replacement at size n whose original crashed: every installed roster holds n-1, n or n+1 voters. O-1219-R: once
        /// membership commits the original dead it is removed before the replacement is added (n-1); an add that came first (n+1) is
        /// followed by that removal.
        static Watch replacingADeadOriginal(EmberNodeReplacementTest test, int size) {
            return begin(new Watch(test, size, Set.of(size - 1, size, size + 1)));
        }

        /// An electorate no command may touch: every installed roster holds exactly n voters.
        static Watch untouched(EmberNodeReplacementTest test, int size) {
            return begin(new Watch(test, size, Set.of(size)));
        }

        private static Watch begin(Watch watch) {
            watch.sampler = Thread.ofPlatform().daemon().start(watch::sample);
            watch.writer = Thread.ofPlatform().daemon().start(watch::write);

            return watch;
        }

        private void sample() {
            while (running.get()) {
                for (var node : new ArrayList<>(test.live())) {
                    runtime(node).voterConfiguration()
                                 .filter(configuration -> configuration.contains(node.self()))
                                 .onPresent(configuration -> look(node.self(), configuration));
                }
                Option.option(watched).onPresent(this::notePhase);
                sleep(50);
            }
        }

        private void look(NodeId self, VoterConfiguration configuration) {
            var voters = Set.copyOf(configuration.members());

            voterSamples.incrementAndGet();

            if (!allowedSizes.contains(voters.size())) {
                violations.add(self.id() + " installed " + voters.size() + " voters: " + voters);
            }

            Option.option(lastSeen.put(self, configuration))
                  .filter(previous -> previous.epoch() != configuration.epoch())
                  .onPresent(previous -> step(self, previous, configuration));
        }

        private void step(NodeId self, VoterConfiguration previous, VoterConfiguration next) {
            if (next.epoch() == previous.epoch() + 1) {
                voterSteps.incrementAndGet();
            }

            if (next.epoch() == previous.epoch() + 1 && changedVoters(previous, next) != 1) {
                violations.add(self.id() + " moved " + changedVoters(previous, next) + " voters in one change: epoch " + previous.epoch() + " "
                               + previous.members() + " -> epoch " + next.epoch() + " " + next.members());
            }

            Option.option(watched)
                  .filter(original -> !previous.contains(original) && next.contains(original))
                  .onPresent(original -> violations.add(self.id() + " re-installed the removed original " + original.id() + ": epoch "
                                                        + next.epoch() + " " + next.members()));
        }

        private static long changedVoters(VoterConfiguration previous, VoterConfiguration next) {
            return previous.members().stream().filter(voter -> !next.contains(voter)).count()
                   + next.members().stream().filter(voter -> !previous.contains(voter)).count();
        }

        /// Every live voting node whose installed roster is not the settled outcome of a core replacement: size n, the replacement
        /// in, the original out.
        List<String> finalRosterFaults(NodeId original, NodeId replacement) {
            return test.live()
                       .stream()
                       .filter(node -> installedVoters(node).contains(node.self()))
                       .filter(node -> !holdsTheReplacement(installedVoters(node), original, replacement))
                       .map(node -> node.self().id() + " installed " + installedVoters(node))
                       .toList();
        }

        private boolean holdsTheReplacement(Set<NodeId> voters, NodeId original, NodeId replacement) {
            return voters.size() == expectedVoters && voters.contains(replacement) && !voters.contains(original);
        }

        private void joinSampler() {
            try {
                sampler.join(2_000L);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }

        private void notePhase(NodeId original) {
            Option.option(test.recordOf(original))
                  .map(NodeReplacementValue::phase)
                  .filter(phase -> phases.isEmpty() || phases.getLast() != phase)
                  .onPresent(phases::add);
        }

        Watch watching(NodeId original) {
            watched = original;

            return this;
        }

        private void write() {
            while (running.get()) {
                var i = sequence.incrementAndGet();
                var key = new AetherKey.LogLevelKey("e1.write." + i);
                var value = new AetherValue.LogLevelValue("e1.write." + i, "INFO", System.currentTimeMillis());
                var leader = test.live().stream().filter(AetherNode::isLeader).findFirst().orElse(null);

                if (leader != null) {
                    var outcome = leader.<Object> apply(List.of(new KVCommand.Put<AetherKey, AetherValue>(key, value))).await(TimeSpan.timeSpan(5).seconds());

                    if (outcome.isSuccess()) {
                        acked.add(key);
                    }
                }
                sleep(100);
            }
        }

        Result finish() {
            running.set(false);
            joinSampler();
            // The sampler may have stopped between the terminal commit and its next look: note the phase once more, so the
            // phases reported are the phases the cluster reached.
            Option.option(watched).onPresent(this::notePhase);
            sleep(300);
            var finalLeader = test.awaitLeader();
            var lost = acked.stream().filter(key -> finalLeader.kvStore().get(key).isEmpty()).map(AetherKey.LogLevelKey::loggerName).toList();

            return new Result(List.copyOf(violations), lost, acked.size(), voterSamples.get(), voterSteps.get(), List.copyOf(phases));
        }
    }

    /// Delays every create by 40 s (a cloud VM boot) and counts the calls.
    private static final class SlowCreateProvider implements org.pragmatica.aether.environment.ComputeProvider {
        private final org.pragmatica.aether.environment.ComputeProvider delegate;
        private final AtomicInteger creates;

        SlowCreateProvider(org.pragmatica.aether.environment.ComputeProvider delegate, AtomicInteger creates) {
            this.delegate = delegate;
            this.creates = creates;
        }

        @Override public org.pragmatica.aether.environment.ProviderDefaults providerDefaults() {return delegate.providerDefaults();}

        @Override
        public org.pragmatica.lang.Promise<org.pragmatica.aether.environment.InstanceInfo> createFrom(org.pragmatica.aether.environment.ProvisionRequest request) {
            creates.incrementAndGet();

            return org.pragmatica.lang.Promise.<org.pragmatica.lang.Unit> promise(TimeSpan.timeSpan(40).seconds(), p -> p.succeed(org.pragmatica.lang.Unit.unit()))
                                              .flatMap(_ -> delegate.createFrom(request));
        }

        @Override public org.pragmatica.lang.Promise<org.pragmatica.lang.Unit> terminate(org.pragmatica.aether.environment.InstanceId instanceId) {return delegate.terminate(instanceId);}
        @Override public org.pragmatica.lang.Promise<List<org.pragmatica.aether.environment.InstanceInfo>> listInstances() {return delegate.listInstances();}
        @Override public org.pragmatica.lang.Promise<org.pragmatica.aether.environment.InstanceInfo> instanceStatus(org.pragmatica.aether.environment.InstanceId instanceId) {return delegate.instanceStatus(instanceId);}
    }

    /// A provider that reports a provision as successful but never boots a node: the replacement never joins.
    private static final class NeverBootsProvider implements org.pragmatica.aether.environment.ComputeProvider {
        private final org.pragmatica.aether.environment.ComputeProvider delegate;

        NeverBootsProvider(org.pragmatica.aether.environment.ComputeProvider delegate) {
            this.delegate = delegate;
        }

        @Override public org.pragmatica.aether.environment.ProviderDefaults providerDefaults() {return delegate.providerDefaults();}

        @Override
        public org.pragmatica.lang.Promise<org.pragmatica.aether.environment.InstanceInfo> createFrom(org.pragmatica.aether.environment.ProvisionRequest request) {
            return org.pragmatica.lang.Promise.<org.pragmatica.aether.environment.InstanceInfo> success(null);
        }

        @Override public org.pragmatica.lang.Promise<org.pragmatica.lang.Unit> terminate(org.pragmatica.aether.environment.InstanceId instanceId) {return delegate.terminate(instanceId);}
        @Override public org.pragmatica.lang.Promise<List<org.pragmatica.aether.environment.InstanceInfo>> listInstances() {return delegate.listInstances();}
        @Override public org.pragmatica.lang.Promise<org.pragmatica.aether.environment.InstanceInfo> instanceStatus(org.pragmatica.aether.environment.InstanceId instanceId) {return delegate.instanceStatus(instanceId);}
    }
}
