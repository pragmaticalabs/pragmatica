// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.config.toml.layer;

import java.util.Comparator;

import org.pragmatica.config.toml.EditDistance;
import org.pragmatica.lang.Option;


/// The guard of resource-bound admission: whether an unregistered section name is most likely a mistyped
/// registered one. A dotted name is judged by its first segment only: it is a near-miss when that segment
/// equals, or is within the edit limit of, the first segment of a registered name, so
/// `[timeouts.bogus]`, `[cluster.foo]` and `[clouds.credentials]` refuse while `[database.test]` is admitted
/// whatever its later segments resemble. A single-segment name is a near-miss when it equals the first
/// segment of a registered name or is within the edit limit of a registered single-segment name. The limit is
/// one edit when the shorter of the two segments has [#SHORT_NAME_LENGTH] letters or fewer, else
/// [#MAX_DISTANCE]; a swap of neighbouring letters is one edit. A wildcard segment of a registered pattern
/// never matches.
sealed interface NearMiss {
    /// The largest edit distance at which a differing segment is taken for a typo.
    int MAX_DISTANCE = 2;
    /// A first segment of at most this many letters allows one edit only.
    int SHORT_NAME_LENGTH = 4;

    record unused() implements NearMiss {}

    /// The registered section name `section` is closest to, when it is a near-miss of any.
    static Option<String> suggestion(ConfigLayer layer, String section) {
        return Option.from(layer.liveSectionNames()
                                .filter(candidate -> isNearMiss(section, candidate))
                                .min(Comparator.comparingInt((String candidate) -> EditDistance.between(section,
                                                                                                        candidate)).thenComparing(Comparator.naturalOrder())));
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
               : !SectionPattern.isWildcard(candidate[0]) && candidate[0].equals(section);
    }

    private static boolean isFirstSegmentNear(String segment, String registered) {
        return ! SectionPattern.isWildcard(registered) && EditDistance.between(segment, registered) <= limit(segment,
                                                                                                             registered);
    }

    /// One edit when the shorter name is short, else [#MAX_DISTANCE]: two edits turn `db` into `dht` and `sms`
    /// into `tls`, which are plausible names for an application's own section.
    private static int limit(String segment, String registered) {
        return Math.min(segment.length(), registered.length()) <= SHORT_NAME_LENGTH
               ? 1
               : MAX_DISTANCE;
    }

    private static String[] segments(String name) {
        return name.split("\\.", -1);
    }
}
