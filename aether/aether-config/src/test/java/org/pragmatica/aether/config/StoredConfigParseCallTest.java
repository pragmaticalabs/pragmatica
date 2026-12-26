// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.config;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Objects;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import org.pragmatica.testlogging.SourceWalk;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;


/// Server code reads a configuration text with `ClusterBootstrapConfigParser.parseStored` or `parseSubmitted`. Plain `parse` is
/// for a file its reader holds, so only the CLI and the parser itself may call it. This test scans every `src/main/java` file of
/// the repository for a call, a method reference or a static import of plain `parse`.
///
/// Not seen (this is a source scan, it resolves no types): a call through a subclass, a reflective call, a source outside
/// `src/main/java`.
class StoredConfigParseCallTest {
    private static final String CLI = "aether/cli/src/main/java/";
    private static final String PARSER = "aether/aether-config/src/main/java/org/pragmatica/aether/config/cluster/ClusterBootstrapConfigParser.java";
    private static final String APPLY_ROUTE = "aether/node/src/main/java/org/pragmatica/aether/api/routes/ClusterConfigRoutes.java";
    private static final Pattern SUBMITTED_PARSE = Pattern.compile("\\bClusterBootstrapConfigParser\\s*(?:\\.|::)\\s*parseSubmitted\\b");
    private static final Pattern PLAIN_PARSE = Pattern.compile("\\bClusterBootstrapConfigParser\\s*(?:\\.\\s*parse\\s*\\(|::\\s*parse\\b|\\.\\s*(?:parse|\\*)\\s*;)");

    @Test
    void serverMainSources_neverCallPlainParse() {
        var root = repositoryRoot();
        var sources = mainSources(root);

        assertThat(sources).as("main sources under %s", root).contains(PARSER);
        assertThat(sources.stream()
                          .filter(path -> !path.startsWith(CLI) && !path.equals(PARSER))
                          .filter(path -> callsPlainParse(read(root.resolve(path))))).as("files that call ClusterBootstrapConfigParser.parse; "
                                                                                         + "call parseStored, or parseSubmitted for a document submitted now")
                                                                                     .isEmpty();
    }

    /// A stored text is read through `StoredClusterConfig` (#4398), which tells an unreadable text from an absent one; `parseStored` is not
    /// visible outside its package. `parseSubmitted` is, so a stored text could be read with it: only the apply route has a submitted document.
    @Test
    void serverMainSources_parseSubmittedDocumentsOnlyInTheApplyRoute() {
        var root = repositoryRoot();

        assertThat(mainSources(root).stream()
                                    .filter(path -> !path.startsWith(CLI) && !path.equals(PARSER))
                                    .filter(path -> SUBMITTED_PARSE.matcher(read(root.resolve(path))).find())).as("server files that call parseSubmitted; "
                                                                                                                  + "read a stored text through StoredClusterConfig")
                                                                                                              .containsExactly(APPLY_ROUTE);
    }

    @ParameterizedTest
    @ValueSource(strings = {"ClusterBootstrapConfigParser.parse(toml)",
                            "ClusterBootstrapConfigParser\n    .parse(toml)",
                            "text.flatMap(ClusterBootstrapConfigParser::parse)",
                            "import static org.pragmatica.aether.config.cluster.ClusterBootstrapConfigParser.parse;",
                            "import static org.pragmatica.aether.config.cluster.ClusterBootstrapConfigParser.*;"})
    void plainParse_isSeen(String source) {
        assertThat(callsPlainParse(source)).isTrue();
    }

    @ParameterizedTest
    @ValueSource(strings = {"ClusterBootstrapConfigParser.parseStored(toml)",
                            "ClusterBootstrapConfigParser.parseSubmitted(toml)",
                            "text.flatMap(ClusterBootstrapConfigParser::parseStored)",
                            "import org.pragmatica.aether.config.cluster.ClusterBootstrapConfigParser;"})
    void otherUses_areNotSeen(String source) {
        assertThat(callsPlainParse(source)).isFalse();
    }

    private static boolean callsPlainParse(String source) {
        return PLAIN_PARSE.matcher(source).find();
    }

    private static List<String> mainSources(Path root) {
        try {
            return SourceWalk.files(root)
                             .stream()
                             .map(file -> root.relativize(file).toString().replace('\\', '/'))
                             .filter(StoredConfigParseCallTest::isMainSource)
                             .toList();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static boolean isMainSource(String path) {
        return !path.startsWith(".") && !path.contains("/.") && path.contains("/src/main/java/") && path.endsWith(".java");
    }

    private static String read(Path file) {
        try {
            return Files.readString(file);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static Path repositoryRoot() {
        return Stream.iterate(Path.of("").toAbsolutePath(),
                              Objects::nonNull,
                              Path::getParent)
                     .filter(dir -> Files.isDirectory(dir.resolve("integrations/config/toml")) && Files.isDirectory(dir.resolve("aether")))
                     .findFirst()
                     .orElseThrow(() -> new AssertionError("repository root not found above the working directory"));
    }
}
