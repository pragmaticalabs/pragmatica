// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.dht.api;

import java.util.Comparator;

import org.pragmatica.serialization.Codec;


/// The position of one delete in a ring's delete order: the authority incarnation that issued it and its index under that
/// incarnation. Ordered lexicographically, so a later incarnation dominates any index of an earlier one.
@Codec
public record DelSeq(long authInc, long delIdx) implements Comparable<DelSeq> {
    private static final Comparator<DelSeq> ORDER = Comparator.comparingLong(DelSeq::authInc).thenComparingLong(DelSeq::delIdx);

    public static DelSeq delSeq(long authInc, long delIdx) {
        return new DelSeq(authInc, delIdx);
    }

    @Override
    public int compareTo(DelSeq other) {
        return ORDER.compare(this, other);
    }
}
