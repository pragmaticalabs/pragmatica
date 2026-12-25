package org.pragmatica.jbct.lint.cst.rules;

import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import org.pragmatica.jbct.config.JbctMode;
import org.pragmatica.jbct.lint.Diagnostic;
import org.pragmatica.jbct.lint.DiagnosticSeverity;
import org.pragmatica.jbct.lint.LintContext;
import org.pragmatica.jbct.lint.cst.CstLintRule;
import org.pragmatica.jbct.lint.cst.LintRule;
import org.pragmatica.jbct.lint.cst.SuppressionExtractor;
import org.pragmatica.jbct.lint.cst.rules.NameHeads.NameHead;
import org.pragmatica.jbct.lint.tree.PackageTree;
import org.pragmatica.jbct.parser.Cursor;
import org.pragmatica.jbct.parser.LineIndex;
import org.pragmatica.jbct.parser.RuleKind;
import org.pragmatica.lang.Option;

import static org.pragmatica.jbct.parser.CstNodes.*;
import static org.pragmatica.lang.Option.none;
import static org.pragmatica.lang.Option.some;


/// JBCT-IO-01: I/O references only in I/O code (#2527). It replaces JBCT-MIX-01, judging by place and use: an unused import is not a finding.
///
/// I/O code ([IoCode]) is an `io` package of the tree and the static factories of the step interfaces nested in a use
/// case. A reference to a package of the I/O catalog anywhere else in a judged file is flagged at the reference: the
/// same reference in `execute` or in any other method of the use case is flagged.
///
/// The catalog is the JDK I/O packages (`java.io`, `java.nio` without `java.nio.charset`, `java.net`, `java.sql`,
/// `javax.net`), the framework packages Spring, Jakarta/JavaX persistence/servlet/ws, Jackson, jOOQ, Hibernate, Reactor
/// core and Micrometer, and `org.pragmatica.aether.resource`; a prefix matches on a package segment boundary, so
/// `org.pragmatica.lang.io` and `java.util.concurrent` are not in it. `org.pragmatica.aether.resource.aspect.Key` is
/// the one type of a catalog package that is no I/O: it marks the cache-key parameter of a slice method, which has no
/// other place to be written.
///
/// A reference is a use, not an import: an import of a catalog package is not itself one. It is (a) a name a single
/// import of the catalog binds, a type or a static member, or (b) a fully-qualified name (`java.net.URI.create(...)`),
/// in any position the grammar allows: the names are read from the code tokens ([NameHeads]), not from node kinds. And
/// it is (c) an on-demand import of a catalog package, judged at its own line since the names it binds are unknown (a
/// static on-demand import of a catalog class is the same); a `@SuppressWarnings` of this rule on every top-level type
/// silences that one.
///
/// Not a reference: comments, literals, the package and import declarations, a member name after `.` or `::`, and a
/// name the file declares itself ([ImportedNames]).
///
/// Allowed (C-2527-SLICE): a resource-qualified parameter of a slice's own factory, its annotation and type. The
/// resource it names is only handed on to a step factory of the project; any other use in that factory is flagged
/// ([SliceResources]). A parameter whose annotation is declared outside the run is a WARNING, not an error: the run
/// cannot tell whether it is a resource qualifier, and judges neither the parameter nor its uses.
///
/// Not seen (#2527): a hand-off is not followed into its target. Where a project type or the factory's own overload gives
/// the resource back, as in `Box.box(db)` with a generic holder `Box`, a later `held.value().query(id)` is not flagged.
/// Also allowed: `@PgSql` on a persistence interface and `@ResourceQualifier` on an annotation declaration, the
/// annotation only.
///
/// Business mode only, and only for a judged file ([IoCode]): test roots are not judged.
public class CstIoReferenceRule implements CstLintRule {
    private static final String RULE_ID = "JBCT-IO-01";
    private static final String ON_DEMAND = ".*";
    private static final String CHARSET = "java.nio.charset";
    private static final String CACHE_KEY = "org.pragmatica.aether.resource.aspect.Key";
    private static final Pattern QUALIFIED_TYPE = Pattern.compile("^[a-z_$][\\w$]*(?:\\.[a-z_$][\\w$]*)*\\.[A-Z]");

    private static final List<String> CATALOG = List.of("java.io",
                                                        "java.nio",
                                                        "java.net",
                                                        "java.sql",
                                                        "javax.net",
                                                        "org.springframework",
                                                        "jakarta.persistence",
                                                        "jakarta.ws",
                                                        "jakarta.servlet",
                                                        "javax.persistence",
                                                        "javax.servlet",
                                                        "com.fasterxml.jackson",
                                                        "org.jooq",
                                                        "org.hibernate",
                                                        "reactor.core",
                                                        "io.micrometer",
                                                        "org.pragmatica.aether.resource");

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
        return ctx.tree()
                  .flatMap(tree -> IoCode.judged(root, source, ctx)
                                         .filter(code -> !code.wholeFile())
                                         .map(code -> diagnosticsOf(root,
                                                                    source,
                                                                    code,
                                                                    tree.root(),
                                                                    ctx)))
                  .or(Stream.<Diagnostic> empty());
    }

    private static Stream<Diagnostic> diagnosticsOf(Cursor root,
                                                    String source,
                                                    IoCode code,
                                                    String basePackage,
                                                    LintContext ctx) {
        var resources = SliceResources.sliceResources(root, source, ctx, basePackage);

        return Stream.of(wildcardDiagnostics(root, source, ctx),
                         useDiagnostics(root, source, code, resources, ctx),
                         resourceUseDiagnostics(source, code, resources, ctx),
                         uncheckedDiagnostics(source, code, resources, ctx)).flatMap(found -> found);
    }

    private static Stream<Diagnostic> useDiagnostics(Cursor root,
                                                     String source,
                                                     IoCode code,
                                                     SliceResources resources,
                                                     LintContext ctx) {
        var imported = ImportedNames.importedNames(root);

        return NameHeads.nameHeads(root, source)
                        .stream()
                        .filter(head -> !code.covers(head.line()) && !resources.declares(head.offset()))
                        .flatMap(head -> useDiagnostic(head, imported, ctx));
    }

    private static Stream<Diagnostic> resourceUseDiagnostics(String source,
                                                             IoCode code,
                                                             SliceResources resources,
                                                             LintContext ctx) {
        var lines = new LineIndex(source);

        return resources.misuses()
                        .stream()
                        .filter(misuse -> !code.covers(lines.lineAt(misuse.offset())))
                        .map(misuse -> resourceDiagnostic(misuse, lines, ctx));
    }

    private static Diagnostic resourceDiagnostic(SliceResources.Misuse misuse, LineIndex lines, LintContext ctx) {
        return Diagnostic.diagnostic(RULE_ID,
                                     ctx.severityFor(RULE_ID),
                                     ctx.fileName(),
                                     lines.lineAt(misuse.offset()),
                                     lines.columnAt(misuse.offset()),
                                     "I/O in business code: resource parameter '" + misuse.name()
                                    + "' is used in the slice",
                                     "Hand the resource to the static factory of a step interface and call the step instead.");
    }

    private static Stream<Diagnostic> uncheckedDiagnostics(String source,
                                                           IoCode code,
                                                           SliceResources resources,
                                                           LintContext ctx) {
        var lines = new LineIndex(source);

        return resources.unchecked()
                        .stream()
                        .filter(unchecked -> !code.covers(lines.lineAt(unchecked.offset())))
                        .map(unchecked -> uncheckedDiagnostic(unchecked, lines, ctx));
    }

    private static Diagnostic uncheckedDiagnostic(SliceResources.Unchecked unchecked,
                                                  LineIndex lines,
                                                  LintContext ctx) {
        return Diagnostic.diagnostic(RULE_ID,
                                     unprovenSeverity(ctx),
                                     ctx.fileName(),
                                     lines.lineAt(unchecked.offset()),
                                     lines.columnAt(unchecked.offset()),
                                     "I/O type on a slice parameter: " + unchecked.annotation()
                                    + " declared outside this run, not checked",
                                     "Neither the parameter nor its uses are judged: the annotation may mark a resource.");
    }

    /// No error is claimed for what the run cannot prove.
    private static DiagnosticSeverity unprovenSeverity(LintContext ctx) {
        var configured = ctx.severityFor(RULE_ID);

        return configured == DiagnosticSeverity.ERROR
               ? DiagnosticSeverity.WARNING
               : configured;
    }

    private static Stream<Diagnostic> useDiagnostic(NameHead head, ImportedNames imported, LintContext ctx) {
        return ioPackageOf(head, imported).map(target -> diagnostic(head.line(),
                                                                    head.column(),
                                                                    target,
                                                                    ctx))
                          .stream();
    }

    /// The catalog package a name points at: through the import that binds it, else as written when it is qualified from
    /// a package to a type.
    private static Option<String> ioPackageOf(NameHead head, ImportedNames imported) {
        var binding = imported.bindingFor(head.first(), head.called());

        return binding.isPresent()
               ? binding.flatMap(bound -> usedIoPackage(bound.qualifiedName()))
               : some(head.dotted()).filter(CstIoReferenceRule::isQualified)
                     .flatMap(CstIoReferenceRule::usedIoPackage);
    }

    /// The catalog package a use of `qualifiedName` references; none for the cache key and outside the catalog.
    static Option<String> usedIoPackage(String qualifiedName) {
        return some(qualifiedName).filter(name -> !CACHE_KEY.equals(name))
                   .flatMap(CstIoReferenceRule::ioPackage);
    }

    private static boolean isQualified(String dotted) {
        return QUALIFIED_TYPE.matcher(dotted).find();
    }

    private static Stream<Diagnostic> wildcardDiagnostics(Cursor root, String source, LintContext ctx) {
        return isSilenced(root, source)
               ? Stream.empty()
               : findAll(root, RuleKind.IMPORT_DECL).stream()
                        .flatMap(node -> wildcardDiagnostic(node, ctx));
    }

    /// An import line is inside no declaration: it is silenced when every top-level type silences this rule.
    private static boolean isSilenced(Cursor root, String source) {
        var suppressions = SuppressionExtractor.extractSuppressions(root, source);
        var types = findAll(root, RuleKind.TYPE_DECL).stream()
                           .flatMap(declaration -> childrenByRule(declaration, RuleKind.TYPE_KIND).stream())
                           .toList();

        return ! types.isEmpty() && types.stream()
                                         .allMatch(type -> SuppressionExtractor.isSuppressed(suppressions,
                                                                                             RULE_ID,
                                                                                             startLine(type)));
    }

    private static Stream<Diagnostic> wildcardDiagnostic(Cursor importDecl, LintContext ctx) {
        return wildcardTarget(importDecl).map(target -> diagnostic(startLine(importDecl),
                                                                   startColumn(importDecl),
                                                                   target,
                                                                   ctx))
                             .stream();
    }

    private static Option<String> wildcardTarget(Cursor importDecl) {
        var body = ArchSupport.importBody(text(importDecl));

        return body.endsWith(ON_DEMAND)
               ? ioPackage(body)
               : none();
    }

    private static Option<String> ioPackage(String qualifiedName) {
        return PackageTree.target(qualifiedName).filter(CstIoReferenceRule::inCatalog);
    }

    private static boolean inCatalog(String packageName) {
        return ! PackageTree.anc(CHARSET, packageName) && CATALOG.stream().anyMatch(prefix -> PackageTree.anc(prefix,
                                                                                                              packageName));
    }

    private static Diagnostic diagnostic(int line, int column, String ioPackage, LintContext ctx) {
        return Diagnostic.diagnostic(RULE_ID,
                                     ctx.severityFor(RULE_ID),
                                     ctx.fileName(),
                                     line,
                                     column,
                                     "I/O reference in business code: package '" + ioPackage + "'",
                                     "Move the I/O to an 'io' package, or to the static factory of a step interface nested in the use case.");
    }
}
