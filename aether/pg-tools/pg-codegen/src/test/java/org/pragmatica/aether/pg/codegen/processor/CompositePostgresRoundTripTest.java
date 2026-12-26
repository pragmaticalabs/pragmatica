// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.pg.codegen.processor;

import java.io.IOException;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;

import org.pragmatica.aether.resource.db.DatabaseConnectorConfig;
import org.pragmatica.aether.resource.db.DatabaseType;
import org.pragmatica.aether.resource.db.PgSqlConnector;
import org.pragmatica.aether.resource.db.RowDecodeError.RowDecode;
import org.pragmatica.aether.resource.db.async.PgSqlConnectorFactory;
import org.pragmatica.lang.Cause;
import org.pragmatica.testing.DockerRequirement;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.testcontainers.containers.PostgreSQLContainer;

import static org.pragmatica.aether.pg.codegen.processor.TestCompilationHelper.rowRecord;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;


/// Live-PostgreSQL round trip of value objects stored in several columns, through the **generated** factory and the
/// async connector: what the factory binds is what its row mapper reads back.
///
/// Tables come from `src/test/resources/schema/V008__composites.sql`, the same file the annotation processor validates
/// the queries against.
class CompositePostgresRoundTripTest {
    private static final String SCHEMA = "/schema/V008__composites.sql";

    private static final String REPOSITORY = """
        package test;

        import org.pragmatica.aether.pg.codegen.annotation.Query;
        import org.pragmatica.aether.resource.db.PgSql;
        import org.pragmatica.lang.Option;
        import org.pragmatica.lang.Promise;
        import org.pragmatica.lang.Unit;
        import vo.*;

        @PgSql
        public interface OfferRepo {
            %s

            %s

            %s

            @Query("INSERT INTO offers VALUES(:offer)")
            Promise<Unit> add(Offer offer);

            @Query("SELECT * FROM offers WHERE id = :id")
            Promise<Offer> offer(long id);

            @Query("UPDATE offers SET :change WHERE id = :id")
            Promise<Unit> change(long id, Change change);

            @Query("INSERT INTO bookings VALUES(:booking)")
            Promise<Unit> book(Booking booking);

            @Query("SELECT * FROM bookings")
            Promise<Booking> booking();
        }
        """.formatted(rowRecord("Offer", "long id, Money price, Option<Money> discount"),
                      rowRecord("Change", "Money price, Option<Money> discount"),
                      rowRecord("Booking", "Seat seat, Option<Seat> spare"));

    /// Over core `Money`, whose mapping comes with it.
    private static final String INVOICES = """
        package test;

        import org.pragmatica.aether.pg.codegen.annotation.Query;
        import org.pragmatica.aether.resource.db.PgSql;
        import org.pragmatica.lang.Option;
        import org.pragmatica.lang.Promise;
        import org.pragmatica.lang.Unit;
        import org.pragmatica.lang.vo.Money;

        @PgSql
        public interface InvoiceRepo {
            %s

            @Query("INSERT INTO invoices VALUES(:invoice)")
            Promise<Unit> add(Invoice invoice);

            @Query("SELECT * FROM invoices WHERE id = :id")
            Promise<Invoice> invoice(long id);
        }
        """.formatted(rowRecord("Invoice", "long id, Money total, Option<Money> refund"));

    private static final String INVOICE_SCENARIO = """
        package test;

        import java.math.BigDecimal;
        import java.util.List;
        import org.pragmatica.aether.resource.db.PgSqlConnector;
        import org.pragmatica.lang.Cause;
        import org.pragmatica.lang.Option;
        import org.pragmatica.lang.vo.Currency;
        import org.pragmatica.lang.vo.Money;

        public final class InvoiceScenario {
            private static Money money(String amount, String code) {
                return Money.money(new BigDecimal(amount), Currency.currency(code).unwrap()).unwrap();
            }

            private static List<Object> write(PgSqlConnector db, InvoiceRepo.Invoice invoice) {
                var repo = InvoiceRepoFactory.invoiceRepo(db);
                repo.add(invoice).await().unwrap();
                return List.of(invoice, repo.invoice(invoice.id()).await().unwrap());
            }

            public static List<Object> refundedInvoice(PgSqlConnector db) {
                return write(db, InvoiceRepo.Invoice.invoice(1L, money("1.234", "BHD"), Option.some(money("-500", "JPY"))));
            }

            public static List<Object> plainInvoice(PgSqlConnector db) {
                return write(db, InvoiceRepo.Invoice.invoice(2L, money("10.50", "USD"), Option.none()));
            }

            public static List<Object> invoiceFailure(PgSqlConnector db) {
                var repo = InvoiceRepoFactory.invoiceRepo(db);
                return List.of(repo.invoice(3L).await().fold(Object.class::cast, Object.class::cast));
            }
        }
        """;

    /// Each method returns the value written followed by the value read back.
    private static final String SCENARIO = """
        package test;

        import java.math.BigDecimal;
        import java.util.List;
        import org.pragmatica.aether.resource.db.PgSqlConnector;
        import org.pragmatica.lang.Cause;
        import org.pragmatica.lang.Option;
        import vo.*;

        public final class Scenario {
            private static Money money(String amount, String code) {
                return Money.money(new BigDecimal(amount), Currency.currency(code).unwrap()).unwrap();
            }

            private static Seat seat(int number, Option<String> label) {
                return Seat.seat(number, label).unwrap();
            }

            private static List<Object> writeOffer(PgSqlConnector db, OfferRepo.Offer offer) {
                var repo = OfferRepoFactory.offerRepo(db);
                repo.add(offer).await().unwrap();
                return List.of(offer, repo.offer(offer.id()).await().unwrap());
            }

            public static List<Object> discountedOffer(PgSqlConnector db) {
                return writeOffer(db, OfferRepo.Offer.offer(1L, money("10.50", "EUR"), Option.some(money("1.25", "USD"))));
            }

            public static List<Object> plainOffer(PgSqlConnector db) {
                return writeOffer(db, OfferRepo.Offer.offer(2L, money("7.00", "CHF"), Option.none()));
            }

            public static List<Object> changedOffer(PgSqlConnector db) {
                var repo = OfferRepoFactory.offerRepo(db);
                discountedOffer(db);
                var price = money("20.00", "GBP");
                repo.change(1L, OfferRepo.Change.change(price, Option.none())).await().unwrap();
                return List.of(OfferRepo.Offer.offer(1L, price, Option.none()), repo.offer(1L).await().unwrap());
            }

            private static List<Object> writeBooking(PgSqlConnector db, OfferRepo.Booking booking) {
                var repo = OfferRepoFactory.offerRepo(db);
                repo.book(booking).await().unwrap();
                return List.of(booking, repo.booking().await().unwrap());
            }

            public static List<Object> bookingWithEmptyParts(PgSqlConnector db) {
                return writeBooking(db, OfferRepo.Booking.booking(seat(1, Option.none()), Option.some(seat(2, Option.none()))));
            }

            public static List<Object> bookingWithoutSpare(PgSqlConnector db) {
                return writeBooking(db, OfferRepo.Booking.booking(seat(3, Option.some("aisle")), Option.none()));
            }

            public static List<Object> offerFailure(PgSqlConnector db) {
                var repo = OfferRepoFactory.offerRepo(db);
                return List.of(repo.offer(3L).await().fold(Cause::message, Object::toString));
            }
        }
        """;

    @TempDir
    static Path tempDir;

    private static PostgreSQLContainer<?> postgres;
    private static PgSqlConnector connector;
    private static Class<?> scenario;
    private static Class<?> invoiceScenario;

    @BeforeAll
    static void startPostgres() throws Exception {
        assumeTrue(DockerRequirement.dockerAvailable(), "Docker is required for the live-PostgreSQL round trip");
        compileScenarios();
        postgres = new PostgreSQLContainer<>("postgres:16");
        postgres.start();
        connector = new PgSqlConnectorFactory().provision(connectorConfig()).await().unwrap();
        createTables();
    }

    @AfterAll
    static void stopPostgres() {
        if (postgres != null) {
            postgres.stop();
        }
    }

    @BeforeEach
    void emptyTables() {
        connector.update("TRUNCATE offers, bookings, invoices").await().unwrap();
    }

    @Test
    void compositeAndOptionalComposite_readBackAsWritten() throws Exception {
        assertReadBackAsWritten("discountedOffer");
        assertThat(rows("offers WHERE price_amount = 10.50 AND price_currency = 'EUR' "
                       + "AND discount_amount = 1.25 AND discount_currency = 'USD'")).isEqualTo(1);
    }

    @Test
    void emptyOptionalComposite_isStoredAsNullInEveryPart() throws Exception {
        assertReadBackAsWritten("plainOffer");
        assertThat(rows("offers WHERE discount_amount IS NULL AND discount_currency IS NULL")).isEqualTo(1);
    }

    @Test
    void setRecordWithWhereParameter_overwritesEveryPart() throws Exception {
        assertReadBackAsWritten("changedOffer");
        assertThat(rows("offers WHERE price_amount = 20.00 AND price_currency = 'GBP' "
                       + "AND discount_amount IS NULL AND discount_currency IS NULL")).isEqualTo(1);
    }

    @Test
    void emptyOptionalPart_readsBackEmpty() throws Exception {
        assertReadBackAsWritten("bookingWithEmptyParts");
        assertThat(rows("bookings WHERE seat_label IS NULL AND spare_number = 2 AND spare_label IS NULL")).isEqualTo(1);
    }

    @Test
    void absentCompositeWithOptionalPart_readsBackEmpty() throws Exception {
        assertReadBackAsWritten("bookingWithoutSpare");
        assertThat(rows("bookings WHERE seat_label = 'aisle' AND spare_number IS NULL AND spare_label IS NULL")).isEqualTo(1);
    }

    @Test
    void partlyNullComposite_failsTheRead() throws Exception {
        connector.update("INSERT INTO offers (id, price_amount, price_currency, discount_amount) VALUES (3, 1.00, 'EUR', 2.00)")
                 .await()
                 .unwrap();
        assertThat(scenarioResult("offerFailure").getFirst().toString()).contains("'discount' is partly NULL")
                  .contains("discount_currency");
    }

    @Test
    void coreMoney_readsBackAsWritten_atTheScaleOfItsCurrency() throws Exception {
        assertReadBackAsWritten(invoiceScenario, "refundedInvoice");
        assertThat(rows("invoices WHERE total_amount = 1.234 AND total_currency = 'BHD' "
                       + "AND refund_amount = -500 AND refund_currency = 'JPY'")).isEqualTo(1);
    }

    @Test
    void emptyOptionalCoreMoney_isStoredAsNullInBothColumns() throws Exception {
        assertReadBackAsWritten(invoiceScenario, "plainInvoice");
        assertThat(rows("invoices WHERE refund_amount IS NULL AND refund_currency IS NULL")).isEqualTo(1);
    }

    @Test
    void storedAmountTheCurrencyCannotHold_failsTheRead() throws Exception {
        connector.update("INSERT INTO invoices (id, total_amount, total_currency) VALUES (3, 500.5, 'JPY')")
                 .await()
                 .unwrap();
        var failure = (Cause) scenarioResult(invoiceScenario, "invoiceFailure").getFirst();

        assertThat(failure.message()).contains("Failed to decode column 'total'")
                  .doesNotContain("has more fraction digits");
        assertThat(failure.stream()).singleElement()
                  .isInstanceOfSatisfying(RowDecode.class,
                                          decode -> assertThat(decode.cause().message()).contains("has more fraction digits than JPY allows"));
    }

    private void assertReadBackAsWritten(String method) throws Exception {
        assertReadBackAsWritten(scenario, method);
    }

    private static void assertReadBackAsWritten(Class<?> owner, String method) throws Exception {
        var writtenAndRead = scenarioResult(owner, method);

        assertThat(writtenAndRead.get(1)).isEqualTo(writtenAndRead.getFirst());
    }

    private static List<?> scenarioResult(String method) throws Exception {
        return scenarioResult(scenario, method);
    }

    private static List<?> scenarioResult(Class<?> owner, String method) throws Exception {
        return (List<?>) owner.getMethod(method, PgSqlConnector.class)
                              .invoke(null, connector);
    }

    private static long rows(String fromClause) {
        return connector.queryOne("SELECT count(*) AS total FROM " + fromClause,
                                  row -> row.getLong("total"))
                        .await()
                        .unwrap();
    }

    private static void createTables() throws IOException {
        try (var schema = CompositePostgresRoundTripTest.class.getResourceAsStream(SCHEMA)) {
            var script = new String(Objects.requireNonNull(schema, SCHEMA).readAllBytes(),
                                    StandardCharsets.UTF_8);

            Arrays.stream(script.split(";"))
                  .filter(statement -> !statement.isBlank())
                  .forEach(statement -> connector.update(statement)
                                                 .await()
                                                 .unwrap());
        }
    }

    private static void compileScenarios() throws Exception {
        var result = TestCompilationHelper.compileAndCompileGenerated(List.of(new TestCompilationHelper.SourceEntry("vo/Currency.java",
                                                                                                                    CompositeValueMappingBindTest.CURRENCY),
                                                                              new TestCompilationHelper.SourceEntry("vo/Money.java",
                                                                                                                    CompositeValueMappingBindTest.MONEY),
                                                                              new TestCompilationHelper.SourceEntry("vo/Seat.java",
                                                                                                                    CompositeValueMappingBindTest.SEAT),
                                                                              new TestCompilationHelper.SourceEntry("test/OfferRepo.java",
                                                                                                                    REPOSITORY),
                                                                              new TestCompilationHelper.SourceEntry("test/Scenario.java",
                                                                                                                    SCENARIO),
                                                                              new TestCompilationHelper.SourceEntry("test/InvoiceRepo.java",
                                                                                                                    INVOICES),
                                                                              new TestCompilationHelper.SourceEntry("test/InvoiceScenario.java",
                                                                                                                    INVOICE_SCENARIO)),
                                                                      tempDir);

        assertThat(result.success()).as(result.diagnostics()).isTrue();
        var loader = new URLClassLoader(new URL[]{tempDir.resolve("classes").toUri().toURL()},
                                        CompositePostgresRoundTripTest.class.getClassLoader());

        scenario = loader.loadClass("test.Scenario");
        invoiceScenario = loader.loadClass("test.InvoiceScenario");
    }

    private static DatabaseConnectorConfig connectorConfig() {
        return DatabaseConnectorConfig.databaseConnectorConfigBuilder()
                                      .withName("composite-roundtrip")
                                      .withType(DatabaseType.POSTGRESQL)
                                      .withHost(postgres.getHost())
                                      .withPort(postgres.getFirstMappedPort())
                                      .withDatabase(postgres.getDatabaseName())
                                      .withUsername(postgres.getUsername())
                                      .withPassword(postgres.getPassword())
                                      .withAsyncUrl("postgresql://" + postgres.getHost()
                                                   + ":" + postgres.getFirstMappedPort()
                                                   + "/" + postgres.getDatabaseName())
                                      .build()
                                      .unwrap();
    }
}
