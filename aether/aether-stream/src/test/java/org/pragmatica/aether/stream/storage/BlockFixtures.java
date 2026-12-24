// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.stream.storage;

import java.nio.ByteBuffer;
import java.util.List;
import java.util.stream.LongStream;
import java.util.zip.CRC32C;

import org.pragmatica.aether.slice.stream.OwnerEpoch;
import org.pragmatica.aether.slice.stream.StreamUid;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Result;

import static org.assertj.core.api.Assertions.fail;


/// Test inputs shared by the block and index tests. Not a framework: plain builders and the CRC oracle the tests use to
/// forge a frame whose checksum is valid, so a decode is refused for its content and not for its checksum.
final class BlockFixtures {
    static final StreamUid UID = StreamUid.streamUid(0x1111L, 0x2222L);
    static final int PARTITION = 3;

    private BlockFixtures() {}

    static OwnerEpoch epoch(long term, long seq) {
        return OwnerEpoch.ownerEpoch(term, seq).unwrap();
    }

    static StoredRecord record(long offset, int payloadBytes) {
        return StoredRecord.storedRecord(offset, epoch(1 + offset / 4, 1 + offset), timestampOf(offset), payloadOf(offset, payloadBytes));
    }

    static long timestampOf(long offset) {
        return 1_000L + offset * 10L;
    }

    static byte[] payloadOf(long offset, int length) {
        var payload = new byte[length];

        for (var index = 0; index < length; index++) {
            payload[index] = (byte) (offset + index);
        }

        return payload;
    }

    /// `count` records from `base`, each with `payloadBytes` of payload, sealed with `stride`.
    static StreamBlock block(long base, int count, int payloadBytes, int stride) {
        var records = LongStream.range(base, base + count).mapToObj(offset -> record(offset, payloadBytes)).toList();

        return StreamBlock.streamBlock(header(base, base + count - 1, timestampOf(base + count - 1), stride), records)
                          .unwrap();
    }

    static StreamBlockHeader header(long base, long end, long maxTimestampMs, int stride) {
        return StreamBlockHeader.streamBlockHeader(UID, PARTITION, base, end, maxTimestampMs, stride).unwrap();
    }

    static byte[] encoded(StreamBlock block) {
        return StreamBlockCodec.encode(block).unwrap();
    }

    /// `bytes` with the CRC32C trailer recomputed, by an oracle independent of the codec.
    static byte[] resealed(byte[] bytes) {
        var copy = bytes.clone();
        var crc = new CRC32C();

        crc.update(copy, 0, copy.length - 4);
        ByteBuffer.wrap(copy, copy.length - 4, 4).putInt((int) crc.getValue());

        return copy;
    }

    static <T> Cause failureOf(Result<T> result) {
        return result.fold(cause -> cause, value -> fail("expected a failure but got " + value));
    }

    static List<StoredRecord> recordsOf(long base, int count) {
        return LongStream.range(base, base + count).mapToObj(offset -> record(offset, 4)).toList();
    }
}
