package org.pragmatica.jbct.lint.cst.rules;

/// The class of one package of a source root (#2528, class table I3): what the anchors in and below it make of it.
/// [PackageClasses] derives it from the anchors of the root and its package tree; the anchor structure rules (ANC-01..04)
/// are reads of it.
public enum PackageClass {
    /// Not an own package of the tree: outside the base package or excluded by `[lint.tree] exclude`.
    THIRD_PARTY,
    /// A package with an `io` segment.
    IO,
    /// A package with a `shared` segment and no `io` one.
    SHARED,
    /// Two or more anchors in one package (ANC-01).
    REFUSED_ANC01,
    /// One anchor and no anchored package below it: one use case.
    USE_CASE_NODE,
    /// A package with anchored packages below it (a subsystem, or a composing use case).
    GROUPING,
    /// A package without anchors below a use case: its steps.
    STEP_PACKAGE,
    /// A package without anchors that no use case owns.
    LOOSE
}
