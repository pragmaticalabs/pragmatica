// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.node.assembly;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.List;

import org.pragmatica.testlogging.SourceWalk;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/// #4271 must-fail test h (the cuts): while the serving gate is closed, DHT get and digest (and the whole repair plane), stream
/// replica apply (ReplicateEvents) and management status keep answering, because nothing on those planes reads the gate. The
/// gate is read only where slice execution and stream delivery are admitted: the two shared-admission sites, the quorum-loss
/// chain, the consumer fence (`StreamConsumerManager.setServingGate`), and the node assembly that binds it. A new reader is a
/// new gated class and needs a ruling.
class ServingGateCutsTest {
    private static final List<String> GATE_READERS = List.of("AetherNode.java",
                                                             "DrainAssembly.java",
                                                             "ServingGate.java",
                                                             "SliceRuntimeAssembly.java",
                                                             "StreamAssembly.java",
                                                             "StreamConsumerManager.java");

    @Test
    void servingGate_isReadOnlyByTheExecutionAndDeliverySites_neverByDhtReplicationOrManagement() {
        assertThat(productionFilesNaming("ServingGate")).as("only slice execution and stream delivery are gated")
                                                        .containsExactlyElementsOf(GATE_READERS);
        assertThat(productionFilesNaming("QUORUM_UNAVAILABLE")).as("the gate's refusal is raised only by the shared admission")
                                                               .containsExactly("InvocationAdmission.java", "ServingGate.java");
    }

    private static List<String> productionFilesNaming(String symbol) {
        try {
            return SourceWalk.files(repoRoot().resolve("aether"))
                        .stream()
                        .filter(path -> path.toString().endsWith(".java"))
                        .filter(path -> path.toString().contains("/src/main/java/"))
                        .filter(path -> read(path).contains(symbol))
                        .map(path -> path.getFileName().toString())
                        .sorted()
                        .toList();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static String read(Path path) {
        try {
            return Files.readString(path);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static Path repoRoot() {
        var dir = Paths.get("").toAbsolutePath();

        while (dir != null && !Files.isDirectory(dir.resolve("aether/node/src/main/java"))) {
            dir = dir.getParent();
        }
        assertThat(dir).as("repository root above the working directory").isNotNull();
        return dir;
    }
}
