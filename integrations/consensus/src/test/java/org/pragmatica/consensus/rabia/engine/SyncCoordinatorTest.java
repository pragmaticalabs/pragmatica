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

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;

import org.pragmatica.consensus.rabia.Phase;
import org.pragmatica.consensus.rabia.engine.SyncCoordinator.CatchingUpView;
import org.pragmatica.consensus.rabia.engine.SyncCoordinator.MetaResponse;
import org.pragmatica.consensus.rabia.engine.SyncDecision.AdmitNonMember;
import org.pragmatica.consensus.rabia.engine.SyncDecision.AdmitPaused;
import org.pragmatica.consensus.rabia.engine.SyncDecision.AdmitVoter;
import org.pragmatica.consensus.rabia.engine.SyncDecision.AdoptConfiguration;
import org.pragmatica.consensus.rabia.engine.SyncDecision.DropResponse;
import org.pragmatica.consensus.rabia.engine.SyncDecision.FetchSnapshot;
import org.pragmatica.consensus.rabia.engine.SyncDecision.RecordResponse;

import org.junit.jupiter.api.Test;

import static org.pragmatica.consensus.rabia.engine.IdentityFixtures.seat;
import static org.assertj.core.api.Assertions.assertThat;


/// Rows T-05..T-08b of SyncCoordinator.onSyncMetaResponse; R-I10a / R-I10d (one confirming set Q_k(r)) and
/// R-I10e (a newer epoch is adopted from one member witness).
class SyncCoordinatorTest {
    private static final EngineIncarnationId INCARNATION = EngineIncarnationId.engineIncarnationId(1L, 2L);
    private static final long ROUND = 7;
    private static final Phase CURRENT = Phase.phase(5);
    private static final VoterId S1 = seat("n1", 1).unwrap();
    private static final VoterId S2 = seat("n2", 2).unwrap();
    private static final VoterId S3 = seat("n3", 3).unwrap();
    private static final VoterId S4 = seat("n4", 4).unwrap();
    private static final VoterId S5 = seat("n5", 5).unwrap();
    private static final VoterId S6 = seat("n6", 6).unwrap();
    private static final VoterId S7 = seat("n7", 7).unwrap();
    private static final VoterId SELF = S1;
    // A holds SELF, B does not; both have 5 seats (quorum 3).
    private static final VoterConfiguration A0 = configuration(0, S1, S2, S3, S4, S5);
    private static final VoterConfiguration A1 = configuration(1, S1, S2, S3, S4, S5);
    private static final VoterConfiguration B1 = configuration(1, S2, S3, S4, S5, S6);
    private static final VoterConfiguration A2 = configuration(2, S1, S2, S3, S4, S5);
    private static final VoterConfiguration B2 = configuration(2, S2, S3, S4, S5, S6);
    // C holds SELF and 7 seats (quorum 4): the same epoch as A1, a roster of another size.
    private static final VoterConfiguration C1 = configuration(1, S1, S2, S3, S4, S5, S6, S7);
    // Same roster and epoch as A1, another engine incarnation: not the same whole configuration.
    private static final VoterConfiguration A1_OTHER_INCARNATION = configuration(EngineIncarnationId.engineIncarnationId(3L, 4L),
                                                                                  1,
                                                                                  S1, S2, S3, S4, S5);

    // Input 1: a different roster at the same epoch neither confirms nor donates (bad_admit_without_confirm).
    @Test
    void onSyncMetaResponse_differentRosterAtSameEpoch_isRecordedNotAdmitted() {
        var round = round(A1, true);

        assertThat(round.deliver(response(S2, A1, 5))).isInstanceOf(RecordResponse.class);
        assertThat(round.deliver(response(S3, B1, 9))).isEqualTo(RecordResponse.recordResponse(response(S3, B1, 9)));
    }

    @Test
    void onSyncMetaResponse_differentRosterAtHigherPhase_neverBecomesTheDonorPhase() {
        var round = round(A1, true);

        round.deliver(response(S2, A1, 5));
        round.deliver(response(S3, B1, 9));
        assertThat(round.deliver(response(S4, A1, 5))).isInstanceOf(AdmitVoter.class);
    }

    @Test
    void onSyncMetaResponse_differentRosterAboveFrontier_donorComesFromTheConfirmingSet() {
        var round = round(A1, true);

        round.deliver(response(S2, A1, 6));
        round.deliver(response(S3, B1, 9));
        assertThat(round.deliver(response(S4, A1, 7))).isEqualTo(FetchSnapshot.fetchSnapshot(response(S4, A1, 7),
                                                                                             S4,
                                                                                             Phase.phase(7)));
    }

    @Test
    void onSyncMetaResponse_sendersOfAnotherRoster_doNotCountTowardTheQuorum() {
        var round = round(A1, true);

        round.deliver(response(S3, B1, 5));
        round.deliver(response(S4, B1, 5));
        assertThat(round.deliver(response(S2, A1, 5))).isInstanceOf(RecordResponse.class);
    }

    // Input 2: a newer epoch is adopted from one member witness (T-05); a non-member witness is dropped (T-08b).
    @Test
    void onSyncMetaResponse_newerEpochFromNonMemberOfItsRoster_isDropped() {
        assertThat(round(A1, true).deliver(response(S6, A2, 9))).isInstanceOf(DropResponse.class);
    }

    @Test
    void onSyncMetaResponse_newerEpochFromMemberWithNothingRecorded_isAdoptedAlone() {
        assertThat(round(A1, true).deliver(response(S2, A2, 9))).isEqualTo(AdoptConfiguration.adoptConfiguration(A2));
        assertThat(round(A1, true).deliver(response(S6, B2, 9))).isEqualTo(AdoptConfiguration.adoptConfiguration(B2));
    }

    // Input 3: a stale round, an older epoch or a non-roster sender is dropped (T-08b).
    @Test
    void onSyncMetaResponse_staleRound_isDropped() {
        var stale = MetaResponse.metaResponse(ROUND - 1, S2, A1, Phase.phase(5));

        assertThat(round(A1, true).deliver(stale)).isInstanceOf(DropResponse.class);
    }

    @Test
    void onSyncMetaResponse_olderEpoch_isDropped() {
        assertThat(round(A1, true).deliver(response(S2, A0, 5))).isInstanceOf(DropResponse.class);
    }

    @Test
    void onSyncMetaResponse_sameEpochSenderOutsideItsRoster_isDropped() {
        assertThat(round(A1, true).deliver(response(S7, A1, 5))).isInstanceOf(DropResponse.class);
    }

    // Input 4: the self entry counts only at the same epoch and only when self is in r.cfg.roster.
    @Test
    void onSyncMetaResponse_selfInRoster_countsTowardTheQuorum() {
        var round = round(A1, true);

        assertThat(round.deliver(response(S2, A1, 5))).isInstanceOf(RecordResponse.class);
        assertThat(round.deliver(response(S3, A1, 4))).isInstanceOf(AdmitVoter.class);
    }

    @Test
    void onSyncMetaResponse_selfOutsideResponseRoster_isNotCounted() {
        var round = round(A1, true);

        assertThat(round.deliver(response(S2, B1, 5))).isInstanceOf(RecordResponse.class);
        assertThat(round.deliver(response(S3, B1, 5))).isInstanceOf(RecordResponse.class);
    }

    @Test
    void onSyncMetaResponse_selfOutsideInstalledRoster_isNotCounted() {
        var round = round(B1, true);

        assertThat(round.deliver(response(S2, B1, 5))).isInstanceOf(RecordResponse.class);
        assertThat(round.deliver(response(S3, B1, 5))).isInstanceOf(RecordResponse.class);
        assertThat(round.deliver(response(S4, B1, 5))).isInstanceOf(AdmitNonMember.class);
    }

    // Input 5: confirmed at or below the frontier admits by membership and quorum activity; above it fetches.
    @Test
    void onSyncMetaResponse_confirmedAtFrontierMemberQuorumActive_admitsAsVoter() {
        var round = round(A1, true);

        round.deliver(response(S2, A1, 5));
        assertThat(round.deliver(response(S3, A1, 4))).isInstanceOf(AdmitVoter.class);
    }

    @Test
    void onSyncMetaResponse_confirmedAtFrontierMemberQuorumInactive_admitsPaused() {
        var round = round(A1, false);

        round.deliver(response(S2, A1, 5));
        assertThat(round.deliver(response(S3, A1, 4))).isInstanceOf(AdmitPaused.class);
    }

    @Test
    void onSyncMetaResponse_confirmedAtFrontierNonMember_admitsAsNonMember() {
        var round = round(B1, false);

        round.deliver(response(S2, B1, 5));
        round.deliver(response(S3, B1, 3));
        assertThat(round.deliver(response(S4, B1, 4))).isInstanceOf(AdmitNonMember.class);
    }

    @Test
    void onSyncMetaResponse_confirmedAboveFrontier_fetchesFromTheHighestPhase() {
        var round = round(A1, true);

        round.deliver(response(S4, A1, 9));
        assertThat(round.deliver(response(S2, A1, 8))).isEqualTo(FetchSnapshot.fetchSnapshot(response(S2, A1, 8),
                                                                                             S4,
                                                                                             Phase.phase(9)));
    }

    @Test
    void onSyncMetaResponse_confirmedAboveFrontierTie_fetchesFromTheLowestVoterId() {
        var round = round(A1, true);

        round.deliver(response(S3, A1, 9));
        assertThat(round.deliver(response(S4, A1, 9))).isEqualTo(FetchSnapshot.fetchSnapshot(response(S4, A1, 9),
                                                                                             S3,
                                                                                             Phase.phase(9)));
    }

    // Input 7 (R-I10a): the quorum counts DISTINCT senders; a re-delivered response is never a second confirmer.
    @Test
    void onSyncMetaResponse_sameResponseDeliveredTwice_isRecordedNotAdmitted() {
        var round = round(A1, true);

        assertThat(round.deliver(response(S2, A1, 5))).isInstanceOf(RecordResponse.class);
        assertThat(round.deliver(response(S2, A1, 5))).isEqualTo(RecordResponse.recordResponse(response(S2, A1, 5)));
        assertThat(round.deliver(response(S3, A1, 4))).isInstanceOf(AdmitVoter.class);
    }

    // Input 8 (R-I10a): the threshold is Quorum(r.cfg.roster), not the installed roster's.
    @Test
    void onSyncMetaResponse_largerRosterAtSameEpoch_needsItsOwnQuorum() {
        var round = round(A1, true);

        assertThat(round.deliver(response(S2, C1, 5))).isInstanceOf(RecordResponse.class);
        assertThat(round.deliver(response(S3, C1, 5))).isEqualTo(RecordResponse.recordResponse(response(S3, C1, 5)));
        assertThat(round.deliver(response(S4, C1, 5))).isInstanceOf(AdmitVoter.class);
    }

    // Input 9 (R-I10a): Q_k(r) holds r's WHOLE configuration; another epoch or incarnation of the roster does not confirm.
    @Test
    void onSyncMetaResponse_recordedResponseOfAnotherEpoch_doesNotCount() {
        var view = CatchingUpView.catchingUpView(A1, SELF, CURRENT, ROUND, List.of(response(S2, A0, 5)), true);

        assertThat(SyncCoordinator.onSyncMetaResponse(view, response(S3, A1, 5))).isEqualTo(RecordResponse.recordResponse(response(S3, A1, 5)));
    }

    @Test
    void onSyncMetaResponse_recordedResponseOfAnotherIncarnation_doesNotCount() {
        var view = CatchingUpView.catchingUpView(A1,
                                                 SELF,
                                                 CURRENT,
                                                 ROUND,
                                                 List.of(response(S2, A1_OTHER_INCARNATION, 5)),
                                                 true);

        assertThat(SyncCoordinator.onSyncMetaResponse(view, response(S3, A1, 5))).isEqualTo(RecordResponse.recordResponse(response(S3, A1, 5)));
    }

    // Input 6: over a small domain of every guard input, exactly one row's guard holds and the decision is that row.
    @Test
    void onSyncMetaResponse_everyGuardCombination_takesExactlyTheOneRowWhoseGuardHolds() {
        // Pool: plain A1/B1 entries, a repeated sender (S2 twice in A1 at 6 and r's S2), another epoch (A0, from a sender other than r's), a 7-seat roster (C1).
        var pool = List.of(response(S3, A1, 4),
                           response(S4, A1, 7),
                           response(S4, B1, 7),
                           response(S5, B1, 4),
                           response(S2, A1, 6),
                           response(S3, A0, 5),
                           response(S5, C1, 4));
        var checked = 0;

        for (var voters : List.of(A1, B1)) {
            for (var quorumActive : List.of(true, false)) {
                for (var mask = 0; mask < 1 << pool.size(); mask++) {
                    var recorded = subset(pool, mask);
                    var view = CatchingUpView.catchingUpView(voters, SELF, CURRENT, ROUND, recorded, quorumActive);

                    for (var roundId : List.of(ROUND, ROUND - 1)) {
                        for (var cfg : List.of(A0, A1, B1, A2, B2, C1)) {
                            for (var sender : List.of(S2, S6, S7)) {
                                for (var phase : List.of(4L, 5L, 6L)) {
                                    var response = MetaResponse.metaResponse(roundId, sender, cfg, Phase.phase(phase));

                                    assertThat(SyncCoordinator.onSyncMetaResponse(view, response)).as("view %s, response %s",
                                                                                                      view,
                                                                                                      response)
                                              .isEqualTo(oracle(view, response));
                                    checked++;
                                }
                            }
                        }
                    }
                }
            }
        }

        assertThat(checked).isEqualTo(2 * 2 * 128 * 2 * 6 * 3 * 3);
    }

    /// The guard column of rows T-05..T-08b, transcribed literally; fails unless exactly one guard holds.
    private static SyncDecision oracle(CatchingUpView view, MetaResponse r) {
        var voters = view.voters();
        var valid = r.roundId() == view.syncRoundId() && r.configuration().roster().contains(r.sender()) && r.configuration()
                                                                                                             .epoch() >= voters.epoch();
        var sameEpoch = r.configuration().epoch() == voters.epoch();
        var confirming = new ArrayList<MetaResponse>();

        for (var m : view.syncResps()) {
            if (m.configuration().equals(r.configuration())) {
                confirming.add(m);
            }
        }

        confirming.add(r);
        var senders = new HashSet<VoterId>();
        var maxPhase = 0L;

        for (var m : confirming) {
            senders.add(m.sender());
            maxPhase = Math.max(maxPhase,
                                m.phase().value());
        }

        if (voters.epoch() == r.configuration().epoch() && r.configuration().roster().contains(view.selfVoterId())) {
            senders.add(view.selfVoterId());
            maxPhase = Math.max(maxPhase,
                                view.currentPhase().value());
        }

        var confirmed = senders.size() >= r.configuration().roster().quorum();
        var atFrontier = maxPhase <= view.currentPhase().value();
        var member = voters.roster().contains(view.selfVoterId());
        var t05 = valid && r.configuration().epoch() > voters.epoch();
        var t06 = valid && sameEpoch && confirmed && !atFrontier;
        var t07a = valid && sameEpoch && confirmed && atFrontier && member && view.quorumActive();
        var t07b = valid && sameEpoch && confirmed && atFrontier && member && !view.quorumActive();
        var t07c = valid && sameEpoch && confirmed && atFrontier && !member;
        var t08a = valid && sameEpoch && !confirmed;
        var t08b = !valid;
        var holding = List.of(t05, t06, t07a, t07b, t07c, t08a, t08b).stream().filter(guard -> guard).count();

        assertThat(holding).as("guards holding for %s", r).isEqualTo(1);
        if (t05) {
            return AdoptConfiguration.adoptConfiguration(r.configuration());
        }

        if (t06) {
            var top = maxPhase;
            var donor = confirming.stream()
                                  .filter(m -> m.phase()
                                                .value() == top)
                                  .map(MetaResponse::sender)
                                  .min(Comparator.naturalOrder())
                                  .orElseThrow();

            return FetchSnapshot.fetchSnapshot(r, donor, Phase.phase(top));
        }

        if (t07a) {
            return AdmitVoter.admitVoter();
        }

        if (t07b) {
            return AdmitPaused.admitPaused();
        }

        if (t07c) {
            return AdmitNonMember.admitNonMember();
        }

        if (t08a) {
            return RecordResponse.recordResponse(r);
        }

        return DropResponse.dropResponse();
    }

    private static List<MetaResponse> subset(List<MetaResponse> pool, int mask) {
        var chosen = new ArrayList<MetaResponse>();

        for (var i = 0; i < pool.size(); i++) {
            if ((mask & (1 << i)) != 0) {
                chosen.add(pool.get(i));
            }
        }

        return chosen;
    }

    private static VoterConfiguration configuration(long epoch, VoterId... seats) {
        return configuration(INCARNATION, epoch, seats);
    }

    private static VoterConfiguration configuration(EngineIncarnationId incarnation, long epoch, VoterId... seats) {
        return Roster.roster(List.of(seats))
                     .flatMap(roster -> VoterConfiguration.voterConfiguration(incarnation, epoch, roster))
                     .unwrap();
    }

    private static MetaResponse response(VoterId sender, VoterConfiguration cfg, long phase) {
        return MetaResponse.metaResponse(ROUND, sender, cfg, Phase.phase(phase));
    }

    private static Round round(VoterConfiguration voters, boolean quorumActive) {
        return new Round(CatchingUpView.catchingUpView(voters, SELF, CURRENT, ROUND, List.of(), quorumActive));
    }

    /// Drives responses in production order: the caller records `r` on T-06 and T-08a (the rows that say so).
    private static final class Round {
        private CatchingUpView view;

        private Round(CatchingUpView view) {
            this.view = view;
        }

        SyncDecision deliver(MetaResponse response) {
            var decision = SyncCoordinator.onSyncMetaResponse(view, response);

            if (decision instanceof RecordResponse || decision instanceof FetchSnapshot) {
                var recorded = new ArrayList<>(view.syncResps());

                recorded.add(response);
                view = CatchingUpView.catchingUpView(view.voters(),
                                                     view.selfVoterId(),
                                                     view.currentPhase(),
                                                     view.syncRoundId(),
                                                     recorded,
                                                     view.quorumActive());
            }

            return decision;
        }
    }
}
