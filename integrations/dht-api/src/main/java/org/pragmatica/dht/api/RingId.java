// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.dht.api;

import org.pragmatica.serialization.Codec;


/// A storage ring (membership §7.2, INV-L1; DHT spec D-I9): the global core ring, or one community's ring. Each ring has
/// one view authority, one view order and, while drains run, at most one live process pushing drain data at once.
///
/// A `@Codec` sealed interface of its own, so each variant carries its own tag.
@Codec
public sealed interface RingId {
    /// The ring of the core nodes.
    record Global() implements RingId {
        public static Global global() {
            return new Global();
        }
    }

    /// The ring of one community's workers.
    record Community(CommunityId communityId) implements RingId {
        public static Community community(CommunityId communityId) {
            return new Community(communityId);
        }
    }
}
