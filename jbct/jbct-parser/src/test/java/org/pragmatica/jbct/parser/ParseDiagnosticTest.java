package org.pragmatica.jbct.parser;

import org.junit.jupiter.api.Test;
import org.pragmatica.jbct.parser.Java25Parser.ParseError;
import org.pragmatica.lang.Cause;
import org.pragmatica.peg.diagnostic.Diagnostic;
import org.pragmatica.peg.diagnostic.Severity;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/// Pins what a parse error reports for malformed input (#3761): the position (offset and length of the
/// offending token), the message, the expected and found text, and how the parser recovers (the diagnostics that
/// follow the first one). `SourceNotParsed` in the CLI turns the first diagnostic's offset into the row and column a
/// user sees, so a change to any of these — from a peglib upgrade or a grammar edit — must be a visible test failure.
///
/// Every offset below is an absolute character offset into the source, annotated with the character found there.
class ParseDiagnosticTest {
    private static final String SYNTAX_ERROR = "syntax error";
    private static final String TRAILING_INPUT = "trailing input not consumed";

    private final Java25Parser parser = new Java25Parser();

    /// `{` at offset 18 where the parameter list expects `)`. The parser then reports the two closing braces it
    /// could not place, one diagnostic each.
    @Test
    void parse_reportsUnclosedParameterListAtTheOpeningBrace() {
        var failure = errorOf("class A { void f( { } }");

        assertThat(failure.diagnostics()).containsExactly(diagnostic(18, SYNTAX_ERROR, "')'", "{"),
                                                        diagnostic(20, TRAILING_INPUT, "end of input", "}"),
                                                        diagnostic(22, TRAILING_INPUT, "end of input", "}"));
    }

    /// The class body is never closed, so the failure sits at the end of the input (offset 21 == source length),
    /// reported as `<end-of-input>` and not as a character.
    @Test
    void parse_reportsMissingClosingBraceAtEndOfInput() {
        var source = "class A { void f() { ";
        var failure = errorOf(source);

        assertThat(failure.diagnostics()).containsExactly(diagnostic(21, SYNTAX_ERROR, "'}'", "<end-of-input>"));
        assertThat(failure.diagnostics().getFirst().offset()).isEqualTo(source.length());
    }

    /// `)` at offset 10 inside a class body that expects a member or `}`.
    @Test
    void parse_reportsStrayTokenInClassBody() {
        var failure = errorOf("class A { ) }");

        assertThat(failure.diagnostics()).containsExactly(diagnostic(10, SYNTAX_ERROR, "'}'", ")"),
                                                        diagnostic(12, TRAILING_INPUT, "end of input", "}"));
    }

    /// The class is complete at offset 24; the extra `}` at offset 25 is the only thing wrong, and it is reported
    /// as unconsumed input, not as a syntax error.
    @Test
    void parse_reportsExtraClosingBraceAsTrailingInput() {
        var failure = errorOf("class A { void f() { } } }");

        assertThat(failure.diagnostics()).containsExactly(diagnostic(25, TRAILING_INPUT, "end of input", "}"));
    }

    /// `;` at offset 18 where an initializer expression must start.
    @Test
    void parse_reportsMissingInitializerExpressionAtTheSemicolon() {
        var failure = errorOf("class A { int x = ; }");

        assertThat(failure.diagnostics()).containsExactly(diagnostic(18, SYNTAX_ERROR, "<choice>", ";"),
                                                        diagnostic(20, TRAILING_INPUT, "end of input", "}"));
    }

    /// The offset is absolute, not per line: the stray `)` on the third line sits at offset 25 of the whole source.
    @Test
    void parse_reportsOffsetsAbsoluteAcrossLines() {
        var source = "class A {\n    int x;\n    )\n}";
        var failure = errorOf(source);

        assertThat(failure.diagnostics().getFirst()).isEqualTo(diagnostic(source.indexOf(')'), SYNTAX_ERROR, "'}'", ")"));
        assertThat(source.indexOf(')')).isEqualTo(25);
    }

    /// The message names the first diagnostic in full and counts the rest.
    @Test
    void message_namesFirstDiagnosticAndCountsTheRest() {
        var failure = errorOf("class A { void f( { } }");

        assertThat(failure.message()).isEqualTo(
            "Parse failed: Diagnostic[severity=ERROR, offset=18, length=1, message=syntax error, expected=')', found={] (+2 more)");
    }

    /// A single diagnostic carries no "more" suffix.
    @Test
    void message_hasNoMoreSuffixForASingleDiagnostic() {
        var failure = errorOf("class A { void f() { } } }");

        assertThat(failure.message()).isEqualTo(
            "Parse failed: Diagnostic[severity=ERROR, offset=25, length=1, message=trailing input not consumed, expected=end of input, found=}]");
    }

    /// An error without diagnostics still has a message.
    @Test
    void message_isStillGivenWhenThereAreNoDiagnostics() {
        assertThat(new ParseError(List.of()).message()).isEqualTo("Parse failed (no diagnostics)");
    }

    private static Diagnostic diagnostic(int offset, String message, String expected, String found) {
        return new Diagnostic(Severity.ERROR, offset, 1, message, expected, found);
    }

    private ParseError errorOf(String source) {
        return parser.parse(source).fold(ParseDiagnosticTest::asParseError, ParseDiagnosticTest::unexpectedlyParsed);
    }

    private static ParseError asParseError(Cause cause) {
        return switch (cause) {
            case ParseError parseError -> parseError;
            default -> throw new AssertionError("expected a ParseError, got: " + cause.message());
        };
    }

    private static ParseError unexpectedlyParsed(Cursor root) {
        throw new AssertionError("malformed fixture parsed successfully");
    }
}
