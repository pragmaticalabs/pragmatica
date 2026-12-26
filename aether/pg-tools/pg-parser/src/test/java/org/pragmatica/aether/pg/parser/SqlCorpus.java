// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.pg.parser;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.List;
import org.pragmatica.testlogging.SourceWalk;

/// The repo-wide SQL corpus walk shared by every corpus-level sensor in this module. ONE
/// implementation on purpose: a filter first added to a single caller (CorpusParseTest, the #598 CI
/// follow-up) left its sibling copy to break the next full build — a shared mechanism must be fixed
/// at the mechanism, not at a caller.
///
/// The walk itself is [SourceWalk] (#4731): it never enters build output, which a module-parallel
/// reactor creates and deletes while this runs (#980), it skips a file beside the sources that is
/// gone by its stat, and it still fails on a source directory it cannot list.
final class SqlCorpus {
    private SqlCorpus() {}

    static List<Path> sqlFiles(Path root) throws IOException {
        return SourceWalk.files(root)
                         .stream()
                         .filter(SqlCorpus::isSqlFile)
                         .sorted(Comparator.comparing(p -> root.relativize(p).toString()))
                         .toList();
    }

    private static boolean isSqlFile(Path file) {
        return file.getFileName().toString().endsWith(".sql");
    }

    static Path repoRoot() {
        var dir = Path.of("").toAbsolutePath();

        while (dir != null && !Files.exists(dir.resolve(".git"))) {
            dir = dir.getParent();
        }

        return dir == null
               ? Path.of("").toAbsolutePath()
               : dir;
    }
}
