// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.dht.api;

import java.util.Comparator;

import org.pragmatica.serialization.Codec;


/// The version of a ring's membership: the authority incarnation that published it and the ring epoch under that
/// incarnation. Ordered lexicographically, so a later incarnation dominates any epoch of an earlier one.
@Codec
public record RingVersion(long authInc, long ringEpoch) implements Comparable<RingVersion> {
    private static final Comparator<RingVersion> ORDER = Comparator.comparingLong(RingVersion::authInc).thenComparingLong(RingVersion::ringEpoch);

    public static RingVersion ringVersion(long authInc, long ringEpoch) {
        return new RingVersion(authInc, ringEpoch);
    }

    @Override
    public int compareTo(RingVersion other) {
        return ORDER.compare(this, other);
    }
}
