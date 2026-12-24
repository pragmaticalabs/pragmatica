package org.pragmatica.jbct.lint.cst;

import java.util.stream.Stream;

import org.pragmatica.jbct.lint.Diagnostic;


/// A lint rule that judges the whole run once every file has been seen, rather than one file at a time (#2525).
///
/// The run hands it one source root at a time, as [RootFacts]; the rule applies its own severity
/// (`ctx.severityFor`), the root's mode and exclusions, and the suppression of the type a finding sits on
/// ([FileFacts#suppresses]). It is a catalog subtype so that a rule of this kind enters the registry invariants like
/// any other.
public non-sealed interface RunRule extends LintRule {
    /// The findings of this rule over one source root of the run.
    Stream<Diagnostic> evaluate(RootFacts root);
}
