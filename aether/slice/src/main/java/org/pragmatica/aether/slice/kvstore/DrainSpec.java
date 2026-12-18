// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.slice.kvstore;

import org.pragmatica.dht.api.RingId;
import org.pragmatica.serialization.Codec;
import org.pragmatica.serialization.CodecFor;


/// The drain a node record is under (membership §7.2): the ring it is ordered in, its place in that ring's order, the
/// absolute deadline the order is judged by, and why it drains. `drainSeq` is per ring (INV-L1, F-7): the lowest in a
/// ring is its only active head. `deadlineMs` is a committed absolute time, never a duration the applier would have to
/// read a clock for.
///
/// `RingId` is a `@Codec` sealed interface of dht-api, and `@Codec` is source-retained, so the processor cannot see it on
/// the dht-api class file: `@CodecFor` names it as a type whose codecs another module registers (`ApiCodecs`).
@Codec
@CodecFor(RingId.class)
public record DrainSpec(RingId ringId, long drainSeq, long deadlineMs, DrainCause cause) {
    public static DrainSpec drainSpec(RingId ringId, long drainSeq, long deadlineMs, DrainCause cause) {
        return new DrainSpec(ringId, drainSeq, deadlineMs, cause);
    }
}
