package org.pragmatica.jbct.lint.cst.rules;

import java.util.Set;
import java.util.stream.Stream;

import org.pragmatica.jbct.config.JbctMode;
import org.pragmatica.jbct.lint.Diagnostic;
import org.pragmatica.jbct.lint.LintContext;
import org.pragmatica.jbct.lint.cst.CstLintRule;
import org.pragmatica.jbct.lint.cst.LintRule;
import org.pragmatica.jbct.lint.cst.shape.MethodShapeClassifier;
import org.pragmatica.jbct.parser.Cursor;

import static org.pragmatica.jbct.parser.CstNodes.*;


/// JBCT-IO-03: I/O code is leaves only (#2527).
///
/// A method of I/O code ([IoCode]) that composes steps ([MethodShapeClassifier#composesSteps]: `flatMap`, `andThen`,
/// `flatMapWith` or a fork-join on the returned chain) is flagged: the composition is business logic and belongs outside
/// `io`. One operation followed by transforms (`lift(..).map(..).mapError(..)`) is a leaf. A single `flatMap` counts,
/// also one that only parses the result of a `lift`. A factory returning a lambda is read by the lambda body. False
/// negatives: a composition that is not on the returned chain (a local or a field initializer, a lambda argument, a
/// ternary or switch branch).
///
/// Business mode only, and only for a judged file ([IoCode]): test roots are not judged. Severity ships at ERROR.
public class CstIoCompositionRule implements CstLintRule {
    private static final String RULE_ID = "JBCT-IO-03";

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
        return IoCode.judged(root, source, ctx)
                     .map(code -> findAllMethods(root).stream()
                                                .filter(method -> code.covers(startLine(anchorOf(method))))
                                                .filter(MethodShapeClassifier::composesSteps)
                                                .map(method -> diagnostic(method, ctx)))
                     .or(Stream.<Diagnostic> empty());
    }

    private static Diagnostic diagnostic(Cursor method, LintContext ctx) {
        return Diagnostic.diagnostic(RULE_ID,
                                     ctx.severityFor(RULE_ID),
                                     ctx.fileName(),
                                     startLine(anchorOf(method)),
                                     startColumn(anchorOf(method)),
                                     "I/O code composes steps",
                                     "Keep I/O code to leaves: move the composition to the use case, which takes the steps as parameters.");
    }
}
