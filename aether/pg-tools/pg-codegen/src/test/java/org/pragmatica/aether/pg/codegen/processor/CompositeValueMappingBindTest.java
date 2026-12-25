// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.pg.codegen.processor;

import java.nio.file.Path;
import java.util.List;

import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.pragmatica.aether.pg.codegen.processor.TestCompilationHelper.compileAndCompileGenerated;
import static org.pragmatica.aether.pg.codegen.processor.TestCompilationHelper.rowRecord;
import static org.assertj.core.api.Assertions.assertThat;


/// Binding of value objects stored in several columns (`ValueMapping<T, Columns>` with a record of columns). Successful
/// cases compile the generated factory to bytecode. The value objects live in another package than the repository.
///
/// Schema (`src/test/resources/schema/V008__composites.sql`): `offers` with a NOT NULL price and a nullable discount,
/// and `bookings`, `entries` and `notes` for the shapes `offers` has no columns for.
class CompositeValueMappingBindTest {
    static final String CURRENCY = """
        package vo;

        import org.pragmatica.lang.Result;
        import org.pragmatica.lang.vo.ValueMapping;

        public record Currency(String code) {
            public static Result<Currency> currency(String code) { return Result.success(new Currency(code)); }
            public static ValueMapping<Currency, String> valueMapping() { return ValueMapping.valueMapping(Currency::code, Currency::currency); }
        }
        """;

    static final String MONEY = composite("Money", "java.math.BigDecimal amount, Currency currency", "amount, currency");

    static final String SEAT = composite("Seat", "int number, Option<String> label", "number, label");
    static final String NOTE = composite("Note", "Option<String> title, Option<String> text", "title, text");
    static final String NOTHING = composite("Nothing", "", "");
    static final String NESTED = composite("Nested", "Money money, int count", "money, count");

    static final String DOCUMENT = composite("Document",
                                             "@org.pragmatica.aether.pg.codegen.annotation.Jsonb Currency body, int count",
                                             "body, count");

    static final String UNSUPPORTED = composite("Unsupported", "Thread thread, int count", "thread, count");
    private static final String MONEY_LOWERED = "vo.Money.valueMapping().lower().apply(";

    @TempDir
    Path tempDir;

    @Nested
    class ExpandedRecord {
        @Test
        void insertValues_bindsOneColumnPerPart() throws Exception {
            var generated = generated(rowRecord("Offer", "long id, Money price"),
                                      "@Query(\"INSERT INTO offers VALUES(:offer)\") Promise<Unit> add(Offer offer);");

            assertThat(generated).contains("(id, price_amount, price_currency) VALUES ($1, $2, $3)");
            assertThat(generated).contains("offer.id(), " + MONEY_LOWERED
                                          + "offer.price()).amount(), "
                                          + "vo.Currency.valueMapping().lower().apply(" + MONEY_LOWERED
                                          + "offer.price()).currency())");
        }

        @Test
        void updateSet_numbersTheParameterAfterEveryPart() throws Exception {
            var generated = generated(rowRecord("Change", "Money price"),
                                      "@Query(\"UPDATE offers SET :change WHERE id = :id\") Promise<Unit> change(long id, Change change);");

            assertThat(generated).contains("SET price_amount = $1, price_currency = $2 WHERE id = $3");
            assertThat(generated).contains(MONEY_LOWERED + "change.price()).currency()), id)");
        }

        @Test
        void optionalComposite_bindsNullForEveryPartWhenEmpty() throws Exception {
            var generated = generated(rowRecord("Change", "Option<Money> discount"),
                                      "@Query(\"UPDATE offers SET :change WHERE id = :id\") Promise<Unit> change(long id, Change change);");

            assertThat(generated).contains("SET discount_amount = $1, discount_currency = $2 WHERE id = $3");
            assertThat(generated).contains("change.discount().map(composite$ -> " + MONEY_LOWERED
                                          + "composite$).amount()).toOptional().orElse(null)");
            assertThat(generated).contains("change.discount().map(composite$ -> " + MONEY_LOWERED
                                          + "composite$).currency()).map(present$ -> vo.Currency.valueMapping().lower().apply(present$))"
                                          + ".toOptional().orElse(null)");
        }

        @Test
        void optionalPart_bindsNullWhenEmpty() throws Exception {
            var generated = generated(rowRecord("Booking", "Seat seat, Option<Seat> spare"),
                                      "@Query(\"INSERT INTO bookings VALUES(:booking)\") Promise<Unit> book(Booking booking);");

            assertThat(generated).contains("(seat_number, seat_label, spare_number, spare_label) VALUES ($1, $2, $3, $4)");
            assertThat(generated).contains("vo.Seat.valueMapping().lower().apply(booking.seat()).label().toOptional().orElse(null)");
            assertThat(generated).contains("booking.spare().map(composite$ -> vo.Seat.valueMapping().lower().apply(composite$).number())"
                                          + ".toOptional().orElse(null)");
            assertThat(generated).contains("booking.spare().flatMap(composite$ -> vo.Seat.valueMapping().lower().apply(composite$).label())"
                                          + ".toOptional().orElse(null)");
        }

        @Test
        void partNamedLikeAParameter_keepsItsOwnPlaceholder() throws Exception {
            var generated = generated(rowRecord("Change", "Money price"),
                                      "@Query(\"UPDATE offers SET :change WHERE price_amount = :priceAmount\") "
                                     + "Promise<Unit> change(java.math.BigDecimal priceAmount, Change change);");

            assertThat(generated).contains("SET price_amount = $1, price_currency = $2 WHERE price_amount = $3");
            assertThat(generated).contains("change.price()).currency()), priceAmount)");
        }

        @Test
        void markedComposite_staysOneDocument() throws Exception {
            var generated = generated(rowRecord("Entry",
                                                "long id, @org.pragmatica.aether.pg.codegen.annotation.Jsonb Seat seat"),
                                      "@Query(\"INSERT INTO entries VALUES(:entry)\") Promise<Unit> add(Entry entry);");

            assertThat(generated).contains("(id, seat) VALUES ($1, $2)");
        }

        @Test
        void twoFieldsGivingOneColumn_areRefused() throws Exception {
            refused(rowRecord("Offer", "Money price, String priceCurrency"),
                    "@Query(\"INSERT INTO offers VALUES(:offer)\") Promise<Unit> add(Offer offer);",
                    "more than one value for column 'price_currency'");
        }
    }

    @Nested
    class DirectParameter {
        @Test
        void eachPartHasItsOwnPlaceholder() throws Exception {
            var generated = generated("",
                                      "@Query(\"UPDATE offers SET price_currency = :priceCurrency, price_amount = :priceAmount WHERE id = :id\") "
                                     + "Promise<Unit> reprice(long id, Money price);");

            assertThat(generated).contains("SET price_currency = $1, price_amount = $2 WHERE id = $3");
            assertThat(generated).contains("vo.Currency.valueMapping().lower().apply(" + MONEY_LOWERED
                                          + "price).currency()), " + MONEY_LOWERED
                                          + "price).amount(), id)");
        }

        @Test
        void optionalComposite_bindsNullForEveryPartWhenEmpty() throws Exception {
            var generated = generated("",
                                      "@Query(\"UPDATE offers SET discount_amount = :discountAmount, discount_currency = :discountCurrency\") "
                                     + "Promise<Unit> discount(Option<Money> discount);");

            assertThat(generated).contains("discount.map(composite$ -> " + MONEY_LOWERED
                                          + "composite$).amount()).toOptional().orElse(null)");
        }

        @Test
        void wholeCompositePlaceholder_isRefusedNamingItsParts() throws Exception {
            for (var sql : List.of("UPDATE offers SET price_amount = :price",
                                   "INSERT INTO offers VALUES(:price)",
                                   "UPDATE offers SET :price",
                                   "UPDATE offers SET price_amount = $1")) {
                refused("",
                        "@Query(\"" + sql + "\") Promise<Unit> reprice(Money price);",
                        "'price' is stored in several columns; bind them as :priceAmount, :priceCurrency");
            }
        }

        @Test
        void unboundPart_isRefused() throws Exception {
            refused("",
                    "@Query(\"UPDATE offers SET price_amount = :priceAmount\") Promise<Unit> reprice(Money price);",
                    "Method parameter 'priceCurrency' is not used in the query");
        }

        @Test
        void partNamedLikeAnotherParameter_isRefused() throws Exception {
            refused("",
                    "@Query(\"UPDATE offers SET price_amount = :priceAmount, price_currency = :priceCurrency\") "
                   + "Promise<Unit> reprice(Money price, String priceCurrency);",
                    "':priceCurrency' names more than one value");
        }

        @Test
        void partOfTheWrongColumnType_isRefused() throws Exception {
            refused("",
                    "@Query(\"UPDATE offers SET price_amount = 1 WHERE id = :priceCurrency AND price_amount = :priceAmount\") "
                   + "Promise<Unit> reprice(Money price);",
                    "Type mismatch: parameter 'priceCurrency'");
        }
    }

    @Nested
    class Crud {
        @Test
        void insertRecord_bindsOneColumnPerPart() throws Exception {
            var generated = generated(rowRecord("Offer", "long id, Money price, Option<Money> discount"),
                                      "@Table(Offer.class) Promise<Unit> insert(Offer offer);");

            assertThat(generated).contains("(id, price_amount, price_currency, discount_amount, discount_currency) VALUES ($1, $2, $3, $4, $5)");
            assertThat(generated).contains(MONEY_LOWERED + "offer.price()).amount()");
        }

        @Test
        void insertParameters_bindOneColumnPerPart() throws Exception {
            var generated = generated(rowRecord("Offer", "long id"),
                                      "@Table(Offer.class) Promise<Unit> insert(long id, Money price);");

            assertThat(generated).contains("(id, price_amount, price_currency) VALUES ($1, $2, $3)");
            assertThat(generated).contains("id, " + MONEY_LOWERED + "price).amount()");
        }

        @Test
        void saveRecord_insertsAndUpdatesOneColumnPerPart() throws Exception {
            var generated = generated(rowRecord("Offer", "long id, Money price, Option<Money> discount"),
                                      "@Table(Offer.class) Promise<Unit> save(Offer offer);");

            assertThat(generated).contains("(id, price_amount, price_currency, discount_amount, discount_currency) VALUES ($1, $2, $3, $4, $5)");
            assertThat(generated).contains("DO UPDATE SET price_amount = $2, price_currency = $3, discount_amount = $4, discount_currency = $5");
        }

        @Test
        void insertParametersGivingOneColumn_areRefused() throws Exception {
            refused(rowRecord("Offer", "long id"),
                    "@Table(Offer.class) Promise<Unit> insert(long id, Money price, String priceCurrency);",
                    "more than one value for column 'price_currency'");
        }

        @Test
        void derivedCondition_isRefused() throws Exception {
            refused(rowRecord("Offer", "long id"),
                    "@Table(Offer.class) Promise<Long> countByPrice(Money price);",
                    "'price' is stored in several columns and cannot be a condition of a derived query; use @Query");
        }
    }

    @Nested
    class Columns {
        @Test
        void nestedComposite_isRefused() throws Exception {
            refusedColumns("Nested nested", "'money' of vo.Nested.Columns");
        }

        @Test
        void documentPart_isRefused() throws Exception {
            refusedColumns("Document document", "'body' of vo.Document.Columns");
        }

        @Test
        void unsupportedPart_isRefused() throws Exception {
            refusedColumns("Unsupported unsupported", "'thread' of vo.Unsupported.Columns");
        }

        @Test
        void recordWithoutColumns_isRefused() throws Exception {
            refusedColumns("Nothing nothing", "vo.Nothing.Columns has no components");
        }

        @Test
        void optionalCompositeOfOptionalPartsOnly_isRefused() throws Exception {
            refusedColumns("Option<Note> note", "every column of vo.Note may be NULL");
        }

        @Test
        void requiredCompositeOfOptionalPartsOnly_binds() throws Exception {
            var generated = generated(rowRecord("Row", "Note note"),
                                      "@Query(\"INSERT INTO notes VALUES(:row)\") Promise<Unit> add(Row row);");

            assertThat(generated).contains("(note_title, note_text) VALUES ($1, $2)");
        }

        private void refusedColumns(String component, String message) throws Exception {
            refused(rowRecord("Row", component),
                    "@Query(\"INSERT INTO rows VALUES(:row)\") Promise<Unit> add(Row row);",
                    message);
        }
    }

    private String generated(String records, String method) throws Exception {
        var result = compile(records, method);

        assertThat(result.success()).as(result.diagnostics()).isTrue();

        return result.generatedSource("test.OfferRepoFactory");
    }

    private void refused(String records, String method, String message) throws Exception {
        var result = compile(records, method);

        assertThat(result.success()).as("must not compile: " + method).isFalse();
        assertThat(result.diagnostics()).contains(message);
    }

    private TestCompilationHelper.CompilationResult compile(String records, String method) throws Exception {
        var repo = """
            package test;

            import org.pragmatica.aether.pg.codegen.annotation.Query;
            import org.pragmatica.aether.pg.codegen.annotation.Table;
            import org.pragmatica.aether.resource.db.PgSql;
            import org.pragmatica.lang.Option;
            import org.pragmatica.lang.Promise;
            import org.pragmatica.lang.Unit;
            import vo.*;

            @PgSql
            public interface OfferRepo {
                %s

                %s
            }
            """.formatted(records, method);

        return compileAndCompileGenerated(List.of(new TestCompilationHelper.SourceEntry("vo/Currency.java", CURRENCY),
                                                  new TestCompilationHelper.SourceEntry("vo/Money.java", MONEY),
                                                  new TestCompilationHelper.SourceEntry("vo/Seat.java", SEAT),
                                                  new TestCompilationHelper.SourceEntry("vo/Note.java", NOTE),
                                                  new TestCompilationHelper.SourceEntry("vo/Nothing.java", NOTHING),
                                                  new TestCompilationHelper.SourceEntry("vo/Nested.java", NESTED),
                                                  new TestCompilationHelper.SourceEntry("vo/Document.java", DOCUMENT),
                                                  new TestCompilationHelper.SourceEntry("vo/Unsupported.java",
                                                                                        UNSUPPORTED),
                                                  new TestCompilationHelper.SourceEntry("test/OfferRepo.java", repo)),
                                          tempDir);
    }

    /// A value object whose `Columns` record has the same components as the value object itself.
    static String composite(String name, String components, String names) {
        var factory = Character.toLowerCase(name.charAt(0)) + name.substring(1);
        var plain = components.replace("@org.pragmatica.aether.pg.codegen.annotation.Jsonb ", "");
        var reads = names.isEmpty()
                    ? ""
                    : "value." + names.replace(", ", "(), value.") + "()";
        var columnReads = reads.replace("value.", "columns.");

        return """
            package vo;

            import org.pragmatica.lang.Option;
            import org.pragmatica.lang.Result;
            import org.pragmatica.lang.vo.ValueMapping;

            public record %1$s(%3$s) {
                public record Columns(%4$s) {
                    public static Columns columns(%3$s) { return new Columns(%5$s); }
                }

                public static Result<%1$s> %2$s(%3$s) { return Result.success(new %1$s(%5$s)); }

                private static Columns lowered(%1$s value) { return Columns.columns(%6$s); }

                private static Result<%1$s> lifted(Columns columns) { return %2$s(%7$s); }

                public static ValueMapping<%1$s, Columns> valueMapping() { return ValueMapping.valueMapping(%1$s::lowered, %1$s::lifted); }
            }
            """.formatted(name, factory, plain, components, names, reads, columnReads);
    }
}
