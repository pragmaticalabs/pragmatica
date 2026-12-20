// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.resource.artifact;

import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.pragmatica.aether.slice.kvstore.AetherKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.ArtifactPointerKey;
import org.pragmatica.aether.slice.kvstore.AetherValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.ArtifactPointerValue;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Result;
import org.pragmatica.storage.BlockId;

import static org.pragmatica.lang.Option.option;


/// The artifact store's live set for the global-ring sweep (DHT Wave 1 D7, ruling C-D7U2-1.am1): the ONE derivation the Wave 3
/// sweep consumes, never re-derived elsewhere. Backed-up pointers -> manifest blocks -> chunk ids: a block is live when a pointer
/// names it as its manifest or the manifest of a pointer names it as a chunk. Pure: the caller reads the KV entries and fetches the
/// manifests; this function only derives.
public sealed interface ArtifactLiveSet {
    /// The blocks `entries` keeps alive. `entries` is the KV state the sweep runs against (after a restore, the restored backup), and
    /// `manifests` holds the bytes of every manifest block its pointers name, keyed by manifest id. A pointer is live whatever its
    /// `archivedAt` (an archive keeps the bytes). A named manifest that is missing or does not parse FAILS the derivation: a sweep must
    /// never collect what it cannot prove dead.
    static Result<Set<BlockId>> liveBlocks(Map<AetherKey, AetherValue> entries, Map<BlockId, byte[]> manifests) {
        return Result.allOf(entries.entrySet()
                                   .stream()
                                   .filter(entry -> entry.getKey() instanceof ArtifactPointerKey)
                                   .map(Map.Entry::getValue)
                                   .filter(ArtifactPointerValue.class::isInstance)
                                   .map(ArtifactPointerValue.class::cast)
                                   .map(pointer -> blocksOf(pointer, manifests))).map(ArtifactLiveSet::union);
    }

    private static Result<List<BlockId>> blocksOf(ArtifactPointerValue pointer, Map<BlockId, byte[]> manifests) {
        return manifestId(pointer).flatMap(id -> blocksNamedBy(id, manifests));
    }

    /// The pointer's raw 32-byte manifest id as a [BlockId].
    static Result<BlockId> manifestId(ArtifactPointerValue pointer) {
        return BlockId.fromHex(HexFormat.of().formatHex(pointer.manifestBlockId()));
    }

    private static Result<List<BlockId>> blocksNamedBy(BlockId manifestId, Map<BlockId, byte[]> manifests) {
        return option(manifests.get(manifestId)).toResult(LiveSetError.manifestMissing(manifestId))
                     .flatMap(bytes -> ArtifactStore.ArtifactMetadata.fromBytes(bytes).toResult(LiveSetError.manifestUnparseable(manifestId)))
                     .flatMap(metadata -> chunkIds(manifestId, metadata));
    }

    private static Result<List<BlockId>> chunkIds(BlockId manifestId, ArtifactStore.ArtifactMetadata metadata) {
        return Result.allOf(metadata.blockIds().stream().map(BlockId::fromHex)).map(chunks -> Stream.concat(Stream.of(manifestId),
                                                                                                            chunks.stream())
                                                                                                    .toList());
    }

    private static Set<BlockId> union(List<List<BlockId>> blocks) {
        return blocks.stream()
                     .flatMap(List::stream)
                     .collect(Collectors.toUnmodifiableSet());
    }

    /// Why the live set cannot be derived: a pointer names a manifest the caller did not supply, or one that does not parse.
    record LiveSetError(String message) implements Cause {
        static LiveSetError manifestMissing(BlockId manifestId) {
            return new LiveSetError("Manifest block " + manifestId.hexString() + " named by a pointer is missing");
        }

        static LiveSetError manifestUnparseable(BlockId manifestId) {
            return new LiveSetError("Manifest block " + manifestId.hexString() + " named by a pointer does not parse");
        }
    }

    record unused() implements ArtifactLiveSet {}
}
