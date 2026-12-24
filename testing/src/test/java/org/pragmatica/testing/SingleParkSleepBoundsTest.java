/*
 *  Copyright (c) 2025-2026 Sergiy Yevtushenko.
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
 *
 */
package org.pragmatica.testing;

import java.util.List;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/// Pins the count-versus-state decision of the `PARK_SLEEP` pass (#3866, follow-up of #3850), one fixture per form. The rule under test: a loop
/// condition (and a guard condition) is read clause by clause, split at `&&` and `||` outside call parentheses; a clause that mentions a counter
/// IS the loop's count, whatever else it reads (`items.size()`, `arr.length`, `retries()`, `2 * frames`), and only a clause with no counter can be
/// state. A counter is a name the loop itself advances: the `for` initialiser and update, `++ -- += -=` and `n = n + 1` anywhere in the loop,
/// the condition included (`n-- > 0`). Also pinned: a Unicode-escaped call name is decoded (JLS 3.3) before it is looked for, and a `try` that
/// returns on success is a re-checked state, so the retry around it is a wait.
///
/// The call name is built from pieces so this file never carries the call it scans for.
class SingleParkSleepBoundsTest {
    private static final String GATE_SCOPE = "the gate refuses a park whose nearest enclosing loop is neither a deadline nor a re-checked state";
    private static final String PARK = "LockSupport.park" + "Nanos(1_000_000L);";

    private static List<Integer> hitLines(String... lines) {
        var source = String.join("\n", lines);

        return SingleParkSleep.hits("A.java", source.split("\n", -1), source)
                              .stream()
                              .map(FlakeScan.Hit::line)
                              .toList();
    }

    /// A method whose single loop is `header { PARK }`; the park is on line 4.
    private static String[] looping(String header) {
        return new String[]{"class A {", "    void paces() {", "        " + header + " {", "            " + PARK, "        }", "    }", "}"};
    }

    /// A method whose single loop is `header { step; PARK }`; the park is on line 5.
    private static String[] steppingIn(String header, String step) {
        return new String[]{"class A {", "    void paces() {", "        " + header + " {", "            " + step, "            " + PARK, "        }", "    }", "}"};
    }

    // ---- A bound is not state: every form of the count's other side is the count. ----

    @Test
    void hits_aCountBoundedBySize_isReported_theBoundIsNotState() {
        assertThat(hitLines(looping("for (int i = 0; i < items.size(); i++)"))).as(GATE_SCOPE).containsExactly(4);
    }

    @Test
    void hits_aCountBoundedByLength_isReported_theBoundIsNotState() {
        assertThat(hitLines(looping("for (int i = 0; i < arr.length; i++)"))).as(GATE_SCOPE).containsExactly(4);
    }

    @Test
    void hits_aCountBoundedByACall_isReported_theBoundIsNotState() {
        assertThat(hitLines(looping("for (int i = 0; i < retries(); i++)"))).as(GATE_SCOPE).containsExactly(4);
    }

    @Test
    void hits_aCountBoundedByArithmetic_isReported_theBoundIsNotState() {
        assertThat(hitLines(looping("for (int i = 0; i < 2 * frames; i++)"))).as(GATE_SCOPE).containsExactly(4);
    }

    @Test
    void hits_aCountBoundedByASizeWrittenBeforeTheCounter_isReported() {
        assertThat(hitLines(looping("for (int i = 0; items.size() > i; i++)"))).as(GATE_SCOPE).containsExactly(4);
    }

    @Test
    void hits_aWhileCountedDownInItsCondition_isReported_aStepInTheConditionMakesACounter() {
        assertThat(hitLines(looping("while (n-- > 0)"))).as(GATE_SCOPE).containsExactly(4);
    }

    @Test
    void hits_aWhileCountedUpByASelfAssignmentInTheBody_isReported() {
        assertThat(hitLines(steppingIn("while (n < 5)", "n = n + 1;"))).as(GATE_SCOPE).containsExactly(5);
    }

    @Test
    void hits_aForCountedUpByASelfAssignmentInTheUpdate_isReported() {
        assertThat(hitLines(looping("for (int i = 0; i < limit(); i = i + 2)"))).as(GATE_SCOPE).containsExactly(4);
    }

    @Test
    void hits_aGuardThatOnlyComparesTheCounterWithACall_isReported_theGuardIsNotAStateExit() {
        assertThat(hitLines("class A {",
                            "    void paces() {",
                            "        for (int i = 0; i < 5; i++) {",
                            "            if (i >= retries()) {",
                            "                return;",
                            "            }",
                            "            " + PARK,
                            "        }",
                            "    }",
                            "}")).as(GATE_SCOPE).containsExactly(7);
    }

    // ---- m38: the `==` and `!=` bounds are counts too. ----

    @Test
    void hits_aCountBoundedByNotEqual_isReported_m38() {
        assertThat(hitLines(looping("for (int i = 0; i != frames; i++)"))).as(GATE_SCOPE).containsExactly(4);
    }

    @Test
    void hits_aCountBoundedByNotEqualWrittenBeforeTheCounter_isReported_m38() {
        assertThat(hitLines(looping("for (int i = 0; frames != i; i++)"))).as(GATE_SCOPE).containsExactly(4);
    }

    @Test
    void hits_aCountBoundedByEqualityWithACall_isReported_m38() {
        assertThat(hitLines(looping("for (int i = 0; i == total(); i++)"))).as(GATE_SCOPE).containsExactly(4);
    }

    // ---- A counter clause never hides a state clause beside it. ----

    @Test
    void hits_aCountBoundedBySizeAndAStateClause_isNotReported_theStateClauseIsRead() {
        assertThat(hitLines(looping("for (int i = 0; i < items.size() && !done(); i++)"))).isEmpty();
    }

    @Test
    void hits_aStateClauseBeforeAnAlternativeCountClause_isNotReported() {
        assertThat(hitLines(looping("for (int i = 0; !done() || i < retries(); i++)"))).isEmpty();
    }

    @Test
    void hits_aParenthesisedCountAndStateClauses_isNotReported_groupingParenthesesAreTransparent() {
        assertThat(hitLines(looping("for (int i = 0; (i < arr.length && !done()); i++)"))).isEmpty();
    }

    @Test
    void hits_aCountDownAndAStateClause_isNotReported() {
        assertThat(hitLines(looping("while (n-- > 0 && !done())"))).isEmpty();
    }

    @Test
    void hits_aSelfAssignedCounterAndAStateClause_isNotReported() {
        assertThat(hitLines(steppingIn("while (n < 5 && !done())", "n = n + 1;"))).isEmpty();
    }

    @Test
    void hits_aFlagAssignedFromAStateReadInTheBody_isNotReported_aFlagIsNotACounter() {
        assertThat(hitLines(steppingIn("while (!ready)", "ready = poll();"))).isEmpty();
    }

    @Test
    void hits_aGuardOnAStateClauseBesideACounterClause_isNotReported() {
        assertThat(hitLines("class A {",
                            "    void paces() {",
                            "        for (int i = 0; i < 5; i++) {",
                            "            if (i >= retries() || ok()) {",
                            "                return;",
                            "            }",
                            "            " + PARK,
                            "        }",
                            "    }",
                            "}")).isEmpty();
    }

    // ---- A Unicode escape is decoded before the call is looked for. ----

    @Test
    void hits_anEscapedCallName_isReported_theEscapeIsDecodedFirst() {
        assertThat(hitLines("class A {", "    void sleeps() {", "        par\\u006bNanos(5);", "    }", "}")).as(GATE_SCOPE).containsExactly(3);
    }

    @Test
    void hits_anEscapedCallNameWithSeveralUs_isReported() {
        assertThat(hitLines("class A {", "    void sleeps() {", "        par\\uu006bNanos(5);", "    }", "}")).as(GATE_SCOPE).containsExactly(3);
    }

    @Test
    void hits_anEscapedCallNameInACountOnlyLoop_isReported_andLaterLinesKeepTheirNumbers() {
        assertThat(hitLines("class A {",
                            "    void paces() {",
                            "        for (int i = 0; i < 5; i++) {",
                            "            LockSupport.par\\u006bNanos(5);",
                            "        }",
                            "        LockSupport.par\\u006bNanos(5);",
                            "    }",
                            "}")).as(GATE_SCOPE).containsExactly(4, 6);
    }

    @Test
    void hits_anEscapedCallNameInADeadlineLoop_isNotReported() {
        assertThat(hitLines("class A {",
                            "    void waits() {",
                            "        while (System.nano\\u0054ime() < deadline) {",
                            "            LockSupport.par\\u006bNanos(5);",
                            "        }",
                            "    }",
                            "}")).isEmpty();
    }

    @Test
    void hits_anEscapedCallNameInAComment_isNotReported() {
        assertThat(hitLines("class A {", "    void quiet() {", "        // par\\u006bNanos(5);", "    }", "}")).isEmpty();
    }

    @Test
    void hits_anEscapedBackslashBeforeU_isNotAnEscape_theCallIsNotRead() {
        assertThat(hitLines("class A {", "    void quiet() {", "        par\\\\u006bNanos(5);", "    }", "}")).isEmpty();
    }

    // ---- The try-return retry: each pass re-checks state, the success returns. ----

    private static String[] retryAroundTry(String attempt) {
        return new String[]{"class A {",
                            "    String fetch() {",
                            "        for (int i = 0; i < 5; i++) {",
                            "            try {",
                            "                " + attempt,
                            "            } catch (RuntimeException e) {",
                            "                " + PARK,
                            "            }",
                            "        }",
                            "        return null;",
                            "    }",
                            "}"};
    }

    @Test
    void hits_aRetryWhoseTryReturnsOnSuccess_isNotReported_theAttemptIsTheReCheckedState() {
        assertThat(hitLines(retryAroundTry("return attempt();"))).isEmpty();
    }

    @Test
    void hits_aRetryWhoseTryBreaksOnSuccess_isNotReported() {
        assertThat(hitLines(retryAroundTry("result = attempt(); break;"))).isEmpty();
    }

    @Test
    void hits_aRetryWhoseTryHasNoExit_isReported_swallowAndParkWaitsForNothing() {
        assertThat(hitLines(retryAroundTry("attempt();"))).as(GATE_SCOPE).containsExactly(7);
    }

    @Test
    void hits_aRetryWhoseTryReturnsOnlyUnderAnIf_isReported_theReturnIsConditional() {
        assertThat(hitLines(retryAroundTry("if (i > 2) return attempt();"))).as(GATE_SCOPE).containsExactly(7);
    }

    @Test
    void hits_aRetryWhoseTryReturnsOnlyInANestedBlock_isReported() {
        assertThat(hitLines(retryAroundTry("if (i > 2) { return attempt(); }"))).as(GATE_SCOPE).containsExactly(7);
    }

    @Test
    void hits_aTryThatReturnsAfterThePark_isReported_theExitMustBeReachedBeforeThePark() {
        assertThat(hitLines("class A {",
                            "    String fetch() {",
                            "        for (int i = 0; i < 5; i++) {",
                            "            " + PARK,
                            "            try {",
                            "                return attempt();",
                            "            } catch (RuntimeException e) {",
                            "                log(e);",
                            "            }",
                            "        }",
                            "        return null;",
                            "    }",
                            "}")).as(GATE_SCOPE).containsExactly(4);
    }

    // ---- m48: a guard statement that is not closed before the park is not a guard. ----

    @Test
    void hits_aGuardWhoseStatementIsStillOpenAtThePark_isReported_m48() {
        assertThat(hitLines("class A {",
                            "    void spins() {",
                            "        while (true) {",
                            "            if (!done()) fail(() -> " + PARK.replace(";", ")") + ";",
                            "        }",
                            "    }",
                            "}")).as(GATE_SCOPE).containsExactly(4);
    }
}
