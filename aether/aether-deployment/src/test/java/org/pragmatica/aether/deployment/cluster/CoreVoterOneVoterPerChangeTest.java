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
/// A swap and the heal of a live leaver are add-then-remove (the add first, the remove only after the add's epoch is
/// installed); the heal of a committed-dead voter is remove-then-add (O-1219-R); growth and trim move one voter per command.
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
    private static final NodeId G = new NodeId("g");
    private static final int TICK_CAP = 10;
    /// The configured minimum voter count (C-RAB-R1 (2); production: `TopologyAssembly.DEFAULT_VOTER_FLOOR`).
    private static final int FLOOR = 3;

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
        final Set<NodeId> committedDead;
        boolean autoSettle = true;
        boolean enforceOneVoter = false;

        World(NodeId self, List<NodeId> roster, int desired, Set<NodeId> ready, Set<NodeId> failed, Map<NodeId, NodeId> swaps) {
            this(self, roster, desired, ready, failed, Set.of(), () -> swaps, Set::of);
        }

        /// The pairings as production reads them: through the replacement index the planner's records are mirrored into.
        World(NodeId self, List<NodeId> roster, int desired, Set<NodeId> ready, Set<NodeId> failed, NodeReplacementIndex index) {
            this(self, roster, desired, ready, failed, Set.of(), index::voterSwaps, index::replacedOriginals);
        }

        /// `committedDead` are voters whose death membership has committed (O-1219-R). Production's `failed` holds every one
        /// of them too (a membership Dead verdict is evidence of failure), so the world adds them to `failed` as well.
        World(NodeId self, List<NodeId> roster, int desired, Set<NodeId> ready, Set<NodeId> failed, Set<NodeId> committedDead) {
            this(self, roster, desired, ready, union(failed, committedDead), committedDead, Map::of, Set::of);
        }

        /// `failed` is the reconciler's failed set exactly as given: a row whose committed-dead voter is absent from it models a leader
        /// whose `FailedVoterEvidence` lags the committed ledger.
        private World(NodeId self,
                      List<NodeId> roster,
                      int desired,
                      Set<NodeId> ready,
                      Set<NodeId> failed,
                      Set<NodeId> committedDead,
                      Supplier<Map<NodeId, NodeId>> swaps,
                      Supplier<Set<NodeId>> replacedOriginals) {
            installed = new AtomicReference<>(new VoterConfiguration(0, new ClusterConfig(roster)));
            settled = new AtomicReference<>(Option.some(installed.get()));
            this.committedDead = committedDead;
            reconciler = CoreVoterReconciler.coreVoterReconciler(self,
                                                                 () -> installed.get().contains(self),
                                                                 () -> true,
                                                                 () -> Option.some(installed.get()),
                                                                 settled::get,
                                                                 () -> desired,
                                                                 () -> ready,
                                                                 swaps,
                                                                 replacedOriginals,
                                                                 () -> failed,
                                                                 () -> committedDead,
                                                                 () -> FLOOR,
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

    private static Set<NodeId> union(Set<NodeId> left, Set<NodeId> right) {
        var all = new HashSet<>(left);

        all.addAll(right);
        return Set.copyOf(all);
    }

    /// O-1219-R: no command adds a voter while a voter whose death membership has committed still holds a seat.
    private static void assertNoAddWhileACommittedDeadVoterHoldsASeat(World world) {
        assertThat(world.issued).as("adds while a committed-dead voter holds a seat: %s", world.shapes())
                                .noneMatch(command -> command.installedThen().members().stream().anyMatch(world.committedDead::contains)
                                                      && !command.installedThen().members().containsAll(command.target()));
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

    // ---- F2 heal: {a,b,c}, c dead (committed), d ready --------------------------------------------------------------------

    private static World healCWithD() {
        return new World(A, List.of(A, B, C), 3, Set.of(A, B, D), Set.of(C), Set.of(C));
    }

    /// Flipped by O-1219-R (was add-then-remove, C-RPLAN-2 addendum): the dead c is removed first, then d is added.
    @Test
    void heal_isRemoveThenAdd_endingAtTheHealedRoster() {
        var world = healCWithD().drive();

        assertThat(world.shapes()).as("O-1219-R").containsExactly("e0->{a,b}", "e1->{a,b,d}");
        assertThat(world.finalRoster()).containsExactlyInAnyOrder(A, B, D);
    }

    @Test
    void heal_everyCommandChangesOneVoter() {
        assertOneVoterPerChange(healCWithD().drive());
    }

    /// N=3 dead-voter heal (addendum, flipped by O-1219-R and the corrected count): the intermediate roster {a,b} is two
    /// voters, both alive, quorum 2 of 2, and d's add is issued only after the remove is installed and settled.
    @Test
    void heal_deadVoterAtThree_intermediateRosterKeepsQuorumTwoOfTwo_andTheAddFollowsTheInstalledRemove() {
        var world = healCWithD();

        world.autoSettle = false;
        world.tick();

        var intermediate = world.installed.get();
        var live = intermediate.members().stream().filter(node -> !Set.of(C).contains(node)).toList();

        assertThat(ids(world.finalRoster())).as("O-1219-R: the first command is the remove of the dead c").isEqualTo("{a,b}");
        assertThat(live.size()).as("live voters %s of intermediate %s", live, intermediate.members())
                               .isGreaterThanOrEqualTo(intermediate.quorumSize());
        assertThat(intermediate.quorumSize()).as("quorum 2 of 2").isEqualTo(2);

        world.tick();
        assertThat(world.issued).as("the add waits while the remove is not settled").hasSize(1);

        world.settled.set(Option.some(world.installed.get()));
        world.tick();

        assertThat(world.issued).hasSize(2);
        assertThat(world.issued.get(1).installedThen().members()).as("the add is issued on the roster that no longer holds c")
                                                                 .containsExactlyInAnyOrder(A, B);
        assertThat(world.issued.get(1).target()).containsExactlyInAnyOrder(A, B, D);
    }

    // ---- O-1219-R (owner 2026-12-19), C-RAB-R1: a committed-dead voter is removed before its replacement is added -----------

    /// The note's N=3 case: {a,b,c}, c committed dead, d ready. The first command removes c (2 voters, both alive, quorum 2);
    /// only then is d added. The roster never counts a catching-up voter in a quorum the live voters cannot reach.
    @Test
    void removeFirst_deadVoterAtThree_withAReadyReplacement_removesThenAdds() {
        var world = new World(A, List.of(A, B, C), 3, Set.of(A, B, D), Set.of(), Set.of(C)).drive();

        assertNoAddWhileACommittedDeadVoterHoldsASeat(world);
        assertThat(world.shapes()).as("O-1219-R: remove c, then add d").containsExactly("e0->{a,b}", "e1->{a,b,d}");
        assertOneVoterPerChange(world);
    }

    /// N=5 with c and d committed dead, f and g ready: both removals come before any add, one voter per command, ending at 5.
    @Test
    void removeFirst_twoDeadVotersAtFive_withReadyReplacements_removesBothBeforeAnyAdd() {
        var world = new World(A, List.of(A, B, C, D, E), 5, Set.of(A, B, E, F, G), Set.of(), Set.of(C, D)).drive();

        assertNoAddWhileACommittedDeadVoterHoldsASeat(world);
        assertThat(world.shapes()).as("O-1219-R: two removals, then two adds")
                                  .containsExactly("e0->{a,b,d,e}", "e1->{a,b,e}", "e2->{a,b,e,f}", "e3->{a,b,e,f,g}");
        assertThat(world.finalRoster()).containsExactlyInAnyOrder(A, B, E, F, G);
        assertOneVoterPerChange(world);
    }

    /// C-RAB-R1 (2): N=5 with c and d committed dead and no spare core: both are removed without a replacement, ending at
    /// the floor of 3 voters, all alive.
    @Test
    void removeFirst_twoDeadVotersAtFive_withoutACandidate_shrinksToThree() {
        var world = new World(A, List.of(A, B, C, D, E), 5, Set.of(A, B, E), Set.of(), Set.of(C, D)).drive();

        assertThat(world.shapes()).as("C-RAB-R1 (2): two removals, no add").containsExactly("e0->{a,b,d,e}", "e1->{a,b,e}");
        assertThat(world.finalRoster()).containsExactlyInAnyOrder(A, B, E);
        assertOneVoterPerChange(world);
    }

    /// O-1219-R, the even roster: N=5 with only c committed dead and no spare core. Removing c leaves 4 voters; the even-roster
    /// branch of the removal step must not then trim a live voter to reach 3. The next step would be an add, and with no
    /// candidate nothing is issued.
    @Test
    void removeFirst_oneDeadVoterAtFive_withoutACandidate_leavesFourLiveVoters_andTrimsNoLiveVoter() {
        var world = new World(A, List.of(A, B, C, D, E), 5, Set.of(A, B, D, E), Set.of(), Set.of(C)).drive();

        assertThat(world.shapes()).as("O-1219-R: one removal, no live trim").containsExactly("e0->{a,b,d,e}");
        assertThat(world.finalRoster()).containsExactlyInAnyOrder(A, B, D, E);
    }

    /// C-RAB-R1 (2), the floor: N=3 with c committed dead and no candidate. Removing c would leave 2 voters below the floor
    /// of 3 with no replacement, so c keeps its seat and nothing is issued.
    @Test
    void removeFirst_deadVoterAtThree_withoutACandidate_isNotShrunkBelowTheFloor() {
        var world = new World(A, List.of(A, B, C), 3, Set.of(A, B), Set.of(), Set.of(C)).drive();

        assertThat(world.shapes()).as("C-RAB-R1 (2): no shrink below the floor").isEmpty();
        assertThat(world.finalRoster()).containsExactlyInAnyOrder(A, B, C);
    }

    /// C-RAB-R1 clarification: d is admitted but not caught up, so it is not in the ready set (production: READY means
    /// local ConsensusActive, NodeReportedState). c is not removed below the floor. Readiness is checked AT the remove: once
    /// d catches up, c is removed and then d is added.
    @Test
    void removeFirst_deadVoterAtThree_replacementAdmittedButNotCaughtUp_removesNothingUntilItIsReady() {
        var ready = new HashSet<>(Set.of(A, B));
        var world = new World(A, List.of(A, B, C), 3, ready, Set.of(), Set.of(C)).drive();

        assertThat(world.shapes()).as("C-RAB-R1 clarification: no remove while d is not caught up").isEmpty();

        ready.add(D);
        world.drive();

        assertNoAddWhileACommittedDeadVoterHoldsASeat(world);
        assertThat(world.shapes()).as("caught up: remove c, then add d").containsExactly("e0->{a,b}", "e1->{a,b,d}");
    }

    /// C-RAB-R1 (2): a voter only suspected (observed not READY, stuck SYNCING, a local timeout: all land in `failed`) with no
    /// committed death is not removed first; it keeps the add-first heal.
    @Test
    void suspectedVoter_withoutACommittedDeath_staysAddFirst() {
        var world = new World(A, List.of(A, B, C), 3, Set.of(A, B, D), Set.of(C), Set.of()).drive();

        assertThat(world.shapes()).as("suspicion is not death: add d, then remove c").containsExactly("e0->{a,b,c,d}", "e1->{a,b,d}");
        assertOneVoterPerChange(world);
    }

    /// Control: a Departing voter (membership Departing is in `failed`) is live, not committed dead: add-first.
    @Test
    void departingVoter_staysAddFirst() {
        var world = new World(A, List.of(A, B, C, D, E), 5, Set.of(A, B, D, E, F), Set.of(C), Set.of()).drive();

        assertThat(world.shapes()).as("a live leaver: add f, then remove c").containsExactly("e0->{a,b,c,d,e,f}", "e1->{a,b,d,e,f}");
        assertOneVoterPerChange(world);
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

    /// O-1219-R with a swap whose ORIGINAL is committed dead before the add: c leaves first, then the replacement d is added,
    /// and the pairing's own state (c out, d in) is what ends the swap (C-RV-1, C-RV-3). c, once out, is never re-added.
    @Test
    void swap_originalCommittedDeadBeforeTheAdd_isRemovedFirst_thenTheReplacementIsAdded() {
        var index = NodeReplacementIndex.nodeReplacementIndex();

        index.put(new NodeReplacementKey(C), new NodeReplacementValue(D, "core", NodeReplacementPhase.SWAPPING, 0L));

        var world = new World(A, List.of(A, B, C), 3, Set.of(A, B, D), Set.of(C), Set.of(C), index::voterSwaps, index::replacedOriginals).drive();

        assertNoAddWhileACommittedDeadVoterHoldsASeat(world);
        assertThat(world.shapes()).as("O-1219-R: remove c, then add d").containsExactly("e0->{a,b}", "e1->{a,b,d}");
        assertThat(world.finalRoster()).containsExactlyInAnyOrder(A, B, D);
        assertOneVoterPerChange(world);
    }

    /// O-1219-R with a swap whose REPLACEMENT dies after the add (C-RV-2: healed from N+1): d, committed dead, is removed
    /// directly; the roster returns to {a,b,c}.
    @Test
    void swap_replacementCommittedDeadAfterTheAdd_isRemovedFirst_fromNPlus1() {
        var world = new World(A, List.of(A, B, C, D), 3, Set.of(A, B, C), Set.of(D), Set.of(D), () -> Map.of(C, D), Set::of).drive();

        assertThat(world.shapes()).as("O-1219-R: the dead replacement leaves first").containsExactly("e0->{a,b,c}");
        assertOneVoterPerChange(world);
    }

    /// C-RAB-R1.am5 must-fail (vr1a M1): the swap's replacement d is committed dead but NOT in `failed`, so the swap step's `!down` guard
    /// does not hide it. Reachable because the reconciler reads `failed` before `committedDead` (two reads): a death that membership
    /// records between them is in the dead set and not yet in `failed`. The dead remove runs before the swap's stand-in step: d leaves,
    /// the live original c is never removed, and the roster returns to {a,b,c}.
    @Test
    void swap_replacementCommittedDead_absentFromFailed_deadRemovePrecedesTheSwapStep() {
        var world = new World(A, List.of(A, B, C, D), 3, Set.of(A, B, C), Set.of(), Set.of(D), () -> Map.of(C, D), Set::of).drive();

        assertThat(world.shapes()).as("O-1219-R: the committed-dead replacement leaves first, before any swap step")
                                  .containsExactly("e0->{a,b,c}");
        assertThat(world.finalRoster()).as("the live original c is never removed").containsExactlyInAnyOrder(A, B, C);
        assertOneVoterPerChange(world);
    }

    /// C-RAB-R1.am5, the reconciler's own contract at the ready filter: a committed-dead voter is never seated, whatever the readiness
    /// input says. Today's readiness input also drops membership-Dead nodes, and the reconciler reads `committedDead` before `ready`, so
    /// c reaches both only across those two reads; the filter keeps the heal from re-adding c, which the next pass would remove again
    /// (an add/remove flap). Here c, committed dead and absent from `failed`, is also in the ready input with d: c is removed, d is added.
    @Test
    void removeFirst_committedDeadVoterAlsoInTheReadyInput_isNotReseated() {
        var world = new World(A, List.of(A, B, C), 3, Set.of(A, B, C, D), Set.of(), Set.of(C), Map::of, Set::of).drive();

        assertNoAddWhileACommittedDeadVoterHoldsASeat(world);
        assertThat(world.shapes()).as("remove c, then add d; c is not re-seated").containsExactly("e0->{a,b}", "e1->{a,b,d}");
        assertOneVoterPerChange(world);
    }

    /// The revert requested after the remove with the replacement healthy: nothing to heal, and c is not swapped back in.
    @Test
    void revertAfterTheRemove_withALiveReplacement_issuesNothing() {
        var world = new World(A, List.of(A, B, D), 3, Set.of(A, B, C, D), Set.of(), pairingCForDIn(NodeReplacementPhase.REVERTING)).drive();

        assertThat(world.shapes()).as("the removed original is refused, not re-seated").isEmpty();
        assertThat(world.finalRoster()).containsExactlyInAnyOrder(A, B, D);
    }
}
