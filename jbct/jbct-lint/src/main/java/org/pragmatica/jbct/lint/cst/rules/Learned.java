package org.pragmatica.jbct.lint.cst.rules;

/// Reasons why a dropped-looking call loses no failure (#4548). Each one is switched on by itself, so that its effect can
/// be counted.
public enum Learned {
    /// A failure handler stands in the same chain, behind the last step that can fail.
    CHAIN_HANDLER,
    /// The method also tests, folds, handles or returns the variable the call is made on.
    SAME_VARIABLE,
    /// `Promise.allOf(..)` always succeeds; an Option has no failure to lose.
    NEVER_FAILS,
    /// Every return of the called method in the same file cannot fail or reports its own failure.
    SAME_FILE_CALLEE
}
