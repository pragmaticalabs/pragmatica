package org.pragmatica.jbct.lint.cst.rules;

import java.util.List;

import org.pragmatica.jbct.lint.DiagnosticSeverity;
import org.pragmatica.jbct.lint.LintContext;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/// JBCT-IO-03 (#2527): I/O code is leaves only.
class IoCompositionRuleTest {
    private static final String RULE_ID = "JBCT-IO-03";
    private static final String COMPOSING = """
        package %s;
        class OrderGateway {
            Promise<Order> place(Request request) {
                return validate(request).flatMap(this::reserve).flatMap(this::charge);
            }
        }
        """;

    private static List<Integer> lines(String source) {
        return IoFixtures.lines(RULE_ID, IoFixtures.rooted("com.acme"), source);
    }

    @Test
    void sequencer_inAnIoPackage_isFlagged_atError() {
        var found = IoFixtures.findings(RULE_ID, IoFixtures.rooted("com.acme"), COMPOSING.formatted("com.acme.orders.io"));

        assertEquals(1, found.size());
        assertEquals(3, found.getFirst().line());
        assertEquals(DiagnosticSeverity.ERROR, found.getFirst().severity());
    }

    @Test
    void sameSequencer_outsideIoCode_isClean() {
        assertTrue(lines(COMPOSING.formatted("com.acme.orders")).isEmpty());
    }

    @Test
    void forkJoin_inAnIoPackage_isFlagged() {
        assertEquals(List.of(3), lines("""
            package com.acme.orders.io;
            class OrderGateway {
                Promise<Order> load(Request request) {
                    return Promise.all(loadHeader(request), loadItems(request)).map(Order::order);
                }
            }
            """));
    }

    private static final String ADAPTER = """
        package com.acme.orders.io;
        class OrderGateway {
            Promise<Order> load(Request request) {
                return Promise.lift(Cause::fromThrowable, () -> fetch(request))%s;
            }
        }
        """;

    @Test
    void oneOperationFollowedByTransforms_isClean() {
        assertTrue(lines(ADAPTER.formatted(".map(this::toOrder).mapError(this::toCause)")).isEmpty());
    }

    @Test
    void oneDependentStepAfterAnOperation_isFlagged() {
        assertEquals(List.of(3), lines(ADAPTER.formatted(".flatMap(this::store)")));
    }

    @Test
    void forkJoinFollowedByTransforms_isFlagged() {
        assertEquals(List.of(3), lines("""
            package com.acme.orders.io;
            class OrderGateway {
                Promise<Order> load(Request request) {
                    return Promise.all(loadHeader(request), loadItems(request)).map(Order::order).mapError(this::toCause);
                }
            }
            """));
    }

    @Test
    void streamFlatMap_isClean() {
        assertTrue(lines("""
            package com.acme.orders.io;
            class OrderGateway {
                List<Item> items(List<Order> orders) {
                    return orders.stream().flatMap(Order::items).toList();
                }
            }
            """).isEmpty());
    }

    @Test
    void composingStepFactory_isFlagged_theSameCompositionInTheUseCase_isClean() {
        assertEquals(List.of(11), lines("""
            package com.acme.checkout;
            import org.pragmatica.lang.UseCase;
            @UseCase
            interface Checkout {
                default Promise<String> execute(String request) {
                    return first(request).flatMap(this::second).flatMap(this::third);
                }
                interface LoadOrder {
                    Promise<String> load(String id);
                    @SuppressWarnings("unused")
                    static LoadOrder loadOrder(Client client) {
                        return id -> client.get(id).flatMap(client::parse).flatMap(client::verify);
                    }
                }
            }
            """));
    }

    @Test
    void testRoot_isNotJudged() {
        assertTrue(IoFixtures.lines(RULE_ID, LintContext.defaultContext(), COMPOSING.formatted("com.acme.orders.io"))
                             .isEmpty());
    }
}
