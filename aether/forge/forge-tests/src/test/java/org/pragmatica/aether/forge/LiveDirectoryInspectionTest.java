// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.forge;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Predicate;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;


/// #4073: pins the contract of [LiveDirectoryInspection]. The writer is simulated by the accept filter: on the first file the walk
/// reaches it removes every OTHER directory, which the walk has already listed in its parent but not yet entered, exactly the window in
/// which a live node renames `.volume-id.partial`. Directory order is unspecified, so the test names no particular directory.
class LiveDirectoryInspectionTest {
    @TempDir
    Path base;

    /// The pre-fix pattern: `Files.walk` fails with the vanished entry. This pins that the simulation really produces the failure, so
    /// the passing test below is not vacuous.
    @Test
    void filesWalk_failsWhenAnEntryVanishesMidWalk() throws IOException {
        seed();
        assertThatThrownBy(() -> filesWalk(removingTheOtherDirectories())).hasRootCauseInstanceOf(java.nio.file.NoSuchFileException.class);
    }

    @Test
    void regularFiles_skipsEntriesThatVanishMidWalk() throws IOException {
        seed();
        var found = LiveDirectoryInspection.regularFiles(base, removingTheOtherDirectories());

        assertThat(found).extracting(Path::getParent)
                  .as("only the directory the walk entered before the others vanished")
                  .containsOnly(found.getFirst().getParent());
        assertThat(found).as("the walk reached a directory").isNotEmpty();
    }

    @Test
    void regularFiles_listsEveryAcceptedFileWhenNothingVanishes() throws IOException {
        seed();
        var found = LiveDirectoryInspection.regularFiles(base,
                                                         path -> path.getFileName()
                                                                     .toString()
                                                                     .endsWith(".wal"));

        assertThat(found).extracting(path -> path.getFileName()
                                                 .toString()).containsExactly("a.wal", "a.wal", "a.wal");
    }

    @Test
    void regularFiles_aVanishedBaseIsAnEmptyAnswer() throws IOException {
        var gone = base.resolve("gone");

        assertThat(LiveDirectoryInspection.regularFiles(gone, _ -> true)).isEmpty();
    }

    private void seed() throws IOException {
        for (var name : List.of("d1", "d2", "d3")) {
            Files.writeString(Files.createDirectories(base.resolve(name)).resolve("a.wal"),
                              name);
            Files.writeString(base.resolve(name).resolve("a.tmp"),
                              name);
        }
    }

    private Predicate<Path> removingTheOtherDirectories() {
        var removed = new AtomicBoolean();

        return file -> {
            if (removed.compareAndSet(false, true)) {
                removeSiblingsOf(file.getParent());
            }

            return true;
        };
    }

    private void removeSiblingsOf(Path keep) {
        try (var children = Files.list(base)) {
            for (var child : children.filter(path -> !path.equals(keep)).toList()) {
                deleteTree(child);
            }
        } catch (IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
    }

    private static void deleteTree(Path root) throws IOException {
        try (Stream<Path> paths = Files.walk(root)) {
            for (var path : paths.sorted(Comparator.reverseOrder()).toList()) {
                Files.delete(path);
            }
        }
    }

    private List<Path> filesWalk(Predicate<Path> accept) throws IOException {
        try (var paths = Files.walk(base)) {
            return paths.filter(Files::isRegularFile)
                        .filter(accept)
                        .toList();
        }
    }
}
