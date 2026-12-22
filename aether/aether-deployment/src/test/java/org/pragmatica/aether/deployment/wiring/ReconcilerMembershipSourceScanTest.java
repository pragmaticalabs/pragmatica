// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.wiring;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/// Ruling C-L8-1 (membership W1 L8a): the `LeaderReconciler` reads membership only through its narrow `CoreMembershipSource`
/// seam, and the CTM only through `MembershipLiveness`; the node assembly builds both from the membership FSM, so lane L7 swaps
/// one object. ENABLED: with comment lines stripped, none of the scanned main sources may name the FSM type. A failure means a
/// direct FSM read came back into a seam consumer: route it through `CoreMembershipSource` (or `MembershipLiveness`) instead.
class ReconcilerMembershipSourceScanTest {
    private static final String FORBIDDEN_TOKEN = "MembershipFsm";
    private static final Path DEPLOYMENT_MAIN = Path.of("aether",
                                                        "aether-deployment",
                                                        "src",
                                                        "main",
                                                        "java",
                                                        "org",
                                                        "pragmatica",
                                                        "aether",
                                                        "deployment");
    private static final List<String> NAMED_SOURCES = List.of("membership/ntt/LeaderReconciler.java",
                                                              "membership/ntt/CoreMembershipSource.java",
                                                              "cluster/MembershipLiveness.java");
    private static final String CTM_PREFIX = "ClusterTopologyManager";

    @Test
    void seamConsumers_mainSources_nameNoMembershipFsm() {
        var scanned = scannedSources();

        assertThat(scanned).as("the scan resolved no files: the paths moved, so the guard checks nothing")
                           .isNotEmpty();
        assertThat(scanned.stream()
                          .map(path -> path.getFileName()
                                           .toString()))
            .as("every named seam consumer and at least one ClusterTopologyManager source is scanned")
            .contains("LeaderReconciler.java", "CoreMembershipSource.java", "MembershipLiveness.java")
            .anyMatch(name -> name.startsWith(CTM_PREFIX));
        assertThat(scanned.stream()
                          .filter(path -> code(path).contains(FORBIDDEN_TOKEN))
                          .map(Path::toString))
            .as("seam consumers naming %s in code (C-L8-1: read through CoreMembershipSource / MembershipLiveness)",
                FORBIDDEN_TOKEN)
            .isEmpty();
    }

    private static List<Path> scannedSources() {
        var root = repoRoot().resolve(DEPLOYMENT_MAIN);

        return Stream.concat(NAMED_SOURCES.stream()
                                          .map(root::resolve)
                                          .filter(Files::isRegularFile),
                             ctmSources(root.resolve("cluster")))
                     .toList();
    }

    private static Stream<Path> ctmSources(Path clusterDir) {
        if (!Files.isDirectory(clusterDir)) {
            return Stream.empty();
        }

        try (var entries = Files.list(clusterDir)) {
            return entries.filter(path -> path.getFileName()
                                              .toString()
                                              .startsWith(CTM_PREFIX))
                          .filter(path -> path.getFileName()
                                              .toString()
                                              .endsWith(".java"))
                          .sorted()
                          .toList()
                          .stream();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static Path repoRoot() {
        var dir = Path.of("").toAbsolutePath();

        while (dir != null && !(Files.isDirectory(dir.resolve("aether")) && Files.isDirectory(dir.resolve("integrations")))) {
            dir = dir.getParent();
        }

        return dir;
    }

    /// The source without its comment lines, so a javadoc mention is not a reader.
    private static String code(Path path) {
        try {
            return Files.readAllLines(path)
                        .stream()
                        .filter(line -> !line.stripLeading()
                                             .startsWith("//"))
                        .reduce("",
                                (all, line) -> all + line + "\n");
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
