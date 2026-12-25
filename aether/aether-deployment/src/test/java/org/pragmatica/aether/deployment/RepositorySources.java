// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.pragmatica.testlogging.SourceText;
import org.pragmatica.testlogging.SourceWalk;


/// The repository's sources for this module's source scans: the tree is walked once per test JVM and every scan filters that one
/// list, so the cost of a scan does not grow with the number of scans. A file created or removed during the run is not seen: a
/// scan of a scratch tree walks it itself.
public final class RepositorySources {
    private RepositorySources() {}

    /// The nearest directory at or above the module that holds `aether`, `core` and `integrations`.
    public static Path root() {
        return Walk.ROOT;
    }

    /// Every file of the repository, sorted by path, as [SourceWalk#files] returns it.
    public static List<Path> files() {
        return Walk.FILES;
    }

    /// Every `src/main/java` source without its comment lines ([SourceText]), in path order. Held for the life of the JVM, so a
    /// scan never reads a file again.
    public static Map<Path, String> mainCode() {
        return Code.MAIN;
    }

    private static final class Walk {
        private static final Path ROOT = findRoot();
        private static final List<Path> FILES = walk(ROOT);

        private static Path findRoot() {
            var directory = Path.of("").toAbsolutePath();

            while (directory != null && !(Files.isDirectory(directory.resolve("aether")) && Files.isDirectory(directory.resolve("core"))
                                          && Files.isDirectory(directory.resolve("integrations")))) {
                directory = directory.getParent();
            }

            return directory;
        }

        private static List<Path> walk(Path root) {
            try {
                return List.copyOf(SourceWalk.files(root));
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }
    }

    private static final class Code {
        private static final Map<Path, String> MAIN = read();

        private static Map<Path, String> read() {
            var code = new LinkedHashMap<Path, String>();

            Walk.FILES.stream()
                      .filter(path -> path.toString()
                                          .endsWith(".java") && path.toString()
                                                                    .contains("/src/main/java/"))
                      .forEach(path -> code.put(path, text(path)));

            return Collections.unmodifiableMap(code);
        }

        private static String text(Path path) {
            try {
                return SourceText.withoutCommentLines(path);
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }
    }
}
