package org.pragmatica.jbct.lint.cst.rules;

import java.util.stream.Stream;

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

        return findAll(root, RuleKind.TYPE_DECL).stream()
                      .filter(declaration -> findFirst(declaration, RuleKind.ANNOTATION_DECL).isPresent())
                      .filter(declaration -> isMarked(declaration, imported))
                      .flatMap(declaration -> findFirst(declaration, RuleKind.ANNOTATION_DECL).stream())
                      .map(type -> packageName(root) + "." + declaredName(text(type)));
    }

    private static boolean isMarked(Cursor declaration, ImportedNames imported) {
        return childrenByRule(declaration, RuleKind.ANNOTATION).stream()
                             .flatMap(annotation -> findFirst(annotation, RuleKind.QUALIFIED_NAME).stream())
                             .map(name -> tokenText(name))
                             .anyMatch(name -> name.equals(QUALIFIED_MARKER) || imported.bindingFor(name, false)
                                                                                        .map(binding -> binding.qualifiedName()
                                                                                                               .equals(QUALIFIED_MARKER))
                                                                                        .or(false));
    }

    private static String declaredName(String declaration) {
        var start = declaration.indexOf("interface") + "interface".length();

        return declaration.substring(start, declaration.indexOf('{')).strip();
    }
}
