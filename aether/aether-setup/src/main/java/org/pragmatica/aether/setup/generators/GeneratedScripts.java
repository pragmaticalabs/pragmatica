// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.setup.generators;

import java.nio.file.Path;

import org.pragmatica.lang.Result;

import static org.pragmatica.lang.io.FileOps.setPosixPermissions;


/// Marks every generated `.sh` file executable. A refused permission change fails the generation, with one
/// [org.pragmatica.lang.io.FileError.PermissionFailed] per script that names the file. A file system without POSIX
/// permissions is a failure too: Aether runs on Windows only through WSL2.
sealed interface GeneratedScripts {
    static Result<GeneratorOutput> makeExecutable(GeneratorOutput output) {
        return Result.allOf(output.generatedFiles()
                                  .stream()
                                  .map(Path::toString)
                                  .filter(name -> name.endsWith(".sh"))
                                  .map(name -> setPosixPermissions(output.outputDir().resolve(name),
                                                                   "rwxr-xr-x"))
                                  .toList()).map(_ -> output);
    }

    record unused() implements GeneratedScripts {}
}
