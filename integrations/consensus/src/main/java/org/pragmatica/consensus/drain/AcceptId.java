// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.consensus.drain;

import java.util.UUID;

import org.pragmatica.serialization.Codec;


/// The identity of one accepted drain, as the two halves of a UUID. A UUID has no codec below aether/node, so the
/// halves cross the wire and this type keeps the identity typed: no text or raw UUID passes where an `AcceptId` is wanted.
@Codec
public record AcceptId(long msb, long lsb) {
    public static AcceptId acceptId(UUID uuid) {
        return new AcceptId(uuid.getMostSignificantBits(), uuid.getLeastSignificantBits());
    }

    public UUID uuid() {
        return new UUID(msb, lsb);
    }
}
