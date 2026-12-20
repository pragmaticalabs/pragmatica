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

import org.pragmatica.consensus.rabia.Phase;
import org.pragmatica.consensus.rabia.engine.SyncCoordinator.MetaResponse;


/// The one row a CATCHING_UP replica takes for one sync metadata response (rows T-05..T-08b), with the data that
/// row's actions need. A decision only: the caller performs the row's actions.
public sealed interface SyncDecision {
    /// T-05: adopt the newer configuration from one member witness (R-I10e).
    record AdoptConfiguration(VoterConfiguration configuration) implements SyncDecision {
        public static AdoptConfiguration adoptConfiguration(VoterConfiguration configuration) {
            return new AdoptConfiguration(configuration);
        }
    }

    /// T-06: record the response and fetch a snapshot from the donor, the highest phase in the confirming set
    /// (lowest VoterId on a tie).
    record FetchSnapshot(MetaResponse response, VoterId donor, Phase donorPhase) implements SyncDecision {
        public static FetchSnapshot fetchSnapshot(MetaResponse response, VoterId donor, Phase donorPhase) {
            return new FetchSnapshot(response, donor, donorPhase);
        }
    }

    /// T-07a: at the frontier, a roster member with an active quorum becomes a VOTER.
    record AdmitVoter() implements SyncDecision {
        public static AdmitVoter admitVoter() {
            return new AdmitVoter();
        }
    }

    /// T-07b: at the frontier, a roster member without an active quorum becomes PAUSED.
    record AdmitPaused() implements SyncDecision {
        public static AdmitPaused admitPaused() {
            return new AdmitPaused();
        }
    }

    /// T-07c: at the frontier, a non-member stays CATCHING_UP until a decided add names it.
    record AdmitNonMember() implements SyncDecision {
        public static AdmitNonMember admitNonMember() {
            return new AdmitNonMember();
        }
    }

    /// T-08a: the confirming set is short of a quorum; record the response.
    record RecordResponse(MetaResponse response) implements SyncDecision {
        public static RecordResponse recordResponse(MetaResponse response) {
            return new RecordResponse(response);
        }
    }

    /// T-08b: a stale round, a sender outside its own roster, or an older epoch; drop the response.
    record DropResponse() implements SyncDecision {
        public static DropResponse dropResponse() {
            return new DropResponse();
        }
    }
}
