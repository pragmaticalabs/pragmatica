// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.jbct.inputs;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import java.util.stream.Stream;
import javax.annotation.processing.Filer;
import javax.tools.StandardLocation;

import org.pragmatica.lang.Contract;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.utils.Causes;


/// The record an annotation processor leaves in the class output of the files its generated code came from.
///
/// One line per file, `<state> <path>`: the path is relative to the class output, the state is the SHA-256 of the
/// content, [#ABSENT] for a file that was looked for and not there, or [#PATTERN] for a file name pattern (`V*.sql`)
/// whose matches are listed on lines of their own. Contents decide, never timestamps. [InputCheck] reads it back.
public final class InputRecord {
    static final String DIRECTORY = "META-INF/pragmatica/processor-inputs/";
    static final String ABSENT = "-";
    static final String PATTERN = "*";

    private InputRecord() {}

    /// Record the current state of `paths` under `name`. Does nothing when the class output is not a directory on
    /// disk (an in-memory compilation): nothing is packaged from there.
    public static Result<Unit> write(Filer filer, String name, List<String> paths) {
        return classOutput(filer).map(root -> writeLines(filer, name, root, paths))
                          .or(Result.unitResult());
    }

    private static Option<Path> classOutput(Filer filer) {
        return Result.lift(Causes::fromThrowable,
                           () -> Path.of(filer.getResource(StandardLocation.CLASS_OUTPUT, "", "processor-inputs.probe")
                                              .toUri()).getParent())
                     .option();
    }

    private static Result<Unit> writeLines(Filer filer, String name, Path root, List<String> paths) {
        return Result.allOf(paths.stream().map(path -> lines(root, path)).toList())
                     .map(lines -> String.join("", lines))
                     .flatMap(content -> writeResource(filer, DIRECTORY + name, content));
    }

    private static Result<String> lines(Path root, String path) {
        return path.contains("*")
               ? matches(root, path).flatMap(found -> matchLines(root, path, found))
               : line(root, path);
    }

    private static Result<String> matchLines(Path root, String pattern, List<String> found) {
        return Result.allOf(found.stream().map(path -> line(root, path)).toList()).map(lines -> PATTERN
                                                                                               + " " + pattern
                                                                                               + "\n" + String.join("",
                                                                                                                    lines));
    }

    private static Result<String> line(Path root, String path) {
        return state(root.resolve(path)).map(state -> state + " " + path + "\n");
    }

    /// The state of one file as it is recorded and compared.
    static Result<String> state(Path file) {
        return Files.isRegularFile(file)
               ? Result.lift(Causes::fromThrowable,
                             () -> HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(file))))
               : Result.success(ABSENT);
    }

    /// The files below `root` that match `pattern`, sorted; the pattern is in the file name only.
    static Result<List<String>> matches(Path root, String pattern) {
        var directory = pattern.substring(0, pattern.lastIndexOf('/') + 1);

        return Files.isDirectory(root.resolve(directory))
               ? Result.lift(Causes::fromThrowable,
                             () -> fileNames(root.resolve(directory),
                                             pattern.substring(directory.length())))
                       .map(names -> names.stream()
                                          .map(name -> directory + name)
                                          .toList())
               : Result.success(List.of());
    }

    // Throwing JDK I/O; the only caller lifts it into Result.
    @Contract
    private static List<String> fileNames(Path directory, String glob) throws IOException {
        var matcher = directory.getFileSystem().getPathMatcher("glob:" + glob);

        try (Stream<Path> files = Files.list(directory)) {
            return files.map(Path::getFileName)
                        .filter(matcher::matches)
                        .map(Path::toString)
                        .sorted()
                        .toList();
        }
    }

    private static Result<Unit> writeResource(Filer filer, String path, String content) {
        return Result.lift(Causes::fromThrowable, () -> store(filer, path, content));
    }

    // Throwing JDK I/O; the only caller lifts it into Result.
    @Contract
    private static Unit store(Filer filer, String path, String content) throws IOException {
        try (var writer = filer.createResource(StandardLocation.CLASS_OUTPUT, "", path).openWriter()) {
            writer.write(content);
        }

        return Unit.unit();
    }
}
