// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment;

import org.junit.jupiter.api.Test;
import org.pragmatica.testlogging.SourceWalk;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/// A source scan (comments and string literals stripped first) of the direct consensus writes that reflection cannot see: every
/// `cluster.apply` and `cluster::apply` of `SchemaOrchestratorService` and of the deployment engine is on a list, by method; the engine
/// builds no `HierarchyStateWriter` and never applies to its store itself.
class ConsensusWriteScanTest {
    private static final Path MAIN = Path.of("src/main/java/org/pragmatica/aether/deployment");
    private static final Path SCHEMA_ORCHESTRATOR = MAIN.resolve("schema/SchemaOrchestratorService.java");
    private static final List<Path> ENGINE = List.of(MAIN.resolve("cluster/fsm2"), MAIN.resolve("node"), MAIN.resolve("wiring"));

    private static final Pattern HIERARCHY_WRITER = Pattern.compile("\\bHierarchyStateWriter\\b");
    private static final Pattern STORE_APPLY = Pattern.compile("(?i:kvStore|store)\\s*(?:\\(\\s*\\))?\\s*\\.\\s*(?:process|processCommitted|applyCommitted)\\s*\\(");
    /// The node itself, an accessor of it or a supplier of it, with or without a type witness.
    private static final Pattern CLUSTER_APPLY = Pattern.compile("\\bcluster\\s*(?:\\(\\s*\\)\\s*)?(?:\\.\\s*get\\s*\\(\\s*\\)\\s*)?"
                                                                 + "(?:\\.\\s*(?:<[^>\\n]+>\\s*)?apply\\s*\\(|::\\s*apply\\b)");
    /// A member declaration on one line: modifiers, a type and a name followed by its parameter list and body.
    private static final Pattern METHOD_DECLARATION = Pattern.compile("(?m)^[ \\t]*(?:(?:public|private|protected|static|final|default|synchronized)[ \\t]+)*"
                                                                      + "(?:<[^>\\n]+>[ \\t]+)?(?!(?:return|new|else|throw)\\b)[\\w.<>\\[\\],?]+(?:[ \\t]+[\\w.<>\\[\\],?]+)*[ \\t]+"
                                                                      + "(?!(?:if|for|while|switch|catch|synchronized)\\b)(\\w+)[ \\t]*\\([^;{]*\\)[ \\t]*(?:throws[^{;]*)?\\{");
    private static final Map<String, Integer> SCHEMA_APPLIES = Map.of("writeRecord", 1,
                                                                      "acquireLock", 1,
                                                                      "renewalPut", 1,
                                                                      "putLock", 1);
    private static final Map<String, Integer> ENGINE_APPLIES = Map.of("Submitter.submitBatch", 1,
                                                                      "Submitter.applied", 1,
                                                                      "SliceRuntimeAdapter.submitReleases", 1);

    @Test
    void schemaOrchestratorApplies_areExactlyTheAllowlist() {
        assertThat(appliesByMethod(stripped(SCHEMA_ORCHESTRATOR))).isEqualTo(SCHEMA_APPLIES);
    }

    @Test
    void deploymentEngineApplies_areExactlyTheAllowlist() {
        var applies = new TreeMap<String, Integer>();

        engineFiles().forEach(file -> appliesByMethod(stripped(file)).forEach((method, count) -> applies.put(typeName(file) + "." + method, count)));

        assertThat(applies).isEqualTo(ENGINE_APPLIES);
    }

    @Test
    void deploymentEngine_buildsNoHierarchyStateWriter_andNeverAppliesToItsStore() {
        assertThat(engineFiles()).as("control: the scan covers every package").hasSizeGreaterThan(50);
        assertThat(engineFiles()).filteredOn(file -> HIERARCHY_WRITER.matcher(stripped(file)).find()).isEmpty();
        assertThat(engineFiles()).filteredOn(file -> STORE_APPLY.matcher(stripped(file)).find()).isEmpty();
    }

    @Test
    void patterns_matchEveryShapeOfADirectWrite() {
        assertThat(appliesByMethod(sneak("cluster.apply(List.of())"))).as("plain").isEqualTo(Map.of("sneak", 1));
        assertThat(appliesByMethod(sneak("write(cluster::apply)"))).as("method reference").isEqualTo(Map.of("sneak", 1));
        assertThat(appliesByMethod(sneak("cluster.<Object> apply(commands)"))).as("typed").isEqualTo(Map.of("sneak", 1));
        assertThat(appliesByMethod(sneak("cluster.get()\n   .<Object> apply(commands)"))).as("supplier, multi-line").isEqualTo(Map.of("sneak", 1));
        assertThat(appliesByMethod(sneak("ctx.cluster().apply(commands)"))).as("accessor").isEqualTo(Map.of("sneak", 1));
        assertThat(HIERARCHY_WRITER.matcher(strip("var w = new HierarchyStateWriter(a, b, c);")).find()).isTrue();
        assertThat(STORE_APPLY.matcher(strip("ctx.kvStore().process(batch);")).find()).isTrue();
        assertThat(STORE_APPLY.matcher(strip("store.applyCommitted(batch, slot);")).find()).isTrue();
    }

    @Test
    void patterns_ignoreCommentsAndStrings() {
        assertThat(appliesByMethod(strip("/// the same `cluster.apply(x)` batch\n"))).as("doc comment").isEmpty();
        assertThat(appliesByMethod(strip("log.info(\"cluster.apply(x)\"); /* cluster.apply(x) */ // cluster.apply(x)"))).as("string, block and line").isEmpty();
        assertThat(appliesByMethod(strip("String s = \"\"\"\n    cluster.apply(x)\n    \"\"\";"))).as("text block").isEmpty();
    }

    private static String sneak(String expression) {
        return strip("    private Promise<Unit> sneak(String name) {\n        return " + expression + ";\n    }\n");
    }

    private static String typeName(Path file) {
        return file.getFileName().toString().replace(".java", "");
    }

    private static List<Path> engineFiles() {
        return ENGINE.stream().flatMap(ConsensusWriteScanTest::javaFiles).toList();
    }

    private static Stream<Path> javaFiles(Path root) {
        try {
            return SourceWalk.files(root).stream().filter(file -> file.toString().endsWith(".java"));
        } catch (IOException e) {
            throw new AssertionError("cannot list " + root.toAbsolutePath(), e);
        }
    }

    private static Map<String, Integer> appliesByMethod(String source) {
        var declarations = new ArrayList<Integer>();
        var names = new ArrayList<String>();
        var declaration = METHOD_DECLARATION.matcher(source);

        while (declaration.find()) {
            declarations.add(declaration.start());
            names.add(declaration.group(1));
        }
        var counts = new LinkedHashMap<String, Integer>();
        var apply = CLUSTER_APPLY.matcher(source);

        while (apply.find()) {
            counts.merge(enclosingMethod(declarations, names, apply.start()), 1, Integer::sum);
        }
        return counts;
    }

    private static String enclosingMethod(List<Integer> declarations, List<String> names, int position) {
        var name = "<outside any method>";

        for (var i = 0; i < declarations.size() && declarations.get(i) < position; i++) {
            name = names.get(i);
        }
        return name;
    }

    private static String stripped(Path file) {
        try {
            return strip(Files.readString(file));
        } catch (IOException e) {
            throw new AssertionError("cannot read " + file.toAbsolutePath(), e);
        }
    }

    /// Blanks comments, string literals, text blocks and char literals, keeping newlines so positions keep their lines.
    static String strip(String source) {
        var out = new StringBuilder(source.length());
        var i = 0;

        while (i < source.length()) {
            if (source.startsWith("//", i)) {
                i = blankUntil(source, out, i, source.indexOf('\n', i), 0);
            } else if (source.startsWith("/*", i)) {
                i = blankUntil(source, out, i, source.indexOf("*/", i + 2), 2);
            } else if (source.startsWith("\"\"\"", i)) {
                i = blankUntil(source, out, i, source.indexOf("\"\"\"", i + 3), 3);
            } else if (source.charAt(i) == '"' || source.charAt(i) == '\'') {
                i = blankUntil(source, out, i, literalEnd(source, i), 1);
            } else {
                out.append(source.charAt(i++));
            }
        }
        return out.toString();
    }

    private static int literalEnd(String source, int open) {
        var quote = source.charAt(open);

        for (var i = open + 1; i < source.length(); i++) {
            if (source.charAt(i) == '\\') {
                i++;
            } else if (source.charAt(i) == quote) {
                return i;
            }
        }
        return source.length();
    }

    private static int blankUntil(String source, StringBuilder out, int from, int found, int closerLength) {
        var end = found < 0 ? source.length() : Math.min(source.length(), found + closerLength);

        for (var i = from; i < end; i++) {
            out.append(source.charAt(i) == '\n' ? '\n' : ' ');
        }
        return end;
    }
}
