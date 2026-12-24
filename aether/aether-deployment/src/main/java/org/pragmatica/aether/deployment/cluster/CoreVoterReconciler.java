// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.cluster;

import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import java.util.function.IntSupplier;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.rabia.ClusterConfig;
import org.pragmatica.consensus.rabia.VoterConfiguration;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.io.TimeSpan;


/// Turns admitted, synchronized CORE candidates into a concrete Rabia §4 reconfiguration command.
/// Capacity intent cannot change the electorate until enough actual candidates exist.
///
/// Leader-driven and serial: a new target is requested only while the installed roster is settled —
/// `settled` (the engine's retirement-safe roster) reports it only when no reconfiguration is pending
/// and every member added by the last applied change has caught up past that change's slot R.
///
/// One voter per command (rabia.md:303 `validReconfigRequest`, ruling C-RPLAN-2): every requested roster differs from the
/// installed one by exactly one voter.
///
/// Heal order (O-1219-R, rabia.md §4.2 Way 2): a voter whose death membership has COMMITTED (`committedDead`) is removed
/// first, then its replacement is added. Removing a dead voter keeps every live voter, so the live count never falls below
/// the current quorum, and no intermediate roster counts a voter still catching up in its quorum. A LIVE leaver (a swap, the
/// leader's own swap, a planned move, a voter only suspected: observed not READY, stuck SYNCING, Departing) stays
/// add-then-remove: the add first, the remove only once the add's epoch is installed and settled. C-RAB-R1 (2): a
/// committed-dead voter is removed even with no replacement, but never below the configured minimum voter count
/// (`voterFloor`) unless a replacement is ready (admitted and caught up) when the remove is issued. `committedDead` also
/// keeps a node out of `ready`, so it must hold only a death membership still holds (C-RAB-R1.am5): a refuted voter
/// re-admitted under the same NodeId is neither removed nor barred; the node assembly's reader carries that veto.
///
/// #1543: a committed replacement pairing (original → replacement) whose phase authorizes the swap lets a ready
/// replacement displace its original — the replacement added, then the original removed — once the roster is otherwise
/// healthy. The leaver is the voter the add stood in for: the pairing's original, never re-chosen by rank at the N+1
/// roster. Without a pairing the selection is exactly the unpaired one.
///
/// C-RV-2: a pairing's original that has left the roster never returns (rabia.md:434): the add path refuses it.
///
/// #2098: unknown is not unhealthy. A leader that has just taken over has observed readiness for few voters, and a voter it has
/// not observed ranks as unready. A current voter is therefore removable only on positive evidence of failure (`failed`: a
/// reported non-READY state, or a membership verdict of Dead/Departing), never because no readiness was seen, however long
/// ago the leader took over; a voter without such evidence is treated as healthy, so a heal drops no healthy voter and a
/// paired swap's leaver stays the original.
///
/// C-W1-GENESIS F1 (#4272, ruling (a), genesis-touchpoint addendum 1): no reconfiguration before membership genesis.
/// `genesisCommitted` reports that the COMMITTED KV holds at least one voter-phase (`ACTIVE` or `DRAINING`) node record;
/// until it does, a pass is a no-op, so neither a dead-voter removal (a pre-genesis drain-ledger `Gone`) nor a step toward
/// a desired count above the epoch-0 roster can install epoch 1 and leave membership genesis waiting on gate (c) forever.
/// It is read from committed rows, never from leader memory or "genesis attempted".
public interface CoreVoterReconciler {
    Promise<Unit> reconcile();

    static CoreVoterReconciler coreVoterReconciler(NodeId self,
                                                   BooleanSupplier leader,
                                                   BooleanSupplier genesisCommitted,
                                                   Supplier<Option<VoterConfiguration>> installed,
                                                   Supplier<Option<VoterConfiguration>> settled,
                                                   IntSupplier desired,
                                                   Supplier<Set<NodeId>> readyCoreCandidates,
                                                   Supplier<Map<NodeId, NodeId>> voterSwaps,
                                                   Supplier<Set<NodeId>> replacedOriginals,
                                                   Supplier<Set<NodeId>> failed,
                                                   Supplier<Set<NodeId>> committedDead,
                                                   IntSupplier voterFloor,
                                                   Function<ClusterConfig, Promise<Unit>> reconfigure) {
        record reconciler(NodeId self,
                          BooleanSupplier leader,
                          BooleanSupplier genesisCommitted,
                          Supplier<Option<VoterConfiguration>> installed,
                          Supplier<Option<VoterConfiguration>> settled,
                          IntSupplier desired,
                          Supplier<Set<NodeId>> readyCoreCandidates,
                          Supplier<Map<NodeId, NodeId>> voterSwaps,
                          Supplier<Set<NodeId>> replacedOriginals,
                          Supplier<Set<NodeId>> failed,
                          Supplier<Set<NodeId>> committedDead,
                          IntSupplier voterFloor,
                          Function<ClusterConfig, Promise<Unit>> reconfigure,
                          AtomicBoolean running) implements CoreVoterReconciler {
            @Override
            public Promise<Unit> reconcile() {
                if (!leader.getAsBoolean() || !genesisCommitted.getAsBoolean() || !running.compareAndSet(false, true)) {
                    return Promise.unitPromise();
                }

                return installed.get()
                                .fold(Promise::unitPromise, this::reconcileInstalled)
                                .timeout(TimeSpan.timeSpan(30).seconds())
                                .withResult(_ -> running.set(false));
            }

            private Promise<Unit> reconcileInstalled(VoterConfiguration current) {
                var down = failed.get();
                var dead = committedDead.get();
                var refused = refusedVoters(current, replacedOriginals.get());
                var ready = readyCoreCandidates.get()
                                               .stream()
                                               .filter(node -> !down.contains(node)
                                                               && !dead.contains(node)
                                                               && !refused.contains(node))
                                               .collect(Collectors.toUnmodifiableSet());
                var assumed = current.members()
                                     .stream()
                                     .filter(node -> !down.contains(node) && !ready.contains(node))
                                     .collect(Collectors.toUnmodifiableSet());
                var target = nextVoters(self,
                                        current,
                                        ready,
                                        assumed,
                                        down,
                                        desired.getAsInt(),
                                        voterSwaps.get(),
                                        DeadVoters.deadVoters(dead, voterFloor.getAsInt()));

                if (target.isEmpty() || settled.get().filter(current::equals).isEmpty()) {
                    return Promise.unitPromise();
                }

                return ClusterConfig.clusterConfig(target)
                                    .async()
                                    .flatMap(reconfigure::apply);
            }
        }

        return new reconciler(self,
                              leader,
                              genesisCommitted,
                              installed,
                              settled,
                              desired,
                              readyCoreCandidates,
                              voterSwaps,
                              replacedOriginals,
                              failed,
                              committedDead,
                              voterFloor,
                              reconfigure,
                              new AtomicBoolean());
    }

    /// The voters whose death membership has committed (never local suspicion) and the configured minimum voter count a
    /// removal without a replacement must not go below (C-RAB-R1 (2)).
    record DeadVoters(Set<NodeId> committed, int floor) {
        public DeadVoters {
            committed = Set.copyOf(committed);
        }

        static DeadVoters deadVoters(Set<NodeId> committed, int floor) {
            return new DeadVoters(committed, floor);
        }
    }

    /// The roster to request next, ONE voter away from `current`, or empty when there is nothing to do. In order:
    /// - the remove of a committed-dead voter (O-1219-R, [#deadLeaver]): before any add, any swap step and any trim;
    /// - the remove step of a swap: a pairing whose original and replacement both hold a seat removes the original, the
    ///   voter the add stood in for (the leader's own seat included, #1543 E), whatever the desired size (C-RV-3): a desired
    ///   growth fills only after that removal. A replacement with evidence of failure does not complete its swap: the N+1
    ///   roster is then healed like any other, which removes the replacement;
    /// - otherwise one step toward the selection: the best-ranked voter it adds, else the worst-ranked voter it drops.
    static List<NodeId> nextVoters(NodeId self,
                                   VoterConfiguration current,
                                   Set<NodeId> ready,
                                   Set<NodeId> assumed,
                                   Set<NodeId> down,
                                   int desired,
                                   Map<NodeId, NodeId> swaps,
                                   DeadVoters dead) {
        return deadLeaver(current, ready, dead).map(leaver -> without(current, leaver))
                         .or(() -> liveStep(self, current, ready, assumed, down, desired, swaps));
    }

    /// ENFORCER of O-1219-R: while a committed-dead voter holds a seat, the next roster removes it (lowest id first), before
    /// any add. The removal is held only when it would take the roster below the floor with no replacement ready, checked
    /// here at the remove (C-RAB-R1 clarification): `ready` holds only admitted candidates that report READY, which is local
    /// `ConsensusActive`, so a replacement still syncing does not count. Below the floor with one ready, the step still
    /// loses no fault tolerance: at {a,b,c} with c dead, both live voters are needed before and after.
    ///
    /// Spec: rabia.md §4.2 Way 2 (md5 b0d9159c), "it first requests the removal of the old `VoterId` at `baseEpoch = e`,
    /// then the add of the new `VoterId` at `e + 1`"; model RabiaCore.tla (md5 22e3fb8e)
    /// `MidRoster(leaverDead) == IF leaverDead /\ ~MutAddFirst THEN InitRoster \ {1} ELSE ...` (the add-first branch elided).
    private static Option<NodeId> deadLeaver(VoterConfiguration current, Set<NodeId> ready, DeadVoters dead) {
        return lowestDead(current, dead.committed()).filter(_ -> floorKept(current, ready, dead.floor()));
    }

    private static Option<NodeId> lowestDead(VoterConfiguration current, Set<NodeId> committedDead) {
        return Option.from(current.members()
                                  .stream()
                                  .filter(committedDead::contains)
                                  .min(Comparator.comparing(NodeId::id)));
    }

    /// C-RAB-R1 (2) and its clarification: the removal leaves at least `floor` voters, or a replacement is ready now.
    private static boolean floorKept(VoterConfiguration current, Set<NodeId> ready, int floor) {
        return current.members()
                      .size() - 1 >= floor || hasReadyReplacement(current, ready);
    }

    private static boolean hasReadyReplacement(VoterConfiguration current, Set<NodeId> ready) {
        return ready.stream()
                    .anyMatch(node -> !current.contains(node));
    }

    private static List<NodeId> liveStep(NodeId self,
                                         VoterConfiguration current,
                                         Set<NodeId> ready,
                                         Set<NodeId> assumed,
                                         Set<NodeId> down,
                                         int desired,
                                         Map<NodeId, NodeId> swaps) {
        return standInLeaver(current, down, swaps).map(leaver -> without(current, leaver))
                            .or(() -> oneStepToward(current,
                                                    selectVoters(self, current, ready, assumed, desired, swaps),
                                                    ranking(self, current, ready, assumed),
                                                    swaps));
    }

    /// C-RV-2: a pairing's original that holds no seat was removed for its replacement, and a removed VoterId never
    /// returns (rabia.md:434). One that still holds its seat is unaffected: the refusal is on the add only.
    private static Set<NodeId> refusedVoters(VoterConfiguration current, Set<NodeId> replacedOriginals) {
        return replacedOriginals.stream()
                                .filter(node -> !current.contains(node))
                                .collect(Collectors.toUnmodifiableSet());
    }

    private static Option<NodeId> standInLeaver(VoterConfiguration current,
                                                Set<NodeId> down,
                                                Map<NodeId, NodeId> swaps) {
        return Option.from(swaps.entrySet()
                                .stream()
                                .filter(swap -> current.contains(swap.getKey())
                                                && current.contains(swap.getValue())
                                                && !down.contains(swap.getValue()))
                                .map(Map.Entry::getKey)
                                .min(Comparator.comparing(NodeId::id)));
    }

    private static List<NodeId> oneStepToward(VoterConfiguration current,
                                              List<NodeId> selection,
                                              Comparator<NodeId> ranking,
                                              Map<NodeId, NodeId> swaps) {
        return Option.from(selection.stream().filter(node -> !current.contains(node)).findFirst())
                     .map(joiner -> with(current, joiner))
                     .or(() -> removalStep(current, selection, ranking, swaps));
    }

    /// A surplus trim from an odd roster is a size reduction, not a heal; it never runs while a swap is in progress (#2098
    /// Mode 1's trigger). The removal that returns an even roster to odd is the second half of an add and always runs:
    /// holding it would leave the even roster in place for good.
    private static List<NodeId> removalStep(VoterConfiguration current,
                                            List<NodeId> selection,
                                            Comparator<NodeId> ranking,
                                            Map<NodeId, NodeId> swaps) {
        if (selection.isEmpty() || (current.members().size() % 2 == 1 && !swaps.isEmpty())) {
            return List.of();
        }

        return Option.from(current.members().stream().filter(node -> !selection.contains(node)).max(ranking))
                     .map(leaver -> without(current, leaver))
                     .or(List.of());
    }

    private static List<NodeId> with(VoterConfiguration current, NodeId joiner) {
        return Stream.concat(current.members().stream(),
                             Stream.of(joiner))
                     .toList();
    }

    private static List<NodeId> without(VoterConfiguration current, NodeId leaver) {
        return current.members()
                      .stream()
                      .filter(node -> !node.equals(leaver))
                      .toList();
    }

    /// The selection: the roster the one-voter steps converge on.
    static List<NodeId> selectVoters(NodeId self, VoterConfiguration current, Set<NodeId> ready, int desired) {
        return selectVoters(self, current, ready, Set.of(), desired);
    }

    /// `assumed` are current voters the leader has not observed and holds no evidence against (#2098): they rank below an observed-ready voter
    /// and above any newcomer and any voter with evidence of failure, so a surplus trim removes failed voters first, then unobserved ones,
    /// then healthy ones (id order only breaks ties), and a newcomer never displaces an unobserved voter.
    static List<NodeId> selectVoters(NodeId self,
                                     VoterConfiguration current,
                                     Set<NodeId> ready,
                                     Set<NodeId> assumed,
                                     int desired) {
        if (desired < 1 || desired % 2 == 0) {
            return List.of();
        }

        var candidates = Stream.concat(current.members().stream(),
                                       ready.stream())
                               .distinct()
                               .sorted(ranking(self, current, ready, assumed))
                               .limit(desired)
                               .toList();

        return candidates.size() == desired
               ? candidates
               : List.of();
    }

    /// The unpaired selection, then at most ONE authorized swap applied to it — and only when that selection leaves
    /// the roster unchanged, so a swap never rides along with a heal. The selection is where the steps go, not a request:
    /// the swap's replacement is added first, and its original removed on the next step ([#nextVoters]).
    /// The leader's own seat MAY be swapped (#1543 E): at minimum topology draining a voter is refused by the disruption
    /// budget, so the old leader leaves the electorate by this add-then-remove (the size returns to N), a successor is
    /// elected by the ordinary Rabia election, and the drain that follows passes because the old node no longer votes.
    /// The unpaired selection still ranks the leader first, so a heal never displaces it.
    static List<NodeId> selectVoters(NodeId self,
                                     VoterConfiguration current,
                                     Set<NodeId> ready,
                                     int desired,
                                     Map<NodeId, NodeId> swaps) {
        return selectVoters(self, current, ready, Set.of(), desired, swaps);
    }

    static List<NodeId> selectVoters(NodeId self,
                                     VoterConfiguration current,
                                     Set<NodeId> ready,
                                     Set<NodeId> assumed,
                                     int desired,
                                     Map<NodeId, NodeId> swaps) {
        var unpaired = selectVoters(self, current, ready, assumed, desired);

        if (unpaired.isEmpty() || !Set.copyOf(unpaired).equals(Set.copyOf(current.members()))) {
            return unpaired;
        }

        return Option.from(swaps.entrySet()
                                .stream()
                                .filter(swap -> eligibleSwap(self,
                                                             current,
                                                             ready,
                                                             swap.getKey(),
                                                             swap.getValue()))
                                .min(Comparator.comparing(swap -> swap.getKey()
                                                                      .id())))
                     .map(swap -> swapped(unpaired,
                                          swap.getKey(),
                                          swap.getValue()))
                     .or(unpaired);
    }

    private static boolean eligibleSwap(NodeId self,
                                        VoterConfiguration current,
                                        Set<NodeId> ready,
                                        NodeId original,
                                        NodeId replacement) {
        return current.members()
                      .contains(original)
               && !current.members()
                          .contains(replacement)
               && ready.contains(replacement);
    }

    private static List<NodeId> swapped(List<NodeId> voters, NodeId original, NodeId replacement) {
        return voters.stream()
                     .map(node -> node.equals(original)
                                  ? replacement
                                  : node)
                     .toList();
    }

    private static Comparator<NodeId> ranking(NodeId self,
                                              VoterConfiguration current,
                                              Set<NodeId> ready,
                                              Set<NodeId> assumed) {
        var existing = Set.copyOf(current.members());

        return Comparator.<NodeId> comparingInt(node -> rank(node, self, existing, ready, assumed)).thenComparing(NodeId::id);
    }

    private static int rank(NodeId node, NodeId self, Set<NodeId> existing, Set<NodeId> ready, Set<NodeId> assumed) {
        if (node.equals(self)) {
            return 0;
        }

        if (ready.contains(node)) {
            return existing.contains(node)
                   ? 1
                   : 3;
        }

        return assumed.contains(node)
               ? 2
               : 4;
    }
}
