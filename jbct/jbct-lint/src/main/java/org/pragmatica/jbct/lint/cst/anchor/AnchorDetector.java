package org.pragmatica.jbct.lint.cst.anchor;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import org.pragmatica.jbct.lint.cst.SuppressionExtractor;
import org.pragmatica.jbct.lint.cst.anchor.Anchor.Kind;
import org.pragmatica.jbct.lint.cst.filetype.FileType;
import org.pragmatica.jbct.lint.cst.filetype.FileTypeClassifier;
import org.pragmatica.jbct.parser.Cursor;
import org.pragmatica.jbct.parser.CstNodes;
import org.pragmatica.jbct.parser.LineIndex;
import org.pragmatica.jbct.parser.RuleKind;
import org.pragmatica.lang.Option;

import static org.pragmatica.jbct.parser.CstNodes.*;


/// The single recogniser of anchors (#2528, #2524 acceptance 2, plan §2.2 I1): a type is an anchor iff it carries
/// `@UseCase` (`org.pragmatica.lang.UseCase`) or `@Slice` (`org.pragmatica.aether.slice.annotation.Slice`).
///
/// An annotation names its type through an import of that type, an on-demand import of its package, or its fully
/// qualified name, never through the simple name alone: a `@Slice` of another library, or one with no import at all,
/// is not an anchor. A single-type import of another `Slice` wins over an on-demand import of the real package, as it
/// does in Java. One type is one anchor even with both annotations. A nested type carrying the annotation is an anchor
/// of its own; a local type is not a member and is never read.
///
/// The facts are read from the CST alone (no type resolution): the annotations are the leading children of the node
/// that holds the type, and the abstract-method count and the nested step interfaces come from [FileTypeClassifier].
public final class AnchorDetector {
    private static final Marker USE_CASE = new Marker("UseCase", "org.pragmatica.lang");
    private static final Marker SLICE = new Marker("Slice", "org.pragmatica.aether.slice.annotation");
    private static final String ON_DEMAND = ".*";

    private AnchorDetector() {}

    /// One annotation the detector reads: its simple name and the package that owns it.
    private record Marker(String simpleName, String packageName) {
        String qualifiedName() {
            return packageName + "." + simpleName;
        }
    }

    /// What a file imports: single-type imports by simple name, and the packages imported on demand.
    private record Imports(Map<String, String> single, Set<String> onDemand) {
        boolean resolvesTo(String annotationName, Marker marker) {
            return annotationName.contains(".")
                   ? annotationName.equals(marker.qualifiedName())
                   : annotationName.equals(marker.simpleName()) && importsMarker(marker);
        }

        private boolean importsMarker(Marker marker) {
            return Option.option(single.get(marker.simpleName()))
                         .map(marker.qualifiedName()::equals)
                         .or(() -> onDemand.contains(marker.packageName()));
        }
    }

    /// The anchors of the compilation unit rooted at `root`, in source order.
    public static List<Anchor> anchorsOf(Cursor root, String source) {
        var imports = importsOf(root);
        var lines = new LineIndex(source);

        return findAll(root, RuleKind.TYPE_KIND).stream()
                      .filter(type -> !FileTypeClassifier.isLocalDeclaration(root, type))
                      .flatMap(type -> anchorOf(root, type, imports, lines, source).stream())
                      .toList();
    }

    private static Option<Anchor> anchorOf(Cursor root, Cursor type, Imports imports, LineIndex lines, String source) {
        return findAncestorPath(root, type).flatMap(path -> kindOf(path, imports).map(kind -> anchor(root,
                                                                                                     type,
                                                                                                     path,
                                                                                                     kind,
                                                                                                     lines,
                                                                                                     source)));
    }

    private static Anchor anchor(Cursor root,
                                 Cursor type,
                                 List<Cursor> path,
                                 Kind kind,
                                 LineIndex lines,
                                 String source) {
        return Anchor.anchor(dottedName(path),
                             kind,
                             abstractMethodCount(root, type),
                             type.startLine(),
                             stepFactories(root, type, lines, source));
    }

    /// The kind an anchor carries: `SLICE` when `@Slice` is among the type's annotations, `USE_CASE` when only
    /// `@UseCase` is, none when neither is.
    private static Option<Kind> kindOf(List<Cursor> path, Imports imports) {
        var names = annotationNames(path);
        var slice = names.stream().anyMatch(name -> imports.resolvesTo(name, SLICE));
        var useCase = names.stream().anyMatch(name -> imports.resolvesTo(name, USE_CASE));

        return slice
               ? Option.some(Kind.SLICE)
               : useCase
                 ? Option.some(Kind.USE_CASE)
                 : Option.none();
    }

    /// The annotations of a type are children of the node that holds its `TypeKind`, siblings of it (grammar:
    /// `Annotation* Modifier* TypeKind`): the second-to-last node of the path.
    private static List<String> annotationNames(List<Cursor> path) {
        return childrenByRule(path.get(path.size() - 2),
                              RuleKind.ANNOTATION).stream()
                             .map(AnchorDetector::annotationName)
                             .toList();
    }

    private static String annotationName(Cursor annotation) {
        return findFirst(annotation, RuleKind.QUALIFIED_NAME).map(CstNodes::tokenText)
                        .or("");
    }

    private static String dottedName(List<Cursor> path) {
        return path.stream()
                   .filter(node -> node.kindIs(RuleKind.TYPE_KIND))
                   .map(FileTypeClassifier::declaredName)
                   .reduce((outer, inner) -> outer + "." + inner)
                   .orElse("");
    }

    private static int abstractMethodCount(Cursor root, Cursor type) {
        return (int) FileTypeClassifier.directMethods(root, type)
                                       .stream()
                                       .filter(method -> FileTypeClassifier.isAbstractMethod(root, method))
                                       .count();
    }

    /// The line ranges of the static factories, signature and body, of the step interfaces nested directly in `type`.
    public static List<LineRange> stepFactoriesOf(Cursor root, Cursor type, String source) {
        return stepFactories(root, type, new LineIndex(source), source);
    }

    private static List<LineRange> stepFactories(Cursor root, Cursor type, LineIndex lines, String source) {
        return FileTypeClassifier.directNestedTypes(root, type)
                                 .stream()
                                 .filter(nested -> FileTypeClassifier.isInMemberListOf(root, type, nested))
                                 .filter(nested -> FileTypeClassifier.classifyType(root, nested) == FileType.STEP_INTERFACE)
                                 .flatMap(step -> FileTypeClassifier.directMethods(root, step).stream())
                                 .filter(method -> FileTypeClassifier.isStatic(root, method))
                                 .filter(method -> methodBody(method).isPresent())
                                 .map(method -> rangeOf(method, lines, source))
                                 .toList();
    }

    private static LineRange rangeOf(Cursor member, LineIndex lines, String source) {
        return LineRange.lineRange(lines.lineAt(member.spanStart()),
                                   lines.lineAt(SuppressionExtractor.lastContentOffset(source,
                                                                                       member.spanStart(),
                                                                                       member.spanEnd())));
    }

    private static Imports importsOf(Cursor root) {
        var names = findAll(root, RuleKind.IMPORT_DECL).stream()
                           .flatMap(declaration -> typeImport(declaration).stream())
                           .toList();

        return new Imports(names.stream()
                                .filter(name -> !name.endsWith(ON_DEMAND))
                                .collect(Collectors.toMap(AnchorDetector::simpleName,
                                                          name -> name,
                                                          (first, _) -> first)),
                           names.stream()
                                .filter(name -> name.endsWith(ON_DEMAND))
                                .map(name -> name.substring(0,
                                                            name.length() - ON_DEMAND.length()))
                                .collect(Collectors.toSet()));
    }

    /// The qualified name an `import` declaration brings in (`a.b.C`, or `a.b.*` on demand), none for a static import: it
    /// names a member, never a type read as an annotation. `import static` is the only import whose tokens are not
    /// exactly `import <name>;`.
    private static Option<String> typeImport(Cursor declaration) {
        return importedName(declaration).filter(name -> tokenText(declaration).equals("import" + name + ";"));
    }

    /// A single-type import is a `QualifiedImportName`; an on-demand one a `QualifiedName` followed by `.*`.
    private static Option<String> importedName(Cursor declaration) {
        var single = childByRule(declaration, RuleKind.QUALIFIED_IMPORT_NAME).map(CstNodes::tokenText);

        return single.isPresent()
               ? single
               : childByRule(declaration, RuleKind.QUALIFIED_NAME).map(name -> tokenText(name) + ON_DEMAND);
    }

    private static String simpleName(String qualifiedName) {
        return qualifiedName.substring(qualifiedName.lastIndexOf('.') + 1);
    }
}
