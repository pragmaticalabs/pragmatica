// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.node;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.pragmatica.aether.metrics.DrainCommandRegistry;
import org.pragmatica.testlogging.SourceText;
import org.pragmatica.testlogging.SourceWalk;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.assertj.core.api.Assertions.assertThat;


/// #3413 P11a lane A, G24.2: `DrainCommandRegistry` is a DERIVED mirror of the committed ledger, written ONLY from the ledger writer's commit path
/// (ledger first, then mirror), until its readers move (P10b ping export, P10c alerts, P11c DEAD-edge clear). So its mutators have exactly one
/// caller, the writer. The scan is G24.2, enabled with the writer (lane B, B3+B6); its tripwire twin is deleted.
///
/// The mutators are `requestDrain`, `clearDrain`, `release`, `clearEndedLife`, `clearPriorLives`, `project` and `projectExactly` (G37, the mirror's projection writes; #3980 D1 INV-P: the writer calls only the last), called on a receiver named
/// `registry` or `drainCommandRegistry`, as a call or a method reference, outside comments. A pinned convention, no more: a registry reached
/// through another variable name is not seen by this scan. The scan is positive-controlled in the same run: a scratch tree with one planted call
/// of each mutator must be reported, and a scratch file that only NAMES the registry or reads it must not, so an empty or unchanged result of the
/// real scan is the code's and not a scan that finds nothing.
class DrainRegistrySingleWriterScanTest {
    private static final Pattern MUTATES_REGISTRY = Pattern.compile("\\b(?:registry|drainCommandRegistry)\\s*(?:\\.|::)\\s*"
                                                                   + "(?:requestDrain|clearDrain|release|clearEndedLife|clearPriorLives|project|projectExactly)\\b");

    /// #4761: the time of a command is read and removed in one place, the rule that holds a deletion.
    private static final Pattern USES_THE_COMMAND_TIME = Pattern.compile("\\b(?:registry|drainCommandRegistry)\\s*(?:\\.|::)\\s*"
                                                                        + "(?:commandedWithin|forgetOrder)\\b");

    /// The time of a command this process did not see is assumed by the deletion rule (#4761) and by the ledger writer for an inherited head (#4457).
    private static final Pattern ASSUMES_THE_COMMAND_TIME = Pattern.compile("\\b(?:registry|drainCommandRegistry)\\s*(?:\\.|::)\\s*commandedUnseen\\b");

    /// #4457: the time of a command moves to the acknowledgement in one place, the binding of the DRAINING reports.
    private static final Pattern MOVES_THE_COMMAND_TIME = Pattern.compile("\\b(?:registry|drainCommandRegistry)\\s*(?:\\.|::)\\s*commandAcknowledged\\b");

    private static final String REGISTRY_FILE = "DrainCommandRegistry.java";
    private static final String WRITER_FILE = "DrainLedgerWriter.java";
    private static final String DELETION_RULE_FILE = "TopologyAssembly.java";
    private static final String REPORT_BINDING_FILE = "AetherNode.java";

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
            return SourceText.withoutCommentLines(path);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static List<String> callers(Path root, Pattern use) throws IOException {
        return SourceWalk.files(root)
                         .stream()
                         .filter(DrainRegistrySingleWriterScanTest::isMainSource)
                         .filter(path -> !path.getFileName().toString().equals(REGISTRY_FILE))
                         .filter(path -> use.matcher(code(path)).find())
                         .map(path -> path.getFileName().toString())
                         .sorted()
                         .toList();
    }

    private static List<String> callersInTheRepository(Pattern use) throws IOException {
        var root = repoRoot();

        assertThat(root).as("repository root found above the module directory").isNotNull();
        return Stream.concat(callers(root.resolve("aether"), use).stream(), callers(root.resolve("integrations"), use).stream())
                   .sorted()
                   .toList();
    }

    @Test
    void onlyTheLedgerWriter_callsTheRegistryMutators() throws IOException {
        assertThat(callersInTheRepository(MUTATES_REGISTRY)).as("main sources under aether/ and integrations/ that mutate the DrainCommandRegistry")
                  .containsExactly(WRITER_FILE);
    }

    @Test
    void onlyTheDeletionRule_readsOrForgetsTheCommandTime() throws IOException {
        assertThat(callersInTheRepository(USES_THE_COMMAND_TIME)).as("main sources under aether/ and integrations/ that use the command time")
                  .containsExactly(DELETION_RULE_FILE);
    }

    @Test
    void onlyTheDeletionRuleAndTheLedgerWriter_assumeTheCommandTime() throws IOException {
        assertThat(callersInTheRepository(ASSUMES_THE_COMMAND_TIME)).as("main sources under aether/ and integrations/ that assume the command time")
                  .containsExactly(WRITER_FILE, DELETION_RULE_FILE);
    }

    @Test
    void onlyTheReportBinding_movesTheCommandTimeToTheAcknowledgement() throws IOException {
        assertThat(callersInTheRepository(MOVES_THE_COMMAND_TIME)).as("main sources under aether/ and integrations/ that acknowledge a command")
                  .containsExactly(REPORT_BINDING_FILE);
    }

    /// INV-P' (#3980 D1): the type itself offers one pin writer. A public method added to the registry fails here, so the next mutator is a
    /// decision made in this list, not a caller the caller scan above happens not to see. The mutators the scan still names are deleted from the type.
    @Test
    void theRegistry_offersProjectExactlyAsItsOnlyPublicPinWriter() {
        var names = Stream.of(DrainCommandRegistry.class.getDeclaredMethods())
                          .filter(method -> Modifier.isPublic(method.getModifiers()))
                          .map(Method::getName)
                          .collect(Collectors.toSet());

        assertThat(names).containsExactlyInAnyOrder("drainCommandRegistry",
                                                    "bindSubject",
                                                    "bindTerm",
                                                    "currentTerm",
                                                    "projectExactly",
                                                    "incarnationOf",
                                                    "pinOf",
                                                    "isDrainRequested",
                                                    "pins",
                                                    "drainTargets",
                                                    // #4761: the time of the command, no pin
                                                    "commandedWithin",
                                                    "commandedUnseen",
                                                    // #4457: that time moves to the acknowledgement
                                                    "commandAcknowledged",
                                                    "forgetOrder");
    }

    @Test
    void theScan_reportsEachPlantedMutatorCall_andIgnoresReadsCommentsAndOtherRegistries(@TempDir Path scratch) throws IOException {
        var main = Files.createDirectories(scratch.resolve("m/src/main/java/p"));

        Files.writeString(main.resolve("PlantedRequest.java"), "class PlantedRequest { void f() { registry.requestDrain(n); } }");
        Files.writeString(main.resolve("PlantedClear.java"), "class PlantedClear { Object f = drainCommandRegistry::clearDrain; }");
        Files.writeString(main.resolve("PlantedRelease.java"), "class PlantedRelease { Object f = registry::release; }");
        Files.writeString(main.resolve("PlantedEnded.java"),
                          "class PlantedEnded { void f() { registry.clearEndedLife(n, 1L); } }");
        Files.writeString(main.resolve("PlantedPrior.java"),
                          "class PlantedPrior { void f() { drainCommandRegistry.clearPriorLives(n, 1L); } }");
        Files.writeString(main.resolve("PlantedProject.java"),
                          "class PlantedProject { void f() { registry.project(n, r); } }");
        Files.writeString(main.resolve("PlantedProjectExactly.java"),
                          "class PlantedProjectExactly { void f() { registry.projectExactly(h); } }");
        Files.writeString(main.resolve("ReadsOnly.java"),
                          "class ReadsOnly { Object f() { return registry.drainTargets(); } }");
        Files.writeString(main.resolve("CommentOnly.java"),
                          "class CommentOnly {\n    /// wired to `registry::requestDrain`\n    int x;\n}");
        Files.writeString(main.resolve("OtherRegistry.java"),
                          "class OtherRegistry { void f() { ClaimRegistry.release(b, o); } }");
        Files.writeString(main.resolve("PlantedForget.java"), "class PlantedForget { void f() { registry.forgetOrder(n); } }");
        Files.writeString(main.resolve("PlantedTimeReader.java"),
                          "class PlantedTimeReader { boolean f() { return drainCommandRegistry.commandedWithin(n, b); } }");
        Files.writeString(main.resolve("PlantedUnseen.java"), "class PlantedUnseen { void f() { registry.commandedUnseen(n); } }");
        Files.writeString(main.resolve("PlantedAcknowledged.java"),
                          "class PlantedAcknowledged { Object f = drainCommandRegistry::commandAcknowledged; }");
        assertThat(callers(scratch, MOVES_THE_COMMAND_TIME)).containsExactly("PlantedAcknowledged.java");
        assertThat(callers(scratch, USES_THE_COMMAND_TIME)).containsExactly("PlantedForget.java", "PlantedTimeReader.java");
        assertThat(callers(scratch, ASSUMES_THE_COMMAND_TIME)).containsExactly("PlantedUnseen.java");
        assertThat(callers(scratch, MUTATES_REGISTRY)).containsExactly("PlantedClear.java",
                                                     "PlantedEnded.java",
                                                     "PlantedPrior.java",
                                                     "PlantedProject.java",
                                                     "PlantedProjectExactly.java",
                                                     "PlantedRelease.java",
                                                     "PlantedRequest.java");
    }
}
