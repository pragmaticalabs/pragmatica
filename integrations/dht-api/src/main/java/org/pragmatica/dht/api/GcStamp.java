// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.dht.api;

import java.util.Comparator;

import org.pragmatica.serialization.Codec;


/// The stamp of one garbage-collection sweep of a ring: the authority incarnation that ran it and the sweep's epoch under
/// that incarnation. Ordered lexicographically, so a later incarnation dominates any epoch of an earlier one.
@Codec
public record GcStamp(long authInc, long gcEpoch) implements Comparable<GcStamp> {
    private static final Comparator<GcStamp> ORDER = Comparator.comparingLong(GcStamp::authInc).thenComparingLong(GcStamp::gcEpoch);

    public static GcStamp gcStamp(long authInc, long gcEpoch) {
        return new GcStamp(authInc, gcEpoch);
    }

    @Override
    public int compareTo(GcStamp other) {
        return ORDER.compare(this, other);
    }
}
