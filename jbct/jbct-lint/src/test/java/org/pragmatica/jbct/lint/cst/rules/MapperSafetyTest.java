package org.pragmatica.jbct.lint.cst.rules;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.function.UnaryOperator;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.IntStream;

import org.pragmatica.testlogging.SourceWalk;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;


/// Source-masking helpers shared by the mapper-safety rule family ([MapperSafety#blankStrings],
/// [MapperSafety#blankNonCode], [MapperSafety#maskForOps]).
///
/// The huge-literal cases are the #540 regression. The literal regex used to compile
/// its bulk alternatives to a `Loop` node that recurses once per *character*, so masking a literal
/// longer than ~7250 characters overflowed the stack — the 7481-character scaffold text block in
/// `SliceProjectInitializer` is what took `jbct score jbct` down. Possessive matching makes the
/// depth proportional to the number of `"` / `\` characters instead of the literal's length.
///
/// The masking runs on a thread with an explicit 1 MB stack rather than on the default one: the
/// macOS main thread gets the 8 MB process stack, which is generous enough to hide a regression,
/// and a fixed budget keeps the test a real sensor no matter what `-Xss` the JVM was started with.
/// Measured budget at 1 MB: the fixed pattern tolerates ~750 quotes inside a 12 000-character text
/// block, so the 200-quote case below carries roughly a 3.7x margin, while every case here
/// overflows with the pre-fix pattern.
class MapperSafetyTest {
    /// Far past the ~7250-character limit measured for the pre-fix pattern.
    private static final int HUGE = 12_000;
    private static final int SMALL_STACK = 1024 * 1024;

    /// The regex the plain scan replaced (#4392), kept as the reference for what a literal is: a text block, a string or a
    /// char literal. Only short inputs are safe.
    private static final Pattern LITERAL_REFERENCE = Pattern.compile("\"\"\"(?:[^\"\\\\]++|\\\\(?s:.)|\"(?!\"\"))*\"\"\""
                                                                    + "|\"(?:[^\"\\\\\\n]++|\\\\[^\\n])*\""
                                                                    + "|'(?:[^'\\\\\\n]|\\\\[^\\n](?:[^'\\\\\\n]|\\\\[^\\n])*)'");

    private static final Pattern TOKEN_REFERENCE = Pattern.compile(LITERAL_REFERENCE.pattern()
                                                                  + "|" + MapperSafety.COMMENT.pattern(),
                                                                   Pattern.DOTALL);

    /// Filler is `z` so that `contains` assertions are not satisfied by the surrounding `var` /
    /// `drop()` scaffolding.
    private static final String HUGE_BODY = "z".repeat(HUGE);
    /// 12 000 characters carrying 200 interior quotes — long enough to have overflowed before the
    /// fix, quote-dense enough to exercise the `"(?!"")` alternative that still costs one iteration
    /// per quote.
    private static final String QUOTED_BODY = ("z".repeat(59) + "\"").repeat(200);

    @Test
    void blankStrings_hugeTextBlock_completesWithoutStackOverflow() throws Exception {
        var masked = onSmallStack(MapperSafety::blankStrings, hugeTextBlock(HUGE_BODY));

        assertFalse(masked.contains("z"), "text-block content must be blanked");
    }

    @Test
    void blankStrings_hugeTextBlock_keepsSurroundingCodeIntact() throws Exception {
        var masked = onSmallStack(MapperSafety::blankStrings, hugeTextBlock(HUGE_BODY));

        assertTrue(masked.startsWith("var x = "), "code before the literal must survive");
        assertTrue(masked.endsWith("; drop();"), "code after the literal must survive");
    }

    @Test
    void blankNonCode_hugeTextBlock_preservesOffsetsAndNewlines() throws Exception {
        var source = hugeTextBlock(HUGE_BODY);
        var masked = onSmallStack(MapperSafety::blankNonCode, source);

        assertEquals(source.length(), masked.length(), "offsets must stay aligned");
        assertEquals(newlineOffsets(source), newlineOffsets(masked), "line numbering must stay aligned");
    }

    @Test
    void maskForOps_hugeTextBlock_fillsLiteralWithHash() throws Exception {
        var source = hugeTextBlock(HUGE_BODY);
        var masked = onSmallStack(MapperSafety::maskForOps, source);

        assertEquals(source.length(), masked.length(), "offsets must stay aligned");
        assertEquals(newlineOffsets(source), newlineOffsets(masked), "line numbering must stay aligned");
        assertFalse(masked.contains("z"), "text-block content must be masked");
        assertTrue(masked.contains("#"), "masked literal must use the non-space fill");
    }

    @Test
    void blankNonCode_hugeTextBlockWithInteriorQuotes_completesWithoutStackOverflow() throws Exception {
        var source = hugeTextBlock(QUOTED_BODY);
        var masked = onSmallStack(MapperSafety::blankNonCode, source);

        assertFalse(masked.contains("z"), "interior quotes must not terminate the text block");
        assertEquals(source.length(), masked.length(), "offsets must stay aligned");
    }

    @Test
    void blankStrings_hugeSingleLineLiteral_completesWithoutStackOverflow() throws Exception {
        var masked = onSmallStack(MapperSafety::blankStrings, "var x = \"" + HUGE_BODY + "\"; drop();");

        assertFalse(masked.contains("z"), "literal content must be blanked");
        assertTrue(masked.endsWith("; drop();"), "code after the literal must survive");
    }

    @Test
    void containsPartialOperation_hugeTextBlockHidingThrow_reportsNothing() throws Exception {
        var source = hugeTextBlock("throw new IllegalStateException(); ".repeat(HUGE / 35));

        assertEquals("false",
                     onSmallStack(MapperSafetyTest::partialOperation, source),
                     "a partial op inside a literal must not be reported");
    }

    @Test
    void blankStrings_escapedQuotes_blanksWholeLiteral() {
        var masked = MapperSafety.blankStrings("var x = \"he said \\\"hi\\\"\"; drop();");

        assertFalse(masked.contains("said"), "escaped-quote literal must be blanked as one unit");
        assertTrue(masked.endsWith("; drop();"), "code after the literal must survive");
    }

    @Test
    void blankStrings_textBlockWithInnerQuotes_blanksWholeLiteral() {
        var masked = MapperSafety.blankStrings("var x = \"\"\"\nsay \"\" now\n\"\"\"; drop();");

        assertFalse(masked.contains("say"), "inner quotes must not terminate the text block");
        assertTrue(masked.endsWith("; drop();"), "code after the literal must survive");
    }

    @Test
    void blankNonCode_literalAndComment_blanksBothAndKeepsLength() {
        var source = "var x = \"lit\"; // note \"quoted\"\ndrop();";
        var masked = MapperSafety.blankNonCode(source);

        assertEquals(source.length(), masked.length(), "offsets must stay aligned");
        assertFalse(masked.contains("lit"), "literal must be blanked");
        assertFalse(masked.contains("note"), "comment must be blanked");
        assertTrue(masked.endsWith("drop();"), "code after the comment must survive");
    }

    @Test
    void maskForOps_stringArgument_keepsParenthesesNonEmpty() {
        var masked = MapperSafety.maskForOps("map.get(\"key\")");

        assertFalse(masked.contains("get()"), "a string argument must not look like empty parens");
        assertTrue(masked.contains("#"), "a string argument must be masked as present-but-opaque");
    }

    @Test
    void masks_quoteInAComment_opensNoLiteral() {
        var source = "f(/* \" */ first, \"x\"); // \"\"\"\nsecond(); t(\"\"\"\n  body\n  \"\"\");";

        for (UnaryOperator<String> masker : List.<UnaryOperator<String>> of(MapperSafety::blankNonCode,
                                                                            MapperSafety::maskForOps,
                                                                            MapperSafety::collapseLiterals)) {
            var masked = masker.apply(source);

            assertTrue(masked.contains("first"), masked);
            assertTrue(masked.contains("second();"), masked);
        }
    }

    /// The masks try the regex only where a quote or a slash stands (#4336); the plain `find()` loop below is what they replaced.
    @ParameterizedTest
    @ValueSource(strings = {"", "no quote and no slash", "\"\"", "a(\"x\")/b/\"y\"", "\"unterminated\nnext(\"closed\")", "\"\"\"\n text \"inner\" \"\" \\\"\"\" more\n\"\"\"; \"after\"", "\"\"\"\n never closed \"x\"", "'\"' + \"s\" + '\"'", "\"back\\\\\" + \"slash\\\"d\"", "a / b / c // tail / \"quoted\"\nnext /* block\n * \"q\" // x\n */ end /", "/* never closed\n // line\n code", "/**/ /***/ / * not a comment */ //", "url(\"http://x/y\") /* \"half */ + \"half\"", "//\r\n/*\r\n*/\"\\\r\"", "\"a\\\n\" // \"b\\\n\"", "\"\"\"\n a \\\n b\n\"\"\" + \"c\\\r\" /* d */", "\"\"\"\n ends in a backslash \\", "\"\\", "f('\"', \"a\", '\\'', '\\\\', '\\u0041', ';')", "'", "'\\", "''", "'a", "'\n'", "it's \"a\" isn't", "/* don't */ \"x\" // 'q'", "f(/* \" */ a, \"x\")", "// \"\"\"\nrun(); \"\"\"\n x\n \"\"\"", "/* '\"' */ \"// y\" z"})
    void masks_equalPlainRegexScan_forLiteralsAndCommentsInEveryForm(String source) {
        assertMasksEqualPlainScan(source);
    }

    @Test
    void masks_equalPlainRegexScan_forEverySourceOfThisModule() throws IOException {
        var sources = SourceWalk.files(Path.of("src"))
                                .stream()
                                .filter(file -> file.toString()
                                                    .endsWith(".java"))
                                .toList();

        assertTrue(sources.size() > 100, "walk is not vacuous");
        for (var file : sources) {
            assertMasksEqualPlainScan(Files.readString(file));
        }
    }

    @ParameterizedTest
    @ValueSource(ints = {3_000, 100_000})
    void masks_surviveALiteralOfManyEscapes_onASmallStack(int escapes) throws Exception {
        var body = "\\n".repeat(escapes);

        for (var literal : List.of("\"" + body + "\"", "\"\"\"\n" + body + "\n\"\"\"")) {
            var source = "var x = " + literal + "; // tail\n";

            assertFalse(onSmallStack(MapperSafety::blankStrings, source).contains("\\n"));
            assertFalse(onSmallStack(MapperSafety::maskForOps, source).contains("tail"));
            assertTrue(onSmallStack(MapperSafety::commentsOnly, source).contains("// tail"));
            assertTrue(onSmallStack(MapperSafety::collapseLiterals, source).length() < 30);
        }
    }

    @Test
    void masks_keepTheLength_andEqualThePlainScan_withCharactersOutsideTheBasicPlane() {
        var face = "\uD83D\uDE00";
        var source = "class A\uD835\uDD38 { /* " + face
                   + " */\r\n  String s = \"" + face.repeat(20)
                   + "\";\n"
                   + "  String t = \"\"\"\n    " + face
                   + "\n    \"\"\"; char c = '\\''; } // tail " + face
                   + "\n";

        for (UnaryOperator<String> masker : List.<UnaryOperator<String>> of(MapperSafety::blankNonCode,
                                                                            MapperSafety::maskForOps,
                                                                            MapperSafety::commentsOnly,
                                                                            MapperSafety::blankStrings,
                                                                            MapperSafety::blankComments)) {
            assertEquals(source.length(),
                         masker.apply(source).length());
        }

        assertMasksEqualPlainScan(source);
    }

    private static void assertMasksEqualPlainScan(String source) {
        assertEquals(commentsByRegex(source), MapperSafety.commentsOnly(source));
        assertEquals(collapsedByRegex(source), MapperSafety.collapseLiterals(source));
        assertEquals(plainFill(source, Optional.of(' '), Optional.empty()), MapperSafety.blankStrings(source));
        assertEquals(plainFill(source, Optional.empty(), Optional.of(' ')), MapperSafety.blankComments(source));
        assertEquals(plainFill(source, Optional.of(' '), Optional.of(' ')), MapperSafety.blankNonCode(source));
        assertEquals(plainFill(source, Optional.of('#'), Optional.of(' ')), MapperSafety.maskForOps(source));
    }

    /// Literals and comments are matched by ONE pattern, so whichever starts first owns what follows.
    private static String plainFill(String code, Optional<Character> literalFill, Optional<Character> commentFill) {
        return TOKEN_REFERENCE.matcher(code)
                              .replaceAll(match -> Matcher.quoteReplacement(filled(match.group(),
                                                                                   match.group().startsWith("/")
                                                                                   ? commentFill
                                                                                   : literalFill)));
    }

    private static String filled(String token, Optional<Character> fill) {
        return fill.map(c -> blankedCharByChar(token, c))
                   .orElse(token);
    }

    private static String commentsByRegex(String code) {
        var sb = new StringBuilder(blankedCharByChar(code, ' '));
        var tokens = TOKEN_REFERENCE.matcher(code);

        while (tokens.find()) {
            if (tokens.group().startsWith("/")) {
                sb.replace(tokens.start(), tokens.end(), tokens.group());
            }
        }

        return sb.toString();
    }

    /// A regex `replaceAll` counts code points and would shorten a surrogate pair.
    private static String blankedCharByChar(String code, char fill) {
        var chars = code.toCharArray();

        for (int i = 0; i < chars.length; i++) {
            if (chars[i] != '\n' && chars[i] != '\r') {
                chars[i] = fill;
            }
        }

        return String.valueOf(chars);
    }

    private static String collapsedByRegex(String code) {
        return TOKEN_REFERENCE.matcher(code)
                              .replaceAll(match -> Matcher.quoteReplacement(match.group().startsWith("/")
                                                                            ? match.group()
                                                                            : emptied(match.group())));
    }

    private static String emptied(String literal) {
        return literal.startsWith("'")
               ? "''"
               : literal.startsWith("\"\"\"")
                 ? "\"\"\"\"\"\""
                 : "\"\"";
    }

    private static String partialOperation(String source) {
        return String.valueOf(MapperSafety.containsPartialOperation(source));
    }

    private static String hugeTextBlock(String body) {
        return "var x = \"\"\"\n" + body + "\n\"\"\"; drop();";
    }

    private static List<Integer> newlineOffsets(String text) {
        return IntStream.range(0,
                               text.length())
                        .filter(i -> text.charAt(i) == '\n')
                        .boxed()
                        .toList();
    }

    /// Runs `masker` on a thread with a fixed, deliberately small stack so per-character regex
    /// recursion fails loudly instead of hiding inside a generous default stack.
    private static String onSmallStack(UnaryOperator<String> masker, String source) throws Exception {
        var result = new String[1];
        var failure = new Throwable[1];
        var thread = new Thread(null, () -> result[0] = masker.apply(source), "small-stack", SMALL_STACK);

        thread.setUncaughtExceptionHandler((ignored, error) -> failure[0] = error);
        thread.start();
        thread.join();
        assertNull(failure[0], () -> "masking must not blow the stack, but got: " + failure[0]);

        return result[0];
    }
}
