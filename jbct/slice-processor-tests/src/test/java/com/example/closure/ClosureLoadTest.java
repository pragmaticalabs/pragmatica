// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package com.example.closure;

import java.io.IOException;
import java.lang.reflect.Proxy;
import java.net.URI;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Stream;
import javax.tools.DiagnosticCollector;
import javax.tools.JavaFileObject;
import javax.tools.SimpleJavaFileObject;
import javax.tools.ToolProvider;

import org.pragmatica.aether.node.NodeCodecs;
import org.pragmatica.aether.slice.JsonCodecSettings;
import org.pragmatica.aether.slice.ResourceProviderFacade;
import org.pragmatica.aether.slice.Slice;
import org.pragmatica.aether.slice.SliceCreationContext;
import org.pragmatica.aether.slice.SliceInvokerFacade;
import org.pragmatica.lang.Promise;
import org.pragmatica.serialization.FrameworkCodecs;
import org.pragmatica.serialization.SliceCodec;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;


/// #4004: a slice compiled by the processor loads over the codec a node really supplies, whatever its components reach.
class ClosureLoadTest {
    @TempDir
    Path output;

    @ParameterizedTest
    @MethodSource("componentTypes")
    void load_jdkTypeAsComponent_succeeds(String type) {
        assertLoads("public record Holder(" + type + " v) {}");
    }

    @ParameterizedTest
    @MethodSource("refusedShapes")
    void load_shapeWithoutCodec_succeeds(String declarations) {
        assertLoads(declarations);
    }

    @Test
    void roundTrip_elementBehindSuperBound_succeeds() {
        var codec = load("public record Holder(java.util.List<? super Leaf> v) {"
                        + " public static Object sample() { return new Holder(java.util.List.of(new Leaf(\"a\"))); } }\n"
                        + "record Leaf(String name) {}");

        assertRoundTrip(codec);
    }

    @Test
    void roundTrip_elementBehindSupertypeArgument_succeeds() {
        var codec = load("public record Holder(java.util.List<Items> v) {"
                        + " public static Object sample() { var items = new Items(); items.add(new Leaf(\"a\"));"
                        + " return new Holder(java.util.List.of(items)); } }\n"
                        + "class Items extends java.util.ArrayList<Leaf> {}\n"
                        + "record Leaf(String name) {}");

        assertRoundTrip(codec);
    }

    /// #4459: the JDK value types a record may hold cross a node with every component equal to what was sent.
    @Test
    void roundTrip_jdkValueTypesInOneRecord_succeeds() {
        assertRoundTrip(load("""
                public record Holder(java.util.UUID id, java.net.URI uri, java.math.BigInteger big,
                                     java.math.BigDecimal decimal, java.time.Instant instant, java.time.LocalDate date,
                                     java.time.LocalTime time, java.time.LocalDateTime local,
                                     java.time.OffsetDateTime offset, java.time.ZonedDateTime zoned,
                                     java.time.ZoneOffset zoneOffset, java.time.ZoneId zone, java.time.Duration duration,
                                     java.time.Period period, java.util.Locale locale, java.util.Currency currency,
                                     java.util.List<java.util.UUID> ids) {
                    public static Object sample() {
                        var id = new java.util.UUID(1, 2);
                        var local = java.time.LocalDateTime.of(2026, 10, 25, 2, 30, 0, 1);
                        var zone = java.time.ZoneId.of("Europe/Warsaw");

                        return new Holder(id, java.net.URI.create("https://host/p?q=1#f"), java.math.BigInteger.TEN,
                                          java.math.BigDecimal.ONE, java.time.Instant.ofEpochSecond(-1, 1),
                                          local.toLocalDate(), local.toLocalTime(), local,
                                          java.time.OffsetDateTime.of(local, java.time.ZoneOffset.ofHours(5)),
                                          java.time.ZonedDateTime.of(local, zone).withLaterOffsetAtOverlap(),
                                          java.time.ZoneOffset.ofHoursMinutes(-3, -30), zone,
                                          java.time.Duration.ofMillis(-1), java.time.Period.of(1, -2, 3),
                                          java.util.Locale.forLanguageTag("sr-Latn-RS"),
                                          java.util.Currency.getInstance("EUR"), java.util.List.of(id));
                    }
                }
                """));
    }

    @ParameterizedTest
    @CsvSource({"java.util.Date, java.time.Instant", "java.sql.Timestamp, java.time.Instant", "java.util.Optional<String>, org.pragmatica.lang.Option", "java.util.OptionalInt, org.pragmatica.lang.Option<Integer>", "java.net.URL, java.net.URI", "java.net.InetAddress, String"})
    void compile_typeLeftWithoutCodec_warningNamesTheReplacement(String type, String replacement) throws IOException {
        var diagnostics = compile(slice("public record Holder(" + type + " v) {}"));

        assertThat(diagnostics).contains("has no codec on a node").contains("Declare " + replacement + " instead.");
    }

    static Stream<String> componentTypes() {
        return Stream.of("java.net.URI",
                         "java.net.URL",
                         "java.util.UUID",
                         "java.util.Locale",
                         "java.util.Currency",
                         "java.math.BigInteger",
                         "java.time.LocalTime",
                         "java.time.LocalDate",
                         "java.time.LocalDateTime",
                         "java.time.Duration",
                         "java.time.Period",
                         "java.time.OffsetDateTime",
                         "java.time.ZonedDateTime",
                         "java.time.ZoneOffset",
                         "java.util.Optional<String>",
                         "java.util.OptionalInt",
                         "java.util.Date",
                         "java.sql.Timestamp",
                         "java.io.File",
                         "java.util.regex.Pattern",
                         "java.util.concurrent.atomic.AtomicLong",
                         "java.net.InetAddress",
                         "Class<?>",
                         "Throwable",
                         "RuntimeException",
                         "StackTraceElement",
                         "java.util.AbstractMap.SimpleEntry<String, String>",
                         "StringBuilder");
    }

    static Stream<String> refusedShapes() {
        return Stream.of("public record Holder(Envelope<Leaf> v) {}\n record Envelope<T>(T payload) {}\n record Leaf() {}",
                         "public record Holder(Box<String> v) {}\n sealed interface Box<T> {}\n"
                        + " record Full<T>(T value) implements Box<T> {}",
                         "public record Holder(Shape v) {}\n sealed interface Shape {}\n non-sealed interface Open extends Shape {}",
                         "public record Holder(Shape v) {}\n sealed interface Shape {}\n non-sealed class Free implements Shape {}");
    }

    private static void assertRoundTrip(Loaded loaded) {
        var value = loaded.sample();

        assertThat((Object) loaded.codec().decode(loaded.codec().encode(value))).isEqualTo(value);
    }

    private void assertLoads(String declarations) {
        assertThatCode(() -> load(declarations)).doesNotThrowAnyException();
    }

    private record Loaded(SliceCodec codec, Object sample) {}

    /// Compiles `Holder` and a slice taking it, creates the slice through its generated factory and builds its codec.
    private Loaded load(String declarations) {
        try {
            compile(slice(declarations));
            try (var loader = new URLClassLoader(new java.net.URL[]{output.toUri().toURL()},
                                                 ClosureLoadTest.class.getClassLoader())) {
                var factory = loader.loadClass("closureload.SvcFactory")
                                    .getMethod("svcSlice", SliceCreationContext.class);
                @SuppressWarnings("unchecked")
                var created = (Promise<Slice>) factory.invoke(null,
                                                              SliceCreationContext.sliceCreationContext(unused(SliceInvokerFacade.class),
                                                                                                        providingDefaultJsonSettings()));
                var codec = created.await().unwrap().codec(NodeCodecs.nodeCodecs(FrameworkCodecs.frameworkCodecs()));

                return new Loaded(codec, sampleOf(loader));
            }
        } catch (IOException | ReflectiveOperationException e) {
            throw new AssertionError(e);
        }
    }

    private static Object sampleOf(ClassLoader loader) throws ReflectiveOperationException {
        var holder = loader.loadClass("closureload.Holder");

        return Stream.of(holder.getMethods()).anyMatch(method -> method.getName()
                                                                       .equals("sample"))
               ? holder.getMethod("sample")
                       .invoke(null)
               : null;
    }

    private static List<JavaFileObject> slice(String declarations) {
        return List.of(source("Holder", declarations),
                       source("Svc",
                              "import org.pragmatica.aether.slice.annotation.Slice;\n"
                             + "import org.pragmatica.lang.Promise;\n"
                             + "@Slice public interface Svc { Promise<String> echo(Holder request);"
                             + " static Svc svc() { return null; } }"));
    }

    private String compile(List<JavaFileObject> sources) throws IOException {
        var classpath = System.getProperty("java.class.path");
        var diagnostics = new DiagnosticCollector<JavaFileObject>();
        var compiler = ToolProvider.getSystemJavaCompiler();
        var generated = Files.createDirectories(output.resolve("generated"));
        var options = List.of("-d",
                              output.toString(),
                              "-s",
                              generated.toString(),
                              "-classpath",
                              classpath,
                              "-processorpath",
                              classpath,
                              "-processor",
                              "org.pragmatica.jbct.slice.SliceProcessor");

        assertThat(compiler.getTask(null, null, diagnostics, options, null, sources).call()).as(diagnostics.getDiagnostics()
                                                                                                           .toString())
                  .isTrue();

        return diagnostics.getDiagnostics()
                          .toString();
    }

    private static JavaFileObject source(String name, String body) {
        var text = "package closureload;\n" + body;

        return new SimpleJavaFileObject(URI.create("string:///closureload/" + name + ".java"),
                                        JavaFileObject.Kind.SOURCE) {
            @Override
            public CharSequence getCharContent(boolean ignoreEncodingErrors) {
                return text;
            }
        };
    }

    // The factory provisions the implicit JSON settings for the route body; anything else is a test error.
    private static ResourceProviderFacade providingDefaultJsonSettings() {
        return (ResourceProviderFacade) Proxy.newProxyInstance(ResourceProviderFacade.class.getClassLoader(),
                                                               new Class[]{ResourceProviderFacade.class},
                                                               (_, method, args) -> {
                                                                   if (method.getName()
                                                                             .equals("provide")
                                                                       && args[0] == JsonCodecSettings.class
                                                                       && "json".equals(args[1])) {
                                                                       return Promise.success(JsonCodecSettings.defaults());
                                                                   }

                                                                   throw new UnsupportedOperationException(method.getName());
                                                               });
    }

    private static <T> T unused(Class<T> type) {
        return type.cast(Proxy.newProxyInstance(type.getClassLoader(),
                                                new Class[]{type},
                                                (_, method, _) -> {
                                                    throw new UnsupportedOperationException(type.getSimpleName()
                                                                                           + "." + method.getName());
                                                }));
    }
}
