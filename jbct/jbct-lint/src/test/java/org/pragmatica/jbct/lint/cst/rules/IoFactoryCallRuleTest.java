package org.pragmatica.jbct.lint.cst.rules;

import java.util.List;

import org.pragmatica.jbct.lint.DiagnosticSeverity;
import org.pragmatica.jbct.lint.LintContext;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/// JBCT-IO-04 (#2527): business code refers to `io` types, never calls their factories.
class IoFactoryCallRuleTest {
    private static final String RULE_ID = "JBCT-IO-04";
    private static final String USE_CASE = """
        package com.acme.checkout;
        import org.pragmatica.lang.UseCase;
        import com.acme.checkout.io.JooqOrders;
        @UseCase
        interface Checkout {
            String execute(String request);
            static Checkout checkout(JooqOrders orders) {
                return orders::load;
            }
            static Checkout wired() {
                return %s;
            }
        }
        """;

    private static List<Integer> lines(String source) {
        return IoFixtures.lines(RULE_ID, IoFixtures.rooted("com.acme"), source);
    }

    @Test
    void factoryCallFromAUseCase_isFlagged_atWarning() {
        var found = IoFixtures.findings(RULE_ID,
                                        IoFixtures.rooted("com.acme"),
                                        USE_CASE.formatted("checkout(JooqOrders.jooqOrders())"));

        assertEquals(1, found.size());
        assertEquals(11, found.getFirst().line());
        assertEquals(DiagnosticSeverity.WARNING, found.getFirst().severity());
    }

    @Test
    void typeInATypePosition_isClean() {
        assertTrue(lines(USE_CASE.formatted("checkout(null)")).isEmpty());
    }

    @Test
    void arrayCreationOfAnIoType_isNoFactoryCall() {
        assertTrue(lines(USE_CASE.formatted("checkout(new JooqOrders[4])")).isEmpty());
        assertTrue(lines(USE_CASE.formatted("checkout(new com.acme.checkout.io.JooqOrders [4][])")).isEmpty());
        assertTrue(lines(USE_CASE.formatted("checkout(new JooqOrders<?>[0])")).isEmpty());
        assertTrue(lines(USE_CASE.formatted("checkout(new JooqOrders[] {null})")).isEmpty());
        assertEquals(List.of(11), lines(USE_CASE.formatted("checkout(new JooqOrders[] {new JooqOrders()})")));
    }

    @Test
    void constructorMethodReferenceAndFullyQualifiedCall_areFlagged() {
        assertEquals(List.of(11), lines(USE_CASE.formatted("checkout(new JooqOrders())")));
        assertEquals(List.of(11), lines(USE_CASE.formatted("supply(JooqOrders::jooqOrders)")));
        assertEquals(List.of(11), lines(USE_CASE.formatted("checkout(com.acme.checkout.io.JooqOrders.jooqOrders())")));
    }

    @Test
    void staticallyImportedFactory_isFlagged_atTheCall() {
        assertEquals(List.of(7), lines("""
            package com.acme.checkout;
            import org.pragmatica.lang.UseCase;
            import static com.acme.checkout.io.JooqOrders.jooqOrders;
            @UseCase
            interface Checkout {
                String execute(String request);
                static Object wired() { return jooqOrders(); }
            }
            """));
    }

    @Test
    void factoryCallFromAValueObject_isFlagged() {
        assertEquals(List.of(5), lines("""
            package com.acme.checkout;
            import com.acme.checkout.io.Zones;
            record OrderId(String value) {
                static Result<OrderId> orderId(String raw) {
                    return Zones.zones().check(raw).map(OrderId::new);
                }
            }
            """));
    }

    @Test
    void factoryCallFromAssembly_isClean() {
        assertTrue(lines("""
            package com.acme;
            import com.acme.checkout.io.JooqOrders;
            class Main {
                public static void main(String[] args) {
                    JooqOrders.jooqOrders();
                }
            }
            """).isEmpty());
    }

    @Test
    void factoryCallInsideAStepFactory_isClean() {
        assertTrue(lines("""
            package com.acme.checkout;
            import org.pragmatica.lang.UseCase;
            import com.acme.checkout.io.JooqOrders;
            @UseCase
            interface Checkout {
                String execute(String request);
                interface LoadOrder {
                    String load(String id);
                    static LoadOrder loadOrder() {
                        return JooqOrders.jooqOrders()::load;
                    }
                }
            }
            """).isEmpty());
    }

    @Test
    void callOnATypeOutsideIo_isClean_andSoIsATestRoot() {
        assertTrue(lines(USE_CASE.replace("checkout.io.JooqOrders", "checkout.model.JooqOrders")
                                 .formatted("checkout(JooqOrders.jooqOrders())"))
                       .isEmpty());
        assertTrue(IoFixtures.lines(RULE_ID,
                                    LintContext.defaultContext(),
                                    USE_CASE.formatted("checkout(JooqOrders.jooqOrders())"))
                             .isEmpty());
    }
}
