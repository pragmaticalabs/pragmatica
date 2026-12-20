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

import org.pragmatica.consensus.rabia.engine.EngineEvent.ValueDigest;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.io.TimeSpan;


/// The inputs the transition-table guard shorthands read (spec §3.2), named as the shorthands name them. A view is a
/// snapshot taken before one dispatch; the table never mutates it.
///
/// Values owned by the sync coordinator (`confirmedQuorum`, `maxDonorPhase`, both over `Q_k(r)` of the SyncMetaResp
/// being dispatched) and by PhaseData (`hasStallRebroadcastData`) arrive precomputed; the table does not derive them.
///
/// @param state                   the current engine state
/// @param selfVoterId             this node's voting seat
/// @param localEngineIncarnationId this engine's incarnation
/// @param voters                  the installed configuration; empty before genesis or discovery installs one
/// @param syncRoundId             the open sync round
/// @param currentPhase            the slot this engine decides next
/// @param lastQuorumSeq           the sequence of the newest quorum notice applied
/// @param quorumActive            whether the cluster holds quorum
/// @param inFlight                whether a sync round or snapshot transfer is in flight
/// @param observedClusterPhase    the highest slot observed from the cluster
/// @param slotStallTimer          the time elapsed on the armed slot stall timer; empty when disarmed
/// @param decisionGapTimeout      DECISION_GAP_TIMEOUT
/// @param confirmedQuorum         `confirmedQuorum(r)` for the SyncMetaResp being dispatched
/// @param maxDonorPhase           `maxDonorPhase` over `Q_k(r)` for the SyncMetaResp being dispatched
/// @param hasStallRebroadcastData whether PhaseData[currentPhase] holds a Propose or an own R1/R2 record
/// @param decidedDigests          the recorded digests of decided slots
/// @param voterHistory            historical voters
/// @param admittedCores           admitted consensus cores
public record GuardView(EngineState state,
                        VoterId selfVoterId,
                        EngineIncarnationId localEngineIncarnationId,
                        Option<VoterConfiguration> voters,
                        long syncRoundId,
                        long currentPhase,
                        long lastQuorumSeq,
                        boolean quorumActive,
                        boolean inFlight,
                        long observedClusterPhase,
                        Option<TimeSpan> slotStallTimer,
                        TimeSpan decisionGapTimeout,
                        boolean confirmedQuorum,
                        long maxDonorPhase,
                        boolean hasStallRebroadcastData,
                        DecidedDigests decidedDigests,
                        Set<VoterId> voterHistory,
                        Set<VoterId> admittedCores) {
    /// The epoch the comparisons use while no configuration is installed: below every real epoch (epochs are
    /// non-negative), so every message epoch reads as newer and each comparison keeps its complement exact.
    public static final long NO_EPOCH = -1;

    /// The recorded digest of a decided slot, when this engine holds one.
    @FunctionalInterface
    public interface DecidedDigests {
        Option<ValueDigest> digestOf(long slot);
    }

    public static GuardView guardView(EngineState state,
                                      VoterId selfVoterId,
                                      EngineIncarnationId localEngineIncarnationId,
                                      Option<VoterConfiguration> voters,
                                      long syncRoundId,
                                      long currentPhase,
                                      long lastQuorumSeq,
                                      boolean quorumActive,
                                      boolean inFlight,
                                      long observedClusterPhase,
                                      Option<TimeSpan> slotStallTimer,
                                      TimeSpan decisionGapTimeout,
                                      boolean confirmedQuorum,
                                      long maxDonorPhase,
                                      boolean hasStallRebroadcastData,
                                      DecidedDigests decidedDigests,
                                      Set<VoterId> voterHistory,
                                      Set<VoterId> admittedCores) {
        return new GuardView(state,
                             selfVoterId,
                             localEngineIncarnationId,
                             voters,
                             syncRoundId,
                             currentPhase,
                             lastQuorumSeq,
                             quorumActive,
                             inFlight,
                             observedClusterPhase,
                             slotStallTimer,
                             decisionGapTimeout,
                             confirmedQuorum,
                             maxDonorPhase,
                             hasStallRebroadcastData,
                             decidedDigests,
                             Set.copyOf(voterHistory),
                             Set.copyOf(admittedCores));
    }

    /// `voters.epoch`, or [#NO_EPOCH] while none is installed.
    public long votersEpoch() {
        return voters.map(VoterConfiguration::epoch)
                     .or(NO_EPOCH);
    }

    /// `voter ∈ voters.roster`; false while none is installed.
    public boolean inVoters(VoterId voter) {
        return voters.filter(cfg -> cfg.roster()
                                       .contains(voter))
                     .isPresent();
    }

    /// The seats of `voters.roster`; empty while none is installed.
    public List<VoterId> votersSeats() {
        return voters.map(cfg -> cfg.roster()
                                    .seats())
                     .or(List.of());
    }
}
