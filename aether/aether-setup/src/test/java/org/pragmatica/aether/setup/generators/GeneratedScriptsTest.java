// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.setup.generators;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.io.FileError;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.fail;


class GeneratedScriptsTest {
    @Test
    void makeExecutable_changeRefusedButScriptExecutable_succeeds(@TempDir Path outputDir) throws Exception {
        var script = Files.writeString(outputDir.resolve("start.sh"), "#!/bin/sh\n");
        assertThat(script.toFile().setExecutable(true)).as("control: script made executable").isTrue();

        GeneratedScripts.makeExecutable(output(outputDir), GeneratedScriptsTest::refused)
                        .onFailure(cause -> fail(cause.message()));
    }

    @Test
    void makeExecutable_changeRefusedAndScriptNotExecutable_fails(@TempDir Path outputDir) throws Exception {
        var script = Files.writeString(outputDir.resolve("start.sh"), "#!/bin/sh\n");
        assertThat(Files.isExecutable(script)).as("control: script is not executable").isFalse();

        GeneratedScripts.makeExecutable(output(outputDir), GeneratedScriptsTest::refused)
                        .onSuccess(_ -> fail("generation reported success for a script that cannot be run"))
                        .onFailure(cause -> assertThat(cause.message()).contains("start.sh"));
    }

    private static GeneratorOutput output(Path outputDir) {
        return GeneratorOutput.generatorOutput(outputDir, List.of(Path.of("start.sh")), "");
    }

    private static Result<Unit> refused(Path script) {
        return new FileError.PermissionFailed(script, "Operation not permitted").result();
    }
}
