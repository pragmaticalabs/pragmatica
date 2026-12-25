package org.pragmatica.jbct.lint.cst.rules;

import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import org.pragmatica.jbct.lint.cst.anchor.Anchor;
import org.pragmatica.jbct.lint.cst.anchor.Anchor.Kind;
import org.pragmatica.jbct.lint.cst.anchor.AnchorDetector;
import org.pragmatica.jbct.lint.LintContext;
import org.pragmatica.jbct.lint.cst.filetype.FileTypeClassifier;
import org.pragmatica.jbct.lint.tree.PackageTree;
import org.pragmatica.jbct.parser.Cursor;
import org.pragmatica.jbct.parser.RuleKind;
import org.pragmatica.lang.Option;

import static org.pragmatica.jbct.parser.CstNodes.*;


/// The resource-qualified parameters of the slice factories of one file (C-2527-SLICE): the static methods of a
/// `@Slice` interface named after it, and the annotations that only describe a declaration: `@PgSql` on a persistence
/// interface, `@ResourceQualifier` on an annotation declaration. `declarations` are the source spans of those parameters
/// and annotations; the rest of an annotated declaration stays judged.
///
/// `misuses` enforce one invariant: a resource-qualified parameter whose type is in the I/O catalog
/// ([CstIoReferenceRule]) is a finding everywhere in the factory body (records, enums and interfaces declared there
/// cannot see it), unless the name is a whole argument of a call handing it on to a factory. That call is another
/// overload of the slice factory, or `x` of a type `X` of a package under the base package, written `X.x(...)` or
/// statically imported. Parameter and argument are CST nodes; the type is resolved by the imports, else as one of this
/// package. A name the imports leave open (an on-demand import from outside the base package and the JDK) resolves to
/// nothing, so the use is flagged. Where a target gives the resource back (a generic holder, the slice's own overload),
/// the use is not followed (#2527).
///
/// `unchecked` are the I/O-typed parameters of a slice factory carrying an annotation whose declaration the run does not
/// see, and no qualifier it does see. It may be a qualifier, so neither the parameter nor its uses are claimed as
/// errors; `declarations` holds their spans.
record SliceResources(List<Span> declarations, List<Misuse> misuses, List<SliceResources.Unchecked> unchecked) {
    /// The `@ResourceQualifier` annotations of the platform.
    private static final Set<String> PLATFORM = Set.of("org.pragmatica.aether.resource.db.Sql",
                                                       "org.pragmatica.aether.resource.db.PgSql",
                                                       "org.pragmatica.aether.resource.db.jooq.Jooq",
                                                       "org.pragmatica.aether.resource.http.Http",
                                                       "org.pragmatica.aether.resource.token.Jwt",
                                                       "org.pragmatica.aether.resource.notification.Notify");

    private static final String PG_SQL = "org.pragmatica.aether.resource.db.PgSql";
    private static final String ON_DEMAND = ".*";
    private static final String JDK = "java.";
    private static final String JDK_EXTENSIONS = "javax.";
    /// The annotations of `java.lang` a parameter can carry, needing no import.
    private static final Set<String> JDK_PARAMETER_ANNOTATIONS = Set.of("Deprecated", "SuppressWarnings");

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

    /// A parameter left unjudged for `annotation`, written at `offset`.
    record Unchecked(Span span, String annotation, int offset) {
        static Unchecked unchecked(Span span, String annotation, int offset) {
            return new Unchecked(span, annotation, offset);
        }
    }

    /// What the calls of one file are resolved with.
    private record Calls(NameHeads.Code code,
                         ImportedNames imported,
                         String ownPackage,
                         String basePackage,
                         List<OnDemand> onDemand) {
        static Calls calls(Cursor root, NameHeads.Code code, ImportedNames imported, String basePackage) {
            return new Calls(code, imported, packageName(root), basePackage, onDemandImports(root));
        }
    }

    /// An import of all members of `owner`, a package or a type.
    private record OnDemand(String owner, boolean staticMember) {
        static OnDemand onDemand(String owner, boolean staticMember) {
            return new OnDemand(owner, staticMember);
        }
    }

    SliceResources {
        declarations = List.copyOf(declarations);
        misuses = List.copyOf(misuses);
        unchecked = List.copyOf(unchecked);
    }

    boolean declares(int offset) {
        return declarations.stream()
                           .anyMatch(span -> span.covers(offset));
    }

    /// The resources of the file rooted at `root`; `ctx` holds the annotations and qualifiers the run's own sources
    /// declare.
    static SliceResources sliceResources(Cursor root, String source, LintContext ctx, String basePackage) {
        var slices = AnchorDetector.anchorsOf(root, source)
                                   .stream()
                                   .filter(anchor -> anchor.kind() == Kind.SLICE)
                                   .map(Anchor::typeName)
                                   .toList();
        var imported = ImportedNames.importedNames(root);
        var code = NameHeads.Code.code(root);
        var calls = Calls.calls(root, code, imported, basePackage);
        var parameters = findAll(root, RuleKind.TYPE_KIND).stream()
                                .flatMap(type -> factoriesOf(root, type, slices))
                                .flatMap(SliceResources::parametersOf)
                                .toList();
        var resources = parameters.stream()
                                  .filter(resource -> isQualified(root,
                                                                  resource.parameter(),
                                                                  imported,
                                                                  ctx.resourceQualifiers()))
                                  .toList();
        var unchecked = parameters.stream()
                                  .filter(resource -> !resources.contains(resource))
                                  .filter(resource -> isIoTyped(resource, imported, code))
                                  .flatMap(resource -> uncheckedOf(root,
                                                                   resource,
                                                                   imported,
                                                                   ctx.declaredAnnotations()))
                                  .toList();
        var declarations = Stream.of(resources.stream().map(SliceResources::spanOf),
                                     unchecked.stream().map(Unchecked::span),
                                     metadata(root, imported))
                                 .flatMap(spans -> spans)
                                 .toList();

        return new SliceResources(declarations,
                                  resources.stream()
                                           .filter(resource -> isIoTyped(resource, imported, code))
                                           .flatMap(resource -> misusesOf(resource, calls))
                                           .toList(),
                                  unchecked);
    }

    private static Stream<Unchecked> uncheckedOf(Cursor root,
                                                 Resource resource,
                                                 ImportedNames imported,
                                                 Set<String> annotations) {
        return findAll(resource.parameter(),
                       RuleKind.ANNOTATION).stream()
                      .filter(annotation -> !isSeen(root, annotation, imported, annotations))
                      .limit(1)
                      .map(annotation -> Unchecked.unchecked(spanOf(resource),
                                                             "@" + writtenName(annotation),
                                                             annotation.spanStart()));
    }

    /// Whether the declaration of `annotation` is one the run sees, the JDK's included.
    private static boolean isSeen(Cursor root, Cursor annotation, ImportedNames imported, Set<String> annotations) {
        var written = writtenName(annotation);
        var implicit = JDK_PARAMETER_ANNOTATIONS.contains(written) && imported.bindingFor(written, false).isEmpty();

        return implicit || isJdkName(written, imported) || names(root, annotation, imported).anyMatch(annotations::contains);
    }

    /// Whether `written` is a JDK name by a single import or in full. An on-demand import only offers a guess.
    private static boolean isJdkName(String written, ImportedNames imported) {
        return imported.bindingFor(firstSegment(written),
                                   false)
                       .map(ImportedNames.Binding::qualifiedName)
                       .or(written)
                       .startsWith(JDK);
    }

    private static String writtenName(Cursor annotation) {
        return findFirst(annotation, RuleKind.QUALIFIED_NAME).map(name -> tokenText(name))
                        .or("");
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

    private static Stream<Resource> parametersOf(Factory factory) {
        var bodyStart = methodBody(factory.method()).map(Cursor::spanStart).or(factory.method().spanEnd());

        return findAll(factory.method(),
                       SliceResources::isParameter).stream()
                      .filter(parameter -> parameter.spanStart() < bodyStart)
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

    /// The qualified names a written annotation name may stand for. A dotted name starting in lower case is written in
    /// full; else its first segment is bound by an import, declared in this file, or found in this package or a package
    /// imported on demand.
    private static Stream<String> candidates(Cursor root, String written, ImportedNames imported) {
        var first = firstSegment(written);
        var rest = written.substring(first.length());

        return ! rest.isEmpty() && !startsUpperCase(first)
               ? Stream.of(written)
               : imported.bindingFor(first, false)
                         .map(binding -> Stream.of(binding.qualifiedName() + rest))
                         .or(() -> declaredOrImportedOnDemand(root, first, rest));
    }

    private static Stream<String> declaredOrImportedOnDemand(Cursor root, String first, String rest) {
        var declared = findAll(root, RuleKind.TYPE_KIND).stream()
                              .filter(type -> FileTypeClassifier.declaredName(type).equals(first))
                              .map(type -> qualifiedName(root, type) + rest)
                              .toList();

        return declared.isEmpty()
               ? Stream.concat(Stream.of(packageName(root)),
                               onDemandImports(root).stream().map(OnDemand::owner))
                       .map(owner -> owner + "." + first + rest)
               : declared.stream();
    }

    /// The name of a declared type with its package and the types that enclose it.
    static String qualifiedName(Cursor root, Cursor type) {
        return findAncestorPath(root, type).stream()
                               .flatMap(List::stream)
                               .filter(node -> node.kindIs(RuleKind.TYPE_KIND))
                               .map(FileTypeClassifier::declaredName)
                               .collect(Collectors.joining(".",
                                                           packageName(root) + ".",
                                                           ""));
    }

    private static List<OnDemand> onDemandImports(Cursor root) {
        return findAll(root, RuleKind.IMPORT_DECL).stream()
                      .filter(declaration -> ArchSupport.importBody(text(declaration)).endsWith(ON_DEMAND))
                      .map(SliceResources::onDemandImport)
                      .toList();
    }

    private static OnDemand onDemandImport(Cursor declaration) {
        var body = ArchSupport.importBody(text(declaration));

        return OnDemand.onDemand(body.substring(0,
                                                body.length() - ON_DEMAND.length()),
                                 tokenText(declaration).startsWith(ImportedNames.STATIC_DECLARATION));
    }

    private static String firstSegment(String dotted) {
        var end = dotted.indexOf('.');

        return end < 0
               ? dotted
               : dotted.substring(0, end);
    }

    private static String lastSegment(String dotted) {
        return dotted.substring(dotted.lastIndexOf('.') + 1);
    }

    private static boolean startsUpperCase(String name) {
        return ! name.isEmpty() && Character.isUpperCase(name.charAt(0));
    }

    private static Span spanOf(Resource resource) {
        return Span.span(resource.parameter().spanStart(),
                         resource.parameter().spanEnd());
    }

    /// Whether the parameter's type is in the I/O catalog: a name in its declaration, no annotation name, bound by an
    /// import of the catalog or written from it.
    private static boolean isIoTyped(Resource resource, ImportedNames imported, NameHeads.Code code) {
        var span = spanOf(resource);

        return IntStream.range(0,
                               code.size())
                        .filter(index -> span.covers(code.offset(index)))
                        .filter(index -> code.isHead(index) && !code.is(index - 1, "@"))
                        .mapToObj(index -> boundName(index, imported, code))
                        .anyMatch(name -> CstIoReferenceRule.usedIoPackage(name).isPresent());
    }

    /// The name at `index` as its import binds it, else as written.
    private static String boundName(int index, ImportedNames imported, NameHeads.Code code) {
        return imported.bindingFor(code.text(index),
                                   false)
                       .map(ImportedNames.Binding::qualifiedName)
                       .or(code.dotted(index));
    }

    private static Stream<Misuse> misusesOf(Resource resource, Calls calls) {
        var span = spanOf(resource);
        var code = calls.code();
        // Array dimensions may follow the name (`db[]`), so it is the last name, not the last token.
        var name = IntStream.range(0,
                                   code.size())
                            .filter(index -> span.covers(code.offset(index)))
                            .filter(index -> code.isHead(index) && !code.is(index - 1, "@"))
                            .mapToObj(code::text)
                            .reduce("",
                                    (_, last) -> last);

        return methodBody(resource.factory().method()).stream()
                         .flatMap(body -> misusesIn(body,
                                                    name,
                                                    resource.factory(),
                                                    calls));
    }

    private static Stream<Misuse> misusesIn(Cursor body, String name, Factory factory, Calls calls) {
        var code = calls.code();
        var argumentLists = findAll(body, RuleKind.ARGS);
        var staticTypes = implicitlyStaticTypes(body);

        return IntStream.range(0,
                               code.size())
                        .filter(index -> body.spanStart() <= code.offset(index) && code.offset(index) < body.spanEnd())
                        .filter(index -> code.isHead(index) && code.is(index, name))
                        .filter(index -> staticTypes.stream()
                                                    .noneMatch(type -> type.covers(code.offset(index))))
                        .filter(index -> !isHandedOn(calls, argumentLists, index, factory))
                        .mapToObj(index -> Misuse.misuse(name,
                                                         code.offset(index)));
    }

    /// The records, enums and interfaces declared in `body`. They cannot capture a parameter of the factory, so its name
    /// means something else in them. A local or anonymous class can capture it and stays judged.
    private static List<Span> implicitlyStaticTypes(Cursor body) {
        return findAll(body, SliceResources::isImplicitlyStatic).stream()
                      .map(type -> Span.span(type.spanStart(),
                                             type.spanEnd()))
                      .toList();
    }

    private static boolean isImplicitlyStatic(Cursor node) {
        return node.kindIs(RuleKind.RECORD_DECL) || node.kindIs(RuleKind.ENUM_DECL) || node.kindIs(RuleKind.INTERFACE_DECL);
    }

    /// Whether the name at `index` is a whole argument of a factory call.
    private static boolean isHandedOn(Calls calls, List<Cursor> argumentLists, int index, Factory factory) {
        var offset = calls.code().offset(index);
        var name = calls.code().text(index);

        return argumentLists.stream()
                            .filter(arguments -> isArgument(arguments, offset, name))
                            .anyMatch(arguments -> isFactoryCall(calls,
                                                                 calls.code().indexAt(arguments.spanStart()) - 1,
                                                                 factory));
    }

    private static boolean isArgument(Cursor arguments, int offset, String name) {
        return children(arguments).stream()
                       .anyMatch(argument -> argument.spanStart() <= offset
                                             && offset < argument.spanEnd()
                                             && tokenText(argument).equals(name));
    }

    /// Whether the argument list opened at `opening` belongs to a call of a factory.
    private static boolean isFactoryCall(Calls calls, int opening, Factory factory) {
        var code = calls.code();

        if (!code.is(opening, "(") || opening < 1) {
            return false;
        }

        var called = code.text(opening - 1);
        var before = code.is(opening - 2, ">")
                     ? code.beforeTypeArguments(opening - 3, 1)
                     : opening - 2;

        return code.is(before, ".")
               ? isTypeFactory(calls, qualifierEndingAt(code, before - 1), called)
               : !code.is(before, "new") && (called.equals(factory.name()) || isImportedFactory(calls, called));
    }

    /// The dotted name ending at `index`; none when it is a member of an expression or a created type.
    private static Option<String> qualifierEndingAt(NameHeads.Code code, int index) {
        if (!code.isName(index) || code.is(index - 1, "new")) {
            return Option.none();
        }

        return code.is(index - 1, ".")
               ? qualifierEndingAt(code, index - 2).map(head -> head + "." + code.text(index))
               : Option.some(code.text(index));
    }

    /// `x` of the type `X` that `qualifier` names, `X` being of the project.
    private static boolean isTypeFactory(Calls calls, Option<String> qualifier, String called) {
        return qualifier.filter(written -> isNamedAfter(called,
                                                        lastSegment(written)))
                        .flatMap(written -> resolved(calls, written))
                        .filter(type -> isUnderBasePackage(calls, type))
                        .isPresent();
    }

    /// `x` statically imported from a type `X` of the project, by name or on demand.
    private static boolean isImportedFactory(Calls calls, String called) {
        var single = calls.imported()
                          .bindingFor(called, true)
                          .filter(ImportedNames.Binding::staticMember)
                          .map(binding -> binding.qualifiedName()
                                                 .substring(0,
                                                            binding.qualifiedName().lastIndexOf('.')));
        var owners = single.map(owner -> Stream.of(owner)).or(() -> onDemandOwners(calls, called));

        return owners.anyMatch(owner -> isNamedAfter(called, lastSegment(owner)) && isUnderBasePackage(calls, owner));
    }

    private static Stream<String> onDemandOwners(Calls calls, String called) {
        return calls.imported()
                    .methods()
                    .contains(called)
               ? Stream.empty()
               : calls.onDemand()
                      .stream()
                      .filter(OnDemand::staticMember)
                      .map(OnDemand::owner);
    }

    private static boolean isNamedAfter(String called, String typeName) {
        return startsUpperCase(typeName) && called.equals(decapitalize(typeName));
    }

    /// The qualified name of the type `written` in an expression; none when the imports leave it open.
    private static Option<String> resolved(Calls calls, String written) {
        var first = firstSegment(written);
        var rest = written.substring(first.length());

        return ! rest.isEmpty() && !startsUpperCase(first)
               ? Option.some(written)
               : calls.imported()
                      .bindingFor(first, false)
                      .map(binding -> binding.qualifiedName() + rest)
                      .orElse(() -> inThisPackage(calls, first, written));
    }

    private static Option<String> inThisPackage(Calls calls, String first, String written) {
        var open = !calls.imported().types().contains(first) && calls.onDemand()
                                                                     .stream()
                                                                     .anyMatch(imported -> isForeignPackage(calls,
                                                                                                            imported));

        return open
               ? Option.none()
               : Option.some(calls.ownPackage() + "." + written);
    }

    private static boolean isForeignPackage(Calls calls, OnDemand imported) {
        return ! imported.staticMember()
               && !isUnderBasePackage(calls, imported.owner() + ".Any")
               && !imported.owner()
                           .startsWith(JDK)
               && !imported.owner()
                           .startsWith(JDK_EXTENSIONS);
    }

    private static boolean isUnderBasePackage(Calls calls, String qualifiedType) {
        return PackageTree.target(qualifiedType)
                          .filter(target -> PackageTree.anc(calls.basePackage(),
                                                            target))
                          .isPresent();
    }

    private static String decapitalize(String name) {
        return name.isEmpty()
               ? name
               : Character.toLowerCase(name.charAt(0)) + name.substring(1);
    }
}
