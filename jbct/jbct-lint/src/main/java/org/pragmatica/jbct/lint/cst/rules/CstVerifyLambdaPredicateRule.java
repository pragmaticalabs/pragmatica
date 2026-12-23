package org.pragmatica.jbct.lint.cst.rules;

import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.pragmatica.jbct.lint.Diagnostic;
import org.pragmatica.jbct.lint.LintContext;
import org.pragmatica.jbct.lint.cst.CstLintRule;
import org.pragmatica.jbct.parser.Cursor;
import org.pragmatica.jbct.parser.RuleKind;
import org.pragmatica.lang.Option;

import static org.pragmatica.jbct.parser.CstNodes.*;
import static org.pragmatica.lang.Option.none;
import static org.pragmatica.lang.Option.some;


/// JBCT-UTIL-03: a lambda that duplicates a `Verify.Is` predicate.
///
/// Fires on a single-parameter lambda passed as the PREDICATE argument (the second argument) of
/// `Verify.ensure`, `Verify.ensureOption` or `Verify.ensureSome` when its expression body is exactly
/// a check the `Verify.Is` catalog already names: `v -> v >= 0` is `Is::nonNegative`, `id -> id > 0` is
/// `Is::positive`, `a -> a.compareTo(BigDecimal.ZERO) >= 0` is `Is::nonNegative`, `s -> !s.isBlank()` is
/// `Is::notBlank`, `s -> s.matches("\\d{3}")` is `Is::matches`. The finding names the predicate.
///
/// Scope is the predicate argument of `Verify.ensure*` only: a `filter(v -> v > 0)` is not Verify's business, and
/// `JBCT-UTIL-02` already covers the `if`-statement shape. The match is exact on purpose: a body that compares
/// against a captured variable (`v -> v > limit`), against anything but a zero literal, or does more than the
/// catalog predicate does is not reported. `isEmpty` is reported only when the value argument is a plain
/// identifier declared in the file as `String` or `CharSequence`, because `Is::empty` and `Is::notEmpty` take
/// a `CharSequence` and a collection's `isEmpty()` has no catalog equivalent.
public class CstVerifyLambdaPredicateRule implements CstLintRule {
    private static final String RULE_ID = "JBCT-UTIL-03";
    private static final String VERIFY_IS = "Verify.Is::";
    /// How far back from an argument list the callee name is looked for; every call in the file is asked, so it stays small.
    private static final int CALLEE_WINDOW = 160;
    /// Part of every callee [#VERIFY_CALLEE] and [#BARE_CALLEE] accept. Whitespace is allowed around the dots of a callee but
    /// never inside an identifier, so a window without this text holds no such callee and needs no regex (#4336).
    private static final String CALLEE_TEXT = "ensure";
    private static final String PARAMETER = "%P%";
    private static final String ZERO = "0(?:[lL]|[fFdD]|\\.0+[fFdD]?)?";
    private static final String BIG_ZERO = "[\\w.]*(?:BigDecimal|BigInteger)\\.ZERO";

    private static final Pattern VERIFY_CALLEE = Pattern.compile("(?:^|.*\\.)Verify\\.(?:ensure|ensureOption|ensureSome)$");

    private static final Pattern BARE_CALLEE = Pattern.compile("^(?:ensure|ensureOption|ensureSome)$");

    private static final Pattern STATIC_IMPORT = Pattern.compile("import\\s+static\\s+org\\.pragmatica\\.lang\\.Verify\\s*\\.\\s*(?:\\*|ensure\\w*)\\s*;");

    private static final Pattern CALLEE_BEFORE_PAREN = Pattern.compile("([\\w$]+(?:\\s*\\.\\s*[\\w$]+)*)\\s*$");
    private static final Pattern LAST_IDENTIFIER = Pattern.compile("([A-Za-z_$][\\w$]*)\\s*$");
    private static final Pattern IDENTIFIER = Pattern.compile("^[A-Za-z_$][\\w$]*$");

    private static final Pattern DECLARED_STRING = Pattern.compile("\\b(?:String|CharSequence)\\s+([A-Za-z_$][\\w$]*)");

    private static final Pattern LAMBDA_SPLIT = Pattern.compile("^(.*?)->(.*)$", Pattern.DOTALL);
    private static final Pattern WHITESPACE = Pattern.compile("\\s+");

    /// A body shape (whitespace removed, `%P%` is the lambda parameter) and the catalog predicate it duplicates.
    private static final List<Shape> SHAPES = List.of(Shape.shape("%P%>" + ZERO, "positive"),
                                                      Shape.shape(ZERO + "<%P%", "positive"),
                                                      Shape.shape("%P%\\.compareTo\\(" + BIG_ZERO + "\\)>0", "positive"),
                                                      Shape.shape("%P%>=" + ZERO, "nonNegative"),
                                                      Shape.shape(ZERO + "<=%P%", "nonNegative"),
                                                      Shape.shape("%P%\\.compareTo\\(" + BIG_ZERO + "\\)>=0",
                                                                  "nonNegative"),
                                                      Shape.shape("%P%<" + ZERO, "negative"),
                                                      Shape.shape(ZERO + ">%P%", "negative"),
                                                      Shape.shape("%P%\\.compareTo\\(" + BIG_ZERO + "\\)<0", "negative"),
                                                      Shape.shape("%P%<=" + ZERO, "nonPositive"),
                                                      Shape.shape(ZERO + ">=%P%", "nonPositive"),
                                                      Shape.shape("%P%\\.compareTo\\(" + BIG_ZERO + "\\)<=0",
                                                                  "nonPositive"),
                                                      Shape.shape("%P%!=null", "notNull"),
                                                      Shape.shape("null!=%P%", "notNull"),
                                                      Shape.shape("!%P%\\.isBlank\\(\\)", "notBlank"),
                                                      Shape.shape("%P%\\.isBlank\\(\\)", "blank"),
                                                      Shape.shape("%P%!=null&&!%P%\\.isBlank\\(\\)", "present"),
                                                      Shape.shape("%P%\\.matches\\(#+\\)", "matches"));

    /// The `isEmpty` shapes, tried only for a value argument known to be a `String` or `CharSequence`.
    private static final List<Shape> EMPTY_SHAPES = List.of(Shape.shape("!%P%\\.isEmpty\\(\\)", "notEmpty"),
                                                            Shape.shape("%P%\\.isEmpty\\(\\)", "empty"));

    @Override
    public String ruleId() {
        return RULE_ID;
    }

    @Override
    public Stream<Diagnostic> analyze(Cursor root, String source, LintContext ctx) {
        if (!ctx.shouldLint(packageName(root))) {
            return Stream.empty();
        }

        var file = FileFacts.fileFacts(MapperSafety.maskForOps(source));

        return findAll(root, RuleKind.ARGS).stream()
                      .filter(args -> isVerifyEnsureCall(file, args))
                      .flatMap(args -> duplicatedPredicate(file, args, ctx));
    }

    private boolean isVerifyEnsureCall(FileFacts file, Cursor args) {
        return calleeBefore(file.code(),
                            args.spanStart()).map(callee -> isVerifyCallee(file, callee))
                           .or(false);
    }

    private boolean isVerifyCallee(FileFacts file, String callee) {
        var name = WHITESPACE.matcher(callee).replaceAll("");

        return VERIFY_CALLEE.matcher(name).matches() || file.staticImport() && BARE_CALLEE.matcher(name).matches();
    }

    /// The (possibly qualified) name of the call whose `(` immediately precedes the argument list starting at `argsStart`;
    /// `none` when it cannot be a `Verify.ensure*` call.
    private Option<String> calleeBefore(String code, int argsStart) {
        var end = Math.min(argsStart, code.length());
        var head = code.substring(Math.max(0, end - CALLEE_WINDOW), end).stripTrailing();

        return head.endsWith("(") && head.contains(CALLEE_TEXT)
               ? lastMatch(CALLEE_BEFORE_PAREN,
                           head.substring(0, head.length() - 1))
               : none();
    }

    private Option<String> lastMatch(Pattern pattern, String text) {
        var matcher = pattern.matcher(text);

        return matcher.find()
               ? some(matcher.group(1))
               : none();
    }

    private Stream<Diagnostic> duplicatedPredicate(FileFacts file, Cursor args, LintContext ctx) {
        var arguments = childrenByRule(args, RuleKind.EXPR);

        return arguments.size() < 2
               ? Stream.empty()
               : predicateDuplicate(file, arguments.getFirst(), arguments.get(1), ctx);
    }

    private Stream<Diagnostic> predicateDuplicate(FileFacts file, Cursor value, Cursor predicate, LintContext ctx) {
        return lambdaArgument(predicate).flatMap(lambda -> report(file, value, lambda, ctx))
                             .stream();
    }

    private Option<Cursor> lambdaArgument(Cursor argument) {
        return findFirst(argument, RuleKind.LAMBDA).filter(lambda -> isTheArgument(argument, lambda));
    }

    /// The lambda is the whole argument, not a lambda nested inside a larger expression (a cast, a call, parentheses).
    private boolean isTheArgument(Cursor argument, Cursor lambda) {
        return text(argument).strip()
                   .equals(text(lambda).strip());
    }

    private Option<Diagnostic> report(FileFacts file, Cursor value, Cursor lambda, LintContext ctx) {
        return catalogPredicate(file, value, lambda).map(predicate -> diagnostic(lambda, predicate, ctx));
    }

    private Option<String> catalogPredicate(FileFacts file, Cursor value, Cursor lambda) {
        var split = LAMBDA_SPLIT.matcher(MapperSafety.maskForOps(text(lambda)));

        return split.matches()
               ? soleParameter(split.group(1)).flatMap(parameter -> shapeMatch(file,
                                                                               value,
                                                                               parameter,
                                                                               WHITESPACE.matcher(split.group(2)).replaceAll("")))
               : none();
    }

    private Option<String> soleParameter(String parameters) {
        var stripped = parameters.strip();
        var inner = stripped.startsWith("(") && stripped.endsWith(")")
                    ? stripped.substring(1, stripped.length() - 1)
                    : stripped;

        return inner.contains(",")
               ? none()
               : lastMatch(LAST_IDENTIFIER, inner);
    }

    private Option<String> shapeMatch(FileFacts file, Cursor value, String parameter, String body) {
        var shapes = file.isString(text(value).strip())
                     ? Stream.concat(SHAPES.stream(), EMPTY_SHAPES.stream())
                     : SHAPES.stream();

        return Option.from(shapes.filter(shape -> shape.matches(parameter, body)).map(Shape::predicate).findFirst());
    }

    private Diagnostic diagnostic(Cursor lambda, String predicate, LintContext ctx) {
        return Diagnostic.diagnostic(RULE_ID,
                                     ctx.severityFor(RULE_ID),
                                     ctx.fileName(),
                                     startLine(lambda),
                                     startColumn(lambda),
                                     "Lambda duplicates " + VERIFY_IS + predicate,
                                     "Pass " + VERIFY_IS + predicate
                                    + " instead of the lambda" + hint(predicate)
                                    + ": it is the same check, already named in the Verify.Is catalog.");
    }

    private String hint(String predicate) {
        return predicate.equals("matches")
               ? " (the regex becomes the next argument)"
               : "";
    }

    /// What one file contributes to the decision: its masked code, whether it statically imports `Verify.ensure*`, and the
    /// identifiers it declares as `String` or `CharSequence`.
    private record FileFacts(String code, boolean staticImport, Set<String> stringNames) {
        static FileFacts fileFacts(String code) {
            return new FileFacts(code,
                                 STATIC_IMPORT.matcher(code).find(),
                                 declaredStrings(code));
        }

        boolean isString(String name) {
            return IDENTIFIER.matcher(name).matches() && stringNames.contains(name);
        }

        private static Set<String> declaredStrings(String code) {
            return DECLARED_STRING.matcher(code)
                                  .results()
                                  .map(declaration -> declaration.group(1))
                                  .collect(Collectors.toUnmodifiableSet());
        }
    }

    /// A compiled body shape: the first `%P%` captures the lambda parameter as group `p`, every later one repeats it.
    private record Shape(Pattern pattern, String predicate) {
        /// The templates are constants checked by the fixtures: a template that does not compile is a defect in this
        /// file, found at class initialisation, not an input to recover from.
        static Shape shape(String template, String predicate) {
            var captured = template.replaceFirst(PARAMETER, Matcher.quoteReplacement("(?<p>[A-Za-z_$][\\w$]*)"));

            return new Shape(Pattern.compile("^" + captured.replace(PARAMETER, "\\k<p>") + "$"),
                             predicate);
        }

        boolean matches(String parameter, String body) {
            var matcher = pattern.matcher(body);

            return matcher.matches() && matcher.group("p")
                                               .equals(parameter);
        }
    }
}
