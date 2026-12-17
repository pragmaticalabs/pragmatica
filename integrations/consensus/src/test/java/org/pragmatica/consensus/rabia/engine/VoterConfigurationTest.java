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

import static org.assertj.core.api.Assertions.assertThat;
import static org.pragmatica.consensus.rabia.engine.IdentityFixtures.ACCEPTED;
import static org.pragmatica.consensus.rabia.engine.IdentityFixtures.refusal;
import static org.pragmatica.consensus.rabia.engine.IdentityFixtures.rosterOfSize;

class VoterConfigurationTest {
    private static final EngineIncarnationId INCARNATION = EngineIncarnationId.engineIncarnationId(1L, 2L);

    @Test
    void voterConfiguration_withANegativeEpoch_isRefused() {
        var roster = rosterOfSize(3).unwrap();

        assertThat(refusal(VoterConfiguration.voterConfiguration(INCARNATION, -1, roster)))
            .isEqualTo(VoterConfiguration.Error.NEGATIVE_EPOCH.message());
    }

    @Test
    void voterConfiguration_withAnEpochOfZeroOrMore_isAccepted() {
        var roster = rosterOfSize(3).unwrap();

        assertThat(refusal(VoterConfiguration.voterConfiguration(INCARNATION, 0, roster))).isEqualTo(ACCEPTED);
        assertThat(refusal(VoterConfiguration.voterConfiguration(INCARNATION, 9, roster))).isEqualTo(ACCEPTED);
    }

    @Test
    void voterConfiguration_carriesItsParts() {
        var roster = rosterOfSize(3).unwrap();
        var configuration = VoterConfiguration.voterConfiguration(INCARNATION, 4, roster).unwrap();

        assertThat(configuration.engineIncarnationId()).isEqualTo(INCARNATION);
        assertThat(configuration.epoch()).isEqualTo(4);
        assertThat(configuration.roster()).isEqualTo(roster);
    }

    @Test
    void voterConfiguration_hasNoPublicConstructor_soTheFactoryIsTheOnlyWayToBuildOne() {
        assertThat(VoterConfiguration.class.getConstructors()).isEmpty();
    }
}
