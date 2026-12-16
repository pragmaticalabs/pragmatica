package org.pragmatica.jbct.format.flow;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.stream.Collectors;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.pragmatica.jbct.format.FormatterConfig;
import org.pragmatica.jbct.parser.v6.Java25Lexer;
import org.pragmatica.jbct.shared.SourceFile;

import static org.assertj.core.api.Assertions.assertThat;

/// The layout invariants of the formatter (#3803): its output is a function of the syntax tree, never of the column
/// the input happened to use, and it is stable. Three enforcers, each driven over every `.java` under `jbct/` (the
/// bounded walk of [FlowJbctCorpusTest], which includes the lint `RuleFixtures.java`) and, separately, over
/// `RuleFixtures.java` alone:
///
/// 1. column independence: `format(shift(x, k)) == format(x)`, where `shift` moves EVERY line right by `k` columns,
///    own-line comments and the lines of text blocks included;
/// 2. idempotence: `format(format(x)) == format(x)`;
/// 3. text-block value preserved: the value of every text block (opener, body and closer move together; the literal is
///    parsed before and after) is the same in the output as in the input.
class FlowLayoutInvariantsTest {
    private static final FlowFormatter FORMATTER = FlowFormatter.flowFormatter(FormatterConfig.defaultConfig());
    private static final int[] SHIFTS = {1, 3, 8};
    private static final int REPORTED = 8;
    private static final String FIXTURES = "RuleFixtures.java";

    private static List<Path> corpus;

    @BeforeAll
    static void walk() throws IOException {
        corpus = FlowJbctCorpusTest.jbctSources();
    }

    // --- (1) column independence

    @Test
    void ruleFixtures_formatIsIndependentOfInputColumn() throws IOException {
        assertThat(columnDependence(List.of(fixtures()))).as("RuleFixtures.java: format(shift(x, k)) differs from format(x)")
                                                          .isEmpty();
    }

    @Test
    void jbctCorpus_formatIsIndependentOfInputColumn() {
        assertThat(columnDependence(corpus)).as("files whose format depends on the input column")
                                            .isEmpty();
    }

    // --- (2) idempotence

    @Test
    void ruleFixtures_formatIsIdempotent() throws IOException {
        assertThat(notIdempotent(List.of(fixtures()))).as("RuleFixtures.java: format(format(x)) differs from format(x)")
                                                      .isEmpty();
    }

    @Test
    void jbctCorpus_formatIsIdempotent() {
        assertThat(notIdempotent(corpus)).as("files whose second pass differs from the first")
                                         .isEmpty();
    }

    // --- (3) text-block value

    @Test
    void ruleFixtures_textBlockValuesArePreserved() throws IOException {
        assertThat(valueChanged(List.of(fixtures()))).as("RuleFixtures.java: text-block values changed")
                                                     .isEmpty();
    }

    @Test
    void jbctCorpus_textBlockValuesArePreserved() {
        assertThat(valueChanged(corpus)).as("files with a text block whose value the formatter changed")
                                        .isEmpty();
    }

    @Test
    void textBlock_closerLeftOfBody_keepsItsValueWhenTheOpenerLineMoves() {
        var source = "class A {\n"
                     + "        String s = \"\"\"\n"
                     + "                  body\n"
                     + "              \"\"\";\n"
                     + "}\n";
        var formatted = format(source);

        assertThat(textBlockValues(source)).containsExactly("    body\n");
        assertThat(textBlockValues(formatted)).as("value after formatting:%n%s", formatted)
                                              .containsExactly("    body\n");
        assertThat(format(shift(source, 5))).as("column independence of the same input")
                                            .isEqualTo(formatted);
    }

    @Test
    void textBlock_closerLeftOfBodyInArguments_keepsItsValueAndMovesAsOne() {
        var source = "class A {\n"
                     + "    Object f() {\n"
                     + "        return List.of(\n"
                     + "                       // own-line comment\n"
                     + "                       g(\"a\", 1,\n"
                     + "                         \"\"\"\n"
                     + "                         one\n"
                     + "                           two\n"
                     + "                       \"\"\"));\n"
                     + "    }\n"
                     + "}\n";
        var formatted = format(source);

        assertThat(textBlockValues(formatted)).as("value after formatting:%n%s", formatted)
                                              .isEqualTo(textBlockValues(source));
        assertThat(format(shift(source, 7))).as("column independence of the same input")
                                            .isEqualTo(formatted);
        assertThat(format(formatted)).as("idempotence of the same input")
                                     .isEqualTo(formatted);
    }

    // --- machinery

    private static Path fixtures() {
        return corpus.stream()
                     .filter(path -> path.getFileName()
                                         .toString()
                                         .equals(FIXTURES))
                     .findFirst()
                     .orElseThrow(() -> new AssertionError(FIXTURES + " is not in the walk"));
    }

    private static List<String> columnDependence(List<Path> files) {
        var problems = new ArrayList<String>();

        for (var file : files) {
            var source = read(file);
            var base = format(source);

            for (int k : SHIFTS) {
                var shifted = format(shift(source, k));

                if (!shifted.equals(base)) {
                    problems.add(file.getFileName() + " k=" + k + ": " + firstDifference(base, shifted));
                }
            }
        }
        return report(problems);
    }

    private static List<String> notIdempotent(List<Path> files) {
        return report(files.stream()
                           .map(file -> idempotenceProblem(read(file)))
                           .filter(text -> !text.isEmpty())
                           .toList());
    }

    private static String idempotenceProblem(String source) {
        var first = format(source);
        var second = format(first);

        return second.equals(first)
               ? ""
               : firstDifference(first, second);
    }

    private static List<String> valueChanged(List<Path> files) {
        var problems = new ArrayList<String>();

        for (var file : files) {
            var source = read(file);
            var before = textBlockValues(source);
            var after = textBlockValues(format(source));

            if (!before.equals(after)) {
                problems.add(file.getFileName() + ": " + before.size() + " text blocks before, " + after.size() + " after, "
                             + "first changed value " + firstChangedValue(before, after));
            }
        }
        return report(problems);
    }

    private static String firstChangedValue(List<String> before, List<String> after) {
        for (int i = 0; i < Math.min(before.size(), after.size()); i++) {
            if (!before.get(i)
                       .equals(after.get(i))) {
                return "#" + i + " " + before.get(i)
                                             .strip() + " -> " + after.get(i)
                                                                      .strip();
            }
        }
        return "none";
    }

    /// The count and the first few problems, so the failing assertion names the count and where to look.
    private static List<String> report(List<String> problems) {
        return problems.isEmpty()
               ? problems
               : List.of(problems.size() + " problem(s), first " + Math.min(REPORTED, problems.size()) + ": "
                         + problems.stream()
                                   .limit(REPORTED)
                                   .collect(Collectors.joining(" | ")));
    }

    /// The first line on which the two texts differ, both sides shown.
    private static String firstDifference(String expected, String actual) {
        var left = expected.split("\n", -1);
        var right = actual.split("\n", -1);

        for (int i = 0; i < Math.min(left.length, right.length); i++) {
            if (!left[i].equals(right[i])) {
                return "line " + (i + 1) + " [" + left[i] + "] vs [" + right[i] + "]";
            }
        }
        return "length " + left.length + " vs " + right.length;
    }

    /// Moves every non-blank line right by `columns`: comments and the lines of a text block move with the code, so
    /// the value of every text block stays the same.
    static String shift(String text, int columns) {
        var pad = " ".repeat(columns);

        return Arrays.stream(text.split("\n", -1))
                               .map(line -> line.isBlank()
                                            ? line
                                            : pad + line)
                               .collect(Collectors.joining("\n"));
    }

    private static String read(Path file) {
        try {
            return Files.readString(file);
        } catch (IOException e) {
            throw new AssertionError("cannot read " + file, e);
        }
    }

    /// The formatted text, or the refusal text when the formatter refuses (a refusal is a difference too).
    private static String format(String text) {
        return FORMATTER.format(SourceFile.sourceFile(Path.of("T.java"), text))
                        .fold(cause -> "REFUSED: " + cause.message(), ok -> ok.content());
    }

    /// The value of every text block of `text`, in order: the literal is lexed by the parser's lexer, the opener line
    /// and the closing delimiter are cut off, and the content is stripped of incidental indentation and unescaped as
    /// the language defines.
    static List<String> textBlockValues(String text) {
        var tokens = Java25Lexer.lex(text);
        var values = new ArrayList<String>();

        for (int i = 0; i < tokens.count(); i++) {
            var token = tokens.textAt(i)
                              .toString();

            if (!tokens.isTrivia(i) && token.startsWith("\"\"\"") && token.contains("\n")) {
                var content = token.substring(token.indexOf('\n') + 1, token.length() - 3);

                values.add(content.stripIndent()
                                  .translateEscapes());
            }
        }
        return values;
    }
}
