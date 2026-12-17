// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.stream.benchmark;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;

/// The scratch directory of one benchmark state: a fresh directory under `bench.dir` (default `java.io.tmpdir`), so a
/// fork never sees another fork's log. The directory's file store and the host load are printed once per creation, so the
/// result log records what the numbers were measured on.
final class BenchDir {
    private BenchDir() {}

    static Path create(String prefix) {
        var root = Path.of(System.getProperty("bench.dir", System.getProperty("java.io.tmpdir")));

        try {
            Files.createDirectories(root);

            var dir = Files.createTempDirectory(root, prefix);

            System.err.println("bench-env dir=" + dir + " store=" + Files.getFileStore(dir) + " type=" + Files.getFileStore(dir).type()
                               + " usableMiB=" + Files.getFileStore(dir).getUsableSpace() / (1024 * 1024)
                               + " cpus=" + Runtime.getRuntime().availableProcessors()
                               + " load=" + load());

            return dir;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    static void delete(Path dir) {
        try (var paths = Files.walk(dir)) {
            paths.sorted(Comparator.reverseOrder()).forEach(BenchDir::deleteOne);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static void deleteOne(Path path) {
        try {
            Files.deleteIfExists(path);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static String load() {
        try {
            return Files.readString(Path.of("/proc/loadavg")).trim();
        } catch (IOException e) {
            return "unavailable";
        }
    }
}
