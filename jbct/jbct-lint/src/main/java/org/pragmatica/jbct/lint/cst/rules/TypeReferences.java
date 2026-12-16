package org.pragmatica.jbct.lint.cst.rules;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Set;
import java.util.stream.Stream;

import org.pragmatica.jbct.lint.cst.TypeReference;
import org.pragmatica.jbct.lint.cst.filetype.FileTypeClassifier;
import org.pragmatica.jbct.parser.Cursor;
import org.pragmatica.jbct.parser.RuleKind;
import org.pragmatica.lang.Option;

import static org.pragmatica.jbct.parser.CstNodes.*;


/// The type references of a compilation unit (#2528, [TypeReference]): every `Type` / `RefType` node of the code (a
/// field, parameter, return, generic argument, cast, `new`), deduplicated by source position like [ArchSupport]. The
/// import lines are not references, and neither is a name the file declares itself, nor a primitive or `var`.
///
/// Known limits (syntax only): a static-call qualifier (`Files.readString(path)`) is not a type node and is not read; a
/// type parameter written `T` reads as a simple name in the file's package.
public sealed interface TypeReferences permits TypeReferences.unused {
    String ON_DEMAND = ".*";

    record unused() implements TypeReferences {}

    /// The references of the file rooted at `root`, which declares `packageName`, in source order.
    static List<TypeReference> typeReferencesOf(Cursor root, String packageName) {
        var imports = importedNames(root);
        var declared = declaredNames(root);

        return distinctByPosition(root).stream()
                                 .flatMap(node -> referenceOf(node, packageName, imports, declared).stream())
                                 .toList();
    }

    private static Stream<TypeReference> referenceOf(Cursor node,
                                                     String packageName,
                                                     List<String> imports,
                                                     Set<String> declared) {
        var head = ArchSupport.typeHead(text(node));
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
               ? Option.some(simpleNameCandidates(first, packageName, imports).stream()
                                                 .map(name -> name + rest)
                                                 .toList())
               : rest.isEmpty()
                 ? Option.none()
                 : Option.some(List.of(head));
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
