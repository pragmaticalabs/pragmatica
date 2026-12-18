package org.pragmatica.jbct.lint.cst;

import java.util.List;


/// One use of a type in a file's code (#2528): where it is written and the qualified names it can denote.
///
/// `candidates` are the qualified type names the written name may stand for (`app.orders.HoldSeat`,
/// `app.orders.HoldSeat.Request`), read from the file alone, without type resolution: a simple name stands for the type
/// of the same name in the file's own package, for the one its single-type import names, or, when no single-type import
/// names it, for one in a package imported on demand; a package-qualified name stands for itself, and a name that
/// starts with a type name for that name's candidates followed by the rest. The reference is a use in a body or a signature, never an
/// import line, and a name the file declares itself is no reference here.
public record TypeReference(int line, int column, List<String> candidates) {
    public TypeReference {
        candidates = List.copyOf(candidates);
    }

    public static TypeReference typeReference(int line, int column, List<String> candidates) {
        return new TypeReference(line, column, candidates);
    }
}
