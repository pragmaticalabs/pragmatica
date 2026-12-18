// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.membership.committed;

import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.pragmatica.consensus.NodeId;
import org.pragmatica.lang.Option;

import static org.pragmatica.lang.Option.none;


/// One committed node record (the model's `rec[n]`, membership.md §7.2.1 `NodeRecordValue`). `ep` is the record epoch:
/// every transition below raises it by exactly one (RecordEpochStepMonotonic) and stamps the committing leader's term.
/// `ring` is the model's constant `RingAssign[n]`, fixed at admission. Local to this package until lane L1 lands the wire
/// type.
public record NodeRecord(NodePhase phase,
                         long ep,
                         long term,
                         long boot,
                         RingId ring,
                         long drainSeq,
                         DrainOutcome drainOutcome,
                         Option<NodeId> replacedBy,
                         Set<Long> atRiskLives) {
    public NodeRecord {
        atRiskLives = Set.copyOf(atRiskLives);
    }

    public static NodeRecord nodeRecord(NodePhase phase,
                                        long ep,
                                        long term,
                                        long boot,
                                        RingId ring,
                                        long drainSeq,
                                        DrainOutcome drainOutcome,
                                        Option<NodeId> replacedBy,
                                        Set<Long> atRiskLives) {
        return new NodeRecord(phase, ep, term, boot, ring, drainSeq, drainOutcome, replacedBy, atRiskLives);
    }

    /// `∅ -> ADMITTED`: `[EmptyRecord EXCEPT !.phase = "ADMITTED", !.ep = @ + 1, !.term = leaderTerm, !.boot = b]`.
    public static NodeRecord admitted(long boot, RingId ring, long leaderTerm) {
        return nodeRecord(NodePhase.ADMITTED, 1, leaderTerm, boot, ring, 0, DrainOutcome.NONE, none(), Set.of());
    }

    /// `ADMITTED -> ACTIVE`: `[rec[n] EXCEPT !.phase = "ACTIVE", !.ep = @ + 1, !.term = leaderTerm]`.
    public NodeRecord activated(long leaderTerm) {
        return nodeRecord(NodePhase.ACTIVE,
                          ep + 1,
                          leaderTerm,
                          boot,
                          ring,
                          drainSeq,
                          drainOutcome,
                          replacedBy,
                          atRiskLives);
    }

    /// `ADMITTED -> DEPARTED`: `[rec[n] EXCEPT !.phase = "DEPARTED", !.ep = @ + 1, !.term = leaderTerm,
    /// !.drainOutcome = "NONE_NEVER_JOINED"]`.
    public NodeRecord neverJoined(long leaderTerm) {
        return nodeRecord(NodePhase.DEPARTED,
                          ep + 1,
                          leaderTerm,
                          boot,
                          ring,
                          drainSeq,
                          DrainOutcome.NONE_NEVER_JOINED,
                          replacedBy,
                          atRiskLives);
    }

    /// `ACTIVE -> DEPARTED`: `[rec[n] EXCEPT !.phase = "DEPARTED", !.ep = @ + 1, !.term = leaderTerm, !.drainSeq = 0,
    /// !.drainOutcome = "NONE_UNPLANNED_FAILURE", !.atRiskLives = @ \cup {rec[n].boot}]`.
    public NodeRecord departedUnplanned(long leaderTerm) {
        return nodeRecord(NodePhase.DEPARTED,
                          ep + 1,
                          leaderTerm,
                          boot,
                          ring,
                          0,
                          DrainOutcome.NONE_UNPLANNED_FAILURE,
                          replacedBy,
                          withThisLifeAtRisk());
    }

    /// `ACTIVE -> DRAINING`: `[rec[n] EXCEPT !.phase = "DRAINING", !.ep = @ + 1, !.term = leaderTerm, !.drainSeq = seq]`.
    public NodeRecord drainQueued(long leaderTerm, long seq) {
        return nodeRecord(NodePhase.DRAINING,
                          ep + 1,
                          leaderTerm,
                          boot,
                          ring,
                          seq,
                          drainOutcome,
                          replacedBy,
                          atRiskLives);
    }

    /// `DRAINING -> ACTIVE`: `[rec[n] EXCEPT !.phase = "ACTIVE", !.ep = @ + 1, !.term = leaderTerm, !.drainSeq = 0]`.
    public NodeRecord drainCancelled(long leaderTerm) {
        return nodeRecord(NodePhase.ACTIVE,
                          ep + 1,
                          leaderTerm,
                          boot,
                          ring,
                          0,
                          drainOutcome,
                          replacedBy,
                          atRiskLives);
    }

    /// `DRAINING -> DEPARTED` at the end of a drain: `[rec[n] EXCEPT !.phase = "DEPARTED", !.ep = @ + 1,
    /// !.term = leaderTerm, !.drainSeq = 0, !.drainOutcome = outcome, !.atRiskLives = IF outcome = "AT_RISK" THEN
    /// @ \cup {rec[n].boot} ELSE @]`.
    public NodeRecord drainEnded(long leaderTerm, DrainOutcome outcome) {
        return nodeRecord(NodePhase.DEPARTED,
                          ep + 1,
                          leaderTerm,
                          boot,
                          ring,
                          0,
                          outcome,
                          replacedBy,
                          outcome == DrainOutcome.AT_RISK
                          ? withThisLifeAtRisk()
                          : atRiskLives);
    }

    /// A queued drain promoted to its ring's head: `[rec[n] EXCEPT !.ep = @ + 1, !.term = leaderTerm]`.
    public NodeRecord promoted(long leaderTerm) {
        return nodeRecord(phase,
                          ep + 1,
                          leaderTerm,
                          boot,
                          ring,
                          drainSeq,
                          drainOutcome,
                          replacedBy,
                          atRiskLives);
    }

    public boolean isVoter() {
        return phase.isVoter();
    }

    private Set<Long> withThisLifeAtRisk() {
        return Stream.concat(atRiskLives.stream(),
                             Stream.of(boot))
                     .collect(Collectors.toUnmodifiableSet());
    }
}
