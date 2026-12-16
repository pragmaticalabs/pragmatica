// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.stream;

import java.util.List;

import org.pragmatica.aether.slice.generation.Epoch;
import org.pragmatica.aether.slice.kvstore.AetherValue.EpochStart;
import org.pragmatica.lang.Option;

/// The production order of a new group's first read, for scripted owners (r2b item 4). A group with no cursor has no recorded
/// lineage, so its read epoch is [EpochValidation#UNKNOWN_LINEAGE] (`ConsumerState#readEpoch`, never ZERO); the real owner admits
/// that at offset 0 because no offset is above the lowest kept start (0), and answers under its own epoch. A script that keys its
/// first answer on this predicate answers what the owner answers, through the owner's own admission ([EpochValidation#admit]),
/// so it cannot drift from the order production runs in.
final class NewGroupFirstRead {
    private static final String STREAM = "scripted";
    private static final Epoch OWNER = Epoch.epoch(1L, 1L, 1L);
    private static final List<EpochStart> STARTS = List.of(EpochStart.epochStart(OWNER, 0L, Option.none()));

    private NewGroupFirstRead() {}

    /// Whether a read at `from` under `sent` is a new group's first read, which the real admission lets through.
    static boolean isServed(long from, Epoch sent) {
        return from == 0L
               && sent.equals(EpochValidation.UNKNOWN_LINEAGE)
               && EpochValidation.admit(STREAM, 0, OWNER, STARTS, sent, from)
                                 .isSuccess();
    }
}
