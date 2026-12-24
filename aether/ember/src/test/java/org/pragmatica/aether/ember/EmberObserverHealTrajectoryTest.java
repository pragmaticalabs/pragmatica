// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.ember;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.pragmatica.aether.deployment.cluster.CoreVoterReconciler;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.rabia.ClusterConfig;
import org.pragmatica.consensus.rabia.VoterConfiguration;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Unit;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.fail;

/// #4281: the heal-settles condition of [EmberObserverQuorumLossWiringTest], driven over the PRODUCTION
/// [CoreVoterReconciler] in both orders the two voter deaths can commit in, with no cluster. Five voters obs-1..obs-5 plus
/// the ready observer obs-6; obs-3 and obs-5 are killed; the leader obs-1 reconciles with desired 5 and voter floor 3. Once
/// the live count falls below 5, the leader's deficit provisioning starts a replacement core, which joins as ready.
///   - Winning order: obs-3 is down but its death not yet committed when obs-5 is removed, so the observer is added first
///     and obs-3 removed after: the roster passes through the four survivors until the replacement is seated.
///   - Losing order (CI job 157088344590): both deaths commit before the observer is added, both are removed first, and
///     from three voters the observer alone is no full selection of 5, so it waits for the replacement: the four survivors
///     are never installed, and the fixed point is the five live cores.
class EmberObserverHealTrajectoryTest {
    private static final int DESIRED = 5;
    private static final int FLOOR = 3;
    private static final int TICK_CAP = 20;
    private static final NodeId OBS_1 = node("obs-1");
    private static final NodeId OBS_2 = node("obs-2");
    private static final NodeId OBS_3 = node("obs-3");
    private static final NodeId OBS_4 = node("obs-4");
    private static final NodeId OBS_5 = node("obs-5");
    private static final NodeId OBSERVER = node("obs-6");
    private static final NodeId REPLACEMENT = node("aether-node-replacement");
    private static final Set<NodeId> SURVIVORS = Set.of(OBS_1, OBS_2, OBS_4, OBSERVER);

    @Test
    void losingOrder_bothDeathsCommitBeforeTheObserverIsAdded_theHealSettlesOnTheLiveCores() {
        var heal = Heal.heal();

        heal.settle(SURVIVORS, Set.of(OBS_3, OBS_5), Set.of(OBS_3, OBS_5));
        heal.settle(with(SURVIVORS, REPLACEMENT), Set.of(OBS_3, OBS_5), Set.of(OBS_3, OBS_5));

        assertThat(heal.trajectory()).as("the losing order never installs the four survivors")
                                     .noneMatch(step -> step.installed().equals(ids(SURVIVORS)));
        assertThat(heal.trajectory().getLast().installed()).as("the fixed point seats the five live cores")
                                                           .isEqualTo(ids(with(SURVIVORS, REPLACEMENT)));
        assertThat(heal.trajectory()).as("the heal-settles condition is met on the trajectory " + heal.trajectory())
                                     .anyMatch(EmberObserverHealTrajectoryTest::healed);
        assertHealedRejectsSeatedKilledVoter(heal.trajectory());
    }

    @Test
    void winningOrder_theObserverIsAddedBeforeTheSecondDeathCommits_theHealSettles() {
        var heal = Heal.heal();

        heal.settle(SURVIVORS, Set.of(OBS_3, OBS_5), Set.of(OBS_5));
        heal.settle(SURVIVORS, Set.of(OBS_3, OBS_5), Set.of(OBS_3, OBS_5));
        heal.settle(with(SURVIVORS, REPLACEMENT), Set.of(OBS_3, OBS_5), Set.of(OBS_3, OBS_5));

        assertThat(heal.trajectory()).as("the winning order passes through the four survivors")
                                     .anyMatch(step -> step.installed().equals(ids(SURVIVORS)));
        assertThat(heal.trajectory().getLast().installed()).as("the fixed point seats the five live cores")
                                                           .isEqualTo(ids(with(SURVIVORS, REPLACEMENT)));
        assertThat(heal.trajectory()).as("the heal-settles condition is met on the trajectory " + heal.trajectory())
                                     .anyMatch(EmberObserverHealTrajectoryTest::healed);
        assertHealedRejectsSeatedKilledVoter(heal.trajectory());
    }

    /// F1 (v4283a): `healed` is false on every step at which a killed voter is still seated in an installed roster, even when
    /// every live node installs the same roster; a predicate that merely drops non-live members before comparing accepts the
    /// winning order's {1,2,3,4,6}-installed / {1,2,4,6}-live step. The winning order must contain such a step.
    private static void assertHealedRejectsSeatedKilledVoter(List<Step> trajectory) {
        var seated = trajectory.stream().filter(EmberObserverHealTrajectoryTest::killedVoterSeated).toList();

        assertThat(seated).as("every step seating a killed voter is rejected by healed, on " + trajectory)
                          .noneMatch(EmberObserverHealTrajectoryTest::healed);
    }

    @Test
    void winningOrder_aStepSeatingAKilledVoterWhileItIsNotLive_isRejectedByHealed() {
        var heal = Heal.heal();

        heal.settle(SURVIVORS, Set.of(OBS_3, OBS_5), Set.of(OBS_5));

        assertThat(heal.trajectory()).as("the winning order seats the dead obs-3 while the live set is the survivors")
                                     .anyMatch(step -> step.live().equals(ids(SURVIVORS)) && step.installed().contains("obs-3"));
        assertHealedRejectsSeatedKilledVoter(heal.trajectory());
    }

    @Test
    void healed_anEmptyViewIsNotSettled() {
        assertThat(EmberObserverQuorumLossWiringTest.healed(Map.of(), OBSERVER.id())).isFalse();
    }

    @Test
    void healed_aViewWithoutTheObserverIsNotSettled() {
        var rosterWithoutObserver = Set.of("obs-1", "obs-2");

        assertThat(EmberObserverQuorumLossWiringTest.healed(Map.of("obs-1", rosterWithoutObserver, "obs-2", rosterWithoutObserver),
                                                            OBSERVER.id())).isFalse();
    }

    @Test
    void healed_aViewWithTheObserverSeatedOnEveryLiveNodeIsSettled() {
        var roster = Set.of("obs-1", "obs-6");

        assertThat(EmberObserverQuorumLossWiringTest.healed(Map.of("obs-1", roster, "obs-6", roster), OBSERVER.id())).isTrue();
    }

    private static boolean healed(Step step) {
        return EmberObserverQuorumLossWiringTest.healed(step.installedByNode(), OBSERVER.id());
    }

    private static boolean killedVoterSeated(Step step) {
        return step.installed().contains(OBS_3.id()) || step.installed().contains(OBS_5.id());
    }

    /// One reconciler tick's outcome: the live cores at that tick and the roster every one of them installs.
    record Step(Set<String> live, Set<String> installed) {
        static Step step(Set<NodeId> live, VoterConfiguration installed) {
            return new Step(ids(live), ids(Set.copyOf(installed.members())));
        }

        /// The rosters the wiring test's poll reads: each live node holds the one installed roster.
        Map<String, Set<String>> installedByNode() {
            return live.stream().collect(Collectors.toUnmodifiableMap(id -> id, _ -> installed));
        }
    }

    /// The leader obs-1's reconciler over a roster that installs each requested change at once; `live` are the ready cores,
    /// `failed` the voters with evidence of failure, `dead` the voters whose death has committed.
    record Heal(AtomicReference<VoterConfiguration> roster,
                AtomicReference<Set<NodeId>> live,
                AtomicReference<Set<NodeId>> failed,
                AtomicReference<Set<NodeId>> dead,
                List<Step> trajectory,
                CoreVoterReconciler reconciler) {
        static Heal heal() {
            var roster = new AtomicReference<>(VoterConfiguration.voterConfiguration(0, List.of(OBS_1, OBS_2, OBS_3, OBS_4, OBS_5))
                                                                 .unwrap());
            var live = new AtomicReference<Set<NodeId>>(Set.of());
            var failed = new AtomicReference<Set<NodeId>>(Set.of());
            var dead = new AtomicReference<Set<NodeId>>(Set.of());
            var reconciler = CoreVoterReconciler.coreVoterReconciler(OBS_1,
                                                                     () -> true,
                                                                     () -> true,
                                                                     () -> Option.some(roster.get()),
                                                                     () -> Option.some(roster.get()),
                                                                     () -> DESIRED,
                                                                     live::get,
                                                                     Map::of,
                                                                     Set::of,
                                                                     failed::get,
                                                                     dead::get,
                                                                     () -> FLOOR,
                                                                     next -> install(roster, next));

            return new Heal(roster, live, failed, dead, new ArrayList<>(), reconciler);
        }

        /// Ticks the reconciler until it requests no further change, recording the roster after every tick.
        void settle(Set<NodeId> liveCores, Set<NodeId> failedVoters, Set<NodeId> deadVoters) {
            live.set(liveCores);
            failed.set(failedVoters);
            dead.set(deadVoters);

            for (var tick = 0; tick < TICK_CAP; tick++) {
                var before = roster.get();

                reconciler.reconcile().await();
                trajectory.add(Step.step(liveCores, roster.get()));

                if (roster.get().equals(before)) {
                    return;
                }
            }
            fail("still reconfiguring after %d ticks: %s", TICK_CAP, trajectory);
        }

        private static Promise<Unit> install(AtomicReference<VoterConfiguration> roster, ClusterConfig next) {
            roster.updateAndGet(current -> current.successor(next));

            return Promise.unitPromise();
        }
    }

    private static Set<NodeId> with(Set<NodeId> nodes, NodeId joiner) {
        return Stream.concat(nodes.stream(), Stream.of(joiner)).collect(Collectors.toUnmodifiableSet());
    }

    private static Set<String> ids(Set<NodeId> nodes) {
        return nodes.stream().map(NodeId::id).collect(Collectors.toUnmodifiableSet());
    }

    private static NodeId node(String id) {
        return NodeId.nodeId(id).unwrap();
    }
}
