package org.pragmatica.jbct.lint.cst.rules;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import org.pragmatica.jbct.lint.cst.FileFacts;
import org.pragmatica.jbct.lint.cst.anchor.Anchor;
import org.pragmatica.jbct.lint.tree.PackageTree;
import org.pragmatica.jbct.lint.tree.TreeConfig;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import static org.junit.jupiter.api.Assertions.assertEquals;

/// The class table (#2528, I3): every row of `PackageClasses`, one assertion per package of one layout, so each package
/// has exactly one class. The facts are built directly: a package with `n` anchors gets `n` anchored files.
class PackageClassesTest {
    private static final PackageTree TREE = PackageTree.packageTree("app", TreeConfig.treeConfig(List.of("app.legacy")));
    private static final Path ROOT = Path.of("/src/main/java");

    private static FileFacts file(String packageName, String name, int anchors) {
        return FileFacts.fileFacts(ROOT.resolve(packageName.replace('.', '/')).resolve(name + ".java"),
                                   ROOT,
                                   packageName,
                                   Stream.iterate(0, index -> index + 1)
                                         .limit(anchors)
                                         .map(index -> Anchor.anchor(name + index, Anchor.Kind.USE_CASE, 1, 5, List.of()))
                                         .toList(),
                                   List.of(),
                                   List.of());
    }

    /// One layout holding a package of every row.
    private static List<FileFacts> layout() {
        return List.of(file("app.pay", "Pay", 1),
                       file("app.pay.steps.deeper", "Load", 0),
                       file("app.pay.io", "Jooq", 0),
                       file("app.pay.shared", "Ids", 0),
                       file("app.shared", "Stray", 1),
                       file("app.two", "Both", 2),
                       file("app.booking", "Booking", 1),
                       file("app.booking.hold", "Hold", 1),
                       file("app.group.a", "A", 1),
                       file("app.group.b", "B", 1),
                       file("app.util", "Helper", 0),
                       file("app.empty.deeper", "Thing", 0),
                       file("app.legacy", "Old", 1),
                       file("other.lib", "Lib", 1));
    }

    static Stream<Arguments> rows() {
        return Stream.of(Arguments.of("other.lib", PackageClass.THIRD_PARTY),
                         Arguments.of("app.legacy", PackageClass.THIRD_PARTY),
                         Arguments.of("app.pay.io", PackageClass.IO),
                         Arguments.of("app.pay.shared", PackageClass.SHARED),
                         Arguments.of("app.shared", PackageClass.SHARED),
                         Arguments.of("app.two", PackageClass.REFUSED_ANC01),
                         Arguments.of("app.pay", PackageClass.USE_CASE_NODE),
                         Arguments.of("app.booking.hold", PackageClass.USE_CASE_NODE),
                         Arguments.of("app.booking", PackageClass.GROUPING),
                         Arguments.of("app.group", PackageClass.GROUPING),
                         Arguments.of("app", PackageClass.GROUPING),
                         Arguments.of("app.pay.steps", PackageClass.STEP_PACKAGE),
                         Arguments.of("app.pay.steps.deeper", PackageClass.STEP_PACKAGE),
                         Arguments.of("app.util", PackageClass.LOOSE),
                         Arguments.of("app.empty", PackageClass.LOOSE),
                         Arguments.of("app.empty.deeper", PackageClass.LOOSE));
    }

    @ParameterizedTest(name = "{0} is {1}")
    @MethodSource("rows")
    void everyPackage_hasTheClassOfItsRow(String packageName, PackageClass expected) {
        assertEquals(expected, PackageClasses.classesOf(TREE, layout()).get(packageName));
    }

    /// The universe is the declared packages and their ancestors, nothing else: each package has exactly one class.
    @Test
    void theUniverse_isTheDeclaredPackagesAndTheirAncestors() {
        assertEquals(List.of("app", "app.booking", "app.booking.hold", "app.empty", "app.empty.deeper", "app.group",
                             "app.group.a", "app.group.b", "app.legacy", "app.pay", "app.pay.io", "app.pay.shared",
                             "app.pay.steps", "app.pay.steps.deeper", "app.shared", "app.two", "app.util", "other.lib"),
                     List.copyOf(PackageClasses.classesOf(TREE, layout()).keySet()));
    }

    /// The verdict is a function of the facts, not of the order the files were read in.
    @Test
    void theClasses_doNotDependOnFileOrder() {
        var reversed = new ArrayList<>(layout());

        Collections.reverse(reversed);
        assertEquals(PackageClasses.classesOf(TREE, layout()), PackageClasses.classesOf(TREE, reversed));
    }

    /// Q4: the base package holding only a file is classified (loose), never anything that gets reported.
    @Test
    void theBasePackageWithOnlyAFile_isLoose() {
        assertEquals(Map.of("app", PackageClass.LOOSE),
                     PackageClasses.classesOf(TREE, List.of(file("app", "Money", 0))));
    }

    /// Q1: a multi-method slice is one anchor in the facts, so its package is a use-case node, its `steps` child a step package.
    @Test
    void aSingleAnchorAtTheBasePackage_isAUseCaseNode_andItsStepsAreStepPackages() {
        assertEquals(Map.of("app", PackageClass.USE_CASE_NODE, "app.steps", PackageClass.STEP_PACKAGE),
                     PackageClasses.classesOf(TREE, List.of(file("app", "Orders", 1), file("app.steps", "Load", 0))));
    }

    /// An anchor in a role package does not make the package above it a grouping node.
    @Test
    void anAnchorInARolePackage_doesNotMakeTheUseCaseAboveItAGrouping() {
        var classes = PackageClasses.classesOf(TREE, List.of(file("app.pay", "Pay", 1), file("app.pay.shared", "Stray", 1)));

        assertEquals(PackageClass.USE_CASE_NODE, classes.get("app.pay"));
        assertEquals(PackageClass.SHARED, classes.get("app.pay.shared"));
    }
}
