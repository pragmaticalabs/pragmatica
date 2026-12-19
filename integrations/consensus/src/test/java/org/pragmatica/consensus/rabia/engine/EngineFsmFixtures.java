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
import java.util.List;
import java.util.Set;
import java.util.function.UnaryOperator;
import java.util.stream.Stream;

import org.pragmatica.consensus.rabia.engine.EngineEvent.ApplyThrowable;
import org.pragmatica.consensus.rabia.engine.EngineEvent.ValueDigest;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.io.TimeSpan;
import org.pragmatica.lang.utils.Causes;

import static org.pragmatica.consensus.rabia.engine.EngineEvent.ValueDigest.valueDigest;
import static org.pragmatica.consensus.rabia.engine.IdentityFixtures.rosterOf;
import static org.pragmatica.consensus.rabia.engine.IdentityFixtures.seat;


/// Concrete guard views and events for the transition table tests. Every guard valuation is realised by concrete
/// values, so a valuation the shorthand definitions make impossible is never generated.
sealed interface EngineFsmFixtures {
    long PHASE = 500;
    long EPOCH = 5;
    long SYNC_ROUND = 7;
    long QSEQ = 40;
    long W = EngineFsm.W;
    TimeSpan GAP = TimeSpan.timeSpan(10).seconds();
    VoterId SELF = seat("n1", 1).unwrap();
    VoterId PEER = seat("n2", 2).unwrap();
    VoterId HISTORY = seat("n3", 3).unwrap();
    VoterId CORE = seat("n4", 4).unwrap();
    VoterId STRANGER = seat("n5", 5).unwrap();
    VoterId NEWCOMER = seat("n6", 6).unwrap();
    VoterId SEVENTH = seat("n7", 7).unwrap();
    VoterId EIGHTH = seat("n8", 8).unwrap();
    VoterId NINTH = seat("n9", 9).unwrap();
    EngineIncarnationId LOCAL_INC = EngineIncarnationId.engineIncarnationId(1, 1);
    EngineIncarnationId FOREIGN_INC = EngineIncarnationId.engineIncarnationId(2, 2);
    Roster WITH_SELF = rosterOf(seat("n1", 1), seat("n2", 2), seat("n7", 7)).unwrap();
    Roster WITHOUT_SELF = rosterOf(seat("n2", 2), seat("n7", 7), seat("n8", 8)).unwrap();

    /// The installed configuration a view carries.
    enum Voters {
        ABSENT,
        WITH_SELF,
        WITHOUT_SELF
    }

    /// The knobs a view is built from; a test varies one and keeps the others.
    record Knobs(EngineState state,
                 Voters voters,
                 boolean quorumActive,
                 boolean inFlight,
                 long observedClusterPhase,
                 Option<TimeSpan> slotStallTimer,
                 boolean confirmedQuorum,
                 long maxDonorPhase,
                 boolean hasStallRebroadcastData) {
        static Knobs knobs(EngineState state) {
            return new Knobs(state, Voters.WITH_SELF, true, false, PHASE, Option.none(), false, PHASE, false);
        }

        Knobs voters(Voters value) {
            return new Knobs(state,
                             value,
                             quorumActive,
                             inFlight,
                             observedClusterPhase,
                             slotStallTimer,
                             confirmedQuorum,
                             maxDonorPhase,
                             hasStallRebroadcastData);
        }

        Knobs quorumActive(boolean value) {
            return new Knobs(state,
                             voters,
                             value,
                             inFlight,
                             observedClusterPhase,
                             slotStallTimer,
                             confirmedQuorum,
                             maxDonorPhase,
                             hasStallRebroadcastData);
        }

        Knobs inFlight(boolean value) {
            return new Knobs(state,
                             voters,
                             quorumActive,
                             value,
                             observedClusterPhase,
                             slotStallTimer,
                             confirmedQuorum,
                             maxDonorPhase,
                             hasStallRebroadcastData);
        }

        Knobs observedClusterPhase(long value) {
            return new Knobs(state,
                             voters,
                             quorumActive,
                             inFlight,
                             value,
                             slotStallTimer,
                             confirmedQuorum,
                             maxDonorPhase,
                             hasStallRebroadcastData);
        }

        Knobs slotStallTimer(Option<TimeSpan> value) {
            return new Knobs(state,
                             voters,
                             quorumActive,
                             inFlight,
                             observedClusterPhase,
                             value,
                             confirmedQuorum,
                             maxDonorPhase,
                             hasStallRebroadcastData);
        }

        Knobs confirmedQuorum(boolean value) {
            return new Knobs(state,
                             voters,
                             quorumActive,
                             inFlight,
                             observedClusterPhase,
                             slotStallTimer,
                             value,
                             maxDonorPhase,
                             hasStallRebroadcastData);
        }

        Knobs maxDonorPhase(long value) {
            return new Knobs(state,
                             voters,
                             quorumActive,
                             inFlight,
                             observedClusterPhase,
                             slotStallTimer,
                             confirmedQuorum,
                             value,
                             hasStallRebroadcastData);
        }

        Knobs hasStallRebroadcastData(boolean value) {
            return new Knobs(state,
                             voters,
                             quorumActive,
                             inFlight,
                             observedClusterPhase,
                             slotStallTimer,
                             confirmedQuorum,
                             maxDonorPhase,
                             value);
        }

        GuardView view() {
            return GuardView.guardView(state,
                                       SELF,
                                       LOCAL_INC,
                                       installed(voters),
                                       SYNC_ROUND,
                                       PHASE,
                                       QSEQ,
                                       quorumActive,
                                       inFlight,
                                       observedClusterPhase,
                                       slotStallTimer,
                                       GAP,
                                       confirmedQuorum,
                                       maxDonorPhase,
                                       hasStallRebroadcastData,
                                       EngineFsmFixtures::digestOf,
                                       Set.of(HISTORY),
                                       Set.of(CORE));
        }
    }

    /// One concrete event with the view knobs it needs.
    record Sample(String label, UnaryOperator<Knobs> tweak, EngineEvent event) {
        static Sample sample(String label, EngineEvent event) {
            return new Sample(label, UnaryOperator.identity(), event);
        }

        static Sample sample(String label, UnaryOperator<Knobs> tweak, EngineEvent event) {
            return new Sample(label, tweak, event);
        }
    }

    static Option<VoterConfiguration> installed(Voters voters) {
        return switch (voters) {
            case ABSENT -> Option.none();
            case WITH_SELF -> Option.some(cfg(LOCAL_INC, EPOCH, WITH_SELF));
            case WITHOUT_SELF -> Option.some(cfg(LOCAL_INC, EPOCH, WITHOUT_SELF));
        };
    }

    static VoterConfiguration cfg(EngineIncarnationId inc, long epoch, Roster roster) {
        return VoterConfiguration.voterConfiguration(inc, epoch, roster).unwrap();
    }

    /// Decided digests are recorded for every slot below PHASE except PHASE - 50 (a slot known only by snapshot).
    static Option<ValueDigest> digestOf(long slot) {
        return slot < PHASE && slot != PHASE - 50
               ? Option.some(decided(slot))
               : Option.none();
    }

    static ValueDigest decided(long slot) {
        return valueDigest("d" + slot);
    }

    ValueDigest DIVERGENT = valueDigest("divergent");
    /// The one ApplyThrowable event of the samples and the expected-row table (shared, so both name the same event).
    ApplyThrowable APPLY_THROWABLE = ApplyThrowable.applyThrowable(PHASE, Causes.cause("apply failed"));

    /// The global knob valuations every (state, event) cell is enumerated under: voters x quorumActive x inFlight.
    static List<Knobs> globalValuations(EngineState state) {
        var result = new ArrayList<Knobs>();

        for (var voters : Voters.values()) {
            for (var quorum : List.of(true, false)) {
                for (var flight : List.of(true, false)) {
                    result.add(Knobs.knobs(state).voters(voters).quorumActive(quorum).inFlight(flight));
                }
            }
        }

        return result;
    }

    static List<Long> epochs() {
        return List.of(EPOCH - 1, EPOCH, EPOCH + 1);
    }

    static List<VoterId> senders() {
        return List.of(PEER, HISTORY, CORE, STRANGER);
    }

    static Stream<List<VoterId>> reconfigTargets() {
        var seats = WITH_SELF.seats();
        var plusNewcomer = Stream.concat(seats.stream(), Stream.of(NEWCOMER)).toList();

        return Stream.of(seats,
                         plusNewcomer,
                         seats.subList(0, 2),
                         Stream.concat(plusNewcomer.stream(), Stream.of(NINTH)).toList(),
                         Stream.concat(plusNewcomer.stream(),
                                       Stream.of(seat("n6", 60).unwrap())).toList(),
                         Stream.concat(seats.stream(),
                                       Stream.of(seat("n2", 20).unwrap())).toList());
    }

    record unused() implements EngineFsmFixtures {}
}
