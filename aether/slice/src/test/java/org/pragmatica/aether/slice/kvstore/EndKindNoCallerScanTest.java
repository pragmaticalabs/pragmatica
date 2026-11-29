// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.slice.kvstore;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.assertj.core.api.Assertions.assertThat;


/// #3413 P11a G27 r2 (2): `EndKind.REPLACEMENT_ENDED` is classified a fact kind (`withdrawnBy()` is empty) only because nothing issues it. A
/// pinned convention over the `src/main` trees of every `aether` module: no source other than the one that declares the kind names it. The day
/// B5 adds a caller this goes red, and B5 then classifies the kind (a withdrawal by REPLACEMENT, or a fact) instead of inheriting the guess.
///
/// Positive-controlled in the same run: the scan must see the declaring file in the real tree, and must report a planted use in a scratch tree.
class EndKindNoCallerScanTest {
    private static final Path AETHER_MODULES = Path.of("..");
    private static final String DECLARING_FILE = "DrainLedgerTransitions.java";
    private static final String KIND = "REPLACEMENT_ENDED";

    private static List<Path> mainSources(Path root) throws IOException {
        try (Stream<Path> walk = Files.walk(root)) {
            return walk.filter(path -> path.toString()
                                           .endsWith(".java"))
                       .filter(path -> path.toString()
                                           .contains("/src/main/java/"))
                       .toList();
        }
    }

    private static boolean names(Path source) {
        try {
            return Files.readString(source)
                        .lines()
                        .filter(line -> !line.stripLeading()
                                             .startsWith("//"))
                        .anyMatch(line -> line.contains(KIND));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static List<String> namingSources(Path root) throws IOException {
        return mainSources(root).stream()
                                .filter(EndKindNoCallerScanTest::names)
                                .map(path -> path.getFileName()
                                                 .toString())
                                .collect(Collectors.toList());
    }

    @Test
    void replacementEnded_isNamedByNoMainSourceButItsDeclaration() throws IOException {
        assertThat(namingSources(AETHER_MODULES)).as("B5 adds a caller: classify REPLACEMENT_ENDED in EndKind.withdrawnBy(), then widen this scan")
                                                 .containsExactly(DECLARING_FILE);
    }

    @Test
    void theScan_reportsAPlantedUse_inAScratchTree(@TempDir Path scratch) throws IOException {
        var planted = scratch.resolve("module/src/main/java/Planted.java");

        Files.createDirectories(planted.getParent());
        Files.writeString(planted, "class Planted { Object k = EndKind." + KIND + "; }\n");

        assertThat(namingSources(scratch)).containsExactly("Planted.java");
    }
}
