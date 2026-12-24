// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.slice.kvstore;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;

import org.pragmatica.testlogging.SourceWalk;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.assertj.core.api.Assertions.assertThat;


/// #4395: a slice target that names no owning blueprint can be changed and removed by no blueprint, so production code creates none. The
/// factories that accept a missing owner stay for tests and for the sources in `NAMES_ITS_OWNER`, which pass the declaring blueprint's id; every
/// other `src/main` source of the `aether` modules creates a target through `SliceTargetValue.ownedTarget`, which cannot be called without an owner.
///
/// Limit: a scan of the text. It does not check what the listed sources pass.
///
/// Positive-controlled in the same run: a planted use in a scratch tree is reported, a comment is not.
class SliceTargetCreatorsScanTest {
    private static final Path AETHER_MODULES = Path.of("..");
    private static final Set<String> NAMES_ITS_OWNER = Set.of("AetherValue.java",
                                                              "Blueprints.java",
                                                              "ClusterDeploymentState.java",
                                                              "AwaitedTargetWatch.java");
    private static final List<String> OWNER_OPTIONAL = List.of("sliceTargetValue(",
                                                               "::sliceTargetValue",
                                                               "new SliceTargetValue(",
                                                               "SliceTargetValue::new");

    @Test
    void ownerOptionalTargetFactories_areCalledByNoOtherMainSource() throws IOException {
        assertThat(callers(AETHER_MODULES)).as("create the target through SliceTargetValue.ownedTarget")
                                           .isEmpty();
    }

    @Test
    void theScan_readsTheRealTree() throws IOException {
        assertThat(mainSources(AETHER_MODULES)).extracting(path -> path.getFileName().toString())
                                               .containsAll(NAMES_ITS_OWNER);
    }

    @Test
    void theScan_reportsAPlantedUse_andNotAComment(@TempDir Path scratch) throws IOException {
        plant(scratch, "Planted.java", "class Planted { Object t = SliceTargetValue.sliceTargetValue(version, 3); }\n");
        plant(scratch, "Commented.java", "/// SliceTargetValue.sliceTargetValue(version, 3)\nclass Commented {}\n");

        assertThat(callers(scratch)).containsExactly("Planted.java");
    }

    private static void plant(Path root, String name, String text) throws IOException {
        var source = root.resolve("module/src/main/java").resolve(name);

        Files.createDirectories(source.getParent());
        Files.writeString(source, text);
    }

    private static List<String> callers(Path root) throws IOException {
        return mainSources(root).stream()
                                .filter(SliceTargetCreatorsScanTest::callsAnOwnerOptionalFactory)
                                .map(path -> path.getFileName().toString())
                                .filter(name -> !NAMES_ITS_OWNER.contains(name))
                                .sorted()
                                .toList();
    }

    private static List<Path> mainSources(Path root) throws IOException {
        return SourceWalk.files(root)
                         .stream()
                         .filter(path -> path.toString().endsWith(".java"))
                         .filter(path -> path.toString().contains("/src/main/java/"))
                         .toList();
    }

    private static boolean callsAnOwnerOptionalFactory(Path source) {
        try {
            return Files.readString(source)
                        .lines()
                        .filter(line -> !line.stripLeading().startsWith("//"))
                        .anyMatch(line -> OWNER_OPTIONAL.stream().anyMatch(line::contains));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
