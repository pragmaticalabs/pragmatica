// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.config.toml;

import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import org.pragmatica.config.toml.TomlDocument.Read;
import org.pragmatica.config.toml.TomlDocument.Unread;
import org.pragmatica.lang.Option;

import static org.pragmatica.config.toml.PrintedKey.printedKey;


/// The difference between what a document holds and what was asked of it ([TomlDocument#unreadNames]).
sealed interface UnreadNames {
    record unused() implements UnreadNames {}

    static String path(String section, String key) {
        return section.isEmpty()
               ? key
               : section + "." + key;
    }

    static List<Unread> unreadNames(TomlDocument document, Set<Read> reads) {
        return Stream.concat(document.sectionNames()
                                     .stream()
                                     .sorted()
                                     .flatMap(section -> inSection(document, section, reads)),
                             document.tableArrayNames()
                                     .stream()
                                     .sorted()
                                     .flatMap(name -> inArray(document.tableArrays().get(name),
                                                              name,
                                                              reads)))
                     .toList();
    }

    /// A section nothing asked about is reported once, as a whole, unless it only heads a table that was asked about;
    /// otherwise each of its keys is judged.
    private static Stream<Unread> inSection(TomlDocument document, String section, Set<Read> reads) {
        if (!section.isEmpty() && !tables(reads, Read.SECTION).contains(section) && !headsReadTable(document,
                                                                                                    section,
                                                                                                    reads)) {
            return Stream.of(unread(section, "[" + printedKey(section) + "]", nearestTable(section, reads)));
        }

        return document.keys(section)
                       .stream()
                       .sorted()
                       .flatMap(key -> inKey(document, section, key, reads));
    }

    /// A header without keys of its own, written above a table or table array that was asked about.
    private static boolean headsReadTable(TomlDocument document, String section, Set<Read> reads) {
        var asked = allTables(reads);

        return document.keys(section)
                       .isEmpty()
               && Stream.concat(document.sectionNames().stream(),
                                document.tableArrayNames().stream())
                        .anyMatch(name -> name.startsWith(section + ".") && asked.contains(name));
    }

    /// A read key is judged further only when it was read as a list of inline tables.
    private static Stream<Unread> inKey(TomlDocument document, String section, String key, Set<Read> reads) {
        if (!reads.contains(new Read(section, Read.SECTION, key))) {
            return Stream.of(unread(section, keyName(section, key), nearestKey(section, key, reads)));
        }

        var name = path(section, key);

        return document.sections()
                       .get(section)
                       .get(key) instanceof List<?> tables && reads.stream()
                                                                   .anyMatch(read -> read.index() >= 0 && read.table()
                                                                                                              .equals(name))
               ? inTables(tables, name, reads)
               : Stream.empty();
    }

    private static Stream<Unread> inArray(List<Map<String, Object>> tables, String name, Set<Read> reads) {
        return reads.contains(new Read(name, Read.ARRAY, ""))
               ? inTables(tables, name, reads)
               : Stream.of(unread(name, "[[" + printedKey(name) + "]]", nearestTable(name, reads)));
    }

    private static Stream<Unread> inTables(List<?> tables, String name, Set<Read> reads) {
        return IntStream.range(0,
                               tables.size())
                        .boxed()
                        .flatMap(index -> ((Map<?, ?>) tables.get(index)).keySet()
                                                                         .stream()
                                                                         .map(String::valueOf)
                                                                         .filter(key -> !reads.contains(new Read(name,
                                                                                                                 index,
                                                                                                                 key)))
                                                                         .sorted()
                                                                         .map(key -> inTable(name, index, key, reads)));
    }

    private static Unread inTable(String name, int index, String key, Set<Read> reads) {
        var prefix = "[[" + printedKey(name) + "]][" + index + "] ";

        return unread(name,
                      prefix + quotedKey(name, key),
                      closest(key, keysAsked(reads, name)).map(nearest -> prefix + printedKey(name, nearest)));
    }

    private static Unread unread(String table, String name, Option<String> nearest) {
        return new Unread(table, name, nearest);
    }

    private static String keyName(String section, String key) {
        return section.isEmpty()
               ? quotedKey(section, key)
               : "[" + printedKey(section) + "] " + quotedKey(section, key);
    }

    private static String quotedKey(String section, String key) {
        var printed = printedKey(section, key);

        return printed.equals(key)
               ? quoted(key)
               : printed;
    }

    private static String quoted(String key) {
        return key.matches("[A-Za-z0-9_-]+")
               ? key
               : "\"" + key + "\"";
    }

    /// In order: a table of that very name, the key a quoted dotted key spells, a near key of the same section.
    private static Option<String> nearestKey(String section, String key, Set<Read> reads) {
        var path = path(section, key);
        var dot = key.lastIndexOf('.');

        if (allTables(reads).contains(path)) {
            return Option.some("[" + printedKey(path) + "]");
        }

        if (dot > 0 && reads.contains(new Read(key.substring(0, dot), Read.SECTION, key.substring(dot + 1)))) {
            return Option.some(keyName(key.substring(0, dot), key.substring(dot + 1)));
        }

        return closest(key, keysAsked(reads, section)).map(nearest -> keyName(section, nearest));
    }

    private static Option<String> nearestTable(String name, Set<Read> reads) {
        return closest(name, allTables(reads)).map(nearest -> tables(reads, Read.ARRAY).contains(nearest)
                                                              ? "[[" + printedKey(nearest) + "]]"
                                                              : "[" + printedKey(nearest) + "]");
    }

    private static Set<String> tables(Set<Read> reads, int kind) {
        return reads.stream()
                    .filter(read -> read.index() == kind)
                    .map(Read::table)
                    .collect(Collectors.toSet());
    }

    private static Set<String> allTables(Set<Read> reads) {
        return Stream.concat(tables(reads, Read.SECTION).stream(),
                             tables(reads, Read.ARRAY).stream())
                     .filter(table -> !table.isEmpty())
                     .collect(Collectors.toSet());
    }

    private static Set<String> keysAsked(Set<Read> reads, String table) {
        return reads.stream()
                    .filter(read -> read.table()
                                        .equals(table) && !read.key()
                                                               .isEmpty())
                    .map(Read::key)
                    .collect(Collectors.toSet());
    }

    /// The nearest candidate within one edit of a name of four letters or fewer, two of a longer one.
    private static Option<String> closest(String name, Set<String> candidates) {
        return Option.from(candidates.stream()
                                     .filter(candidate -> EditDistance.between(name, candidate) <= (Math.min(name.length(),
                                                                                                             candidate.length()) <= 4
                                                                                                    ? 1
                                                                                                    : 2))
                                     .min(Comparator.comparingInt((String candidate) -> EditDistance.between(name,
                                                                                                             candidate)).thenComparing(Comparator.naturalOrder())));
    }
}
