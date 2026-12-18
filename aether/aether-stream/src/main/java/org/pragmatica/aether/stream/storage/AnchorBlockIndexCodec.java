// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.stream.storage;

import org.pragmatica.lang.Result;

import static org.pragmatica.aether.stream.storage.PartitionStorageError.Truncated.truncated;


/// The persisted form of an [AnchorBlockIndex] (streams spec 4.2).
///
/// RED STUB of the first index commit: neither direction does its work, so the round trip, integrity and format-byte
/// tests fail here. The next commit replaces it.
public final class AnchorBlockIndexCodec {
    static final String ARTIFACT = "anchor block index";

    private AnchorBlockIndexCodec() {}

    public static Result<byte[]> encode(AnchorBlockIndex index) {
        return Result.success(new byte[0]);
    }

    public static Result<AnchorBlockIndex> decode(byte[] bytes) {
        return truncated(ARTIFACT, bytes.length).result();
    }
}
