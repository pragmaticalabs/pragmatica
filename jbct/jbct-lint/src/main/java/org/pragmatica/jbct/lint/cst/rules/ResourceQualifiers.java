package org.pragmatica.jbct.lint.cst.rules;

import java.util.stream.Stream;

import org.pragmatica.jbct.parser.Cursor;
import org.pragmatica.jbct.parser.RuleKind;

import static org.pragmatica.jbct.parser.CstNodes.*;


/// The resource qualifiers a compilation unit declares: its annotation types meta-annotated `@ResourceQualifier`, by
/// package, enclosing types and simple name. A run collects them from its main sources so that a project's own qualifier is read like a
/// platform one ([SliceResources]). A run also collects every annotation type its sources declare. A qualifier declared
/// only in a dependency is in neither set, so the slice parameter it marks is left unchecked, with a warning.
public sealed interface ResourceQualifiers permits ResourceQualifiers.unused {
    record unused() implements ResourceQualifiers {}

    String MARKER = "ResourceQualifier";
    String QUALIFIED_MARKER = "org.pragmatica.aether.slice.annotation." + MARKER;

    /// Every annotation type the compilation unit declares.
    static Stream<String> annotationsDeclaredIn(Cursor root) {
        return findAll(root, RuleKind.TYPE_KIND).stream()
                      .filter(type -> !childrenByRule(type, RuleKind.ANNOTATION_DECL).isEmpty())
                      .map(type -> SliceResources.qualifiedName(root, type));
    }

    static Stream<String> declaredIn(Cursor root) {
        var imported = ImportedNames.importedNames(root);

        return SliceResources.marked(root, RuleKind.ANNOTATION_DECL, QUALIFIED_MARKER, imported).map(found -> SliceResources.qualifiedName(root,
                                                                                                                                           found.type()));
    }
}
