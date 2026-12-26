// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.jbct.slice;

import javax.tools.Diagnostic;
import javax.tools.JavaFileObject;
import javax.tools.StandardLocation;
import java.io.IOException;
import java.io.StringReader;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Properties;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import org.pragmatica.serialization.MessageFormat;
import org.pragmatica.serialization.SliceCodec;

import com.google.testing.compile.Compilation;
import com.google.testing.compile.CompilationSubject;
import com.google.testing.compile.JavaFileObjects;
import org.junit.jupiter.api.Test;

import static com.google.testing.compile.Compiler.javac;
import static org.assertj.core.api.Assertions.assertThat;


/// The slice manifest carries the written format of every topic and stream message type, and the build warns about each
/// component whose content the format cannot see.
class MessageFormatManifestTest {
    private static final String ITEM = "public record Item(String sku, int count) {}";
    private static final String KIND = "public enum Kind { NEW, OLD, UNKNOWN }";

    private static final String PAY = "public sealed interface Pay { record Card(String no) implements Pay {} record Cash(int sum) implements Pay {} }";

    private static final String ORDER = "public record Order(String from, String to, java.util.List<Item> items, Kind kind, Pay pay) {}";

    private static final String LEAF = "public record Leaf(int amount) {}";

    @Test
    void everyBinding_carriesTheFormatOfItsMessageType() throws IOException {
        var manifest = manifest(ORDER, ITEM, KIND, PAY);
        var format = format(manifest, "publish.topic.0.");

        assertThat(format.lines()).contains("ROOT sample.Order",
                                            "SHAPE sample.Order (from:java.lang.String,to:java.lang.String,items:java.util.List<sample.Item>,kind:sample.Kind,pay:sample.Pay)",
                                            "SHAPE sample.Item (sku:java.lang.String,count:int)",
                                            "ENUM sample.Kind NEW=0,OLD=1,UNKNOWN=2",
                                            "VARIANTS sample.Pay sample.Pay.Card,sample.Pay.Cash");
        assertThat(format.fingerprint()).isEqualTo(MessageFormat.messageFormat(format.lines()).fingerprint());
        assertThat(List.of(format(manifest, "stream.publisher.0."),
                           format(manifest, "stream.access.0."),
                           format(manifest, "reactive.0."),
                           format(manifest, "reactive.1."))).containsOnly(format);
    }

    @Test
    void fingerprint_changes_whenComponentIsAddedRemovedOrReordered() throws IOException {
        var item = fingerprint(ORDER, ITEM, KIND, PAY);

        assertThat(fingerprint(ORDER, "public record Item(String sku, int count, int extra) {}", KIND, PAY)).isNotEqualTo(item);
        assertThat(fingerprint(ORDER, "public record Item(String sku) {}", KIND, PAY)).isNotEqualTo(item);
        assertThat(fingerprint(ORDER, "public record Item(int count, String sku) {}", KIND, PAY)).isNotEqualTo(item);
    }

    @Test
    void fingerprint_changes_whenEnumConstantIsAdded() throws IOException {
        assertThat(fingerprint(ORDER, ITEM, "public enum Kind { NEW, OLD, GONE, UNKNOWN }", PAY)).isNotEqualTo(fingerprint(ORDER,
                                                                                                                           ITEM,
                                                                                                                           KIND,
                                                                                                                           PAY));
    }

    @Test
    void fingerprint_changes_whenReachableTypeBecomesVariant() throws IOException {
        var order = "public record Order(Pay pay, Card card) {}";
        var card = "public record Card(String no) %s {}";
        var cash = "public record Cash(int sum) implements Pay {}";

        assertThat(fingerprint(order,
                               card.formatted("implements Pay"),
                               cash,
                               "public sealed interface Pay permits Cash, Card {}")).isNotEqualTo(fingerprint(order,
                                                                                                              card.formatted(""),
                                                                                                              cash,
                                                                                                              "public sealed interface Pay permits Cash {}"));
    }

    @Test
    void fingerprint_changes_whenTypeArgumentChanges() throws IOException {
        var order = "public record Order(Box<%s> box) {}";
        var box = "public record Box<T>(java.util.List<T> content) {}";

        assertThat(fingerprint(order.formatted("Long"), box)).isNotEqualTo(fingerprint(order.formatted("Integer"), box));
    }

    @Test
    void fingerprint_staysTheSame_whenNestedComponentIsRenamed() throws IOException {
        assertThat(fingerprint(ORDER, "public record Item(String code, int amount) {}", KIND, PAY)).isEqualTo(fingerprint(ORDER,
                                                                                                                          ITEM,
                                                                                                                          KIND,
                                                                                                                          PAY));
    }

    @Test
    void swappedComponents_keepTheFingerprintAndAreRefused() throws IOException {
        var before = format(manifest(ORDER, ITEM, KIND, PAY), "publish.topic.0.");
        var swapped = format(manifest(ORDER.replace("String from, String to", "String to, String from"), ITEM, KIND, PAY),
                             "publish.topic.0.");

        assertThat(swapped.fingerprint()).isEqualTo(before.fingerprint());
        assertThat(swapped.compatibleWith(List.of(before)).isFailure()).isTrue();
    }

    @Test
    void build_warnsAboutOpenComponents_withThePathToEach() {
        var warnings = warnings("public record Order(java.util.List<Line> items, Object note, Object other) {}",
                                "public record Line(Number price, java.util.List<?> rest) {}");

        assertThat(warnings).contains("Slice Orders: topic 'orders': a change in Order.items.price is not detected: a value of any class can be there.",
                                      "Slice Orders: topic 'orders': a change in Order.items.rest is not detected: a value of any class can be there.",
                                      "Slice Orders: topic 'orders': a change in Order.note is not detected: a value of any class can be there.",
                                      "Slice Orders: topic 'orders': a change in Order.other is not detected: a value of any class can be there.",
                                      "Slice Orders: stream 'feed': a change in Order.items.price is not detected: a value of any class can be there.");
        assertThat(warnings).doesNotHaveDuplicates();
    }

    @Test
    void build_warnsAboutTypeTheRuntimeEncodes() {
        assertThat(warnings("public record Order(Line line) {}",
                            "public record Line(org.pragmatica.lang.vo.Money price) {}")).contains("Slice Orders: topic 'orders': a change in Order.line.price is not detected: org.pragmatica.lang.vo.Money is written by the runtime's own codec.");
    }

    @Test
    void build_warnsAboutHandWrittenCodec() {
        assertThat(warnings("public record Order(Line line) {}",
                            "public record Line(Tag tag) {}",
                            "public final class Tag {}")).contains("Slice Orders: topic 'orders': a change in Order.line.tag is not detected: the codec of sample.Tag is written by hand.");
    }

    @Test
    void build_isSilent_whenEveryComponentIsSeen() {
        assertThat(warnings(ORDER, ITEM, KIND, PAY)).noneMatch(warning -> warning.contains("is not detected"));
    }

    @Test
    void fingerprint_changes_whenVariantComponentsExchangeTypeVariables() throws IOException {
        var order = "public record Order(Both<String, Integer> body) {}";
        var both = "public sealed interface Both<K, V> { record Pair<K, V>(java.util.List<%s> first, java.util.List<%s> second) implements Both<K, V> {} }";
        var format = format(manifest(order, both.formatted("K", "V")), "publish.topic.0.");

        assertThat(format.lines()).contains("VARIANTS sample.Both<java.lang.String,java.lang.Integer> sample.Both.Pair<java.lang.String,java.lang.Integer>",
                                            "SHAPE sample.Both.Pair<java.lang.String,java.lang.Integer> (first:java.util.List<java.lang.String>,second:java.util.List<java.lang.Integer>)");
        assertThat(format.fingerprint()).isNotEqualTo(fingerprint(order, both.formatted("V", "K")));
    }

    @Test
    void fingerprint_changes_whenVariantBindsParentArgumentDifferently() throws IOException {
        var order = "public record Order(Body<java.util.List<String>> body) {}";
        var body = "public sealed interface Body<T> permits Part {}";
        var part = "public record Part<K>(java.util.List<K> items) implements Body<%s> {}";

        assertThat(fingerprint(order, body, part.formatted("K"))).isNotEqualTo(fingerprint(order,
                                                                                           body,
                                                                                           part.formatted("java.util.List<K>")));
    }

    @Test
    void build_isSilent_whenTheVariantBindsANestedArgument() throws IOException {
        var order = "public record Order(Body<java.util.List<String>> body) {}";
        var body = "public sealed interface Body<T> { record Part<K>(java.util.List<K> items) implements Body<java.util.List<K>> {} }";

        assertThat(warnings(order, body)).isEmpty();
        assertThat(format(manifest(order, body), "publish.topic.0.").lines()).contains("SHAPE sample.Body.Part<java.lang.String> (items:java.util.List<java.lang.String>)");
    }

    /// Each use of `Chain` in its variant has a longer argument than the one before, so naming every variant as used has
    /// no end. The type compiles and has a codec, so the format must not refuse it.
    @Test
    void build_warnsAboutSealedTypeThatExpandsInItsVariant() throws IOException {
        var order = "public record Order(Chain<String> chain, Leaf leaf) {}";
        var chain = "public sealed interface Chain<T> { record Link<K>(java.util.List<Chain<java.util.List<K>>> next) implements Chain<K> {} }";
        var compilation = compile(order, chain, LEAF);

        CompilationSubject.assertThat(compilation).succeeded();
        assertThat(warnings(compilation)).contains("Slice Orders: topic 'orders': a change in Order.chain is not detected: the type expands without end or is too large to follow.");
        assertThat(format(manifest(compilation), "publish.topic.0.").lines()).contains("VARIANTS sample.Chain<java.lang.String> sample.Chain.Link<?>",
                                                                                       "SHAPE sample.Chain.Link<?> (next:java.util.List<sample.Chain<java.util.List<?>>>)",
                                                                                       "SHAPE sample.Leaf (amount:int)");
    }

    /// The argument grows only in its enclosing type here: `Outer<Outer<K>.Inner>.Inner` has no type argument of its own.
    @Test
    void build_warnsAboutSealedTypeThatExpandsInAnEnclosingType() {
        var order = "public record Order(Chain<String> chain) {}";
        var chain = "public sealed interface Chain<K> { record Link<K>(Chain<Outer<K>.Inner> next) implements Chain<K> {} record End<K>() implements Chain<K> {} }";
        var outer = "public final class Outer<T> { public class Inner {} }";
        var compilation = compile(order, chain, outer);

        CompilationSubject.assertThat(compilation).succeeded();
        assertWarnedOnTopicAndStream(compilation, "the type expands without end or is too large to follow.");
    }

    /// Each step repeats the argument eight times, so the spelling multiplies long before it nests deeply.
    @Test
    void build_warnsAboutSealedTypeThatRepeatsItsArgument() {
        var order = "public record Order(Chain<String> chain) {}";
        var chain = "public sealed interface Chain<K> { record Link<K>(Chain<Many<K, K, K, K, K, K, K, K>> next) implements Chain<K> {} record End<K>() implements Chain<K> {} }";
        var many = "public record Many<A, B, C, D, E, F, G, H>(String id) {}";
        var compilation = compile(order, chain, many);

        CompilationSubject.assertThat(compilation).succeeded();
        assertWarnedOnTopicAndStream(compilation, "the type expands without end or is too large to follow.");
    }

    /// Every variant reorders the six arguments, so no spelling is longer than the last, but there are 720 of them. The
    /// sealed type after it is an ordinary one and is still followed with its arguments.
    @Test
    void build_warnsAboutSealedTypeThatPermutesItsArguments() throws IOException {
        var order = "public record Order(Chain<String, Integer, Long, Boolean, Character, Short> chain, Shape<String> shape) {}";
        var chain = "public sealed interface Chain<A, B, C, D, E, F> {"
                    + " record Swap<A, B, C, D, E, F>(Chain<B, A, C, D, E, F> next) implements Chain<A, B, C, D, E, F> {}"
                    + " record Rot<A, B, C, D, E, F>(Chain<B, C, D, E, F, A> next) implements Chain<A, B, C, D, E, F> {}"
                    + " record End<A, B, C, D, E, F>() implements Chain<A, B, C, D, E, F> {} }";
        var shape = "public sealed interface Shape<T> { record Boxed<T>(java.util.List<T> items) implements Shape<T> {} }";
        var compilation = compile(order, chain, shape);

        CompilationSubject.assertThat(compilation).succeeded();
        assertWarnedOnTopicAndStream(compilation, "the type expands without end or is too large to follow.");
        assertThat(warnings(compilation)).noneMatch(warning -> warning.contains("Order.shape"));
        assertThat(format(manifest(compilation), "publish.topic.0.").lines()).contains("VARIANTS sample.Shape<java.lang.String> sample.Shape.Boxed<java.lang.String>");
    }

    /// The spelling multiplies only in the enclosing type: `Outer<Outer<K, K>.Inner, Outer<K, K>.Inner>.Inner`.
    @Test
    void build_warnsAboutSealedTypeThatRepeatsItsArgumentInAnEnclosingType() {
        var order = "public record Order(Chain<String> chain) {}";
        var chain = "public sealed interface Chain<K> { record Link<K>(Chain<Outer<K, K, K, K, K, K, K, K>.Inner> next) implements Chain<K> {} record End<K>() implements Chain<K> {} }";
        var outer = "public final class Outer<A, B, C, D, E, F, G, H> { public class Inner {} }";
        var compilation = compile(order, chain, outer);

        CompilationSubject.assertThat(compilation).succeeded();
        assertWarnedOnTopicAndStream(compilation, "the type expands without end or is too large to follow.");
    }

    /// A type that is deep but finite is followed to its end: the walk limits only what it spends on sealed types.
    @Test
    void build_followsFiniteTypeThatNestsDeeply() throws IOException {
        var order = "public record Order(" + "java.util.List<".repeat(26) + "Leaf" + ">".repeat(26) + " deep) {}";
        var compilation = compile(order, LEAF);

        CompilationSubject.assertThat(compilation).succeeded();
        assertThat(warnings(compilation)).isEmpty();
        assertThat(format(manifest(compilation), "publish.topic.0.").lines()).contains("SHAPE sample.Leaf (amount:int)");
    }

    /// A long chain of types is not an endless one: every variant here leads back to `Node`.
    @Test
    void build_isSilent_whenManyVariantsNestTheSealedType() {
        var order = "public record Order(Node node) {}";
        var variants = IntStream.range(0, 40)
                                .mapToObj(index -> "record Node" + index + "(Node next) implements Node {}")
                                .collect(Collectors.joining(" "));
        var compilation = compile(order, "public sealed interface Node { " + variants + " }");

        CompilationSubject.assertThat(compilation).succeeded();
        assertThat(warnings(compilation)).isEmpty();
    }

    @Test
    void build_warnsAboutVariantTypeVariable_theSealedTypeDoesNotBind() throws IOException {
        var order = "public record Order(Body body) {}";
        var body = "public sealed interface Body { record Part<T>(java.util.List<T> items) implements Body {} }";

        assertThat(warnings(order, body)).contains("Slice Orders: topic 'orders': a change in Order.body.items is not detected: a value of any class can be there.");
        assertThat(format(manifest(order, body), "publish.topic.0.").lines()).contains("SHAPE sample.Body.Part<?> (items:java.util.List<?>)");
    }

    @Test
    void build_warnsAboutTheCauseOfResult() {
        assertThat(warnings("public record Order(org.pragmatica.lang.Result<Leaf> outcome) {}", LEAF)).contains("Slice Orders: topic 'orders': a change in Order.outcome is not detected: the cause of a failure is written by its own class.");
    }

    @Test
    void build_warnsAboutSupertypeWithoutTypeArguments() {
        assertThat(warnings("public record Order(Items items) {}",
                            "public final class Items extends java.util.ArrayList {}")).contains("Slice Orders: topic 'orders': a change in Order.items is not detected: its supertype java.util.ArrayList is used without type arguments.");
    }

    @Test
    void build_isSilent_whenTheRawSupertypeHoldsNoContent() {
        assertThat(warnings("public record Order(Items items) {}",
                            LEAF,
                            "public final class Items extends java.util.ArrayList<Leaf> implements Comparable { public int compareTo(Object other) { return 0; } }")).isEmpty();
    }

    @Test
    void build_warnsAboutConcreteSealedClass() {
        assertThat(warnings("public record Order(Base base) {}",
                            "public sealed class Base permits Derived {}",
                            "public final class Derived extends Base {}")).contains("Slice Orders: topic 'orders': a change in Order.base is not detected: the codec of sample.Base is written by hand.",
                                                                                    "Slice Orders: topic 'orders': a change in Order.base is not detected: the codec of sample.Derived is written by hand.");
    }

    @Test
    void build_reportsEveryReason_ofOneComponent() {
        assertThat(warnings("public record Order(java.util.Map<org.pragmatica.lang.vo.Money, Object> prices) {}")).contains("Slice Orders: topic 'orders': a change in Order.prices is not detected: org.pragmatica.lang.vo.Money is written by the runtime's own codec.",
                                                                                                                            "Slice Orders: topic 'orders': a change in Order.prices is not detected: a value of any class can be there.");
    }

    @Test
    void build_warnsAboutRawTypeLowerBoundArrayAndPatch() {
        assertThat(warnings("public record Order(java.util.List raw, java.util.List<? super Leaf> lower, Leaf[] array, org.pragmatica.lang.Patch<Leaf> patch) {}",
                            LEAF)).contains("Slice Orders: topic 'orders': a change in Order.raw is not detected: it is used without type arguments.",
                                            "Slice Orders: topic 'orders': a change in Order.lower is not detected: a value of any class can be there.",
                                            "Slice Orders: topic 'orders': a change in Order.array is not detected: no codec is generated for it.",
                                            "Slice Orders: topic 'orders': a change in Order.patch is not detected: no codec is generated for it.");
    }

    @Test
    void subtypeOfRegisteredType_isNamedWithTheTypeItIsWrittenAs() throws IOException {
        var order = "public record Order(Items items) {}";
        var items = "public final class Items extends java.util.%s<Leaf> {}";
        var format = format(manifest(order, LEAF, items.formatted("ArrayList")), "publish.topic.0.");

        assertThat(format.lines()).contains("AS sample.Items java.util.List<sample.Leaf>");
        assertThat(format.fingerprint()).isNotEqualTo(fingerprint(order, LEAF, items.formatted("HashSet")));
    }

    @Test
    void tagLine_carriesTheTagTheCodecWrites() throws IOException {
        var email = "org.pragmatica.lang.vo.Email";

        assertThat(format(manifest("public record Order(" + email + " contact) {}"), "publish.topic.0.").lines()).contains("TAG " + email
                                                                                                                          + " " + SliceCodec.deterministicTag(email));
    }

    @Test
    void byteArrayStream_carriesOneFormatOnBothSides() throws IOException {
        var manifest = manifest(compileSlice("""
            @OnFeed org.pragmatica.lang.Promise<org.pragmatica.lang.Unit> onFeed(byte[] event);
            static Orders orders(@Feed org.pragmatica.aether.slice.StreamPublisher<byte[]> feed) { return null; }
            """));

        assertThat(format(manifest, "stream.publisher.0.").lines()).containsExactly("ROOT byte[]");
        assertThat(format(manifest, "reactive.0.")).isEqualTo(format(manifest, "stream.publisher.0."));
    }

    @Test
    void build_warnsAboutPublisherWithoutTypeArgument() throws IOException {
        var compilation = compileSlice("""
            @OnFeed org.pragmatica.lang.Promise<org.pragmatica.lang.Unit> onFeed(byte[] event);
            static Orders orders(@Topic org.pragmatica.aether.slice.Publisher topic, @Feed org.pragmatica.aether.slice.StreamPublisher feed) { return null; }
            """);

        assertThat(warnings(compilation)).containsExactlyInAnyOrder("Slice Orders: topic 'orders': a change in the message type is not detected: a value of any class can be there.",
                                                                    "Slice Orders: stream 'feed': a change in the message type is not detected: a value of any class can be there.");
        assertThat(format(manifest(compilation), "publish.topic.0.").lines()).containsExactly("ROOT ?");
    }

    private static void assertWarnedOnTopicAndStream(Compilation compilation, String reason) {
        assertThat(warnings(compilation)).anyMatch(warning -> isWarning(warning, "topic 'orders'", reason))
                                         .anyMatch(warning -> isWarning(warning, "stream 'feed'", reason));
    }

    private static boolean isWarning(String warning, String binding, String reason) {
        return warning.startsWith("Slice Orders: " + binding + ": a change in ") && warning.endsWith(reason);
    }

    private static MessageFormat format(Properties manifest, String prefix) {
        return MessageFormat.storedFormat(manifest.getProperty(prefix + "format.fingerprint"),
                                          manifest.getProperty(prefix + "format.lines"))
                            .getOrThrow("no format at " + prefix);
    }

    private static String fingerprint(String... types) throws IOException {
        return format(manifest(types), "publish.topic.0.").fingerprint();
    }

    private static List<String> warnings(String... types) {
        return warnings(compile(types));
    }

    private static List<String> warnings(Compilation compilation) {
        return compilation.diagnostics()
                          .stream()
                          .filter(diagnostic -> diagnostic.getKind() == Diagnostic.Kind.WARNING)
                          .map(diagnostic -> diagnostic.getMessage(Locale.ROOT))
                          .filter(message -> message.contains("a change in"))
                          .toList();
    }

    private static Properties manifest(String... types) throws IOException {
        return manifest(compile(types));
    }

    private static Properties manifest(Compilation compilation) throws IOException {
        var properties = new Properties();

        CompilationSubject.assertThat(compilation).succeeded();
        properties.load(new StringReader(compilation.generatedFile(StandardLocation.CLASS_OUTPUT,
                                                                   "META-INF/slice/Orders.manifest")
                                                    .orElseThrow()
                                                    .getCharContent(false)
                                                    .toString()));

        return properties;
    }

    private static Compilation compile(String... types) {
        return compileSlice("""
            @OnOrder org.pragmatica.lang.Promise<org.pragmatica.lang.Unit> onOrder(Order order);
            @OnFeed org.pragmatica.lang.Promise<org.pragmatica.lang.Unit> onFeed(Order order);
            static Orders orders(@Topic org.pragmatica.aether.slice.Publisher<Order> topic,
                                 @Feed org.pragmatica.aether.slice.StreamPublisher<Order> feed,
                                 @Look org.pragmatica.aether.slice.StreamAccess<Order> look) { return null; }
            """,
                            types);
    }

    private static Compilation compileSlice(String members, String... types) {
        var sources = new ArrayList<JavaFileObject>();

        for (var type : types) {
            sources.add(source(type.replaceFirst("^public (sealed interface|sealed class|final class|record|enum) (\\w+).*$",
                                                 "$2"),
                               type));
        }

        sources.add(qualifier("Topic", "Publisher", "orders"));
        sources.add(qualifier("Feed", "StreamPublisher", "feed"));
        sources.add(qualifier("Look", "StreamAccess", "feed"));
        sources.add(handler("OnOrder", "Subscriber", "orders"));
        sources.add(handler("OnFeed", "StreamSubscriber", "feed"));
        sources.add(source("Orders",
                           "@org.pragmatica.aether.slice.annotation.Slice\npublic interface Orders {\n" + members
                          + "}\n"));

        return javac().withProcessors(new SliceProcessor())
                    .compile(sources);
    }

    private static JavaFileObject qualifier(String name, String type, String config) {
        return annotation(name, type, config, "PARAMETER");
    }

    private static JavaFileObject handler(String name, String type, String config) {
        return annotation(name, type, config, "METHOD");
    }

    private static JavaFileObject annotation(String name, String type, String config, String target) {
        return source(name,
                      """
            @org.pragmatica.aether.slice.annotation.ResourceQualifier(type = org.pragmatica.aether.slice.%s.class, config = "%s")
            @java.lang.annotation.Retention(java.lang.annotation.RetentionPolicy.RUNTIME)
            @java.lang.annotation.Target(java.lang.annotation.ElementType.%s)
            public @interface %s {}
            """.formatted(type, config, target, name));
    }

    private static JavaFileObject source(String name, String body) {
        return JavaFileObjects.forSourceString("sample." + name, "package sample;\n" + body);
    }
}
