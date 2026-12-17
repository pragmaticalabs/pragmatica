// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.slice.kvstore;

import org.pragmatica.serialization.Codec;


/// The storage ring a drain is ordered in (membership §7.2, INV-L1): the global core ring, or one community's ring. At most
/// one live process pushes drain data at once per ring.
///
/// A `@Codec` sealed interface of its own, not nested in [AetherValue], for the reason [RouteState] gives.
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
