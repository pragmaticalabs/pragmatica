package org.pragmatica.jbct.lint.cst.rules;

import java.util.List;
import java.util.Set;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import org.pragmatica.jbct.lint.cst.anchor.Anchor;
import org.pragmatica.jbct.lint.cst.anchor.Anchor.Kind;
import org.pragmatica.jbct.lint.cst.anchor.AnchorDetector;
import org.pragmatica.jbct.lint.cst.filetype.FileTypeClassifier;
import org.pragmatica.jbct.parser.Cursor;
import org.pragmatica.jbct.parser.RuleKind;

import static org.pragmatica.jbct.parser.CstNodes.*;


/// The resource-qualified parameters of the slice factories of one file (C-2527-SLICE): the static methods of a
/// `@Slice` interface named after it, and the annotations that only describe a declaration: `@PgSql` on a persistence
/// interface, `@ResourceQualifier` on an annotation declaration. `declarations` are the source spans of those parameters
/// and annotations; the rest of an annotated declaration stays judged. `misuses` are the places in the factory body that name such a parameter, when its type is an I/O type, other than to hand it on as a bare
/// argument to a `Type.type(...)` factory or to another overload of the slice factory.
record SliceResources(List<Span> declarations, List<Misuse> misuses) {
    /// The `@ResourceQualifier` annotations of the platform.
    private static final Set<String> PLATFORM = Set.of("org.pragmatica.aether.resource.db.Sql",
                                                       "org.pragmatica.aether.resource.db.PgSql",
                                                       "org.pragmatica.aether.resource.db.jooq.Jooq",
                                                       "org.pragmatica.aether.resource.http.Http",
                                                       "org.pragmatica.aether.resource.token.Jwt",
                                                       "org.pragmatica.aether.resource.notification.Notify");

    private static final String PG_SQL = "org.pragmatica.aether.resource.db.PgSql";
    private static final String RESOURCE_PACKAGE = "org.pragmatica.aether.resource.";
    private static final Set<String> BEFORE_A_VALUE = Set.of("return", "yield", "else", "throw");
    private static final String ON_DEMAND = ".*";

    record Span(int start, int end) {
        static Span span(int start, int end) {
            return new Span(start, end);
        }

        boolean covers(int offset) {
            return offset >= start && offset < end;
        }
    }

    record Misuse(String name, int offset) {
        static Misuse misuse(String name, int offset) {
            return new Misuse(name, offset);
        }
    }

    /// An annotation of a type declaration, with the `TypeKind` it is written on.
    record Marked(Cursor type, Cursor annotation) {
        static Marked marked(Cursor type, Cursor annotation) {
            return new Marked(type, annotation);
        }
    }

    /// One factory method of a slice, with the name it shares with its overloads.
    private record Factory(Cursor method, String name) {
        static Factory factory(Cursor method, String name) {
            return new Factory(method, name);
        }
    }

    /// One resource-qualified parameter of a factory.
    private record Resource(Factory factory, Cursor parameter) {
        static Resource resource(Factory factory, Cursor parameter) {
            return new Resource(factory, parameter);
        }
    }

    SliceResources {
        declarations = List.copyOf(declarations);
        misuses = List.copyOf(misuses);
    }

    boolean declares(int offset) {
        return declarations.stream()
                           .anyMatch(span -> span.covers(offset));
    }

    /// The resources of the file rooted at `root`; `declared` are the qualifiers the run's own sources declare.
    static SliceResources sliceResources(Cursor root, String source, Set<String> declared) {
        var slices = AnchorDetector.anchorsOf(root, source)
                                   .stream()
                                   .filter(anchor -> anchor.kind() == Kind.SLICE)
                                   .map(Anchor::typeName)
                                   .toList();
        var imported = ImportedNames.importedNames(root);
        var code = NameHeads.Code.code(root);
        var resources = findAll(root, RuleKind.TYPE_KIND).stream()
                               .flatMap(type -> factoriesOf(root, type, slices))
                               .flatMap(factory -> resourcesOf(root, factory, imported, declared))
                               .toList();

        return new SliceResources(Stream.concat(resources.stream().map(SliceResources::spanOf),
                                                metadata(root, imported))
                                        .toList(),
                                  resources.stream()
                                           .filter(resource -> isIoTyped(resource, imported, code))
                                           .flatMap(resource -> misusesOf(resource, code))
                                           .toList());
    }

    private static Stream<Span> metadata(Cursor root, ImportedNames imported) {
        return Stream.concat(marked(root, RuleKind.INTERFACE_DECL, PG_SQL, imported),
                             marked(root, RuleKind.ANNOTATION_DECL, ResourceQualifiers.QUALIFIED_MARKER, imported)).map(found -> Span.span(found.annotation()
                                                                                                                                                .spanStart(),
                                                                                                                                           found.annotation()
                                                                                                                                                .spanEnd()));
    }

    /// The annotations naming `annotation` on the type declarations of `kind`.
    static Stream<Marked> marked(Cursor root, RuleKind kind, String annotation, ImportedNames imported) {
        return findAll(root, RuleKind.TYPE_KIND).stream()
                      .filter(type -> !childrenByRule(type, kind).isEmpty())
                      .flatMap(type -> writtenOn(root, type))
                      .filter(found -> isNamed(root, found, annotation, imported));
    }

    private static Stream<Marked> writtenOn(Cursor root, Cursor type) {
        return annotationsOn(root, type).map(written -> Marked.marked(type, written));
    }

    private static boolean isNamed(Cursor root, Marked found, String annotation, ImportedNames imported) {
        return names(root, found.annotation(), imported).anyMatch(annotation::equals);
    }

    /// The annotations of a type are children of the node that holds its `TypeKind`, siblings of it.
    private static Stream<Cursor> annotationsOn(Cursor root, Cursor type) {
        return findAncestorPath(root, type).stream()
                               .filter(path -> path.size() > 1)
                               .flatMap(path -> childrenByRule(path.get(path.size() - 2),
                                                               RuleKind.ANNOTATION).stream());
    }

    /// The qualified names `annotation` may stand for.
    private static Stream<String> names(Cursor root, Cursor annotation, ImportedNames imported) {
        return findFirst(annotation, RuleKind.QUALIFIED_NAME).stream()
                        .flatMap(name -> candidates(root,
                                                    tokenText(name),
                                                    imported));
    }

    private static Stream<Factory> factoriesOf(Cursor root, Cursor type, List<String> slices) {
        var name = FileTypeClassifier.declaredName(type);
        var factory = decapitalize(name);

        return slices.stream()
                     .anyMatch(slice -> slice.equals(name) || slice.endsWith("." + name))
               ? FileTypeClassifier.directMethods(root, type)
                                   .stream()
                                   .filter(method -> FileTypeClassifier.isStatic(root, method))
                                   .filter(method -> FileTypeClassifier.methodName(method).equals(factory))
                                   .map(method -> Factory.factory(method, factory))
               : Stream.empty();
    }

    private static Stream<Resource> resourcesOf(Cursor root,
                                                Factory factory,
                                                ImportedNames imported,
                                                Set<String> declared) {
        var bodyStart = methodBody(factory.method()).map(Cursor::spanStart).or(factory.method().spanEnd());

        return findAll(factory.method(),
                       SliceResources::isParameter).stream()
                      .filter(parameter -> parameter.spanStart() < bodyStart)
                      .filter(parameter -> isQualified(root, parameter, imported, declared))
                      .map(parameter -> Resource.resource(factory, parameter));
    }

    private static boolean isParameter(Cursor node) {
        return node.kindIs(RuleKind.PLAIN_PARAM) || node.kindIs(RuleKind.LAST_PARAM);
    }

    private static boolean isQualified(Cursor root, Cursor parameter, ImportedNames imported, Set<String> declared) {
        return findAll(parameter, RuleKind.ANNOTATION).stream()
                      .flatMap(annotation -> names(root, annotation, imported))
                      .anyMatch(name -> PLATFORM.contains(name) || declared.contains(name));
    }

    /// The qualified names a written annotation name may stand for: as written when dotted, else its import, else this
    /// package and the packages imported on demand.
    private static Stream<String> candidates(Cursor root, String written, ImportedNames imported) {
        return written.contains(".")
               ? Stream.of(written)
               : imported.bindingFor(written, false)
                         .map(binding -> Stream.of(binding.qualifiedName()))
                         .or(() -> samePackageOrOnDemand(root, written));
    }

    private static Stream<String> samePackageOrOnDemand(Cursor root, String written) {
        var onDemand = findAll(root, RuleKind.IMPORT_DECL).stream()
                              .map(declaration -> ArchSupport.importBody(text(declaration)))
                              .filter(body -> body.endsWith(ON_DEMAND))
                              .map(body -> body.substring(0,
                                                          body.length() - ON_DEMAND.length()));

        return Stream.concat(Stream.of(packageName(root)),
                             onDemand)
                     .map(owner -> owner + "." + written);
    }

    private static Span spanOf(Resource resource) {
        return Span.span(resource.parameter().spanStart(),
                         resource.parameter().spanEnd());
    }

    /// Whether the parameter's type names a resource type: a name in its declaration, no annotation name, bound by an
    /// import of the resource packages or written from them.
    private static boolean isIoTyped(Resource resource, ImportedNames imported, NameHeads.Code code) {
        var span = spanOf(resource);

        return IntStream.range(0,
                               code.size())
                        .filter(index -> span.covers(code.offset(index)))
                        .filter(index -> code.isHead(index) && !code.is(index - 1, "@"))
                        .mapToObj(index -> boundName(index, imported, code))
                        .anyMatch(name -> name.startsWith(RESOURCE_PACKAGE));
    }

    /// The name at `index` as its import binds it, else as written.
    private static String boundName(int index, ImportedNames imported, NameHeads.Code code) {
        return imported.bindingFor(code.text(index),
                                   false)
                       .map(ImportedNames.Binding::qualifiedName)
                       .or(code.dotted(index));
    }

    private static Stream<Misuse> misusesOf(Resource resource, NameHeads.Code code) {
        var span = spanOf(resource);
        var name = IntStream.range(0,
                                   code.size())
                            .filter(index -> span.covers(code.offset(index)))
                            .mapToObj(code::text)
                            .reduce("",
                                    (_, last) -> last);

        return methodBody(resource.factory().method()).stream()
                         .flatMap(body -> misusesIn(body,
                                                    name,
                                                    resource.factory(),
                                                    code));
    }

    private static Stream<Misuse> misusesIn(Cursor body, String name, Factory factory, NameHeads.Code code) {
        return IntStream.range(0,
                               code.size())
                        .filter(index -> body.spanStart() <= code.offset(index) && code.offset(index) < body.spanEnd())
                        .filter(index -> code.isHead(index) && code.is(index, name))
                        .filter(index -> !isDeclaration(code, index) && !isHandedOn(code, index, factory))
                        .mapToObj(index -> Misuse.misuse(name,
                                                         code.offset(index)));
    }

    /// A name that follows a type declares a variable or a component of that name; it uses nothing.
    private static boolean isDeclaration(NameHeads.Code code, int index) {
        var previous = code.text(index - 1);

        return previous.equals(">") || previous.equals("]") || Character.isJavaIdentifierStart(previous.charAt(0)) && !BEFORE_A_VALUE.contains(previous);
    }

    private static boolean isHandedOn(NameHeads.Code code, int index, Factory factory) {
        var bare = (code.is(index - 1, "(") || code.is(index - 1, ",")) && (code.is(index + 1, ",") || code.is(index + 1,
                                                                                                               ")"));

        return bare && isFactoryCall(code, openingOf(code, index - 1, 0), factory);
    }

    /// The `(` of the argument list `index` is in, searching backwards past nested lists.
    private static int openingOf(NameHeads.Code code, int index, int depth) {
        if (index == 0) {
            return 0;
        }

        return code.is(index, "(") && depth == 0
               ? index
               : openingOf(code, index - 1, depth + nesting(code, index));
    }

    private static int nesting(NameHeads.Code code, int index) {
        return (code.is(index, ")")
                ? 1
                : 0) - (code.is(index, "(")
                        ? 1
                        : 0);
    }

    private static boolean isFactoryCall(NameHeads.Code code, int opening, Factory factory) {
        if (opening < 1) {
            return false;
        }

        var called = code.text(opening - 1);

        return code.is(opening - 2, ".")
               ? opening > 2 && called.equals(decapitalize(code.text(opening - 3)))
               : called.equals(factory.name()) && !code.is(opening - 2, "new");
    }

    private static String decapitalize(String name) {
        return name.isEmpty()
               ? name
               : Character.toLowerCase(name.charAt(0)) + name.substring(1);
    }
}
