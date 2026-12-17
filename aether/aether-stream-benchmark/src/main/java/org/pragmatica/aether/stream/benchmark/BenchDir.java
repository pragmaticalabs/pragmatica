// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.stream.benchmark;

import org.pragmatica.lang.Contract;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.utils.Causes;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.List;

/// The scratch directory of one benchmark state: a fresh directory under `bench.dir` (default `java.io.tmpdir`), so a
/// fork never sees another fork's log. The directory's file store and the host load are printed once per creation, so the
/// result log records what the numbers were measured on.
///
/// Every JDK I/O call is lifted at the boundary and unwrapped at once: a harness that could not create or clean its
/// directory must stop the run, never measure a different one.
final class BenchDir {
    private BenchDir() {}

    static Path create(String prefix) {
        return Result.lift(Causes::fromThrowable, () -> createIn(prefix)).unwrap();
    }

    @Contract
    static void delete(Path dir) {
        Result.lift(Causes::fromThrowable, () -> deepestFirst(dir))
              .map(BenchDir::deleteAll)
              .unwrap();
    }

    private static Path createIn(String prefix) throws IOException {
        var root = Path.of(System.getProperty("bench.dir", System.getProperty("java.io.tmpdir")));

        Files.createDirectories(root);

        var dir = Files.createTempDirectory(root, prefix);
        var store = Files.getFileStore(dir);

        System.err.println("bench-env dir=" + dir + " store=" + store + " type=" + store.type()
                           + " usableMiB=" + store.getUsableSpace() / (1024 * 1024)
                           + " cpus=" + Runtime.getRuntime().availableProcessors()
                           + " load=" + load());

        return dir;
    }

    /// Every path under `dir`, children before parents.
    private static List<Path> deepestFirst(Path dir) throws IOException {
        try (var paths = Files.walk(dir)) {
            return paths.sorted(Comparator.reverseOrder()).toList();
        }
    }

    private static List<Boolean> deleteAll(List<Path> paths) {
        return paths.stream().map(BenchDir::deleteOne).toList();
    }

    private static Boolean deleteOne(Path path) {
        return Result.lift(Causes::fromThrowable, () -> Files.deleteIfExists(path)).unwrap();
    }

    private static String load() {
        return Result.lift(Causes::fromThrowable, () -> Files.readString(Path.of("/proc/loadavg")))
                     .fold(_ -> "unavailable", String::trim);
    }
}
