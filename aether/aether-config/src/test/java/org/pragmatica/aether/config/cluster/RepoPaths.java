// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.config.cluster;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;

/// Locates files of the checkout from the test working directory (a module directory under the repository root), so a
/// test can pin a source-of-truth file that lives outside the module (a workflow, a tools script, a spec).
final class RepoPaths {
    private static final String ROOT_MARKER = "tools/build-aether-vm-snapshot.sh";

    private RepoPaths() {}

    static Path repoRoot() {
        var dir = Path.of("").toAbsolutePath();

        while (dir != null && !Files.exists(dir.resolve(ROOT_MARKER))) {
            dir = dir.getParent();
        }

        if (dir == null) {
            throw new IllegalStateException("repository root (holding " + ROOT_MARKER + ") not found above "
                                            + Path.of("").toAbsolutePath());
        }

        return dir;
    }

    static Path repoFile(String relative) {
        return repoRoot().resolve(relative);
    }

    static String read(String relative) {
        try {
            return Files.readString(repoFile(relative));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
