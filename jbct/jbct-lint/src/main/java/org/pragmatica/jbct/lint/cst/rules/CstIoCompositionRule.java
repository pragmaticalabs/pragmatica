package org.pragmatica.jbct.lint.cst.rules;

import java.util.Set;
import java.util.stream.Stream;

import org.pragmatica.jbct.config.JbctMode;
import org.pragmatica.jbct.lint.Diagnostic;
import org.pragmatica.jbct.lint.LintContext;
import org.pragmatica.jbct.lint.cst.CstLintRule;
import org.pragmatica.jbct.lint.cst.LintRule;
import org.pragmatica.jbct.parser.Cursor;

import static org.pragmatica.jbct.parser.CstNodes.*;


/// JBCT-IO-03: I/O code is leaves only (#2527).
///
/// A method of I/O code ([IoCode]) whose returned chain composes two steps ([StepComposition]) is flagged: the
/// composition is business logic and belongs outside `io`. One operation is a leaf, with its transforms
/// (`lift(..).map(..).mapError(..)`) and with the parsing of its own raw result (`lift(..).flatMap(this::parse)`).
///
/// A step is a `lift` or a call on an injected dependency (a record component, an instance field, a parameter of a
/// step factory) whose declared type is not data: a primitive, an array, a JDK value type or a container ([ValueTypes]) is
/// never one; it is composed by a `flatMap`, `andThen` or `flatMapWith` after the first one, or by a fork-join
/// (`Promise.all/allOrCancel/any`; `Result` and `Option` joins only when two operands are steps).
///
/// What syntax cannot tell is not flagged: a step behind `this::helper`, an unqualified or static call, a call on the
/// value flowing through the chain or on a local; a zero-argument call in a later step (it reads like an accessor of a
/// held value); a composition that is not on the returned chain (a local or a field initializer, the lambda of a
/// transform, a ternary or switch branch); only the last statement of the method is read, so a composition returned from an early
/// `if` or a `switch` arm is not flagged; a stream pipeline. A record component of a project type is read as a
/// dependency even when it only holds data. The other way round, a held codec or mapper is a
/// dependency like any other, so a later step calling it counts.
///
/// Business mode only, and only for a judged file ([IoCode]): test roots are not judged. Severity ships at WARNING (it rises to ERROR once the examples are clean).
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
                     .map(code -> composing(root, code, ctx))
                     .or(Stream.<Diagnostic> empty());
    }

    private static Stream<Diagnostic> composing(Cursor root, IoCode code, LintContext ctx) {
        return findAllMethods(root).stream()
                             .filter(method -> code.covers(startLine(anchorOf(method))))
                             .filter(method -> StepComposition.composesSteps(root, method))
                             .map(method -> diagnostic(method, ctx));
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
