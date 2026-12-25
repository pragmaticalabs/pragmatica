package org.pragmatica.jbct.lint.cst.rules;

import java.util.stream.Stream;

import org.pragmatica.jbct.lint.cst.filetype.FileTypeClassifier;
import org.pragmatica.jbct.parser.Cursor;
import org.pragmatica.jbct.parser.RuleKind;

import static org.pragmatica.jbct.parser.CstNodes.*;


/// The resource qualifiers a compilation unit declares: its annotation types meta-annotated `@ResourceQualifier`, by
/// package and simple name. A run collects them from its main sources so that a project's own qualifier is read like a
/// platform one ([SliceResources]); a qualifier declared only in a dependency is not seen.
public sealed interface ResourceQualifiers permits ResourceQualifiers.unused {
    record unused() implements ResourceQualifiers {}

    String MARKER = "ResourceQualifier";
    String QUALIFIED_MARKER = "org.pragmatica.aether.slice.annotation." + MARKER;

    static Stream<String> declaredIn(Cursor root) {
        var imported = ImportedNames.importedNames(root);

        return SliceResources.marked(root, RuleKind.ANNOTATION_DECL, QUALIFIED_MARKER, imported).map(found -> packageName(root)
                                                                                                             + "." + FileTypeClassifier.declaredName(found.type()));
    }
}
