// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.membership.committed;

import java.util.Comparator;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.pragmatica.consensus.NodeId;
import org.pragmatica.lang.Option;

import static org.pragmatica.lang.Option.none;


/// The per-ring drain queue's projection of the commanded lives (CTO rule INV-P, PR #3986): the commanded set is
/// recomputed whole, as a pure function of (committed records, dead lives, push-lease fences), by one writer
/// ([MembershipState#withProjectedPins()]), and never maintained incrementally across targets or leader tenures. This is
/// the code of the skeleton's helpers `RingDrainHead`, `ProjectRingCommand` and `ProjectAllCommanded` (package-info,
/// `CommittedMembership:head`); it enforces AtMostOneCommandedPerRing (one head per ring) and NeverCommandDeadLife.
public sealed interface RingDrainQueue {
    /// Ties are impossible (a ring's drainSeq is unique); the NodeId order only makes the head deterministic regardless.
    Comparator<Map.Entry<NodeId, NodeRecord>> HEAD_ORDER = Comparator.<Map.Entry<NodeId, NodeRecord>> comparingLong(RingDrainQueue::drainSeqOf).thenComparing(Map.Entry::getKey);

    /// `ProjectAllCommanded(rState, dLives, fenceH)`: per ring, the life the leader commands to push. A ring with nothing
    /// commanded has no entry (the model's `{}`).
    static Map<RingId, Set<Life>> projectAllCommanded(Map<NodeId, NodeRecord> records,
                                                      Set<Life> deadLives,
                                                      Map<RingId, FenceRecord> ringFenceHolder) {
        return rings(records).flatMap(ring -> ringCommand(records, deadLives, ringFenceHolder, ring).stream())
                    .collect(Collectors.toUnmodifiableMap(Map.Entry::getKey, Map.Entry::getValue));
    }

    /// `ProjectRingCommand(rState, dLives, fenceH, r)`: the drain head's life, unless the ring's push-lease fence is armed
    /// or that life is dead.
    static Option<Life> commandedLife(Map<NodeId, NodeRecord> records,
                                      Set<Life> deadLives,
                                      Map<RingId, FenceRecord> ringFenceHolder,
                                      RingId ring) {
        return ringFenceHolder.containsKey(ring)
               ? none()
               : drainHead(records, ring).filter(life -> !deadLives.contains(life));
    }

    /// `RingDrainHead(rState, r)`, as a life: the DRAINING member of `ring` with the least drainSeq.
    static Option<Life> drainHead(Map<NodeId, NodeRecord> records, RingId ring) {
        return Option.from(records.entrySet()
                                  .stream()
                                  .filter(drainingIn(ring))
                                  .min(HEAD_ORDER)
                                  .map(RingDrainQueue::lifeOf));
    }

    private static Stream<RingId> rings(Map<NodeId, NodeRecord> records) {
        return records.values()
                      .stream()
                      .map(NodeRecord::ring)
                      .distinct();
    }

    private static Option<Map.Entry<RingId, Set<Life>>> ringCommand(Map<NodeId, NodeRecord> records,
                                                                    Set<Life> deadLives,
                                                                    Map<RingId, FenceRecord> ringFenceHolder,
                                                                    RingId ring) {
        return commandedLife(records, deadLives, ringFenceHolder, ring).map(life -> Map.entry(ring, Set.of(life)));
    }

    private static Predicate<Map.Entry<NodeId, NodeRecord>> drainingIn(RingId ring) {
        return entry -> isDraining(entry.getValue(), ring);
    }

    private static boolean isDraining(NodeRecord record, RingId ring) {
        return record.ring()
                     .equals(ring) && record.phase() == NodePhase.DRAINING;
    }

    private static long drainSeqOf(Map.Entry<NodeId, NodeRecord> entry) {
        return entry.getValue()
                    .drainSeq();
    }

    private static Life lifeOf(Map.Entry<NodeId, NodeRecord> entry) {
        return Life.life(entry.getKey(),
                         entry.getValue().boot());
    }

    record unused() implements RingDrainQueue {}
}
