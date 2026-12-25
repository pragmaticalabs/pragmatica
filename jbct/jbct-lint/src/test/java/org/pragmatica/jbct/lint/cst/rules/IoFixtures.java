package org.pragmatica.jbct.lint.cst.rules;

import java.nio.file.Path;
import java.util.List;

import org.pragmatica.jbct.lint.Diagnostic;
import org.pragmatica.jbct.lint.LintContext;
import org.pragmatica.jbct.lint.cst.CstLinter;
import org.pragmatica.jbct.lint.tree.PackageTree;
import org.pragmatica.jbct.lint.tree.TreeConfig;
import org.pragmatica.jbct.shared.SourceFile;
import org.pragmatica.lang.Option;

import static org.junit.jupiter.api.Assertions.fail;

/// Shared by the JBCT-IO fixtures (#2527): a context with a package tree, and the findings of one rule.
final class IoFixtures {
    private IoFixtures() {}

    static LintContext rooted(String root, String... excludes) {
        return LintContext.defaultContext()
                          .withTree(Option.some(PackageTree.packageTree(root,
                                                                        TreeConfig.treeConfig(List.of(excludes)))));
    }

    static List<Diagnostic> findings(String ruleId, LintContext context, String source) {
        return CstLinter.cstLinter(context)
                        .lint(SourceFile.sourceFile(Path.of("Test.java"), source))
                        .onFailure(cause -> fail("Parse failed: " + cause.message()))
                        .or(List.of())
                        .stream()
                        .filter(diagnostic -> diagnostic.ruleId()
                                                        .equals(ruleId))
                        .toList();
    }

    static List<Integer> lines(String ruleId, LintContext context, String source) {
        return findings(ruleId, context, source).stream()
                                                .map(Diagnostic::line)
                                                .toList();
    }
}
