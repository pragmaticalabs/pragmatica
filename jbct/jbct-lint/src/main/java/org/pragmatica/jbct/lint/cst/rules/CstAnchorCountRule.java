package org.pragmatica.jbct.lint.cst.rules;

import java.util.Set;
import java.util.stream.Stream;

import org.pragmatica.jbct.config.JbctMode;
import org.pragmatica.jbct.lint.Diagnostic;
import org.pragmatica.jbct.lint.cst.FileFacts;
import org.pragmatica.jbct.lint.cst.LintRule;
import org.pragmatica.jbct.lint.cst.RootFacts;
import org.pragmatica.jbct.lint.cst.RunRule;
import org.pragmatica.jbct.lint.cst.anchor.Anchor;


/// JBCT-ANC-01: a package holds one anchor (#2528): one package is one use case.
///
/// A package with two or more anchors ([PackageClass#REFUSED_ANC01]) gets a finding on EVERY anchor, at the anchor's
/// line, not on "all but the first": the verdict then does not depend on the order the files are read in. A suppression on
/// the anchored type silences that anchor only.
///
/// Business mode only, and only over a source root the run gave a package tree and linted whole ([AnchorLayout]): a test
/// root, a root without `basePackage` and a partial run get none. Severity ships at WARNING.
public class CstAnchorCountRule implements RunRule {
    private static final String RULE_ID = "JBCT-ANC-01";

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
                           .map(CstAnchorCountRule::findings)
                           .or(Stream.empty());
    }

    private static Stream<Diagnostic> findings(AnchorLayout layout) {
        return layout.filesIn(PackageClass.REFUSED_ANC01)
                     .flatMap(facts -> anchorFindings(layout, facts));
    }

    private static Stream<Diagnostic> anchorFindings(AnchorLayout layout, FileFacts facts) {
        return facts.anchors()
                    .stream()
                    .flatMap(anchor -> layout.report(RULE_ID,
                                                     facts,
                                                     anchor.line(),
                                                     message(facts, anchor),
                                                     "Give each anchor its own package, or make the package a composing use case "
                                                    + "with its steps and the other use cases in packages below it."));
    }

    private static String message(FileFacts facts, Anchor anchor) {
        return "Package '" + facts.packageName()
             + "' holds more than one anchor (@UseCase/@Slice): '" + anchor.typeName()
             + "' shares it";
    }
}
