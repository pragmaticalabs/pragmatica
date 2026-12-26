// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.stream.benchmark;

import java.nio.file.FileStore;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.List;
import java.util.stream.Stream;

import org.pragmatica.lang.Contract;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.utils.Causes;


/// The scratch directory of one benchmark state: a fresh directory under `bench.dir` (default `java.io.tmpdir`; the pom's
/// profiles set it to `target/bench-data`; a memory file system is refused unless `-Dbench.allowMemoryStore=true`), so a
/// fork never sees another fork's log. The directory's file store and the host load are printed once per creation, so the
/// result log records what the numbers were measured on.
///
/// Every JDK I/O call is lifted at the boundary and unwrapped at once: a harness that could not create or clean its
/// directory must stop the run, never measure a different one.
final class BenchDir {
    private static final List<String> MEMORY_FILE_SYSTEMS = List.of("tmpfs", "ramfs");

    private BenchDir() {}

    static Path create(String prefix) {
        return Result.lift(Causes::fromThrowable,
                           () -> Files.createDirectories(root()))
                     .flatMap(root -> Result.lift(Causes::fromThrowable,
                                                  () -> Files.createTempDirectory(root, prefix)))
                     .flatMap(BenchDir::onDisk)
                     .flatMap(BenchDir::announce)
                     .unwrap();
    }

    @Contract
    static void delete(Path dir) {
        Result.lift(Causes::fromThrowable,
                    () -> Files.walk(dir))
              .map(BenchDir::deepestFirst)
              .map(BenchDir::deleteAll)
              .unwrap();
    }

    private static Path root() {
        return Path.of(System.getProperty("bench.dir", System.getProperty("java.io.tmpdir")));
    }

    /// Refuses a memory file system: fsync is free there, so every durable number would be a lie.
    private static Result<Path> onDisk(Path dir) {
        return Result.lift(Causes::fromThrowable,
                           () -> Files.getFileStore(dir))
                     .flatMap(store -> requireDisk(dir,
                                                   store.type()));
    }

    private static Result<Path> requireDisk(Path dir, String type) {
        return MEMORY_FILE_SYSTEMS.contains(type) && !Boolean.getBoolean("bench.allowMemoryStore")
               ? Causes.cause("bench.dir is on " + type + ", where fsync costs nothing: " + dir).result()
               : Result.success(dir);
    }

    /// Prints the bench-env line for `dir` and returns it.
    private static Result<Path> announce(Path dir) {
        return Result.lift(Causes::fromThrowable,
                           () -> Files.getFileStore(dir))
                     .flatMap(BenchDir::describe)
                     .onSuccess(env -> System.err.println("bench-env dir=" + dir + env))
                     .map(_ -> dir);
    }

    private static Result<String> describe(FileStore store) {
        return Result.lift(Causes::fromThrowable, store::type).flatMap(type -> Result.lift(Causes::fromThrowable,
                                                                                           store::getUsableSpace).map(usable -> environment(store,
                                                                                                                                            type,
                                                                                                                                            usable)));
    }

    private static String environment(FileStore store, String type, long usableBytes) {
        return " store=" + store
             + " type=" + type
             + " usableMiB=" + usableBytes / (1024 * 1024)
             + " cpus=" + Runtime.getRuntime().availableProcessors()
             + " load=" + load();
    }

    /// Every path of the walk, children before parents; closes the stream.
    private static List<Path> deepestFirst(Stream<Path> paths) {
        try (paths) {
            return paths.sorted(Comparator.reverseOrder())
                        .toList();
        }
    }

    private static List<Boolean> deleteAll(List<Path> paths) {
        return paths.stream()
                    .map(BenchDir::deleteOne)
                    .toList();
    }

    private static Boolean deleteOne(Path path) {
        return Result.lift(Causes::fromThrowable,
                           () -> Files.deleteIfExists(path))
                     .unwrap();
    }

    private static String load() {
        return Result.lift(Causes::fromThrowable,
                           () -> Files.readString(Path.of("/proc/loadavg")))
                     .fold(_ -> "unavailable", String::trim);
    }
}
