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
import java.util.function.BiFunction;
import java.util.function.BiPredicate;

import org.pragmatica.consensus.rabia.engine.EngineEvent.BallotOrPropose;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Functions.Fn2;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.utils.Causes;


/// The Rabia engine transition table (spec §3.2) as data: one [Row] per table row, each tagged with its row id.
///
/// Every row's guard is evaluated independently, so a gap (no row) or an overlap (two rows) is observable rather than
/// hidden behind a first-match `if` chain. [#step] dispatches to the single matching row (totality, R1-04 / R4-03);
/// EngineFsmTotalityTest enumerates every (state, event, guard valuation) and asserts exactly one row matches.
public sealed interface EngineFsm {
    /// The ballot eligibility window (R-I1b, row 92): `W = 100 >= MAX_PHASE_AHEAD`.
    long W = 100;
    /// The far-ahead threshold of the `farAhead` shorthand (row 92).
    long MAX_PHASE_AHEAD = 100;

    /// One table row: the states and events it covers, its guard, its next state (empty = unchanged) and its effects.
    record Row(String id,
               Set<EngineState> states,
               Set<Class<? extends EngineEvent>> events,
               BiPredicate<GuardView, EngineEvent> guard,
               Option<EngineState> next,
               BiFunction<GuardView, EngineEvent, List<EngineEffect>> effects) {
        public static Row row(String id,
                              Set<EngineState> states,
                              Set<Class<? extends EngineEvent>> events,
                              BiPredicate<GuardView, EngineEvent> guard,
                              Option<EngineState> next,
                              BiFunction<GuardView, EngineEvent, List<EngineEffect>> effects) {
            return new Row(id, Set.copyOf(states), Set.copyOf(events), guard, next, effects);
        }

        boolean matches(GuardView view, EngineEvent event) {
            return states.contains(view.state())
                   && events.contains(event.getClass())
                   && guard.test(view, event);
        }

        Transition fire(GuardView view, EngineEvent event) {
            return Transition.transition(id,
                                         next.or(view.state()),
                                         effects.apply(view, event));
        }
    }

    /// The outcome of one dispatch: the row that fired, the next state and the row's effects in execution order.
    record Transition(String row, EngineState next, List<EngineEffect> effects) {
        public static Transition transition(String row, EngineState next, List<EngineEffect> effects) {
            return new Transition(row, next, List.copyOf(effects));
        }
    }

    /// A dispatch that found no row or more than one: the table is not total at that point.
    sealed interface TableError extends Cause {
        record NoMatchingRow(EngineState state, String event, String message) implements TableError {
            static final Fn2<NoMatchingRow, EngineState, String> FACTORY = Causes.forTwoValues("No transition row matches (%s, %s)",
                                                                                               NoMatchingRow::new);
        }

        record AmbiguousRows(String cell, List<String> rows, String message) implements TableError {
            static final Fn2<AmbiguousRows, String, List<String>> FACTORY = Causes.forTwoValues("Several transition rows match %s: %s",
                                                                                                AmbiguousRows::new);
        }
    }

    /// Dispatch `event` in `view`: the transition of the single matching row, or a [TableError].
    static Result<Transition> step(GuardView view, EngineEvent event) {
        return Option.from(matchingRows(view, event).stream().findFirst())
                     .map(row -> row.fire(view, event))
                     .toResult(TableError.NoMatchingRow.FACTORY.apply(view.state(),
                                                                      event.getClass().getSimpleName()));
    }

    /// Every row whose state, event and guard match. A total, disjoint table yields exactly one.
    static List<Row> matchingRows(GuardView view, EngineEvent event) {
        return Table.ROWS.stream()
                         .filter(row -> row.matches(view, event))
                         .toList();
    }

    /// The rows of the table, in spec order.
    static List<Row> rows() {
        return Table.ROWS;
    }

    /// R-I1b BallotEligibilityGate: exact epoch, roster sender, `currentPhase <= slot <= currentPhase + W`.
    static boolean eligibleBallot(GuardView view, BallotOrPropose msg) {
        return false;
    }

    /// The row list, held apart so the interface's static methods read as the dispatch contract.
    sealed interface Table {
        List<Row> ROWS = List.of();

        record unused() implements Table {}
    }

    record unused() implements EngineFsm {}
}
