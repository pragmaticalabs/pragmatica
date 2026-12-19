/*
 *  Copyright (c) 2020-2025 Sergiy Yevtushenko.
 *
 *  Licensed under the Apache License, Version 2.0 (the "License");
 *  you may not use this file except in compliance with the License.
 *  You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 *  Unless required by applicable law or agreed to in writing, software
 *  distributed under the License is distributed on an "AS IS" BASIS,
 *  WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *  See the License for the specific language governing permissions and
 *  limitations under the License.
 */
package org.pragmatica.consensus.rabia.engine;

import java.util.List;
import java.util.Set;
import java.util.function.BiFunction;
import java.util.function.BiPredicate;

import org.pragmatica.consensus.rabia.engine.EngineEvent.ApplySuccess;
import org.pragmatica.consensus.rabia.engine.EngineEvent.BallotOrPropose;
import org.pragmatica.consensus.rabia.engine.EngineEvent.ReconfigurationRequest;
import org.pragmatica.consensus.rabia.engine.EngineEvent.SyncMetaResp;
import org.pragmatica.consensus.rabia.engine.EngineEvent.ValueDigest;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Functions.Fn2;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.utils.Causes;

import static org.pragmatica.lang.Result.success;


/// The Rabia engine transition table (spec §3.2) as data: one [Row] per table row, each tagged with its row id.
///
/// Every row's guard is evaluated independently, so a gap (no row) or an overlap (two rows) is observable rather than
/// hidden behind a first-match `if` chain. [#step] dispatches to the single matching row (totality, R1-04 / R4-03);
/// EngineFsmTotalityTest enumerates every (state, event, guard valuation) and asserts exactly one row matches.
public sealed interface EngineFsm {
    /// The ballot eligibility window (R-I1b, row 92): `W = 100 >= MAX_PHASE_AHEAD`.
    long W = 100;
    /// The far-ahead threshold of the `farAhead` shorthand (row 92).
    long MAX_PHASE_AHEAD = 100;

    /// One table row: the states and events it covers, its guard, its next state (empty = unchanged) and its effects.
    record Row(String id,
               Set<EngineState> states,
               Set<Class<? extends EngineEvent>> events,
               BiPredicate<GuardView, EngineEvent> guard,
               Option<EngineState> next,
               BiFunction<GuardView, EngineEvent, List<EngineEffect>> effects) {
        public static Row row(String id,
                              Set<EngineState> states,
                              Set<Class<? extends EngineEvent>> events,
                              BiPredicate<GuardView, EngineEvent> guard,
                              Option<EngineState> next,
                              BiFunction<GuardView, EngineEvent, List<EngineEffect>> effects) {
            return new Row(id, Set.copyOf(states), Set.copyOf(events), guard, next, effects);
        }

        boolean matches(GuardView view, EngineEvent event) {
            return states.contains(view.state())
                   && events.contains(event.getClass())
                   && guard.test(view, event);
        }

        Transition fire(GuardView view, EngineEvent event) {
            return Transition.transition(id,
                                         next.or(view.state()),
                                         effects.apply(view, event));
        }
    }

    /// The outcome of one dispatch: the row that fired, the next state and the row's effects in execution order.
    record Transition(String row, EngineState next, List<EngineEffect> effects) {
        public static Transition transition(String row, EngineState next, List<EngineEffect> effects) {
            return new Transition(row, next, List.copyOf(effects));
        }
    }

    /// A dispatch that found no row or more than one: the table is not total at that point.
    sealed interface TableError extends Cause {
        record NoMatchingRow(EngineState state, String event, String message) implements TableError {
            static final Fn2<NoMatchingRow, EngineState, String> FACTORY = Causes.forTwoValues("No transition row matches (%s, %s)",
                                                                                               NoMatchingRow::new);
        }

        record AmbiguousRows(String cell, List<String> rows, String message) implements TableError {
            static final Fn2<AmbiguousRows, String, List<String>> FACTORY = Causes.forTwoValues("Several transition rows match %s: %s",
                                                                                                AmbiguousRows::new);
        }
    }

    /// Dispatch `event` in `view`: the transition of the single matching row, or a [TableError] when no row or more
    /// than one matches. This is the one run-time enforcer of totality: an overlap is reported, never resolved by order.
    static Result<Transition> step(GuardView view, EngineEvent event) {
        return single(view, event, matchingRows(view, event)).map(row -> row.fire(view, event));
    }

    /// Every row whose state, event and guard match. A total, disjoint table yields exactly one.
    static List<Row> matchingRows(GuardView view, EngineEvent event) {
        return EngineTable.ROWS.stream()
                               .filter(row -> row.matches(view, event))
                               .toList();
    }

    /// The rows of the table, in spec order.
    static List<Row> rows() {
        return EngineTable.ROWS;
    }

    private static Result<Row> single(GuardView view, EngineEvent event, List<Row> rows) {
        return switch (rows.size()) {
            case 0 -> TableError.NoMatchingRow.FACTORY.apply(view.state(),
                                                             event.getClass().getSimpleName()).result();
            case 1 -> success(rows.getFirst());
            default -> TableError.AmbiguousRows.FACTORY.apply(view.state() + "/" + event.getClass().getSimpleName(),
                                                              rows.stream().map(Row::id).toList()).result();
        };
    }

    // ---- Guard shorthands (spec §3.2), each written once; the rows in EngineTable name them. ----
    /// `validGenesis(cfg)`: `cfg.epoch == 0 ∧ selfVoterId ∈ cfg.roster ∧ cfg.engineIncarnationId == localEngineIncarnationId`.
    static boolean validGenesis(GuardView view, VoterConfiguration cfg) {
        return cfg.epoch() == 0
               && selfIn(view, cfg)
               && fromLocalIncarnation(view, cfg);
    }

    /// `validSyncResp(r)`: `r.roundId == syncRoundId ∧ r.sender ∈ r.cfg.roster ∧ r.cfg.epoch >= voters.epoch`.
    static boolean validSyncResp(GuardView view, SyncMetaResp r) {
        return r.roundId() == view.syncRoundId()
               && senderInOwnRoster(r)
               && r.cfg()
                   .epoch() >= view.votersEpoch();
    }

    /// `confirmedQuorum(r)`: owned by the sync coordinator over `Q_k(r)`; the view carries the precomputed value.
    static boolean confirmedQuorum(GuardView view) {
        return view.confirmedQuorum();
    }

    /// `maxDonorPhase > currentPhase`: `maxDonorPhase` is owned by the sync coordinator over `Q_k(r)`; the view carries it.
    static boolean donorAhead(GuardView view) {
        return view.maxDonorPhase() > view.currentPhase();
    }

    /// `validSnap(s, cfg)`: `s > currentPhase ∧ cfg.engineIncarnationId == localEngineIncarnationId`.
    static boolean validSnap(GuardView view, long s, VoterConfiguration cfg) {
        return s > view.currentPhase() && fromLocalIncarnation(view, cfg);
    }

    /// `validReconfigRequest(cmd)`: `cmd.baseEpoch == voters.epoch ∧ |cmd.targetVoters Δ voters.roster| == 1 ∧
    /// uniqueVoterIds(cmd.targetVoters)`.
    static boolean validReconfigRequest(GuardView view, ReconfigurationRequest cmd) {
        return cmd.baseEpoch() == view.votersEpoch()
               && symmetricDifference(cmd.targetVoters(), view.votersSeats()) == 1
               && uniqueVoterIds(cmd.targetVoters());
    }

    /// `uniqueVoterIds(targets)` (R-I8): one seat per NodeId. A seat's `bootToken != 0` already holds by construction
    /// ([VoterId#voterId] admits positive tokens only), so the check left is one entry per NodeId.
    static boolean uniqueVoterIds(List<VoterId> targets) {
        return targets.stream()
                      .map(VoterId::nodeId)
                      .distinct()
                      .count() == targets.size();
    }

    /// `conflictHit(s, val)`: `s ∈ [currentPhase - 100, currentPhase - 1] ∧ val != decidedDigest[s]`. A slot with no
    /// recorded digest (known only by snapshot) has nothing to differ from, so it is no hit.
    static boolean conflictHit(GuardView view, long s, ValueDigest val) {
        return s >= view.currentPhase() - 100
               && s <= view.currentPhase() - 1
               && differsFromDecided(view, s, val);
    }

    /// `farAhead`: `observedClusterPhase > currentPhase + MAX_PHASE_AHEAD`.
    static boolean farAhead(GuardView view) {
        return view.observedClusterPhase() > view.currentPhase() + MAX_PHASE_AHEAD;
    }

    /// `decisionGapExpired`: `slotStallTimer >= DECISION_GAP_TIMEOUT`; a disarmed timer has not expired.
    static boolean decisionGapExpired(GuardView view) {
        return view.slotStallTimer()
                   .filter(elapsed -> elapsed.compareTo(view.decisionGapTimeout()) >= 0)
                   .isPresent();
    }

    /// R-I1b BallotEligibilityGate, `eligibleBallot(msg)`: `msg.epoch == voters.epoch ∧ msg.sender ∈ voters.roster ∧
    /// currentPhase <= msg.slot <= currentPhase + W`.
    static boolean eligibleBallot(GuardView view, BallotOrPropose msg) {
        return msg.epoch() == view.votersEpoch()
               && view.inVoters(msg.sender())
               && inBallotWindow(view, msg.slot());
    }

    /// `hasStallRebroadcastData`: owned by PhaseData; the view carries the precomputed value.
    static boolean hasStallRebroadcastData(GuardView view) {
        return view.hasStallRebroadcastData();
    }

    /// `isTrustedPeer(p)`: `p ∈ voters.roster ∨ p ∈ voterHistory ∨ p ∈ admittedCores`.
    static boolean isTrustedPeer(GuardView view, VoterId p) {
        return view.inVoters(p) || view.voterHistory()
                                       .contains(p) || view.admittedCores()
                                                           .contains(p);
    }

    /// `selfVoterId ∈ voters.roster`.
    static boolean selfInVoters(GuardView view) {
        return view.inVoters(view.selfVoterId());
    }

    /// `selfVoterId ∈ cfg.roster`.
    static boolean selfIn(GuardView view, VoterConfiguration cfg) {
        return cfg.roster()
                  .contains(view.selfVoterId());
    }

    /// `qseq > lastQuorumSeq`: a quorum notice newer than the last one applied.
    static boolean freshQuorumSeq(GuardView view, long qseq) {
        return qseq > view.lastQuorumSeq();
    }

    /// `val.reconfig`: the applied value is a reconfiguration.
    static boolean isReconfig(ApplySuccess applied) {
        return applied.reconfig()
                      .isPresent();
    }

    /// `selfVoterId ∈ val.reconfig.newRoster`; false when the value is not a reconfiguration.
    static boolean selfInNewRoster(GuardView view, ApplySuccess applied) {
        return applied.reconfig()
                      .filter(roster -> roster.contains(view.selfVoterId()))
                      .isPresent();
    }

    /// `r.sender ∈ r.cfg.roster`.
    private static boolean senderInOwnRoster(SyncMetaResp r) {
        return r.cfg()
                .roster()
                .contains(r.sender());
    }

    /// `cfg.engineIncarnationId == localEngineIncarnationId`.
    private static boolean fromLocalIncarnation(GuardView view, VoterConfiguration cfg) {
        return cfg.engineIncarnationId()
                  .equals(view.localEngineIncarnationId());
    }

    /// `val != decidedDigest[s]`, false when no digest is recorded for `s`.
    private static boolean differsFromDecided(GuardView view, long s, ValueDigest val) {
        return view.decidedDigests()
                   .digestOf(s)
                   .filter(digest -> !digest.equals(val))
                   .isPresent();
    }

    /// `currentPhase <= slot <= currentPhase + W`.
    private static boolean inBallotWindow(GuardView view, long slot) {
        return slot >= view.currentPhase() && slot <= view.currentPhase() + W;
    }

    /// `|target Δ roster|` over seats.
    private static long symmetricDifference(List<VoterId> target, List<VoterId> roster) {
        return missingFrom(target.stream().distinct().toList(),
                           roster) + missingFrom(roster, target);
    }

    /// How many of `voters` are absent from `others`.
    private static long missingFrom(List<VoterId> voters, List<VoterId> others) {
        return voters.stream()
                     .filter(voter -> !others.contains(voter))
                     .count();
    }

    record unused() implements EngineFsm {}
}
