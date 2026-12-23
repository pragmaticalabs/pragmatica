// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.config;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.regex.Pattern;

import org.pragmatica.lang.Cause;
import org.pragmatica.testlogging.SourceWalk;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;


/// #3922 -- a section that a reader in the repository binds from the node TOML loads with the keys that reader reads,
/// and an unknown key in a section the node layer registers is still refused.
class NodeLayerResourceSectionTest {
    private static final Path REPOSITORY_ROOT = Path.of("..", "..");
    private static final Pattern LITERAL = Pattern.compile("\"[^\"\\\\]*+(?:\\\\.[^\"\\\\]*+)*+\"|'(?:\\\\.[^']*+|[^'\\\\])'");
    private static final Pattern ANNOTATION_OPENING = Pattern.compile("@ResourceQualifier\\(");

    @Test
    void everyResourceQualifierSection_loadsWithTheKeysOfItsConfigType() throws IOException {
        var report = ResourceQualifierScan.report(REPOSITORY_ROOT);

        assertThat(report.annotations()).as("annotations matched by the scan").isEqualTo(writtenAnnotations());
        assertThat(report.sectionRoots()).as("source roots binding a section")
                                         .contains("aether", "examples", "jbct", "terra");

        var refused = report.qualifiers()
                            .stream()
                            .map(qualifier -> refusal(qualifier.document()))
                            .filter(refusal -> !refusal.isEmpty())
                            .distinct()
                            .toList();

        assertThat(refused).as("refused resource sections").isEmpty();
    }

    @Test
    void storageSection_withMisspelledKey_isRefused() {
        assertThat(refusal("[storage]\nchunk_size_byte = 1024\n")).contains("[storage] unknown key(s) chunk_size_byte");
    }

    @Test
    void storageSection_withNodeOnlyOrForeignKey_isRefused() {
        assertThat(refusal("[storage]\ndisk_path = \"/tmp/a\"\n")).contains("[storage] unknown key(s) disk_path");
        assertThat(refusal("[storage]\nhost = \"h\"\n")).contains("[storage] unknown key(s) host");
    }

    @Test
    void dottedEndpointName_isReadAsOneEndpoint() {
        var document = """
                [endpoints.db.replica]
                host = "replica.internal"
                port = 5433
                username = "u"
                password = "p"
                """;

        assertThat(refusal(document)).isEmpty();
        ConfigLoader.loadFromString(document)
                    .onSuccess(config -> assertThat(config.endpoints()).containsKey("db.replica"));
    }

    @Test
    void dottedEndpointName_withMistypedKey_isRefused() {
        assertThat(refusal("[endpoints.db.replica]\nhots = \"h\"\n")).contains("[endpoints.db.replica] unknown key(s) hots");
    }

    /// The annotations written in the main sources, counted line by line with a walk of its own, so that a scan reading
    /// only part of the sources disagrees with it.
    private static long writtenAnnotations() throws IOException {
        var count = 0L;

        for (var file : SourceWalk.files(REPOSITORY_ROOT)) {
            var path = file.toString().replace('\\', '/');

            if (path.contains("/src/main/java/") && path.endsWith(".java")) {
                count += Files.readAllLines(file)
                              .stream()
                              .mapToLong(NodeLayerResourceSectionTest::annotationsIn)
                              .sum();
            }
        }

        return count;
    }

    private static long annotationsIn(String line) {
        var code = line.strip();

        if (code.startsWith("//") || code.startsWith("*") || code.startsWith("/*")) {
            return 0;
        }

        var bare = LITERAL.matcher(code)
                          .replaceAll("\"\"")
                          .replaceFirst("//.*", "");

        return ANNOTATION_OPENING.matcher(bare)
                                 .results()
                                 .count();
    }

    private static String refusal(String toml) {
        return ConfigLoader.loadFromString(toml)
                           .fold(Cause::message, _ -> "");
    }
}
