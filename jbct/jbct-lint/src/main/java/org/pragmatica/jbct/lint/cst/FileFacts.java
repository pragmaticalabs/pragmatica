package org.pragmatica.jbct.lint.cst;

import java.nio.file.Path;
import java.util.List;

import org.pragmatica.jbct.lint.cst.SuppressionExtractor.Suppression;
import org.pragmatica.jbct.lint.cst.anchor.Anchor;
import org.pragmatica.jbct.lint.cst.anchor.AnchorDetector;
import org.pragmatica.jbct.lint.cst.rules.TypeReferences;
import org.pragmatica.jbct.parser.Cursor;


/// What the run rules need of one parsed file, read once from its CST (#2528, plan §2.1) and kept for the whole run.
///
/// `sourceRoot` is the root the file was linted in, `packageName` the package it declares, `anchors` the types it
/// anchors ([AnchorDetector]; their `stepFactoryBodies` are the places an I/O reference is allowed outside an `io`
/// package), `suppressions` the suppression scopes of the file: a run diagnostic placed on an anchor's line honours
/// them like a per-file diagnostic does, so an enclosing-type `@SuppressWarnings("JBCT-ANC-02")` or `@Contract`
/// silences it (plan L10). `references` are the uses of types in the file's code ([TypeReference]): a rule that judges
/// across files resolves their candidates against the anchors of the root.
public record FileFacts(Path file,
                        Path sourceRoot,
                        String packageName,
                        List<Anchor> anchors,
                        List<TypeReference> references,
                        List<Suppression> suppressions) {
    public FileFacts {
        anchors = List.copyOf(anchors);
        references = List.copyOf(references);
        suppressions = List.copyOf(suppressions);
    }

    public static FileFacts fileFacts(Path file,
                                      Path sourceRoot,
                                      String packageName,
                                      List<Anchor> anchors,
                                      List<TypeReference> references,
                                      List<Suppression> suppressions) {
        return new FileFacts(file, sourceRoot, packageName, anchors, references, suppressions);
    }

    /// The facts of a parsed file.
    public static FileFacts fileFacts(Cursor tree, String source, Path file, Path sourceRoot, String packageName) {
        return fileFacts(file,
                         sourceRoot,
                         packageName,
                         AnchorDetector.anchorsOf(tree, source),
                         TypeReferences.typeReferencesOf(tree, packageName),
                         SuppressionExtractor.extractSuppressions(tree, source));
    }

    /// Whether `line` lies in the body of a static factory of a step interface nested in an anchor of this file.
    public boolean inStepFactory(int line) {
        return anchors.stream()
                      .anyMatch(anchor -> anchor.inStepFactory(line));
    }

    /// Whether a run diagnostic of `ruleId` placed on `line` is suppressed by the file's own scopes.
    public boolean suppresses(String ruleId, int line) {
        return SuppressionExtractor.isSuppressed(suppressions, ruleId, line);
    }
}
