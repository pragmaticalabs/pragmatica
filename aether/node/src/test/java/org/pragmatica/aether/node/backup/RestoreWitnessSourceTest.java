// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.node.backup;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.Predicate;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import org.pragmatica.testlogging.SourceWalk;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;


/// #2981: the applier installs a backed-up value by its state, not as a first write, when the transaction witnesses the restore decision.
/// Only the restore may use that door, and it judges the whole backup first. Pins, over the main sources of every module, the one file that
/// names the decision's key and constructs a witness, and every file that names the key at all.
///
/// Not seen: a witness over a key held in a variable (parsed, or read from a snapshot) in a file that never names the key, and reflection.
class RestoreWitnessSourceTest {
    private static final String RESTORE = "BackupRestoreCoordinator.java";

    /// The definition, the restore and its gate, and the files that only classify, tag or observe the key.
    private static final Set<String> NAMING_THE_KEY = Set.of("AetherKey.java",
                                                             RESTORE,
                                                             "RestoreGate.java",
                                                             "ClusterBootstrapAssembly.java",
                                                             "ReplicaFilter.java",
                                                             "SystemTags.java",
                                                             "WorkerMetadataIndex.java",
                                                             "AetherKeyWriteRule.java");

    private static final Pattern KEY = Pattern.compile("\\bBackupRestoreKey\\b");

    private static final Pattern WITNESS = Pattern.compile("\\bnew\\s+(?:[\\w.]+\\.)?ReadWitness\\b|\\bReadWitness(?:<[^>]*>)?::new");

    @Test
    void onlyTheRestore_witnessesTheRestoreDecision() throws IOException {
        assertThat(witnessing(mainSources())).containsExactly(RESTORE);
    }

    @Test
    void theFilesNamingTheRestoreDecisionKey_arePinned() throws IOException {
        assertThat(filesWhere(mainSources(),
                              RestoreWitnessSourceTest::namesTheKey)).as("a new file here must not write under the restore's witness")
                  .containsExactlyInAnyOrderElementsOf(NAMING_THE_KEY);
    }

    /// The scanner's own control.
    @Test
    void aPlantedWitness_isSeen_andACommentIsNot() {
        var planted = Map.of("Planted.java",
                             "return List.of(new KVCommand.ReadWitness<AetherKey>(\n    AetherKey.BackupRestoreKey.backupRestoreKey(), expected));",
                             "Reference.java",
                             "BackupRestoreKey key;\nFn2<ReadWitness<AetherKey>, AetherKey, Option<Object>> f = ReadWitness<AetherKey>::new;",
                             "Comment.java",
                             "/// See [BackupRestoreKey].\nreturn new ReadWitness<>(otherKey, expected);",
                             "KeyOnly.java",
                             "List<ReadWitness<AetherKey>> none = List.of();\nkvStore.get(BackupRestoreKey.backupRestoreKey());");

        assertThat(witnessing(planted.entrySet()
                                     .stream()
                                     .collect(Collectors.toMap(Map.Entry::getKey,
                                                               entry -> code(entry.getValue().lines().toList()))))).containsExactlyInAnyOrder("Planted.java",
                                                                                                                                              "Reference.java");
    }

    private static Set<String> witnessing(Map<String, String> sources) {
        return filesWhere(sources,
                          code -> namesTheKey(code) && WITNESS.matcher(code).find());
    }

    private static boolean namesTheKey(String code) {
        return KEY.matcher(code).find();
    }

    private static Set<String> filesWhere(Map<String, String> sources, Predicate<String> matches) {
        return sources.entrySet()
                      .stream()
                      .filter(entry -> matches.test(entry.getValue()))
                      .map(entry -> Path.of(entry.getKey())
                                        .getFileName()
                                        .toString())
                      .collect(Collectors.toSet());
    }

    /// The code of every main source file, by path.
    private static Map<String, String> mainSources() throws IOException {
        var sources = new TreeMap<String, String>();

        for (var file : SourceWalk.files(repositoryRoot())) {
            var path = file.toString().replace('\\', '/');

            if (path.contains("/src/main/java/") && path.endsWith(".java")) {
                sources.put(path, code(Files.readAllLines(file)));
            }
        }

        return sources;
    }

    private static String code(List<String> lines) {
        return lines.stream()
                    .filter(RestoreWitnessSourceTest::isCode)
                    .collect(Collectors.joining("\n"));
    }

    private static boolean isCode(String line) {
        var trimmed = line.trim();

        return ! (trimmed.startsWith("//") || trimmed.startsWith("*") || trimmed.startsWith("/*"));
    }

    private static Path repositoryRoot() {
        var dir = Path.of("").toAbsolutePath();

        while (!Files.isDirectory(dir.resolve("aether/node/src/main/java"))) {
            dir = dir.getParent();
        }

        return dir;
    }
}
