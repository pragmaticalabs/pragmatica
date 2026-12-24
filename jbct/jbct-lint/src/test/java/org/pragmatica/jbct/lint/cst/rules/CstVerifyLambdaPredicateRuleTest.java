package org.pragmatica.jbct.lint.cst.rules;

import java.nio.file.Path;
import java.util.List;

import org.pragmatica.jbct.lint.Diagnostic;
import org.pragmatica.jbct.lint.DiagnosticSeverity;
import org.pragmatica.jbct.lint.LintConfig;
import org.pragmatica.jbct.lint.LintContext;
import org.pragmatica.jbct.lint.cst.CstLinter;
import org.pragmatica.jbct.shared.SourceFile;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.fail;

/// JBCT-UTIL-03 (#3007): a lambda passed as the PREDICATE argument of `Verify.ensure*` whose body is exactly a
/// `Verify.Is` catalog predicate. The finding names the predicate; a lambda that does anything the catalog
/// predicate does not (a captured bound, another constant, a conjunction) is silent.
class CstVerifyLambdaPredicateRuleTest {
    private static final String RULE_ID = "JBCT-UTIL-03";

    private CstLinter linter;

    @BeforeEach
    void setUp() {
        linter = CstLinter.cstLinter(LintContext.defaultContext());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|',
               value = {"int|v -> v > 0|positive",
                        "int|id -> id > 0|positive",
                        "int|v -> 0 < v|positive",
                        "long|v -> v > 0L|positive",
                        "int|v -> v >= 0|nonNegative",
                        "int|(int v) -> v >= 0|nonNegative",
                        "int|v -> v < 0|negative",
                        "int|v -> v <= 0|nonPositive",
                        "BigDecimal|a -> a.compareTo(BigDecimal.ZERO) >= 0|nonNegative",
                        "BigDecimal|a -> a.compareTo(BigDecimal.ZERO) > 0|positive",
                        "String|s -> !s.isBlank()|notBlank",
                        "String|s -> s.isBlank()|blank",
                        "String|s -> !s.isEmpty()|notEmpty",
                        "String|s -> s.isEmpty()|empty",
                        "String|s -> s != null && !s.isBlank()|present",
                        "String|s -> s != null|notNull",
                        "String|s -> s.matches(\"\\\\d{3}\")|matches"})
    void verifyLambdaPredicate_namesTheCatalogPredicate_forEveryDuplicatedShape(String type, String lambda, String predicate) {
        assertEquals(List.of("Lambda duplicates Verify.Is::" + predicate),
                     messages(type, "Verify.ensure(value, " + lambda + ")"));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|',
               value = {"ensureOption|Option<Integer>|v -> v >= 0",
                        "ensureSome|Option<Integer>|v -> v > 0"})
    void verifyLambdaPredicate_firesOnEveryEnsureEntryPoint(String entry, String type, String lambda) {
        assertEquals(1, messages(type, "Verify." + entry + "(value, " + lambda + ")").size());
    }

    @Test
    void verifyLambdaPredicate_firesWhenAFailureCauseFollowsThePredicate() {
        assertEquals(List.of("Lambda duplicates Verify.Is::positive"),
                     messages("int", "Verify.ensure(value, v -> v > 0, cause)"));
    }

    @Test
    void verifyLambdaPredicate_firesOnAStaticallyImportedEnsure() {
        assertEquals(List.of("Lambda duplicates Verify.Is::nonNegative"),
                     messagesOf(source("import static org.pragmatica.lang.Verify.ensure;\n", "int", "ensure(value, v -> v >= 0)")));
    }

    @Test
    void verifyLambdaPredicate_staysSilent_onABareEnsureWithoutTheStaticImport() {
        assertEquals(List.of(), messages("int", "ensure(value, v -> v >= 0)"));
    }

    @Test
    void verifyLambdaPredicate_staysSilent_onAnotherTypesEnsure() {
        assertEquals(List.of(), messages("int", "Checks.ensure(value, v -> v >= 0)"));
    }

    /// The breaker input: a lambda that captures a variable is not a catalog predicate.
    @ParameterizedTest
    @CsvSource(delimiter = '#',
               value = {"int#v -> v > limit",
                        "int#v -> v >= limit",
                        "int#v -> v > 5",
                        "int#v -> v > 0.5",
                        "int#v -> v > 0 && v < 100",
                        "int#v -> v > 0 || v < -5",
                        "int#v -> v != 0",
                        "int#v -> other > 0",
                        "int#v -> Math.abs(v) > 0",
                        "BigDecimal#a -> a.compareTo(BigDecimal.ONE) >= 0",
                        "BigDecimal#a -> a.compareTo(floor) >= 0",
                        "String#s -> !s.isBlank() && s.length() < 10",
                        "String#s -> s.matches(pattern)",
                        "String#s -> s.contains(\"x\")",
                        "List<String>#l -> !l.isEmpty()",
                        "int#(a, b) -> a > 0"})
    void verifyLambdaPredicate_staysSilent_onALambdaTheCatalogDoesNotCover(String type, String lambda) {
        assertEquals(List.of(), messages(type, "Verify.ensure(value, " + lambda + ")"));
    }

    @Test
    void verifyLambdaPredicate_staysSilent_onACatalogMethodReference() {
        assertEquals(List.of(), messages("int", "Verify.ensure(value, Verify.Is::positive)"));
    }

    /// Scope: the predicate argument of `Verify.ensure*` only; `filter(v -> v > 0)` is not Verify's business.
    @Test
    void verifyLambdaPredicate_staysSilent_onALambdaThatIsNotAnEnsurePredicate() {
        assertEquals(List.of(), messages("int", "values.stream().filter(v -> v > 0).toList()"));
    }

    /// The callee window is searched for the text `ensure` before the regex runs (#4336): every spelling the regex accepts passes.
    @ParameterizedTest
    @ValueSource(strings = {"Verify.ensure (value, v -> v > 0)",
                            "Verify . ensure\n        (value, v -> v > 0)",
                            "Verify\n        .ensure(value, v -> v > 0)",
                            "Verify.\n\t ensure(\n value, v -> v > 0)",
                            "Verify /* a */ . /* b */ ensure /* c */ (value, v -> v > 0)",
                            "Verify. // line comment\n ensure // another\n (value, v -> v > 0)",
                            "org.pragmatica . lang .\n Verify . ensure(value, v -> v > 0)",
                            "org.pragmatica.lang.Verify./* ensure */ensureOption(value, v -> v > 0)"})
    void verifyLambdaPredicate_fires_withWhitespaceLineBreaksAndCommentsInsideTheCallee(String expression) {
        assertEquals(List.of("Lambda duplicates Verify.Is::positive"), messages("int", expression));
    }

    @ParameterizedTest
    @ValueSource(strings = {"ensure (value, v -> v > 0)", "ensure\n /* c */ (value, v -> v > 0)", "ensureSome(value, v -> v > 0)"})
    void verifyLambdaPredicate_fires_withWhitespaceAfterAStaticallyImportedCallee(String expression) {
        assertEquals(List.of("Lambda duplicates Verify.Is::positive"),
                     messagesOf(source("import static org.pragmatica.lang.Verify.*;\n", "int", expression)));
    }

    @Test
    void verifyLambdaPredicate_isAWarning_inTheDefaultConfigAndOnTheFinding() {
        assertEquals(DiagnosticSeverity.WARNING, LintConfig.DEFAULT.ruleSeverities().get(RULE_ID));
        assertEquals(List.of(DiagnosticSeverity.WARNING),
                     lint(source("", "int", "Verify.ensure(value, v -> v > 0)")).stream()
                                                                                  .filter(diagnostic -> diagnostic.ruleId().equals(RULE_ID))
                                                                                  .map(Diagnostic::severity)
                                                                                  .toList());
    }

    private List<String> messages(String type, String expression) {
        return messagesOf(source("", type, expression));
    }

    private List<String> messagesOf(String source) {
        return lint(source).stream()
                           .filter(diagnostic -> diagnostic.ruleId().equals(RULE_ID))
                           .map(Diagnostic::message)
                           .toList();
    }

    private String source(String imports, String type, String expression) {
        return "package org.example;\n" + imports + "class Foo {\n"
               + "    int limit;\n    String pattern;\n"
               + "    Object run(" + type + " value) {\n"
               + "        return " + expression + ";\n"
               + "    }\n}\n";
    }

    private List<Diagnostic> lint(String source) {
        return linter.lint(SourceFile.sourceFile(Path.of("Test.java"), source))
                     .onFailure(cause -> fail("Parse failed: " + cause.message()))
                     .or(List.of());
    }
}
