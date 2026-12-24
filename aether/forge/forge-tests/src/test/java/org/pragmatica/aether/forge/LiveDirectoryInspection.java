// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.forge;

import java.io.IOException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Predicate;


/// #4073: the one way a test lists files under a directory a RUNNING node may still be writing. A live node renames and deletes
/// entries (`snapshots/.volume-id.partial`, compaction temp files) while the test walks, and `Files.walk` surfaces an entry that
/// vanished between the directory read and its attribute read as an `UncheckedIOException`. An entry that vanishes during the
/// inspection is simply not part of the answer; every other I/O failure still fails the inspection. A test that inspects only after
/// the node has stopped needs no helper.
final class LiveDirectoryInspection {
    private LiveDirectoryInspection() {}

    /// The regular files under `base` accepted by `accept`, in walk order. A file or directory that vanishes mid-walk (a vanished
    /// `base` included) is skipped, not reported.
    static List<Path> regularFiles(Path base, Predicate<Path> accept) throws IOException {
        var found = new ArrayList<Path>();

        Files.walkFileTree(base,
                           new SimpleFileVisitor<>() {
                               @Override
                               public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                                   if (attrs.isRegularFile() && accept.test(file)) {
                                       found.add(file);
                                   }

                                   return FileVisitResult.CONTINUE;
                               }

                               @Override
                               public FileVisitResult visitFileFailed(Path file, IOException failure) throws IOException {
                                   if (failure instanceof NoSuchFileException) {
                                       return FileVisitResult.CONTINUE;
                                   }

                                   throw failure;
                               }

                               @Override
                               public FileVisitResult postVisitDirectory(Path dir, IOException failure) throws IOException {
                                   if (failure == null || failure instanceof NoSuchFileException) {
                                       return FileVisitResult.CONTINUE;
                                   }

                                   throw failure;
                               }
                           });

        return found;
    }
}
