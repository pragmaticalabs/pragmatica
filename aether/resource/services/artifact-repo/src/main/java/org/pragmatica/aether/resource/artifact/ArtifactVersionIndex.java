// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.resource.artifact;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;

import org.pragmatica.aether.artifact.Artifact;
import org.pragmatica.aether.artifact.ArtifactBase;
import org.pragmatica.aether.artifact.ArtifactId;
import org.pragmatica.aether.artifact.GroupId;
import org.pragmatica.aether.artifact.Version;
import org.pragmatica.aether.slice.kvstore.AetherKey.ArtifactPointerKey;
import org.pragmatica.aether.slice.kvstore.AetherValue.ArtifactContentValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.ArtifactPointerValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.ArtifactVersionsValue;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;


/// The coordinate index of the built-in store (#1778): the versions of each artifact, as a grow-only set whose
/// entries carry the archived flag, and the first content digest bound to each file. The artifact bytes and per-version metadata live in the DHT; this index lives wherever writers can be
/// ordered. In a cluster that is the consensus KV plane, where the applier folds concurrent writers
/// ([ArtifactVersionsValue#mergeInto]), so concurrent publishes never lose a version. Both operations are
/// idempotent and only move an entry up `absent < present < archived`; there is no remove.
public interface ArtifactVersionIndex {
    /// Adds the artifact's version, leaving an archived entry archived.
    Promise<Unit> publish(Artifact artifact);
    /// Flags the artifact's version archived, adding it if absent.
    Promise<Unit> archive(Artifact artifact);
    /// Binds `digest` to the file's coordinate unless a digest is already bound, and answers the digest that IS bound:
    /// the FIRST one proposed, decided once for every node. Never rewritten or removed. A caller whose digest is not
    /// the answer lost the race for this coordinate and must not write its content.
    Promise<ArtifactContentValue> bindContent(ArtifactFile file, ArtifactContentValue digest);
    /// The versions that are present and not archived.
    Promise<List<Version>> versions(GroupId groupId, ArtifactId artifactId);
    /// Fails with [ArtifactStore.ArtifactStoreError.VersionLimitReached] when the artifact's version is NEW and the
    /// artifact already holds its maximum of present (not archived) versions; succeeds otherwise. An advisory check
    /// made before anything is uploaded; [#publish] enforces the bound itself and fails the same way.
    Promise<Unit> requireCapacity(Artifact artifact);
    /// Whether the artifact's version is flagged archived. In a cluster this is the consensus-committed flag, the
    /// authority a resolve obeys even when the DHT archive marker cannot be read from the replicas that answer.
    Promise<Boolean> isArchived(Artifact artifact);
    /// The pointer committed for the file's manifest block (DHT Wave 1 D7), none while no manifest of the file is rooted. A file name or
    /// version the pointer key cannot carry fails ([ArtifactPointerKey#artifactPointerKey]).
    Promise<Option<ArtifactPointerValue>> pointer(ArtifactFile file);
    /// The pointers committed for the files of the artifact's version, keyed by file name: the version's file list (DHT Wave 1 D7).
    Promise<Map<String, ArtifactPointerValue>> pointers(Artifact artifact);
    /// Commits the pointers of files of the artifact's version in ONE batch, keyed by file name. Each merges into the committed
    /// pointer ([ArtifactPointerValue#mergeInto]): the first manifest id stays, and an archive time, once set, stays.
    Promise<Unit> commitPointers(Artifact artifact, Map<String, ArtifactPointerValue> byFileName);

    /// The pointer key of a file: named exactly as its [org.pragmatica.aether.slice.kvstore.AetherKey.ArtifactContentKey].
    static Promise<ArtifactPointerKey> pointerKey(ArtifactFile file) {
        return keyOf(file).async();
    }

    /// As [#pointerKey], synchronously.
    static Result<ArtifactPointerKey> keyOf(ArtifactFile file) {
        return ArtifactPointerKey.artifactPointerKey(ArtifactBase.artifactBase(file.artifact()),
                                                     file.artifact().version().withQualifier(),
                                                     file.fileName());
    }

    /// A process-local index with the cluster index's merge semantics. For single-process use and tests; a
    /// cluster node wires the consensus-backed one.
    static ArtifactVersionIndex inMemory() {
        return inMemory(ArtifactVersionsValue.DEFAULT_MAX_LIVE);
    }

    /// As [#inMemory()] with a bound on the present versions of one artifact.
    static ArtifactVersionIndex inMemory(int maxLive) {
        var sets = new ConcurrentHashMap<ArtifactBase, ArtifactVersionsValue>();
        var bindings = new ConcurrentHashMap<String, ArtifactContentValue>();
        var pointers = new ConcurrentHashMap<ArtifactPointerKey, ArtifactPointerValue>();

        return new ArtifactVersionIndex() {
            @Override
            public Promise<Unit> publish(Artifact artifact) {
                return write(sets,
                             artifact,
                             ArtifactVersionsValue.added(artifact.version().withQualifier(),
                                                         maxLive)).flatMap(_ -> requireRegistered(sets,
                                                                                                  artifact,
                                                                                                  maxLive));
            }

            @Override
            public Promise<Unit> requireCapacity(Artifact artifact) {
                var committed = sets.getOrDefault(ArtifactBase.artifactBase(artifact), ArtifactVersionsValue.empty());

                return committed.contains(artifact.version().withQualifier()) || committed.hasRoom(maxLive)
                       ? Promise.unitPromise()
                       : new ArtifactStore.ArtifactStoreError.VersionLimitReached(artifact, maxLive).promise();
            }

            @Override
            public Promise<Unit> archive(Artifact artifact) {
                return write(sets,
                             artifact,
                             ArtifactVersionsValue.archived(artifact.version().withQualifier(),
                                                            maxLive));
            }

            @Override
            public Promise<ArtifactContentValue> bindContent(ArtifactFile file, ArtifactContentValue digest) {
                return Promise.success(bindings.computeIfAbsent(file.asString(), _ -> digest));
            }

            @Override
            public Promise<List<Version>> versions(GroupId groupId, ArtifactId artifactId) {
                return Promise.success(ArtifactVersionIndex.parseVersions(sets.getOrDefault(new ArtifactBase(groupId,
                                                                                                             artifactId),
                                                                                            ArtifactVersionsValue.empty())
                                                                              .live()));
            }

            @Override
            public Promise<Boolean> isArchived(Artifact artifact) {
                return Promise.success(sets.getOrDefault(ArtifactBase.artifactBase(artifact),
                                                         ArtifactVersionsValue.empty())
                                           .isArchived(artifact.version().withQualifier()));
            }

            @Override
            public Promise<Option<ArtifactPointerValue>> pointer(ArtifactFile file) {
                return pointerKey(file).map(key -> Option.option(pointers.get(key)));
            }

            @Override
            public Promise<Map<String, ArtifactPointerValue>> pointers(Artifact artifact) {
                return Promise.success(ArtifactVersionIndex.pointersOf(pointers, artifact));
            }

            @Override
            public Promise<Unit> commitPointers(Artifact artifact, Map<String, ArtifactPointerValue> byFileName) {
                return ArtifactVersionIndex.keyed(artifact, byFileName)
                                           .map(batch -> mergeAll(pointers, batch))
                                           .async();
            }
        };
    }

    /// The pointers of the artifact's version among `entries`, keyed by file name.
    static Map<String, ArtifactPointerValue> pointersOf(Map<?, ?> entries, Artifact artifact) {
        var base = ArtifactBase.artifactBase(artifact);
        var version = artifact.version().withQualifier();

        return entries.entrySet()
                      .stream()
                      .filter(entry -> entry.getKey() instanceof ArtifactPointerKey key
                                       && key.artifactBase()
                                             .equals(base)
                                       && key.version()
                                             .equals(version))
                      .filter(entry -> entry.getValue() instanceof ArtifactPointerValue)
                      .collect(Collectors.toUnmodifiableMap(entry -> ((ArtifactPointerKey) entry.getKey()).file(),
                                                            entry -> (ArtifactPointerValue) entry.getValue()));
    }

    /// The batch under its pointer keys; a file name or version a pointer key cannot carry fails the whole batch.
    static Result<Map<ArtifactPointerKey, ArtifactPointerValue>> keyed(Artifact artifact,
                                                                       Map<String, ArtifactPointerValue> byFileName) {
        return Result.allOf(byFileName.entrySet()
                                      .stream()
                                      .map(entry -> keyOf(ArtifactFile.named(artifact,
                                                                             entry.getKey())).map(key -> Map.entry(key,
                                                                                                                   entry.getValue())))).map(entries -> entries.stream()
                                                                                                                                                              .collect(Collectors.toUnmodifiableMap(Map.Entry::getKey,
                                                                                                                                                                                                    Map.Entry::getValue)));
    }

    private static Unit mergeAll(ConcurrentHashMap<ArtifactPointerKey, ArtifactPointerValue> pointers,
                                 Map<ArtifactPointerKey, ArtifactPointerValue> batch) {
        batch.forEach((key, value) -> pointers.merge(key, value, (committed, incoming) -> incoming.mergeInto(committed)));

        return Unit.unit();
    }

    private static Promise<Unit> write(ConcurrentHashMap<ArtifactBase, ArtifactVersionsValue> sets,
                                       Artifact artifact,
                                       ArtifactVersionsValue incoming) {
        sets.merge(ArtifactBase.artifactBase(artifact), incoming, (committed, added) -> added.mergeInto(committed));

        return Promise.unitPromise();
    }

    private static Promise<Unit> requireRegistered(ConcurrentHashMap<ArtifactBase, ArtifactVersionsValue> sets,
                                                   Artifact artifact,
                                                   int maxLive) {
        return sets.get(ArtifactBase.artifactBase(artifact))
                   .contains(artifact.version().withQualifier())
               ? Promise.unitPromise()
               : new ArtifactStore.ArtifactStoreError.VersionLimitReached(artifact, maxLive).promise();
    }

    /// Version strings that no longer parse are skipped, as they always were.
    static List<Version> parseVersions(List<String> names) {
        return names.stream()
                    .map(Version::version)
                    .flatMap(result -> result.fold(_ -> java.util.stream.Stream.<Version> empty(),
                                                   java.util.stream.Stream::of))
                    .toList();
    }
}
