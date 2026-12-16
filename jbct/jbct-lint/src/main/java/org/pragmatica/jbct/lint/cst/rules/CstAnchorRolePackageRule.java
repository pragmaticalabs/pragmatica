package org.pragmatica.jbct.lint.cst.rules;

import java.util.Set;
import java.util.stream.Stream;

import org.pragmatica.jbct.config.JbctMode;
import org.pragmatica.jbct.lint.Diagnostic;
import org.pragmatica.jbct.lint.cst.FileFacts;
import org.pragmatica.jbct.lint.cst.LintRule;
import org.pragmatica.jbct.lint.cst.RootFacts;
import org.pragmatica.jbct.lint.cst.RunRule;


/// JBCT-ANC-02: `io` and `shared` sit beside or above a use case, never below one, and hold no anchor (#2528).
///
/// Two reads of the class table ([PackageClasses]):
///
///   - (a) the topmost [PackageClass#SHARED] package that has a use-case node ([PackageClass#USE_CASE_NODE]) above it, at
///     the package's first file, line 1: a use case owns its steps, shared code belongs to the grouping above. `io` below
///     a use case, and `shared` beside or below a grouping package, are clean.
///   - (b) every anchor in an [PackageClass#IO] or [PackageClass#SHARED] package, at the anchor's line: a use case is
///     not shared and not an adapter, wherever the role package lies.
///
/// A package-level finding has no natural line, so it sits on line 1 of a file; a suppression silences it only if its scope
/// covers that line. Business mode only, and only over a root the run gave a tree and linted whole ([AnchorLayout]).
/// Severity ships at WARNING.
public class CstAnchorRolePackageRule implements RunRule {
    private static final String RULE_ID = "JBCT-ANC-02";

    @Override
    public String ruleId() {
        return RULE_ID;
    }

    @Override
    public Set<JbctMode> modes() {
        return LintRule.BUSINESS_ONLY;
    }

    @Override
    public Stream<Diagnostic> evaluate(RootFacts root) {
        return AnchorLayout.anchorLayout(root)
                           .map(CstAnchorRolePackageRule::findings)
                           .or(Stream.empty());
    }

    private static Stream<Diagnostic> findings(AnchorLayout layout) {
        return Stream.concat(sharedBelowUseCase(layout), anchorsInRolePackages(layout));
    }

    private static Stream<Diagnostic> sharedBelowUseCase(AnchorLayout layout) {
        return topmostSharedBelowUseCase(layout).flatMap(name -> firstFileFindings(layout, name));
    }

    private static Stream<Diagnostic> firstFileFindings(AnchorLayout layout, String name) {
        return layout.firstFile(name)
                     .stream()
                     .flatMap(facts -> sharedFinding(layout, facts));
    }

    private static Stream<String> topmostSharedBelowUseCase(AnchorLayout layout) {
        return layout.classes()
                     .keySet()
                     .stream()
                     .filter(name -> sharedBelowUseCaseTop(layout, name));
    }

    private static boolean sharedBelowUseCaseTop(AnchorLayout layout, String name) {
        return layout.classes()
                     .get(name) == PackageClass.SHARED
               && belowUseCase(layout, name)
               && !sharedParent(layout, name);
    }

    private static Stream<Diagnostic> sharedFinding(AnchorLayout layout, FileFacts facts) {
        return layout.report(RULE_ID,
                             facts,
                             1,
                             "Package '" + facts.packageName() + "' is shared code below a use case",
                             "A use case owns its steps: move the shared code beside the use case "
                            + "or into the grouping package above it.");
    }

    private static boolean belowUseCase(AnchorLayout layout, String name) {
        return PackageClasses.ancestors(layout.tree(),
                                        name)
                             .stream()
                             .anyMatch(ancestor -> layout.classes()
                                                         .get(ancestor) == PackageClass.USE_CASE_NODE);
    }

    private static boolean sharedParent(AnchorLayout layout, String name) {
        return PackageClasses.ancestors(layout.tree(),
                                        name)
                             .stream()
                             .limit(1)
                             .anyMatch(parent -> layout.classes()
                                                       .get(parent) == PackageClass.SHARED);
    }

    private static Stream<Diagnostic> anchorsInRolePackages(AnchorLayout layout) {
        return Stream.concat(layout.filesIn(PackageClass.IO),
                             layout.filesIn(PackageClass.SHARED))
                     .flatMap(facts -> anchorFindings(layout, facts));
    }

    private static Stream<Diagnostic> anchorFindings(AnchorLayout layout, FileFacts facts) {
        return facts.anchors()
                    .stream()
                    .flatMap(anchor -> layout.report(RULE_ID,
                                                     facts,
                                                     anchor.line(),
                                                     "Anchor '" + anchor.typeName()
                                                    + "' sits in the role package '" + facts.packageName()
                                                    + "'",
                                                     "A use case is neither shared code nor an adapter: give it a package "
                                                    + "of its own beside the role package."));
    }
}
