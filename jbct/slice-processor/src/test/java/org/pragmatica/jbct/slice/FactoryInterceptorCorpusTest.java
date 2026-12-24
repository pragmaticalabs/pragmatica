// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.jbct.slice;

import com.google.testing.compile.Compilation;
import com.google.testing.compile.CompilationSubject;
import com.google.testing.compile.JavaFileObjects;
import org.junit.jupiter.api.Test;

import javax.tools.JavaFileObject;
import java.util.ArrayList;
import java.util.List;

import static com.google.testing.compile.Compiler.javac;

/// Corpus of interceptor-bearing slices for the golden pin of `FactoryGoldenTest` (#3931): every
/// selector of the interceptor emitters (direct and non-direct factory return, with and without
/// dependencies, several interceptors on several methods) and both targets. Each test asserts only
/// that the compilation succeeds; the generated sources are pinned by the golden harness.
class FactoryInterceptorCorpusTest {
    private static final String ANNOTATIONS = """
        @Retention(RetentionPolicy.RUNTIME) @Target(ElementType.METHOD)
        @ResourceQualifier(type = MethodInterceptor.class, config = "retry.orders") @interface Retry {}
        @Retention(RetentionPolicy.RUNTIME) @Target(ElementType.METHOD)
        @ResourceQualifier(type = MethodInterceptor.class, config = "cache.orders") @interface Cache {}
        @Retention(RetentionPolicy.RUNTIME) @Target(ElementType.METHOD)
        @ResourceQualifier(type = MethodInterceptor.class, config = "cache_orders") @interface CacheUnderscore {}
        """;
    private static final String SEVERAL_METHODS = """
        @Retry @Cache @CacheUnderscore Promise<String> place(String orderId);
        @Retry Promise<String> cancel(String orderId);
        @Cache Promise<String> ping();
        @Retry Promise<String> amend(String orderId, int quantity);
        @Cache Promise<String> lookup(@Key String orderId, int version);
        Promise<String> plain(String orderId);
        Promise<String> status();
        Promise<String> move(String orderId, int quantity);
        """;
    private static final String STOCK = """
        package sample.dep;
        import org.pragmatica.aether.slice.annotation.Slice;
        import org.pragmatica.lang.Promise;
        @Slice public interface Stock {
            Promise<Integer> level(String sku);
            static Stock stock() { return sku -> Promise.success(1); }
        }
        """;

    // ---------------------------------------------------------------- Aether target

    @Test void interceptor_noDeps_directFactory() throws Exception {
        succeeds(compile(slice("Echo", "@Retry Promise<String> speak(String name);",
                               "static Echo echo() { return Promise::success; }")));
    }

    @Test void interceptor_noDeps_promiseFactory() throws Exception {
        succeeds(compile(slice("Echo", "@Retry Promise<String> speak(String name);",
                               "static Promise<Echo> echo() { return Promise.success(Promise::success); }")));
    }

    @Test void interceptor_noDeps_resultFactory() throws Exception {
        succeeds(compile(slice("Echo", "@Retry Promise<String> speak(String name);",
                               "static Result<Echo> echo() { return Result.success(Promise::success); }")));
    }

    @Test void interceptor_noDeps_optionFactory() throws Exception {
        succeeds(compile(slice("Echo", "@Retry Promise<String> speak(String name);",
                               "static Option<Echo> echo() { return Option.none(); }")));
    }

    @Test void interceptor_noDeps_severalMethods_promiseFactory() throws Exception {
        succeeds(compile(slice("Orders", SEVERAL_METHODS,
                               "static Promise<Orders> orders() { return Promise.success(null); }")));
    }

    @Test void interceptor_deps_directFactory() throws Exception {
        succeeds(compile(slice("Echo", "@Retry Promise<String> speak(String name);",
                               "static Echo echo(Stock stock) { return Promise::success; }"), stock()));
    }

    @Test void interceptor_deps_promiseFactory() throws Exception {
        succeeds(compile(slice("Echo", "@Retry Promise<String> speak(String name);",
                               "static Promise<Echo> echo(Stock stock) { return Promise.success(Promise::success); }"), stock()));
    }

    @Test void interceptor_deps_resultFactory() throws Exception {
        succeeds(compile(slice("Echo", "@Retry Promise<String> speak(String name);",
                               "static Result<Echo> echo(Stock stock) { return Result.success(Promise::success); }"), stock()));
    }

    @Test void interceptor_deps_optionFactory() throws Exception {
        succeeds(compile(slice("Echo", "@Retry Promise<String> speak(String name);",
                               "static Option<Echo> echo(Stock stock) { return Option.none(); }"), stock()));
    }

    @Test void interceptors_severalMethods_deps_directFactory() throws Exception {
        succeeds(compile(slice("Orders", SEVERAL_METHODS,
                               "static Orders orders(Stock stock) { return null; }"), stock()));
    }

    @Test void interceptors_severalMethods_deps_promiseFactory() throws Exception {
        succeeds(compile(slice("Orders", SEVERAL_METHODS,
                               "static Promise<Orders> orders(Stock stock) { return Promise.success(null); }"), stock()));
    }

    @Test void interceptors_severalMethods_deps_resultFactory() throws Exception {
        succeeds(compile(slice("Orders", SEVERAL_METHODS,
                               "static Result<Orders> orders(Stock stock) { return Result.success(null); }"), stock()));
    }

    // Non-direct factory with dependencies and no interceptor: the plain arm of the non-direct call emitter.
    @Test void noInterceptor_deps_promiseFactory() throws Exception {
        succeeds(compile(slice("Echo", "Promise<String> echo(String name);",
                               "static Promise<Echo> echo(Stock stock) { return Promise.success(Promise::success); }"), stock()));
    }

    @Test void noInterceptor_deps_resultFactory() throws Exception {
        succeeds(compile(slice("Echo", "Promise<String> echo(String name);",
                               "static Result<Echo> echo(Stock stock) { return Result.success(Promise::success); }"), stock()));
    }

    @Test void noInterceptor_deps_optionFactory() throws Exception {
        succeeds(compile(slice("Echo", "Promise<String> echo(String name);",
                               "static Option<Echo> echo(Stock stock) { return Option.none(); }"), stock()));
    }

    // ---------------------------------------------------------------- Terra target

    @Test void terra_interceptor_noDeps_directFactory() throws Exception {
        succeeds(compileTerra(slice("Echo", "@Retry Promise<String> speak(String name);",
                                    "static Echo echo() { return Promise::success; }")));
    }

    @Test void terra_interceptor_noDeps_promiseFactory() throws Exception {
        succeeds(compileTerra(slice("Echo", "@Retry Promise<String> speak(String name);",
                                    "static Promise<Echo> echo() { return Promise.success(Promise::success); }")));
    }

    @Test void terra_interceptors_severalMethods_deps_promiseFactory() throws Exception {
        succeeds(compileTerra(slice("Orders", SEVERAL_METHODS,
                                    "static Promise<Orders> orders(Stock stock) { return Promise.success(null); }"), stock()));
    }

    @Test void terra_interceptors_severalMethods_deps_directFactory() throws Exception {
        succeeds(compileTerra(slice("Orders", SEVERAL_METHODS,
                                    "static Orders orders(Stock stock) { return null; }"), stock()));
    }

    // ---------------------------------------------------------------- helpers

    private static void succeeds(Compilation compilation) {
        CompilationSubject.assertThat(compilation).succeeded();
    }

    private static String slice(String name, String methods, String factory) {
        return """
            package sample;
            import java.lang.annotation.*;
            import org.pragmatica.aether.resource.aspect.Key;
            import org.pragmatica.aether.slice.MethodInterceptor;
            import org.pragmatica.aether.slice.annotation.*;
            import org.pragmatica.lang.*;
            %s@Slice public interface %s {
            %s
            %s
            %s
            }
            """.formatted(factory.contains("Stock") ? "import sample.dep.Stock;\n" : "", name, ANNOTATIONS, methods, factory);
    }

    private static JavaFileObject stock() {
        return JavaFileObjects.forSourceString("sample.dep.Stock", STOCK);
    }

    private static Compilation compile(String source, JavaFileObject... extra) {
        return javac().withProcessors(new CapturingSliceProcessor()).compile(sources(source, extra));
    }

    private static Compilation compileTerra(String source, JavaFileObject... extra) {
        return javac().withProcessors(new CapturingSliceProcessor())
                      .withOptions("--release", "25", "-Aslice.target=terra", "-Aslice.groupId=test",
                                   "-Aslice.artifactId=app", "-Aslice.version=1")
                      .compile(sources(source, extra));
    }

    private static List<JavaFileObject> sources(String source, JavaFileObject... extra) {
        var sources = new ArrayList<JavaFileObject>(List.of(extra));

        sources.add(JavaFileObjects.forSourceString("sample." + typeName(source), source));
        return sources;
    }

    private static String typeName(String source) {
        var start = source.indexOf("@Slice public interface ") + "@Slice public interface ".length();

        return source.substring(start, source.indexOf(' ', start));
    }
}
