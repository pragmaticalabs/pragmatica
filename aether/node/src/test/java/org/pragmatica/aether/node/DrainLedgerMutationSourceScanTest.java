// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.node;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.regex.Pattern;

import org.pragmatica.testlogging.SourceWalk;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.assertj.core.api.Assertions.assertThat;


/// #3413 P5a, r3 Enforcer 3: the legality of a ledger step rests on `DrainLedger` being the only builder of a ledger mutation, so the only
/// main-source class that constructs a `Mutation` on `DrainLedgerKey` is `DrainLedger`. A pinned convention, and no more than that: a mutation
/// whose key arrives through a variable names no `DrainLedgerKey` in its file and is not seen by this scan.
///
/// The scan is positive-controlled in the same run: a scratch tree with a planted construction must be reported, and a scratch file that only
/// NAMES the key must not, so an empty result of the real scan is the code's and not a scan that finds nothing anywhere.
class DrainLedgerMutationSourceScanTest {
    private static final Pattern CONSTRUCTS_MUTATION = Pattern.compile("new\\s+(KVCommand\\.)?Mutation\\b");
    /// `DrainLedger` is nested in `AetherValue` (a sealed interface with no permits clause), so the scan can name only the file: a sibling
    /// nested class of `AetherValue` building a ledger mutation would pass it. That is the limit of a file-grained scan.
    private static final String OWNER = "AetherValue.java";

    private static Path repoRoot() {
        var dir = Path.of("").toAbsolutePath();

        while (dir != null && !(Files.isDirectory(dir.resolve("aether")) && Files.isDirectory(dir.resolve("integrations")))) {
            dir = dir.getParent();
        }

        return dir;
    }

    private static boolean isMainSource(Path path) {
        return path.toString()
                   .endsWith(".java") && path.toString()
                                             .contains("/src/main/java/");
    }

    private static String content(Path path) {
        try {
            return Files.readString(path);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static boolean buildsLedgerMutation(Path path) {
        var text = content(path);

        return text.contains("DrainLedgerKey") && CONSTRUCTS_MUTATION.matcher(text).find();
    }

    private static List<String> offenders(Path root) throws IOException {
        return SourceWalk.files(root)
                         .stream()
                         .filter(DrainLedgerMutationSourceScanTest::isMainSource)
                         .filter(DrainLedgerMutationSourceScanTest::buildsLedgerMutation)
                         .map(path -> path.getFileName()
                                          .toString())
                         .sorted()
                         .toList();
    }

    @Test
    void onlyTheLedgerClass_constructsAMutationOnTheLedgerKey() throws IOException {
        var root = repoRoot();

        assertThat(root).as("repository root found above the module directory").isNotNull();
        assertThat(offenders(root.resolve("aether"))).as("main sources under aether/").allMatch(OWNER::equals);
        assertThat(offenders(root.resolve("integrations"))).as("main sources under integrations/")
                  .allMatch(OWNER::equals);
    }

    @Test
    void theScan_reportsAPlantedConstruction_andIgnoresAFileThatOnlyNamesTheKey(@TempDir Path scratch) throws IOException {
        var main = Files.createDirectories(scratch.resolve("m/src/main/java/p"));

        Files.writeString(main.resolve("Planted.java"),
                          "class Planted { Object x = new KVCommand.Mutation<>(DrainLedgerKey.INSTANCE, a, b); }");
        Files.writeString(main.resolve("OnlyNames.java"), "class OnlyNames { Object k = DrainLedgerKey.INSTANCE; }");
        Files.writeString(main.resolve("OtherKey.java"),
                          "class OtherKey { Object x = new Mutation<>(SomeKey.INSTANCE, a, b); }");
        assertThat(offenders(scratch)).containsExactly("Planted.java");
    }
}
