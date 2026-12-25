package org.pragmatica.jbct.lint.cst.rules;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import org.pragmatica.jbct.lint.cst.TypeReference;
import org.pragmatica.jbct.lint.cst.filetype.FileTypeClassifier;
import org.pragmatica.jbct.parser.Cursor;
import org.pragmatica.jbct.parser.RuleKind;
import org.pragmatica.lang.Option;

import static org.pragmatica.jbct.parser.CstNodes.*;
import static org.pragmatica.lang.Option.none;
import static org.pragmatica.lang.Option.some;


/// The type references of a compilation unit (#2528, [TypeReference]): every `Type` / `RefType` node of the code (a
/// field, parameter, return, generic argument, cast, `new`), deduplicated by source position like [ArchSupport]. The
/// import lines are not references, and neither is a name the file declares itself, nor a primitive or `var`.
///
/// The qualifier of a method call is a type use as well (`Files.readString(path)`, `Result.lift(...)`): the type names
/// at the front of the qualified call head are read like any other, `System.out.println(x)` reads `System`. A lower-case
/// receiver (`user.name()`), a field access (`order.items.size()`) and a method-chain receiver (`list.stream().map(f)`)
/// are no type use.
///
/// Known limits (syntax only): a call with explicit type arguments (`Result.<T>lift(f)`) is not read; a type parameter
/// written `T` reads as a simple name in the file's package.
public sealed interface TypeReferences permits TypeReferences.unused {
    String ON_DEMAND = ".*";
    Pattern CALL_HEAD = Pattern.compile("[A-Za-z_$][\\w$]*(?:\\s*\\.\\s*[A-Za-z_$][\\w$]*)+");

    record unused() implements TypeReferences {}

    /// The references of the file rooted at `root`, which declares `packageName`, in source order.
    static List<TypeReference> typeReferencesOf(Cursor root, String packageName) {
        var imports = importedNames(root);
        var declared = declaredNames(root);
        var typeNodes = distinctByPosition(root).stream()
                                          .flatMap(node -> referenceOf(node,
                                                                       ArchSupport.typeHead(text(node)),
                                                                       packageName,
                                                                       imports,
                                                                       declared));
        var qualifiers = Stream.concat(findAll(root, RuleKind.POSTFIX).stream(),
                                       findAll(root, RuleKind.STMT_EXPR).stream())
                               .flatMap(call -> callHead(call).stream())
                               .flatMap(head -> qualifierReferences(head, packageName, imports, declared));

        return Stream.concat(typeNodes, qualifiers)
                     .sorted(Comparator.comparingInt(TypeReference::line).thenComparingInt(TypeReference::column))
                     .toList();
    }

    /// The head of a call expression (a postfix, or an expression statement, whose call is a statement of its own): a
    /// first child directly followed by an argument list.
    private static Option<Cursor> callHead(Cursor call) {
        var kids = children(call);

        return kids.size() < 2 || !text(kids.get(1)).trim()
                                       .startsWith("(")
               ? none()
               : some(kids.getFirst());
    }

    /// What `typeName`, written in the file rooted at `root`, can stand for, as a reference to it would be read: none
    /// for a name the file declares or for no type.
    static List<String> candidatesFor(Cursor root, String packageName, String typeName) {
        var dot = typeName.indexOf('.');
        var first = dot < 0
                    ? typeName
                    : typeName.substring(0, dot);

        return declaredNames(root).contains(first)
               ? List.of()
               : candidatesOf(first,
                              dot < 0
                              ? ""
                              : typeName.substring(dot),
                              typeName,
                              packageName,
                              importedNames(root)).or(List.of());
    }

    private static Stream<TypeReference> qualifierReferences(Cursor head,
                                                             String packageName,
                                                             List<String> imports,
                                                             Set<String> declared) {
        return qualifierName(head).stream()
                            .flatMap(name -> referenceOf(head, name, packageName, imports, declared));
    }

    /// The qualifier of a call whose head is a dotted name (`a.b.Outer.method`), cut where its type names end.
    private static Option<String> qualifierName(Cursor head) {
        var text = text(head).trim();

        return CALL_HEAD.matcher(text).matches()
               ? typePrefix(text.replaceAll("\\s+", ""))
               : none();
    }

    /// The leading type names of a call head `a.b.Outer.Inner.method`: lower-case segments in front are a package, the
    /// first upper-case one starts the type names, and a name written in upper case only after it
    /// (`Foo.CONSTANT.call()`) is a constant, not a type. No type name, no qualifier.
    private static Option<String> typePrefix(String head) {
        var segments = List.of(head.split("\\."));
        var qualifier = segments.subList(0, segments.size() - 1);
        var packageLength = (int) qualifier.stream()
                                           .takeWhile(segment -> !Character.isUpperCase(segment.charAt(0)))
                                           .count();
        var types = qualifier.subList(packageLength, qualifier.size());

        return types.isEmpty()
               ? none()
               : some(String.join(".", qualifier.subList(0, packageLength + typeNameCount(types))));
    }

    /// The first name starts the type names; the ones after it count while they are not constants.
    private static int typeNameCount(List<String> types) {
        return 1 + (int) types.stream()
                              .skip(1)
                              .takeWhile(TypeReferences::isTypeName)
                              .count();
    }

    private static boolean isTypeName(String segment) {
        return Character.isUpperCase(segment.charAt(0)) && (segment.length() == 1 || !segment.equals(segment.toUpperCase(Locale.ROOT)));
    }

    private static Stream<TypeReference> referenceOf(Cursor node,
                                                     String head,
                                                     String packageName,
                                                     List<String> imports,
                                                     Set<String> declared) {
        var dot = head.indexOf('.');
        var first = dot < 0
                    ? head
                    : head.substring(0, dot);

        return first.isEmpty() || declared.contains(first)
               ? Stream.empty()
               : candidatesOf(first,
                              dot < 0
                              ? ""
                              : head.substring(dot),
                              head,
                              packageName,
                              imports).map(candidates -> TypeReference.typeReference(startLine(node),
                                                                                     startColumn(node),
                                                                                     candidates))
                             .stream();
    }

    /// A name whose first segment is a package (lower case, qualified) stands for itself; one that starts with a type
    /// name stands for what that name can stand for, with the rest after it; a primitive, `var` or other lower-case
    /// simple name stands for no type.
    private static Option<List<String>> candidatesOf(String first,
                                                     String rest,
                                                     String head,
                                                     String packageName,
                                                     List<String> imports) {
        return Character.isUpperCase(first.charAt(0))
               ? some(simpleNameCandidates(first, packageName, imports).stream().map(name -> name + rest).toList())
               : rest.isEmpty()
                 ? none()
                 : some(List.of(head));
    }

    /// What a simple name can stand for: the type its single-type import names, else the type of that name in the
    /// own package or in a package imported on demand.
    private static List<String> simpleNameCandidates(String simple, String packageName, List<String> imports) {
        var single = imports.stream()
                            .filter(name -> !name.endsWith(ON_DEMAND))
                            .filter(name -> name.endsWith("." + simple))
                            .toList();

        return single.isEmpty()
               ? Stream.concat(Stream.of(qualify(packageName, simple)),
                               imports.stream()
                                      .filter(name -> name.endsWith(ON_DEMAND))
                                      .map(name -> name.substring(0,
                                                                  name.length() - 1) + simple))
                       .toList()
               : single;
    }

    private static String qualify(String packageName, String simple) {
        return packageName.isEmpty()
               ? simple
               : packageName + "." + simple;
    }

    /// The names every import declaration brings in, as written (`a.b.C`, `a.b.*`, `a.b.C.m` for a static import).
    private static List<String> importedNames(Cursor root) {
        return findAll(root, RuleKind.IMPORT_DECL).stream()
                      .map(node -> ArchSupport.importBody(text(node)))
                      .toList();
    }

    private static Set<String> declaredNames(Cursor root) {
        var names = new HashSet<String>();

        findAll(root, RuleKind.TYPE_KIND).forEach(type -> names.add(FileTypeClassifier.declaredName(type)));

        return names;
    }

    private static List<Cursor> distinctByPosition(Cursor root) {
        var byPosition = new LinkedHashMap<Long, Cursor>();
        var nodes = new ArrayList<>(findAll(root, RuleKind.TYPE));

        nodes.addAll(findAll(root, RuleKind.REF_TYPE));
        nodes.stream()
             .sorted(Comparator.comparingLong(TypeReferences::position))
             .forEach(node -> byPosition.putIfAbsent(position(node),
                                                     node));

        return List.copyOf(byPosition.values());
    }

    private static long position(Cursor node) {
        return ((long) startLine(node) << 20) | startColumn(node);
    }
}
