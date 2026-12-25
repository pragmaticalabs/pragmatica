/*
 *  Copyright (c) 2020-2025 Sergiy Yevtushenko.
 *
 *  Licensed under the Apache License, Version 2.0 (the "License");
 *  you may not use this file except in compliance with the License.
 *  You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 *  Unless required by applicable law or agreed to in writing, software
 *  distributed under the License is distributed on an "AS IS" BASIS,
 *  WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *  See the License for the specific language governing permissions and
 *  limitations under the License.
 */
package org.pragmatica.serialization.json.tests;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.pragmatica.json.ValueObjectModule;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.vo.Currency;
import org.pragmatica.lang.vo.Money;
import org.pragmatica.serialization.codec.CodecProcessor;
import org.pragmatica.serialization.json.JsonTypeCodec;

import javax.tools.Diagnostic;
import javax.tools.DiagnosticCollector;
import javax.tools.JavaFileObject;
import javax.tools.StandardLocation;
import javax.tools.ToolProvider;
import java.io.File;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/// The generator and the production Jackson mapper apply one value-object rule (owner rulings: value objects are
/// unwrapped when nested, and a value object document is the object of its component; one wire form). For every
/// fixture in [ValueObjectFixtures] both sides give the same verdict, the verdict is the expected one, and the
/// bytes of the fixture as a whole document agree both ways.
class ValueObjectRuleAgreementTest {
    record Fixture(String name, Object sample, boolean valueObject) {
        @Override
        public String toString() {
            return name;
        }
    }

    private static final Currency USD = Currency.currency("USD").unwrap();
    private static final Money PRICE = Money.money(new BigDecimal("10.50"), USD).unwrap();
    private static final ValueObjectFixtures.Priced PRICED = new ValueObjectFixtures.Priced(PRICE, USD, Map.of(ValueObjectFixtures.Total.total("net"), PRICE));

    private static final Fixture PRICED_FIXTURE = new Fixture("Priced", PRICED, false);

    static Stream<Fixture> fixtures() {
        return Stream.of(new Fixture("Email", new ValueObjectFixtures.Email("a@b.c"), true),
                         new Fixture("Count", new ValueObjectFixtures.Count(7), true),
                         new Fixture("Flag", new ValueObjectFixtures.Flag(true), true),
                         new Fixture("Amount", new ValueObjectFixtures.Amount(new BigDecimal("12.50")), true),
                         new Fixture("Local", new ValueObjectFixtures.Local("x"), true),
                         new Fixture("Total", new ValueObjectFixtures.Total("x"), true),
                         PRICED_FIXTURE,
                         new Fixture("TotalTags", new ValueObjectFixtures.TotalTags(List.of("a")), false),
                         new Fixture("TwoParts", new ValueObjectFixtures.TwoParts("a", "b"), false),
                         new Fixture("Tags", new ValueObjectFixtures.Tags(List.of("a", "b")), false),
                         new Fixture("WrongName", new ValueObjectFixtures.WrongName("x"), false),
                         new Fixture("WrongReturn", new ValueObjectFixtures.WrongReturn("x"), false),
                         new Fixture("WrongParams", new ValueObjectFixtures.WrongParams("x"), false),
                         new Fixture("Hidden", new ValueObjectFixtures.Hidden("x"), false));
    }

    @ParameterizedTest
    @MethodSource("fixtures")
    void generatorAndJackson_giveTheSameValueObjectVerdict(Fixture fixture) throws Exception {
        var generator = generatedCodecInterface(fixture).getDeclaredMethods();
        var generatorSaysValueObject = Arrays.stream(generator)
                                             .anyMatch(method -> method.getName().equals("parse"));

        assertEquals(fixture.valueObject(), generatorSaysValueObject, "generator verdict");
        assertEquals(fixture.valueObject(),
                     ValueObjectModule.valueObjectFactory(fixture.sample().getClass()).isPresent(),
                     "Jackson verdict");
    }

    @ParameterizedTest
    @MethodSource("fixtures")
    void generatedBytes_equalProductionMapperBytes_andEachDecodesTheOther(Fixture fixture) throws Exception {
        var codec = codec(fixture);
        var generated = codec.encode(fixture.sample());
        var jackson = Baseline.MAPPER.writeAsBytes(fixture.sample()).unwrap();

        assertEquals(new String(jackson, StandardCharsets.UTF_8), new String(generated, StandardCharsets.UTF_8));
        assertEquals(fixture.sample(), codec.decode(jackson).unwrap());
        assertEquals(fixture.sample(), Baseline.MAPPER.readBytes(generated, fixture.sample().getClass()).unwrap());
    }

    @Test
    void coreMoney_isAnObject_withItsCurrencyAsTheBareCode() throws Exception {
        assertEquals("{\"price\":{\"amount\":10.50,\"currency\":\"USD\"},\"currency\":\"USD\","
                     + "\"byLabel\":{\"net\":{\"amount\":10.50,\"currency\":\"USD\"}}}",
                     new String(codec(PRICED_FIXTURE).encode(PRICED), StandardCharsets.UTF_8));
        assertTrue(ValueObjectModule.valueObjectFactory(Currency.class).isPresent());
        assertFalse(ValueObjectModule.valueObjectFactory(Money.class).isPresent());
    }

    /// Both sides build `Money` through its factory: what it refuses is a failed decode, and trailing zeros are dropped.
    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', textBlock = """
                               {"amount":1.005,"currency":"USD"}      | more fraction digits
                               {"amount":500.5,"currency":"JPY"}      | more fraction digits
                               {"amount":1,"currency":"XAU"}          | no minor unit
                               {"amount":1e999999999,"currency":"USD"} | integer or fraction digits
                               """)
    void moneyAgainstItsInvariant_isRefusedByBothSides(String money, String reason) throws Exception {
        var document = priced(money);

        assertRefused(codec(PRICED_FIXTURE).decode(document), reason);
        assertRefused(Baseline.MAPPER.readBytes(document, ValueObjectFixtures.Priced.class), reason);
    }

    @ParameterizedTest
    @ValueSource(strings = {"{\"currency\":\"USD\"}", "{\"amount\":null,\"currency\":\"USD\"}", "{\"amount\":1}",
                            "{\"amount\":1,\"currency\":null}", "{\"amount\":1,\"currency\":\"ZZZ\"}"})
    void incompleteMoney_isRefusedByBothSides(String money) throws Exception {
        assertRefused(codec(PRICED_FIXTURE).decode(priced(money)), "");
        assertRefused(Baseline.MAPPER.readBytes(priced(money), ValueObjectFixtures.Priced.class), "");
    }

    @Test
    void moneyWithTrailingZeros_getsTheScaleOfItsCurrency_onBothSides() throws Exception {
        var document = priced("{\"amount\":500.00,\"currency\":\"JPY\"}");
        var expected = Money.money(new BigDecimal("500"), Currency.currency("JPY").unwrap()).unwrap();

        assertEquals(expected, ((ValueObjectFixtures.Priced) codec(PRICED_FIXTURE).decode(document).unwrap()).price());
        assertEquals(expected, Baseline.MAPPER.readBytes(document, ValueObjectFixtures.Priced.class).unwrap().price());
    }

    private static byte[] priced(String money) {
        return ("{\"price\":" + money + ",\"currency\":\"USD\",\"byLabel\":{}}").getBytes(StandardCharsets.UTF_8);
    }

    private static void assertRefused(Result<?> decoded, String reason) {
        decoded.onSuccess(value -> fail("accepted " + value))
               .onFailure(cause -> assertTrue(cause.message().contains(reason), cause.message()));
    }

    @Test
    void genericRecord_isRefusedByTheGenerator_andIsNoValueObjectForJackson(@TempDir Path tempDir) throws Exception {
        var source = Files.writeString(tempDir.resolve("GenericHolder.java"),
                                       """
                                       package fixture;

                                       @org.pragmatica.serialization.json.Json
                                       public record GenericHolder(org.pragmatica.serialization.json.tests.ValueObjectFixtures.Tagged<String> value) {}
                                       """);
        var errors = compileErrors(tempDir, source);

        assertTrue(errors.contains("generic record"), errors);
        assertFalse(ValueObjectModule.valueObjectFactory(ValueObjectFixtures.Tagged.class).isPresent());
    }

    // Both rules walk implemented interfaces, transitively: a Jackson annotation inherited that way refuses the type
    // in the generator and keeps the module from unwrapping it.
    @ParameterizedTest
    @ValueSource(strings = {"Labelled", "Relabelled"})
    void jacksonAnnotationOnAnImplementedInterface_isNoValueObjectOnEitherSide(String name, @TempDir Path tempDir) throws Exception {
        var source = Files.writeString(tempDir.resolve("Holder.java"),
                                       """
                                       package fixture;

                                       @org.pragmatica.serialization.json.Json
                                       public record Holder(org.pragmatica.serialization.json.tests.ValueObjectFixtures.%s value) {}
                                       """.formatted(name));
        var errors = compileErrors(tempDir, source);

        assertTrue(errors.contains("Jackson annotation @com.fasterxml.jackson.annotation.JsonIgnoreProperties on "
                                   + "org.pragmatica.serialization.json.tests.ValueObjectFixtures.Annotated"), errors);
        assertFalse(ValueObjectModule.valueObjectFactory(Class.forName(ValueObjectFixtures.class.getName() + "$" + name))
                                     .isPresent());
    }

    @SuppressWarnings("unchecked")
    private static JsonTypeCodec<Object> codec(Fixture fixture) throws Exception {
        var holder = Class.forName(ValueObjectFixtures.class.getPackageName() + ".ValueObjectFixtures_" + fixture.name() + "Json");
        var codecs = (Map<Class<?>, JsonTypeCodec<?>>) holder.getField("CODECS").get(null);

        return (JsonTypeCodec<Object>) codecs.get(fixture.sample().getClass());
    }

    private static Class<?> generatedCodecInterface(Fixture fixture) throws Exception {
        return Class.forName(ValueObjectFixtures.class.getPackageName() + ".ValueObjectFixtures_" + fixture.name()
                             + "Json$ValueObjectFixtures_" + fixture.name() + "JsonCodec");
    }

    private static String compileErrors(Path tempDir, Path source) throws Exception {
        var compiler = ToolProvider.getSystemJavaCompiler();
        var collector = new DiagnosticCollector<JavaFileObject>();

        try (var fileManager = compiler.getStandardFileManager(collector, null, StandardCharsets.UTF_8)) {
            fileManager.setLocationFromPaths(StandardLocation.CLASS_OUTPUT, List.of(Files.createDirectories(tempDir.resolve("classes"))));
            fileManager.setLocationFromPaths(StandardLocation.SOURCE_OUTPUT, List.of(Files.createDirectories(tempDir.resolve("generated"))));
            fileManager.setLocationFromPaths(StandardLocation.CLASS_PATH, testClasspath());
            var task = compiler.getTask(null, fileManager, collector, List.of("-proc:full"), null,
                                        fileManager.getJavaFileObjectsFromPaths(List.of(source)));

            task.setProcessors(List.of(new CodecProcessor()));
            task.call();
        }

        return collector.getDiagnostics()
                        .stream()
                        .filter(diagnostic -> diagnostic.getKind() == Diagnostic.Kind.ERROR)
                        .map(diagnostic -> diagnostic.getMessage(null))
                        .reduce("", (left, right) -> left + right + "\n");
    }

    private static List<Path> testClasspath() {
        var classpath = System.getProperty("surefire.test.class.path", System.getProperty("java.class.path"));

        return Arrays.stream(classpath.split(File.pathSeparator))
                     .filter(entry -> !entry.isBlank())
                     .map(Path::of)
                     .toList();
    }
}
