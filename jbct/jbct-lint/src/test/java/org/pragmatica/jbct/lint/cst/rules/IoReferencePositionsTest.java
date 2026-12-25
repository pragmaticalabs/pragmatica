package org.pragmatica.jbct.lint.cst.rules;

import java.util.List;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/// JBCT-IO-01 (#2527): a name bound by a listed import, or written fully qualified, is judged wherever the grammar
/// lets it stand. One fixture per syntax position; line 3 of each source holds exactly one reference.
///
/// Positions that are excluded on purpose, pinned by [#excludedPositions_areClean]: import and package declarations,
/// comments, string and text-block content, a member name after `.` or `::`, and a name the file declares itself. A
/// module declaration has no package, so its file is not judged. Names of on-demand imports are judged at the import.
class IoReferencePositionsTest {
    private static final String RULE_ID = "JBCT-IO-01";
    private static final String SOURCE = """
        package com.acme.checkout;
        %s
        %s
        """;

    private static List<Integer> lines(String imports, String code) {
        return IoFixtures.lines(RULE_ID, IoFixtures.rooted("com.acme"), SOURCE.formatted(imports, code));
    }

    private static Arguments at(String position, String imports, String code) {
        return Arguments.of(position, imports, code);
    }

    static Stream<Arguments> positions() {
        var file = "import java.io.File;";
        var property = "import com.fasterxml.jackson.annotation.JsonProperty;";
        var entity = "import jakarta.persistence.Entity;";
        var io = "import java.io.IOException;";
        var copy = "import java.nio.file.StandardCopyOption;";
        var files = "import java.nio.file.Files;";

        return Stream.of(at("annotation on a type", entity, "@Entity class Row {}"),
                         at("annotation on a component", property, "record Row(@JsonProperty(\"id\") String id) {}"),
                         at("annotation on a method", property, "class A { @JsonProperty void f() {} }"),
                         at("annotation on a parameter", property, "class A { void f(@JsonProperty String s) {} }"),
                         at("annotation as type use", property, "class A { java.util.List<@JsonProperty String> f; }"),
                         at("qualified annotation", "", "@jakarta.persistence.Entity class Row {}"),
                         at("constant in an annotation argument", copy, "@Opt(StandardCopyOption.ATOMIC_MOVE) class A {}"),
                         at("class literal in an annotation argument", io, "@Throws(IOException.class) class A {}"),
                         at("extends", file, "class A extends File {}"),
                         at("implements", "import java.io.Serializable;", "record A() implements Serializable {}"),
                         at("permits", file, "sealed interface A permits File {}"),
                         at("type parameter bound", file, "class A<T extends File> {}"),
                         at("generic argument", file, "class A { java.util.List<File> f; }"),
                         at("wildcard bound", file, "class A { java.util.List<? extends File> f; }"),
                         at("field type", file, "class A { File f; }"),
                         at("record component", file, "record A(File f) {}"),
                         at("return type", file, "interface A { File f(); }"),
                         at("parameter", file, "interface A { void f(File f); }"),
                         at("varargs", file, "interface A { void f(File... f); }"),
                         at("array type", file, "class A { File[] f; }"),
                         at("throws", io, "interface A { void f() throws IOException; }"),
                         at("local variable", file, "class A { void f() { File x = null; } }"),
                         at("for-each variable", file, "class A { void f() { for (File x : all()) {} } }"),
                         at("try resource", "import java.io.Reader;", "class A { void f() { try (Reader r = open()) {} } }"),
                         at("catch type", io, "class A { void f() { try { g(); } catch (IOException e) {} } }"),
                         at("lambda parameter type", file, "class A { Object f = (Op) (File x) -> x; }"),
                         at("construction", file, "class A { Object f = new File(\"a\"); }"),
                         at("anonymous class", file, "class A { Object f = new File(\"a\") {}; }"),
                         at("array creation", file, "class A { Object f = new File[2]; }"),
                         at("cast", file, "class A { Object f = (File) null; }"),
                         at("intersection cast", file, "class A { Object f = (Object & File) null; }"),
                         at("instanceof", file, "class A { boolean f(Object o) { return o instanceof File; } }"),
                         at("type pattern", file, "class A { boolean f(Object o) { return o instanceof File x; } }"),
                         at("record pattern", file, "class A { boolean f(Object o) { return o instanceof File(var x); } }"),
                         at("switch pattern", file, "class A { int f(Object o) { return switch (o) { case File x -> 1; }; } }"),
                         at("case constant", copy, "class A { void f(Object o) { switch (o) { case StandardCopyOption.ATOMIC_MOVE -> {} } } }"),
                         at("static call qualifier", files, "class A { Object f = Files.exists(null); }"),
                         at("call with explicit type arguments", files, "class A { Object f = Files.<String>read(); }"),
                         at("constant access", copy, "class A { Object f = StandardCopyOption.REPLACE_EXISTING; }"),
                         at("field access qualifier", file, "class A { Object f = File.separator.length(); }"),
                         at("nested type qualifier", file, "class A { File.Kind f; }"),
                         at("class literal", io, "class A { Object f = IOException.class; }"),
                         at("array class literal", file, "class A { Object f = File[].class; }"),
                         at("method reference", files, "class A { Object f = map(Files::readString); }"),
                         at("constructor reference", file, "class A { Object f = map(File::new); }"),
                         at("array constructor reference", file, "class A { Object f = map(File[]::new); }"),
                         at("explicit type argument of a call", file, "class A { Object f = java.util.List.<File>of(); }"),
                         at("statically imported call after a comparison", "import static java.nio.file.Files.size;", "class A { boolean f(int a) { return a < 0 || a > size(null); } }"),
                         at("statically imported call", "import static java.nio.file.Files.readString;", "class A { Object f = readString(null); }"),
                         at("statically imported constant", "import static java.nio.file.StandardCopyOption.REPLACE_EXISTING;", "class A { Object f = REPLACE_EXISTING; }"),
                         at("static import of a nested type", "import static java.net.http.HttpClient.Version;", "class A { Version f; }"),
                         at("fully qualified type", "", "class A { java.net.URI f; }"),
                         at("fully qualified static call", "", "class A { Object f = java.net.URI.create(\"a\"); }"),
                         at("fully qualified class literal", "", "class A { Object f = java.io.File.class; }"),
                         at("fully qualified constant", "", "class A { Object f = java.nio.file.StandardCopyOption.ATOMIC_MOVE; }"),
                         at("fully qualified method reference", "", "class A { Object f = map(java.nio.file.Files::readString); }"),
                         at("annotation between qualified segments", "", "class A { java.net.@Deprecated URI f; }"));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("positions")
    void everyPosition_isFlagged(String position, String imports, String code) {
        assertEquals(List.of(3), lines(imports, code));
    }

    static Stream<Arguments> excluded() {
        var file = "import java.io.File;";

        return Stream.of(at("unused import", file, "class A {}"),
                         at("line comment", file, "class A {} // File"),
                         at("doc comment", file, "/** {@link File} java.io.File */ class A {}"),
                         at("string", file, "class A { String f = \"java.io.File File\"; }"),
                         at("member after a dot", file, "class A { Object f(Order o) { return o.File; } }"),
                         at("member after a method reference", "import static java.nio.file.Files.lines;", "class A { Object f = map(Order::lines); }"),
                         at("declared nested type", file, "class A { record File() {} File f; }"),
                         at("declared method shadowing a static import", "import static java.nio.file.Files.lines;", "class A { int lines() { return 0; } int g() { return lines(); } }"),
                         at("declared variable shadowing a static import", "import static java.io.File.separator;", "class A { int f(int separator) { return separator; } }"),
                         at("member after type arguments", "import static java.nio.file.Files.lines;", "class A { Object f(Order r) { return r.<String>lines(); } }"),
                         at("member after nested type arguments", "import static java.nio.file.Files.lines;", "class A { Object f(Order r) { return r.<Map<K, List<V>>>lines(); } }"),
                         at("member after a method reference with type arguments", "import static java.nio.file.Files.lines;", "class A { Object f = map(Order::<String>lines); }"),
                         at("for-each variable shadowing a static import", "import static java.io.File.separator;", "class A { void f() { for (String separator : all()) { use(separator); } } }"),
                         at("var for-each variable shadowing a static import", "import static java.io.File.separator;", "class A { void f() { for (var separator : all()) { use(separator); } } }"),
                         at("try resource shadowing a static import", "import static java.io.File.separator;", "class A { void f() { try (var separator = open()) { use(separator); } } }"),
                         at("catch parameter shadowing a static import", "import static java.io.File.separator;", "class A { void f() { try { g(); } catch (IllegalStateException | IllegalArgumentException separator) { use(separator); } } }"),
                         at("record pattern variable shadowing a static import", "import static java.io.File.separator;", "class A { void f(Object o) { if (o instanceof Line(String separator)) { use(separator); } } }"),
                         at("variable named like a package root", "", "class A { Object f(Reactor reactor) { return reactor.core(); } }"),
                         at("charset package", "import java.nio.charset.StandardCharsets;", "class A { Object f = StandardCharsets.UTF_8; }"));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("excluded")
    void excludedPositions_areClean(String position, String imports, String code) {
        assertTrue(lines(imports, code).isEmpty());
    }

    @Test
    void annotationOnThePackageDeclaration_isFlagged() {
        assertEquals(List.of(1), IoFixtures.lines(RULE_ID, IoFixtures.rooted("com.acme"), """
            @org.springframework.lang.NonNullApi
            package com.acme.checkout;
            """));
    }
}
