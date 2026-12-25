package org.pragmatica.config.toml;

import java.util.stream.Stream;

import org.pragmatica.lang.Cause;

import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.fail;
import static org.junit.jupiter.api.DynamicTest.stream;
import static org.junit.jupiter.api.Named.named;


/// The client text of a TOML refusal names the line and what was expected there, and never repeats text of the file: a value, a key
/// or a table name. `message()` names the key or the table for the operator who holds the file, and never quotes a value or a line.
class TomlErrorClientTextTest {
    private static final String PLANTED = "planted-text";

    @TestFactory
    Stream<DynamicTest> everyRefusal_clientTextNamesTheLine_neverTheText() {
        return stream(Stream.of(named("syntax error", TomlError.syntaxError(7, PLANTED)),
                                named("invalid value", TomlError.invalidValue(7, "integer")),
                                named("duplicate key", TomlError.duplicateKey(7, PLANTED)),
                                named("duplicate section", TomlError.duplicateSection(7, PLANTED)),
                                named("invalid escape", TomlError.invalidEscapeSequence(7)),
                                named("invalid surrogate", TomlError.invalidSurrogate(7)),
                                named("table type mismatch", TomlError.tableTypeMismatch(7, PLANTED, "regular table")),
                                named("dotted key conflict", TomlError.dottedKeyConflict(7, PLANTED, PLANTED + ".path"))),
                      TomlErrorClientTextTest::assertNamesTheLineOnly);
    }

    @TestFactory
    Stream<DynamicTest> refusalsOfAName_messageKeepsTheName() {
        return stream(Stream.of(named("duplicate key", TomlError.duplicateKey(7, PLANTED)),
                                named("duplicate section", TomlError.duplicateSection(7, PLANTED)),
                                named("table type mismatch", TomlError.tableTypeMismatch(7, PLANTED, "regular table")),
                                named("dotted key conflict", TomlError.dottedKeyConflict(7, PLANTED, PLANTED + ".path"))),
                      cause -> assertThat(cause.message()).contains(PLANTED));
    }

    @Test
    void parsedDocument_malformedLine_neitherTextQuotesIt() {
        Cause cause = TomlParser.parse("\n\n\n\n\n\n" + PLANTED + "\n").fold(refused -> refused, _ -> fail("must refuse"));

        assertNamesTheLineOnly(cause);
        assertThat(cause.message()).contains("line 7").doesNotContain(PLANTED);
    }

    /// The key is the name the reader asked for; the section is text of the file.
    @Test
    void wrongTypedRead_clientTextNamesTheKeyAndTheType_neverTheSectionOrTheValue() {
        var doc = TomlParser.parse("""
            [keys.%s]
            port = "%s"
            """.formatted(PLANTED, PLANTED)).unwrap();

        doc.getInt("keys." + PLANTED, "port");
        doc.requireNoTypeMismatches()
           .onSuccess(_ -> fail("a wrong-typed read must refuse"))
           .onFailure(cause -> assertThat(cause.clientMessage()).contains("port: expected integer").doesNotContain(PLANTED));
    }

    private static void assertNamesTheLineOnly(Cause cause) {
        assertThat(cause.clientMessage()).contains("line 7").doesNotContain(PLANTED);
    }
}
