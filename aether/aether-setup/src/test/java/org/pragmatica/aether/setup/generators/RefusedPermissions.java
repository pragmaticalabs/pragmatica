// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.setup.generators;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.nio.file.FileSystem;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Map;

import org.pragmatica.aether.config.AetherConfig;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.io.FileError;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.fail;


/// #4548: generates into a zip file system, which has no POSIX permissions: every write succeeds there and every
/// permission change is refused.
final class RefusedPermissions {
    private RefusedPermissions() {}

    static void assertGenerationFails(Generator generator, AetherConfig config, Path tempDir, String... scripts) {
        try (var zip = zipFileSystem(tempDir.resolve("output.zip"))) {
            var outputDir = zip.getPath("/out");

            generator.generate(config, outputDir)
                     .onSuccess(_ -> fail("generation reported success although no script could be made executable"))
                     .onFailure(cause -> assertNamesEveryScript(cause, outputDir, scripts));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static void assertNamesEveryScript(Cause cause, Path outputDir, String... scripts) {
        assertThat(cause.stream()).as(cause.message())
                  .allSatisfy(each -> assertThat(each).isInstanceOf(FileError.PermissionFailed.class))
                  .extracting(each -> ((FileError.PermissionFailed) each).path())
                  .containsExactlyInAnyOrder(Arrays.stream(scripts)
                                                             .map(outputDir::resolve)
                                                             .toArray(Path[]::new));

        for (var script : scripts) {
            assertThat(Files.exists(outputDir.resolve(script))).as("control: %s was written", script).isTrue();
        }
    }

    private static FileSystem zipFileSystem(Path archive) throws IOException {
        return FileSystems.newFileSystem(URI.create("jar:" + archive.toUri()), Map.of("create", "true"));
    }
}
