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

import org.junit.jupiter.api.Test;

import static org.pragmatica.consensus.rabia.engine.IdentityFixtures.ACCEPTED;
import static org.pragmatica.consensus.rabia.engine.IdentityFixtures.refusal;
import static org.pragmatica.consensus.rabia.engine.IdentityFixtures.seat;
import static org.assertj.core.api.Assertions.assertThat;


class VoterIdTest {
    @Test
    void voterId_withAZeroBootToken_isRefused() {
        assertThat(refusal(seat("n1", 0))).isEqualTo(VoterId.Error.NON_POSITIVE_BOOT_TOKEN.message());
    }

    @Test
    void voterId_withANonZeroBootToken_isAccepted() {
        assertThat(refusal(seat("n1", 7))).isEqualTo(ACCEPTED);
    }

    @Test
    void voterId_withANegativeBootToken_isRefused() {
        assertThat(refusal(seat("n1", -7))).isNotEqualTo(ACCEPTED);
    }

    @Test
    void voterId_withMinusOneAsBootToken_isRefusedWithTheTokenError() {
        assertThat(refusal(seat("n1", -1))).isEqualTo(VoterId.Error.NON_POSITIVE_BOOT_TOKEN.message());
    }

    @Test
    void voterId_equalsByNodeAndToken() {
        assertThat(seat("n1", 7).unwrap()).isEqualTo(seat("n1", 7).unwrap());
        assertThat(seat("n1", 7).unwrap()).isNotEqualTo(seat("n1", 9).unwrap());
        assertThat(seat("n1", 7).unwrap()).isNotEqualTo(seat("n2", 7).unwrap());
    }

    @Test
    void voterId_hasNoPublicConstructor_soTheFactoryIsTheOnlyWayToBuildOne() {
        assertThat(VoterId.class.getConstructors()).isEmpty();
    }
}
