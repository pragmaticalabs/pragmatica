// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.stream.storage;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.List;

import org.pragmatica.storage.BlockId;

import static org.pragmatica.aether.stream.storage.BlockFixtures.PARTITION;
import static org.pragmatica.aether.stream.storage.BlockFixtures.UID;
import static org.pragmatica.aether.stream.storage.BlockFixtures.resealed;


/// Fixtures of the anchor block index tests. [#rawFrame] is an oracle independent of [AnchorBlockIndexCodec]: it writes
/// the documented layout from entries that were never checked, so a forged index can carry a gap or an `end < base`.
final class IndexFixtures {
    static final long TIMESTAMP_BASE = 5_000L;

    private IndexFixtures() {}

    static BlockId blockIdOf(long base) {
        return BlockId.blockId(("block-" + base).getBytes(StandardCharsets.UTF_8)).unwrap();
    }

    static BlockIndexEntry entry(long base, long end, int blockBytes) {
        return BlockIndexEntry.blockIndexEntry(base,
                                               end,
                                               TIMESTAMP_BASE + base,
                                               blockIdOf(base),
                                               StreamNames.blockRefName(UID, PARTITION, base, end),
                                               blockBytes)
                              .unwrap();
    }

    /// An entry no factory vetted: any range, any size.
    static BlockIndexEntry unchecked(long base, long end, int blockBytes) {
        return new BlockIndexEntry(base,
                                   end,
                                   TIMESTAMP_BASE + base,
                                   blockIdOf(base),
                                   StreamNames.blockRefName(UID, PARTITION, base, end),
                                   blockBytes);
    }

    static AnchorBlockIndex indexOf(BlockIndexEntry... entries) {
        return AnchorBlockIndex.anchorBlockIndex(List.of(entries)).unwrap();
    }

    /// Blocks of 100, 1000, 10 and 10 bytes.
    static AnchorBlockIndex unequal() {
        return indexOf(entry(0, 9, 100), entry(10, 19, 1_000), entry(20, 29, 10), entry(30, 39, 10));
    }

    static byte[] encoded(AnchorBlockIndex index) {
        return AnchorBlockIndexCodec.encode(index).unwrap();
    }

    /// The documented frame of `entries`, CRC32C trailer included.
    static byte[] rawFrame(List<BlockIndexEntry> entries) {
        var size = 1 + 4 + entries.stream().mapToInt(IndexFixtures::entryBytes).sum() + 4;
        var buffer = ByteBuffer.allocate(size);

        buffer.put((byte) 1).putInt(entries.size());
        entries.forEach(entry -> putEntry(buffer, entry));

        return resealed(buffer.array());
    }

    static int entryBytes(BlockIndexEntry entry) {
        return 8 + 8 + 8 + 32 + 4 + entry.refName()
                                         .getBytes(StandardCharsets.UTF_8).length + 4;
    }

    private static void putEntry(ByteBuffer buffer, BlockIndexEntry entry) {
        var name = entry.refName().getBytes(StandardCharsets.UTF_8);

        buffer.putLong(entry.baseOffset())
              .putLong(entry.endOffset())
              .putLong(entry.maxTimestampMs())
              .put(entry.blockId().hash())
              .putInt(name.length)
              .put(name)
              .putInt(entry.blockBytes());
    }
}
