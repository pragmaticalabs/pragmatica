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

import org.junit.jupiter.api.Test;

import static org.pragmatica.consensus.rabia.engine.IdentityFixtures.ACCEPTED;
import static org.pragmatica.consensus.rabia.engine.IdentityFixtures.nodeNames;
import static org.pragmatica.consensus.rabia.engine.IdentityFixtures.refusal;
import static org.pragmatica.consensus.rabia.engine.IdentityFixtures.rosterOf;
import static org.pragmatica.consensus.rabia.engine.IdentityFixtures.rosterOfSize;
import static org.pragmatica.consensus.rabia.engine.IdentityFixtures.seat;
import static org.assertj.core.api.Assertions.assertThat;


class RosterTest {
    @Test
    void roster_withAZeroTokenSeat_isRefused() {
        assertThat(refusal(rosterOf(seat("n1", 0)))).contains(VoterId.Error.NON_POSITIVE_BOOT_TOKEN.message());
    }

    @Test
    void roster_withTwoTokensForOneNode_isRefused() {
        assertThat(refusal(rosterOf(seat("n1", 7), seat("n1", 9)))).isEqualTo(Roster.Error.DUPLICATE_NODE_ID.message());
    }

    @Test
    void roster_withTheSameTokenOnDifferentNodes_isAccepted() {
        assertThat(refusal(rosterOf(seat("n1", 7), seat("n2", 7)))).isEqualTo(ACCEPTED);
    }

    @Test
    void roster_withNoSeats_isRefused() {
        assertThat(refusal(Roster.roster(List.of()))).isEqualTo(Roster.Error.EMPTY_ROSTER.message());
    }

    @Test
    void quorumAndFPlusOne_followTheRosterSize() {
        assertThat(rosterOfSize(1).unwrap().quorum()).isEqualTo(1);
        assertThat(rosterOfSize(1).unwrap().fPlusOne()).isEqualTo(1);
        assertThat(rosterOfSize(2).unwrap().quorum()).isEqualTo(2);
        assertThat(rosterOfSize(2).unwrap().fPlusOne()).isEqualTo(1);
        assertThat(rosterOfSize(3).unwrap().quorum()).isEqualTo(2);
        assertThat(rosterOfSize(3).unwrap().fPlusOne()).isEqualTo(2);
        assertThat(rosterOfSize(4).unwrap().quorum()).isEqualTo(3);
        assertThat(rosterOfSize(4).unwrap().fPlusOne()).isEqualTo(2);
        assertThat(rosterOfSize(5).unwrap().quorum()).isEqualTo(3);
        assertThat(rosterOfSize(5).unwrap().fPlusOne()).isEqualTo(3);
    }

    @Test
    void roster_keepsCanonicalOrderWhateverTheInputOrder() {
        var forward = rosterOf(seat("n1", 7), seat("n2", 8), seat("n3", 9)).unwrap();
        var shuffled = rosterOf(seat("n3", 9), seat("n1", 7), seat("n2", 8)).unwrap();

        assertThat(shuffled).isEqualTo(forward);
        assertThat(nodeNames(shuffled)).containsExactly("n1", "n2", "n3");
    }

    @Test
    void contains_testsMembershipByVoterId_soAReincarnationIsNotAMember() {
        var roster = rosterOf(seat("n1", 7), seat("n2", 8)).unwrap();

        assertThat(roster.contains(seat("n1", 7).unwrap())).isTrue();
        assertThat(roster.contains(seat("n1", 9).unwrap())).isFalse();
    }

    @Test
    void roster_hasNoPublicConstructor_soTheFactoryIsTheOnlyWayToBuildOne() {
        assertThat(Roster.class.getConstructors()).isEmpty();
    }
}
