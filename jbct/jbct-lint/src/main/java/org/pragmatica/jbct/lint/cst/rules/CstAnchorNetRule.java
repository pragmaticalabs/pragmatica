package org.pragmatica.jbct.lint.cst.rules;

import java.util.Set;
import java.util.stream.Stream;

import org.pragmatica.jbct.config.JbctMode;
import org.pragmatica.jbct.lint.Diagnostic;
import org.pragmatica.jbct.lint.LintContext;
import org.pragmatica.jbct.lint.cst.CstLintRule;
import org.pragmatica.jbct.lint.cst.LintRule;
import org.pragmatica.jbct.lint.cst.anchor.Anchor;
import org.pragmatica.jbct.lint.cst.anchor.AnchorDetector;
import org.pragmatica.jbct.lint.cst.filetype.FileType;
import org.pragmatica.jbct.lint.cst.filetype.FileTypeClassifier;
import org.pragmatica.jbct.parser.Cursor;

import static org.pragmatica.jbct.parser.CstNodes.*;


/// JBCT-ANC-05: a use-case shape carries an anchor (#2528, "the existing shape becomes the net").
///
/// An interface [FileTypeClassifier] reads as a use case (an `execute` entry with nested Request/Response records or a
/// static factory returning its own type) but that carries neither `@UseCase` nor `@Slice` ([AnchorDetector]) is
/// flagged at its declaration: the package rules (ANC-01..04) count anchors, so an unanchored use case would escape them.
///
/// Business mode only, and only for a main file of a root the run gave a tree, inside that tree and not excluded from
/// it: test roots, roots without `basePackage` and refused roots get none, so the rule stays silent there. Severity
/// ships at WARNING.
public class CstAnchorNetRule implements CstLintRule {
    private static final String RULE_ID = "JBCT-ANC-05";

    @Override
    public String ruleId() {
        return RULE_ID;
    }

    @Override
    public Set<JbctMode> modes() {
        return LintRule.BUSINESS_ONLY;
    }

    @Override
    public Stream<Diagnostic> analyze(Cursor root, String source, LintContext ctx) {
        var packageName = packageName(root);

        return ctx.shouldLint(packageName)
               ? ctx.tree()
                    .filter(tree -> tree.own(packageName))
                    .filter(_ -> FileTypeClassifier.classify(root) == FileType.USE_CASE)
                    .flatMap(_ -> FileTypeClassifier.principalType(root))
                    .filter(useCase -> !anchored(root, source, useCase))
                    .map(useCase -> createDiagnostic(useCase, ctx))
                    .stream()
               : Stream.empty();
    }

    private static boolean anchored(Cursor root, String source, Cursor useCase) {
        var name = FileTypeClassifier.declaredName(useCase);

        return AnchorDetector.anchorsOf(root, source)
                             .stream()
                             .map(Anchor::typeName)
                             .anyMatch(name::equals);
    }

    private static Diagnostic createDiagnostic(Cursor useCase, LintContext ctx) {
        return Diagnostic.diagnostic(RULE_ID,
                                     ctx.severityFor(RULE_ID),
                                     ctx.fileName(),
                                     startLine(useCase),
                                     startColumn(useCase),
                                     "Use case '" + FileTypeClassifier.declaredName(useCase)
                                    + "' carries no anchor: neither @UseCase nor @Slice",
                                     "Annotate it with @UseCase (org.pragmatica.lang) or @Slice, so the package rules count it.");
    }
}
