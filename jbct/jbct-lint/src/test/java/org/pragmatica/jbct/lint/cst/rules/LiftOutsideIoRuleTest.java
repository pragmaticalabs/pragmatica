package org.pragmatica.jbct.lint.cst.rules;

import java.util.List;

import org.pragmatica.jbct.config.JbctMode;
import org.pragmatica.jbct.lint.DiagnosticSeverity;
import org.pragmatica.jbct.lint.LintContext;
import org.pragmatica.lang.Option;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/// JBCT-IO-02 (#2527): `lift(...)` only in I/O code.
class LiftOutsideIoRuleTest {
    private static final String RULE_ID = "JBCT-IO-02";
    private static final String LIFTING = """
        package %s;
        class Orders {
            Result<Integer> parse(String text) {
                return Result.lift(Cause::fromThrowable, () -> Integer.parseInt(text));
            }
        }
        """;

    private static List<Integer> lines(String source) {
        return IoFixtures.lines(RULE_ID, IoFixtures.rooted("com.acme"), source);
    }

    @Test
    void parseLift_inBusinessPackage_isFlagged_atWarning() {
        var found = IoFixtures.findings(RULE_ID, IoFixtures.rooted("com.acme"), LIFTING.formatted("com.acme.orders"));

        assertEquals(1, found.size());
        assertEquals(4, found.getFirst().line());
        assertEquals(DiagnosticSeverity.WARNING, found.getFirst().severity());
    }

    @Test
    void sameLift_inAnIoPackage_isClean() {
        assertTrue(lines(LIFTING.formatted("com.acme.orders.io")).isEmpty());
    }

    @Test
    void numberedTypedAndUnqualifiedLifts_areFlagged() {
        assertEquals(List.of(4, 5, 6), lines("""
            package com.acme.orders;
            class Orders {
                void all() {
                    Promise.lift1(Cause::fromThrowable, this::load);
                    Result.<Integer>lift(Cause::fromThrowable, () -> 1);
                    lift(Cause::fromThrowable, () -> 1);
                }
            }
            """));
    }

    @Test
    void lift_inAStepFactory_isClean_inExecute_isFlagged() {
        assertEquals(List.of(6), lines("""
            package com.acme.checkout;
            import org.pragmatica.lang.UseCase;
            @UseCase
            interface Checkout {
                default String execute(String request) {
                    Result.lift(Cause::fromThrowable, () -> request);
                    return request;
                }
                interface LoadOrder {
                    String load(String id);
                    static LoadOrder loadOrder() {
                        return id -> Result.lift(Cause::fromThrowable, () -> id).or(id);
                    }
                }
            }
            """));
    }

    @Test
    void methodNamedLift_commentsAndStrings_areClean() {
        assertTrue(lines("""
            package com.acme.orders;
            interface Elevator {
                int lift(int floor);
                static <T> T lift1(T value) {
                    // lift(value)
                    var text = "lift(value)";
                    return value;
                }
                void unlift(int floor);
            }
            """).isEmpty());
    }

    @Test
    void testRootOrOtherMode_isNotJudged() {
        assertTrue(IoFixtures.lines(RULE_ID, LintContext.defaultContext(), LIFTING.formatted("com.acme.orders"))
                             .isEmpty());
        assertTrue(IoFixtures.lines(RULE_ID,
                                    IoFixtures.rooted("com.acme")
                                              .withProject(JbctMode.INFRASTRUCTURE, Option.none()),
                                    LIFTING.formatted("com.acme.orders"))
                             .isEmpty());
    }
}
