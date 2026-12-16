// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.config.toml.layer;

import java.util.Arrays;
import java.util.Comparator;
import java.util.stream.IntStream;

import org.pragmatica.lang.Option;


/// The guard of resource-bound admission: whether an unregistered section name is most likely a mistyped
/// registered one. A name is a near-miss of a registered section name when it has the same dotted depth
/// and some segment is within [#MAX_DISTANCE] edits of (but not equal to) the registered segment, or when
/// its first dotted segment equals the registered name's first segment (so `[timeouts.bogus]` and
/// `[cluster.foo]` refuse while `[click-events]` and `[database.pool_config]` are admitted). Wildcard
/// segments of a registered pattern never count as a typo. The threshold is a marked guess, one constant.
sealed interface NearMiss {
    /// The largest edit distance at which a differing segment is taken for a typo.
    int MAX_DISTANCE = 2;

    record unused() implements NearMiss {}

    /// The registered section name `section` is closest to, when it is a near-miss of any.
    static Option<String> suggestion(ConfigLayer layer, String section) {
        return Option.from(layer.liveSectionNames()
                                .filter(candidate -> isNearMiss(section, candidate))
                                .min(Comparator.comparingInt((String candidate) -> distance(section, candidate)).thenComparing(Comparator.naturalOrder())));
    }

    private static boolean isNearMiss(String section, String candidate) {
        var sectionSegments = segments(section);
        var candidateSegments = segments(candidate);

        return sameFirstSegment(sectionSegments, candidateSegments) || typoInAnySegment(sectionSegments,
                                                                                        candidateSegments);
    }

    private static boolean sameFirstSegment(String[] section, String[] candidate) {
        return ! isWildcard(candidate[0]) && candidate[0].equals(section[0]);
    }

    private static boolean typoInAnySegment(String[] section, String[] candidate) {
        return section.length == candidate.length && IntStream.range(0, section.length).anyMatch(i -> isTypo(section[i],
                                                                                                             candidate[i]));
    }

    private static boolean isTypo(String segment, String registered) {
        var distance = distance(segment, registered);

        return ! isWildcard(registered)
               && distance > 0
               && distance <= MAX_DISTANCE;
    }

    private static boolean isWildcard(String segment) {
        return SectionPattern.WILDCARD.equals(segment);
    }

    private static String[] segments(String name) {
        return name.split("\\.", -1);
    }

    /// Levenshtein distance: insertions, deletions and substitutions of one character each.
    private static int distance(String from, String to) {
        var last = IntStream.rangeClosed(1,
                                         from.length())
                            .boxed()
                            .reduce(IntStream.rangeClosed(0,
                                                          to.length()).toArray(),
                                    (previous, row) -> nextRow(previous,
                                                               from.charAt(row - 1),
                                                               to,
                                                               row),
                                    (_, later) -> later);

        return last[to.length()];
    }

    private static int[] nextRow(int[] previous, char fromChar, String to, int row) {
        return IntStream.range(1, previous.length)
                        .boxed()
                        .reduce(new int[]{row},
                                (current, column) -> append(current,
                                                            cell(previous,
                                                                 current,
                                                                 fromChar == to.charAt(column - 1),
                                                                 column)),
                                (_, later) -> later);
    }

    private static int cell(int[] previous, int[] current, boolean same, int column) {
        var substitution = previous[column - 1] + (same
                                                   ? 0
                                                   : 1);
        var gap = Math.min(previous[column], current[current.length - 1]) + 1;

        return Math.min(substitution, gap);
    }

    private static int[] append(int[] row, int value) {
        var extended = Arrays.copyOf(row, row.length + 1);

        extended[row.length] = value;

        return extended;
    }
}
