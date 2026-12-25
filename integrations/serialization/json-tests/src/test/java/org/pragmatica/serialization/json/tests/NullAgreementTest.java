package org.pragmatica.serialization.json.tests;

import com.fasterxml.jackson.annotation.JsonSetter;
import com.fasterxml.jackson.annotation.Nulls;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.pragmatica.http.JsonCodec;
import org.pragmatica.http.routing.JsonCodecAdapter;
import org.pragmatica.json.JsonMapper;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Patch;
import org.pragmatica.lang.type.TypeToken;
import org.pragmatica.serialization.json.Json;
import org.pragmatica.serialization.json.tests.ValueObjectFixtures.Count;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/// #4613: a route request gets one verdict from the generated codec and the Jackson request reader. An explicit `null`
/// and a missing member are accepted only by an `Option` component; every other component refuses both, naming the
/// field. A `null` list element, map value or whole document is refused.
class NullAgreementTest {
    private static final JsonCodec REQUEST_READER = JsonCodecAdapter.forMapper(JsonMapper.valueObjectJsonMapper());

    record Inner(String name) {}

    @Json
    record Shape(String text,
                 Count count,
                 Inner inner,
                 Option<String> maybe,
                 List<String> list,
                 Set<String> set,
                 Map<String, String> map,
                 Integer boxed,
                 long number) {}

    @Json
    record Elements(List<String> list,
                    Set<String> set,
                    Map<String, String> map,
                    List<List<String>> nested,
                    Map<String, List<String>> grouped,
                    List<Option<String>> maybes,
                    Map<String, Option<String>> maybeByKey) {}

    record Lenient(Option<Integer> maybeInt) {}

    record Annotated(@JsonSetter(nulls = Nulls.AS_EMPTY) List<String> list) {}

    enum Level {
        LOW,
        HIGH
    }

    @Json
    record Scalars(Option<Integer> maybeInt,
                   Option<Long> maybeLong,
                   Option<Double> maybeDouble,
                   Option<Boolean> maybeFlag,
                   Option<BigDecimal> maybeAmount,
                   Option<Instant> maybeAt,
                   Option<LocalDate> maybeDay,
                   Option<UUID> maybeId,
                   Option<Level> maybeLevel,
                   Option<Count> maybeCount,
                   Option<List<Integer>> maybeInts,
                   Option<List<Integer>> wholeList,
                   Option<Map<String, Integer>> wholeMap,
                   Option<Inner> maybeInner,
                   List<Option<Integer>> eachMaybe,
                   Patch<Integer> patchInt,
                   Patch<Count> patchCount,
                   Integer boxed,
                   Count count,
                   List<Integer> ints,
                   Map<String, Integer> byKey,
                   Option<String> text,
                   Patch<String> patchText) {}

    enum Member {
        PRESENT,
        NULL,
        MISSING
    }

    private static final Map<String, String> VALUES = values();

    private static Map<String, String> values() {
        var values = new LinkedHashMap<String, String>();

        values.put("text", "\"a\"");
        values.put("count", "1");
        values.put("inner", "{\"name\":\"n\"}");
        values.put("maybe", "\"m\"");
        values.put("list", "[\"l\"]");
        values.put("set", "[\"s\"]");
        values.put("map", "{\"k\":\"v\"}");
        values.put("boxed", "2");
        values.put("number", "3");

        return values;
    }

    private static final Map<String, String> TYPES = Map.of("text", "String",
                                                            "count", "Count",
                                                            "inner", "Inner",
                                                            "list", "List",
                                                            "set", "Set",
                                                            "map", "Map",
                                                            "boxed", "Integer",
                                                            "number", "long");

    static Stream<Arguments> rows() {
        return VALUES.keySet()
                     .stream()
                     .flatMap(field -> Stream.of(Member.values())
                                             .map(member -> Arguments.of(field, member)));
    }

    private static byte[] document(String field, Member member) {
        return VALUES.entrySet()
                     .stream()
                     .filter(entry -> member != Member.MISSING || !entry.getKey().equals(field))
                     .map(entry -> "\"" + entry.getKey() + "\":" + (member == Member.NULL && entry.getKey().equals(field)
                                                                    ? "null"
                                                                    : entry.getValue()))
                     .collect(Collectors.joining(",", "{", "}"))
                     .getBytes(StandardCharsets.UTF_8);
    }

    @ParameterizedTest(name = "{0} {1}")
    @MethodSource("rows")
    void bothReaders_giveOneVerdict(String field, Member member) {
        var document = document(field, member);
        var accepted = member == Member.PRESENT || field.equals("maybe");
        var generated = NullAgreementTest_ShapeJson.decode(document);
        var jackson = REQUEST_READER.deserialize(document, new TypeToken<Shape>() {});

        assertEquals(accepted, generated.isSuccess(), "generated: " + generated);
        assertEquals(accepted, jackson.isSuccess(), "jackson: " + jackson);

        if (accepted) {
            assertEquals(generated.unwrap(), jackson.unwrap());
        } else {
            jackson.onFailure(cause -> assertNames(field, cause));
        }
    }

    private static final Map<String, String> ELEMENT_VALUES = elementValues();

    private static Map<String, String> elementValues() {
        var values = new LinkedHashMap<String, String>();

        values.put("list", "[\"a\"]");
        values.put("set", "[\"a\"]");
        values.put("map", "{\"k\":\"v\"}");
        values.put("nested", "[[\"a\"]]");
        values.put("grouped", "{\"k\":[\"a\"]}");
        values.put("maybes", "[\"a\"]");
        values.put("maybeByKey", "{\"k\":\"v\"}");

        return values;
    }

    static Stream<Arguments> elementRows() {
        return Stream.of(Arguments.of("list", "[\"a\",null]", false),
                         Arguments.of("list", "[\"\"]", true),
                         Arguments.of("list", "[]", true),
                         Arguments.of("set", "[\"a\",null]", false),
                         Arguments.of("map", "{\"k\":null}", false),
                         Arguments.of("map", "{\"k\":\"\"}", true),
                         Arguments.of("map", "{}", true),
                         Arguments.of("nested", "[[\"a\",null]]", false),
                         Arguments.of("nested", "[null]", false),
                         Arguments.of("grouped", "{\"k\":[null]}", false),
                         Arguments.of("maybes", "[null,\"a\"]", true),
                         Arguments.of("maybeByKey", "{\"k\":null}", true));
    }

    @ParameterizedTest(name = "{0} {1} accepted={2}")
    @MethodSource("elementRows")
    void bothReaders_giveOneVerdict_onElements(String field, String value, boolean accepted) {
        var values = new LinkedHashMap<>(ELEMENT_VALUES);

        values.put(field, value);

        var document = object(values);
        var generated = NullAgreementTest_ElementsJson.decode(document);
        var jackson = REQUEST_READER.deserialize(document, new TypeToken<Elements>() {});

        assertEquals(accepted, generated.isSuccess(), "generated: " + generated);
        assertEquals(accepted, jackson.isSuccess(), "jackson: " + jackson);

        if (accepted) {
            assertEquals(generated.unwrap(), jackson.unwrap());
        } else {
            jackson.onFailure(cause -> assertMentions(cause, "[\"" + field + "\"]"));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"null", " null "})
    void bothReaders_refuseANullDocument(String text) {
        var document = text.getBytes(StandardCharsets.UTF_8);
        var generated = NullAgreementTest_ShapeJson.decode(document);
        var jackson = REQUEST_READER.deserialize(document, new TypeToken<Shape>() {});

        assertTrue(generated.isFailure(), "generated: " + generated);
        assertTrue(jackson.isFailure(), "jackson: " + jackson);
        jackson.onFailure(cause -> assertMentions(cause, "expected Shape"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"null", "[null]", "[\"a\",null]"})
    void requestReader_refusesNull_inATopLevelListBody(String text) {
        var jackson = REQUEST_READER.deserialize(text.getBytes(StandardCharsets.UTF_8), new TypeToken<List<String>>() {});

        assertTrue(jackson.isFailure(), "jackson: " + jackson);
    }

    @Test
    void requestReader_keepsAComponentsOwnNullHandling() {
        var jackson = REQUEST_READER.deserialize("{\"list\":null}".getBytes(StandardCharsets.UTF_8),
                                                 new TypeToken<Annotated>() {});

        assertEquals(new Annotated(List.of()), jackson.unwrap());
    }

    private static final Map<String, String> SCALAR_VALUES = scalarValues();

    private static Map<String, String> scalarValues() {
        var values = new LinkedHashMap<String, String>();

        values.put("maybeInt", "1");
        values.put("maybeLong", "1");
        values.put("maybeDouble", "1.5");
        values.put("maybeFlag", "true");
        values.put("maybeAmount", "1.5");
        values.put("maybeAt", "\"2026-01-01T00:00:00Z\"");
        values.put("maybeDay", "\"2026-01-01\"");
        values.put("maybeId", "\"00000000-0000-0001-0000-000000000001\"");
        values.put("maybeLevel", "\"LOW\"");
        values.put("maybeCount", "1");
        values.put("maybeInts", "[1]");
        values.put("wholeList", "[1]");
        values.put("wholeMap", "{\"k\":1}");
        values.put("maybeInner", "{\"name\":\"n\"}");
        values.put("eachMaybe", "[1]");
        values.put("patchInt", "1");
        values.put("patchCount", "1");
        values.put("boxed", "1");
        values.put("count", "1");
        values.put("ints", "[1]");
        values.put("byKey", "{\"k\":1}");
        values.put("text", "\"t\"");
        values.put("patchText", "\"p\"");

        return values;
    }

    /// A non-text value sent as text that stands for no value: empty, blank and the word `null`.
    static Stream<Arguments> emptyTextRows() {
        return SCALAR_VALUES.keySet()
                            .stream()
                            .filter(field -> !field.equals("text") && !field.equals("patchText"))
                            .flatMap(field -> Stream.of("", " ", "null")
                                                    .map(text -> Arguments.of(field, sentAsText(field, text))));
    }

    private static String sentAsText(String field, String text) {
        var quoted = "\"" + text + "\"";

        return switch (field) {
            case "maybeInts", "eachMaybe", "ints" -> "[" + quoted + "]";
            case "byKey" -> "{\"k\":" + quoted + "}";
            default -> quoted;
        };
    }

    @ParameterizedTest(name = "{0} {1}")
    @MethodSource("emptyTextRows")
    void bothReaders_refuseEmptyText_forANonTextValue(String field, String value) {
        var values = new LinkedHashMap<>(SCALAR_VALUES);

        values.put(field, value);

        var document = object(values);
        var generated = NullAgreementTest_ScalarsJson.decode(document);
        var jackson = REQUEST_READER.deserialize(document, new TypeToken<Scalars>() {});

        assertTrue(generated.isFailure(), "generated: " + generated);
        assertTrue(jackson.isFailure(), "jackson: " + jackson);
        jackson.onFailure(cause -> assertMentions(cause, "[\"" + field + "\"]"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"", " ", "null"})
    void bothReaders_keepEmptyText_asATextValue(String text) {
        var values = new LinkedHashMap<>(SCALAR_VALUES);

        values.put("text", "\"" + text + "\"");
        values.put("patchText", "\"" + text + "\"");

        var document = object(values);
        var generated = NullAgreementTest_ScalarsJson.decode(document);
        var jackson = REQUEST_READER.deserialize(document, new TypeToken<Scalars>() {});

        assertEquals(Option.some(text), jackson.unwrap().text());
        assertEquals(Patch.value(text), jackson.unwrap().patchText());
        assertEquals(generated.unwrap(), jackson.unwrap());
    }

    @Test
    void requestReader_refusesANullElement_inAnArray() {
        var jackson = REQUEST_READER.deserialize("[{\"name\":\"a\"},null]".getBytes(StandardCharsets.UTF_8),
                                                 new TypeToken<Inner[]>() {});

        assertTrue(jackson.isFailure(), "jackson: " + jackson);
        jackson.onFailure(cause -> assertMentions(cause, "expected Inner[]"));
    }

    @Test
    void generalReader_stillReadsEmptyText_asNoValue() {
        var general = JsonCodecAdapter.forMapper(JsonMapper.defaultJsonMapper());
        var read = general.deserialize("{\"maybeInt\":\"\"}".getBytes(StandardCharsets.UTF_8), new TypeToken<Lenient>() {});

        assertEquals(Option.some(null), read.unwrap().maybeInt());
    }

    private static byte[] object(Map<String, String> values) {
        return values.entrySet()
                     .stream()
                     .map(entry -> "\"" + entry.getKey() + "\":" + entry.getValue())
                     .collect(Collectors.joining(",", "{", "}"))
                     .getBytes(StandardCharsets.UTF_8);
    }

    private static void assertMentions(Cause cause, String text) {
        assertTrue(cause.message().contains(text), cause.message());
    }

    private static void assertNames(String field, Cause cause) {
        assertTrue(cause.message().contains("[\"" + field + "\"]"), cause.message());
        assertTrue(cause.message().contains("expected " + TYPES.get(field)), cause.message());
    }
}
