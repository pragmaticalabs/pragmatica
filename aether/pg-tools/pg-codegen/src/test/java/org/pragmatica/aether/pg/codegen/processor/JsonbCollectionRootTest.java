package org.pragmatica.aether.pg.codegen.processor;

import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import org.pragmatica.serialization.json.JsonTypeCodec;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// #3969: `List` and `Map<String, V>` are document roots, in all three positions, each with a codec keyed by the
/// full generic type; every other root stays a compile error naming why.
class JsonbCollectionRootTest {
    @TempDir
    static Path tempDir;

    private static Class<?> factory;

    @BeforeAll
    static void compileRepo() throws Exception {
        var result = TestCompilationHelper.compileAndCompileGenerated(CollectionFixtures.MARKED, "test/BagRepo.java", tempDir);

        assertThat(result.success()).as(result.diagnostics()).isTrue();

        var loader = new URLClassLoader(new URL[]{tempDir.resolve("classes").toUri().toURL()},
                                        JsonbCollectionRootTest.class.getClassLoader());
        factory = loader.loadClass("test.BagRepoFactory");
    }

    @Test
    void listsOfDifferentElements_getDistinctCodecs() throws Exception {
        assertThat(codec("LIST_OF_STRING_JSON")).isNotSameAs(codec("LIST_OF_INTEGER_JSON"));
        assertRoundTrip("LIST_OF_STRING_JSON", List.of("a", "b"), "[\"a\",\"b\"]");
        assertRoundTrip("LIST_OF_INTEGER_JSON", List.of(1, 2), "[1,2]");
        assertRoundTrip("LIST_OF_LONG_JSON", List.of(5_000_000_000L), "[5000000000]");
        assertRoundTrip("LIST_OF_BOOLEAN_JSON", List.of(true, false), "[true,false]");
        assertThat(new String(codec("LIST_OF_COLOR_JSON").encode(codec("LIST_OF_COLOR_JSON").decode("[\"RED\"]").unwrap()),
                              StandardCharsets.UTF_8)).isEqualTo("[\"RED\"]");
    }

    @Test
    void mapsAndNestedContainers_roundTripFromEveryPosition() throws Exception {
        assertRoundTrip("MAP_OF_STRING_AND_STRING_JSON", Map.of("k", "v"), "{\"k\":\"v\"}");
        assertRoundTrip("LIST_OF_LIST_OF_STRING_JSON", List.of(List.of("a"), List.of()), "[[\"a\"],[]]");
        assertThat(codec("LIST_OF_TAG_JSON").decode("[{\"name\":\"x\"}]").map(Object::toString).unwrap()).isEqualTo("[Tag[name=x]]");
        assertThat(codec("MAP_OF_STRING_AND_LIST_OF_TAG_JSON").decode("{\"g\":[{\"name\":\"x\"}]}")
                                                             .map(Object::toString)
                                                             .unwrap()).isEqualTo("{g=[Tag[name=x]]}");
    }

    @Test
    void emptyContainers_areWrittenAsEmptyDocuments() throws Exception {
        assertRoundTrip("LIST_OF_STRING_JSON", List.of(), "[]");
        assertRoundTrip("MAP_OF_STRING_AND_STRING_JSON", Map.of(), "{}");
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
        LIST_OF_STRING_JSON           | ["a",null]
        LIST_OF_INTEGER_JSON          | [1,null]
        LIST_OF_STRING_JSON           | null
        MAP_OF_STRING_AND_STRING_JSON | {"k":null}
        MAP_OF_STRING_AND_STRING_JSON | null
        LIST_OF_LIST_OF_STRING_JSON   | [["a",null]]
        """)
    void nullElementOrNullDocument_failsTheDecode(String field, String document) throws Exception {
        assertThat(codec(field).decode(document).isFailure()).as(document).isTrue();
    }

    @Test
    @SuppressWarnings("unchecked")
    void decodedContainers_areImmutable_atEveryDepth() throws Exception {
        var list = (List<Object>) codec("LIST_OF_LIST_OF_STRING_JSON").decode("[[\"a\"]]").unwrap();
        var map = (Map<Object, Object>) codec("MAP_OF_STRING_AND_STRING_JSON").decode("{\"k\":\"v\"}").unwrap();

        assertThatThrownBy(() -> list.add(List.of())).isInstanceOf(UnsupportedOperationException.class);
        assertThatThrownBy(() -> ((List<Object>) list.getFirst()).add("b")).isInstanceOf(UnsupportedOperationException.class);
        assertThatThrownBy(() -> map.put("x", "y")).isInstanceOf(UnsupportedOperationException.class);
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
        java.util.Set<String>                  | is not a record, enum, List or Map with String keys
        java.util.Map<Integer, String>         | is not a record, enum, List or Map with String keys
        java.util.List                         | needs one concrete type argument
        java.util.List<?>                      | needs one concrete type argument
        java.util.Map<String, ?>               | unsupported type kind WILDCARD
        Box<String>                            | generic record
        java.util.List<Box<String>>            | generic record
        String                                 | is not a record, enum, List or Map with String keys
        """)
    void unsupportedRoot_isRefusedAtCompileTime_withReason(String type, String reason, @TempDir Path dir) throws Exception {
        var source = """
            package refused;

            import org.pragmatica.aether.pg.codegen.annotation.Jsonb;
            import org.pragmatica.aether.pg.codegen.annotation.Query;
            import org.pragmatica.aether.resource.db.PgSql;
            import org.pragmatica.lang.Promise;

            record Box<T>(T value) {}

            @PgSql
            public interface Refused {
                @Query("SELECT count(*) AS count FROM loose_docs WHERE doc = :doc")
                Promise<Long> count(@Jsonb %s doc);
            }
            """.formatted(type);
        var result = TestCompilationHelper.compileWithProcessor(source, "refused/Refused.java", dir);

        assertThat(result.success()).as(type).isFalse();
        assertThat(result.diagnostics()).contains("@Jsonb target 'doc'", reason, "ValueMapping<", "valueMapping()");
    }

    private static void assertRoundTrip(String field, Object value, String document) throws Exception {
        var codec = codec(field);

        assertThat(new String(codec.encode(value), StandardCharsets.UTF_8)).isEqualTo(document);
        assertThat(codec.decode(document).unwrap()).isEqualTo(value);
    }

    @SuppressWarnings("unchecked")
    private static JsonTypeCodec<Object> codec(String name) throws Exception {
        var field = factory.getDeclaredField(name);

        field.setAccessible(true);

        return (JsonTypeCodec<Object>) field.get(null);
    }
}
