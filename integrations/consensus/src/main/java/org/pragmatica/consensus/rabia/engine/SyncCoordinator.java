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

import java.util.Comparator;
import java.util.List;
import java.util.function.BinaryOperator;
import java.util.function.Function;
import java.util.stream.Stream;

import org.pragmatica.consensus.rabia.Phase;


/// Sync admission for a CATCHING_UP replica (rows T-05..T-08b).
///
/// A pure, total decision: for the replica's catching-up view and one sync metadata response it names exactly one
/// row, with the data that row needs. It performs no effect (no send, no timer, no install); the caller applies the
/// row's actions.
public sealed interface SyncCoordinator {
    /// The order that picks the donor: highest phase first, lowest VoterId on a tie (T-06).
    Comparator<Confirmer> DONOR_ORDER = Comparator.comparing(Confirmer::phase)
                                                  .reversed()
                                                  .thenComparing(Confirmer::sender);

    /// The one row for `response` in `view`: T-08b drops an invalid response; T-05 adopts a newer epoch from this one
    /// member witness, with no quorum demanded (R-I10e); same-epoch rows T-06..T-08a decide over Q_k(r) only.
    static SyncDecision onSyncMetaResponse(CatchingUpView view, MetaResponse response) {
        if (!validSyncResp(view, response)) {
            return SyncDecision.DropResponse.dropResponse();
        }

        if (response.epoch() > view.epoch()) {
            return SyncDecision.AdoptConfiguration.adoptConfiguration(response.configuration());
        }

        return decideSameEpoch(view, response, confirmingSet(view, response));
    }

    /// validSyncResp: this round, a sender inside its own roster, and an epoch not below the installed one.
    private static boolean validSyncResp(CatchingUpView view, MetaResponse response) {
        return response.roundId() == view.syncRoundId()
               && response.senderInRoster()
               && response.epoch() >= view.epoch();
    }

    /// R-I10a / R-I10d: the quorum count (distinct senders) and the donor phase are both taken over Q_k(r) only.
    private static SyncDecision decideSameEpoch(CatchingUpView view,
                                                MetaResponse response,
                                                List<Confirmer> confirmingSet) {
        if (distinctSenders(confirmingSet) < response.configuration().roster().quorum()) {
            return SyncDecision.RecordResponse.recordResponse(response);
        }

        return fetchOrAdmit(view, response, donor(confirmingSet, response.confirmer()));
    }

    private static SyncDecision fetchOrAdmit(CatchingUpView view, MetaResponse response, Confirmer donor) {
        if (donor.phase().compareTo(view.currentPhase()) > 0) {
            return SyncDecision.FetchSnapshot.fetchSnapshot(response, donor.sender(), donor.phase());
        }

        return admitAtFrontier(view);
    }

    private static SyncDecision admitAtFrontier(CatchingUpView view) {
        if (!view.seatedIn(view.voters().roster())) {
            return SyncDecision.AdmitNonMember.admitNonMember();
        }

        if (view.quorumActive()) {
            return SyncDecision.AdmitVoter.admitVoter();
        }

        return SyncDecision.AdmitPaused.admitPaused();
    }

    /// Q_k(r): the recorded responses holding r's whole configuration, r itself, and the self entry (R-I10a).
    private static List<Confirmer> confirmingSet(CatchingUpView view, MetaResponse response) {
        return Stream.of(sameConfiguration(view, response),
                         Stream.of(response.confirmer()),
                         selfEntry(view, response))
                     .flatMap(Function.identity())
                     .toList();
    }

    private static Stream<Confirmer> sameConfiguration(CatchingUpView view, MetaResponse response) {
        return view.syncResps()
                   .stream()
                   .filter(recorded -> recorded.configuration()
                                               .equals(response.configuration()))
                   .map(MetaResponse::confirmer);
    }

    private static Stream<Confirmer> selfEntry(CatchingUpView view, MetaResponse response) {
        return selfConfirms(view, response.configuration())
               ? Stream.of(Confirmer.confirmer(view.selfVoterId(), view.currentPhase()))
               : Stream.empty();
    }

    /// The self entry joins Q_k(r) only at the same epoch and only when self holds a seat in r's roster.
    private static boolean selfConfirms(CatchingUpView view, VoterConfiguration configuration) {
        return view.epoch() == configuration.epoch() && view.seatedIn(configuration.roster());
    }

    private static long distinctSenders(List<Confirmer> confirmingSet) {
        return confirmingSet.stream()
                            .map(Confirmer::sender)
                            .distinct()
                            .count();
    }

    /// The highest phase in the set, lowest VoterId on a tie; `incoming` is a member of the set, so it is a safe seed.
    private static Confirmer donor(List<Confirmer> confirmingSet, Confirmer incoming) {
        return confirmingSet.stream()
                            .reduce(incoming,
                                    BinaryOperator.minBy(DONOR_ORDER));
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

        public long epoch() {
            return voters.epoch();
        }

        public boolean seatedIn(Roster roster) {
            return roster.contains(selfVoterId);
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

        public long epoch() {
            return configuration.epoch();
        }

        public boolean senderInRoster() {
            return configuration.roster()
                                .contains(sender);
        }

        public Confirmer confirmer() {
            return Confirmer.confirmer(sender, phase);
        }
    }

    /// One member of the confirming set Q_k(r): a sender and its phase.
    record Confirmer(VoterId sender, Phase phase) {
        public static Confirmer confirmer(VoterId sender, Phase phase) {
            return new Confirmer(sender, phase);
        }
    }

    record unused() implements SyncCoordinator {}
}
