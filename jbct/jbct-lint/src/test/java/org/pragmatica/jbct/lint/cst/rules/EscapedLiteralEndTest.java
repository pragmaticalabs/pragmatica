package org.pragmatica.jbct.lint.cst.rules;

import java.nio.file.Path;
import java.util.List;
import java.util.stream.Stream;

import org.pragmatica.jbct.lint.Diagnostic;
import org.pragmatica.jbct.lint.LintContext;
import org.pragmatica.jbct.lint.cst.CstLinter;
import org.pragmatica.jbct.shared.SourceFile;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import static org.assertj.core.api.Assertions.assertThat;


/// A string literal, text block or char literal ends at the first delimiter that is not escaped, for every rule that reads
/// source text. Only [MapperSafety] decides it.
class EscapedLiteralEndTest {
    private static List<String> rulesFor(String source) {
        return CstLinter.cstLinter(LintContext.defaultContext())
                        .lint(SourceFile.sourceFile(Path.of("Sample.java"),
                                                    source))
                        .map(diagnostics -> diagnostics.stream()
                                                       .map(Diagnostic::ruleId)
                                                       .toList())
                        .or(List.of());
    }

    @Test
    void causeArity_escapedQuoteBeforePlaceholder_countsThePlaceholder() {
        assertThat(rulesFor("""
                            package demo;
                            sealed interface RegError extends Cause {
                                record Invalid(String raw, String message) implements RegError {
                                    static final Fn1<Invalid, String> FACTORY =
                                        Causes.forOneValue("Value \\"%s\\" is invalid", Invalid::new);
                                }
                            }
                            """)).doesNotContain("JBCT-CAUSE-04");
    }

    @Test
    void causeArity_escapedDelimiterInTextBlock_countsThePlaceholder() {
        assertThat(rulesFor("""
                            package demo;
                            sealed interface RegError extends Cause {
                                record Invalid(String raw, String message) implements RegError {
                                    static final Fn1<Invalid, String> FACTORY =
                                        Causes.forOneValue(\"\"\"
                                            Value \\\"\"\" %s is invalid\"\"\", Invalid::new);
                                }
                            }
                            """)).doesNotContain("JBCT-CAUSE-04");
    }

    /// Holds with and without an escaped-quote fault: this rule only asks whether the literal is non-empty.
    @Test
    void anonymousTemplate_templateStartingWithEscapedQuote_isReported() {
        assertThat(rulesFor("""
                            package demo;
                            class Sample {
                                static final Object PLAIN = Causes.forOneValue("\\"%s\\" is invalid");
                            }
                            """)).contains("JBCT-CAUSE-07");
    }

    @Test
    void chainLength_literalEndingInEscapedBackslash_countsTheChain() {
        assertThat(rulesFor("""
                            package demo;
                            class Sample {
                                void run() {
                                    var result = of("c:\\\\").a().b().c().d().e().f();
                                }
                            }
                            """)).contains("JBCT-SEQ-01");
    }

    @Test
    void chainLength_backslashCharLiteral_countsTheChain() {
        assertThat(rulesFor("""
                            package demo;
                            class Sample {
                                void run() {
                                    var result = of('\\\\').a().b().c().d().e().f();
                                }
                            }
                            """)).contains("JBCT-SEQ-01");
    }

    @Test
    void lambdaComplexity_literalEndingInEscapedBackslash_countsTheStatements() {
        assertThat(rulesFor("""
                            package demo;
                            class Sample {
                                void run(List<String> items) {
                                    items.forEach(item -> { log("c:\\\\"); record(item); });
                                }
                            }
                            """)).contains("JBCT-LAM-01");
    }

    @Test
    void chainLength_textBlockWithALoneQuote_countsTheChain() {
        assertThat(rulesFor(member("Object run() { return of(\"\"\"\n  say \"hi\n  \"\"\").a().b().c().d().e().f(); }"))).contains("JBCT-SEQ-01");
    }

    @Test
    void chainLength_apostropheInAComment_countsTheChain() {
        assertThat(rulesFor(member("Object run() { return of(1 /* don't */).a().b().c().d().e().f(); }"))).contains("JBCT-SEQ-01");
    }

    @Test
    void chainLength_quoteInABlockComment_countsTheChain() {
        assertThat(rulesFor(member("Object run() { return of(1 /* \" */).a().b().c().d().e().f(\"x\"); }"))).contains("JBCT-SEQ-01");
    }

    @Test
    void lambdaComplexity_textBlockDelimiterInALineComment_countsTheStatements() {
        assertThat(rulesFor(member("void run(List<String> xs) { xs.forEach(x -> { // \"\"\"\n log(x); record(x); log(\"\"\"\n  hi\n  \"\"\"); }); }"))).contains("JBCT-LAM-01");
    }

    @Test
    void chainLength_callsInsideLiterals_areNotCounted() {
        assertThat(rulesFor(member("Object run() { return \".a().b().c().d().e().f()\".trim(); }"))).doesNotContain("JBCT-SEQ-01");
    }

    /// Holds before and after the move to [MapperSafety]: a bracket in a char literal opens nothing.
    @Test
    void chainLength_bracketCharLiteral_countsTheChain() {
        assertThat(rulesFor(member("Object run() { return '(' + of(1).a().b().c().d().e().f(); }"))).contains("JBCT-SEQ-01");
    }

    @Test
    void lambdaComplexity_textBlockWithALoneQuote_countsTheStatements() {
        assertThat(rulesFor(member("void run(List<String> xs) { xs.forEach(x -> { log(\"\"\"\n  say \"hi\n  \"\"\"); record(x); }); }"))).contains("JBCT-LAM-01");
    }

    @Test
    void lambdaComplexity_keywordOrSemicolonInALiteralOrComment_isNotCounted() {
        assertThat(rulesFor(member("Object run(Option<String> xs) { return xs.map(x -> of(x, \"if (a)\")); }"))).doesNotContain("JBCT-LAM-01");
        assertThat(rulesFor(member("void run(List<String> xs) { xs.forEach(x -> { log(x); /* a; b; */ }); }"))).doesNotContain("JBCT-LAM-01");
        assertThat(rulesFor(member("void run(List<String> xs) { xs.forEach(x -> { log(x, ';', \";\"); }); }"))).doesNotContain("JBCT-LAM-01");
    }

    /// A backslash at the end of a text block's line joins it with the next one; it does not end the block.
    @Test
    void textBlockLineContinuation_exposesNoContent() {
        assertThat(rulesFor(member("Object run() { return of(\"\"\"\n  one \\\n  (null)\n  \"\"\"); }"))).doesNotContain("JBCT-RET-08");
    }

    /// `~` stands for a char literal; the code after it is reported whatever character it holds.
    static Stream<Arguments> codeAfterACharLiteral() {
        return Stream.of(Arguments.of("JBCT-RET-08", member("void run() { call(~, null, \"x\"); }")),
                         Arguments.of("JBCT-TOT-01",
                                      member("Object run(Option<List<String>> xs) { return xs.map(v -> check(~) ? v.getFirst() : \"x\"); }")),
                         Arguments.of("JBCT-TOT-02",
                                      member("Object run(Option<List<String>> xs) { return xs.map(Sample::first); }\n"
                                            + "    static String first(List<String> v) { return check(~) ? v.getFirst() : \"x\"; }")),
                         Arguments.of("JBCT-STY-03",
                                      member("Object run() { return call(~, com.acme.Foo.bar(), \"x\"); }")),
                         Arguments.of("JBCT-IO-02",
                                      member("Object run() { return call(~, Promise.lift(X::new, () -> 1), \"x\"); }")),
                         Arguments.of("JBCT-IO-04",
                                      """
                                      package com.acme.checkout;
                                      import org.pragmatica.lang.UseCase;
                                      import com.acme.checkout.io.JooqOrders;
                                      @UseCase
                                      interface Checkout {
                                          String execute(String request);
                                          static Checkout wired() {
                                              return wire(~, JooqOrders.jooqOrders(), "x");
                                          }
                                      }
                                      """),
                         Arguments.of("JBCT-CAUSE-07",
                                      member("static final Object PLAIN = pair(~, Causes.forOneValue(\"Bad %s\"));")),
                         Arguments.of("JBCT-STAGE-01",
                                      member("Object run(Ctx c) { return call(~, c.request().request().request().id(), \"x\"); }")));
    }

    /// `~` stands for a char literal; the string after it is no code whatever character the literal holds.
    static Stream<Arguments> stringAfterACharLiteral() {
        return Stream.of(Arguments.of("JBCT-RET-08", member("void run() { call(~, \"a\", \"(null)\"); }")),
                         Arguments.of("JBCT-TOT-01",
                                      member("Object run(Option<String> xs) { return xs.map(v -> check(~) ? \"a\" : \" throw \"); }")),
                         Arguments.of("JBCT-STY-03", member("Object run() { return call(~, \"a\", \"com.acme.Foo\"); }")),
                         Arguments.of("JBCT-IO-02", member("Object run() { return call(~, \"a\", \"lift(x)\"); }")),
                         Arguments.of("JBCT-REC-01",
                                      member("Object run(Promise<String> p) { return p.recover(e -> of(~)); // design-out: \"none\"\n    }")));
    }

    @ParameterizedTest
    @MethodSource("codeAfterACharLiteral")
    void quoteCharLiteral_hidesNoFinding(String rule, String template) {
        CHAR_LITERALS.forEach(literal -> assertThat(reports(rule, template, literal)).as(literal)
                                                   .isTrue());
    }

    @ParameterizedTest
    @MethodSource("stringAfterACharLiteral")
    void quoteCharLiteral_exposesNoStringContent(String rule, String template) {
        CHAR_LITERALS.forEach(literal -> assertThat(reports(rule, template, literal)).as(literal)
                                                   .isFalse());
    }

    private static final List<String> CHAR_LITERALS = List.of("'q'", "'\"'", "'\\\"'", "'\\''", "'\\\\'", "'\\u0041'");

    private static boolean reports(String rule, String template, String literal) {
        return ! IoFixtures.findings(rule,
                                     IoFixtures.rooted("com.acme"),
                                     template.replace("~", literal))
                           .isEmpty();
    }

    private static String member(String code) {
        return "package com.acme.orders;\nclass Sample {\n    " + code + "\n}\n";
    }
}
