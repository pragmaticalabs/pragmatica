// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.config;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.regex.MatchResult;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;


/// #4032 — reader -> table gate. A raw `TomlDocument` read of a key missing from the registry reads empty, silently,
/// because the loader refuses such a key on input. This test counts the raw reads in every `src/main/java` file of the
/// repository and compares them with `raw-toml-reads.txt`. More reads than listed fails, and so does fewer, so the list
/// only shrinks. The fix for a new read is a `ConfigKey` obtained from `ConfigLayer.open`, not a new entry.
///
/// A read is a call by name and argument count, on any receiver: `getString`, `getInt`, `getLong`, `getDouble`,
/// `getBoolean`, `getStringList`, `hasKey`, `getInlineTableArray` with two arguments, `getParsed` with four,
/// `getSection` and `getTableArray` with one. In a file that names `TomlDocument` or `TomlParser`, `sections()`,
/// `tableArrays()` and method references to the names above count too. The parser and registry module is not scanned.
///
/// Not seen (this is a source scan, it resolves no types):
/// - a method reference, `sections()` or `tableArrays()` in a file that names neither type (a document held in `var`);
/// - a read through the maps once taken: `getSection(..)` counts once however many keys are then looked up in it, and a
///   section map passed to another method is not followed;
/// - a record pattern that takes the maps out of a document, or a reflective call;
/// - `keys`, `hasSection`, `hasTableArray` and `sectionNames`, which answer about names and read no value;
/// - a raw read added inside `integrations/config/toml` itself;
/// - sources that are not `.java` files under `src/main/java`.
///
/// Because it matches names, an unrelated method of the same name and argument count is counted as well; it is listed
/// with that as its reason.
class RawTomlReadTest {
    private static final String LIST = "raw-toml-reads.txt";
    private static final String REGISTRY_AND_PARSER = "integrations/config/toml/";
    private static final String SOURCE_ROOT = "/src/main/java/";

    private static final Map<String, Integer> ARITY = Map.ofEntries(Map.entry("getString", 2),
                                                                    Map.entry("getInt", 2),
                                                                    Map.entry("getLong", 2),
                                                                    Map.entry("getDouble", 2),
                                                                    Map.entry("getBoolean", 2),
                                                                    Map.entry("getStringList", 2),
                                                                    Map.entry("hasKey", 2),
                                                                    Map.entry("getInlineTableArray", 2),
                                                                    Map.entry("getParsed", 4),
                                                                    Map.entry("getSection", 1),
                                                                    Map.entry("getTableArray", 1));

    private static final String NAMES = String.join("|", ARITY.keySet());
    private static final Pattern CALL = Pattern.compile("\\.\\s*(" + NAMES + ")\\s*\\(");
    private static final Pattern WHOLE_DOCUMENT = Pattern.compile("\\.\\s*(sections|tableArrays)\\s*\\(\\s*\\)");
    private static final Pattern REFERENCE = Pattern.compile("::\\s*(" + NAMES + "|sections|tableArrays)\\b");
    private static final Pattern NAMES_A_DOCUMENT = Pattern.compile("\\bToml(Document|Parser)\\b");

    /// Text blocks, string and char literals, and comments: none of them is code.
    private static final Pattern NOT_CODE = Pattern.compile("\"\"\"(?:[^\\\\\"]++|\\\\[\\s\\S]|\"(?!\"\"))*+\"\"\"|\"(?:[^\"\\\\\n]++|\\\\.)*+\""
                                                           + "|'(?:[^'\\\\\n]++|\\\\.)*+'|//[^\n]*+|/\\*(?s:.*?)\\*/");

    @Test
    void mainSources_rawReads_matchTheList() {
        var violations = violations(listed(), actual(repositoryRoot()));

        assertThat(violations).as("raw TOML reads differ from %s; read through a ConfigKey from ConfigLayer.open, "
                                 + "and lower or remove the entry of a file that reads less",
                                  LIST)
                  .isEmpty();
    }

    @Test
    void violations_moreReadsThanListed_reported() {
        assertThat(violations(Map.of("A.java", 2), Map.of("A.java", 3))).containsExactly("A.java: listed 2, found 3");
    }

    @Test
    void violations_fewerReadsThanListed_reported() {
        assertThat(violations(Map.of("A.java", 2), Map.of("A.java", 1))).containsExactly("A.java: listed 2, found 1");
    }

    @Test
    void violations_unlistedFileAndStaleEntry_reported() {
        assertThat(violations(Map.of("Gone.java", 1), Map.of("New.java", 1))).containsExactly("Gone.java: listed 1, found 0",
                                                                                              "New.java: listed 0, found 1");
    }

    @Test
    void violations_equalCounts_empty() {
        assertThat(violations(Map.of("A.java", 2), Map.of("A.java", 2))).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"doc.getString(\"node\", \"typo_key\")", "doc.getInt(section, key(a, b))", "load().getLong(\"a\", \"b\")", "doc.getDouble(\"a\",\n \"b\")", "doc\n .getBoolean(\"a\", \"b\")", "doc.getStringList(\"a\", \"b\")", "doc.hasKey(\"a\", \"b\")", "doc.getInlineTableArray(\"a\", \"b\")", "doc.getParsed(\"a\", \"b\", \"duration\", Durations::parse)", "doc.getSection(\"a\")", "doc.getTableArray(\"a\")", "TomlDocument d; d.sections()", "TomlDocument d; d.tableArrays()", "read(TomlDocument::getString)"})
    void countReads_rawReadForm_countsOne(String source) {
        assertThat(countReads(source)).isOne();
    }

    @ParameterizedTest
    @ValueSource(strings = {"// doc.getString(\"a\", \"b\")", "/* doc.getString(\"a\", \"b\") */", "/// TomlDocument doc.getSection(\"a\")", "var s = \"doc.getString(a, b)\";", "var s = \"\"\"\n doc.getString(\"a\", \"b\")\n \"\"\";", "resultSet.getString(\"column\")", "registration.sections()", "buffer::getLong", "doc.keys(\"a\")"})
    void countReads_notARawRead_countsNone(String source) {
        assertThat(countReads(source)).isZero();
    }

    private static List<String> violations(Map<String, Integer> listed, Map<String, Integer> actual) {
        var files = new TreeSet<>(listed.keySet());

        files.addAll(actual.keySet());

        return files.stream()
                    .filter(file -> !Objects.equals(listed.getOrDefault(file, 0),
                                                    actual.getOrDefault(file, 0)))
                    .map(file -> file
                                + ": listed " + listed.getOrDefault(file, 0)
                                + ", found " + actual.getOrDefault(file, 0))
                    .toList();
    }

    private static int countReads(String source) {
        var code = NOT_CODE.matcher(source).replaceAll(match -> isLiteral(match)
                                                                ? "\"\""
                                                                : " ");
        var calls = CALL.matcher(code)
                        .results()
                        .filter(call -> argumentCount(code,
                                                      call.end()) == ARITY.get(call.group(1)))
                        .count();

        return (int)(calls + countDocumentForms(code));
    }

    private static boolean isLiteral(MatchResult match) {
        return ! match.group()
                      .startsWith("/");
    }

    private static long countDocumentForms(String code) {
        return NAMES_A_DOCUMENT.matcher(code).find()
               ? WHOLE_DOCUMENT.matcher(code)
                               .results()
                               .count() + REFERENCE.matcher(code)
                                                   .results()
                                                   .count()
               : 0;
    }

    /// Number of top-level arguments of the call whose opening parenthesis ends at `from`.
    private static int argumentCount(String code, int from) {
        var depth = 1;
        var commas = 0;
        var empty = true;

        for (var i = from; i < code.length() && depth > 0; i++) {
            var next = code.charAt(i);

            depth += "([{".indexOf(next) >= 0
                     ? 1
                     : ")]}".indexOf(next) >= 0
                       ? -1
                       : 0;
            commas += next == ',' && depth == 1
                      ? 1
                      : 0;
            empty &= depth == 0 || Character.isWhitespace(next);
        }

        return empty
               ? 0
               : commas + 1;
    }

    /// One entry per line: `path | number of raw reads | reason`. A repeated path or a missing reason fails.
    private static Map<String, Integer> listed() {
        return listLines().filter(line -> !line.isBlank() && !line.startsWith("#"))
                        .map(RawTomlReadTest::entry)
                        .collect(Collectors.toMap(fields -> fields[0],
                                                  fields -> Integer.parseInt(fields[1])));
    }

    private static String[] entry(String line) {
        var fields = line.split("\\s*\\|\\s*", 3);

        assertThat(fields).as("entry 'path | reads | reason': %s", line).hasSize(3);
        assertThat(fields[2]).as("reason of %s", fields[0]).isNotBlank();

        return fields;
    }

    private static Stream<String> listLines() {
        try (var stream = RawTomlReadTest.class.getResourceAsStream("/" + LIST)) {
            return new String(Objects.requireNonNull(stream, LIST).readAllBytes()).lines();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static Path repositoryRoot() {
        return Stream.iterate(Path.of("").toAbsolutePath(),
                              Objects::nonNull,
                              Path::getParent)
                     .filter(dir -> Files.isDirectory(dir.resolve(REGISTRY_AND_PARSER)) && Files.isDirectory(dir.resolve("aether")))
                     .findFirst()
                     .orElseThrow(() -> new AssertionError("repository root not found above the working directory"));
    }

    private static Map<String, Integer> actual(Path root) {
        var counts = new TreeMap<String, Integer>();

        for (var file : mainSources(root)) {
            var path = root.relativize(file).toString().replace('\\', '/');
            var reads = path.startsWith(REGISTRY_AND_PARSER)
                        ? 0
                        : countReads(read(file));

            if (reads > 0) {
                counts.put(path, reads);
            }
        }

        return counts;
    }

    private static String read(Path file) {
        try {
            return Files.readString(file);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /// Every `.java` file under a `src/main/java` of the checkout; build output and dot-directories are skipped.
    private static List<Path> mainSources(Path root) {
        var sources = new ArrayList<Path>();
        var visitor = new SimpleFileVisitor<Path>() {
            @Override
            public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attributes) {
                var name = dir.equals(root)
                           ? ""
                           : dir.getFileName().toString();

                return name.equals("target") || name.startsWith(".")
                       ? FileVisitResult.SKIP_SUBTREE
                       : FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attributes) {
                var path = file.toString().replace('\\', '/');

                if (path.contains(SOURCE_ROOT) && path.endsWith(".java")) {
                    sources.add(file);
                }

                return FileVisitResult.CONTINUE;
            }
        };

        try {
            Files.walkFileTree(root, visitor);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }

        return sources;
    }
}
