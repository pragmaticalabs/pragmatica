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
        record OrderGateway(Reservations reservations, Payments payments) {
            Promise<Order> place(Request request) {
                return validate(request).flatMap(reservations::reserve).flatMap(payments::charge);
            }
        }
        """;

    private static List<Integer> lines(String source) {
        return IoFixtures.lines(RULE_ID, IoFixtures.rooted("com.acme"), source);
    }

    @Test
    void rowRecordParsingItsOwnJdkColumns_isClean() {
        assertTrue(lines("""
            package com.acme.orders.io;
            record OrderRow(String id, java.util.UUID owner, int[] sizes, java.util.List<String> tags, Option<String> note) {
                Result<Order> toDomain() {
                    return Result.all(OrderId.orderId(id.trim()), Email.email(owner.toString()), Note.note(note.or("")))
                                 .map(Order::order);
                }
                Result<Order> parsed() {
                    return OrderId.orderId(id).flatMap(_ -> Email.email(tags.getFirst().strip()))
                                  .flatMap(_ -> Note.note(sizes.clone().toString()));
                }
            }
            """).isEmpty());
    }

    @Test
    void jdkTypedFieldsAndFactoryParameters_areNotSteps_butOtherDependenciesAre() {
        assertTrue(lines("""
            package com.acme.orders.io;
            class OrderRows {
                private final String table = "orders";
                static OrderRows orderRows(java.math.BigDecimal limit) {
                    return Result.all(Table.table(limit.toString()), Table.table(limit.toPlainString())).map(OrderRows::new);
                }
                Result<Table> load() {
                    return Result.all(Table.table(table.trim()), Table.table(table.strip())).map(Table::merge);
                }
            }
            """).isEmpty());
        assertEquals(List.of(3), lines("""
            package com.acme.orders.io;
            record OrderGateway(String name, OrderStore store) {
                Promise<Order> load(Request request) {
                    return store.find(request.id()).flatMap(store::enrich);
                }
            }
            """));
    }

    @Test
    void jdkTypedParameterOfAStepFactory_isNotADependency() {
        assertTrue(lines(stepFactory("String")).isEmpty());
        assertEquals(List.of(3), lines(stepFactory("Enricher")));
    }

    private static String stepFactory(String second) {
        return """
            package com.acme.orders.io;
            interface LoadOrder {
                static LoadOrder loadOrder(OrderStore store, %s label) {
                    return request -> store.find(request.id()).flatMap(order -> label.describe(order));
                }
            }
            """.formatted(second);
    }

    @Test
    void projectTypeNamedLikeAJdkValue_isStillADependency() {
        assertEquals(List.of(4), lines("""
            package com.acme.orders.io;
            import com.acme.orders.Duration;
            record OrderGateway(Duration pricing) {
                Promise<Order> load(Request request) {
                    return pricing.quote(request).flatMap(pricing::apply);
                }
            }
            """));
    }

    @Test
    void sequencer_inAnIoPackage_isFlagged_atWarning() {
        var found = IoFixtures.findings(RULE_ID, IoFixtures.rooted("com.acme"), COMPOSING.formatted("com.acme.orders.io"));

        assertEquals(1, found.size());
        assertEquals(3, found.getFirst().line());
        assertEquals(DiagnosticSeverity.WARNING, found.getFirst().severity());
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
        record OrderGateway(OrderStore store, Config config) {
            Promise<Order> load(Request request) {
                return Promise.lift(Cause::fromThrowable, () -> fetch(request))%s;
            }
        }
        """;

    /// An adapter method of a gateway holding `store` and `config`, returning `chain`.
    private static List<Integer> gateway(String chain) {
        return lines("""
            package com.acme.orders.io;
            record OrderGateway(OrderStore store, Config config) {
                Promise<Order> load(Request request) {
                    return %s;
                }
            }
            """.formatted(chain));
    }

    @Test
    void oneOperationFollowedByTransforms_isClean() {
        assertTrue(lines(ADAPTER.formatted(".map(this::toOrder).mapError(this::toCause)")).isEmpty());
    }

    @Test
    void parsingTheRawResultOfTheOneOperation_isClean() {
        assertTrue(lines(ADAPTER.formatted(".flatMap(this::parse)")).isEmpty());
        assertTrue(lines(ADAPTER.formatted(".flatMap(Order::order)")).isEmpty());
        assertTrue(lines(ADAPTER.formatted(".flatMap(row -> row.toDomain())")).isEmpty());
        assertTrue(lines(ADAPTER.formatted(".flatMap(row -> Money.money(row, config.currency()))")).isEmpty());
        assertTrue(gateway("store.find(request.id()).flatMap(row -> parse(row))").isEmpty());
    }

    @Test
    void secondLift_isFlagged() {
        assertEquals(List.of(3),
                     lines(ADAPTER.formatted(".flatMap(row -> Promise.lift(Cause::fromThrowable, () -> publish(row)))")));
    }

    @Test
    void callOnADependencyAfterAnOperation_isFlagged() {
        assertEquals(List.of(3), lines(ADAPTER.formatted(".flatMap(store::save)")));
        assertEquals(List.of(3), lines(ADAPTER.formatted(".flatMap(row -> this.store.save(row))")));
        assertEquals(List.of(3), lines(ADAPTER.formatted(".andThen(() -> store.commit(request))")));
        assertEquals(List.of(3), lines(ADAPTER.formatted(".map(this::toOrder).flatMap(store)")));
        assertEquals(List.of(3), gateway("store.find(request.id()).flatMap(store::refresh)"));
    }

    @Test
    void oneDependencyCallAfterAValue_isClean() {
        assertTrue(gateway("request.validated().flatMap(store::save)").isEmpty());
        assertTrue(gateway("validate(request).map(Order::order).flatMap(store::save)").isEmpty());
    }

    @Test
    void combinatorsOnHeldValues_areClean() {
        assertTrue(lines("""
            package com.acme.orders.io;
            record Row(Option<String> name, Option<String> city) {
                Option<Address> address() {
                    return name.flatMap(n -> city.map(c -> Address.address(n, c)));
                }
            }
            """).isEmpty());
    }

    @Test
    void stepsSyntaxCannotTell_areNotFlagged() {
        assertTrue(gateway("validate(request).flatMap(this::reserve).flatMap(this::charge)").isEmpty());
        assertTrue(gateway("reserve(request).flatMap(Payments::charge)").isEmpty());
        assertTrue(lines(ADAPTER.formatted(".flatMap(ignored -> store.count())")).isEmpty());
    }

    @Test
    void instanceFieldOfAClass_isADependency() {
        assertEquals(List.of(4), lines("""
            package com.acme.orders.io;
            class OrderGateway {
                private final OrderStore store = null;
                Promise<Order> load(Id id) {
                    return store.find(id).flatMap(row -> store.confirm(row));
                }
            }
            """));
    }

    @Test
    void valueJoin_isFlagged_onlyWhenTwoOperandsAreSteps() {
        assertEquals(List.of(3), gateway("Result.all(store.read(request), store.history(request)).map(Order::order)"));
        assertTrue(gateway("Result.all(Email.email(request.email()), Name.name(request.name())).map(Order::order)").isEmpty());
        assertTrue(gateway("Result.all(store.read(request), Name.name(request.name())).map(Order::order)").isEmpty());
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
