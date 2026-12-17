// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.slice.kvstore;

import org.pragmatica.serialization.Codec;


/// The id of one community, as a node record names it (membership §7.2). Empty on a core record; fixed once a worker
/// record is `ADMITTED`. `AetherKey.CommunityKey` still carries the same id as a bare `String`; the two fold together when
/// the legacy keys retire.
@Codec
public record CommunityId(String value) {
    public static CommunityId communityId(String value) {
        return new CommunityId(value);
    }
}
