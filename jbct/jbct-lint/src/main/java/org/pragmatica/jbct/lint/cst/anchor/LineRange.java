package org.pragmatica.jbct.lint.cst.anchor;

/// An inclusive range of source lines: the body of one static factory (#2528).
public record LineRange(int start, int end) {
    public static LineRange lineRange(int start, int end) {
        return new LineRange(start, end);
    }

    /// Whether `line` lies inside the range.
    public boolean covers(int line) {
        return line >= start && line <= end;
    }
}
