// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.pg.codegen.processor;

import java.lang.reflect.Proxy;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import org.pragmatica.aether.resource.db.PgSqlConnector;
import org.pragmatica.aether.resource.db.RowDecodeError;
import org.pragmatica.aether.resource.db.RowMapper;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.utils.Causes;

import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.pragmatica.aether.pg.codegen.processor.TestCompilationHelper.compileAndCompileGenerated;
import static org.pragmatica.aether.pg.codegen.processor.TestCompilationHelper.rowRecord;
import static org.assertj.core.api.Assertions.assertThat;


/// Reading value objects stored in several columns. Every case that compiles runs the generated row mapper against a
/// fake row whose NULLs behave as the PostgreSQL accessor's do: a string or byte array read of NULL yields an empty
/// value, the other reads fail, and only `getOptional` reports absence.
class CompositeValueMappingReadTest {
    private static final String TAG = CompositeValueMappingBindTest.composite("Tag",
                                                                              "String name, byte[] digest",
                                                                              "name, digest");

    private static final String SPAN = """
        package vo;

        import org.pragmatica.lang.Result;
        import org.pragmatica.lang.utils.Causes;
        import org.pragmatica.lang.vo.ValueMapping;

        public record Span(int low, int high) {
            public record Columns(int low, int high) {
                public static Columns columns(int low, int high) { return new Columns(low, high); }
            }

            public static Result<Span> span(int low, int high) {
                return low <= high ? Result.success(new Span(low, high)) : Causes.cause("span is reversed").result();
            }

            private static Columns lowered(Span span) { return Columns.columns(span.low, span.high); }

            private static Result<Span> lifted(Columns columns) { return span(columns.low(), columns.high()); }

            public static ValueMapping<Span, Columns> valueMapping() { return ValueMapping.valueMapping(Span::lowered, Span::lifted); }
        }
        """;

    /// A single part, through a `Columns` factory that can itself refuse.
    private static final String SOLO = """
        package vo;

        import org.pragmatica.lang.Result;
        import org.pragmatica.lang.utils.Causes;
        import org.pragmatica.lang.vo.ValueMapping;

        public record Solo(int value) {
            public record Columns(int value) {
                public static Result<Columns> columns(int value) {
                    return value < 0 ? Causes.cause("negative column").result() : Result.success(new Columns(value));
                }
            }

            public static Result<Solo> solo(int value) { return Result.success(new Solo(value)); }

            private static Columns lowered(Solo solo) { return new Columns(solo.value); }

            private static Result<Solo> lifted(Columns columns) { return solo(columns.value()); }

            public static ValueMapping<Solo, Columns> valueMapping() { return ValueMapping.valueMapping(Solo::lowered, Solo::lifted); }
        }
        """;

    private static final String NO_FACTORY = """
        package vo;

        import org.pragmatica.lang.Result;
        import org.pragmatica.lang.vo.ValueMapping;

        public record Bare(int value) {
            public record Columns(int value) {}

            public static Result<Bare> bare(int value) { return Result.success(new Bare(value)); }

            private static Columns lowered(Bare bare) { return new Columns(bare.value); }

            private static Result<Bare> lifted(Columns columns) { return bare(columns.value()); }

            public static ValueMapping<Bare, Columns> valueMapping() { return ValueMapping.valueMapping(Bare::lowered, Bare::lifted); }
        }
        """;

    private static final String OFFER = rowRecord("Offer", "long id, Money price, Option<Money> discount");

    private static final String OFFER_QUERY = "@Query(\"SELECT * FROM offers\") Promise<Offer> offer();";

    private static final String BOOKING = rowRecord("Booking", "Seat seat, Option<Seat> spare");

    private static final String BOOKING_QUERY = "@Query(\"SELECT * FROM bookings\") Promise<Booking> booking();";

    @TempDir
    Path tempDir;

    private static final String LABEL = """
        package vo;

        import org.pragmatica.lang.Result;
        import org.pragmatica.lang.vo.ValueMapping;

        public record Label(String value) {
            public static Result<Label> label(String value) {
                return Result.success(new Label(value));
            }

            public static ValueMapping<Label, String> valueMapping() {
                return ValueMapping.valueMapping(Label::value, Label::label);
            }
        }
        """;

    private static final String SEAL = """
        package vo;

        import org.pragmatica.lang.Result;
        import org.pragmatica.lang.vo.ValueMapping;

        public record Seal(byte[] value) {
            public static Result<Seal> seal(byte[] value) {
                return Result.success(new Seal(value));
            }

            public static ValueMapping<Seal, byte[]> valueMapping() {
                return ValueMapping.valueMapping(Seal::value, Seal::seal);
            }
        }
        """;

    private static final String HIDDEN_COLUMNS = """
        package vo;

        import org.pragmatica.lang.Result;
        import org.pragmatica.lang.vo.ValueMapping;

        public record Hidden(int x) {
            record Columns(int x) {
                public static Columns columns(int x) {
                    return new Columns(x);
                }
            }

            public static ValueMapping<Hidden, Columns> valueMapping() {
                return ValueMapping.valueMapping(value -> Columns.columns(value.x()),
                                                 columns -> Result.success(new Hidden(columns.x())));
            }
        }
        """;

    private static final String HIDDEN_FACTORY = """
        package vo;

        import org.pragmatica.lang.Result;
        import org.pragmatica.lang.vo.ValueMapping;

        public record Shy(int x) {
            public record Columns(int x) {
                static Columns columns(int x) {
                    return new Columns(x);
                }
            }

            public static ValueMapping<Shy, Columns> valueMapping() {
                return ValueMapping.valueMapping(value -> Columns.columns(value.x()),
                                                 columns -> Result.success(new Shy(columns.x())));
            }
        }
        """;

    @Nested
    class WholeResult {
        private static final String MONEY_QUERY = "@Query(\"SELECT price_amount AS amount, price_currency AS currency FROM offers\") ";

        // `Option` on the method result means there may be no row; a row that exists is read strictly.
        @Test
        void optionResult_readsAPresentRowStrictly() throws Exception {
            var value = decode("",
                               MONEY_QUERY + "Promise<Option<Money>> price();",
                               row("amount", null, "currency", null));

            assertThat(value.isFailure()).isTrue();
        }

        @Test
        void single_readsUnprefixedColumns() throws Exception {
            var value = decode("", MONEY_QUERY + "Promise<Money> price();", money("10.50", "EUR"));

            assertThat(text(value)).isEqualTo("Money[amount=10.50, currency=Currency[code=EUR]]");
        }

        @Test
        void optionalRow_readsTheValue() throws Exception {
            var value = decode("", MONEY_QUERY + "Promise<Option<Money>> price();", money("1", "USD"));

            assertThat(text(value)).isEqualTo("Money[amount=1, currency=Currency[code=USD]]");
        }

        @Test
        void list_readsEveryRow() throws Exception {
            var value = decode("", MONEY_QUERY + "Promise<List<Money>> prices();", money("2", "GBP"));

            assertThat(text(value)).isEqualTo("Money[amount=2, currency=Currency[code=GBP]]");
        }

        @Test
        void allNull_fails() throws Exception {
            var value = decode("", MONEY_QUERY + "Promise<Money> price();", money(null, null));

            assertRowDecode(value, "money");
        }

        @Test
        void nullPart_fails() throws Exception {
            assertRowDecode(decode("", MONEY_QUERY + "Promise<Money> price();", money(null, "EUR")), "money");
            assertRowDecode(decode("", MONEY_QUERY + "Promise<Money> price();", money("1", null)), "money");
        }
    }

    @Nested
    class Field {
        @Test
        void noneNull_readsBothComposites() throws Exception {
            var value = decode(OFFER, OFFER_QUERY, offer("10", "EUR", "1", "USD"));

            assertThat(text(value)).isEqualTo("Offer[id=7, price=Money[amount=10, currency=Currency[code=EUR]], "
                                             + "discount=Some(Money[amount=1, currency=Currency[code=USD]])]");
        }

        @Test
        void optionalAllNull_isEmpty() throws Exception {
            var value = decode(OFFER, OFFER_QUERY, offer("10", "EUR", null, null));

            assertThat(text(value)).endsWith("discount=None()]");
        }

        @Test
        void strictAllNull_fails() throws Exception {
            assertFailureMentions(decode(OFFER, OFFER_QUERY, offer(null, null, null, null)), "price");
        }

        @Test
        void strictSomeNull_fails() throws Exception {
            assertFailureMentions(decode(OFFER, OFFER_QUERY, offer(null, "EUR", null, null)), "price");
            assertFailureMentions(decode(OFFER, OFFER_QUERY, offer("1", null, null, null)), "price");
        }

        @Test
        void optionalSomeNull_isPartialComposite() throws Exception {
            assertPartial(decode(OFFER, OFFER_QUERY, offer("1", "EUR", "2", null)), "discount", "discount_currency");
            assertPartial(decode(OFFER, OFFER_QUERY, offer("1", "EUR", null, "USD")), "discount", "discount_amount");
        }

        @Test
        void optionalPartNull_readsAsEmpty() throws Exception {
            var value = decode(BOOKING, BOOKING_QUERY, booking(1, null, 2, null));

            assertThat(text(value)).isEqualTo("Booking[seat=Seat[number=1, label=None()], "
                                             + "spare=Some(Seat[number=2, label=None()])]");
        }

        @Test
        void optionalPartPresent_isRead() throws Exception {
            var value = decode(BOOKING, BOOKING_QUERY, booking(1, "a", null, null));

            assertThat(text(value)).isEqualTo("Booking[seat=Seat[number=1, label=Some(a)], spare=None()]");
        }

        @Test
        void optionalPartPresentWithoutRequiredPart_isPartialComposite() throws Exception {
            assertPartial(decode(BOOKING, BOOKING_QUERY, booking(1, null, null, "b")), "spare", "spare_number");
        }

        @Test
        void strictRequiredPartNull_fails() throws Exception {
            assertFailureMentions(decode(BOOKING, BOOKING_QUERY, booking(null, "a", null, null)), "seat");
        }

        @Test
        void allOptionalParts_allNull_readsEmptyParts() throws Exception {
            var value = decode(rowRecord("Entry", "Note note"),
                               "@Query(\"SELECT * FROM notes\") Promise<Entry> entry();",
                               row("note_title", null, "note_text", null));

            assertThat(text(value)).isEqualTo("Entry[note=Note[title=None(), text=None()]]");
        }

        @Test
        void stringAndByteParts_readValuesAndRefuseNull() throws Exception {
            var record = rowRecord("Tagged", "Tag tag");
            var query = "@Query(\"SELECT * FROM tags\") Promise<Tagged> tagged();";

            assertThat(decode(record, query, row("tag_name", "a", "tag_digest", new byte[]{1})).isSuccess()).isTrue();
            assertFailureMentions(decode(record, query, row("tag_name", null, "tag_digest", new byte[]{1})), "tag");
            assertFailureMentions(decode(record, query, row("tag_name", "a", "tag_digest", null)), "tag");
        }

        @Test
        void valueObjectPartsOverStringAndBytes_acceptEmptyAndRefuseNull() throws Exception {
            var query = "@Query(\"SELECT tag_name AS name, tag_digest AS seal FROM tags\") Promise<Badge> badge();";

            assertThat(decode("", query, row("name", "", "seal", new byte[0])).isSuccess()).isTrue();
            assertFailureMentions(decode("", query, row("name", null, "seal", new byte[0])), "badge");
            assertFailureMentions(decode("", query, row("name", "", "seal", null)), "badge");
        }
    }

    @Nested
    class Lift {
        private static final String RECORD = rowRecord("Range", "Span span, Option<Span> other");

        private static final String QUERY = "@Query(\"SELECT * FROM spans\") Promise<Range> range();";

        @Test
        void rejectedStrictValue_namesTheField() throws Exception {
            assertRejected(decode(RECORD, QUERY, spans(2, 1, null, null)), "span", "span is reversed");
        }

        @Test
        void rejectedOptionalValue_namesTheField() throws Exception {
            assertRejected(decode(RECORD, QUERY, spans(1, 2, 4, 3)), "other", "span is reversed");
        }

        @Test
        void refusingColumnsFactory_failsTheDecode() throws Exception {
            var query = "@Query(\"SELECT seat_number AS value FROM bookings\") Promise<Solo> solo();";

            assertThat(text(decode("", query, row("value", 3)))).isEqualTo("Solo[value=3]");
            assertRowDecode(decode("", query, row("value", -1)), "solo");
        }
    }

    @Nested
    class Refused {
        @Test
        void returnedCompositeWithAPartOfAnUnsupportedType() throws Exception {
            refused("",
                    "@Query(\"SELECT 1 AS thread, 2 AS count\") Promise<Unsupported> broken();",
                    "Component 'thread'");
        }

        @Test
        void recordFieldCompositeWithAPartOfAnUnsupportedType() throws Exception {
            refused(rowRecord("Row", "Unsupported bad"),
                    "@Query(\"SELECT * FROM notes\") Promise<Row> row();",
                    "Component 'thread'");
        }

        @Test
        void nestedComposite() throws Exception {
            refused("", "@Query(\"SELECT 1 AS money, 2 AS count\") Promise<Nested> nested();", "Component 'money'");
        }

        @Test
        void missingColumnsFactory() throws Exception {
            refused("",
                    "@Query(\"SELECT seat_number AS value FROM bookings\") Promise<Bare> bare();",
                    "columns(int value)");
        }

        @Test
        void moreThanFifteenParts() throws Exception {
            refused("", "@Query(\"SELECT 1 AS p1\") Promise<Wide> wide();", "at most 15");
        }

        @Test
        void twoFieldsFillingOneColumn() throws Exception {
            refused(rowRecord("Row", "Money price, java.math.BigDecimal priceAmount"),
                    "@Query(\"SELECT * FROM offers\") Promise<Row> row();",
                    "price_amount");
        }

        @Test
        void primitiveArrayPart() throws Exception {
            refused("", "@Query(\"SELECT 1 AS codes\") Promise<Codes> codes();", "Component 'codes'");
        }

        @Test
        void arrayOfCompositePart() throws Exception {
            refused("", "@Query(\"SELECT 1 AS prices\") Promise<Prices> prices();", "Component 'prices'");
        }

        @Test
        void twoPartsOfAReturnedCompositeFillingOneColumn() throws Exception {
            refused("", "@Query(\"SELECT 1 AS a_b\") Promise<Twin> twin();", "value for column 'a_b'");
        }

        @Test
        void columnsRecordInvisibleToTheRepository() throws Exception {
            refused("", "@Query(\"SELECT 1 AS x\") Promise<Hidden> hidden();", "is not accessible");
        }

        @Test
        void columnsFactoryInvisibleToTheRepository() throws Exception {
            refused("", "@Query(\"SELECT 1 AS x\") Promise<Shy> shy();", "is not accessible");
        }

        // The per-column nullability rule applies to each part: an `Option` part cannot read a NOT NULL column.
        @Test
        void optionPartOnANotNullColumn() throws Exception {
            refused(rowRecord("Row", "Loose span"), "@Query(\"SELECT * FROM spans\") Promise<Row> row();", "span_low");
        }

        @Test
        void strictCompositeOnNullableColumns() throws Exception {
            refused(rowRecord("Row", "Money discount"),
                    "@Query(\"SELECT discount_amount, discount_currency FROM offers\") Promise<Row> row();",
                    "discount_amount");
        }
    }

    private static String wide() {
        var components = IntStream.range(1, 17).mapToObj(i -> "int p" + i).collect(Collectors.joining(", "));
        var names = IntStream.range(1, 17).mapToObj(i -> "p" + i).collect(Collectors.joining(", "));

        return CompositeValueMappingBindTest.composite("Wide", components, names);
    }

    private static Map<String, Object> row(Object... pairs) {
        var row = new HashMap<String, Object>();

        for (var i = 0; i < pairs.length; i += 2) {
            row.put((String) pairs[i], pairs[i + 1]);
        }

        return row;
    }

    private static Object decimal(String value) {
        return value == null
               ? null
               : new java.math.BigDecimal(value);
    }

    private static Map<String, Object> money(String amount, String currency) {
        return row("amount", decimal(amount), "currency", currency);
    }

    private static Map<String, Object> offer(String amount, String currency, String discount, String discountCurrency) {
        return row("id",
                   7L,
                   "price_amount",
                   decimal(amount),
                   "price_currency",
                   currency,
                   "discount_amount",
                   decimal(discount),
                   "discount_currency",
                   discountCurrency);
    }

    private static Map<String, Object> booking(Integer number, String label, Integer spare, String spareLabel) {
        return row("seat_number", number, "seat_label", label, "spare_number", spare, "spare_label", spareLabel);
    }

    private static Map<String, Object> spans(Integer low, Integer high, Integer otherLow, Integer otherHigh) {
        return row("span_low", low, "span_high", high, "other_low", otherLow, "other_high", otherHigh);
    }

    private static String text(Result<?> result) {
        var value = new AtomicReference<String>();

        result.onSuccess(success -> value.set(success.toString()))
              .onFailure(cause -> value.set("failure: " + cause.message()));

        return value.get();
    }

    private static Cause causeOf(Result<?> result) {
        var cause = new AtomicReference<Cause>();

        result.onFailure(cause::set).onSuccess(value -> cause.set(Causes.cause("decoded " + value)));

        return cause.get();
    }

    private static void assertRowDecode(Result<?> result, String column) {
        assertThat(causeOf(result)).isInstanceOfSatisfying(RowDecodeError.RowDecode.class,
                                                           decode -> assertThat(decode.column()).isEqualTo(column));
    }

    /// One component of a record row is rejected: the rejection is the decode failure's cause, not its message.
    private static void assertRejected(Result<?> result, String field, String rejection) {
        assertThat(causeOf(result).stream()).singleElement()
                                            .isInstanceOfSatisfying(RowDecodeError.RowDecode.class,
                                                                    decode -> assertRejected(decode, field, rejection));
    }

    private static void assertRejected(RowDecodeError.RowDecode decode, String field, String rejection) {
        assertThat(decode.column()).isEqualTo(field);
        assertThat(decode.cause().message()).contains(rejection);
        assertThat(decode.message()).doesNotContain(rejection);
    }

    private static void assertFailureMentions(Result<?> result, String fragment) {
        assertThat(result.isFailure()).as(text(result)).isTrue();
        assertThat(causeOf(result).message()).contains(fragment);
    }

    private static void assertPartial(Result<?> result, String field, String column) {
        assertThat(result.isFailure()).as(text(result)).isTrue();
        assertThat(causeOf(result).message()).contains("'" + field + "' is partly NULL").contains(column);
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
            import org.pragmatica.aether.resource.db.PgSql;
            import org.pragmatica.lang.Option;
            import org.pragmatica.lang.Promise;
            import java.util.List;
            import vo.*;

            @PgSql
            public interface OfferRepo {
                %s

                %s
            }
            """.formatted(records, method);
        var sources = Map.of("vo/Currency.java",
                             CompositeValueMappingBindTest.CURRENCY,
                             "vo/Money.java",
                             CompositeValueMappingBindTest.MONEY,
                             "vo/Seat.java",
                             CompositeValueMappingBindTest.SEAT,
                             "vo/Note.java",
                             CompositeValueMappingBindTest.NOTE,
                             "vo/Nested.java",
                             CompositeValueMappingBindTest.NESTED,
                             "vo/Unsupported.java",
                             CompositeValueMappingBindTest.UNSUPPORTED,
                             "vo/Tag.java",
                             TAG,
                             "vo/Span.java",
                             SPAN);
        var shapes = Map.of("vo/Label.java",
                            LABEL,
                            "vo/Seal.java",
                            SEAL,
                            "vo/Badge.java",
                            CompositeValueMappingBindTest.composite("Badge", "Label name, Seal seal", "name, seal"),
                            "vo/Codes.java",
                            CompositeValueMappingBindTest.composite("Codes", "int[] codes", "codes"),
                            "vo/Prices.java",
                            CompositeValueMappingBindTest.composite("Prices", "Money[] prices", "prices"),
                            "vo/Twin.java",
                            CompositeValueMappingBindTest.composite("Twin", "int aB, int a_b", "aB, a_b"),
                            "vo/Loose.java",
                            CompositeValueMappingBindTest.composite("Loose", "Option<Integer> low", "low"),
                            "vo/Hidden.java",
                            HIDDEN_COLUMNS,
                            "vo/Shy.java",
                            HIDDEN_FACTORY);
        var more = Map.of("vo/Solo.java",
                          SOLO,
                          "vo/Bare.java",
                          NO_FACTORY,
                          "vo/Wide.java",
                          wide(),
                          "test/OfferRepo.java",
                          repo);

        return compileAndCompileGenerated(Stream.of(sources, more, shapes)
                                                .flatMap(map -> map.entrySet()
                                                                   .stream())
                                                .map(entry -> new TestCompilationHelper.SourceEntry(entry.getKey(),
                                                                                                    entry.getValue()))
                                                .toList(),
                                          tempDir);
    }

    /// Compiles the repository, calls its only method against a connector that captures the row mapper, and applies the
    /// mapper to `columns`.
    private Result<?> decode(String records, String method, Map<String, Object> columns) throws Exception {
        var result = compile(records, method);

        assertThat(result.success()).as(result.diagnostics()).isTrue();
        try (var loader = new URLClassLoader(new URL[]{tempDir.resolve("classes").toUri().toURL()},
                                             getClass().getClassLoader())) {
            var captured = new AtomicReference<RowMapper<?>>();
            var db = (PgSqlConnector) Proxy.newProxyInstance(getClass().getClassLoader(),
                                                             new Class<?>[]{PgSqlConnector.class},
                                                             (_, called, args) -> capture(captured,
                                                                                          called.getName(),
                                                                                          args));
            var repo = loader.loadClass("test.OfferRepoFactory")
                             .getMethod("offerRepo", PgSqlConnector.class)
                             .invoke(null, db);
            var target = loader.loadClass("test.OfferRepo").getDeclaredMethods() [0];

            target.invoke(repo);

            return captured.get()
                           .map(accessor(columns));
        }
    }

    private static Object capture(AtomicReference<RowMapper<?>> captured, String name, Object[] args) {
        if (name.startsWith("query")) {
            captured.set((RowMapper<?>) args[1]);
        }

        return null;
    }

    private static RowMapper.RowAccessor accessor(Map<String, Object> columns) {
        return new RowMapper.RowAccessor() {
            @Override
            public Result<String> getString(String column) {
                return read(column, value -> (String) value, "");
            }

            @Override
            public Result<Integer> getInt(String column) {
                return getObject(column, Integer.class);
            }

            @Override
            public Result<Long> getLong(String column) {
                return getObject(column, Long.class);
            }

            @Override
            public Result<Double> getDouble(String column) {
                return getObject(column, Double.class);
            }

            @Override
            public Result<Boolean> getBoolean(String column) {
                return getObject(column, Boolean.class);
            }

            @Override
            public Result<byte[]> getBytes(String column) {
                return read(column, value -> (byte[]) value, new byte[0]);
            }

            @Override
            public <V> Result<V> getObject(String column, Class<V> type) {
                return columns.get(column) == null
                       ? Causes.cause(column + " is absent or NULL").result()
                       : Result.success(type.cast(columns.get(column)));
            }

            @Override
            public <V> Result<Option<V>> getOptional(String column, Class<V> type) {
                return columns.containsKey(column)
                       ? Result.success(Option.option(columns.get(column)).map(type::cast))
                       : Causes.cause(column + " is not a column").result();
            }

            private <V> Result<V> read(String column, Function<Object, V> cast, V whenNull) {
                if (!columns.containsKey(column)) {
                    return Causes.cause(column + " is not a column").result();
                }

                return Result.success(columns.get(column) == null
                                      ? whenNull
                                      : cast.apply(columns.get(column)));
            }
        };
    }
}
