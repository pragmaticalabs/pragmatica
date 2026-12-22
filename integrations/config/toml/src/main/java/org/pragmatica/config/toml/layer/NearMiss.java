// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.config.toml.layer;

import java.util.Arrays;
import java.util.Comparator;
import java.util.stream.IntStream;

import org.pragmatica.lang.Option;


/// The guard of resource-bound admission: whether an unregistered section name is most likely a mistyped
/// registered one. A dotted name is judged by its first segment only: it is a near-miss when that segment
/// equals, or is within [#MAX_DISTANCE] edits of, the first segment of a registered name, so
/// `[timeouts.bogus]`, `[cluster.foo]` and `[clouds.credentials]` refuse while `[database.test]` is admitted
/// whatever its later segments resemble. A single-segment name is a near-miss when it equals the first
/// segment of a registered name or is within [#MAX_DISTANCE] edits of a registered single-segment name. A
/// wildcard segment of a registered pattern never matches.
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

        return sectionSegments.length == 1
               ? isSingleNameNearMiss(sectionSegments[0], candidateSegments)
               : isFirstSegmentNear(sectionSegments[0], candidateSegments[0]);
    }

    private static boolean isSingleNameNearMiss(String section, String[] candidate) {
        return candidate.length == 1
               ? isFirstSegmentNear(section, candidate[0])
               : !isWildcard(candidate[0]) && candidate[0].equals(section);
    }

    private static boolean isFirstSegmentNear(String segment, String registered) {
        return ! isWildcard(registered) && distance(segment, registered) <= MAX_DISTANCE;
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
