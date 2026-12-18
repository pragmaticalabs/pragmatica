// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.stream.storage;

import java.util.ArrayList;
import java.util.List;

import org.pragmatica.lang.Option;
import org.pragmatica.lang.Result;


/// The ordered list of a partition's sealed blocks: the content of its durable anchor and, held in memory, the
/// structure a reader binary-searches (streams spec 4.2).
///
/// RED STUB of the first index commit: [#append] and [#anchorBlockIndex] enforce nothing and [#lowestBaseWithin] answers
/// none, so the tests of invariant 1 and of the byte budget fail here. The next commit replaces them.
public record AnchorBlockIndex(List<BlockIndexEntry> entries) {
    private static final AnchorBlockIndex EMPTY = new AnchorBlockIndex(List.of());

    public static AnchorBlockIndex empty() {
        return EMPTY;
    }

    public static Result<AnchorBlockIndex> anchorBlockIndex(List<BlockIndexEntry> entries) {
        return Result.success(new AnchorBlockIndex(List.copyOf(entries)));
    }

    public Result<AnchorBlockIndex> append(BlockIndexEntry entry) {
        var extended = new ArrayList<>(entries);

        extended.add(entry);

        return Result.success(new AnchorBlockIndex(List.copyOf(extended)));
    }

    /// The entry whose range holds `offset`.
    public Option<BlockIndexEntry> blockFor(long offset) {
        return Option.none();
    }

    /// The lowest base offset whose suffix of entries sums to at most `maxBytes` of `blockBytes`.
    public Option<Long> lowestBaseWithin(long maxBytes) {
        return Option.none();
    }
}
