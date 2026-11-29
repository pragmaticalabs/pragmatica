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
import java.util.stream.Stream;

import org.pragmatica.testlogging.SourceWalk;

import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.assertj.core.api.Assertions.assertThat;


/// #3413 P11a lane A, G24.2: `DrainCommandRegistry` is a DERIVED mirror of the committed ledger, written ONLY from the ledger writer's commit path
/// (ledger first, then mirror), until its readers move (P10b ping export, P10c alerts, P11c DEAD-edge clear). So its mutators have exactly one
/// caller, the writer. A tripwire pair: the enabled test pins the callers at the base, the `@Disabled` one is G24.2's scan, enabled in lane B.
///
/// The mutators are `requestDrain`, `clearDrain`, `release`, `clearEndedLife` and `clearPriorLives` (DCR:102-147), called on a receiver named
/// `registry` or `drainCommandRegistry`, as a call or a method reference, outside comments. A pinned convention, no more: a registry reached
/// through another variable name is not seen by this scan. The scan is positive-controlled in the same run: a scratch tree with one planted call
/// of each mutator must be reported, and a scratch file that only NAMES the registry or reads it must not, so an empty or unchanged result of the
/// real scan is the code's and not a scan that finds nothing.
class DrainRegistrySingleWriterScanTest {
    private static final Pattern MUTATES_REGISTRY = Pattern.compile("\\b(?:registry|drainCommandRegistry)\\s*(?:\\.|::)\\s*"
                                                                    + "(?:requestDrain|clearDrain|release|clearEndedLife|clearPriorLives)\\b");
    private static final String REGISTRY_FILE = "DrainCommandRegistry.java";
    private static final String WRITER_FILE = "DrainLedgerWriter.java";

    private static Path repoRoot() {
        var dir = Path.of("").toAbsolutePath();

        while (dir != null && !(Files.isDirectory(dir.resolve("aether")) && Files.isDirectory(dir.resolve("integrations")))) {
            dir = dir.getParent();
        }

        return dir;
    }

    private static boolean isMainSource(Path path) {
        return path.toString().endsWith(".java") && path.toString().contains("/src/main/java/");
    }

    private static String code(Path path) {
        try {
            return Files.readAllLines(path)
                        .stream()
                        .filter(line -> !line.stripLeading().startsWith("//"))
                        .reduce("", (all, line) -> all + line + "\n");
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static List<String> callers(Path root) throws IOException {
        return SourceWalk.files(root)
                         .stream()
                         .filter(DrainRegistrySingleWriterScanTest::isMainSource)
                         .filter(path -> !path.getFileName().toString().equals(REGISTRY_FILE))
                         .filter(path -> MUTATES_REGISTRY.matcher(code(path)).find())
                         .map(path -> path.getFileName().toString())
                         .sorted()
                         .toList();
    }

    private static List<String> callersInTheRepository() throws IOException {
        var root = repoRoot();

        assertThat(root).as("repository root found above the module directory").isNotNull();
        return Stream.concat(callers(root.resolve("aether")).stream(), callers(root.resolve("integrations")).stream())
                   .sorted()
                   .toList();
    }

    @Test
    void today_theRegistryMutators_haveTheTopologyWiringAndTheAssemblyAsCallers() throws IOException {
        assertThat(callersInTheRepository())
                .as("TRIPWIRE (#3413 P11a): the registry is still written by its issuers. Lane B moved the writes behind the ledger writer: "
                    + "ENABLE onlyTheLedgerWriter_callsTheRegistryMutators and delete this test")
                .containsExactly("DrainAssembly.java", "TopologyDrains.java");
    }

    @Disabled("#3413 P11a lane B (G24.2): enable once the registry mirror is written only from DrainLedgerWriter's commit path; delete today_*")
    @Test
    void onlyTheLedgerWriter_callsTheRegistryMutators() throws IOException {
        assertThat(callersInTheRepository()).as("main sources under aether/ and integrations/ that mutate the DrainCommandRegistry")
                  .containsExactly(WRITER_FILE);
    }

    @Test
    void theScan_reportsEachPlantedMutatorCall_andIgnoresReadsCommentsAndOtherRegistries(@TempDir Path scratch) throws IOException {
        var main = Files.createDirectories(scratch.resolve("m/src/main/java/p"));

        Files.writeString(main.resolve("PlantedRequest.java"), "class PlantedRequest { void f() { registry.requestDrain(n); } }");
        Files.writeString(main.resolve("PlantedClear.java"), "class PlantedClear { Object f = drainCommandRegistry::clearDrain; }");
        Files.writeString(main.resolve("PlantedRelease.java"), "class PlantedRelease { Object f = registry::release; }");
        Files.writeString(main.resolve("PlantedEnded.java"), "class PlantedEnded { void f() { registry.clearEndedLife(n, 1L); } }");
        Files.writeString(main.resolve("PlantedPrior.java"), "class PlantedPrior { void f() { drainCommandRegistry.clearPriorLives(n, 1L); } }");
        Files.writeString(main.resolve("ReadsOnly.java"), "class ReadsOnly { Object f() { return registry.drainTargets(); } }");
        Files.writeString(main.resolve("CommentOnly.java"), "class CommentOnly {\n    /// wired to `registry::requestDrain`\n    int x;\n}");
        Files.writeString(main.resolve("OtherRegistry.java"), "class OtherRegistry { void f() { ClaimRegistry.release(b, o); } }");
        assertThat(callers(scratch)).containsExactly("PlantedClear.java",
                                                     "PlantedEnded.java",
                                                     "PlantedPrior.java",
                                                     "PlantedRelease.java",
                                                     "PlantedRequest.java");
    }
}
