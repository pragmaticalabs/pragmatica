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
import java.util.function.BiPredicate;

import org.pragmatica.consensus.rabia.engine.EngineEffect.RejectSubmit;
import org.pragmatica.consensus.rabia.engine.EngineEffect.Rejection;
import org.pragmatica.consensus.rabia.engine.EngineEvent.SubmitBatch;
import org.pragmatica.consensus.rabia.engine.EngineFsm.Row;
import org.pragmatica.consensus.rabia.engine.EngineFsm.TableError.AmbiguousRows;
import org.pragmatica.consensus.rabia.engine.EngineFsm.TableError.NoMatchingRow;
import org.pragmatica.consensus.rabia.engine.EngineFsm.Transition;
import org.pragmatica.consensus.rabia.engine.EngineFsmFixtures.Knobs;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Option;

import org.assertj.core.api.Assertions;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;


/// The named failing inputs of the transition table: a gap and an overlap in a test-built table (the run-time totality
/// enforcer, [EngineTable#step]) and the STOPPED rows. Guard boundaries are pinned by [EngineFsmExpectedRows].
class EngineFsmTest {
    @Test
    void aTableWithTwoOverlappingRowsIsReportedAsAmbiguousNamingBoth() {
        var rows = List.of(row("X-1", (view, event) -> true), row("X-2", (view, event) -> true));
        var cause = EngineTable.step(rows,
                                     Knobs.knobs(EngineState.VOTER).view(),
                                     SubmitBatch.submitBatch())
                               .fold(failure -> failure,
                                     transition -> Assertions.<Cause> fail("overlap resolved to " + transition));

        assertThat(cause).isInstanceOfSatisfying(AmbiguousRows.class,
                                                 ambiguous -> assertThat(ambiguous.rows()).containsExactly("X-1", "X-2"));
    }

    @Test
    void aTableWithNoMatchingRowIsReportedAsAGap() {
        var rows = List.of(row("X-1", (view, event) -> false));
        var cause = EngineTable.step(rows,
                                     Knobs.knobs(EngineState.VOTER).view(),
                                     SubmitBatch.submitBatch())
                               .fold(failure -> failure,
                                     transition -> Assertions.<Cause> fail("gap resolved to " + transition));

        assertThat(cause).isEqualTo(NoMatchingRow.FACTORY.apply(EngineState.VOTER, "SubmitBatch"));
    }

    @Test
    void aTableWithOneMatchingRowFiresIt() {
        var rows = List.of(row("X-1", (view, event) -> true), row("X-2", (view, event) -> false));
        var transition = EngineTable.step(rows,
                                          Knobs.knobs(EngineState.VOTER).view(),
                                          SubmitBatch.submitBatch())
                                    .unwrap();

        assertThat(transition.row()).isEqualTo("X-1");
        assertThat(transition.next()).isEqualTo(EngineState.STOPPED);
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

    /// A test-built VOTER / SubmitBatch row into STOPPED with no effects.
    private static Row row(String id, BiPredicate<GuardView, EngineEvent> guard) {
        return Row.row(id,
                       Set.of(EngineState.VOTER),
                       Set.of(SubmitBatch.class),
                       guard,
                       Option.some(EngineState.STOPPED),
                       (view, event) -> List.of());
    }

    private static Transition transition(GuardView view, EngineEvent event) {
        return EngineFsm.step(view, event).unwrap();
    }
}
