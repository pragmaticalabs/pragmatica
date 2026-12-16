package org.pragmatica.jbct.lint.cst.rules;

import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import org.pragmatica.jbct.lint.Diagnostic;
import org.pragmatica.jbct.lint.LintContext;
import org.pragmatica.jbct.lint.cst.FileFacts;
import org.pragmatica.jbct.lint.cst.RootFacts;
import org.pragmatica.jbct.lint.tree.PackageTree;
import org.pragmatica.lang.Option;

import static org.pragmatica.lang.Option.none;


/// What the anchor structure rules (ANC-01..04) judge: the package tree of one source root, the facts of the files the
/// rules judge in it, and the class of every package ([PackageClasses]) (#2528).
///
/// The gate is shared by every rule of the group: a root the run gave no tree (a test root, a root without a usable
/// `basePackage`) and a root the run did not lint whole ([RootFacts#complete]) have no layout, so a rule reading it is
/// silent. A file whose package `[lint] excludePackages` leaves out is not in it.
record AnchorLayout(PackageTree tree, LintContext context, List<FileFacts> files, Map<String, PackageClass> classes) {
    static AnchorLayout anchorLayout(PackageTree tree,
                                     LintContext context,
                                     List<FileFacts> files,
                                     Map<String, PackageClass> classes) {
        return new AnchorLayout(tree, context, files, classes);
    }

    static Option<AnchorLayout> anchorLayout(RootFacts root) {
        return root.complete()
               ? root.context()
                     .tree()
                     .map(tree -> anchorLayout(tree, root))
               : none();
    }

    private static AnchorLayout anchorLayout(PackageTree tree, RootFacts root) {
        var judged = root.files()
                         .stream()
                         .filter(facts -> root.context()
                                              .shouldLint(facts.packageName()))
                         .sorted(AnchorLayout::byPath)
                         .toList();

        return anchorLayout(tree, root.context(), judged, PackageClasses.classesOf(tree, judged));
    }

    private static int byPath(FileFacts left, FileFacts right) {
        return left.file()
                   .compareTo(right.file());
    }

    /// The files of the packages of class `packageClass`, in path order.
    Stream<FileFacts> filesIn(PackageClass packageClass) {
        return files.stream()
                    .filter(facts -> classes.get(facts.packageName()) == packageClass);
    }

    /// The first file (path order) of the package `name`, else of the shallowest package below it: where a finding on a
    /// package with no natural line sits.
    Option<FileFacts> firstFile(String name) {
        return Option.from(files.stream()
                                .filter(facts -> PackageTree.anc(name,
                                                                 facts.packageName()))
                                .min(AnchorLayout::byDepthThenPath));
    }

    private static int byDepthThenPath(FileFacts left, FileFacts right) {
        var depth = Integer.compare(depthOf(left), depthOf(right));

        return depth != 0
               ? depth
               : byPath(left, right);
    }

    private static int depthOf(FileFacts facts) {
        return facts.packageName()
                    .split("\\.").length;
    }

    /// The finding of `ruleId` on `line` of `facts`, none when a suppression of the file covers that line.
    Stream<Diagnostic> report(String ruleId, FileFacts facts, int line, String message, String details) {
        return facts.suppresses(ruleId, line)
               ? Stream.empty()
               : Stream.of(Diagnostic.diagnostic(ruleId,
                                                 context.severityFor(ruleId),
                                                 facts.file().getFileName().toString(),
                                                 line,
                                                 1,
                                                 message,
                                                 details));
    }
}
