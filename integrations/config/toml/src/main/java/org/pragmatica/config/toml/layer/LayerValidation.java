// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.config.toml.layer;

import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import org.pragmatica.config.toml.PrintedKey;
import org.pragmatica.config.toml.TomlDocument;

import static org.pragmatica.config.toml.PrintedKey.printedKey;


/// The single refusal rule: walk the document once and report every key, section or table array the
/// layer does not accept as live. Findings are plain lines, returned sorted, so the failure lists ALL
/// offenders in one deterministic message.
sealed interface LayerValidation {
    record unused() implements LayerValidation {}

    static List<String> findings(ConfigLayer layer, TomlDocument document) {
        return Stream.of(sectionFindings(layer, document),
                         unknownSections(layer, document),
                         tableArrayFindings(layer, document),
                         unknownTableArrays(layer, document))
                     .flatMap(Function.identity())
                     .sorted()
                     .toList();
    }

    private static Stream<String> sectionFindings(ConfigLayer layer, TomlDocument document) {
        return document.sections()
                       .entrySet()
                       .stream()
                       .flatMap(section -> findingsOfSection(layer,
                                                             section.getKey(),
                                                             section.getValue()));
    }

    private static Stream<String> findingsOfSection(ConfigLayer layer, String section, Map<?, ?> values) {
        return layer.sectionRule(section)
                    .fold(Stream::empty,
                          rule -> findingsOfEntry("[" + printedKey(section) + "]",
                                                  values,
                                                  rule));
    }

    private static Stream<String> unknownSections(ConfigLayer layer, TomlDocument document) {
        var unregistered = document.sectionNames().stream().filter(layer::isUnregisteredSection).toList();

        return layer.admitsResourceBound()
               ? unregistered.stream()
                             .flatMap(section -> nearMissFinding(layer, section))
               : unknownNames("unknown section(s) ",
                              unregistered.stream().map(PrintedKey::printedKey));
    }

    private static Stream<String> nearMissFinding(ConfigLayer layer, String section) {
        return NearMiss.suggestion(layer, section).fold(Stream::empty,
                                                        registered -> Stream.of("[" + printedKey(section)
                                                                               + "]: did you mean [" + registered
                                                                               + "]" + acceptedUnderRoot(layer, section)));
    }

    /// The help a misplaced section needs besides the nearest name: every section the layer accepts under the same
    /// top-level name, sorted, so the operator sees the whole set to choose from.
    private static String acceptedUnderRoot(ConfigLayer layer, String section) {
        var root = rootOf(section);
        var accepted = layer.liveSectionNames()
                            .filter(name -> rootOf(name).equals(root))
                            .sorted()
                            .map(name -> "[" + name + "]")
                            .toList();

        return accepted.isEmpty()
               ? ""
               : " (accepted under [" + root + "]: " + String.join(", ", accepted) + ")";
    }

    private static String rootOf(String section) {
        var dot = section.indexOf('.');

        return dot < 0
               ? section
               : section.substring(0, dot);
    }

    private static Stream<String> tableArrayFindings(ConfigLayer layer, TomlDocument document) {
        return document.tableArrays()
                       .entrySet()
                       .stream()
                       .flatMap(array -> findingsOfArray(layer,
                                                         array.getKey(),
                                                         array.getValue()));
    }

    private static Stream<String> findingsOfArray(ConfigLayer layer, String arrayName, List<Map<String, Object>> rows) {
        return layer.tableArrayRule(arrayName)
                    .fold(Stream::empty,
                          rule -> findingsOfRows(arrayName, rows, rule));
    }

    private static Stream<String> unknownTableArrays(ConfigLayer layer, TomlDocument document) {
        return unknownNames("unknown table array(s) ",
                            document.tableArrayNames()
                                    .stream()
                                    .filter(layer::isUnregisteredTableArray)
                                    .map(PrintedKey::printedKey));
    }

    private static Stream<String> unknownNames(String prefix, Stream<String> names) {
        return unknownNames(prefix, names, "");
    }

    private static Stream<String> unknownNames(String prefix, Stream<String> names, String suffix) {
        var sorted = names.sorted().toList();

        return sorted.isEmpty()
               ? Stream.empty()
               : Stream.of(prefix + String.join(", ", sorted) + suffix);
    }

    private static Stream<String> findingsOfRows(String arrayName, List<Map<String, Object>> rows, Entry rule) {
        return rule instanceof Entry.LiveTable table
               ? IntStream.range(0,
                                 rows.size())
                          .boxed()
                          .flatMap(index -> findingsOfTable("[[" + printedKey(arrayName) + "]] row " + (index + 1),
                                                            rows.get(index),
                                                            table.keys()))
               : refusal("[[" + printedKey(arrayName) + "]]", rule);
    }

    private static Stream<String> findingsOfEntry(String label, Map<?, ?> values, Entry rule) {
        return switch (rule) {
            case Entry.LiveTable table -> findingsOfTable(label, values, table.keys());
            case Entry.RemovedExcept except -> findingsOfRetired(label, values, except);
            default -> refusal(label, rule);
        };
    }

    /// The keys with a rule of their own are judged by it; any other key, or an empty table, is refused as part
    /// of the removed whole.
    private static Stream<String> findingsOfRetired(String label, Map<?, ?> values, Entry.RemovedExcept except) {
        var removedAsWhole = values.isEmpty() || values.keySet()
                                                       .stream()
                                                       .anyMatch(key -> !except.keys()
                                                                               .containsKey(String.valueOf(key)));

        return Stream.concat(removedAsWhole
                             ? refusal(label,
                                       Entry.Removed.removed(except.note()))
                             : Stream.empty(),
                             keyRules(label, values, except.keys()));
    }

    private static Stream<String> findingsOfTable(String label, Map<?, ?> values, Map<String, Entry> keys) {
        return Stream.concat(unknownKeys(label, values, keys), keyRules(label, values, keys));
    }

    private static Stream<String> unknownKeys(String label, Map<?, ?> values, Map<String, Entry> keys) {
        return unknownNames(label + " unknown key(s) ",
                            values.keySet()
                                  .stream()
                                  .map(String::valueOf)
                                  .filter(key -> !keys.containsKey(key))
                                  .map(key -> printedKey(label, key)),
                            validKeysNote(keys));
    }

    /// The help a misspelled key needs: the keys the table does accept, sorted. Removed and moved keys are not
    /// listed, they are not valid. A table with no valid key at all says nothing.
    private static String validKeysNote(Map<String, Entry> keys) {
        var valid = keys.entrySet()
                        .stream()
                        .filter(entry -> isValid(entry.getValue()))
                        .map(Map.Entry::getKey)
                        .sorted()
                        .toList();

        return valid.isEmpty()
               ? ""
               : " (valid keys: " + String.join(", ", valid) + ")";
    }

    private static boolean isValid(Entry rule) {
        return switch (rule) {
            case Entry.Live _, Entry.LiveTable _, Entry.FreeMap _ -> true;
            case Entry.Removed _, Entry.RemovedExcept _, Entry.BelongsIn _ -> false;
        };
    }

    private static Stream<String> keyRules(String label, Map<?, ?> values, Map<String, Entry> keys) {
        return values.entrySet()
                     .stream()
                     .filter(value -> keys.containsKey(String.valueOf(value.getKey())))
                     .flatMap(value -> findingsOfKey(label,
                                                     String.valueOf(value.getKey()),
                                                     keys.get(String.valueOf(value.getKey())),
                                                     value.getValue()));
    }

    private static Stream<String> findingsOfKey(String label, String key, Entry rule, Object value) {
        return rule instanceof Entry.LiveTable table && value instanceof Map<?, ?> inline
               ? findingsOfTable(label + "." + key, inline, table.keys())
               : refusal(label + " " + key, rule);
    }

    private static Stream<String> refusal(String subject, Entry rule) {
        return switch (rule) {
            case Entry.Removed removed -> Stream.of(subject + ": removed in rc6: " + removed.note());
            case Entry.BelongsIn belongsIn -> Stream.of(subject + ": belongs in " + belongsIn.layer());
            case Entry.Live _, Entry.LiveTable _, Entry.FreeMap _, Entry.RemovedExcept _ -> Stream.empty();
        };
    }
}
