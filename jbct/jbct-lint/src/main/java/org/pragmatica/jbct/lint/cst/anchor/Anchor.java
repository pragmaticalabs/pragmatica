package org.pragmatica.jbct.lint.cst.anchor;

import java.util.List;


/// One anchor: a type that carries `@UseCase` or `@Slice` (#2528, plan §2.1). A type carrying both is one anchor.
///
/// `typeName` is the dotted path from the top-level type (`Outer.Inner` for a nested type). `kind` is `SLICE` when the
/// type carries `@Slice`, else `USE_CASE`. `methodCount` is the exact number of abstract methods the type declares
/// (a single-method and a multi-method slice are both one use-case node, Q1; the count is what tells them apart).
/// `line` is the line of the type declaration, inside the range an enclosing-type suppression covers.
/// `stepFactoryBodies` are the line ranges of the static factories (signature and body) of the step interfaces nested
/// directly in the type.
public record Anchor(String typeName, Kind kind, int methodCount, int line, List<LineRange> stepFactoryBodies) {
    public enum Kind {
        USE_CASE,
        SLICE
    }

    public Anchor {
        stepFactoryBodies = List.copyOf(stepFactoryBodies);
    }

    public static Anchor anchor(String typeName,
                                Kind kind,
                                int methodCount,
                                int line,
                                List<LineRange> stepFactoryBodies) {
        return new Anchor(typeName, kind, methodCount, line, stepFactoryBodies);
    }

    /// Whether `line` lies in a static factory of a step interface nested in this anchor.
    public boolean inStepFactory(int line) {
        return stepFactoryBodies.stream()
                                .anyMatch(range -> range.covers(line));
    }
}
