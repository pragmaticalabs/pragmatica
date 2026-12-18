package org.pragmatica.jbct.lint.cst;

import java.nio.file.Path;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import org.pragmatica.jbct.lint.LintContext;


/// What a [RunRule] reads at run end: one source root of the run, its context and the [FileFacts] of the files the
/// run linted in THAT root (#2528). A file of another root is never in `files`, so a run over two modules judges each
/// module on its own facts. A test root has no tree in its context; a file that was not read, not parsed or not linted
/// has no facts here.
///
/// `mainFiles` is every main file the root's `[files]` keys collect on disk, whatever the run was asked to lint;
/// [#complete] says the run has facts for all of them, so a rule that judges the whole root (a count of anchors, a
/// reference to another file's anchor) can tell a whole-module run from a run of one file. A file of a package
/// `[lint] excludePackages` leaves out is parsed and linted like any other, so it has facts and is complete; the rule
/// drops it by its package ([LintContext#shouldLint]).
public record RootFacts(Path sourceRoot, LintContext context, List<Path> mainFiles, List<FileFacts> files) {
    public RootFacts {
        mainFiles = List.copyOf(mainFiles);
        files = List.copyOf(files);
    }

    public static RootFacts rootFacts(Path sourceRoot,
                                      LintContext context,
                                      List<Path> mainFiles,
                                      List<FileFacts> files) {
        return new RootFacts(sourceRoot, context, mainFiles, files);
    }

    /// Whether every main file of the root has facts: the run read, parsed and linted all of them.
    public boolean complete() {
        return factsFiles().containsAll(mainFiles.stream().map(RootFacts::normalized).toList());
    }

    private Set<Path> factsFiles() {
        var known = new HashSet<Path>();

        files.forEach(facts -> known.add(normalized(facts.file())));

        return known;
    }

    private static Path normalized(Path file) {
        return file.toAbsolutePath()
                   .normalize();
    }
}
