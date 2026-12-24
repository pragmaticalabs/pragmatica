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
import java.util.stream.Stream;

import org.pragmatica.consensus.rabia.engine.EngineFsmFixtures.Knobs;
import org.pragmatica.lang.Option;

import static org.pragmatica.consensus.rabia.engine.EngineEvent.ApplySuccess.applySuccess;
import static org.pragmatica.consensus.rabia.engine.EngineEvent.BallotOrPropose.ballotOrPropose;
import static org.pragmatica.consensus.rabia.engine.EngineEvent.ClusterQuorumActive.clusterQuorumActive;
import static org.pragmatica.consensus.rabia.engine.EngineEvent.ClusterQuorumLost.clusterQuorumLost;
import static org.pragmatica.consensus.rabia.engine.EngineEvent.Decision.decision;
import static org.pragmatica.consensus.rabia.engine.EngineEvent.FarFutureOrGapTimeout.farFutureOrGapTimeout;
import static org.pragmatica.consensus.rabia.engine.EngineEvent.FormedPeerDiscovered.formedPeerDiscovered;
import static org.pragmatica.consensus.rabia.engine.EngineEvent.GenesisConfigCommitted.genesisConfigCommitted;
import static org.pragmatica.consensus.rabia.engine.EngineEvent.NewBatch.newBatch;
import static org.pragmatica.consensus.rabia.engine.EngineEvent.ReconfigurationRequest.reconfigurationRequest;
import static org.pragmatica.consensus.rabia.engine.EngineEvent.RoundRequest.roundRequest;
import static org.pragmatica.consensus.rabia.engine.EngineEvent.SlotResendTick.slotResendTick;
import static org.pragmatica.consensus.rabia.engine.EngineEvent.SnapshotInstallComplete.snapshotInstallComplete;
import static org.pragmatica.consensus.rabia.engine.EngineEvent.StopRequested.stopRequested;
import static org.pragmatica.consensus.rabia.engine.EngineEvent.SubmitBatch.submitBatch;
import static org.pragmatica.consensus.rabia.engine.EngineEvent.SyncMetaReq.syncMetaReq;
import static org.pragmatica.consensus.rabia.engine.EngineEvent.SyncMetaResp.syncMetaResp;
import static org.pragmatica.consensus.rabia.engine.EngineEvent.SyncRetryTimeout.syncRetryTimeout;
import static org.pragmatica.consensus.rabia.engine.EngineFsmExpectedRows.Expected.expected;
import static org.pragmatica.consensus.rabia.engine.EngineFsmFixtures.*;
import static org.pragmatica.consensus.rabia.engine.EngineState.*;
import static org.pragmatica.consensus.rabia.engine.IdentityFixtures.seat;


/// The expected-row table: one entry per (view valuation, event) with the row id and next state the spec's table
/// (rabia.md §3.2, rows T-01 .. T-39b, md5 2f10234158886b80cc091f381f024eef) assigns to it, written as literals from
/// the spec's Guard and Next columns and never computed by [EngineFsm]'s guards.
///
/// Every numeric guard term is sampled at bound - 1, bound and bound + 1, so a boundary shifted by one that keeps the
/// partition intact still lands on a different row than the entry names. Each entry is a point of the totality
/// domain (EngineFsmTotalityTest checks that every entry is reached); the view defaults are those of [Knobs#knobs]:
/// voters WITH_SELF at EPOCH, currentPhase PHASE, lastQuorumSeq QSEQ, syncRoundId SYNC_ROUND, quorumActive, not
/// inFlight, observedClusterPhase PHASE, slot stall timer disarmed, digests recorded below PHASE except PHASE - 50.
sealed interface EngineFsmExpectedRows {
    /// One expected-row entry: the view knobs, the event, the spec row that must fire and the spec's next state.
    record Expected(Knobs knobs, EngineEvent event, String row, EngineState next) {
        static Expected expected(Knobs knobs, EngineEvent event, String row, EngineState next) {
            return new Expected(knobs, event, row, next);
        }
    }

    List<Expected> ENTRIES = Stream.of(quorumSeq(),
                                       farAhead(),
                                       decisionGap(),
                                       snapshot(),
                                       syncResponse(),
                                       catchingUpDecision(),
                                       conflictWindow(),
                                       ballots(),
                                       syncRequests(),
                                       roundRequests(),
                                       genesis(),
                                       reconfiguration(),
                                       applySuccessRows(),
                                       remainingRows())
                                   .flatMap(List::stream)
                                   .toList();

    /// `freshQuorumSeq`, `qseq > lastQuorumSeq` at QSEQ - 1, QSEQ, QSEQ + 1, in every live state: T-04a..d, T-13a..f,
    /// T-26a/b, T-27a/b, T-33, T-34b, T-35a/b.
    static List<Expected> quorumSeq() {
        return List.of(expected(at(GENESIS_PENDING), clusterQuorumLost(QSEQ - 1), "T-04b", GENESIS_PENDING),
                       expected(at(GENESIS_PENDING), clusterQuorumLost(QSEQ), "T-04b", GENESIS_PENDING),
                       expected(at(GENESIS_PENDING), clusterQuorumLost(QSEQ + 1), "T-04a", GENESIS_PENDING),
                       expected(at(GENESIS_PENDING), clusterQuorumActive(QSEQ - 1), "T-04d", GENESIS_PENDING),
                       expected(at(GENESIS_PENDING), clusterQuorumActive(QSEQ), "T-04d", GENESIS_PENDING),
                       expected(at(GENESIS_PENDING), clusterQuorumActive(QSEQ + 1), "T-04c", GENESIS_PENDING),
                       expected(at(CATCHING_UP), clusterQuorumLost(QSEQ - 1), "T-13c", CATCHING_UP),
                       expected(at(CATCHING_UP), clusterQuorumLost(QSEQ), "T-13c", CATCHING_UP),
                       expected(at(CATCHING_UP), clusterQuorumLost(QSEQ + 1), "T-13a", PAUSED),
                       expected(at(CATCHING_UP).voters(Voters.WITHOUT_SELF),
                                clusterQuorumLost(QSEQ + 1),
                                "T-13b",
                                CATCHING_UP),
                       expected(at(CATCHING_UP), clusterQuorumActive(QSEQ - 1), "T-13f", CATCHING_UP),
                       expected(at(CATCHING_UP), clusterQuorumActive(QSEQ), "T-13f", CATCHING_UP),
                       expected(at(CATCHING_UP), clusterQuorumActive(QSEQ + 1), "T-13d", CATCHING_UP),
                       expected(at(CATCHING_UP).inFlight(true), clusterQuorumActive(QSEQ + 1), "T-13e", CATCHING_UP),
                       expected(at(VOTER), clusterQuorumLost(QSEQ - 1), "T-26b", VOTER),
                       expected(at(VOTER), clusterQuorumLost(QSEQ), "T-26b", VOTER),
                       expected(at(VOTER), clusterQuorumLost(QSEQ + 1), "T-26a", PAUSED),
                       expected(at(VOTER), clusterQuorumActive(QSEQ - 1), "T-27b", VOTER),
                       expected(at(VOTER), clusterQuorumActive(QSEQ), "T-27b", VOTER),
                       expected(at(VOTER), clusterQuorumActive(QSEQ + 1), "T-27a", VOTER),
                       expected(at(PAUSED), clusterQuorumLost(QSEQ - 1), "T-35b", PAUSED),
                       expected(at(PAUSED), clusterQuorumLost(QSEQ), "T-35b", PAUSED),
                       expected(at(PAUSED), clusterQuorumLost(QSEQ + 1), "T-35a", PAUSED),
                       expected(at(PAUSED), clusterQuorumActive(QSEQ - 1), "T-34b", PAUSED),
                       expected(at(PAUSED), clusterQuorumActive(QSEQ), "T-34b", PAUSED),
                       expected(at(PAUSED), clusterQuorumActive(QSEQ + 1), "T-33", VOTER));
    }

    /// `farAhead`, `observedClusterPhase > currentPhase + 100` at PHASE + 99, + 100, + 101: T-33 / T-34 (PAUSED, stale
    /// T-34b wins either way) and T-25a / T-25b (VOTER, timer disarmed).
    static List<Expected> farAhead() {
        return List.of(expected(at(PAUSED).observedClusterPhase(PHASE + 99),
                                clusterQuorumActive(QSEQ + 1),
                                "T-33",
                                VOTER),
                       expected(at(PAUSED).observedClusterPhase(PHASE + 100),
                                clusterQuorumActive(QSEQ + 1),
                                "T-33",
                                VOTER),
                       expected(at(PAUSED).observedClusterPhase(PHASE + 101),
                                clusterQuorumActive(QSEQ + 1),
                                "T-34",
                                CATCHING_UP),
                       expected(at(PAUSED).observedClusterPhase(PHASE + 101), clusterQuorumActive(QSEQ), "T-34b", PAUSED),
                       expected(at(VOTER).observedClusterPhase(PHASE + 99), farFutureOrGapTimeout(), "T-25b", VOTER),
                       expected(at(VOTER).observedClusterPhase(PHASE + 100), farFutureOrGapTimeout(), "T-25b", VOTER),
                       expected(at(VOTER).observedClusterPhase(PHASE + 101),
                                farFutureOrGapTimeout(),
                                "T-25a",
                                CATCHING_UP));
    }

    /// `decisionGapExpired`, `slotStallTimer >= DECISION_GAP_TIMEOUT` at GAP - 1, GAP, GAP + 1 and disarmed (VOTER).
    static List<Expected> decisionGap() {
        return List.of(expected(at(VOTER).slotStallTimer(Option.none()),
                                farFutureOrGapTimeout(),
                                "T-25b",
                                VOTER),
                       expected(at(VOTER).slotStallTimer(Option.some(GAP.plus(-1))),
                                farFutureOrGapTimeout(),
                                "T-25b",
                                VOTER),
                       expected(at(VOTER).slotStallTimer(Option.some(GAP)),
                                farFutureOrGapTimeout(),
                                "T-25a",
                                CATCHING_UP),
                       expected(at(VOTER).slotStallTimer(Option.some(GAP.plus(1))),
                                farFutureOrGapTimeout(),
                                "T-25a",
                                CATCHING_UP));
    }

    /// `validSnap`, `s > currentPhase` at PHASE - 1, PHASE, PHASE + 1, the incarnation term and `selfVoterId ∈
    /// cfg.roster` (CATCHING_UP): T-09a..c, T-10.
    static List<Expected> snapshot() {
        return List.of(expected(at(CATCHING_UP),
                                snapshotInstallComplete(PHASE - 1, cfg(LOCAL_INC, EPOCH, WITH_SELF)),
                                "T-10",
                                CATCHING_UP),
                       expected(at(CATCHING_UP),
                                snapshotInstallComplete(PHASE, cfg(LOCAL_INC, EPOCH, WITH_SELF)),
                                "T-10",
                                CATCHING_UP),
                       expected(at(CATCHING_UP),
                                snapshotInstallComplete(PHASE + 1, cfg(LOCAL_INC, EPOCH, WITH_SELF)),
                                "T-09a",
                                VOTER),
                       expected(at(CATCHING_UP).quorumActive(false),
                                snapshotInstallComplete(PHASE + 1, cfg(LOCAL_INC, EPOCH, WITH_SELF)),
                                "T-09b",
                                PAUSED),
                       expected(at(CATCHING_UP),
                                snapshotInstallComplete(PHASE + 1, cfg(LOCAL_INC, EPOCH, WITHOUT_SELF)),
                                "T-09c",
                                CATCHING_UP),
                       expected(at(CATCHING_UP),
                                snapshotInstallComplete(PHASE + 1, cfg(FOREIGN_INC, EPOCH, WITH_SELF)),
                                "T-10",
                                CATCHING_UP));
    }

    /// `validSyncResp`: `r.roundId == syncRoundId` at SYNC_ROUND - 1, SYNC_ROUND, SYNC_ROUND + 1, `r.sender ∈
    /// r.cfg.roster`, `r.cfg.epoch >= voters.epoch` at EPOCH - 1, EPOCH, EPOCH + 1; then `confirmedQuorum` and
    /// `maxDonorPhase > currentPhase` at PHASE - 1, PHASE, PHASE + 1 (CATCHING_UP): T-05, T-06, T-07a..c, T-08a/b.
    static List<Expected> syncResponse() {
        return List.of(response(SYNC_ROUND - 1, PEER, EPOCH, false, PHASE, at(CATCHING_UP), "T-08b", CATCHING_UP),
                       response(SYNC_ROUND + 1, PEER, EPOCH, false, PHASE, at(CATCHING_UP), "T-08b", CATCHING_UP),
                       response(SYNC_ROUND, STRANGER, EPOCH, false, PHASE, at(CATCHING_UP), "T-08b", CATCHING_UP),
                       response(SYNC_ROUND, PEER, EPOCH - 1, false, PHASE, at(CATCHING_UP), "T-08b", CATCHING_UP),
                       response(SYNC_ROUND, PEER, EPOCH, false, PHASE, at(CATCHING_UP), "T-08a", CATCHING_UP),
                       response(SYNC_ROUND, PEER, EPOCH + 1, false, PHASE, at(CATCHING_UP), "T-05", CATCHING_UP),
                       response(SYNC_ROUND, PEER, EPOCH + 1, true, PHASE, at(CATCHING_UP), "T-05", CATCHING_UP),
                       response(SYNC_ROUND, PEER, EPOCH, true, PHASE + 1, at(CATCHING_UP), "T-06", CATCHING_UP),
                       response(SYNC_ROUND, PEER, EPOCH, true, PHASE, at(CATCHING_UP), "T-07a", VOTER),
                       response(SYNC_ROUND, PEER, EPOCH, true, PHASE - 1, at(CATCHING_UP), "T-07a", VOTER),
                       response(SYNC_ROUND,
                                PEER,
                                EPOCH,
                                true,
                                PHASE,
                                at(CATCHING_UP).quorumActive(false),
                                "T-07b",
                                PAUSED),
                       response(SYNC_ROUND,
                                PEER,
                                EPOCH,
                                true,
                                PHASE,
                                at(CATCHING_UP).voters(Voters.WITHOUT_SELF),
                                "T-07c",
                                CATCHING_UP));
    }

    /// T-11 / T-12a / T-12b in CATCHING_UP: `slot == currentPhase` (T-12a's `==` disjunct) and `slot > currentPhase`
    /// against `inFlight`, with the historical slot below them.
    static List<Expected> catchingUpDecision() {
        return List.of(expected(at(CATCHING_UP), decision(PHASE, DIVERGENT), "T-11", CATCHING_UP),
                       expected(at(CATCHING_UP), decision(PHASE + 1, DIVERGENT), "T-12b", CATCHING_UP),
                       expected(at(CATCHING_UP).inFlight(true), decision(PHASE, DIVERGENT), "T-12a", CATCHING_UP),
                       expected(at(CATCHING_UP).inFlight(true), decision(PHASE + 1, DIVERGENT), "T-12a", CATCHING_UP),
                       expected(at(CATCHING_UP).inFlight(true),
                                decision(PHASE - 1, decided(PHASE - 1)),
                                "T-20b",
                                CATCHING_UP),
                       expected(at(CATCHING_UP).inFlight(true), decision(PHASE - 1, DIVERGENT), "T-20a", STOPPED));
    }

    /// The R-I3 window, `conflictHit`: `s ∈ [currentPhase - 100, currentPhase - 1]` at PHASE - 101, - 100, - 99 and
    /// PHASE - 2, - 1, PHASE; a recorded digest (PHASE - 50 has none); `val != decidedDigest[s]`. In every member
    /// state: T-20a / T-20b, with T-17 / T-19 (VOTER) and T-31 / T-32 (PAUSED) above the window.
    static List<Expected> conflictWindow() {
        return Stream.of(VOTER, PAUSED, CATCHING_UP)
                     .flatMap(state -> conflictWindowIn(state).stream())
                     .toList();
    }

    private static List<Expected> conflictWindowIn(EngineState state) {
        return List.of(expected(at(state), decision(PHASE - 101, DIVERGENT), "T-20b", state),
                       expected(at(state), decision(PHASE - 100, DIVERGENT), "T-20a", STOPPED),
                       expected(at(state), decision(PHASE - 100, decided(PHASE - 100)), "T-20b", state),
                       expected(at(state), decision(PHASE - 99, DIVERGENT), "T-20a", STOPPED),
                       expected(at(state), decision(PHASE - 50, DIVERGENT), "T-20b", state),
                       expected(at(state), decision(PHASE - 2, DIVERGENT), "T-20a", STOPPED),
                       expected(at(state), decision(PHASE - 1, DIVERGENT), "T-20a", STOPPED),
                       expected(at(state), decision(PHASE - 1, decided(PHASE - 1)), "T-20b", state));
    }

    /// `eligibleBallot`: `msg.epoch == voters.epoch` at EPOCH - 1, EPOCH, EPOCH + 1, `msg.sender ∈ voters.roster`,
    /// `currentPhase <= msg.slot <= currentPhase + W` at PHASE - 1, PHASE, PHASE + 1 and PHASE + W - 1, + W, + W + 1;
    /// T-16d / T-16f split on `msg.slot < currentPhase ∧ isTrustedPeer`, T-16e on `msg.epoch > voters.epoch`.
    static List<Expected> ballots() {
        return List.of(expected(at(VOTER), ballotOrPropose(PEER, EPOCH, PHASE - 101), "T-16f", VOTER),
                       expected(at(VOTER), ballotOrPropose(PEER, EPOCH, PHASE - 1), "T-16f", VOTER),
                       expected(at(VOTER), ballotOrPropose(PEER, EPOCH, PHASE), "T-16a", VOTER),
                       expected(at(VOTER), ballotOrPropose(PEER, EPOCH, PHASE + 1), "T-16b", VOTER),
                       expected(at(VOTER), ballotOrPropose(PEER, EPOCH, PHASE + W - 1), "T-16b", VOTER),
                       expected(at(VOTER), ballotOrPropose(PEER, EPOCH, PHASE + W), "T-16b", VOTER),
                       expected(at(VOTER), ballotOrPropose(PEER, EPOCH, PHASE + W + 1), "T-16d", VOTER),
                       expected(at(VOTER), ballotOrPropose(STRANGER, EPOCH, PHASE - 1), "T-16d", VOTER),
                       expected(at(VOTER), ballotOrPropose(STRANGER, EPOCH, PHASE), "T-16d", VOTER),
                       expected(at(VOTER), ballotOrPropose(HISTORY, EPOCH, PHASE - 1), "T-16f", VOTER),
                       expected(at(VOTER), ballotOrPropose(HISTORY, EPOCH, PHASE), "T-16d", VOTER),
                       expected(at(VOTER), ballotOrPropose(CORE, EPOCH, PHASE - 1), "T-16f", VOTER),
                       expected(at(VOTER), ballotOrPropose(PEER, EPOCH - 1, PHASE), "T-16d", VOTER),
                       expected(at(VOTER), ballotOrPropose(PEER, EPOCH - 1, PHASE - 1), "T-16f", VOTER),
                       expected(at(VOTER), ballotOrPropose(PEER, EPOCH + 1, PHASE - 1), "T-16e", VOTER),
                       expected(at(VOTER), ballotOrPropose(PEER, EPOCH + 1, PHASE), "T-16e", VOTER),
                       expected(at(VOTER), ballotOrPropose(PEER, EPOCH + 1, PHASE + W + 1), "T-16e", VOTER),
                       expected(at(PAUSED), ballotOrPropose(PEER, EPOCH, PHASE - 1), "T-16f", PAUSED),
                       expected(at(PAUSED), ballotOrPropose(PEER, EPOCH, PHASE), "T-16c", PAUSED),
                       expected(at(PAUSED), ballotOrPropose(PEER, EPOCH, PHASE + W), "T-16c", PAUSED),
                       expected(at(PAUSED), ballotOrPropose(PEER, EPOCH, PHASE + W + 1), "T-16d", PAUSED),
                       expected(at(PAUSED), ballotOrPropose(PEER, EPOCH + 1, PHASE - 1), "T-16e", PAUSED),
                       expected(at(PAUSED), ballotOrPropose(PEER, EPOCH + 1, PHASE), "T-16e", PAUSED),
                       expected(at(PAUSED), ballotOrPropose(PEER, EPOCH + 1, PHASE + W + 1), "T-16e", PAUSED),
                       expected(at(CATCHING_UP), ballotOrPropose(PEER, EPOCH, PHASE), "T-16c", CATCHING_UP),
                       expected(at(CATCHING_UP), ballotOrPropose(PEER, EPOCH, PHASE + W + 1), "T-16d", CATCHING_UP),
                       expected(at(CATCHING_UP), ballotOrPropose(PEER, EPOCH + 1, PHASE - 1), "T-16e", CATCHING_UP),
                       expected(at(CATCHING_UP), ballotOrPropose(PEER, EPOCH + 1, PHASE), "T-16e", CATCHING_UP),
                       expected(at(CATCHING_UP), ballotOrPropose(PEER, EPOCH + 1, PHASE + W + 1), "T-16e", CATCHING_UP),
                       expected(at(GENESIS_PENDING), ballotOrPropose(PEER, EPOCH, PHASE), "T-04f", GENESIS_PENDING));
    }

    /// T-23a / T-23b: `selfVoterId ∈ voters.roster ∧ req.epoch <= voters.epoch` at EPOCH - 1, EPOCH, EPOCH + 1.
    static List<Expected> syncRequests() {
        return List.of(expected(at(VOTER), syncMetaReq(PEER, SYNC_ROUND, EPOCH - 1), "T-23a", VOTER),
                       expected(at(VOTER), syncMetaReq(PEER, SYNC_ROUND, EPOCH), "T-23a", VOTER),
                       expected(at(VOTER), syncMetaReq(PEER, SYNC_ROUND, EPOCH + 1), "T-23b", VOTER),
                       expected(at(VOTER).voters(Voters.WITHOUT_SELF),
                                syncMetaReq(PEER, SYNC_ROUND, EPOCH),
                                "T-23b",
                                VOTER),
                       expected(at(PAUSED), syncMetaReq(PEER, SYNC_ROUND, EPOCH), "T-23a", PAUSED),
                       expected(at(CATCHING_UP), syncMetaReq(PEER, SYNC_ROUND, EPOCH), "T-23a", CATCHING_UP),
                       expected(at(GENESIS_PENDING), syncMetaReq(PEER, SYNC_ROUND, EPOCH), "T-04f", GENESIS_PENDING));
    }

    /// T-29a..d: `req.slot < currentPhase` at PHASE - 1, PHASE, PHASE + 1, `isTrustedPeer` (roster, history, core),
    /// `req.epoch == voters.epoch` at EPOCH - 1, EPOCH, EPOCH + 1 and `req.sender ∈ voters.roster`.
    static List<Expected> roundRequests() {
        return List.of(expected(at(VOTER), roundRequest(PEER, EPOCH, PHASE - 1, 0), "T-29a", VOTER),
                       expected(at(VOTER), roundRequest(PEER, EPOCH - 1, PHASE - 1, 0), "T-29a", VOTER),
                       expected(at(VOTER), roundRequest(HISTORY, EPOCH, PHASE - 1, 0), "T-29a", VOTER),
                       expected(at(VOTER), roundRequest(CORE, EPOCH, PHASE - 1, 0), "T-29a", VOTER),
                       expected(at(VOTER), roundRequest(STRANGER, EPOCH, PHASE - 1, 0), "T-29d", VOTER),
                       expected(at(VOTER), roundRequest(PEER, EPOCH, PHASE, 0), "T-29b", VOTER),
                       expected(at(VOTER), roundRequest(PEER, EPOCH, PHASE + 1, 0), "T-29b", VOTER),
                       expected(at(VOTER), roundRequest(PEER, EPOCH - 1, PHASE, 0), "T-29c", VOTER),
                       expected(at(VOTER), roundRequest(PEER, EPOCH + 1, PHASE, 0), "T-29c", VOTER),
                       expected(at(VOTER), roundRequest(HISTORY, EPOCH, PHASE, 0), "T-29c", VOTER),
                       expected(at(PAUSED), roundRequest(PEER, EPOCH, PHASE, 0), "T-29b", PAUSED),
                       expected(at(CATCHING_UP), roundRequest(STRANGER, EPOCH, PHASE - 1, 0), "T-29d", CATCHING_UP));
    }

    /// `validGenesis`: `cfg.epoch == 0` at 0 and 1 (-1 is not a constructible configuration), `selfVoterId ∈ cfg.roster`,
    /// the incarnation term; then `quorumActive`: T-01, T-02, T-02b, and the ignore rows of the other live states.
    static List<Expected> genesis() {
        return List.of(expected(at(GENESIS_PENDING), genesisConfigCommitted(cfg(LOCAL_INC, 0, WITH_SELF)), "T-01", VOTER),
                       expected(at(GENESIS_PENDING).quorumActive(false),
                                genesisConfigCommitted(cfg(LOCAL_INC, 0, WITH_SELF)),
                                "T-02",
                                PAUSED),
                       expected(at(GENESIS_PENDING),
                                genesisConfigCommitted(cfg(LOCAL_INC, 1, WITH_SELF)),
                                "T-02b",
                                GENESIS_PENDING),
                       expected(at(GENESIS_PENDING),
                                genesisConfigCommitted(cfg(LOCAL_INC, EPOCH, WITH_SELF)),
                                "T-02b",
                                GENESIS_PENDING),
                       expected(at(GENESIS_PENDING),
                                genesisConfigCommitted(cfg(LOCAL_INC, 0, WITHOUT_SELF)),
                                "T-02b",
                                GENESIS_PENDING),
                       expected(at(GENESIS_PENDING),
                                genesisConfigCommitted(cfg(FOREIGN_INC, 0, WITH_SELF)),
                                "T-02b",
                                GENESIS_PENDING),
                       expected(at(CATCHING_UP),
                                genesisConfigCommitted(cfg(LOCAL_INC, 0, WITH_SELF)),
                                "T-13j",
                                CATCHING_UP),
                       expected(at(VOTER), genesisConfigCommitted(cfg(LOCAL_INC, 0, WITH_SELF)), "T-27c", VOTER),
                       expected(at(PAUSED), genesisConfigCommitted(cfg(LOCAL_INC, 0, WITH_SELF)), "T-35d", PAUSED));
    }

    /// `validReconfigRequest`: `cmd.baseEpoch == voters.epoch` at EPOCH - 1, EPOCH, EPOCH + 1, `|targets Δ roster| ==
    /// 1` at 0, 1, 2 and `uniqueVoterIds` (VOTER): T-24a / T-24b, and the ignore rows of the other live states.
    static List<Expected> reconfiguration() {
        var withNewcomer = List.of(SELF, PEER, SEVENTH, NEWCOMER);

        return List.of(expected(at(VOTER), reconfigurationRequest(EPOCH, withNewcomer), "T-24a", VOTER),
                       expected(at(VOTER), reconfigurationRequest(EPOCH - 1, withNewcomer), "T-24b", VOTER),
                       expected(at(VOTER), reconfigurationRequest(EPOCH + 1, withNewcomer), "T-24b", VOTER),
                       expected(at(VOTER), reconfigurationRequest(EPOCH, List.of(SELF, PEER, SEVENTH)), "T-24b", VOTER),
                       expected(at(VOTER), reconfigurationRequest(EPOCH, List.of(SELF, PEER)), "T-24a", VOTER),
                       expected(at(VOTER),
                                reconfigurationRequest(EPOCH, List.of(SELF, PEER, SEVENTH, NEWCOMER, NINTH)),
                                "T-24b",
                                VOTER),
                       expected(at(VOTER),
                                reconfigurationRequest(EPOCH,
                                                       List.of(SELF, PEER, SEVENTH, seat("n2", 20).unwrap())),
                                "T-24b",
                                VOTER),
                       expected(at(CATCHING_UP), reconfigurationRequest(EPOCH, withNewcomer), "T-13j", CATCHING_UP),
                       expected(at(PAUSED), reconfigurationRequest(EPOCH, withNewcomer), "T-35d", PAUSED),
                       expected(at(GENESIS_PENDING),
                                reconfigurationRequest(EPOCH, withNewcomer),
                                "T-04f",
                                GENESIS_PENDING));
    }

    /// T-21a..f: `val.reconfig`, `selfVoterId ∈ voters.roster`, `selfVoterId ∈ val.reconfig.newRoster`, `quorumActive`.
    static List<Expected> applySuccessRows() {
        return List.of(expected(at(VOTER), applied(Option.some(WITHOUT_SELF)), "T-21a", STOPPED),
                       expected(at(VOTER), applied(Option.some(WITH_SELF)), "T-21e", VOTER),
                       expected(at(VOTER), applied(Option.none()), "T-21e", VOTER),
                       expected(at(CATCHING_UP), applied(Option.some(WITHOUT_SELF)), "T-21a", STOPPED),
                       expected(at(CATCHING_UP), applied(Option.some(WITH_SELF)), "T-21b", VOTER),
                       expected(at(CATCHING_UP).quorumActive(false), applied(Option.some(WITH_SELF)), "T-21c", PAUSED),
                       expected(at(CATCHING_UP), applied(Option.none()), "T-21d", CATCHING_UP),
                       expected(at(CATCHING_UP).voters(Voters.WITHOUT_SELF),
                                applied(Option.some(WITHOUT_SELF)),
                                "T-21d",
                                CATCHING_UP),
                       expected(at(PAUSED), applied(Option.some(WITHOUT_SELF)), "T-21a", STOPPED),
                       expected(at(PAUSED), applied(Option.none()), "T-21f", PAUSED),
                       expected(at(GENESIS_PENDING), applied(Option.none()), "T-04f", GENESIS_PENDING));
    }

    /// The guard-free rows and the remaining guards over view flags: T-03, T-04e, T-04f, T-13i..l, T-14, T-15,
    /// T-17, T-19, T-22, T-27c, T-28a..c, T-31, T-32, T-35c, T-35d, T-38, T-39a, T-39b.
    static List<Expected> remainingRows() {
        return List.of(expected(at(GENESIS_PENDING),
                                formedPeerDiscovered(FOREIGN_INC, cfg(FOREIGN_INC, EPOCH, WITH_SELF)),
                                "T-03",
                                CATCHING_UP),
                       expected(at(GENESIS_PENDING), submitBatch(), "T-04e", GENESIS_PENDING),
                       expected(at(GENESIS_PENDING), newBatch(), "T-04f", GENESIS_PENDING),
                       expected(at(GENESIS_PENDING), farFutureOrGapTimeout(), "T-04f", GENESIS_PENDING),
                       expected(at(CATCHING_UP), submitBatch(), "T-13i", CATCHING_UP),
                       expected(at(CATCHING_UP), farFutureOrGapTimeout(), "T-13j", CATCHING_UP),
                       expected(at(CATCHING_UP).inFlight(true), syncRetryTimeout(), "T-13k", CATCHING_UP),
                       expected(at(CATCHING_UP), syncRetryTimeout(), "T-13l", CATCHING_UP),
                       expected(at(CATCHING_UP).inFlight(true).quorumActive(false),
                                syncRetryTimeout(),
                                "T-13l",
                                CATCHING_UP),
                       expected(at(CATCHING_UP), slotResendTick(), "T-28c", CATCHING_UP),
                       expected(at(CATCHING_UP), APPLY_THROWABLE, "T-22", STOPPED),
                       expected(at(VOTER), submitBatch(), "T-14", VOTER),
                       expected(at(VOTER), newBatch(), "T-15", VOTER),
                       expected(at(VOTER), decision(PHASE, DIVERGENT), "T-17", VOTER),
                       expected(at(VOTER), decision(PHASE + 1, DIVERGENT), "T-19", VOTER),
                       expected(at(VOTER), decision(PHASE + W + 5, DIVERGENT), "T-19", VOTER),
                       expected(at(VOTER).hasStallRebroadcastData(true), slotResendTick(), "T-28a", VOTER),
                       expected(at(VOTER), slotResendTick(), "T-28b", VOTER),
                       expected(at(VOTER), syncRetryTimeout(), "T-27c", VOTER),
                       expected(at(VOTER),
                                snapshotInstallComplete(PHASE + 1, cfg(LOCAL_INC, EPOCH, WITH_SELF)),
                                "T-27c",
                                VOTER),
                       expected(at(VOTER), APPLY_THROWABLE, "T-22", STOPPED),
                       expected(at(PAUSED), decision(PHASE, DIVERGENT), "T-31", PAUSED),
                       expected(at(PAUSED), decision(PHASE + 1, DIVERGENT), "T-32", PAUSED),
                       expected(at(PAUSED), submitBatch(), "T-35c", PAUSED),
                       expected(at(PAUSED), slotResendTick(), "T-28c", PAUSED),
                       expected(at(PAUSED), newBatch(), "T-35d", PAUSED),
                       expected(at(PAUSED), farFutureOrGapTimeout(), "T-35d", PAUSED),
                       expected(at(GENESIS_PENDING), stopRequested(), "T-38", STOPPED),
                       expected(at(CATCHING_UP), stopRequested(), "T-38", STOPPED),
                       expected(at(VOTER), stopRequested(), "T-38", STOPPED),
                       expected(at(PAUSED), stopRequested(), "T-38", STOPPED),
                       expected(at(STOPPED), submitBatch(), "T-39a", STOPPED),
                       expected(at(STOPPED), decision(PHASE - 1, DIVERGENT), "T-39b", STOPPED));
    }

    /// The default view knobs of `state` (one of the global valuations: voters WITH_SELF, quorumActive, not inFlight).
    private static Knobs at(EngineState state) {
        return Knobs.knobs(state);
    }

    private static Expected response(long round,
                                     VoterId sender,
                                     long epoch,
                                     boolean confirmed,
                                     long donor,
                                     Knobs knobs,
                                     String row,
                                     EngineState next) {
        return expected(knobs.confirmedQuorum(confirmed).maxDonorPhase(donor),
                        syncMetaResp(sender, round, cfg(LOCAL_INC, epoch, WITH_SELF), donor),
                        row,
                        next);
    }

    private static EngineEvent applied(Option<Roster> reconfig) {
        return applySuccess(PHASE, decided(PHASE), reconfig);
    }

    record unused() implements EngineFsmExpectedRows {}
}
