// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.pg.codegen.processor;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import org.pragmatica.aether.pg.codegen.annotation.Jsonb;

import java.lang.annotation.ElementType;
import java.lang.annotation.Target;
import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/// #2392: `@Jsonb` on a record or enum makes the annotation processor emit a jOOQ `Converter` for it (`<Flat>JsonbConverter`,
/// with a nested `Json` for `json` columns) over a generated codec with fixed defaults, for the user's jOOQ `forcedType`.
/// A type the codec generator refuses fails the build naming the record and the component. The use-site markers keep
/// their behaviour, and a `@Jsonb` type is a document wherever it is a param or a record component. The live round trip
/// is `JsonbConverterJooqRoundTripTest`.
class JsonbConverterGenerationTest {
    @TempDir
    Path tempDir;

    static final String PROFILE_TYPES = """
        package test;

        import java.util.List;

        import org.pragmatica.aether.pg.codegen.annotation.Jsonb;
        import org.pragmatica.lang.Option;

        @Jsonb
        record Address(String city, String zip) { static Address address(String city, String zip) { return new Address(city, zip); } }

        @Jsonb
        record Profile(String name, Option<String> nick, List<Address> addresses, Address home) { static Profile profile(String name, Option<String> nick, List<Address> addresses, Address home) { return new Profile(name, nick, addresses, home); } }

        @Jsonb
        enum Level { LOW, HIGH }
        """;

    @Test
    void annotation_targetsTypesAndKeepsItsUseSiteTargets() {
        assertThat(Jsonb.class.getAnnotation(Target.class).value()).containsExactlyInAnyOrder(ElementType.METHOD,
                                                                                              ElementType.PARAMETER,
                                                                                              ElementType.RECORD_COMPONENT,
                                                                                              ElementType.TYPE);
    }

    @Test
    void markedRecord_generatesAJsonbConverter_andAJsonColumnConverter() throws Exception {
        var result = compileAll(PROFILE_TYPES, "test/Types.java");
        var converter = generated(result, "test.ProfileJsonbConverter");

        assertThat(converter).contains("Converter<org.jooq.JSONB, test.Profile>")
                             .contains("Converter<org.jooq.JSON, test.Profile>")
                             .contains("ProfileJsonbCodec.decode(")
                             .contains("ProfileJsonbCodec.encode(");
    }

    @Test
    void markedRecord_everyMarkedTypeGetsItsOwnConverter() throws Exception {
        var result = compileAll(PROFILE_TYPES, "test/Types.java");

        assertThat(generated(result, "test.AddressJsonbConverter")).contains("Converter<org.jooq.JSONB, test.Address>");
        assertThat(generated(result, "test.LevelJsonbConverter")).contains("Converter<org.jooq.JSONB, test.Level>");
    }

    /// Persistence is a durable contract: the converter reads and writes through the generated codec's fixed defaults and
    /// has no place to receive `JsonOptions`.
    @Test
    void converter_hasNoRuntimeJsonOptions() throws Exception {
        var converter = generated(compileAll(PROFILE_TYPES, "test/Types.java"), "test.ProfileJsonbConverter");

        assertThat(converter).doesNotContain("JsonOptions").doesNotContain("withOptions");
    }

    @Test
    void markedNestedRecord_isNamedByItsFlatName() throws Exception {
        var source = """
            package test;

            import org.pragmatica.aether.pg.codegen.annotation.Jsonb;

            public final class Outer {
                @Jsonb
                public record Inner(String name) { public static Inner inner(String name) { return new Inner(name); } }
            }
            """;

        var result = compileAll(source, "test/Outer.java");

        assertThat(generated(result, "test.Outer_InnerJsonbConverter")).contains("Converter<org.jooq.JSONB, test.Outer.Inner>");
    }

    @Test
    void useSiteMarkersOnly_generateNoConverter() throws Exception {
        var result = TestCompilationHelper.compileWithProcessor(JsonbMappingTest.DOC_REPO, "test/DocRepo.java", tempDir);

        assertThat(result.success()).as(result.diagnostics()).isTrue();
        assertThat(result.generatedSource("test.ProfileJsonbConverter")).as("a use-site marker adds no converter").isNull();
        assertThat(result.generatedSource("test.DocRepoFactory")).isNotNull();
    }

    /// The failing input: `java.io.File` has no codec, so `Upload` cannot be stored as a document.
    @Test
    void unsupportedComponent_failsTheBuild_namingTheRecordAndTheComponent() throws Exception {
        var source = """
            package test;

            import org.pragmatica.aether.pg.codegen.annotation.Jsonb;

            @Jsonb
            record Upload(String name, java.io.File attachment) { static Upload upload(String name, java.io.File attachment) { return new Upload(name, attachment); } }
            """;

        var result = TestCompilationHelper.compileWithProcessor(source, "test/Upload.java", tempDir);

        assertThat(result.success()).isFalse();
        assertThat(result.diagnostics()).contains("@Jsonb type 'test.Upload'").contains("component attachment");
    }

    @Test
    void unsupportedNestedComponent_failsTheBuild_namingTheRecordAndTheComponentPath() throws Exception {
        var source = """
            package test;

            import org.pragmatica.aether.pg.codegen.annotation.Jsonb;

            record Upload(String name, java.io.File attachment) { static Upload upload(String name, java.io.File attachment) { return new Upload(name, attachment); } }

            @Jsonb
            record Message(long id, Upload upload) { static Message message(long id, Upload upload) { return new Message(id, upload); } }
            """;

        var result = TestCompilationHelper.compileWithProcessor(source, "test/Message.java", tempDir);

        assertThat(result.success()).isFalse();
        assertThat(result.diagnostics()).contains("@Jsonb type 'test.Message'").contains("component upload").contains("component attachment");
    }

    /// A generic record is not a document type: the codec generator refuses it, and the build fails naming the record
    /// and the reason, as for any other type it cannot encode, instead of emitting a converter with a free type variable.
    @Test
    void genericRecord_failsTheBuild_namingTheRecordAndTheReason() throws Exception {
        var source = """
            package test;

            import java.util.List;

            import org.pragmatica.aether.pg.codegen.annotation.Jsonb;

            @Jsonb
            record Page<T>(List<T> items) { static <T> Page<T> page(List<T> items) { return new Page<>(items); } }
            """;

        var result = TestCompilationHelper.compileWithProcessor(source, "test/Page.java", tempDir);

        assertThat(result.success()).isFalse();
        assertThat(result.diagnostics()).contains("@Jsonb type 'test.Page'").contains("generic record");
        assertThat(result.generatedSource("test.PageJsonbConverter")).as("no converter for a refused type").isNull();
    }

    /// `profile @> :probe` is an operand the schema cannot pair with a column: it needs a marker, and the type carries it.
    @Test
    void markedType_isADocumentAsAParam_withoutAUseSiteMarker() throws Exception {
        var generated = factory(PARAM_REPO);

        assertThat(generated).contains("org.pragmatica.aether.resource.db.JsonText.jsonText(PROBE_JSON, probe)").doesNotContain("probe.name()");
    }

    /// `profile -> 'home'` has an output the schema does not know as json: its component needs a marker, and the type carries it.
    @Test
    void markedType_isADocumentAsAComponent_withoutAUseSiteMarker() throws Exception {
        var generated = factory(COMPONENT_REPO);

        assertThat(generated).contains("row.getOptional(\"home\", org.pragmatica.aether.resource.db.JsonText.class)")
                             .contains("HOME_JSON");
    }

    private static final String PARAM_REPO = """
        package test;

        import java.util.List;

        import org.pragmatica.aether.pg.codegen.annotation.Jsonb;
        import org.pragmatica.aether.pg.codegen.annotation.Query;
        import org.pragmatica.aether.resource.db.PgSql;
        import org.pragmatica.lang.Promise;

        @Jsonb
        record Probe(String name) { static Probe probe(String name) { return new Probe(name); } }

        @PgSql
        public interface ProbeRepo {
            @Query("SELECT id FROM documents WHERE profile @> :probe ORDER BY id")
            Promise<List<Long>> containing(Probe probe);
        }
        """;

    private static final String COMPONENT_REPO = """
        package test;

        import java.util.List;

        import org.pragmatica.aether.pg.codegen.annotation.Jsonb;
        import org.pragmatica.aether.pg.codegen.annotation.Query;
        import org.pragmatica.aether.resource.db.PgSql;
        import org.pragmatica.lang.Option;
        import org.pragmatica.lang.Promise;

        @Jsonb
        record Home(String city, String zip) { static Home home(String city, String zip) { return new Home(city, zip); } }

        record HomeRow(long id, Option<Home> home) { static HomeRow homeRow(long id, Option<Home> home) { return new HomeRow(id, home); } }

        @PgSql
        public interface HomeRepo {
            @Query("SELECT id, profile -> 'home' AS home FROM documents ORDER BY id")
            Promise<List<HomeRow>> homes();
        }
        """;

    private String factory(String source) throws Exception {
        var interfaceName = source.contains("ProbeRepo") ? "ProbeRepo" : "HomeRepo";
        var result = TestCompilationHelper.compileAndCompileGenerated(source, "test/" + interfaceName + ".java", tempDir);

        return generated(result, "test." + interfaceName + "Factory");
    }

    private TestCompilationHelper.CompilationResult compileAll(String source, String fileName) throws Exception {
        return TestCompilationHelper.compileAndCompileGenerated(List.of(new TestCompilationHelper.SourceEntry(fileName, source)), tempDir);
    }

    private static String generated(TestCompilationHelper.CompilationResult result, String qualifiedName) throws Exception {
        assertThat(result.success()).as(result.diagnostics()).isTrue();

        var source = result.generatedSource(qualifiedName);

        assertThat(source).as(qualifiedName).isNotNull();

        return source;
    }
}
