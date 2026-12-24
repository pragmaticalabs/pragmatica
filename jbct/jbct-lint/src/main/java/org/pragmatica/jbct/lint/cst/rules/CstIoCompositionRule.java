package org.pragmatica.jbct.lint.cst.rules;

import java.util.Set;
import java.util.stream.Stream;

import org.pragmatica.jbct.config.JbctMode;
import org.pragmatica.jbct.lint.Diagnostic;
import org.pragmatica.jbct.lint.LintContext;
import org.pragmatica.jbct.lint.cst.CstLintRule;
import org.pragmatica.jbct.lint.cst.LintRule;
import org.pragmatica.jbct.lint.cst.shape.MethodShape;
import org.pragmatica.jbct.lint.cst.shape.MethodShapeClassifier;
import org.pragmatica.jbct.parser.Cursor;

import static org.pragmatica.jbct.parser.CstNodes.*;


/// JBCT-IO-03: I/O code is leaves only (#2527).
///
/// A method of I/O code ([IoCode]) that composes steps, a Sequencer or a Fork-Join as [MethodShapeClassifier] reads it,
/// is flagged: the composition is business logic and belongs outside `io`. A factory returning a lambda is read by the
/// lambda body. False negatives, as of the classifier: a composition it reports as mixed or leaves unclassified (a
/// multi-statement lambda body among them), and a composition held in a field initializer.
///
/// Business mode only, and only for a judged file ([IoCode]): test roots are not judged. Severity ships at ERROR.
public class CstIoCompositionRule implements CstLintRule {
    private static final String RULE_ID = "JBCT-IO-03";

    private static final Set<MethodShape> COMPOSITIONS = Set.of(MethodShape.SEQUENCER, MethodShape.FORK_JOIN);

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
                                                .flatMap(method -> diagnose(method, ctx)))
                     .or(Stream.<Diagnostic> empty());
    }

    private static Stream<Diagnostic> diagnose(Cursor method, LintContext ctx) {
        return MethodShapeClassifier.classify(method)
                                    .filter(verdict -> COMPOSITIONS.contains(verdict.shape()))
                                    .map(verdict -> diagnostic(method,
                                                               verdict.reason(),
                                                               ctx))
                                    .stream();
    }

    private static Diagnostic diagnostic(Cursor method, String reason, LintContext ctx) {
        return Diagnostic.diagnostic(RULE_ID,
                                     ctx.severityFor(RULE_ID),
                                     ctx.fileName(),
                                     startLine(anchorOf(method)),
                                     startColumn(anchorOf(method)),
                                     "I/O code composes steps: " + reason,
                                     "Keep I/O code to leaves: move the composition to the use case, which takes the steps as parameters.");
    }
}
