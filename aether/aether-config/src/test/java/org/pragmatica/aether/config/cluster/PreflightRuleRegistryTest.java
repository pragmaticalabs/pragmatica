// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.config.cluster;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/// #2107 — a `PF-<n>` id is defined once. [PreflightRule] is the one registry; this test fails when two entries share an
/// id, when a `PF-<n>` mentioned anywhere in main source is not registered, when the bootstrap spec's §12.1 table lists a
/// different set of ids than the registry, or when another spec defines a check under an id the registry already owns.
class PreflightRuleRegistryTest {
    private static final Pattern PF_ID = Pattern.compile("PF-\\d+");
    private static final Pattern TABLE_ROW = Pattern.compile("(?m)^\\|\\s*(PF-\\d+)\\s*\\|");
    private static final String BOOTSTRAP_SPEC = "aether/docs/specs/cluster-bootstrap-spec.md";
    private static final String FLOATING_IP_SPEC = "aether/docs/specs/floating-ip-load-balancing-spec.md";

    @Test
    void registry_idsAreWellFormedAndUnique() {
        var ids = registeredIds();

        assertThat(ids).as("every entry has a PF-<nn> id").allMatch(id -> id.matches("PF-\\d{2}"));
        assertThat(ids).as("no two entries share an id").doesNotHaveDuplicates();
    }

    @Test
    void prefix_isTheIdColonSpace() {
        assertThat(PreflightRule.SSH_HOSTS_REQUIRED.prefix()).isEqualTo("PF-10: ");
    }

    @Test
    void everyPfIdMentionedInMainSource_isRegistered() {
        var registered = Set.copyOf(registeredIds());
        var unregistered = new ArrayList<String>();

        mainSources().forEach(source -> PF_ID.matcher(read(source))
                                             .results()
                                             .map(match -> match.group())
                                             .filter(id -> !registered.contains(id))
                                             .forEach(id -> unregistered.add(id + " in " + RepoPaths.repoRoot().relativize(source))));

        assertThat(unregistered).as("PF ids in main source that PreflightRule does not register").isEmpty();
    }

    @Test
    void bootstrapSpecTable_listsExactlyTheRegisteredIds_eachOnce() {
        var rows = tableIds(BOOTSTRAP_SPEC);

        assertThat(rows).as("§12.1 defines each PF id once").doesNotHaveDuplicates();
        assertThat(new TreeSet<>(rows)).as("§12.1 table ids == PreflightRule ids").isEqualTo(new TreeSet<>(registeredIds()));
    }

    @Test
    void floatingIpSpec_definesNoIdTheRegistryOwns() {
        var registered = Set.copyOf(registeredIds());
        var clashes = tableIds(FLOATING_IP_SPEC).stream().filter(registered::contains).toList();

        assertThat(clashes).as("floating-ip spec table rows reusing a registered id").isEmpty();
    }

    private static List<String> registeredIds() {
        return Arrays.stream(PreflightRule.values()).map(PreflightRule::id).collect(Collectors.toList());
    }

    private static List<String> tableIds(String spec) {
        return TABLE_ROW.matcher(RepoPaths.read(spec)).results().map(match -> match.group(1)).toList();
    }

    private static String read(Path file) {
        try {
            return Files.readString(file);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /// Every `src/main/java` source file under `aether/` (the modules that mention PF ids), build output excluded.
    private static List<Path> mainSources() {
        var found = new ArrayList<Path>();

        try {
            Files.walkFileTree(RepoPaths.repoFile("aether"), new SimpleFileVisitor<>() {
                @Override
                public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
                    return dir.getFileName().toString().equals("target") ? FileVisitResult.SKIP_SUBTREE : FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                    if (file.toString().endsWith(".java") && file.toString().contains("/src/main/java/")) {
                        found.add(file);
                    }

                    return FileVisitResult.CONTINUE;
                }
            });
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }

        return found;
    }
}
