// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.jbct.slice;

import com.google.testing.compile.Compilation;
import com.google.testing.compile.JavaFileObjects;
import org.junit.jupiter.api.Test;
import static com.google.testing.compile.Compiler.javac;

class TerraProcessorTest {
    @Test void process_acronymSlice_preservesSharedFactoryAndArtifactNaming() throws Exception {
        var compilation = compile("sample.URLService", """
            package sample;
            @org.pragmatica.aether.slice.annotation.Slice
            public interface URLService {
                org.pragmatica.lang.Promise<String> echo(String name);
                static URLService uRLService() { return org.pragmatica.lang.Promise::success; }
            }
            """);
        com.google.testing.compile.CompilationSubject.assertThat(compilation).succeeded();
        var descriptor = compilation.generatedSourceFile("sample.URLServiceTerraFactory").orElseThrow().getCharContent(false).toString();
        org.assertj.core.api.Assertions.assertThat(descriptor).contains("test:app-u-r-l-service:1", "URLServiceFactory.urlService(ctx)");
    }

    private Compilation compile(String name, String source, String... additionalOptions) {
        var options = new java.util.ArrayList<>(java.util.List.of("--release", "25",
            "-Aslice.target=terra", "-Aslice.groupId=test", "-Aslice.artifactId=app", "-Aslice.version=1"));
        options.addAll(java.util.List.of(additionalOptions));
        return javac().withProcessors(new CapturingSliceProcessor()).withOptions(options)
                      .compile(JavaFileObjects.forSourceString(name, source));
    }

    @Test void process_simpleSlice_emitsTerraConstructionWithoutAetherAdapter() throws Exception {
        var compilation = compile("sample.Hello", """
            package sample;
            @org.pragmatica.aether.slice.annotation.Slice
            public interface Hello {
                org.pragmatica.lang.Promise<String> hello(String name);
                static Hello hello() { return org.pragmatica.lang.Promise::success; }
            }
            """);
        com.google.testing.compile.CompilationSubject.assertThat(compilation).succeeded();
        var generated = compilation.generatedSourceFile("sample.HelloFactory").orElseThrow().getCharContent(false).toString();
        org.assertj.core.api.Assertions.assertThat(generated).contains("TerraContext").doesNotContain("SliceCreationContext", "MethodHandle", "helloSlice(", "SliceCodec");
        org.assertj.core.api.Assertions.assertThat(compilation.generatedSourceFile("sample.HelloTerraFactory")).isPresent();
    }

    @Test void process_scheduledMethod_refusesUnsupportedBehavior() {
        var compilation = compile("sample.Clock", """
            package sample;
            import java.lang.annotation.*;
            import org.pragmatica.aether.slice.annotation.*;
            import org.pragmatica.lang.*;
            @Slice public interface Clock {
                @Retention(RetentionPolicy.RUNTIME) @Target(ElementType.METHOD)
                @ResourceQualifier(type=org.pragmatica.aether.slice.Scheduled.class, config="clock")
                @interface Tick {}
                @Tick Promise<Unit> tick();
                static Clock clock() { return Promise::unitPromise; }
            }
            """);
        com.google.testing.compile.CompilationSubject.assertThat(compilation).failed();
        com.google.testing.compile.CompilationSubject.assertThat(compilation).hadErrorContaining("Terra supports only");
    }

    /// #2794: a configuration callback is refused and the refusal names the supported alternative.
    @Test void process_configUpdateCallback_refusedNamingInstanceRestart() {
        var compilation = compile("sample.Server", """
            package sample;
            import java.lang.annotation.*;
            import org.pragmatica.aether.slice.annotation.*;
            import org.pragmatica.lang.*;
            @Slice public interface Server {
                @Retention(RetentionPolicy.RUNTIME) @Target({ElementType.PARAMETER, ElementType.METHOD})
                @ResourceQualifier(type=ConfigurationSection.class, config="app.server")
                @interface AppConfig {}
                record ServerConfig(String host) {
                    public static Result<ServerConfig> serverConfig(String host) { return Result.success(new ServerConfig(host)); }
                }
                @AppConfig Promise<Unit> onConfig(ServerConfig config);
                static Server server(@AppConfig ServerConfig config) { return null; }
            }
            """);
        com.google.testing.compile.CompilationSubject.assertThat(compilation).failed();
        com.google.testing.compile.CompilationSubject.assertThat(compilation)
            .hadErrorContaining("Terra does not support live configuration callbacks: restart the instance after a configuration change");
    }

    @Test void process_plainInterfaceSubscriber_retainsInjectedStepAndBindsIt() throws Exception {
        var compilation = compile("sample.Flow", """
            package sample;
            import java.lang.annotation.*;
            import org.pragmatica.aether.slice.annotation.*;
            import org.pragmatica.lang.*;
            @Slice public interface Flow {
                Promise<String> echo(String input);
                @Retention(RetentionPolicy.RUNTIME) @Target(ElementType.METHOD)
                @ResourceQualifier(type=org.pragmatica.aether.slice.Subscriber.class, config="events")
                @interface OnEvent {}
                interface Listener {
                    @OnEvent Promise<Unit> receive(String event);
                    static Listener listener() { return _ -> Promise.unitPromise(); }
                }
                static Flow flow(Listener listener) { return Promise::success; }
            }
            """);
        com.google.testing.compile.CompilationSubject.assertThat(compilation).succeeded();
        org.assertj.core.api.Assertions.assertThat(compilation.generatedSourceFile("sample.FlowFactory").orElseThrow().getCharContent(false).toString())
            .contains("ctx.retainStep(\"listener\"");
        org.assertj.core.api.Assertions.assertThat(compilation.generatedSourceFile("sample.FlowTerraFactory").orElseThrow().getCharContent(false).toString())
            .contains("ctx.step(\"listener\", sample.Flow.Listener.class)", "step.receive(event)");
    }

    @Test void process_multiParameterKeyedInterceptor_importsTypeToken() throws Exception {
        var compilation = compile("sample.Keyed", """
            package sample;
            import java.lang.annotation.*;
            import org.pragmatica.aether.slice.annotation.*;
            import org.pragmatica.aether.resource.aspect.Key;
            import org.pragmatica.lang.*;
            @Slice public interface Keyed {
                @Retention(RetentionPolicy.RUNTIME) @Target(ElementType.METHOD)
                @ResourceQualifier(type=org.pragmatica.aether.slice.MethodInterceptor.class, config="cache.values")
                @interface Cached {}
                @Cached Promise<String> lookup(@Key String key, int version);
                static Keyed keyed() { return (key, version) -> Promise.success(key); }
            }
            """);
        com.google.testing.compile.CompilationSubject.assertThat(compilation).succeeded();
        org.assertj.core.api.Assertions.assertThat(compilation.generatedSourceFile("sample.KeyedFactory").orElseThrow().getCharContent(false).toString())
            .contains("import org.pragmatica.lang.type.TypeToken;", "LookupRequest::key");
    }

    @Test void process_unknownTarget_refusesTypo() {
        var compilation = compile("sample.Hello", """
            package sample;
            @org.pragmatica.aether.slice.annotation.Slice
            public interface Hello {
                org.pragmatica.lang.Promise<String> hello(String name);
                static Hello hello() { return org.pragmatica.lang.Promise::success; }
            }
            """, "-Aslice.target=terar");
        com.google.testing.compile.CompilationSubject.assertThat(compilation).failed();
        com.google.testing.compile.CompilationSubject.assertThat(compilation).hadErrorContaining("Unknown slice.target");
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"org.pragmatica.aether.slice.StreamPublisher", "org.pragmatica.aether.slice.StreamAccess", "sample.Flow.DurableEntity"})
    void process_plainStepPersistentResource_refusesBeforeGeneratingUnsupportedProvisioning(String resourceType) {
        var compilation = compile("sample.Flow", """
            package sample;
            import java.lang.annotation.*;
            import org.pragmatica.aether.slice.annotation.*;

            import org.pragmatica.lang.*;
            @Slice public interface Flow {
                Promise<String> echo(String input);
                @Retention(RetentionPolicy.RUNTIME) @Target(ElementType.PARAMETER)
                @ResourceQualifier(type=RESOURCE_TYPE.class, config="events")
                @interface Events {}
                interface DurableEntity<T> {}
                interface Step {
                    Promise<String> echo(String input);
                    static Step step(@Events RESOURCE_TYPE<String> events) { return Promise::success; }
                }
                static Flow flow(Step step) { return step::echo; }
            }
            """.replace("RESOURCE_TYPE", resourceType));
        com.google.testing.compile.CompilationSubject.assertThat(compilation).failed();
        com.google.testing.compile.CompilationSubject.assertThat(compilation).hadErrorContaining("Terra does not support streams or durable entities");
    }

    /// #2378: a routed slice's factory provisions its JSON codec settings for Aether, never for the Terra target, which
    /// does not load the generated factory. Real javac with routes.toml on the class output, where Maven puts it.
    @Test void process_routedSlice_provisionsJsonCodecSettingsForAether_neverForTerra(@org.junit.jupiter.api.io.TempDir java.nio.file.Path dir) throws Exception {
        var aether = routedFactory(dir.resolve("aether"));
        var terra = routedFactory(dir.resolve("terra"), "-Aslice.target=terra");

        org.assertj.core.api.Assertions.assertThat(aether).contains("JsonCodecSettings");
        org.assertj.core.api.Assertions.assertThat(terra).contains("TerraContext").doesNotContain("JsonCodecSettings");
    }

    private static String routedFactory(java.nio.file.Path classes, String... targetOption) throws Exception {
        var routes = classes.resolve(java.nio.file.Path.of("sample", "routes.toml"));

        java.nio.file.Files.createDirectories(routes.getParent());
        java.nio.file.Files.writeString(routes, "prefix = \"/api\"\n\n[routes]\nhello = \"POST /hello\"\n");
        var source = JavaFileObjects.forSourceString("sample.Hello", """
            package sample;
            @org.pragmatica.aether.slice.annotation.Slice
            public interface Hello {
                record Greeting(String name) {}
                org.pragmatica.lang.Promise<String> hello(Greeting request);
                static Hello hello() { return request -> org.pragmatica.lang.Promise.success(request.name()); }
            }
            """);
        var compiler = javax.tools.ToolProvider.getSystemJavaCompiler();
        var collector = new javax.tools.DiagnosticCollector<javax.tools.JavaFileObject>();
        var options = new java.util.ArrayList<>(java.util.List.of("-proc:only", "-classpath", System.getProperty("java.class.path"),
            "-Aslice.groupId=test", "-Aslice.artifactId=app", "-Aslice.version=1"));

        options.addAll(java.util.List.of(targetOption));
        try (var fileManager = compiler.getStandardFileManager(collector, null, null)) {
            fileManager.setLocationFromPaths(javax.tools.StandardLocation.CLASS_OUTPUT, java.util.List.of(classes));
            fileManager.setLocationFromPaths(javax.tools.StandardLocation.SOURCE_OUTPUT, java.util.List.of(classes));
            var task = compiler.getTask(null, fileManager, collector, options, null, java.util.List.of(source));

            task.setProcessors(java.util.List.of(new CapturingSliceProcessor()));
            task.call();
        }

        var factory = classes.resolve(java.nio.file.Path.of("sample", "HelloFactory.java"));

        org.assertj.core.api.Assertions.assertThat(factory).as("diagnostics: " + collector.getDiagnostics()).exists();
        org.assertj.core.api.Assertions.assertThat(classes.resolve(java.nio.file.Path.of("sample", "HelloRoutes.java"))).exists();

        return java.nio.file.Files.readString(factory);
    }

}
