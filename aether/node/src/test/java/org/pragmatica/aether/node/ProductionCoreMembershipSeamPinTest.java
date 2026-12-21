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
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.pragmatica.testlogging.SourceWalk;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;


/// Ruling C-L8-1 (membership W1 L8b): the production seam resolves to the FSM adapter. ENABLED, a source scan with comment
/// lines stripped: the node assembly builds the production `CoreMembershipSource` in exactly one place, from
/// `fsmBacked(`, and no main source calls `recordBacked(` (it is declared, unwired). Lane L7 flips THIS test to assert the
/// record-backed adapter; there is no disabled twin. A failure means the production instance changed: if that is L7's flip,
/// flip the assertions here with it; otherwise the record source was wired early.
class ProductionCoreMembershipSeamPinTest {
    private static final Path ASSEMBLY = Path.of("aether",
                                                 "node",
                                                 "src",
                                                 "main",
                                                 "java",
                                                 "org",
                                                 "pragmatica",
                                                 "aether",
                                                 "node",
                                                 "assembly",
                                                 "TopologyAssembly.java");

    private static final Path AETHER = Path.of("aether");
    private static final Pattern PRODUCTION_INSTANCE = Pattern.compile("var\\s+coreMembership\\s*=\\s*(\\w+)\\(");

    private static final Pattern RECORD_BACKED_CALL = Pattern.compile("(?<!CoreMembershipSource\\s)\\brecordBacked\\(");

    @Test
    void productionSeam_resolvesToTheFsmAdapter() {
        var assembly = repoRoot().resolve(ASSEMBLY);

        assertThat(assembly).as("TopologyAssembly main source not found: the path moved, so the pin checks nothing")
                  .isRegularFile();
        var instances = PRODUCTION_INSTANCE.matcher(code(assembly)).results().map(match -> match.group(1)).toList();

        assertThat(instances).as("exactly one production CoreMembershipSource is built, from the FSM adapter")
                  .containsExactly("fsmBacked");
    }

    @Test
    void recordBacked_mainSources_haveNoCaller() {
        var sources = mainSources();

        assertThat(sources).as("the scan resolved no main sources: the layout moved, so the pin checks nothing")
                  .isNotEmpty();
        assertThat(sources.stream().filter(path -> RECORD_BACKED_CALL.matcher(code(path)).find()).map(Path::toString)).as("main sources calling recordBacked( (unwired until L7)")
                  .isEmpty();
    }

    private static List<Path> mainSources() {
        try {
            return SourceWalk.files(repoRoot().resolve(AETHER))
                             .stream()
                             .filter(path -> path.toString()
                                                 .endsWith(".java"))
                             .filter(path -> path.toString()
                                                 .contains("/src/main/java/"))
                             .toList();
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

    /// The source without its comment lines, so a javadoc mention is not a call.
    private static String code(Path path) {
        try (Stream<String> lines = Files.lines(path)) {
            return lines.filter(line -> !line.stripLeading()
                                             .startsWith("//"))
                        .collect(Collectors.joining("\n"));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
