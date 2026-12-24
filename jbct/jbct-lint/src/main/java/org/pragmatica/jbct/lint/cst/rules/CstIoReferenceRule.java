package org.pragmatica.jbct.lint.cst.rules;

import java.util.List;
import java.util.Set;
import java.util.stream.Stream;

import org.pragmatica.jbct.config.JbctMode;
import org.pragmatica.jbct.lint.Diagnostic;
import org.pragmatica.jbct.lint.LintContext;
import org.pragmatica.jbct.lint.cst.CstLintRule;
import org.pragmatica.jbct.lint.cst.LintRule;
import org.pragmatica.jbct.lint.cst.TypeReference;
import org.pragmatica.jbct.lint.tree.PackageTree;
import org.pragmatica.jbct.parser.Cursor;
import org.pragmatica.jbct.parser.RuleKind;
import org.pragmatica.lang.Option;

import static org.pragmatica.jbct.parser.CstNodes.*;
import static org.pragmatica.lang.Option.none;


/// JBCT-IO-01: I/O references only in I/O code (#2527). It covers what JBCT-MIX-01's domain-package import check covers, by place; MIX-01 stays until this rule is at ERROR.
///
/// I/O code ([IoCode]) is an `io` package of the tree and the static factories of the step interfaces nested in a use
/// case. A reference to a package of the I/O catalog anywhere else in a judged file is flagged at the reference: the
/// same reference in `execute` or in any other method of the use case is flagged.
///
/// The catalog is the JDK I/O packages (`java.io`, `java.nio` without `java.nio.charset`, `java.net`, `java.sql`,
/// `javax.net`), the framework packages Spring, Jakarta/JavaX persistence/servlet/ws, Jackson, jOOQ, Hibernate, Reactor
/// core and Micrometer, and `org.pragmatica.aether.resource`; a prefix matches on a package segment boundary, so
/// `org.pragmatica.lang.io` and `java.util.concurrent` are not in it.
///
/// A reference is a use, not an import: an import of a catalog package is not itself one. It is (a) a simple name an
/// import of the catalog binds, used in code, (b) a fully-qualified name in code (`java.net.URI.create(...)`), or (c) a
/// call qualifier of such a name (`Files.readString(path)`), all as read by [TypeReferences]; and (d) an on-demand
/// import of a catalog package, judged at its own line since the names it binds are unknown (a static on-demand import
/// of a catalog class is the same). False negatives, syntax only: a name an on-demand import binds is not read as a
/// use, a static single-member import used unqualified (`readString(path)`) is not read, a call with explicit type
/// arguments is not read.
///
/// Business mode only, and only for a judged file ([IoCode]): test roots are not judged. Severity ships at WARNING (it rises to ERROR once the examples are clean).
public class CstIoReferenceRule implements CstLintRule {
    private static final String RULE_ID = "JBCT-IO-01";
    private static final String ON_DEMAND = ".*";
    private static final String CHARSET = "java.nio.charset";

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
        return IoCode.judged(root, source, ctx)
                     .filter(code -> !code.wholeFile())
                     .map(code -> diagnosticsOf(root, code, ctx))
                     .or(Stream.<Diagnostic> empty());
    }

    private static Stream<Diagnostic> diagnosticsOf(Cursor root, IoCode code, LintContext ctx) {
        return Stream.concat(wildcardDiagnostics(root, ctx), useDiagnostics(root, code, ctx));
    }

    private static Stream<Diagnostic> useDiagnostics(Cursor root, IoCode code, LintContext ctx) {
        return TypeReferences.typeReferencesOf(root,
                                               packageName(root))
                             .stream()
                             .filter(reference -> !code.covers(reference.line()))
                             .flatMap(reference -> useDiagnostic(reference, ctx));
    }

    private static Stream<Diagnostic> useDiagnostic(TypeReference reference, LintContext ctx) {
        return ioPackageOf(reference).map(target -> diagnostic(reference.line(),
                                                               reference.column(),
                                                               target,
                                                               ctx))
                          .stream();
    }

    private static Stream<Diagnostic> wildcardDiagnostics(Cursor root, LintContext ctx) {
        return findAll(root, RuleKind.IMPORT_DECL).stream()
                      .flatMap(node -> wildcardDiagnostic(node, ctx));
    }

    private static Stream<Diagnostic> wildcardDiagnostic(Cursor importDecl, LintContext ctx) {
        return wildcardTarget(importDecl).map(target -> diagnostic(startLine(importDecl),
                                                                   startColumn(importDecl),
                                                                   target,
                                                                   ctx))
                             .stream();
    }

    /// The catalog package a reference points at: only a name with one candidate is read, since several mean the names
    /// of on-demand imports, which their own import line judges.
    private static Option<String> ioPackageOf(TypeReference reference) {
        return reference.candidates()
                        .size() == 1
               ? ioPackage(reference.candidates().getFirst())
               : none();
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
