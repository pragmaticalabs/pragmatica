// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.stream.storage;

import java.nio.ByteBuffer;
import java.util.zip.CRC32C;

import org.pragmatica.lang.Result;
import org.pragmatica.lang.Verify;

import static org.pragmatica.aether.stream.storage.PartitionStorageError.ChecksumMismatch.checksumMismatch;
import static org.pragmatica.aether.stream.storage.PartitionStorageError.Truncated.truncated;
import static org.pragmatica.aether.stream.storage.PartitionStorageError.UnknownFormat.unknownFormat;


/// The three checks every persisted frame of this package opens a decode with, in this order: the frame is long enough
/// to hold its fixed parts, its first byte is a format this code reads, and the CRC32C trailer (the last 4 bytes)
/// matches every byte before it. One place, so the stream block and the anchor block index cannot drift apart on what
/// "intact" means. `artifact` names the frame in the typed refusal.
final class FrameIntegrity {
    static final int CRC_BYTES = 4;

    private FrameIntegrity() {}

    static Result<byte[]> longEnough(byte[] bytes, int minimumBytes, String artifact) {
        return Verify.ensure(bytes, found -> found.length >= minimumBytes, found -> truncated(artifact, found.length));
    }

    /// [#longEnough(byte[], int, String)] for a frame that starts at index 0 of `frame` and ends at its limit.
    static Result<ByteBuffer> longEnough(ByteBuffer frame, int minimumBytes, String artifact) {
        return Verify.ensure(frame, found -> found.limit() >= minimumBytes, found -> truncated(artifact, found.limit()));
    }

    /// Checked before anything else, so an unknown first byte is named and never read as the known format.
    static Result<byte[]> knownFormat(byte[] bytes, byte format, String artifact) {
        return Verify.ensure(bytes, found -> found[0] == format, found -> unknownFormat(artifact, found[0] & 0xFF));
    }

    /// [#knownFormat(byte[], byte, String)] for a frame that starts at index 0 of `frame`.
    static Result<ByteBuffer> knownFormat(ByteBuffer frame, byte format, String artifact) {
        return Verify.ensure(frame,
                             found -> found.get(0) == format,
                             found -> unknownFormat(artifact, found.get(0) & 0xFF));
    }

    static Result<byte[]> intact(byte[] bytes, String artifact) {
        return Verify.ensure(bytes, FrameIntegrity::checksumHolds, checksumMismatch(artifact));
    }

    /// The CRC32C of the first `length` bytes, as the 4-byte trailer stores it.
    static int crcOf(byte[] bytes, int length) {
        var crc = new CRC32C();

        crc.update(bytes, 0, length);

        return (int) crc.getValue();
    }

    private static boolean checksumHolds(byte[] bytes) {
        var trailer = bytes.length - CRC_BYTES;

        return crcOf(bytes, trailer) == ByteBuffer.wrap(bytes, trailer, CRC_BYTES).getInt();
    }
}
