package org.pragmatica.jbct.lint.cst.rules;

import java.util.Comparator;
import java.util.Set;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import org.pragmatica.jbct.lint.Diagnostic;
import org.pragmatica.jbct.lint.LintContext;
import org.pragmatica.jbct.lint.cst.CstLintRule;
import org.pragmatica.jbct.parser.Cursor;
import org.pragmatica.jbct.parser.LineIndex;
import org.pragmatica.jbct.parser.RuleKind;
import org.pragmatica.peg.token.TokenArray;

import static org.pragmatica.jbct.parser.CstNodes.*;


/// JBCT-RET-09: `Promise.allOf(..)` reduced to Unit without looking at its members.
///
/// `Promise.allOf` always succeeds, with one Result per member; `mapToUnit()` or `map(_ -> ..)` behind it turns every
/// member's failure into success. `Result.allOf` fails with its members and is not reported.
///
/// Not registered in `CstLinter.defaultRules()`: its findings are being counted first (#4548).
public class CstUnreadAllOfRule implements CstLintRule {
    private static final String RULE_ID = "JBCT-RET-09";

    /// Calls that hand the member results on unread.
    private static final Set<String> PASS_THROUGH = Set.of("timeout", "onFailure", "onFailureRun", "mapError", "trace");

    private static final Set<String> MAPPERS = Set.of("map", "flatMap");

    private final boolean underContract;
    private final Set<Learned> learned;

    public CstUnreadAllOfRule() {
        this(false);
    }

    public CstUnreadAllOfRule(boolean underContract) {
        this(underContract, Set.of());
    }

    public CstUnreadAllOfRule(boolean underContract, Set<Learned> learned) {
        this.underContract = underContract;
        this.learned = Set.copyOf(learned);
    }

    @Override
    public String ruleId() {
        return RULE_ID;
    }

    @Override
    public boolean activeUnderContract() {
        return underContract;
    }

    @Override
    public Stream<Diagnostic> analyze(Cursor root, String source, LintContext ctx) {
        if (!source.contains("allOf") || !ctx.shouldLint(packageName(root))) {
            return Stream.empty();
        }

        var tokens = root.cst().tokens();
        var lines = new LineIndex(source);
        var outcomes = KnownOutcomes.knownOutcomes(root, learned);

        return IntStream.range(0,
                               tokens.count())
                        .filter(i -> isUnreadAllOf(tokens, i))
                        .filter(i -> !hasReason(root, tokens, i))
                        .filter(i -> !membersCannotFail(outcomes, tokens, i))
                        .mapToObj(i -> createDiagnostic(lines,
                                                        tokens.startAt(i),
                                                        ctx));
    }

    private static boolean membersCannotFail(KnownOutcomes outcomes, TokenArray tokens, int promise) {
        var open = CallChains.next(tokens,
                                   CallChains.next(tokens, CallChains.next(tokens, promise)));

        return outcomes.membersCannotFail(open,
                                          CallChains.closing(tokens, open, tokens.count() - 1));
    }

    private static boolean isUnreadAllOf(TokenArray tokens, int promise) {
        if (!CallChains.is(tokens, promise, "Promise")) {
            return false;
        }

        var dot = CallChains.next(tokens, promise);
        var name = CallChains.next(tokens, dot);
        var open = CallChains.next(tokens, name);

        return open < tokens.count()
               && CallChains.is(tokens, dot, ".")
               && CallChains.is(tokens, name, "allOf")
               && CallChains.is(tokens, open, "(")
               && isReducedUnread(tokens,
                                  CallChains.closing(tokens, open, tokens.count() - 1));
    }

    /// Follows the chain behind the bracket at `close` to the first call that does something with the member results.
    private static boolean isReducedUnread(TokenArray tokens, int close) {
        var dot = CallChains.next(tokens, close);
        var name = CallChains.next(tokens, dot);
        var open = CallChains.next(tokens, name);

        if (open >= tokens.count() || !CallChains.is(tokens, dot, ".") || !CallChains.is(tokens, open, "(")) {
            return false;
        }

        var call = CallChains.textAt(tokens, name);

        if (PASS_THROUGH.contains(call)) {
            return isReducedUnread(tokens,
                                   CallChains.closing(tokens, open, tokens.count() - 1));
        }

        return "mapToUnit".equals(call) || MAPPERS.contains(call) && ignoresArgument(tokens, open);
    }

    private static boolean ignoresArgument(TokenArray tokens, int open) {
        var parameter = CallChains.next(tokens, open);
        var arrow = CallChains.next(tokens, parameter);

        return arrow < tokens.count()
               && CallChains.is(tokens, parameter, "_")
               && CallChains.is(tokens, arrow, "->");
    }

    /// The reason is looked for on the innermost statement around the call.
    private static boolean hasReason(Cursor root, TokenArray tokens, int token) {
        return findAll(root, RuleKind.BLOCK_STMT).stream()
                      .filter(stmt -> stmt.firstTokenIdx() <= token && token <= stmt.lastTokenIdx())
                      .max(Comparator.comparingInt(Cursor::firstTokenIdx))
                      .filter(stmt -> CallChains.hasReason(tokens,
                                                           stmt.firstTokenIdx(),
                                                           CallChains.lastCodeToken(tokens,
                                                                                    stmt.lastTokenIdx())))
                      .isPresent();
    }

    private static Diagnostic createDiagnostic(LineIndex lines, int offset, LintContext ctx) {
        return Diagnostic.diagnostic(RULE_ID,
                                     ctx.severityFor(RULE_ID),
                                     ctx.fileName(),
                                     lines.lineAt(offset),
                                     lines.columnAt(offset),
                                     "Promise.allOf(..) reduced to Unit without reading its member results",
                                     "Promise.allOf always succeeds and carries one Result per member, so a failed member "
                                    + "is reported as success. Read the results, for example with "
                                    + "flatMap(results -> Result.allOf(results).async()), or say on the statement why the "
                                    + "loss is harmless: // FER: <reason>.");
    }
}
