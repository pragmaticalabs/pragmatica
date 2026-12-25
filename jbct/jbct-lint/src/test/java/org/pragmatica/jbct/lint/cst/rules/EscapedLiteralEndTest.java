package org.pragmatica.jbct.lint.cst.rules;

import java.nio.file.Path;
import java.util.List;

import org.pragmatica.jbct.lint.Diagnostic;
import org.pragmatica.jbct.lint.LintContext;
import org.pragmatica.jbct.lint.cst.CstLinter;
import org.pragmatica.jbct.shared.SourceFile;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;


/// A string or char literal ends at the first delimiter that is not escaped, for every rule that reads source text.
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
}
