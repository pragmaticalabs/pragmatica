// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.setup.generators;

import java.nio.file.Files;
import java.nio.file.Path;

import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Functions.Fn1;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;

import static org.pragmatica.lang.io.FileOps.setPosixPermissions;


/// Marks every generated `.sh` file executable. A refused permission change fails the generation, with one
/// [org.pragmatica.lang.io.FileError.PermissionFailed] per script that names the file, unless the script is executable
/// anyway. Under WSL2 a directory below `/mnt/c` mounted without the `metadata` option refuses the change and shows
/// every file as executable.
sealed interface GeneratedScripts {
    static Result<GeneratorOutput> makeExecutable(GeneratorOutput output) {
        return makeExecutable(output, script -> setPosixPermissions(script, "rwxr-xr-x"));
    }

    static Result<GeneratorOutput> makeExecutable(GeneratorOutput output, Fn1<Result<Unit>, Path> permissionChange) {
        return Result.allOf(output.generatedFiles()
                                  .stream()
                                  .map(Path::toString)
                                  .filter(name -> name.endsWith(".sh"))
                                  .map(name -> output.outputDir()
                                                     .resolve(name))
                                  .map(script -> executable(script, permissionChange))
                                  .toList()).map(_ -> output);
    }

    private static Result<Unit> executable(Path script, Fn1<Result<Unit>, Path> permissionChange) {
        return permissionChange.apply(script)
                               .fold(cause -> acceptIfExecutable(script, cause),
                                     Result::success);
    }

    private static Result<Unit> acceptIfExecutable(Path script, Cause cause) {
        return Files.isExecutable(script)
               ? Result.unitResult()
               : cause.result();
    }

    record unused() implements GeneratedScripts {}
}
