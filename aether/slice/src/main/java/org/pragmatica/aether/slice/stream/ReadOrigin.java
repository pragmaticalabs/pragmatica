// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.slice.stream;

import org.pragmatica.serialization.Codec;


/// Where a read starts (streams spec 3.1): the earliest retained offset, the live tail, or an exact position named by
/// the stream, the owner epoch that assigned the offset, and the offset. The epoch of [At] is an [OwnerEpoch], so a sentinel
/// epoch cannot ride in it.
@Codec
public sealed interface ReadOrigin {
    /// From the earliest retained offset.
    record Earliest() implements ReadOrigin {
        public static Earliest earliest() {
            return new Earliest();
        }
    }

    /// From the live tail.
    record Latest() implements ReadOrigin {
        public static Latest latest() {
            return new Latest();
        }
    }

    /// From exactly `offset`, as assigned by `epoch` on stream `uid`.
    record At(StreamUid uid, OwnerEpoch epoch, long offset) implements ReadOrigin {
        public static At at(StreamUid uid, OwnerEpoch epoch, long offset) {
            return new At(uid, epoch, offset);
        }
    }
}
