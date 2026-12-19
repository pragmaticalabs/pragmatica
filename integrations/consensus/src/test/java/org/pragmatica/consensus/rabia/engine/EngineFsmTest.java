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

import org.pragmatica.consensus.rabia.engine.EngineEffect.RejectSubmit;
import org.pragmatica.consensus.rabia.engine.EngineEffect.Rejection;
import org.pragmatica.consensus.rabia.engine.EngineEvent.BallotOrPropose;
import org.pragmatica.consensus.rabia.engine.EngineEvent.ClusterQuorumActive;
import org.pragmatica.consensus.rabia.engine.EngineEvent.ClusterQuorumLost;
import org.pragmatica.consensus.rabia.engine.EngineEvent.FarFutureOrGapTimeout;
import org.pragmatica.consensus.rabia.engine.EngineEvent.SubmitBatch;
import org.pragmatica.consensus.rabia.engine.EngineFsm.Transition;
import org.pragmatica.consensus.rabia.engine.EngineFsmFixtures.Knobs;

import org.junit.jupiter.api.Test;

import static org.pragmatica.consensus.rabia.engine.EngineFsmFixtures.*;
import static org.assertj.core.api.Assertions.assertThat;


/// The named failing inputs of the transition table: a gap, an overlap, the eligibility window edges (R-I1b), the
/// newer-epoch deferral and the STOPPED rows.
class EngineFsmTest {
    @Test
    void pausedFarFutureOrGapTimeoutMatchesExactlyOneRow() {
        var view = Knobs.knobs(EngineState.PAUSED).observedClusterPhase(PHASE + EngineFsm.MAX_PHASE_AHEAD + 1).view();

        assertThat(rowIds(view, FarFutureOrGapTimeout.farFutureOrGapTimeout())).containsExactly("T-35d");
        assertThat(transition(view, FarFutureOrGapTimeout.farFutureOrGapTimeout()).next()).isEqualTo(EngineState.PAUSED);
    }

    @Test
    void catchingUpFreshQuorumLostWithSelfInRosterMatchesOnlyT13a() {
        var view = Knobs.knobs(EngineState.CATCHING_UP).inFlight(true).view();
        var event = ClusterQuorumLost.clusterQuorumLost(QSEQ + 1);

        assertThat(rowIds(view, event)).containsExactly("T-13a");
        assertThat(transition(view, event).next()).isEqualTo(EngineState.PAUSED);
    }

    @Test
    void pausedFreshQuorumActiveResumesAtTheFarAheadBoundaryAndCatchesUpBeyondIt() {
        var event = ClusterQuorumActive.clusterQuorumActive(QSEQ + 1);
        var atBoundary = Knobs.knobs(EngineState.PAUSED).observedClusterPhase(PHASE + EngineFsm.MAX_PHASE_AHEAD).view();
        var beyond = Knobs.knobs(EngineState.PAUSED).observedClusterPhase(PHASE + EngineFsm.MAX_PHASE_AHEAD + 1).view();

        assertThat(rowIds(atBoundary, event)).containsExactly("T-33");
        assertThat(transition(atBoundary, event).next()).isEqualTo(EngineState.VOTER);
        assertThat(rowIds(beyond, event)).containsExactly("T-34");
        assertThat(transition(beyond, event).next()).isEqualTo(EngineState.CATCHING_UP);
    }

    @Test
    void eligibilityWindowIsCurrentPhaseThroughCurrentPhasePlusW() {
        var view = Knobs.knobs(EngineState.VOTER).view();

        assertThat(EngineFsm.eligibleBallot(view, BallotOrPropose.ballotOrPropose(PEER, EPOCH, PHASE + W + 1))).isFalse();
        assertThat(EngineFsm.eligibleBallot(view, BallotOrPropose.ballotOrPropose(PEER, EPOCH, PHASE + W))).isTrue();
        assertThat(EngineFsm.eligibleBallot(view, BallotOrPropose.ballotOrPropose(PEER, EPOCH, PHASE))).isTrue();
        assertThat(EngineFsm.eligibleBallot(view, BallotOrPropose.ballotOrPropose(PEER, EPOCH, PHASE - 1))).isFalse();
    }

    @Test
    void eligibilityNeedsTheExactEpochAndARosterSender() {
        var view = Knobs.knobs(EngineState.VOTER).view();

        assertThat(EngineFsm.eligibleBallot(view, BallotOrPropose.ballotOrPropose(PEER, EPOCH - 1, PHASE))).isFalse();
        assertThat(EngineFsm.eligibleBallot(view, BallotOrPropose.ballotOrPropose(PEER, EPOCH + 1, PHASE))).isFalse();
        assertThat(EngineFsm.eligibleBallot(view, BallotOrPropose.ballotOrPropose(HISTORY, EPOCH, PHASE))).isFalse();
    }

    @Test
    void beyondWindowBallotIsDroppedByT16d() {
        var view = Knobs.knobs(EngineState.VOTER).view();

        assertThat(rowIds(view, BallotOrPropose.ballotOrPropose(PEER, EPOCH, PHASE + W + 1))).containsExactly("T-16d");
        assertThat(rowIds(view, BallotOrPropose.ballotOrPropose(PEER, EPOCH, PHASE + W))).containsExactly("T-16b");
    }

    @Test
    void newerEpochBallotIsDeferredByT16eFromVoterPausedAndCatchingUp() {
        for (var state : List.of(EngineState.VOTER, EngineState.PAUSED, EngineState.CATCHING_UP)) {
            var view = Knobs.knobs(state).view();

            for (var slot : List.of(PHASE - 1, PHASE, PHASE + 1, PHASE + W + 1)) {
                var event = BallotOrPropose.ballotOrPropose(PEER, EPOCH + 1, slot);

                assertThat(rowIds(view, event)).as("%s slot %d", state, slot).containsExactly("T-16e");
                assertThat(transition(view, event).next()).isEqualTo(state);
            }
        }
    }

    @Test
    void stoppedSubmitIsRejectedByT39a() {
        var view = Knobs.knobs(EngineState.STOPPED).view();
        var transition = transition(view, SubmitBatch.submitBatch());

        assertThat(transition.row()).isEqualTo("T-39a");
        assertThat(transition.next()).isEqualTo(EngineState.STOPPED);
        assertThat(transition.effects()).containsExactly(RejectSubmit.rejectSubmit(Rejection.ENGINE_STOPPED));
    }

    @Test
    void everyOtherStoppedEventIsIgnoredByT39b() {
        var others = EngineEvent.ALPHABET.stream().filter(type -> type != SubmitBatch.class).toList();

        assertThat(others).hasSize(18);
        for (var type : others) {
            for (var sample : EngineFsmTotalityTest.samples(type)) {
                var transition = transition(sample.tweak().apply(Knobs.knobs(EngineState.STOPPED)).view(),
                                            sample.event());

                assertThat(transition.row()).as(sample.label()).isEqualTo("T-39b");
                assertThat(transition.next()).isEqualTo(EngineState.STOPPED);
                assertThat(transition.effects()).isEmpty();
            }
        }
    }

    private static List<String> rowIds(GuardView view, EngineEvent event) {
        return EngineFsm.matchingRows(view, event)
                        .stream()
                        .map(EngineFsm.Row::id)
                        .toList();
    }

    private static Transition transition(GuardView view, EngineEvent event) {
        return EngineFsm.step(view, event).unwrap();
    }
}
