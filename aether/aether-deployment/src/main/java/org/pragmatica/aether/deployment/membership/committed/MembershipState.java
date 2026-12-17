// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.membership.committed;

import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.pragmatica.consensus.NodeId;
import org.pragmatica.lang.Option;

import static org.pragmatica.lang.Option.option;
import static org.pragmatica.lang.Option.some;


/// The leader-side state the membership step reads and writes: the model's leader-side variables, as the code keeps them
/// (package-info, "Representation").
///
/// - `records`: `rec`. A NodeId with no entry is `EmptyRecord` (phase `"NONE"`); no entry is ever removed (A-2).
/// - `deadLives`: `deadLives`.
/// - `leader`, `leaderTerm`: `leader` (`0` is none), `leaderTerm`.
/// - `commanded`: `leaderPins[leader]`, the only entry `ActiveCommanded` reads; written only by [#withProjectedPins()].
/// - `ringFenceHolder`: `ringFenceHolder`; a ring with no entry is `NoFence`.
/// - `ringEpoch`: `ringEpoch`; a ring with no entry is at epoch 0.
/// - `committedSlot`: `committedSlot`.
public record MembershipState(Map<NodeId, NodeRecord> records,
                              Set<Life> deadLives,
                              Option<NodeId> leader,
                              long leaderTerm,
                              Map<RingId, Set<Life>> commanded,
                              Map<RingId, FenceRecord> ringFenceHolder,
                              Map<RingId, Long> ringEpoch,
                              long committedSlot) {
    public MembershipState {
        records = Map.copyOf(records);
        deadLives = Set.copyOf(deadLives);
        commanded = Map.copyOf(commanded);
        ringFenceHolder = Map.copyOf(ringFenceHolder);
        ringEpoch = Map.copyOf(ringEpoch);
    }

    public static MembershipState membershipState(Map<NodeId, NodeRecord> records,
                                                  Set<Life> deadLives,
                                                  Option<NodeId> leader,
                                                  long leaderTerm,
                                                  Map<RingId, Set<Life>> commanded,
                                                  Map<RingId, FenceRecord> ringFenceHolder,
                                                  Map<RingId, Long> ringEpoch,
                                                  long committedSlot) {
        return new MembershipState(records,
                                   deadLives,
                                   leader,
                                   leaderTerm,
                                   commanded,
                                   ringFenceHolder,
                                   ringEpoch,
                                   committedSlot);
    }

    /// `rec[n]`, absent for `EmptyRecord`.
    public Option<NodeRecord> recordOf(NodeId node) {
        return option(records.get(node));
    }

    /// `LeaderReady == genesisCommitted /\ leader \in CommittedVoters(rec)`. The `genesisCommitted` conjunct is implied
    /// by the second: before genesis no record is ACTIVE or DRAINING (only `LeaderGenesisAttempt` and actions that
    /// require `LeaderReady` write a voter phase).
    public boolean leaderReady() {
        return leader.flatMap(this::recordOf)
                     .filter(NodeRecord::isVoter)
                     .isPresent();
    }

    /// `CommittedVoters(rec)`.
    public Set<NodeId> committedVoters() {
        return nodesWhere(NodeRecord::isVoter);
    }

    /// `WriteViewOf(rec, r)`: the ACTIVE members of `ring`.
    public Set<NodeId> writeView(RingId ring) {
        return nodesWhere(record -> record.ring()
                                          .equals(ring) && record.phase() == NodePhase.ACTIVE);
    }

    /// `ReadViewOf(rec, r)`: the ACTIVE and DRAINING members of `ring`.
    public Set<NodeId> readView(RingId ring) {
        return nodesWhere(record -> record.ring()
                                          .equals(ring) && record.isVoter());
    }

    public long ringEpochOf(RingId ring) {
        return ringEpoch.getOrDefault(ring, 0L);
    }

    /// `[rec EXCEPT ![n] = record]`.
    public MembershipState withRecord(NodeId node, NodeRecord record) {
        var next = new HashMap<>(records);

        next.put(node, record);

        return membershipState(next, deadLives, leader, leaderTerm, commanded, ringFenceHolder, ringEpoch, committedSlot);
    }

    /// `deadLives \cup {life}`.
    public MembershipState withDeadLife(Life life) {
        return membershipState(records,
                               Stream.concat(deadLives.stream(),
                                             Stream.of(life))
                                     .collect(Collectors.toUnmodifiableSet()),
                               leader,
                               leaderTerm,
                               commanded,
                               ringFenceHolder,
                               ringEpoch,
                               committedSlot);
    }

    /// `[ringEpoch EXCEPT ![r] = @ + 1]`.
    public MembershipState withRingEpochBumped(RingId ring) {
        var next = new HashMap<>(ringEpoch);

        next.put(ring, ringEpochOf(ring) + 1);

        return membershipState(records, deadLives, leader, leaderTerm, commanded, ringFenceHolder, next, committedSlot);
    }

    /// `leader' = newLeader /\ leaderTerm' = term`.
    public MembershipState withLeader(NodeId newLeader, long term) {
        return membershipState(records,
                               deadLives,
                               some(newLeader),
                               term,
                               commanded,
                               ringFenceHolder,
                               ringEpoch,
                               committedSlot);
    }

    /// `committedSlot' = slot`.
    public MembershipState withCommittedSlot(long slot) {
        return membershipState(records, deadLives, leader, leaderTerm, commanded, ringFenceHolder, ringEpoch, slot);
    }

    /// `leaderPins' = [leaderPins EXCEPT ![leader] = ProjectAllCommanded(rec', deadLives', ringFenceHolder')]`: the one
    /// writer of `commanded` (INV-P), recomputing the whole set from the state it is called on.
    public MembershipState withProjectedPins() {
        return membershipState(records,
                               deadLives,
                               leader,
                               leaderTerm,
                               RingDrainQueue.projectAllCommanded(records, deadLives, ringFenceHolder),
                               ringFenceHolder,
                               ringEpoch,
                               committedSlot);
    }

    private Set<NodeId> nodesWhere(Predicate<NodeRecord> test) {
        return records.entrySet()
                      .stream()
                      .filter(entry -> test.test(entry.getValue()))
                      .map(Map.Entry::getKey)
                      .collect(Collectors.toUnmodifiableSet());
    }
}
