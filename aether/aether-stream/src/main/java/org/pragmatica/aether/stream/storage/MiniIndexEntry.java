// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.stream.storage;

/// One entry of a block's sparse mini-index: the `offset` of a record and the `bytePosition` of its frame from the first
/// byte of the encoded block. No invariant of its own: [StreamBlockCodec] derives the entries from the records and a
/// decode refuses a block whose stored entries differ from the derived ones.
public record MiniIndexEntry(long offset, int bytePosition) {
    public static MiniIndexEntry miniIndexEntry(long offset, int bytePosition) {
        return new MiniIndexEntry(offset, bytePosition);
    }
}
