// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.cluster;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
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
/// within the limit is terminated and replaced once; a replacement that does not join either is kept for inspection and holds the slot until it
/// joins, an operator clears or removes it, or the configuration of its source changes.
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

        private boolean uncertain(NodeId node) {
            return ! listed.contains(node) && reserved.get(node) != CapacityReservationPhase.OBSERVED;
        }
    }

    private enum Standing {
        SERVING,
        WAITING,
        UNCERTAIN,
        EXPIRED,
        KEPT,
        /// Joined once and gone, or cleared by an operator: neither capacity nor ours to terminate.
        IGNORED
    }

    /// The memory of one source/role under one configuration of it.
    private static final class Slots {
        private final Object configuration;
        private final Map<NodeId, Long> firstSeen = new HashMap<>();
        private final Set<NodeId> joinedOnce = new HashSet<>();
        private final Set<NodeId> cleared = new HashSet<>();
        private final Set<NodeId> terminated = new HashSet<>();
        private final Deque<NodeId> awaitingReplacement = new ArrayDeque<>();
        private final Map<NodeId, NodeId> replacementOf = new HashMap<>();
        private final Set<NodeId> kept = new HashSet<>();
        /// The kept workers the operator has been told about: each is told once, and once again when it is no longer kept.
        private final Set<NodeId> announced = new HashSet<>();

        private Slots(Object configuration) {
            this.configuration = configuration;
        }

        /// A changed configuration opens every held slot and starts the replacement count again; what is known of a node's join stays.
        private Slots under(Object changed) {
            var next = new Slots(changed);

            next.firstSeen.putAll(firstSeen);
            next.joinedOnce.addAll(joinedOnce);
            next.announced.addAll(announced);

            return next;
        }

        @Contract
        private void retain(Set<NodeId> present) {
            firstSeen.keySet().retainAll(present);
            joinedOnce.retainAll(present);
            cleared.retainAll(present);
            terminated.retainAll(present);
            Set.copyOf(replacementOf.keySet())
               .stream()
               .filter(replacement -> !present.contains(replacement))
               .forEach(this::replacementGone);
        }

        /// A kept replacement that is gone opens the slot. One that is gone before its limit was never tried in full: its original waits again.
        @Contract
        private void replacementGone(NodeId replacement) {
            var original = replacementOf.remove(replacement);

            if (!kept.remove(replacement)) {
                awaitingReplacement.addFirst(original);
            }
        }

        private Standing standing(NodeId node, Sighting sighting, long nowMs, long limitMs) {
            if (sighting.counted().contains(node)) {
                return joined(node);
            }

            if (sighting.ownedElsewhere().contains(node)) {
                return Standing.SERVING;
            }

            var joinedBefore = joinedOnce.contains(node) || sighting.joinedBefore().test(node);

            if (joinedBefore && sighting.tracked().contains(node)) {
                return Standing.SERVING;
            }

            if (sighting.uncertain(node)) {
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

        private Standing joined(NodeId node) {
            joinedOnce.add(node);
            kept.remove(node);
            replacementOf.remove(node);

            return Standing.SERVING;
        }
    }

    private final Map<String, Slots> subjects = new HashMap<>();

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

        return unit();
    }

    /// The capacity of `subject` now. `configuration` is compared by value with the one of the last observation.
    synchronized WorkerCapacity observe(String subject,
                                        Object configuration,
                                        Sighting sighting,
                                        long nowMs,
                                        long limitMs) {
        var slots = slotsOf(subject, configuration);
        var present = sighting.present();

        slots.retain(present);
        var standings = new HashMap<Standing, Set<NodeId>>();

        present.forEach(node -> standings.computeIfAbsent(slots.standing(node, sighting, nowMs, limitMs),
                                                          _ -> new HashSet<>())
                                         .add(node));
        var kept = originals(slots,
                             standings.getOrDefault(Standing.KEPT, Set.of()));
        var newlyKept = new HashMap<>(kept);

        newlyKept.keySet().removeAll(slots.announced);
        var noLongerKept = new HashSet<>(slots.announced);

        noLongerKept.removeAll(kept.keySet());
        slots.kept.addAll(kept.keySet());
        slots.announced.removeAll(noLongerKept);
        slots.announced.addAll(kept.keySet());

        return WorkerCapacity.workerCapacity(standings.getOrDefault(Standing.SERVING, Set.of()),
                                             standings.getOrDefault(Standing.WAITING, Set.of()),
                                             standings.getOrDefault(Standing.UNCERTAIN, Set.of()),
                                             standings.getOrDefault(Standing.EXPIRED, Set.of()),
                                             kept,
                                             newlyKept,
                                             noLongerKept);
    }

    private static Map<NodeId, NodeId> originals(Slots slots, Set<NodeId> replacements) {
        var originals = new HashMap<>(slots.replacementOf);

        originals.keySet().retainAll(replacements);

        return originals;
    }

    private Slots slotsOf(String subject, Object configuration) {
        var known = Option.option(subjects.get(subject));
        var current = known.filter(slots -> slots.configuration.equals(configuration))
                           .or(() -> known.map(slots -> slots.under(configuration))
                                          .or(() -> new Slots(configuration)));

        subjects.put(subject, current);

        return current;
    }

    /// Whether this watch met `node` under `subject` before: a reservation without a role is attributed by it while the listing lags.
    synchronized boolean met(String subject, NodeId node) {
        return Option.option(subjects.get(subject))
                     .filter(slots -> slots.firstSeen.containsKey(node))
                     .isPresent();
    }

    /// The termination of an expired worker was accepted: the next create of `subject` is its one replacement. A worker still listed after its
    /// termination is terminated again and earns no second replacement.
    synchronized Unit terminated(String subject, NodeId node) {
        Option.option(subjects.get(subject))
              .filter(slots -> slots.terminated.add(node))
              .onPresent(slots -> slots.awaitingReplacement.addLast(node));

        return unit();
    }

    /// `minted` is about to be created for `subject`: its join limit runs from now, and it replaces the terminated worker that has waited longest,
    /// if there is one.
    synchronized Unit creating(String subject, NodeId minted, long nowMs) {
        Option.option(subjects.get(subject)).onPresent(slots -> create(slots, minted, nowMs));

        return unit();
    }

    @Contract
    private static void create(Slots slots, NodeId minted, long nowMs) {
        slots.firstSeen.put(minted, nowMs);
        Option.option(slots.awaitingReplacement.pollFirst()).onPresent(original -> slots.replacementOf.put(minted,
                                                                                                           original));
    }

    /// Whether `node` is kept for inspection and holds its slot.
    synchronized boolean keeps(NodeId node) {
        return subjects.values()
                       .stream()
                       .anyMatch(slots -> slots.kept.contains(node));
    }

    /// An operator cleared `node`: a slot it held is open again, and it is not terminated or counted unless it joins.
    synchronized Unit cleared(NodeId node) {
        subjects.values().stream().filter(slots -> slots.kept.remove(node)).forEach(slots -> forget(slots, node));

        return unit();
    }

    @Contract
    private static void forget(Slots slots, NodeId node) {
        slots.replacementOf.remove(node);
        slots.cleared.add(node);
    }
}
