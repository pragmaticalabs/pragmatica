package org.pragmatica.serialization.json.tests;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.pragmatica.json.JsonMapper;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Option;
import org.pragmatica.serialization.json.Json;
import org.pragmatica.serialization.json.tests.ValueObjectFixtures.Count;

import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/// #4613: an explicit `null` and a missing member get the same verdict from the generated codec and the Jackson
/// mapper. Only an `Option` component accepts either; every other component refuses both, naming the field.
class NullAgreementTest {
    private static final JsonMapper MAPPER = JsonMapper.valueObjectJsonMapper();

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
        var jackson = MAPPER.readBytes(document, Shape.class);

        assertEquals(accepted, generated.isSuccess(), "generated: " + generated);
        assertEquals(accepted, jackson.isSuccess(), "jackson: " + jackson);

        if (accepted) {
            assertEquals(generated.unwrap(), jackson.unwrap());
        } else {
            jackson.onFailure(cause -> assertNames(field, cause));
        }
    }

    private static void assertNames(String field, Cause cause) {
        assertTrue(cause.message().contains("[\"" + field + "\"]"), cause.message());
        assertTrue(cause.message().contains("expected " + TYPES.get(field)), cause.message());
    }
}
