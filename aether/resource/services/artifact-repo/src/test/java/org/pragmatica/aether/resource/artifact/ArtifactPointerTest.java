// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.resource.artifact;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

import org.assertj.core.api.Assertions;
import org.junit.jupiter.api.Test;
import org.pragmatica.aether.artifact.Artifact;
import org.pragmatica.aether.artifact.ArtifactCodecsSlice;
import org.pragmatica.aether.artifact.ArtifactId;
import org.pragmatica.aether.artifact.GroupId;
import org.pragmatica.aether.artifact.Version;
import org.pragmatica.aether.resource.artifact.ArtifactStore.ArchivePolicy;
import org.pragmatica.aether.resource.artifact.ArtifactStore.ArtifactStoreError;
import org.pragmatica.aether.slice.SliceCodecsSlice;
import org.pragmatica.aether.slice.SliceCodecsSliceApi;
import org.pragmatica.aether.slice.blueprint.BlueprintCodecsSlice;
import org.pragmatica.aether.slice.delegation.DelegationCodecsSlice;
import org.pragmatica.aether.slice.generation.GenerationCodecsSlice;
import org.pragmatica.aether.slice.kvstore.AetherKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.ArtifactPointerKey;
import org.pragmatica.aether.slice.kvstore.AetherValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.ArtifactContentValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.ArtifactPointerValue;
import org.pragmatica.aether.slice.kvstore.BackupEntryCodec;
import org.pragmatica.aether.slice.kvstore.KvstoreCodecsSlice;
import org.pragmatica.aether.slice.resource.ResourceCodecsSliceApi;
import org.pragmatica.aether.slice.stream.StreamCodecsSliceApi;
import org.pragmatica.cluster.state.kvstore.KvstoreCodecs;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;
import org.pragmatica.serialization.FrameworkCodecs;
import org.pragmatica.serialization.SliceCodec;
import org.pragmatica.serialization.SliceCodec.TypeCodec;
import org.pragmatica.storage.BlockId;
import org.pragmatica.storage.MemoryTier;
import org.pragmatica.storage.MetadataStore;
import org.pragmatica.storage.StorageInstance;
import org.pragmatica.storage.StorageTier;
import org.pragmatica.storage.TierLevel;

import static org.assertj.core.api.Assertions.assertThat;
import static org.pragmatica.lang.io.TimeSpan.timeSpan;
import static org.pragmatica.lang.utils.Causes.cause;

/// The U2 artifact pointer in Core KV (DHT Wave 1 D7; dht.md md5 40e49fa9, row U2 and `intent -> bytes -> root`).
///
/// - Invariant **intent -> bytes -> root**: the KV pointer commits only after the manifest block is durable. Enforcer: the deploy
///   step that commits the pointer inside the success continuation of the manifest put. Failing input: a storage that refuses the
///   manifest put; no pointer is committed and the deploy fails.
/// - Ruling C-D7U2-1 Q1 (a): the sweep's live set is the backed-up pointer set ([ArtifactLiveSet#liveBlocks]). Failing input:
///   restore from a backup, then derive the live set. Goes red with `ArtifactPointerKey.isBackedUp` false.
/// - Ruling C-D3-PTR-1: two files of one version, restored, are both live, each named by its own pointer; archive v1, then deploy a
///   new file into v1 is refused.
/// - Ruling C-D7U2-1.am2 Q-A: the pointer merges grow-only, so a late identical pointer Put after the archive keeps `archivedAt`.
/// - Ruling C-D7U2-1.am2 Q-B: a version is archived when its index flag is set OR any pointer of it carries `archivedAt`; a new file
///   whose pointer commits after the archive committed reads as archived.
/// - Ruling C-D7U2-1.am3: a committed pointer whose manifest block is missing resolves as `ResolveFailed`, never as absent.
/// - Ruling C-D7U2-1.am4 F1: am3 holds for archive too; F3: the version listing obeys the one Q-B predicate, so a version whose
///   pointer alone carries `archivedAt` (flag unset, as after a restore) is not listed.
class ArtifactPointerTest {
    private static final int CHUNK = 64 * 1024;

    private final Artifact v1 = Artifact.artifact("org.example:lib:1.0.0").unwrap();
    private final ArtifactFile jar = ArtifactFile.primary(v1);
    private final ArtifactFile pom = ArtifactFile.named(v1, "lib-1.0.0.pom");
    private final byte[] jarBytes = pattern(CHUNK + CHUNK / 2, 1);
    private final byte[] pomBytes = pattern(CHUNK / 4, 5);
    private final ArtifactVersionIndex index = ArtifactVersionIndex.inMemory();
    private final MemoryTier tier = MemoryTier.memoryTier(64L * 1024 * 1024);

    @Test
    void deploy_whenManifestPutFails_failsAndCommitsNoPointer() {
        var storage = storageOver(new ManifestRefusingTier(tier));
        var store = storeOver(storage);

        var deployed = store.deploy(jar, jarBytes).await();

        assertThat(chunkIds(jarBytes)).as("PRECONDITION the deploy reached the manifest step: every chunk is stored")
                                      .allMatch(id -> tier.exists(id).await().unwrap());
        assertThat(deployed.isFailure()).as("a refused manifest put fails the deploy").isTrue();
        assertThat(index.pointer(jar).await().unwrap().toOptional()).as("no pointer roots a manifest that is not durable").isEmpty();
    }

    @Test
    void deploy_whenManifestPutSucceeds_commitsPointerToTheStoredManifest() {
        var storage = storageOver(tier);

        storeOver(storage).deploy(jar, jarBytes).await().unwrap();

        var pointer = index.pointer(jar).await().unwrap();

        assertThat(pointer.toOptional()).as("the deploy commits the file's pointer").isPresent();
        pointer.onPresent(value -> assertManifestNames(storage, value, jarBytes));
    }

    @Test
    void liveBlocks_afterRestore_keepsEveryBlockARestoredPointerNamesAndNoOther() {
        var storage = storageOver(tier);
        var orphan = storage.put(pattern(CHUNK / 2, 77)).await().unwrap();

        storeOver(storage).deploy(jar, jarBytes).await().unwrap();

        var restored = restore(committedPointers(List.of(jar)));
        var live = ArtifactLiveSet.liveBlocks(restored, manifestsOf(storage, restored)).unwrap();

        assertThat(restored.keySet()).as("the backup carries the pointer").hasSize(1);
        assertThat(live).as("the restored pointer keeps its manifest and every chunk alive")
                        .containsAll(chunkIds(jarBytes))
                        .containsAll(manifestIds(restored));
        assertThat(live).as("a block no pointer names is collected").doesNotContain(orphan);
    }

    @Test
    void liveBlocks_twoFilesOfOneVersionRestored_keepsBothFilesBlocks() {
        var storage = storageOver(tier);
        var store = storeOver(storage);

        store.deploy(jar, jarBytes).await().unwrap();
        store.deploy(pom, pomBytes).await().unwrap();

        var restored = restore(committedPointers(List.of(jar, pom)));
        var live = ArtifactLiveSet.liveBlocks(restored, manifestsOf(storage, restored)).unwrap();

        assertThat(manifestIds(restored)).as("each file is named by its own restored pointer").hasSize(2);
        assertThat(live).as("both files' blocks survive the restore")
                        .containsAll(chunkIds(jarBytes))
                        .containsAll(chunkIds(pomBytes))
                        .containsAll(manifestIds(restored));
    }

    @Test
    void deploy_newFileIntoArchivedVersion_isRefused() {
        var store = storeOver(storageOver(tier));

        store.deploy(jar, jarBytes).await().unwrap();
        store.archive(v1).await().unwrap();

        assertThat(failureOf(store.deploy(pom, pomBytes))).as("a new file of an archived version is refused")
                                                          .isInstanceOf(ArtifactStoreError.Archived.class);
        assertThat(index.pointer(pom).await().unwrap().toOptional()).as("the refused file roots nothing").isEmpty();
    }

    @Test
    void commitPointers_lateIdenticalPutAfterArchive_keepsArchivedAt() {
        var store = storeOver(storageOver(tier));

        store.deploy(jar, jarBytes).await().unwrap();

        var live = index.pointer(jar).await().unwrap();

        store.archive(v1).await().unwrap();

        assertThat(live.toOptional()).as("PRECONDITION the deploy committed a live pointer")
                        .hasValueSatisfying(pointer -> assertThat(pointer.archivedAt().toOptional()).isEmpty());
        assertThat(archivedAt(jar).toOptional()).as("PRECONDITION the archive stamped the pointer").isPresent();

        index.commitPointers(v1, Map.of(jar.fileName(), live.unwrap())).await().unwrap();

        assertThat(archivedAt(jar).toOptional()).as("a late identical pointer Put does not un-archive the file").isPresent();
        assertThat(failureOf(store.resolve(jar))).isInstanceOf(ArtifactStoreError.Archived.class);
    }

    @Test
    void deploy_whenArchiveCommitsBeforeTheNewFilesPointer_newFileReadsArchived() {
        var store = new AtomicReference<ArtifactStore>();
        var archivedInWindow = new AtomicReference<Result<Unit>>();
        var racing = new ArchiveBeforeCommit(index,
                                             pom.fileName(),
                                             () -> store.get().archive(v1),
                                             archivedInWindow,
                                             new AtomicBoolean());

        store.set(storeOver(storageOver(tier), racing));
        store.get().deploy(jar, jarBytes).await().unwrap();
        store.get().deploy(pom, pomBytes).await();

        assertThat(archivedInWindow.get()).as("PRECONDITION the archive committed between the new file's rejectIfArchived and its"
                                              + " pointer commit")
                                          .isNotNull()
                                          .matches(Result::isSuccess);
        assertThat(index.pointer(pom).await().unwrap().toOptional()).as("PRECONDITION the new file's pointer committed after the archive")
                                                        .hasValueSatisfying(pointer -> assertThat(pointer.archivedAt().toOptional()).isEmpty());
        assertThat(failureOf(store.get().resolve(pom))).as("the new file reads as archived")
                                                       .isInstanceOf(ArtifactStoreError.Archived.class);
        assertThat(store.get().exists(pom).await().unwrap()).as("an archived file does not exist for readers").isFalse();
    }

    @Test
    void resolve_whenThePointersManifestBlockIsMissing_failsResolveFailed() {
        var storage = storageOver(tier);
        var store = storeOver(storage);

        store.deploy(jar, jarBytes).await().unwrap();
        loseManifestOf(storage, jar);

        assertThat(index.pointer(jar).await().unwrap().toOptional()).as("PRECONDITION the pointer is still committed").isPresent();
        assertThat(failureOf(store.resolve(jar))).as("a pointer whose manifest is missing is a lost block, never absent")
                                                 .isInstanceOf(ArtifactStoreError.ResolveFailed.class);
    }

    @Test
    void archive_whenThePointersManifestBlockIsMissing_failsResolveFailed() {
        var storage = storageOver(tier);
        var store = storeOver(storage);

        store.deploy(jar, jarBytes).await().unwrap();
        loseManifestOf(storage, jar);

        assertThat(failureOf(store.archive(v1))).as("archive over a lost manifest fails, never reads the version as absent")
                                                .isInstanceOf(ArtifactStoreError.ResolveFailed.class);
        assertThat(archivedAt(jar).toOptional()).as("the failed archive stamps no pointer").isEmpty();
    }

    @Test
    void versions_whenOnlyAPointerCarriesArchivedAt_omitsTheVersion() {
        var store = storeOver(storageOver(tier));

        store.deploy(jar, jarBytes).await().unwrap();

        var live = index.pointer(jar).await().unwrap().unwrap();

        assertThat(store.versions(v1.groupId(), v1.artifactId()).await().unwrap()).as("PRECONDITION the deployed version is listed")
                                                                                 .contains(v1.version());

        index.commitPointers(v1,
                             Map.of(jar.fileName(),
                                    ArtifactPointerValue.artifactPointerValue(live.manifestBlockId(), Option.some(1_000_000L))))
             .await()
             .unwrap();

        assertThat(index.isArchived(v1).await().unwrap()).as("PRECONDITION the versions-index flag is unset, as after a restore")
                                                         .isFalse();
        assertThat(store.versions(v1.groupId(), v1.artifactId()).await().unwrap()).as("a pointer's archivedAt archives the version for"
                                                                                     + " the listing too")
                                                                                 .doesNotContain(v1.version());
    }

    /// Deletes the manifest block the file's committed pointer names, so the manifest get finds nothing.
    private void loseManifestOf(StorageInstance storage, ArtifactFile file) {
        var manifest = manifestId(index.pointer(file).await().unwrap().unwrap());

        tier.delete(manifest).await().unwrap();

        assertThat(storage.get(manifest).await().unwrap().toOptional()).as("PRECONDITION the manifest block is gone").isEmpty();
    }

    private Option<Long> archivedAt(ArtifactFile file) {
        return index.pointer(file).await().unwrap().flatMap(ArtifactPointerValue::archivedAt);
    }

    private static Cause failureOf(Promise<?> promise) {
        var failure = new AtomicReference<Cause>();

        promise.await().onSuccessRun(Assertions::fail).onFailure(failure::set);

        return failure.get();
    }

    private ArtifactStore storeOver(StorageInstance storage) {
        return storeOver(storage, index);
    }

    /// Zero retention, so a version may be archived as soon as it is stored.
    private static ArtifactStore storeOver(StorageInstance storage, ArtifactVersionIndex index) {
        var dht = new ReplicatedTestDht(3, 2);

        return new ArtifactStoreImpl(dht,
                                     storage,
                                     dht.config().retryPolicy(),
                                     timeSpan(2000).millis(),
                                     timeSpan(1000).millis(),
                                     timeSpan(5000).millis(),
                                     _ -> {},
                                     ArchivePolicy.archivePolicy(timeSpan(0).millis()),
                                     () -> 1_000_000L,
                                     index);
    }

    private static StorageInstance storageOver(StorageTier tier) {
        return StorageInstance.storageInstance("artifacts", List.of(tier), MetadataStore.inMemoryMetadataStore("artifacts"));
    }

    /// The KV state the deploys left: the committed pointer of each file, under its pointer key.
    private Map<AetherKey, AetherValue> committedPointers(List<ArtifactFile> files) {
        var entries = new HashMap<AetherKey, AetherValue>();

        for (var file : files) {
            var key = ArtifactVersionIndex.pointerKey(file).await().unwrap();
            var pointer = index.pointer(file).await().unwrap();

            assertThat(pointer.toOptional()).as("PRECONDITION the deploy of " + file.asString() + " committed a pointer").isPresent();
            pointer.onPresent(value -> entries.put(key, value));
        }

        return entries;
    }

    /// A backup taken and restored through the node's backup codec: only what a backup carries comes back.
    private static Map<AetherKey, AetherValue> restore(Map<AetherKey, AetherValue> entries) {
        var codec = BackupEntryCodec.backupEntryCodec(sliceCodec());

        return codec.encode(1L, entries)
                    .flatMap(codec::decode)
                    .map(BackupEntryCodec.BackupDocument::entries)
                    .unwrap();
    }

    private static Map<BlockId, byte[]> manifestsOf(StorageInstance storage, Map<AetherKey, AetherValue> entries) {
        var manifests = new HashMap<BlockId, byte[]>();

        for (var id : manifestIds(entries)) {
            storage.get(id).await().unwrap().onPresent(bytes -> manifests.put(id, bytes));
        }

        return manifests;
    }

    private static List<BlockId> manifestIds(Map<AetherKey, AetherValue> entries) {
        return entries.entrySet()
                      .stream()
                      .filter(entry -> entry.getKey() instanceof ArtifactPointerKey)
                      .map(Map.Entry::getValue)
                      .filter(ArtifactPointerValue.class::isInstance)
                      .map(ArtifactPointerValue.class::cast)
                      .map(ArtifactPointerTest::manifestId)
                      .toList();
    }

    private static BlockId manifestId(ArtifactPointerValue pointer) {
        return BlockId.fromHex(HexFormat.of().formatHex(pointer.manifestBlockId())).unwrap();
    }

    /// The pointer names a stored manifest whose id is its own SHA-256 and whose chunk list is the content's chunks, in order.
    private static void assertManifestNames(StorageInstance storage, ArtifactPointerValue pointer, byte[] content) {
        var id = manifestId(pointer);
        var bytes = storage.get(id).await().unwrap();

        assertThat(bytes.toOptional()).as("the manifest block is stored").isPresent();
        bytes.onPresent(manifest -> assertManifest(id, manifest, content));
    }

    private static void assertManifest(BlockId id, byte[] manifest, byte[] content) {
        assertThat(BlockId.blockId(manifest).unwrap()).as("content-addressed manifest id").isEqualTo(id);
        assertThat(ArtifactStore.ArtifactMetadata.fromBytes(manifest).map(ArtifactStore.ArtifactMetadata::blockIds).or(List.of()))
            .as("the manifest lists the chunks in order")
            .isEqualTo(chunkIds(content).stream().map(BlockId::hexString).toList());
    }

    private static List<BlockId> chunkIds(byte[] content) {
        var ids = new ArrayList<BlockId>();

        for (var start = 0; start < content.length; start += CHUNK) {
            ids.add(BlockId.blockId(Arrays.copyOfRange(content, start, Math.min(start + CHUNK, content.length))).unwrap());
        }

        return ids;
    }

    private static byte[] pattern(int n, int seed) {
        var out = new byte[n];

        for (var i = 0; i < n; i++) {
            out[i] = (byte) ((i * 7 + seed * 31 + i / 251) % 251);
        }

        return out;
    }

    /// The codec registries a node assembles for the KV value types (as `BackupFixtures.codec()` in aether/slice).
    private static SliceCodec sliceCodec() {
        var codecs = new ArrayList<TypeCodec<?>>();

        codecs.addAll(ArtifactCodecsSlice.CODECS);
        codecs.addAll(SliceCodecsSlice.CODECS);
        codecs.addAll(SliceCodecsSliceApi.CODECS);
        codecs.addAll(StreamCodecsSliceApi.CODECS);
        codecs.addAll(ResourceCodecsSliceApi.CODECS);
        codecs.addAll(DelegationCodecsSlice.CODECS);
        codecs.addAll(GenerationCodecsSlice.CODECS);
        codecs.addAll(BlueprintCodecsSlice.CODECS);
        codecs.addAll(KvstoreCodecsSlice.CODECS);
        codecs.addAll(KvstoreCodecs.CODECS);

        return SliceCodec.sliceCodec(FrameworkCodecs.frameworkCodecs(), codecs);
    }

    /// An index that, on the first pointer commit naming `trigger`, runs `archive` to completion and only then commits: the archive
    /// lands between that deploy's rejectIfArchived and its pointer commit.
    private record ArchiveBeforeCommit(ArtifactVersionIndex delegate,
                                       String trigger,
                                       Supplier<Promise<Unit>> archive,
                                       AtomicReference<Result<Unit>> archived,
                                       AtomicBoolean fired) implements ArtifactVersionIndex {
        @Override
        public Promise<Unit> commitPointers(Artifact artifact, Map<String, ArtifactPointerValue> byFileName) {
            return byFileName.containsKey(trigger) && fired.compareAndSet(false, true)
                   ? archive.get().withResult(archived::set).flatMap(_ -> delegate.commitPointers(artifact, byFileName))
                   : delegate.commitPointers(artifact, byFileName);
        }

        @Override
        public Promise<Unit> publish(Artifact artifact) {
            return delegate.publish(artifact);
        }

        @Override
        public Promise<Unit> archive(Artifact artifact) {
            return delegate.archive(artifact);
        }

        @Override
        public Promise<ArtifactContentValue> bindContent(ArtifactFile file, ArtifactContentValue digest) {
            return delegate.bindContent(file, digest);
        }

        @Override
        public Promise<List<Version>> versions(GroupId groupId, ArtifactId artifactId) {
            return delegate.versions(groupId, artifactId);
        }

        @Override
        public Promise<Unit> requireCapacity(Artifact artifact) {
            return delegate.requireCapacity(artifact);
        }

        @Override
        public Promise<Boolean> isArchived(Artifact artifact) {
            return delegate.isArchived(artifact);
        }

        @Override
        public Promise<Option<ArtifactPointerValue>> pointer(ArtifactFile file) {
            return delegate.pointer(file);
        }

        @Override
        public Promise<Map<String, ArtifactPointerValue>> pointers(Artifact artifact) {
            return delegate.pointers(artifact);
        }
    }

    /// A tier that refuses exactly the manifest block (content that parses as [ArtifactStore.ArtifactMetadata]) and stores chunks.
    private record ManifestRefusingTier(StorageTier delegate) implements StorageTier {
        @Override
        public Promise<Option<byte[]>> get(BlockId id) {
            return delegate.get(id);
        }

        @Override
        public Promise<Unit> put(BlockId id, byte[] content) {
            return ArtifactStore.ArtifactMetadata.fromBytes(content).isPresent()
                   ? cause("manifest put refused").promise()
                   : delegate.put(id, content);
        }

        @Override
        public Promise<Unit> delete(BlockId id) {
            return delegate.delete(id);
        }

        @Override
        public Promise<Boolean> exists(BlockId id) {
            return delegate.exists(id);
        }

        @Override
        public TierLevel level() {
            return delegate.level();
        }

        @Override
        public long usedBytes() {
            return delegate.usedBytes();
        }

        @Override
        public long maxBytes() {
            return delegate.maxBytes();
        }
    }
}
