// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.cluster;

import org.junit.jupiter.api.Test;
import org.pragmatica.aether.slice.kvstore.AetherKey.NodeReplacementKey;
import org.pragmatica.aether.slice.kvstore.AetherValue.NodeReplacementPhase;
import org.pragmatica.aether.slice.kvstore.AetherValue.NodeReplacementValue;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.rabia.ClusterConfig;
import org.pragmatica.consensus.rabia.ReconfigurationCommand;
import org.pragmatica.consensus.rabia.VoterConfiguration;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Unit;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

/// Invariant OneVoterPerChange (lane rab-rv1, ruling C-RPLAN-2 and its addendum; spec rabia.md:303 `validReconfigRequest`,
/// T-24a/b): every `ClusterConfig` the reconciler hands to `reconfigure` differs from the installed roster by exactly one
/// NodeId, retains the target majority over the installed roster, and is issued only while `settled` equals `installed`.
/// A swap and a heal are add-then-remove (the add first, the remove only after the add's epoch is installed); growth and
/// trim move one voter per command.
///
/// Every test drives the real `reconcile()` through the real factory. The fake engine installs the successor of a command at
/// the epoch the command named (the real `ReconfigurationCommand#successorOf`), so each step runs in production order.
class CoreVoterOneVoterPerChangeTest {
    private static final NodeId A = new NodeId("a");
    private static final NodeId B = new NodeId("b");
    private static final NodeId C = new NodeId("c");
    private static final NodeId D = new NodeId("d");
    private static final NodeId E = new NodeId("e");
    private static final NodeId F = new NodeId("f");
    private static final int TICK_CAP = 10;

    /// One command as the engine saw it: the roster installed when it was issued and the target it carried.
    private record Issued(VoterConfiguration installedThen, Set<NodeId> target) {
        int delta() {
            var installedIds = Set.copyOf(installedThen.members());
            var added = new HashSet<>(target);
            var removed = new HashSet<>(installedIds);

            added.removeAll(installedIds);
            removed.removeAll(target);

            return added.size() + removed.size();
        }

        boolean retainsTargetMajority() {
            return ReconfigurationCommand.reconfigurationCommand(installedThen.epoch(), new ClusterConfig(List.copyOf(target)))
                                         .retainsTargetMajority(installedThen);
        }

        String shape() {
            return "e" + installedThen.epoch() + "->" + ids(target);
        }
    }

    /// The reconciler under test plus a fake engine: commands are recorded and applied the way the engine applies a command
    /// whose base epoch is current. With `enforceOneVoter` the engine also refuses (silently, as T-24b does) any target that is
    /// not exactly one voter away, which is what the engine's `validReconfigRequest` will do once RJ4 lands.
    private static final class World {
        final AtomicReference<VoterConfiguration> installed;
        final AtomicReference<Option<VoterConfiguration>> settled;
        final List<Issued> issued = new ArrayList<>();
        final CoreVoterReconciler reconciler;
        boolean autoSettle = true;
        boolean enforceOneVoter = false;

        World(NodeId self, List<NodeId> roster, int desired, Set<NodeId> ready, Set<NodeId> failed, Map<NodeId, NodeId> swaps) {
            this(self, roster, desired, ready, failed, () -> swaps, Set::of);
        }

        /// The pairings as production reads them: through the replacement index the planner's records are mirrored into.
        World(NodeId self, List<NodeId> roster, int desired, Set<NodeId> ready, Set<NodeId> failed, NodeReplacementIndex index) {
            this(self, roster, desired, ready, failed, index::voterSwaps, index::replacedOriginals);
        }

        private World(NodeId self,
                      List<NodeId> roster,
                      int desired,
                      Set<NodeId> ready,
                      Set<NodeId> failed,
                      Supplier<Map<NodeId, NodeId>> swaps,
                      Supplier<Set<NodeId>> replacedOriginals) {
            installed = new AtomicReference<>(new VoterConfiguration(0, new ClusterConfig(roster)));
            settled = new AtomicReference<>(Option.some(installed.get()));
            reconciler = CoreVoterReconciler.coreVoterReconciler(self,
                                                                 () -> installed.get().contains(self),
                                                                 () -> Option.some(installed.get()),
                                                                 settled::get,
                                                                 () -> desired,
                                                                 () -> ready,
                                                                 swaps,
                                                                 replacedOriginals,
                                                                 () -> failed,
                                                                 this::engine);
        }

        Promise<Unit> engine(ClusterConfig config) {
            var current = installed.get();
            var command = ReconfigurationCommand.reconfigurationCommand(current.epoch(), config);
            var request = new Issued(current, Set.copyOf(config.members()));

            issued.add(request);

            if (!enforceOneVoter || request.delta() == 1) {
                command.successorOf(current).onPresent(this::install);
            }

            return Promise.unitPromise();
        }

        void install(VoterConfiguration next) {
            installed.set(next);
            settled.set(autoSettle ? Option.some(next) : Option.none());
        }

        void tick() {
            reconciler.reconcile().await();
        }

        /// Ticks until a tick issues nothing (quiescent) or the cap is reached.
        World drive() {
            for (var tick = 0; tick < TICK_CAP; tick++) {
                var before = issued.size();

                tick();

                if (issued.size() == before) {
                    break;
                }
            }

            return this;
        }

        List<String> shapes() {
            return issued.stream().map(Issued::shape).toList();
        }

        Set<NodeId> finalRoster() {
            return Set.copyOf(installed.get().members());
        }
    }

    private static String ids(Set<NodeId> nodes) {
        return nodes.stream().map(NodeId::id).sorted().collect(Collectors.joining(",", "{", "}"));
    }

    private static void assertOneVoterPerChange(World world) {
        assertThat(world.issued).as("the path must issue at least one command").isNotEmpty();
        assertThat(world.issued).as("every command differs from the installed roster by exactly one voter: %s", world.shapes())
                                .allSatisfy(command -> assertThat(command.delta()).as(command.shape()).isEqualTo(1));
        assertThat(world.issued).as("every command retains the target majority over the installed roster: %s", world.shapes())
                                .allSatisfy(command -> assertThat(command.retainsTargetMajority()).as(command.shape()).isTrue());
    }

    // ---- F1 swap (ruling): {a,b,c}, swap c->d, d ready ------------------------------------------------------------------

    private static World swapCForD() {
        return new World(A, List.of(A, B, C), 3, Set.of(A, B, C, D), Set.of(), Map.of(C, D));
    }

    @Test
    void swap_isAddAtEpochE_thenRemoveAtEpochEPlus1_neverOneTwoVoterTarget() {
        var world = swapCForD().drive();

        assertThat(world.shapes()).as("the add first, the remove only after the add's epoch is installed")
                                  .containsExactly("e0->{a,b,c,d}", "e1->{a,b,d}");
        assertThat(world.finalRoster()).containsExactlyInAnyOrder(A, B, D);
    }

    @Test
    void swap_everyCommandChangesOneVoter() {
        assertOneVoterPerChange(swapCForD().drive());
    }

    /// The engine as RJ4 will make it refuses a two-voter target at T-24b without any signal: the swap must still complete.
    @Test
    void swap_completesAgainstAnEngineThatRefusesTwoVoterTargets() {
        var world = swapCForD();

        world.enforceOneVoter = true;
        world.drive();

        assertThat(world.finalRoster()).as("the swap is not stalled by T-24b; commands: %s", world.shapes())
                                       .containsExactlyInAnyOrder(A, B, D);
    }

    // ---- F5 serial gate: stays green at base and after part B -----------------------------------------------------------

    @Test
    void serial_noSecondCommandWhileTheInstalledRosterIsNotSettled() {
        var world = swapCForD();

        world.autoSettle = false;
        world.drive();
        for (var tick = 0; tick < 5; tick++) {
            world.tick();
        }

        assertThat(world.issued).as("one command, then nothing until settled == installed: %s", world.shapes()).hasSize(1);
    }

    // ---- F2 heal: {a,b,c}, c failed, d ready -----------------------------------------------------------------------------

    private static World healCWithD() {
        return new World(A, List.of(A, B, C), 3, Set.of(A, B, D), Set.of(C), Map.of());
    }

    @Test
    void heal_isAddThenRemove_endingAtTheHealedRoster() {
        var world = healCWithD().drive();

        assertThat(world.shapes()).containsExactly("e0->{a,b,c,d}", "e1->{a,b,d}");
        assertThat(world.finalRoster()).containsExactlyInAnyOrder(A, B, D);
    }

    @Test
    void heal_everyCommandChangesOneVoter() {
        assertOneVoterPerChange(healCWithD().drive());
    }

    /// N=3 dead-voter heal (addendum): the intermediate roster {a,b,c,d} keeps a quorum without the dead c, and c's removal is
    /// issued only after the add is installed.
    @Test
    void heal_deadVoterAtThree_intermediateRosterKeepsQuorum_andTheRemovalFollowsTheInstalledAdd() {
        var world = healCWithD();

        world.autoSettle = false;
        world.tick();

        var intermediate = world.installed.get();
        var live = intermediate.members().stream().filter(node -> !Set.of(C).contains(node)).toList();

        assertThat(ids(world.finalRoster())).as("the first command is the add of d, c still seated").isEqualTo("{a,b,c,d}");
        assertThat(live.size()).as("live voters %s of intermediate %s", live, intermediate.members())
                               .isGreaterThanOrEqualTo(intermediate.quorumSize());

        world.tick();
        assertThat(world.issued).as("the removal waits while the add is not settled").hasSize(1);

        world.settled.set(Option.some(world.installed.get()));
        world.tick();

        assertThat(world.issued).hasSize(2);
        assertThat(world.issued.get(1).installedThen().members()).as("the remove is issued on the roster that already holds d")
                                                                 .containsExactlyInAnyOrder(A, B, C, D);
        assertThat(world.issued.get(1).target()).containsExactlyInAnyOrder(A, B, D);
    }

    // ---- F3 growth: {a,b,c} -> five ---------------------------------------------------------------------------------------

    private static World growToFive() {
        return new World(A, List.of(A, B, C), 5, Set.of(A, B, C, D, E), Set.of(), Map.of());
    }

    @Test
    void growth_everyCommandChangesOneVoter() {
        assertOneVoterPerChange(growToFive().drive());
    }

    @Test
    void growth_addsOneVoterPerCommand_untilTheDesiredSize() {
        var world = growToFive().drive();

        assertThat(world.issued).as("two steps: %s", world.shapes()).hasSize(2);
        assertThat(world.finalRoster()).containsExactlyInAnyOrder(A, B, C, D, E);
    }

    // ---- F4 trim: five -> three -------------------------------------------------------------------------------------------

    private static World trimToThree() {
        return new World(A, List.of(A, B, C, D, E), 3, Set.of(A, B, C, D, E), Set.of(), Map.of());
    }

    @Test
    void trim_everyCommandChangesOneVoter() {
        assertOneVoterPerChange(trimToThree().drive());
    }

    @Test
    void trim_removesOneVoterPerCommand_untilTheDesiredSize() {
        var world = trimToThree().drive();

        assertThat(world.issued).as("two steps: %s", world.shapes()).hasSize(2);
        assertThat(world.finalRoster()).containsExactlyInAnyOrder(A, B, C);
    }

    // ---- F6 N+1 roster after the add (the verifier's attack) ---------------------------------------------------------------

    /// The add landed, then d died while the pairing c->d is still authorized: the roster {a,b,c,d} must return to an odd
    /// roster by one removal, not stall behind the shrink-during-a-swap refusal.
    @Test
    void evenRosterAfterTheAdd_dyingReplacement_withThePairingStillAuthorized_isRemovedInOneStep() {
        var world = new World(A, List.of(A, B, C, D), 3, Set.of(A, B, C), Set.of(D), Map.of(C, D));

        world.drive();

        assertThat(world.shapes()).as("one removal of d, then quiet").containsExactly("e0->{a,b,c}");
        assertOneVoterPerChange(world);
    }

    /// Control, same roster with the pairing already cleared: the plain trim removes the dead voter in one step.
    @Test
    void evenRosterAfterTheAdd_dyingReplacement_withThePairingCleared_isRemovedInOneStep() {
        var world = new World(A, List.of(A, B, C, D), 3, Set.of(A, B, C), Set.of(D), Map.of());

        world.drive();

        assertThat(world.shapes()).containsExactly("e0->{a,b,c}");
        assertOneVoterPerChange(world);
    }

    /// The add landed and d lives: the pairing's original c leaves, one removal, not a stall.
    @Test
    void evenRosterAfterTheAdd_liveReplacement_removesTheOriginal() {
        var world = new World(A, List.of(A, B, C, D), 3, Set.of(A, B, C, D), Set.of(), Map.of(C, D));

        world.drive();

        assertThat(world.shapes()).containsExactly("e0->{a,b,d}");
        assertOneVoterPerChange(world);
    }

    /// Acceptance through `reconcile()`, tick by tick from {a,b,c}: the swap c->d adds d, then d dies before the removal
    /// with the pairing still authorized. The N+1 roster heals d out and the final roster is the original {a,b,c}.
    @Test
    void swap_replacementDiesAfterTheAdd_isHealedFromNPlus1_toTheOriginalRoster() {
        var ready = new HashSet<>(Set.of(A, B, C, D));
        var failed = new HashSet<NodeId>();
        var world = new World(A, List.of(A, B, C), 3, ready, failed, Map.of(C, D));

        world.tick();
        ready.remove(D);
        failed.add(D);
        world.drive();

        assertThat(world.shapes()).as("the add, then the dead replacement removed").containsExactly("e0->{a,b,c,d}", "e1->{a,b,c}");
        assertThat(world.finalRoster()).containsExactlyInAnyOrder(A, B, C);
        assertOneVoterPerChange(world);
    }

    /// ENFORCER for C-RV-3 (CTO 2026-12-17): the desired size grows 3->5 at {a,b,c,d}, the swap c->d with its add committed.
    /// The stand-in leaver c is removed first, whatever the desired size; growth then adds one voter per settled change and
    /// never re-seats c.
    @Test
    void desiredGrowthDuringAPostAddSwap_removesTheStandInFirst_thenGrowsOneVoterPerChange() {
        var world = new World(A, List.of(A, B, C, D), 5, Set.of(A, B, C, D, E, F), Set.of(), pairingCForDIn(NodeReplacementPhase.SWAPPING)).drive();

        assertThat(world.shapes()).as("the stand-in leaves before growth fills")
                                  .containsExactly("e0->{a,b,d}", "e1->{a,b,d,e}", "e2->{a,b,d,e,f}");
        assertThat(world.finalRoster()).containsExactlyInAnyOrder(A, B, D, E, F);
        assertOneVoterPerChange(world);
    }

    // ---- F7 leader swap (#1543 E): the leader's own seat -----------------------------------------------------------------

    private static World leaderSwapAForD() {
        return new World(A, List.of(A, B, C), 3, Set.of(A, B, C, D), Set.of(), Map.of(A, D));
    }

    @Test
    void leaderSwap_isAddFirst_thenRemoveOfTheLeader() {
        var world = leaderSwapAForD().drive();

        assertThat(world.shapes()).as("add d while a still leads; a leaves only on the next epoch")
                                  .containsExactly("e0->{a,b,c,d}", "e1->{b,c,d}");
        assertThat(world.finalRoster()).containsExactlyInAnyOrder(B, C, D);
    }

    @Test
    void leaderSwap_everyCommandChangesOneVoter() {
        assertOneVoterPerChange(leaderSwapAForD().drive());
    }

    // ---- C-RV-2 (CTO 2026-12-17): a removed VoterId never returns (rabia.md:434) -------------------------------------------

    /// The swap c->d has removed c: {a,b,d} is installed and c is still alive and READY. The pairing's record is in `phase`.
    private static NodeReplacementIndex pairingCForDIn(NodeReplacementPhase phase) {
        var index = NodeReplacementIndex.nodeReplacementIndex();

        index.put(new NodeReplacementKey(C), new NodeReplacementValue(D, "core", phase, 0L));
        return index;
    }

    /// ENFORCER for C-RV-2: a revert requested after the remove (REVERTING), or the canary that would have requested it
    /// failing, never re-adds the removed original c. The dead replacement d is an ordinary dead voter: the heal adds the
    /// ready newcomer e, then removes d.
    @Test
    void revertAfterTheRemove_neverReAddsTheRemovedOriginal_andTheDeadReplacementIsHealed() {
        for (var phase : List.of(NodeReplacementPhase.CANARY, NodeReplacementPhase.REVERTING, NodeReplacementPhase.FAILED_KEPT_BOTH)) {
            var world = new World(A, List.of(A, B, D), 3, Set.of(A, B, C, E), Set.of(D), pairingCForDIn(phase)).drive();

            assertThat(world.issued).as("%s: c is never added back: %s", phase, world.shapes())
                                    .noneMatch(command -> command.target().contains(C));
            assertThat(world.shapes()).as(phase.name()).containsExactly("e0->{a,b,d,e}", "e1->{a,b,e}");
            assertThat(world.finalRoster()).as(phase.name()).containsExactlyInAnyOrder(A, B, E);
        }
    }

    /// The revert requested after the remove with the replacement healthy: nothing to heal, and c is not swapped back in.
    @Test
    void revertAfterTheRemove_withALiveReplacement_issuesNothing() {
        var world = new World(A, List.of(A, B, D), 3, Set.of(A, B, C, D), Set.of(), pairingCForDIn(NodeReplacementPhase.REVERTING)).drive();

        assertThat(world.shapes()).as("the removed original is refused, not re-seated").isEmpty();
        assertThat(world.finalRoster()).containsExactlyInAnyOrder(A, B, D);
    }
}
