package org.pragmatica.jbct.lint.cst.rules;

import java.nio.file.Path;
import java.util.List;

import org.pragmatica.jbct.config.JbctMode;
import org.pragmatica.jbct.lint.Diagnostic;
import org.pragmatica.jbct.lint.DiagnosticSeverity;
import org.pragmatica.jbct.lint.LintContext;
import org.pragmatica.jbct.lint.cst.CstLinter;
import org.pragmatica.jbct.lint.tree.PackageTree;
import org.pragmatica.jbct.lint.tree.TreeConfig;
import org.pragmatica.jbct.shared.SourceFile;
import org.pragmatica.lang.Option;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/// JBCT-ANC-05 (#2528): an interface with the use-case shape that carries no anchor. Positive and negative fixture at
/// the three book stages: a flat use case, a composing use case, and a use case inside a subsystem. That test roots and
/// refused roots are judged by no structure rule is a fact of the run (they get no tree): [org.pragmatica.jbct.lint.cst.CoverageLinesTest].
class AnchorNetRuleTest {
    private static final String RULE_ID = "JBCT-ANC-05";
    private static final String BARE = """
        package %s;
        interface Register {
            record Request(String name) {}
            record Response(String id) {}
            String execute(Request request);
        }
        """;
    private static final String USE_CASE_ANCHORED = """
        package %s;
        import org.pragmatica.lang.UseCase;
        @UseCase
        interface Register {
            record Request(String name) {}
            record Response(String id) {}
            String execute(Request request);
        }
        """;
    private static final String SLICE_ANCHORED = """
        package %s;
        import org.pragmatica.aether.slice.annotation.Slice;
        @Slice
        interface Register {
            record Request(String name) {}
            record Response(String id) {}
            String execute(Request request);
        }
        """;
    private static final String LOOKALIKE = """
        package %s;
        import com.other.Slice;
        @Slice
        interface Register {
            record Request(String name) {}
            record Response(String id) {}
            String execute(Request request);
        }
        """;

    private static LintContext rooted(String root, String... excludes) {
        return LintContext.defaultContext()
                          .withTree(Option.some(PackageTree.packageTree(root,
                                                                        TreeConfig.treeConfig(List.of(excludes)))));
    }

    private static List<Diagnostic> findings(LintContext context, String source) {
        return CstLinter.cstLinter(context)
                        .lint(SourceFile.sourceFile(Path.of("Test.java"), source))
                        .onFailure(cause -> fail("Parse failed: " + cause.message()))
                        .or(List.of())
                        .stream()
                        .filter(diagnostic -> diagnostic.ruleId()
                                                        .equals(RULE_ID))
                        .toList();
    }

    private static String in(String template, String packageName) {
        return template.formatted(packageName);
    }

    @ParameterizedTest(name = "unanchored use case in {0} is flagged at its declaration")
    @ValueSource(strings = {"com.example.register", "com.example.checkout", "com.example.sales.register"})
    void unanchoredUseCase_isFlagged_atTheTypeDeclaration_atWarning(String packageName) {
        var found = findings(rooted("com.example"), in(BARE, packageName));

        assertEquals(1, found.size());
        assertEquals(2, found.getFirst().line());
        assertEquals(DiagnosticSeverity.WARNING, found.getFirst().severity());
        assertTrue(found.getFirst().message().contains("'Register'"), found.getFirst().message());
    }

    @ParameterizedTest(name = "anchored use case in {0} is clean")
    @ValueSource(strings = {"com.example.register", "com.example.checkout", "com.example.sales.register"})
    void anchoredUseCase_isClean(String packageName) {
        assertTrue(findings(rooted("com.example"), in(USE_CASE_ANCHORED, packageName)).isEmpty());
        assertTrue(findings(rooted("com.example"), in(SLICE_ANCHORED, packageName)).isEmpty());
    }

    /// The composing stage: a use case with step interfaces nested in it is judged by the same anchor, unanchored or not.
    @Test
    void composingUseCase_withNestedSteps_isFlaggedUnanchored_andCleanAnchored() {
        var composing = """
            package com.example.register;
            %sinterface Register {
                record Request(String name) {}
                String execute(Request request);
                interface CheckName {
                    String checkName(Request request);
                    static CheckName checkName() {
                        return request -> request.name();
                    }
                }
            }
            """;

        assertEquals(1, findings(rooted("com.example"), composing.formatted("")).size());
        assertTrue(findings(rooted("com.example"),
                            composing.replace("package com.example.register;",
                                              "package com.example.register;\nimport org.pragmatica.lang.UseCase;")
                                     .formatted("@UseCase\n")).isEmpty());
    }

    /// A `@Slice` of another library does not anchor: the shape is still unanchored.
    @Test
    void useCaseCarryingAnotherLibrarysSlice_isFlagged() {
        assertEquals(1, findings(rooted("com.example"), in(LOOKALIKE, "com.example.register")).size());
    }

    @Test
    void fileWithoutTheUseCaseShape_isClean() {
        assertTrue(findings(rooted("com.example"), """
            package com.example.register;
            interface Load {
                String load(String id);
            }
            """).isEmpty());
    }

    @Test
    void fileOutsideTheRootOrInAnExcludedPackage_isNotJudged() {
        assertTrue(findings(rooted("com.example"), in(BARE, "org.stray")).isEmpty());
        assertTrue(findings(rooted("com.example", "com.example.legacy"), in(BARE, "com.example.legacy")).isEmpty());
    }

    /// No tree is a test root, a root without `basePackage` or a refused root: nothing is judged there.
    @Test
    void rootWithoutATree_isNotJudged() {
        assertTrue(findings(LintContext.defaultContext(), in(BARE, "com.example.register")).isEmpty());
    }

    @Test
    void infrastructureMode_isNotJudged() {
        assertTrue(findings(rooted("com.example").withProject(JbctMode.INFRASTRUCTURE, Option.none()), in(BARE, "com.example.register"))
                           .isEmpty());
    }
}
