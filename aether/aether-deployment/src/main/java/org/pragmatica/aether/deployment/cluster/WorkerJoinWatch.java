// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.cluster;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.function.Predicate;

import org.pragmatica.aether.slice.kvstore.AetherKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.ActivationDirectiveKey;
import org.pragmatica.aether.slice.kvstore.AetherValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.CapacityReservationPhase;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.lang.Contract;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Unit;

import static org.pragmatica.lang.Unit.unit;


/// How long each implicitly placed worker has been without joining, and which one replaced which (#2360, C-2360-JOIN). A worker that does not join
/// within the limit is terminated and replaced once, and so is one that disappears before it joined. A replacement that does not join either is kept
/// for inspection and holds the slot until it joins, an operator clears or removes it, or the topology entry (its count included) or the
/// configuration of its source changes. A replacement that disappears before it joined holds the slot too, until a clear or such a change, or until
/// other workers fill the count.
///
/// It also knows the provider calls of an entry that have no answer yet, and the one chain that decides for the entry ([#begins]): a node whose call
/// is unanswered, or was refused in this chain, holds its own slot and no other.
///
/// Leader memory, dropped at activation: a new leader gives every unjoined worker the full limit again and may create one more replacement for a
/// slot that was held. Nothing here is committed.
final class WorkerJoinWatch {
    /// What one pass sees of a source/role.
    ///
    /// @param listed         nodes the provider lists
    /// @param reserved       unreleased reservations of the capacity ledger
    /// @param counted        nodes that are members now
    /// @param tracked        nodes the membership knows and does not hold dead
    /// @param joinedBefore   durable evidence that a node joined at some time (its activation directive)
    /// @param ownedElsewhere nodes a node replacement in flight owns
    record Sighting(Set<NodeId> listed,
                    Map<NodeId, CapacityReservationPhase> reserved,
                    Set<NodeId> counted,
                    Set<NodeId> tracked,
                    Predicate<NodeId> joinedBefore,
                    Set<NodeId> ownedElsewhere) {
        static Sighting sighting(Set<NodeId> listed,
                                 Map<NodeId, CapacityReservationPhase> reserved,
                                 Set<NodeId> counted,
                                 Set<NodeId> tracked,
                                 Predicate<NodeId> joinedBefore,
                                 Set<NodeId> ownedElsewhere) {
            return new Sighting(listed, reserved, counted, tracked, joinedBefore, ownedElsewhere);
        }

        private Set<NodeId> present() {
            var present = new HashSet<>(listed);

            present.addAll(reserved.keySet());

            return present;
        }

        private boolean certain(NodeId node) {
            return listed.contains(node) || reserved.get(node) == CapacityReservationPhase.OBSERVED;
        }
    }

    private enum Standing {
        SERVING,
        WAITING,
        UNCERTAIN,
        EXPIRED,
        KEPT,
        /// Joined once and gone, cleared by an operator, or terminated by the running chain: neither capacity nor ours to terminate.
        IGNORED
    }

    /// The memory of one source/role.
    private static final class Slots {
        private Object configuration;
        private final Map<NodeId, Long> firstSeen = new HashMap<>();
        private final Set<NodeId> joinedOnce = new HashSet<>();
        private final Set<NodeId> cleared = new HashSet<>();
        private final Set<NodeId> terminated = new HashSet<>();
        private final Deque<NodeId> awaitingReplacement = new ArrayDeque<>();
        private final Map<NodeId, NodeId> replacementOf = new HashMap<>();
        private final Set<NodeId> kept = new HashSet<>();
        /// Replacements that disappeared before they joined, to the original each replaced; the oldest first.
        private final Map<NodeId, NodeId> lost = new LinkedHashMap<>();
        /// Nodes that were a machine or a confirmed create at some time, unlike a create that was refused.
        private final Set<NodeId> existed = new HashSet<>();
        /// Surplus workers whose termination was asked for: they need no replacement.
        private final Set<NodeId> dismissed = new HashSet<>();
        /// Calls without an answer; they outlive the chain that made them.
        private final Set<NodeId> creating = new HashSet<>();
        private final Set<NodeId> terminating = new HashSet<>();
        /// Nodes the running chain has already acted on, and those of them it terminated.
        private final Set<NodeId> asked = new HashSet<>();
        private final Set<NodeId> gone = new HashSet<>();
        /// The kept workers the operator has been told about: each is told once, and once again when it is no longer kept.
        private final Set<NodeId> announced = new HashSet<>();

        private Slots(Object configuration) {
            this.configuration = configuration;
        }

        /// A changed configuration opens every held slot and starts the replacement count again; what is known of the nodes stays.
        @Contract
        private void configured(Object changed) {
            if (configuration.equals(changed)) {
                return;
            }

            configuration = changed;
            awaitingReplacement.clear();
            replacementOf.clear();
            kept.clear();
            lost.clear();
        }

        @Contract
        private void begin() {
            asked.clear();
            gone.clear();
        }

        private Set<NodeId> present(Sighting sighting) {
            var present = sighting.present();

            present.addAll(creating);
            present.addAll(asked);

            return present;
        }

        @Contract
        private void retain(Set<NodeId> present, Sighting sighting) {
            var known = new HashSet<>(firstSeen.keySet());

            known.addAll(replacementOf.keySet());
            known.removeAll(present);
            known.forEach(node -> disappeared(node, sighting));
            Set.copyOf(lost.keySet()).stream().filter(present::contains).forEach(this::backAgain);
            firstSeen.keySet().retainAll(present);
            joinedOnce.retainAll(present);
            cleared.retainAll(present);
            terminated.retainAll(present);
            dismissed.retainAll(present);
            existed.retainAll(present);
            present.stream().filter(sighting::certain).forEach(existed::add);
        }

        /// A kept replacement that is gone opens the slot. One that never existed was refused: its original waits again. One that disappeared before it
        /// joined was the one replacement, so it holds the slot; any other worker that did is replaced once, like one that never joined.
        @Contract
        private void disappeared(NodeId node, Sighting sighting) {
            var original = Option.option(replacementOf.remove(node));

            if (kept.remove(node)) {
                return;
            }

            if (!existed.contains(node)) {
                original.onPresent(awaitingReplacement::addFirst);

                return;
            }

            if (diedEarly(node, sighting)) {
                original.onPresent(replaced -> lost.put(node, replaced)).onEmpty(() -> awaitReplacement(node));
            }
        }

        private boolean diedEarly(NodeId node, Sighting sighting) {
            return ! joinedOnce.contains(node)
                   && !sighting.joinedBefore()
                               .test(node)
                   && !cleared.contains(node)
                   && !terminated.contains(node)
                   && !dismissed.contains(node)
                   && !sighting.ownedElsewhere()
                               .contains(node);
        }

        /// The listing had dropped a machine that exists.
        @Contract
        private void backAgain(NodeId node) {
            replacementOf.put(node, lost.remove(node));
        }

        @Contract
        private void awaitReplacement(NodeId node) {
            if (!awaitingReplacement.contains(node) && !replacementOf.containsValue(node)) {
                awaitingReplacement.addLast(node);
            }
        }

        /// `open` slots are neither counted nor held by a machine. A lost worker holds one of them, never more than there are, and nothing awaits a
        /// replacement when none is open.
        @Contract
        private void fit(int open) {
            if (open <= 0) {
                awaitingReplacement.clear();
            }

            lost.keySet().stream().limit(Math.max(0,
                                                  lost.size() - Math.max(0, open))).toList().forEach(lost::remove);
        }

        private boolean unanswered(NodeId node) {
            return creating.contains(node) || terminating.contains(node) || asked.contains(node);
        }

        private Standing standing(NodeId node, Sighting sighting, long nowMs, long limitMs) {
            var counted = sighting.counted().contains(node);

            if (counted) {
                joined(node);
            }

            if (unanswered(node)) {
                return Standing.UNCERTAIN;
            }

            if (counted) {
                return Standing.SERVING;
            }

            if (gone.contains(node)) {
                return Standing.IGNORED;
            }

            if (sighting.ownedElsewhere().contains(node)) {
                return Standing.SERVING;
            }

            var joinedBefore = joinedOnce.contains(node) || sighting.joinedBefore().test(node);

            if (joinedBefore && sighting.tracked().contains(node)) {
                return Standing.SERVING;
            }

            if (!sighting.certain(node)) {
                return Standing.UNCERTAIN;
            }

            if (joinedOnce.contains(node) || cleared.contains(node)) {
                return Standing.IGNORED;
            }

            var withinLimit = nowMs - firstSeen.computeIfAbsent(node, _ -> nowMs) <= limitMs;

            if (joinedBefore) {
                return withinLimit
                       ? Standing.SERVING
                       : Standing.IGNORED;
            }

            if (withinLimit) {
                return Standing.WAITING;
            }

            return replacementOf.containsKey(node)
                   ? Standing.KEPT
                   : Standing.EXPIRED;
        }

        @Contract
        private void joined(NodeId node) {
            joinedOnce.add(node);
            kept.remove(node);
            replacementOf.remove(node);
            awaitingReplacement.remove(node);
        }
    }

    private final Map<String, Slots> subjects = new HashMap<>();
    /// The tenure of the chain that decides for a subject, while it runs.
    private final Map<String, Long> chains = new HashMap<>();

    private WorkerJoinWatch() {}

    static WorkerJoinWatch workerJoinWatch() {
        return new WorkerJoinWatch();
    }

    /// Only a node that joined is ever given a directive, and it outlives a leader change, so a joined worker is never taken for one that never did.
    /// `read` is the reader of the committed state.
    static Predicate<NodeId> joinedBefore(Function<AetherKey, Option<AetherValue>> read) {
        return node -> read.apply(new ActivationDirectiveKey(node))
                           .isPresent();
    }

    synchronized Unit reset() {
        subjects.clear();
        chains.clear();

        return unit();
    }

    /// Whether the caller is now the only chain of `subject`; it must call [#ends] when its last step is over, not when its caller stops waiting.
    synchronized boolean begins(String subject, long epoch) {
        if (chains.putIfAbsent(subject, epoch) != null) {
            return false;
        }

        Option.option(subjects.get(subject)).onPresent(Slots::begin);

        return true;
    }

    /// A chain of an earlier tenure ends nothing of this one.
    synchronized Unit ends(String subject, long epoch) {
        chains.remove(subject, epoch);

        return unit();
    }

    /// The capacity of `subject` now, against `target` workers. `configuration` is compared by value with the one of the last observation.
    synchronized WorkerCapacity observe(String subject,
                                        Object configuration,
                                        int target,
                                        Sighting sighting,
                                        long nowMs,
                                        long limitMs) {
        var slots = subjects.computeIfAbsent(subject, _ -> new Slots(configuration));

        slots.configured(configuration);
        var present = slots.present(sighting);

        slots.retain(present, sighting);
        var standings = new HashMap<Standing, Set<NodeId>>();

        present.forEach(node -> standings.computeIfAbsent(slots.standing(node, sighting, nowMs, limitMs),
                                                          _ -> new HashSet<>())
                                         .add(node));
        var serving = standings.getOrDefault(Standing.SERVING, Set.of());
        var waiting = standings.getOrDefault(Standing.WAITING, Set.of());
        var uncertain = standings.getOrDefault(Standing.UNCERTAIN, Set.of());
        var kept = originals(slots,
                             standings.getOrDefault(Standing.KEPT, Set.of()));

        slots.fit(target - serving.size() - waiting.size() - uncertain.size() - kept.size());
        slots.kept.addAll(kept.keySet());
        var holding = new HashMap<>(kept);

        holding.putAll(slots.lost);
        var newlyHeld = new HashMap<>(holding);

        newlyHeld.keySet().removeAll(slots.announced);
        var noLongerHeld = new HashSet<>(slots.announced);

        noLongerHeld.removeAll(holding.keySet());
        noLongerHeld.removeAll(uncertain);
        slots.announced.removeAll(noLongerHeld);
        slots.announced.addAll(holding.keySet());

        return WorkerCapacity.workerCapacity(serving,
                                             waiting,
                                             uncertain,
                                             standings.getOrDefault(Standing.EXPIRED, Set.of()),
                                             kept,
                                             slots.lost,
                                             newlyHeld,
                                             noLongerHeld);
    }

    private static Map<NodeId, NodeId> originals(Slots slots, Set<NodeId> replacements) {
        var originals = new HashMap<>(slots.replacementOf);

        originals.keySet().retainAll(replacements);

        return originals;
    }

    /// Whether this watch met `node` under `subject` before: a reservation without a role is attributed by it while the listing lags.
    synchronized boolean met(String subject, NodeId node) {
        return Option.option(subjects.get(subject))
                     .filter(slots -> slots.firstSeen.containsKey(node))
                     .isPresent();
    }

    /// The termination of an expired worker is about to be asked for.
    synchronized Unit terminating(String subject, NodeId node) {
        Option.option(subjects.get(subject)).onPresent(slots -> slots.terminating.add(node));

        return unit();
    }

    /// The termination of a surplus worker is about to be asked for: it earns no replacement.
    synchronized Unit dismissing(String subject, NodeId node) {
        Option.option(subjects.get(subject)).onPresent(slots -> slots.dismissed.add(node));

        return terminating(subject, node);
    }

    /// The retirement of a joined worker is about to be asked for: it serves until its retirement is done, and is not chosen again by this chain.
    synchronized Unit retiring(String subject, NodeId node) {
        Option.option(subjects.get(subject)).onPresent(slots -> slots.asked.add(node));

        return unit();
    }

    /// The provider answered a termination. Accepted for an expired worker: a later create of `subject` is its one replacement; a worker still
    /// listed after that is terminated again and earns no second one. Refused: the worker holds its slot until this chain is over.
    synchronized Unit terminationAnswered(String subject, NodeId node, boolean accepted) {
        Option.option(subjects.get(subject))
              .filter(slots -> slots.terminating.remove(node))
              .onPresent(slots -> answered(slots, node, accepted));

        return unit();
    }

    @Contract
    private static void answered(Slots slots, NodeId node, boolean accepted) {
        if (!accepted) {
            slots.asked.add(node);
            slots.dismissed.remove(node);

            return;
        }

        slots.gone.add(node);
        if (slots.terminated.add(node) && !slots.dismissed.contains(node) && !slots.joinedOnce.contains(node)) {
            slots.awaitReplacement(node);
        }
    }

    /// `minted` is about to be created for `subject`: its join limit runs from now, and it replaces the worker that has waited longest for a
    /// replacement, if there is one.
    synchronized Unit creating(String subject, NodeId minted, long nowMs) {
        Option.option(subjects.get(subject)).onPresent(slots -> create(slots, minted, nowMs));

        return unit();
    }

    @Contract
    private static void create(Slots slots, NodeId minted, long nowMs) {
        slots.creating.add(minted);
        slots.asked.add(minted);
        slots.firstSeen.put(minted, nowMs);
        Option.option(slots.awaitingReplacement.pollFirst()).onPresent(original -> slots.replacementOf.put(minted,
                                                                                                           original));
    }

    /// The create of `minted` has an answer: from the next chain on, the listing and the ledger say whether it exists.
    synchronized Unit createAnswered(String subject, NodeId minted) {
        Option.option(subjects.get(subject)).onPresent(slots -> slots.creating.remove(minted));

        return unit();
    }

    /// Whether `node` holds a slot: kept for inspection, or lost before it joined.
    synchronized boolean keeps(NodeId node) {
        return subjects.values()
                       .stream()
                       .anyMatch(slots -> slots.kept.contains(node) || slots.lost.containsKey(node));
    }

    /// An operator cleared `node`: a slot it held is open again, and it is not terminated or counted unless it joins.
    synchronized Unit cleared(NodeId node) {
        subjects.values()
                .stream()
                .filter(slots -> slots.kept.remove(node) || Option.option(slots.lost.remove(node)).isPresent())
                .forEach(slots -> forget(slots, node));

        return unit();
    }

    @Contract
    private static void forget(Slots slots, NodeId node) {
        slots.replacementOf.remove(node);
        slots.cleared.add(node);
    }
}
