// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.jbct.slice;

import javax.tools.JavaFileObject;
import javax.tools.StandardLocation;
import java.io.IOException;
import java.io.StringReader;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;

import com.google.testing.compile.Compilation;
import com.google.testing.compile.CompilationSubject;
import com.google.testing.compile.JavaFileObjects;
import org.junit.jupiter.api.Test;

import static com.google.testing.compile.Compiler.javac;
import static org.assertj.core.api.Assertions.assertThat;


/// Every resource the generated slice factory provisions is named in the slice manifest (#2527): the config-section
/// checks of blueprint generation and of deploy read only the manifest, so a resource missing from it is not refused.
class ManifestProvisionedResourceTest {
    private static final JavaFileObject DB = source("sample.Db", "public interface Db {}");
    private static final JavaFileObject SQL = qualifier("Sql", "Db.class", "database");
    private static final JavaFileObject LEDGER_SQL = qualifier("LedgerSql", "Db.class", "database.ledger");

    private static final JavaFileObject STORE = step("Store", "@Sql Db db");
    private static final JavaFileObject PLACED = source("sample.Placed", "public record Placed(String id) {}");
    private static final JavaFileObject TICKED = source("sample.Ticked", "public record Ticked(String id) {}");
    private static final JavaFileObject EVENTS = qualifier("Events", "org.pragmatica.aether.slice.Publisher.class", "events");
    private static final JavaFileObject TICKS = qualifier("Ticks", "org.pragmatica.aether.slice.StreamAccess.class", "ticks");
    private static final JavaFileObject FEED = qualifier("Feed", "org.pragmatica.aether.slice.StreamPublisher.class", "feed");
    private static final JavaFileObject TOPICS = source("sample.Topics",
                                                        """
        import org.pragmatica.aether.slice.topic.Topic;
        public interface Topics {
            Topic<Placed> ORDER_EVENTS = Topic.topic("order-events", Placed.class);
        }
        """);

    @Test
    void manifest_listsResource_declaredOnlyOnStepFactory() throws IOException {
        var manifest = manifest(slice("Promise<String> place(String orderId);",
                                      "static Orders orders(Store store) { return store::find; }"),
                                DB,
                                SQL,
                                STORE);

        assertThat(manifest.getProperty("resources.count")).isEqualTo("1");
        assertThat(manifest.getProperty("resource.0.type")).isEqualTo("Db");
        assertThat(manifest.getProperty("resource.0.config")).isEqualTo("database");
    }

    @Test
    void manifest_listsResourceOnce_perTypeAndSection() throws IOException {
        var manifest = manifest(slice("Promise<String> place(String orderId);",
                                      "static Orders orders(@Sql Db db, Store store, Audit audit, Ledger ledger) { return store::find; }"),
                                DB,
                                SQL,
                                LEDGER_SQL,
                                STORE,
                                step("Audit", "@Sql Db db"),
                                step("Ledger", "@LedgerSql Db db"));

        assertThat(manifest.getProperty("resources.count")).isEqualTo("2");
        assertThat(manifest.getProperty("resource.0.config")).isEqualTo("database");
        assertThat(manifest.getProperty("resource.1.config")).isEqualTo("database.ledger");
    }

    @Test
    void manifest_listsPublisherAndStream_declaredOnStepFactory() throws IOException {
        var manifest = manifest(slice("Promise<String> place(String orderId);",
                                      "static Orders orders(Store store) { return store::find; }"),
                                PLACED,
                                TICKED,
                                EVENTS,
                                TICKS,
                                FEED,
                                step("Store",
                                     "@Events org.pragmatica.aether.slice.Publisher<Placed> events, "
                                    + "@Ticks org.pragmatica.aether.slice.StreamAccess<Ticked> ticks, "
                                    + "@Feed org.pragmatica.aether.slice.StreamPublisher<Ticked> feed"));

        assertThat(manifest.getProperty("resources.count")).isEqualTo("0");
        assertThat(manifest.getProperty("publish.topics.count")).isEqualTo("1");
        assertThat(manifest.getProperty("publish.topic.0.config")).isEqualTo("events");
        assertThat(manifest.getProperty("publish.topic.0.messageType")).isEqualTo("sample.Placed");
        assertThat(manifest.getProperty("publish.message.classes")).isEqualTo("sample.Placed");
        assertThat(manifest.getProperty("stream.publishers.count")).isEqualTo("1");
        assertThat(manifest.getProperty("stream.publisher.0.config")).isEqualTo("feed");
        assertThat(manifest.getProperty("stream.access.count")).isEqualTo("1");
        assertThat(manifest.getProperty("stream.access.0.config")).isEqualTo("ticks");
        assertThat(manifest.getProperty("stream.access.0.eventType")).isEqualTo("sample.Ticked");
        assertThat(manifest.getProperty("stream.event.classes")).isEqualTo("sample.Ticked");
    }

    @Test
    void manifest_listsInterceptorSectionOnce_sharedByTwoMethods() throws IOException {
        var manifest = manifest(slice("""
                                      @Retention(RetentionPolicy.RUNTIME) @Target(ElementType.METHOD)
                                      @ResourceQualifier(type = org.pragmatica.aether.slice.MethodInterceptor.class, config = "retry.orders")
                                      @interface Retry {}
                                      @Retry Promise<String> place(String orderId);
                                      @Retry Promise<String> cancel(String orderId);
                                      """,
                                      "static Orders orders() { return null; }"));

        assertThat(manifest.getProperty("resources.count")).isEqualTo("1");
        assertThat(manifest.getProperty("resource.0.type")).isEqualTo("MethodInterceptor");
        assertThat(manifest.getProperty("resource.0.config")).isEqualTo("retry.orders");
    }

    @Test
    void manifest_listsEveryResourceKind_declaredOnSliceFactory() throws IOException {
        var manifest = manifest(slice("Promise<String> place(String orderId);",
                                      "static Orders orders(@Sql Db db, "
                                     + "@Events org.pragmatica.aether.slice.Publisher<Placed> events, "
                                     + "@Ticks org.pragmatica.aether.slice.StreamAccess<Ticked> ticks, "
                                     + "@Feed org.pragmatica.aether.slice.StreamPublisher<Ticked> feed) { return null; }"),
                                DB,
                                SQL,
                                PLACED,
                                TICKED,
                                EVENTS,
                                TICKS,
                                FEED);

        assertThat(manifest.getProperty("resource.0.config")).isEqualTo("database");
        assertThat(manifest.getProperty("publish.topic.0.config")).isEqualTo("events");
        assertThat(manifest.getProperty("stream.access.0.config")).isEqualTo("ticks");
        assertThat(manifest.getProperty("stream.publisher.0.config")).isEqualTo("feed");
    }

    @Test
    void manifest_listsBothResourceTypes_sharingOneSection() throws IOException {
        var manifest = manifest(slice("Promise<String> place(String orderId);",
                                      "static Orders orders(@Sql Db db, @Cached Cache cache) { return null; }"),
                                DB,
                                SQL,
                                source("sample.Cache", "public interface Cache {}"),
                                qualifier("Cached", "Cache.class", "database"));

        assertThat(manifest.getProperty("resources.count")).isEqualTo("2");
        assertThat(List.of(manifest.getProperty("resource.0.type"), manifest.getProperty("resource.1.type")))
            .containsExactly("Db", "Cache");
    }

    @Test
    void stepFactoryPublisher_onTopicConstant_isProvisionedAndListedByTopicName() throws IOException {
        var compilation = compile(slice("Promise<String> place(String orderId);",
                                        "static Orders orders(Store store) { return store::find; }"),
                                  PLACED,
                                  TOPICS,
                                  qualifier("OrderEvents", "org.pragmatica.aether.slice.Publisher.class", "ORDER_EVENTS"),
                                  step("Store", "@OrderEvents org.pragmatica.aether.slice.Publisher<Placed> events"));

        CompilationSubject.assertThat(compilation).succeeded();
        var manifest = manifest(compilation);

        assertThat(manifest.getProperty("publish.topics.count")).isEqualTo("1");
        assertThat(manifest.getProperty("publish.topic.0.config")).isEqualTo("order-events");
        assertThat(manifest.getProperty("publish.topic.0.topicName")).isEqualTo("order-events");
        assertThat(factory(compilation)).contains("provide(Publisher.class, \"order-events\", ProvisioningContext")
                                        .contains("TypedPublisher.typedPublisher(Topics.ORDER_EVENTS, pub)")
                                        .doesNotContain("\"ORDER_EVENTS\"");
    }

    @Test
    void stepFactoryPublisher_onUnknownTopicConstant_failsCompilation() throws IOException {
        var compilation = compile(slice("Promise<String> place(String orderId);",
                                        "static Orders orders(Store store) { return store::find; }"),
                                  PLACED,
                                  qualifier("Missing", "org.pragmatica.aether.slice.Publisher.class", "MISSING_TOPIC"),
                                  step("Store", "@Missing org.pragmatica.aether.slice.Publisher<Placed> events"));

        CompilationSubject.assertThat(compilation).hadErrorContaining("MISSING_TOPIC");
    }

    /// The slice adapter builds its own instance of a step that has reactive methods, provisioning its resources again.
    @Test
    void transitiveStep_provisionsUnderTheSameNames_asTheFactory() throws IOException {
        var scheduled = source("sample.Nightly",
                               """
            import java.lang.annotation.*;
            import org.pragmatica.aether.slice.annotation.ResourceQualifier;
            @ResourceQualifier(type = org.pragmatica.aether.slice.Scheduled.class, config = "nightly")
            @Retention(RetentionPolicy.RUNTIME) @Target(ElementType.METHOD)
            public @interface Nightly {}
            """);
        var store = source("sample.Store",
                           """
            import org.pragmatica.lang.Promise;
            import org.pragmatica.lang.Unit;
            public interface Store {
                Promise<String> find(String id);
                @Nightly Promise<Unit> sweep();
                static Store store(@Sql Db db, @OrderEvents org.pragmatica.aether.slice.Publisher<Placed> events) { return null; }
            }
            """);
        var compilation = compile(slice("Promise<String> place(String orderId);",
                                        "static Orders orders(Store store) { return store::find; }"),
                                  DB,
                                  SQL,
                                  PLACED,
                                  TOPICS,
                                  scheduled,
                                  qualifier("OrderEvents", "org.pragmatica.aether.slice.Publisher.class", "ORDER_EVENTS"),
                                  store);

        CompilationSubject.assertThat(compilation).succeeded();
        var factory = factory(compilation);

        assertThat(factory).containsOnlyOnce("record ordersSlice")
                           .doesNotContain("\"ORDER_EVENTS\"");
        assertThat(factory.split("provide\\(Publisher.class, \"order-events\"", -1)).hasSize(3);
        assertThat(factory.split("provide\\(Db.class, \"database\"", -1)).hasSize(3);
    }

    @Test
    void stepFactoryStreamPublisher_carriesThePartitionKey() throws IOException {
        var keyed = source("sample.Keyed",
                           "public record Keyed(@org.pragmatica.aether.slice.annotation.PartitionKey String id) {}");
        var compilation = compile(slice("Promise<String> place(String orderId);",
                                        "static Orders orders(Store store) { return store::find; }"),
                                  keyed,
                                  FEED,
                                  step("Store", "@Feed org.pragmatica.aether.slice.StreamPublisher<Keyed> feed"));

        CompilationSubject.assertThat(compilation).succeeded();
        assertThat(factory(compilation)).contains("withKeyExtractor((Fn1<String, Keyed>) Keyed::id)")
                                        .contains("new SliceCodec.TypeCodec<sample.Keyed>(");
    }

    private static Properties manifest(JavaFileObject slice, JavaFileObject... extra) throws IOException {
        var compilation = compile(slice, extra);

        CompilationSubject.assertThat(compilation).succeeded();

        return manifest(compilation);
    }

    private static Compilation compile(JavaFileObject slice, JavaFileObject... extra) {
        var sources = new ArrayList<>(List.of(extra));

        sources.add(slice);

        return javac().withProcessors(new CapturingSliceProcessor()).compile(sources);
    }

    private static String factory(Compilation compilation) throws IOException {
        return compilation.generatedSourceFile("sample.OrdersFactory")
                          .orElseThrow()
                          .getCharContent(false)
                          .toString();
    }

    private static Properties manifest(Compilation compilation) throws IOException {
        var file = compilation.generatedFile(StandardLocation.CLASS_OUTPUT, "", "META-INF/slice/Orders.manifest");
        var properties = new Properties();

        assertThat(file).isPresent();
        properties.load(new StringReader(file.get().getCharContent(false).toString()));

        return properties;
    }

    private static JavaFileObject slice(String methods, String factory) {
        return source("sample.Orders",
                      """
            import java.lang.annotation.*;
            import org.pragmatica.aether.slice.annotation.*;
            import org.pragmatica.lang.Promise;
            @Slice public interface Orders {
            %s
            %s
            }
            """.formatted(methods, factory));
    }

    private static JavaFileObject step(String name, String parameters) {
        return source("sample." + name,
                      """
            import org.pragmatica.lang.Promise;
            public interface %s {
                Promise<String> find(String id);
                static %s %s(%s) { return Promise::success; }
            }
            """.formatted(name,
                          name,
                          Character.toLowerCase(name.charAt(0)) + name.substring(1),
                          parameters));
    }

    private static JavaFileObject qualifier(String name, String type, String section) {
        return source("sample." + name,
                      """
            import java.lang.annotation.*;
            import org.pragmatica.aether.slice.annotation.ResourceQualifier;
            @ResourceQualifier(type = %s, config = "%s")
            @Retention(RetentionPolicy.RUNTIME) @Target(ElementType.PARAMETER)
            public @interface %s {}
            """.formatted(type, section, name));
    }

    private static JavaFileObject source(String qualifiedName, String body) {
        return JavaFileObjects.forSourceString(qualifiedName, "package sample;\n" + body);
    }
}
