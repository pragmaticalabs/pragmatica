// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.pg.codegen.processor;

import org.jooq.JSON;
import org.jooq.JSONB;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Path;
import java.util.List;
import java.util.function.Function;

import static org.assertj.core.api.Assertions.assertThat;

/// #2392: the generated `<Type>JsonbConverter` (the `jsonb` column) and its nested `Json` (the `json` column), compiled
/// in process, loaded and driven without a database. Each direction is pinned on its own, so a break in one cannot hide
/// behind the other: `to` must produce the expected document text, `from` must turn a literal document text into the
/// expected value, and null maps to null both ways. The round trip alone would pass a pair of mutually cancelling
/// breaks. The live-PostgreSQL round trip is `JsonbConverterJooqRoundTripTest`; this test needs no Docker.
class JsonbConverterCodecTest {
    private static final String ANN_DOCUMENT = "{\"name\":\"Ann\",\"nick\":\"annie\",\"addresses\":[{\"city\":\"Kyiv\",\"zip\":\"01001\"},{\"city\":\"Lviv\",\"zip\":\"79000\"}],\"home\":{\"city\":\"Kyiv\",\"zip\":\"01001\"}}";

    // An absent Option is written as null: the codec's fixed default, NullInclusion.INCLUDE.
    private static final String BOB_DOCUMENT = "{\"name\":\"Bob\",\"nick\":null,\"addresses\":[],\"home\":{\"city\":\"Odesa\",\"zip\":\"65000\"}}";

    private static final String LEVEL_DOCUMENT = "\"HIGH\"";

    private static final String SCENARIO = """
        package test;

        import java.util.List;

        import org.pragmatica.lang.Option;

        public final class Scenario {
            static final Address KYIV = Address.address("Kyiv", "01001");

            public static Object ann() {
                return Profile.profile("Ann", Option.some("annie"), List.of(KYIV, Address.address("Lviv", "79000")), KYIV);
            }

            public static Object bob() {
                return Profile.profile("Bob", Option.none(), List.of(), Address.address("Odesa", "65000"));
            }

            public static Object unicode() {
                return Profile.profile("Іван 😀", Option.some("ваня"), List.of(Address.address("Київ", "01001")), Address.address("Львів", "79000"));
            }

            public static Object high() {
                return Level.HIGH;
            }
        }
        """;

    @TempDir
    static Path tempDir;

    private static ClassLoader loader;

    /// One converter flavour: the `jsonb` converter or the nested `json` one, with how to wrap a document text into its column value.
    record Column(String suffix, Function<String, Object> wrap, Function<Object, String> unwrap) {}

    private static final Column JSONB_COLUMN = new Column("", JSONB::valueOf, column -> ((JSONB) column).data());

    private static final Column JSON_COLUMN = new Column("$Json", JSON::valueOf, column -> ((JSON) column).data());

    @BeforeAll
    static void compileAndLoad() throws Exception {
        var result = TestCompilationHelper.compileAndCompileGenerated(List.of(new TestCompilationHelper.SourceEntry("test/Types.java",
                                                                                                                    JsonbConverterGenerationTest.PROFILE_TYPES),
                                                                              new TestCompilationHelper.SourceEntry("test/Scenario.java",
                                                                                                                    SCENARIO)),
                                                                      tempDir);

        assertThat(result.success()).as(result.diagnostics()).isTrue();

        loader = new URLClassLoader(new URL[]{tempDir.resolve("classes").toUri().toURL()}, JsonbConverterCodecTest.class.getClassLoader());
    }

    @Test
    void jsonb_encode_writesTheExpectedDocument() throws Exception {
        assertEncode(JSONB_COLUMN);
    }

    @Test
    void json_encode_writesTheExpectedDocument() throws Exception {
        assertEncode(JSON_COLUMN);
    }

    @Test
    void jsonb_decode_readsTheExpectedValue() throws Exception {
        assertDecode(JSONB_COLUMN);
    }

    @Test
    void json_decode_readsTheExpectedValue() throws Exception {
        assertDecode(JSON_COLUMN);
    }

    @Test
    void jsonb_roundTrip_returnsTheValue_andTheDocument() throws Exception {
        assertRoundTrip(JSONB_COLUMN);
    }

    @Test
    void json_roundTrip_returnsTheValue_andTheDocument() throws Exception {
        assertRoundTrip(JSON_COLUMN);
    }

    @Test
    void jsonb_null_mapsToNull_inBothDirections() throws Exception {
        assertNulls(JSONB_COLUMN);
    }

    @Test
    void json_null_mapsToNull_inBothDirections() throws Exception {
        assertNulls(JSON_COLUMN);
    }

    private static void assertEncode(Column column) throws Exception {
        assertThat(column.unwrap().apply(to(column, "Profile", fixture("ann")))).isEqualTo(ANN_DOCUMENT);
        assertThat(column.unwrap().apply(to(column, "Profile", fixture("bob")))).isEqualTo(BOB_DOCUMENT);
        assertThat(column.unwrap().apply(to(column, "Level", fixture("high")))).isEqualTo(LEVEL_DOCUMENT);
    }

    private static void assertDecode(Column column) throws Exception {
        assertThat(from(column, "Profile", column.wrap().apply(ANN_DOCUMENT))).isEqualTo(fixture("ann"));
        assertThat(from(column, "Profile", column.wrap().apply(BOB_DOCUMENT))).isEqualTo(fixture("bob"));
        assertThat(from(column, "Level", column.wrap().apply(LEVEL_DOCUMENT))).isEqualTo(fixture("high"));
    }

    private static void assertRoundTrip(Column column) throws Exception {
        for (var name : List.of("ann", "bob", "unicode")) {
            var value = fixture(name);

            assertThat(from(column, "Profile", to(column, "Profile", value))).as(name).isEqualTo(value);
        }

        assertThat(from(column, "Level", to(column, "Level", fixture("high")))).isEqualTo(fixture("high"));
        assertThat(column.unwrap().apply(to(column, "Profile", from(column, "Profile", column.wrap().apply(ANN_DOCUMENT))))).isEqualTo(ANN_DOCUMENT);
    }

    private static void assertNulls(Column column) throws Exception {
        for (var type : List.of("Profile", "Level")) {
            assertThat(to(column, type, null)).as("to(null) of " + type).isNull();
            assertThat(from(column, type, null)).as("from(null) of " + type).isNull();
        }
    }

    private static Object to(Column column, String type, Object user) throws Exception {
        var converter = converter(column, type);

        return converter.getClass().getMethod("to", loader.loadClass("test." + type)).invoke(converter, user);
    }

    private static Object from(Column column, String type, Object database) throws Exception {
        var converter = converter(column, type);
        var columnType = column.suffix().isEmpty() ? JSONB.class : JSON.class;

        return converter.getClass().getMethod("from", columnType).invoke(converter, database);
    }

    private static Object converter(Column column, String type) throws Exception {
        return loader.loadClass("test." + type + "JsonbConverter" + column.suffix()).getDeclaredConstructor().newInstance();
    }

    private static Object fixture(String name) throws Exception {
        return loader.loadClass("test.Scenario").getMethod(name).invoke(null);
    }
}
