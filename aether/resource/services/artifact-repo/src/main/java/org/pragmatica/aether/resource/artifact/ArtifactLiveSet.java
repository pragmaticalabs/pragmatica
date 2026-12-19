// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.resource.artifact;

import java.util.Map;
import java.util.Set;

import org.pragmatica.aether.slice.kvstore.AetherKey;
import org.pragmatica.aether.slice.kvstore.AetherValue;
import org.pragmatica.lang.Result;
import org.pragmatica.storage.BlockId;


/// The artifact store's live set for the global-ring sweep (DHT Wave 1 D7, ruling C-D7U2-1.am1): the ONE derivation the Wave 3
/// sweep consumes, never re-derived elsewhere. Backed-up pointers -> manifest blocks -> chunk ids: a block is live when a pointer
/// names it as its manifest or the manifest of a pointer names it as a chunk. Pure: the caller reads the KV entries and fetches the
/// manifests; this function only derives.
public sealed interface ArtifactLiveSet {
    /// The blocks `entries` keeps alive. `entries` is the KV state the sweep runs against (after a restore, the restored backup), and
    /// `manifests` holds the bytes of every manifest block its pointers name, keyed by manifest id.
    ///
    /// RED STAGE (D7): answers no block until the derivation lands; the pointer tests pin the real answer.
    static Result<Set<BlockId>> liveBlocks(Map<AetherKey, AetherValue> entries, Map<BlockId, byte[]> manifests) {
        return Result.success(Set.of());
    }

    record unused() implements ArtifactLiveSet {}
}
