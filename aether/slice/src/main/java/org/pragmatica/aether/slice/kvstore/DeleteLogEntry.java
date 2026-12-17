// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.slice.kvstore;

import java.util.Arrays;
import java.util.HexFormat;
import java.util.Objects;

import org.pragmatica.dht.api.GcStamp;
import org.pragmatica.serialization.Codec;


/// One record of a ring's delete log, kept in [AetherValue.GlobalDeleteLogValue] (DHT Wave 1 D2, D-I2b). The log is ONE
/// sequence ordered lexicographically by `(authInc, delIdx)`: a [DeleteEvent] is one delete, an [IncarnationClose] is the
/// explicit record an incarnation bump appends so that no holder has to guess where the old incarnation ended.
///
/// A `@Codec` sealed interface of its own, not nested in [AetherValue], for the reason [DrainOutcome] gives. The order the
/// records must keep is enforced where the list is held, by `AetherValue.GlobalDeleteLogValue`'s constructor, never here: a
/// single record cannot know its neighbours.
@Codec
public sealed interface DeleteLogEntry {
    /// One delete: the authority incarnation that issued it, its index under that incarnation, the block it deletes (the raw
    /// 32-byte SHA-256, as `ArtifactContentValue.blocks` holds block ids) and the stamp of the GC sweep it was issued under.
    ///
    /// **Value equality (R-2).** The record holds a `byte[]`, whose generated `equals` is identity, so it overrides
    /// `equals`, `hashCode` and `toString` over the array's contents and copies the array on construction and on access:
    /// the stored array cannot change after construction.
    record DeleteEvent(long authInc, long delIdx, byte[] blockId, GcStamp delGcStamp) implements DeleteLogEntry {
        public DeleteEvent {
            blockId = blockId.clone();
        }

        public static DeleteEvent deleteEvent(long authInc, long delIdx, byte[] blockId, GcStamp delGcStamp) {
            return new DeleteEvent(authInc, delIdx, blockId, delGcStamp);
        }

        @Override
        public byte[] blockId() {
            return blockId.clone();
        }

        @Override
        public boolean equals(Object other) {
            return other instanceof DeleteEvent that
                   && authInc == that.authInc
                   && delIdx == that.delIdx
                   && Arrays.equals(blockId, that.blockId)
                   && delGcStamp.equals(that.delGcStamp);
        }

        @Override
        public int hashCode() {
            return 31 * Objects.hash(authInc, delIdx, delGcStamp) + Arrays.hashCode(blockId);
        }

        @Override
        public String toString() {
            return "DeleteEvent[authInc=" + authInc
                 + ", delIdx=" + delIdx
                 + ", blockId=" + HexFormat.of().formatHex(blockId)
                 + ", delGcStamp=" + delGcStamp
                 + "]";
        }
    }

    /// The incarnation bump: incarnation `prevInc` ended with `lastRetainedIdx` as the last delete index the restored log
    /// retains, and `nextInc` (above `prevInc`) issues the deletes that follow, starting at index 1. Every holder advances
    /// strictly through this record (D-I2b).
    record IncarnationClose(long prevInc, long lastRetainedIdx, long nextInc) implements DeleteLogEntry {
        public static IncarnationClose incarnationClose(long prevInc, long lastRetainedIdx, long nextInc) {
            return new IncarnationClose(prevInc, lastRetainedIdx, nextInc);
        }
    }
}
