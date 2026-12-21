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
/// - `nextDrainSeq`: `nextDrainSeq`; a ring with no entry is at 1 (the model's `Init`). `MaxDrainSeq` bounds the model's
///   state space only; the code has no such limit.
/// - `replicaReported`: the NodeIds whose `replicaReported[n]` is TRUE.
///
/// `ringFenceHolder`, `nextDrainSeq` and `ringEpoch` are leader-only state the model keeps across a leader change. A new
/// leader process reads the first two from the committed `RingStateKey` (A-6, Q-L5B-2): `MembershipSlice` projects them
/// from it. GLOBAL's `ringEpoch` is `GlobalRingAuthority`'s (C-L5B-3 am.1), so the one held here is not committed.
public record MembershipState(Map<NodeId, NodeRecord> records,
                              Set<Life> deadLives,
                              Option<NodeId> leader,
                              long leaderTerm,
                              Map<RingId, Set<Life>> commanded,
                              Map<RingId, FenceRecord> ringFenceHolder,
                              Map<RingId, Long> ringEpoch,
                              long committedSlot,
                              Map<RingId, Long> nextDrainSeq,
                              Set<NodeId> replicaReported) {
    public MembershipState {
        records = Map.copyOf(records);
        deadLives = Set.copyOf(deadLives);
        commanded = Map.copyOf(commanded);
        ringFenceHolder = Map.copyOf(ringFenceHolder);
        ringEpoch = Map.copyOf(ringEpoch);
        nextDrainSeq = Map.copyOf(nextDrainSeq);
        replicaReported = Set.copyOf(replicaReported);
    }

    public static MembershipState membershipState(Map<NodeId, NodeRecord> records,
                                                  Set<Life> deadLives,
                                                  Option<NodeId> leader,
                                                  long leaderTerm,
                                                  Map<RingId, Set<Life>> commanded,
                                                  Map<RingId, FenceRecord> ringFenceHolder,
                                                  Map<RingId, Long> ringEpoch,
                                                  long committedSlot,
                                                  Map<RingId, Long> nextDrainSeq,
                                                  Set<NodeId> replicaReported) {
        return new MembershipState(records,
                                   deadLives,
                                   leader,
                                   leaderTerm,
                                   commanded,
                                   ringFenceHolder,
                                   ringEpoch,
                                   committedSlot,
                                   nextDrainSeq,
                                   replicaReported);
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

    /// `nextDrainSeq[r]`: the drainSeq the ring's next queued drain takes.
    public long nextDrainSeqOf(RingId ring) {
        return nextDrainSeq.getOrDefault(ring, 1L);
    }

    /// `RingDrainHead(rec, r)`, absent for the model's `0` (no DRAINING member).
    public Option<NodeId> drainHead(RingId ring) {
        return RingDrainQueue.drainHead(records, ring).map(Life::node);
    }

    /// `life \in leaderPins[leader][r]`.
    public boolean isCommanded(RingId ring, Life life) {
        return commanded.getOrDefault(ring,
                                      Set.of())
                        .contains(life);
    }

    /// `ringFenceHolder[r]`, absent for `NoFence`.
    public Option<FenceRecord> fenceOf(RingId ring) {
        return option(ringFenceHolder.get(ring));
    }

    /// `[rec EXCEPT ![n] = record]`.
    public MembershipState withRecord(NodeId node, NodeRecord record) {
        var next = new HashMap<>(records);

        next.put(node, record);

        return membershipState(next,
                               deadLives,
                               leader,
                               leaderTerm,
                               commanded,
                               ringFenceHolder,
                               ringEpoch,
                               committedSlot,
                               nextDrainSeq,
                               replicaReported);
    }

    /// `[rec EXCEPT ![n] = added[n]]` for every `n` of `added`.
    public MembershipState withRecords(Map<NodeId, NodeRecord> added) {
        var next = new HashMap<>(records);

        next.putAll(added);

        return membershipState(next,
                               deadLives,
                               leader,
                               leaderTerm,
                               commanded,
                               ringFenceHolder,
                               ringEpoch,
                               committedSlot,
                               nextDrainSeq,
                               replicaReported);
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
                               committedSlot,
                               nextDrainSeq,
                               replicaReported);
    }

    /// `[ringEpoch EXCEPT ![r] = @ + 1]`.
    public MembershipState withRingEpochBumped(RingId ring) {
        return withRingEpoch(ring, ringEpochOf(ring) + 1);
    }

    /// `[ringEpoch EXCEPT ![r] = epoch]`.
    public MembershipState withRingEpoch(RingId ring, long epoch) {
        var next = new HashMap<>(ringEpoch);

        next.put(ring, epoch);

        return membershipState(records,
                               deadLives,
                               leader,
                               leaderTerm,
                               commanded,
                               ringFenceHolder,
                               next,
                               committedSlot,
                               nextDrainSeq,
                               replicaReported);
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
                               committedSlot,
                               nextDrainSeq,
                               replicaReported);
    }

    /// `committedSlot' = slot`.
    public MembershipState withCommittedSlot(long slot) {
        return membershipState(records,
                               deadLives,
                               leader,
                               leaderTerm,
                               commanded,
                               ringFenceHolder,
                               ringEpoch,
                               slot,
                               nextDrainSeq,
                               replicaReported);
    }

    /// `[nextDrainSeq EXCEPT ![r] = seq + 1]`, `seq` being the ring's current `nextDrainSeq`.
    public MembershipState withDrainSeqIssued(RingId ring) {
        var next = new HashMap<>(nextDrainSeq);

        next.put(ring, nextDrainSeqOf(ring) + 1);

        return membershipState(records,
                               deadLives,
                               leader,
                               leaderTerm,
                               commanded,
                               ringFenceHolder,
                               ringEpoch,
                               committedSlot,
                               next,
                               replicaReported);
    }

    /// `[ringFenceHolder EXCEPT ![r] = fence]`.
    public MembershipState withFence(RingId ring, FenceRecord fence) {
        var next = new HashMap<>(ringFenceHolder);

        next.put(ring, fence);

        return withFences(next);
    }

    /// `[ringFenceHolder EXCEPT ![r] = NoFence]`.
    public MembershipState withoutFence(RingId ring) {
        var next = new HashMap<>(ringFenceHolder);

        next.remove(ring);

        return withFences(next);
    }

    /// `[replicaReported EXCEPT ![n] = TRUE]`.
    public MembershipState withReplicaReported(NodeId node) {
        return membershipState(records,
                               deadLives,
                               leader,
                               leaderTerm,
                               commanded,
                               ringFenceHolder,
                               ringEpoch,
                               committedSlot,
                               nextDrainSeq,
                               Stream.concat(replicaReported.stream(),
                                             Stream.of(node))
                                     .collect(Collectors.toUnmodifiableSet()));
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
                               committedSlot,
                               nextDrainSeq,
                               replicaReported);
    }

    private MembershipState withFences(Map<RingId, FenceRecord> fences) {
        return membershipState(records,
                               deadLives,
                               leader,
                               leaderTerm,
                               commanded,
                               fences,
                               ringEpoch,
                               committedSlot,
                               nextDrainSeq,
                               replicaReported);
    }

    private Set<NodeId> nodesWhere(Predicate<NodeRecord> test) {
        return records.entrySet()
                      .stream()
                      .filter(entry -> test.test(entry.getValue()))
                      .map(Map.Entry::getKey)
                      .collect(Collectors.toUnmodifiableSet());
    }
}
