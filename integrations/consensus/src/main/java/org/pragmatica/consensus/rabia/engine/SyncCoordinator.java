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

import org.pragmatica.consensus.rabia.Phase;


/// Sync admission for a CATCHING_UP replica (rows T-05..T-08b).
///
/// A pure, total decision: for the replica's catching-up view and one sync metadata response it names exactly one
/// row, with the data that row needs. It performs no effect (no send, no timer, no install); the caller applies the
/// row's actions.
public sealed interface SyncCoordinator {
    /// STUB (red-first): admits on the first response.
    static SyncDecision onSyncMetaResponse(CatchingUpView view, MetaResponse response) {
        return SyncDecision.AdmitVoter.admitVoter();
    }

    /// The CATCHING_UP state the decision reads: the installed configuration, this replica's seat and phase, the
    /// current sync round, the responses recorded in it, and whether a quorum is active.
    record CatchingUpView(VoterConfiguration voters,
                          VoterId selfVoterId,
                          Phase currentPhase,
                          long syncRoundId,
                          List<MetaResponse> syncResps,
                          boolean quorumActive) {
        public static CatchingUpView catchingUpView(VoterConfiguration voters,
                                                    VoterId selfVoterId,
                                                    Phase currentPhase,
                                                    long syncRoundId,
                                                    List<MetaResponse> syncResps,
                                                    boolean quorumActive) {
            return new CatchingUpView(voters,
                                      selfVoterId,
                                      currentPhase,
                                      syncRoundId,
                                      List.copyOf(syncResps),
                                      quorumActive);
        }
    }

    /// One sync metadata response as the decision reads it: its round, its sender, the sender's whole installed
    /// configuration and the sender's phase.
    record MetaResponse(long roundId, VoterId sender, VoterConfiguration configuration, Phase phase) {
        public static MetaResponse metaResponse(long roundId,
                                                VoterId sender,
                                                VoterConfiguration configuration,
                                                Phase phase) {
            return new MetaResponse(roundId, sender, configuration, phase);
        }
    }

    record unused() implements SyncCoordinator {}
}
