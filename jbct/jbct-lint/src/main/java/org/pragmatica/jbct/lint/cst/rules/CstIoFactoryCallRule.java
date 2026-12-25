package org.pragmatica.jbct.lint.cst.rules;

import java.util.Set;
import java.util.regex.MatchResult;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import org.pragmatica.jbct.config.JbctMode;
import org.pragmatica.jbct.lint.Diagnostic;
import org.pragmatica.jbct.lint.LintContext;
import org.pragmatica.jbct.lint.cst.CstLintRule;
import org.pragmatica.jbct.lint.cst.LintRule;
import org.pragmatica.jbct.lint.cst.anchor.AnchorDetector;
import org.pragmatica.jbct.lint.cst.filetype.FileType;
import org.pragmatica.jbct.lint.cst.filetype.FileTypeClassifier;
import org.pragmatica.jbct.lint.tree.PackageTree;
import org.pragmatica.jbct.parser.Cursor;
import org.pragmatica.jbct.parser.RuleKind;

import static org.pragmatica.jbct.parser.CstNodes.*;


/// JBCT-IO-04: business code refers to `io` types, never calls their factories (#2527).
///
/// Business code here is a use case or value object file, as [FileTypeClassifier] recognises them, or a file with an
/// anchored type; assembly (generated, a hand-written `main`, a test) is neither. It may name a type of an `io` package
/// in a type position. Flagged, outside the I/O code of the file ([IoCode]): a static call on such a type
/// (`JooqOrders.jooqOrders()`), `new`, a method reference to its constructor or to the factory named after it, and an
/// unqualified call of a member imported from it by a static import.
///
/// False negatives, syntax only: a type bound by an on-demand import, a member bound by a static on-demand import, a
/// call with explicit type arguments, and a method reference to any other static method (it reads like a reference to
/// an instance method).
///
/// Business mode only, and only for a judged file ([IoCode]): test roots are not judged. Severity ships at WARNING (it rises to ERROR once the examples are clean).
public class CstIoFactoryCallRule implements CstLintRule {
    private static final String RULE_ID = "JBCT-IO-04";
    private static final Set<FileType> BUSINESS_FILES = Set.of(FileType.USE_CASE, FileType.VALUE_OBJECT);

    /// A qualified name ending in type names: an optional lower-case package, then capitalised segments.
    private static final String TYPE_NAME = "(?<![\\w$.])((?:[a-z_$][\\w$]*\\s*\\.\\s*)*(?:[A-Z][\\w$]*\\s*\\.\\s*)*[A-Z][\\w$]*)";

    private static final Pattern STATIC_CALL = Pattern.compile(TYPE_NAME + "\\s*\\.\\s*[a-z_$][\\w$]*\\s*\\(");

    /// `new T(..)`; `new T[..]` creates an array, no object of the type.
    private static final Pattern CONSTRUCTION = Pattern.compile("\\bnew\\s+([A-Za-z_$][\\w$.]*+)(?!\\s*(?:<[^<>()]*>\\s*)?\\[)");

    private static final Pattern METHOD_REFERENCE = Pattern.compile(TYPE_NAME + "\\s*::\\s*([a-z_$][\\w$]*)");
    private static final Pattern CONSTANT = Pattern.compile(".*\\.[A-Z][A-Z0-9_]+");
    private static final Pattern STATIC_IMPORT = Pattern.compile("^import\\s+static\\s+([\\w$.]+)\\.([\\w$]+)\\s*;");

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
                     .filter(_ -> isBusinessFile(root, source))
                     .map(code -> diagnosticsOf(root, source, code, ctx))
                     .or(Stream.<Diagnostic> empty());
    }

    private static boolean isBusinessFile(Cursor root, String source) {
        return BUSINESS_FILES.contains(FileTypeClassifier.classify(root)) || !AnchorDetector.anchorsOf(root, source).isEmpty();
    }

    /// One place that calls into a type: where it is in the masked source and the type's name as written.
    private record Call(int offset, String typeName) {
        static Call call(int offset, String typeName) {
            return new Call(offset, typeName.replaceAll("\\s+", ""));
        }
    }

    private static Stream<Diagnostic> diagnosticsOf(Cursor root, String source, IoCode code, LintContext ctx) {
        var masked = MapperSafety.blankNonCode(source);
        var packageName = packageName(root);

        return Stream.concat(qualifiedCalls(masked),
                             importedCalls(root, masked))
                     .filter(call -> !code.covers(lineAt(masked,
                                                         call.offset())))
                     .filter(call -> isIoType(root,
                                              packageName,
                                              call.typeName(),
                                              ctx))
                     .map(call -> diagnostic(masked, call, ctx));
    }

    private static Stream<Call> qualifiedCalls(String masked) {
        var statics = STATIC_CALL.matcher(masked)
                                 .results()
                                 .map(match -> Call.call(match.start(1),
                                                         match.group(1)))
                                 .filter(call -> !CONSTANT.matcher(call.typeName()).matches());
        var constructions = CONSTRUCTION.matcher(masked)
                                        .results()
                                        .map(match -> Call.call(match.start(),
                                                                match.group(1)));
        var references = METHOD_REFERENCE.matcher(masked)
                                         .results()
                                         .filter(CstIoFactoryCallRule::isFactoryReference)
                                         .map(match -> Call.call(match.start(1),
                                                                 match.group(1)));

        return Stream.of(statics, constructions, references).flatMap(calls -> calls);
    }

    /// `Type::new`, or `Type::type`, the factory named after its type.
    private static boolean isFactoryReference(MatchResult reference) {
        var typeName = reference.group(1);
        var simple = typeName.substring(typeName.lastIndexOf('.') + 1).trim();
        var factory = Character.toLowerCase(simple.charAt(0)) + simple.substring(1);

        return reference.group(2)
                        .equals("new") || reference.group(2)
                                                   .equals(factory);
    }

    /// The unqualified calls of the members the file imports statically.
    private static Stream<Call> importedCalls(Cursor root, String masked) {
        return findAll(root, RuleKind.IMPORT_DECL).stream()
                      .map(node -> STATIC_IMPORT.matcher(text(node).trim()))
                      .filter(Matcher::find)
                      .flatMap(imported -> callsOf(masked,
                                                   imported.group(1),
                                                   imported.group(2)));
    }

    private static Stream<Call> callsOf(String masked, String typeName, String member) {
        return Pattern.compile("(?<![\\w$.])" + Pattern.quote(member) + "\\s*\\(")
                      .matcher(masked)
                      .results()
                      .map(match -> Call.call(match.start(),
                                              typeName));
    }

    private static boolean isIoType(Cursor root, String packageName, String typeName, LintContext ctx) {
        var candidates = TypeReferences.candidatesFor(root, packageName, typeName);

        return candidates.size() == 1 && ctx.tree()
                                            .filter(tree -> candidates.stream()
                                                                      .allMatch(candidate -> isIoTarget(tree, candidate)))
                                            .isPresent();
    }

    private static boolean isIoTarget(PackageTree tree, String qualifiedName) {
        return PackageTree.target(qualifiedName)
                          .filter(tree::own)
                          .filter(target -> IoCode.isIoPackage(tree, target))
                          .isPresent();
    }

    private static int lineAt(String masked, int offset) {
        return MapperSafety.newlinesBefore(masked, offset) + 1;
    }

    private static Diagnostic diagnostic(String masked, Call call, LintContext ctx) {
        return Diagnostic.diagnostic(RULE_ID,
                                     ctx.severityFor(RULE_ID),
                                     ctx.fileName(),
                                     lineAt(masked, call.offset()),
                                     call.offset() - masked.lastIndexOf('\n', call.offset() - 1),
                                     "Business code calls a factory of an I/O type: '" + call.typeName() + "'",
                                     "Take the step as a parameter of the factory; assembly creates it.");
    }
}
