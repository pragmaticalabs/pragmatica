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
import org.pragmatica.jbct.lint.cst.anchor.Anchor;
import org.pragmatica.jbct.lint.cst.anchor.AnchorDetector;
import org.pragmatica.jbct.lint.tree.PackageTree;
import org.pragmatica.jbct.lint.tree.PackageTree.Role;
import org.pragmatica.jbct.parser.Cursor;
import org.pragmatica.jbct.parser.RuleKind;
import org.pragmatica.lang.Option;

import static org.pragmatica.jbct.parser.CstNodes.*;
import static org.pragmatica.lang.Option.none;


/// JBCT-IO-01: business code does not reference an I/O package (#2528, invariant I2).
///
/// A file of the package tree whose role is not `io` is business code, and a reference in it to a package of the I/O
/// catalog is flagged at the reference. The I/O code of a project is the `io` packages and the static factories of the
/// step interfaces nested in an anchored use case ([Anchor#inStepFactory]): a reference inside a `io` file or inside such a
/// factory body is clean, the same reference in `execute` or in any other method is flagged. A `shared` package is no
/// I/O package.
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
/// arguments is not read. List the names to get them judged.
///
/// Business mode only, and only for a main file of a root the run gave a tree, inside that tree and not excluded from
/// it: test roots, roots without `basePackage` and refused roots get none, so the rule stays silent there. Severity
/// ships at WARNING. It coexists with JBCT-MIX-01 for now: both can fire on one import line.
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
        var packageName = packageName(root);

        return ctx.shouldLint(packageName)
               ? businessTree(ctx, packageName).map(_ -> diagnosticsOf(root, source, packageName, ctx))
                             .or(Stream.<Diagnostic> empty())
               : Stream.empty();
    }

    private static Option<PackageTree> businessTree(LintContext ctx, String packageName) {
        return ctx.tree()
                  .filter(tree -> isBusinessPackage(tree, packageName));
    }

    /// A package of the tree whose role is not `io`.
    private static boolean isBusinessPackage(PackageTree tree, String packageName) {
        return tree.own(packageName) && tree.role(packageName)
                                            .filter(role -> role == Role.IO)
                                            .isEmpty();
    }

    private static Stream<Diagnostic> diagnosticsOf(Cursor root, String source, String packageName, LintContext ctx) {
        return Stream.concat(wildcardDiagnostics(root, ctx), useDiagnostics(root, source, packageName, ctx));
    }

    private static Stream<Diagnostic> useDiagnostics(Cursor root, String source, String packageName, LintContext ctx) {
        var anchors = AnchorDetector.anchorsOf(root, source);

        return TypeReferences.typeReferencesOf(root, packageName)
                             .stream()
                             .filter(reference -> !inStepFactory(anchors, reference))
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

    private static boolean inStepFactory(List<Anchor> anchors, TypeReference reference) {
        return anchors.stream()
                      .anyMatch(anchor -> anchor.inStepFactory(reference.line()));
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
