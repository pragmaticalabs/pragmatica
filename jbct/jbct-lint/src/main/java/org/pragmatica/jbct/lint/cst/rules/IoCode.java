package org.pragmatica.jbct.lint.cst.rules;

import java.util.List;
import java.util.stream.Stream;

import org.pragmatica.jbct.lint.LintContext;
import org.pragmatica.jbct.lint.cst.anchor.AnchorDetector;
import org.pragmatica.jbct.lint.cst.anchor.LineRange;
import org.pragmatica.jbct.lint.cst.filetype.FileType;
import org.pragmatica.jbct.lint.cst.filetype.FileTypeClassifier;
import org.pragmatica.jbct.lint.tree.PackageTree;
import org.pragmatica.jbct.lint.tree.PackageTree.Role;
import org.pragmatica.jbct.parser.Cursor;
import org.pragmatica.lang.Option;

import static org.pragmatica.jbct.parser.CstNodes.*;


/// The I/O code of one judged file (#2527): the whole file in an `io` package, else the static factories of the step
/// interfaces nested in a use case. A use case is an anchored type (`@UseCase`, `@Slice`) or the principal type
/// [FileTypeClassifier] recognises as one by its shape.
///
/// A file is judged when it is a main file of a root the run gave a tree and its package is not excluded from it (a
/// file outside `basePackage` has no `io` role):
/// test roots, roots without `basePackage` and refused roots get no tree. A `shared` package is no I/O package.
record IoCode(boolean wholeFile, List<LineRange> stepFactories) {
    IoCode {
        stepFactories = List.copyOf(stepFactories);
    }

    static IoCode ioCode(boolean wholeFile, List<LineRange> stepFactories) {
        return new IoCode(wholeFile, stepFactories);
    }

    /// The I/O code of the file rooted at `root`, none when the file is not judged.
    static Option<IoCode> judged(Cursor root, String source, LintContext ctx) {
        var packageName = packageName(root);

        return ctx.shouldLint(packageName)
               ? ctx.tree()
                    .filter(tree -> !tree.excluded(packageName))
                    .map(tree -> ioCode(isIoPackage(tree, packageName),
                                        stepFactoriesOf(root, source)))
               : Option.none();
    }

    /// Whether `packageName` is an `io` package of `tree`.
    static boolean isIoPackage(PackageTree tree, String packageName) {
        return tree.role(packageName)
                   .filter(role -> role == Role.IO)
                   .isPresent();
    }

    /// Whether `line` is in I/O code.
    boolean covers(int line) {
        return wholeFile || stepFactories.stream()
                                         .anyMatch(range -> range.covers(line));
    }

    private static List<LineRange> stepFactoriesOf(Cursor root, String source) {
        var anchored = AnchorDetector.anchorsOf(root, source)
                                     .stream()
                                     .flatMap(anchor -> anchor.stepFactoryBodies()
                                                              .stream());
        var shaped = FileTypeClassifier.principalType(root)
                                       .filter(type -> FileTypeClassifier.classifyType(root, type) == FileType.USE_CASE)
                                       .map(type -> AnchorDetector.stepFactoriesOf(root, type, source))
                                       .or(List.of());

        return Stream.concat(anchored,
                             shaped.stream())
                     .distinct()
                     .toList();
    }
}
