package org.pragmatica.jbct.lint.cst.rules;

import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.pragmatica.jbct.lint.cst.FileFacts;
import org.pragmatica.jbct.lint.tree.PackageTree;


/// The class table (#2528, I3): [PackageClass] of every package of one source root, as one function over the root's
/// [FileFacts]. The universe is every package a given file declares plus each of its ancestors down to the base package,
/// so an empty level between two declared packages has a class too.
///
/// A package `Q` has `k(Q)` anchors in its own files and `b(Q)` when some own non-role package strictly below it has
/// `k >= 1`. Rows, in order, with disjoint conditions:
///
///   1. not an own package of the tree: [PackageClass#THIRD_PARTY]
///   2. role `io`: [PackageClass#IO]
///   3. role `shared`: [PackageClass#SHARED]
///   4. `k >= 2`: [PackageClass#REFUSED_ANC01]
///   5. `k = 1` and not `b`: [PackageClass#USE_CASE_NODE] (a multi-method `@Slice` is one anchor)
///   6. `b`: [PackageClass#GROUPING] (`k = 0`, or `k = 1`: a composing use case)
///   7. not `b`, and an own non-role ancestor is a use-case node: [PackageClass#STEP_PACKAGE]
///   8. otherwise [PackageClass#LOOSE] (the base package included: classified, never reported)
///
/// The caller passes only the facts of files the rules judge (a package `[lint] excludePackages` leaves out is absent).
public sealed interface PackageClasses permits PackageClasses.unused {
    String SEPARATOR = ".";

    record unused() implements PackageClasses {}

    /// The class of every package of the universe of `files`, sorted by package name.
    static Map<String, PackageClass> classesOf(PackageTree tree, List<FileFacts> files) {
        var anchors = anchorsPerPackage(files);

        return universeOf(tree, files).stream()
                         .collect(Collectors.toMap(name -> name,
                                                   name -> classOf(tree, anchors, name),
                                                   (first, _) -> first,
                                                   TreeMap::new));
    }

    /// The ancestors of `name` from its parent up to and including the base package; none for a package outside the base
    /// package and for the base package itself.
    static List<String> ancestors(PackageTree tree, String name) {
        return belowRoot(tree, name)
               ? parentAndAbove(tree, parentOf(name))
               : List.of();
    }

    private static boolean belowRoot(PackageTree tree, String name) {
        return PackageTree.anc(tree.root(), name) && !tree.root()
                                                          .equals(name);
    }

    private static List<String> parentAndAbove(PackageTree tree, String parent) {
        return Stream.concat(Stream.of(parent),
                             ancestors(tree, parent).stream())
                     .toList();
    }

    private static Map<String, Integer> anchorsPerPackage(List<FileFacts> files) {
        return files.stream()
                    .collect(Collectors.groupingBy(FileFacts::packageName,
                                                   Collectors.summingInt(facts -> facts.anchors()
                                                                                       .size())));
    }

    private static List<String> universeOf(PackageTree tree, List<FileFacts> files) {
        return files.stream()
                    .map(FileFacts::packageName)
                    .flatMap(name -> Stream.concat(Stream.of(name),
                                                   ancestors(tree, name).stream()))
                    .distinct()
                    .toList();
    }

    private static PackageClass classOf(PackageTree tree, Map<String, Integer> anchors, String name) {
        return tree.own(name)
               ? ownClass(tree, anchors, name)
               : PackageClass.THIRD_PARTY;
    }

    private static PackageClass ownClass(PackageTree tree, Map<String, Integer> anchors, String name) {
        return tree.role(name)
                   .map(PackageClasses::roleClass)
                   .or(() -> plainClass(tree, anchors, name));
    }

    private static PackageClass roleClass(PackageTree.Role role) {
        return role == PackageTree.Role.IO
               ? PackageClass.IO
               : PackageClass.SHARED;
    }

    private static PackageClass plainClass(PackageTree tree, Map<String, Integer> anchors, String name) {
        return anchors.getOrDefault(name, 0) >= 2
               ? PackageClass.REFUSED_ANC01
               : anchoredPlainClass(tree, anchors, name);
    }

    private static PackageClass anchoredPlainClass(PackageTree tree, Map<String, Integer> anchors, String name) {
        return anchoredBelow(tree, anchors, name)
               ? PackageClass.GROUPING
               : leafClass(tree, anchors, name);
    }

    private static PackageClass leafClass(PackageTree tree, Map<String, Integer> anchors, String name) {
        return anchors.getOrDefault(name, 0) == 1
               ? PackageClass.USE_CASE_NODE
               : unanchoredClass(tree, anchors, name);
    }

    private static PackageClass unanchoredClass(PackageTree tree, Map<String, Integer> anchors, String name) {
        return ownedByUseCase(tree, anchors, name)
               ? PackageClass.STEP_PACKAGE
               : PackageClass.LOOSE;
    }

    /// `b(Q)`: some own non-role package strictly below `name` holds an anchor.
    private static boolean anchoredBelow(PackageTree tree, Map<String, Integer> anchors, String name) {
        return anchors.entrySet()
                      .stream()
                      .anyMatch(perPackage -> holdsAnchorBelow(tree, perPackage, name));
    }

    private static boolean holdsAnchorBelow(PackageTree tree, Map.Entry<String, Integer> entry, String name) {
        return entry.getValue() > 0
               && entry.getKey()
                       .startsWith(name + SEPARATOR)
               && plain(tree, entry.getKey());
    }

    private static boolean ownedByUseCase(PackageTree tree, Map<String, Integer> anchors, String name) {
        return ancestors(tree, name).stream()
                        .anyMatch(ancestor -> useCaseNode(tree, anchors, ancestor));
    }

    private static boolean useCaseNode(PackageTree tree, Map<String, Integer> anchors, String name) {
        return plain(tree, name)
               && anchors.getOrDefault(name, 0) == 1
               && !anchoredBelow(tree, anchors, name);
    }

    private static boolean plain(PackageTree tree, String name) {
        return tree.own(name) && tree.role(name)
                                     .isEmpty();
    }

    private static String parentOf(String name) {
        return name.substring(0, name.lastIndexOf('.'));
    }
}
