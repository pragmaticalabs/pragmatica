package org.pragmatica.jbct.lint.cst.rules;

import java.util.Set;
import java.util.regex.MatchResult;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.pragmatica.jbct.config.JbctMode;
import org.pragmatica.jbct.lint.Diagnostic;
import org.pragmatica.jbct.lint.LintContext;
import org.pragmatica.jbct.lint.cst.CstLintRule;
import org.pragmatica.jbct.lint.cst.LintRule;
import org.pragmatica.jbct.lint.cst.filetype.FileTypeClassifier;
import org.pragmatica.jbct.parser.Cursor;

import static org.pragmatica.jbct.parser.CstNodes.*;


/// JBCT-IO-02: `lift(...)` only in I/O code (#2527). It covers JBCT-ARCH-02's adapter-zone check, by place; ARCH-02 stays until this rule is at ERROR.
///
/// Lifting a throwing operation, parse lifting included, belongs to I/O code ([IoCode]): a `lift`, `lift1`, ... call
/// anywhere else in a judged file is flagged, qualified or not. The declaration of a method named `lift` is not a call.
/// Strings and comments are not code.
///
/// Business mode only, and only for a judged file ([IoCode]): test roots are not judged. Severity ships at WARNING (it rises to ERROR once the examples are clean).
public class CstLiftOutsideIoRule implements CstLintRule {
    private static final String RULE_ID = "JBCT-IO-02";
    private static final Pattern LIFT_CALL = Pattern.compile("\\blift\\d*\\s*\\(");
    private static final Pattern LIFT_NAME = Pattern.compile("lift\\d*");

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
                     .filter(code -> !code.wholeFile())
                     .map(code -> diagnosticsOf(root, source, code, ctx))
                     .or(Stream.<Diagnostic> empty());
    }

    private static Stream<Diagnostic> diagnosticsOf(Cursor root, String source, IoCode code, LintContext ctx) {
        var masked = MapperSafety.blankNonCode(source);
        var declarations = declarationOffsets(root, masked);

        return LIFT_CALL.matcher(masked)
                        .results()
                        .filter(call -> !declarations.contains(call.start()))
                        .filter(call -> !code.covers(lineAt(masked, call)))
                        .map(call -> diagnostic(masked, call, ctx));
    }

    /// Where the names of the methods called `lift...` stand in their own declarations.
    private static Set<Integer> declarationOffsets(Cursor root, String masked) {
        return findAllMethods(root).stream()
                             .filter(method -> LIFT_NAME.matcher(FileTypeClassifier.methodName(method)).matches())
                             .flatMap(method -> LIFT_CALL.matcher(masked)
                                                         .results()
                                                         .filter(call -> call.start() >= anchorOf(method).spanStart())
                                                         .limit(1))
                             .map(MatchResult::start)
                             .collect(Collectors.toSet());
    }

    private static int lineAt(String masked, MatchResult call) {
        return MapperSafety.newlinesBefore(masked, call.start()) + 1;
    }

    private static Diagnostic diagnostic(String masked, MatchResult call, LintContext ctx) {
        return Diagnostic.diagnostic(RULE_ID,
                                     ctx.severityFor(RULE_ID),
                                     ctx.fileName(),
                                     lineAt(masked, call),
                                     call.start() - masked.lastIndexOf('\n', call.start() - 1),
                                     "lift() outside I/O code",
                                     "Lift in an 'io' package, or in the static factory of a step interface nested in the use case.");
    }
}
