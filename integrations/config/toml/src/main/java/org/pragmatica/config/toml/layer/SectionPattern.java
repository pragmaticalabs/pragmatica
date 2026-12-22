// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.config.toml.layer;

import java.util.Arrays;
import java.util.Iterator;
import java.util.List;
import java.util.stream.IntStream;

import org.pragmatica.lang.Option;

import static org.pragmatica.lang.Option.none;
import static org.pragmatica.lang.Option.some;


/// Section name patterns: dot-separated segments where `*` matches exactly one non-empty segment and `**`, as
/// the last segment, matches one or more of them. `storage.*` matches `storage.main` but neither `storage` nor
/// `storage.a.b`; `endpoints.**` matches `endpoints.db` and `endpoints.db.replica` but not `endpoints`.
sealed interface SectionPattern {
    String WILDCARD = "*";
    String REST = "**";

    record unused() implements SectionPattern {}

    /// The names the wildcards bound to, in order, when `name` matches `pattern`.
    static Option<List<String>> bindings(String pattern, String name) {
        var patternSegments = pattern.split("\\.", -1);
        var nameSegments = name.split("\\.", -1);

        return matches(patternSegments, nameSegments)
               ? some(IntStream.range(0, patternSegments.length)
                               .filter(i -> isWildcard(patternSegments[i]))
                               .mapToObj(i -> boundName(patternSegments[i], nameSegments, i))
                               .toList())
               : none();
    }

    /// The concrete section name for `pattern` with its wildcards filled by `names`, when the counts agree.
    static Option<String> fill(String pattern, List<String> names) {
        var segments = pattern.split("\\.", -1);
        var iterator = names.iterator();

        return wildcards(pattern) == names.size()
               ? some(String.join(".",
                                  Arrays.stream(segments).map(segment -> bound(segment, iterator)).toList()))
               : none();
    }

    /// How many names an instance of `pattern` takes.
    static int wildcards(String pattern) {
        return (int) Arrays.stream(pattern.split("\\.", -1))
                           .filter(SectionPattern::isWildcard)
                           .count();
    }

    static boolean isWildcard(String segment) {
        return WILDCARD.equals(segment) || REST.equals(segment);
    }

    private static boolean matches(String[] patternSegments, String[] nameSegments) {
        var last = patternSegments.length - 1;

        return lengthFits(patternSegments, nameSegments) && IntStream.range(0, nameSegments.length).allMatch(i -> segmentMatches(patternSegments[Math.min(i,
                                                                                                                                                          last)],
                                                                                                                                 nameSegments[i]));
    }

    private static boolean lengthFits(String[] patternSegments, String[] nameSegments) {
        return REST.equals(patternSegments[patternSegments.length - 1])
               ? nameSegments.length >= patternSegments.length
               : nameSegments.length == patternSegments.length;
    }

    /// The part of `name` the wildcard at `index` took: one segment, or all that is left for `**`.
    private static String boundName(String patternSegment, String[] nameSegments, int index) {
        return REST.equals(patternSegment)
               ? String.join(".", Arrays.copyOfRange(nameSegments, index, nameSegments.length))
               : nameSegments[index];
    }

    private static boolean segmentMatches(String patternSegment, String nameSegment) {
        return isWildcard(patternSegment)
               ? !nameSegment.isEmpty()
               : patternSegment.equals(nameSegment);
    }

    private static String bound(String segment, Iterator<String> names) {
        return isWildcard(segment)
               ? names.next()
               : segment;
    }
}
