// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.

package org.pragmatica.aether.resource.artifact;

import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.pragmatica.aether.artifact.Artifact;
import org.pragmatica.aether.resource.artifact.ArtifactStore.ArchivePolicy;
import org.pragmatica.aether.resource.artifact.ArtifactStore.ArtifactStoreError;
import org.pragmatica.aether.resource.artifact.ArtifactStore.DeployResult;
import org.pragmatica.aether.slice.kvstore.AetherValue.ArtifactContentValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.ArtifactPointerValue;
import org.pragmatica.dht.DHTError;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Unit;
import org.pragmatica.storage.BlockId;
import org.pragmatica.storage.MemoryTier;
import org.pragmatica.storage.StorageInstance;
import org.pragmatica.storage.StorageInstance.TierInfo;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.pragmatica.lang.io.TimeSpan.timeSpan;

/// #1778: the built-in store is write-once and monotonic. Every test names the acceptance item it pins; the
/// mutation each one was shown RED under is recorded in the PR.
class ArtifactStoreWriteOnceTest {
    private static final long DAY = 24L * 60 * 60 * 1000;
    private static final ArchivePolicy SEVEN_DAYS = ArchivePolicy.archivePolicy(timeSpan(7).days());
    private static final byte[] CONTENT = "content".getBytes(StandardCharsets.UTF_8);
    private static final byte[] OTHER = "other content".getBytes(StandardCharsets.UTF_8);

    private final Artifact v1 = Artifact.artifact("org.example:lib:1.0.0").unwrap();
    private final Artifact v2 = Artifact.artifact("org.example:lib:2.0.0").unwrap();

    private ReplicatedTestDht dht;
    private AtomicLong now;
    private StorageInstance storage;
    private ArtifactStore store;
    private FlakyIndex index;

    @BeforeEach
    void setup() {
        dht = ReplicatedTestDht.single();
        now = new AtomicLong(1_000_000L);
        storage = StorageInstance.storageInstance("test-artifacts", List.of(MemoryTier.memoryTier(64 * 1024 * 1024)));
        index = new FlakyIndex();
        store = new ArtifactStoreImpl(dht, storage, SEVEN_DAYS, now::get, index);
    }

    /// The versions index with an off switch, so a test can kill the step that runs after the metadata write.
    private static final class FlakyIndex implements ArtifactVersionIndex {
        private final ArtifactVersionIndex delegate = ArtifactVersionIndex.inMemory();
        volatile boolean failing;
        /// The versions-index flag is not backed up, so a restore loses it while every pointer keeps its `archivedAt`.
        volatile boolean flagLost;

        @Override
        public Promise<org.pragmatica.lang.Unit> publish(Artifact artifact) {
            return failing
                   ? DHTError.NO_AVAILABLE_NODES.promise()
                   : delegate.publish(artifact);
        }

        @Override
        public Promise<org.pragmatica.lang.Unit> archive(Artifact artifact) {
            return failing
                   ? DHTError.NO_AVAILABLE_NODES.promise()
                   : delegate.archive(artifact);
        }

        @Override
        public Promise<org.pragmatica.aether.slice.kvstore.AetherValue.ArtifactContentValue> bindContent(ArtifactFile file,
                                                                                                         org.pragmatica.aether.slice.kvstore.AetherValue.ArtifactContentValue digest) {
            return delegate.bindContent(file, digest);
        }

        @Override
        public Promise<List<org.pragmatica.aether.artifact.Version>> versions(org.pragmatica.aether.artifact.GroupId groupId,
                                                                              org.pragmatica.aether.artifact.ArtifactId artifactId) {
            return delegate.versions(groupId, artifactId);
        }

        @Override
        public Promise<org.pragmatica.lang.Unit> requireCapacity(Artifact artifact) {
            return delegate.requireCapacity(artifact);
        }

        @Override
        public Promise<Boolean> isArchived(Artifact artifact) {
            return flagLost
                   ? Promise.success(false)
                   : delegate.isArchived(artifact);
        }

        @Override
        public Promise<Option<ArtifactPointerValue>> pointer(ArtifactFile file) {
            return delegate.pointer(file);
        }

        @Override
        public Promise<Map<String, ArtifactPointerValue>> pointers(Artifact artifact) {
            return delegate.pointers(artifact);
        }

        @Override
        public Promise<org.pragmatica.lang.Unit> commitPointers(Artifact artifact, Map<String, ArtifactPointerValue> byFileName) {
            return delegate.commitPointers(artifact, byFileName);
        }
    }

    /// A storage instance whose reads fail transiently while `failing` is set; everything else is the wrapped instance.
    private record FailingReadStorage(StorageInstance delegate, AtomicBoolean failing) implements StorageInstance {
        @Override
        public Promise<BlockId> put(byte[] content) {
            return delegate.put(content);
        }

        @Override
        public Promise<Option<byte[]>> get(BlockId id) {
            return failing.get()
                   ? DHTError.quorumNotReached(2, 1).promise()
                   : delegate.get(id);
        }

        @Override
        public Promise<Boolean> exists(BlockId id) {
            return delegate.exists(id);
        }

        @Override
        public Promise<Unit> createRef(String name, BlockId id) {
            return delegate.createRef(name, id);
        }

        @Override
        public Option<BlockId> resolveRef(String name) {
            return delegate.resolveRef(name);
        }

        @Override
        public Promise<Unit> deleteRef(String name) {
            return delegate.deleteRef(name);
        }

        @Override
        public Promise<BlockId> putRef(String name, byte[] content) {
            return delegate.putRef(name, content);
        }

        @Override
        public Promise<Unit> delete(BlockId id) {
            return delegate.delete(id);
        }

        @Override
        public Promise<Unit> release(BlockId id) {
            return delegate.release(id);
        }

        @Override
        public String name() {
            return delegate.name();
        }

        @Override
        public List<TierInfo> tierInfo() {
            return delegate.tierInfo();
        }

        @Override
        public void shutdown() {
            delegate.shutdown();
        }
    }

    private ArtifactStore newStore(ReplicatedTestDht backing) {
        return new ArtifactStoreImpl(backing, storage, SEVEN_DAYS, now::get);
    }

    private Option<ArtifactPointerValue> pointerOf(ArtifactFile file) {
        return index.pointer(file).await().onFailureRun(Assertions::fail).unwrap();
    }

    private Map<String, ArtifactPointerValue> committedPointers(Artifact artifact) {
        return index.pointers(artifact).await().onFailureRun(Assertions::fail).unwrap();
    }

    /// The manifest block the file's pointer names, as text: `size:chunks:md5:sha1:sha256:deployedAt:blockIds`.
    private String manifestText(ArtifactFile file) {
        var id = ArtifactLiveSet.manifestId(pointerOf(file).unwrap()).unwrap();

        return new String(storage.get(id).await().unwrap().unwrap(), StandardCharsets.UTF_8);
    }

    private boolean chunkStored(byte[] content) {
        return storage.exists(BlockId.blockId(content).unwrap()).await().unwrap();
    }

    /// Commits, for `into`, a pointer to a copy of `from`'s manifest with one field changed. A manifest is content-addressed and a
    /// committed pointer keeps its manifest id, so a tampered manifest can only be reached through a pointer that is new.
    private void commitTamperedManifest(ArtifactFile from, ArtifactFile into, int field, String value) {
        var parts = manifestText(from).split(":");

        parts[field] = value;

        var tampered = storage.put(String.join(":", parts).getBytes(StandardCharsets.UTF_8)).await().unwrap();

        index.commitPointers(into.artifact(),
                             Map.of(into.fileName(), ArtifactPointerValue.artifactPointerValue(tampered.hash(), Option.none())))
             .await()
             .onFailureRun(Assertions::fail);
    }

    private DeployResult deploy(Artifact artifact, byte[] content) {
        return store.deploy(artifact, content).await().onFailureRun(Assertions::fail).unwrap();
    }

    private static Cause failureOf(Promise<?> promise) {
        var failure = new AtomicReference<Cause>();

        promise.await().onSuccessRun(Assertions::fail).onFailure(failure::set);

        return failure.get();
    }

    private List<String> listedVersions() {
        return store.versions(v1.groupId(), v1.artifactId())
                    .await()
                    .onFailureRun(Assertions::fail)
                    .unwrap()
                    .stream()
                    .map(v -> v.withQualifier())
                    .sorted()
                    .toList();
    }

    @Nested
    class WriteOnceContent {
        @Test
        void deploy_refusesWithBothDigests_whenContentDiffers() {
            var first = deploy(v1, CONTENT);

            var cause = failureOf(store.deploy(v1, OTHER));

            assertThat(cause).isInstanceOf(ArtifactStoreError.ContentConflict.class);

            var conflict = (ArtifactStoreError.ContentConflict) cause;

            assertThat(conflict.stored().sha1()).isEqualTo(first.sha1());
            assertThat(conflict.offered().sha1()).isNotEqualTo(first.sha1()).hasSize(40);
            assertThat(conflict.message()).contains("size: stored=" + CONTENT.length + ", offered=" + OTHER.length)
                                          .contains("md5: stored=" + digest("MD5", CONTENT) + ", offered=" + digest("MD5", OTHER))
                                          .contains("sha1: stored=" + first.sha1() + ", offered=" + digest("SHA-1", OTHER))
                                          .contains("sha256: stored=" + digest("SHA-256", CONTENT) + ", offered=" + digest("SHA-256", OTHER));
        }

        @Test
        void deploy_keepsTheStoredBytesAndMetadata_whenDifferentContentIsRefused() {
            deploy(v1, CONTENT);
            var pointerBefore = pointerOf(ArtifactFile.primary(v1));

            failureOf(store.deploy(v1, OTHER));

            assertThat(pointerOf(ArtifactFile.primary(v1))).as("the pointer still names the stored manifest").isEqualTo(pointerBefore);
            assertThat(store.resolve(v1).await().onFailureRun(Assertions::fail).unwrap()).isEqualTo(CONTENT);
        }

        @Test
        void deploy_isIdempotent_whenContentIsIdentical() {
            var first = deploy(v1, CONTENT);
            var pointerBefore = pointerOf(ArtifactFile.primary(v1));
            var manifestBefore = manifestText(ArtifactFile.primary(v1));
            now.addAndGet(DAY);

            var again = deploy(v1, CONTENT);

            assertThat(first.alreadyPresent()).isFalse();
            assertThat(again.alreadyPresent()).isTrue();
            assertThat(again.sha1()).isEqualTo(first.sha1());
            assertThat(pointerOf(ArtifactFile.primary(v1))).as("not re-pointed").isEqualTo(pointerBefore);
            assertThat(manifestText(ArtifactFile.primary(v1))).as("not rewritten").isEqualTo(manifestBefore);
            assertThat(listedVersions()).containsExactly("1.0.0");
        }

        @Test
        void deploy_refusesALoser_whenAnotherDigestIsAlreadyBoundToTheCoordinate_andUploadsNothing() {
            // Another uploader's digest was committed first; its metadata has not landed yet.
            index.bindContent(ArtifactFile.primary(v1), new ArtifactContentValue(OTHER.length, "other-md5", "other-sha1", "other-sha256", 0L))
                 .await()
                 .onFailureRun(Assertions::fail);

            var cause = failureOf(store.deploy(v1, CONTENT));

            assertThat(cause).isInstanceOf(ArtifactStoreError.ContentConflict.class);
            assertThat(((ArtifactStoreError.ContentConflict) cause).stored().sha1()).isEqualTo("other-sha1");
            assertThat(chunkStored(CONTENT)).as("a loser uploads no chunk").isFalse();
            assertThat(committedPointers(v1)).as("a loser commits no pointer").isEmpty();
        }

        @Test
        void deploy_refusesAnOfferWhoseMd5AndSha1MatchTheBinding_butWhoseSha256Differs() {
            // A collision of the two old digests: same size, same MD5, same SHA-1, a different SHA-256.
            index.bindContent(ArtifactFile.primary(v1),
                              new ArtifactContentValue(CONTENT.length, digest("MD5", CONTENT), digest("SHA-1", CONTENT), "a-different-sha256", 0L))
                 .await()
                 .onFailureRun(Assertions::fail);

            var cause = failureOf(store.deploy(v1, CONTENT));

            assertThat(cause).isInstanceOf(ArtifactStoreError.ContentConflict.class);
            assertThat(cause.message()).as("names ONLY what differs, never the same digest twice")
                                       .contains("sha256: stored=a-different-sha256, offered=" + digest("SHA-256", CONTENT))
                                       .doesNotContain("md5:")
                                       .doesNotContain("sha1:")
                                       .doesNotContain("size:");
            assertThat(chunkStored(CONTENT)).as("nothing of the loser is uploaded").isFalse();
            assertThat(committedPointers(v1)).as("a loser commits no pointer").isEmpty();
        }

        @Test
        void deploy_refusesAnIdenticalMd5AndSha1_whenTheStoredSha256Differs() {
            deploy(v1, CONTENT);
            // v2's pointer names a copy of v1's manifest whose stored SHA-256 differs; the offer has the same size, MD5 and SHA-1.
            commitTamperedManifest(ArtifactFile.primary(v1), ArtifactFile.primary(v2), 4, "tampered-sha256");

            assertThat(failureOf(store.deploy(v2, CONTENT))).isInstanceOf(ArtifactStoreError.ContentConflict.class);
        }

        private String digest(String algorithm, byte[] bytes) {
            try {
                return java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance(algorithm).digest(bytes));
            } catch (java.security.NoSuchAlgorithmException e) {
                throw new IllegalStateException(e);
            }
        }

        @Test
        void deploy_namesOnlyTheSizeWhenOnlyTheSizeDiffers() {
            index.bindContent(ArtifactFile.primary(v1),
                              new ArtifactContentValue(CONTENT.length + 1, digest("MD5", CONTENT), digest("SHA-1", CONTENT), digest("SHA-256", CONTENT), 0L))
                 .await()
                 .onFailureRun(Assertions::fail);

            assertThat(failureOf(store.deploy(v1, CONTENT)).message()).contains("size: stored=" + (CONTENT.length + 1) + ", offered=" + CONTENT.length)
                                                                      .doesNotContain("md5:")
                                                                      .doesNotContain("sha1:")
                                                                      .doesNotContain("sha256:");
        }

        @Test
        void deploy_keepsTheOriginalDeployTime_whenAnIdenticalRePutRewritesMissingMetadata() {
            // An interrupted first attempt: its digest, with its deploy time, is bound, and no manifest or pointer was written.
            var bound = new ArtifactContentValue(CONTENT.length,
                                                 digest("MD5", CONTENT),
                                                 digest("SHA-1", CONTENT),
                                                 digest("SHA-256", CONTENT),
                                                 now.get());

            index.bindContent(ArtifactFile.primary(v1), bound).await().onFailureRun(Assertions::fail);
            now.addAndGet(DAY);

            deploy(v1, CONTENT);

            assertThat(manifestText(ArtifactFile.primary(v1)).split(":")[5])
                .as("write-once means the metadata is immutable too: the rewrite keeps the first deploy time")
                .isEqualTo(String.valueOf(bound.deployedAt()));
        }

        @Test
        void deploy_completesTheWrite_whenItsOwnDigestWasBoundByAnInterruptedEarlierAttempt() {
            var first = deploy(v1, CONTENT);

            assertThat(first.alreadyPresent()).isFalse();
            assertThat(store.resolve(v1).await().onFailureRun(Assertions::fail).unwrap()).isEqualTo(CONTENT);
        }

        @Test
        void deploy_comparesEachFileOfAVersionOnItsOwn() {
            var pom = ArtifactFile.artifactFile(v1, "", "pom");

            deploy(v1, CONTENT);

            assertThat(store.deploy(pom, OTHER).await().onFailureRun(Assertions::fail).unwrap().alreadyPresent())
                .as("the pom is a different file, so different bytes are not a conflict").isFalse();
        }

        @Test
        void deploy_failsWithoutWriting_whenTheExistenceCheckFailsTransiently() {
            // The existence check is the read of the manifest a committed pointer names.
            var failing = new AtomicBoolean();
            var local = new ArtifactStoreImpl(dht, new FailingReadStorage(storage, failing), SEVEN_DAYS, now::get, index);

            local.deploy(v1, CONTENT).await().onFailureRun(Assertions::fail);
            var pointerBefore = pointerOf(ArtifactFile.primary(v1));
            failing.set(true);

            var cause = failureOf(local.deploy(v1, OTHER));

            failing.set(false);
            assertThat(cause.isTransient()).as("answered as retryable, never as absent").isTrue();
            assertThat(pointerOf(ArtifactFile.primary(v1))).as("a failed check must not overwrite stored content (#1795)")
                                                           .isEqualTo(pointerBefore);
            assertThat(chunkStored(OTHER)).as("and uploads nothing").isFalse();
            assertThat(local.resolve(v1).await().onFailureRun(Assertions::fail).unwrap()).isEqualTo(CONTENT);
        }

        @Test
        void deploy_reassertsRegistration_whenAnIdenticalRePutFollowsAPartialFirstDeploy() {
            index.failing = true;
            failureOf(store.deploy(v1, CONTENT));
            index.failing = false;

            assertThat(listedVersions()).as("the first deploy died before listing the version").isEmpty();

            var retry = deploy(v1, CONTENT);

            assertThat(retry.alreadyPresent()).isTrue();
            assertThat(listedVersions()).as("the identical re-put completes the registration").containsExactly("1.0.0");
        }
    }

    @Nested
    class NoSnapshot {
        @Test
        void deploy_refusesSnapshotVersions_withoutTouchingTheDht() {
            for (var coordinates : List.of("org.example:lib:1.0.0-SNAPSHOT",
                                           "org.example:lib:1.0.0-rc4-SNAPSHOT",
                                           "org.example:lib:2.0.0-snapshot")) {
                var cause = failureOf(store.deploy(Artifact.artifact(coordinates).unwrap(), CONTENT));

                assertThat(cause).as(coordinates).isInstanceOf(ArtifactStoreError.SnapshotRefused.class);
                assertThat(cause.message()).contains("SNAPSHOT").contains("Local repository");
            }

            assertThat(dht.puts).as("refused before any write").isEmpty();
            assertThat(dht.union()).isEmpty();
            assertThat(chunkStored(CONTENT)).as("and before any upload").isFalse();
            assertThat(committedPointers(Artifact.artifact("org.example:lib:1.0.0-SNAPSHOT").unwrap())).as("and before any pointer").isEmpty();
        }

        @Test
        void deploy_acceptsAQualifierThatOnlyLooksLikeAReleaseCandidate() {
            deploy(Artifact.artifact("org.example:lib:1.0.0-rc4").unwrap(), CONTENT);

            assertThat(listedVersions()).containsExactly("1.0.0-rc4");
        }
    }

    @Nested
    class Archive {
        @Test
        void archive_refusesAVersionYoungerThanTheRetention() {
            deploy(v1, CONTENT);
            now.addAndGet(7 * DAY - 1);

            var cause = failureOf(store.archive(v1));

            assertThat(cause).isInstanceOf(ArtifactStoreError.RetentionNotElapsed.class);
            assertThat(store.resolve(v1).await().isSuccess()).as("still resolves").isTrue();
        }

        @Test
        void archive_honoursANonDefaultRetention() {
            var oneHour = new ArtifactStoreImpl(dht, storage, ArchivePolicy.archivePolicy(timeSpan(1).hours()), now::get);
            oneHour.deploy(v1, CONTENT).await().onFailureRun(Assertions::fail);
            now.addAndGet(60L * 60 * 1000 - 1);

            assertThat(failureOf(oneHour.archive(v1))).as("one millisecond short of the configured hour")
                                                      .isInstanceOf(ArtifactStoreError.RetentionNotElapsed.class);

            now.addAndGet(1);

            oneHour.archive(v1).await().onFailureRun(Assertions::fail);

            assertThat(failureOf(oneHour.resolve(v1))).isInstanceOf(ArtifactStoreError.Archived.class);
        }

        @Test
        void archive_failsForAVersionNeverWritten() {
            assertThat(failureOf(store.archive(v1))).isInstanceOf(ArtifactStoreError.VersionNotFound.class);
            assertThat(committedPointers(v1)).as("nothing is stamped for a version that was never written").isEmpty();
            assertThat(index.isArchived(v1).await().unwrap()).as("and the version is not flagged").isFalse();
        }

        @Test
        void archive_makesTheVersionUnavailableButKeepsEveryKey() {
            deploy(v1, CONTENT);
            store.deploy(ArtifactFile.artifactFile(v1, "", "pom"), OTHER).await().onFailureRun(Assertions::fail);
            var pointersBefore = committedPointers(v1);
            now.addAndGet(7 * DAY);

            store.archive(v1).await().onFailureRun(Assertions::fail);

            assertThat(failureOf(store.resolve(v1))).isInstanceOf(ArtifactStoreError.Archived.class);
            assertThat(failureOf(store.resolve(ArtifactFile.artifactFile(v1, "", "pom"))))
                .as("archive is version-wide").isInstanceOf(ArtifactStoreError.Archived.class);
            assertThat(store.exists(v1).await().unwrap()).isFalse();
            assertThat(listedVersions()).as("delisted").isEmpty();
            var pointersAfter = committedPointers(v1);

            assertThat(pointersAfter.keySet()).as("every pointer is kept; absent still means never written")
                                              .containsExactlyInAnyOrderElementsOf(pointersBefore.keySet());
            pointersBefore.forEach((file, before) -> assertThat(pointersAfter.get(file).manifestBlockId()).as(file + " still names its manifest")
                                                                                                         .isEqualTo(before.manifestBlockId()));
            assertThat(pointersAfter.values()).as("the archive is the stamp on every pointer of the version")
                                              .allMatch(pointer -> pointer.archivedAt().isPresent());
            assertThat(store.metadata(v1).await().unwrap().isPresent()).as("the manifest itself is kept").isTrue();
        }

        @Test
        void archive_leavesOtherVersionsAlone() {
            deploy(v1, CONTENT);
            deploy(v2, CONTENT);
            now.addAndGet(7 * DAY);

            store.archive(v1).await().onFailureRun(Assertions::fail);

            assertThat(listedVersions()).containsExactly("2.0.0");
            assertThat(store.resolve(v2).await().isSuccess()).isTrue();
        }

        @Test
        void archive_isIdempotent_andWritesTheMarkerOnce() {
            deploy(v1, CONTENT);
            now.addAndGet(7 * DAY);
            store.archive(v1).await().onFailureRun(Assertions::fail);
            var stamp = pointerOf(ArtifactFile.primary(v1)).unwrap().archivedAt();
            now.addAndGet(DAY);

            store.archive(v1).await().onFailureRun(Assertions::fail);

            assertThat(pointerOf(ArtifactFile.primary(v1)).unwrap().archivedAt()).as("the first archive time is never rewritten")
                                                                                 .isEqualTo(stamp);
            assertThat(listedVersions()).isEmpty();
        }

        @Test
        void archive_completesAnInterruptedArchive_onRerun() {
            deploy(v1, CONTENT);
            now.addAndGet(7 * DAY);
            index.failing = true;
            failureOf(store.archive(v1));
            index.failing = false;

            assertThat(failureOf(store.resolve(v1))).as("the pointer stamps landed first, so reads already refuse")
                                                    .isInstanceOf(ArtifactStoreError.Archived.class);
            assertThat(index.isArchived(v1).await().unwrap()).as("only the versions-list flag is missing").isFalse();

            store.archive(v1).await().onFailureRun(Assertions::fail);

            assertThat(index.isArchived(v1).await().unwrap()).as("the rerun sets the flag").isTrue();
            assertThat(listedVersions()).isEmpty();
        }
    }

    @Nested
    class NeverResurrected {
        @BeforeEach
        void archiveV1() {
            deploy(v1, CONTENT);
            now.addAndGet(7 * DAY);
            store.archive(v1).await().onFailureRun(Assertions::fail);
        }

        @Test
        void deploy_refusesAnArchivedVersion_whetherTheContentIsIdenticalOrNot() {
            assertThat(failureOf(store.deploy(v1, CONTENT))).as("an identical re-put is not a way back")
                                                            .isInstanceOf(ArtifactStoreError.Archived.class);
            assertThat(failureOf(store.deploy(v1, OTHER))).isInstanceOf(ArtifactStoreError.Archived.class);
            assertThat(failureOf(store.deploy(ArtifactFile.artifactFile(v1, "sources", "jar"), CONTENT)))
                .as("nor does an archived version take new files").isInstanceOf(ArtifactStoreError.Archived.class);
            assertThat(listedVersions()).isEmpty();
        }

        @Test
        void store_neverRemovesOrRewritesAKey_acrossDeployArchiveAndRedeploy() {
            var pointer = pointerOf(ArtifactFile.primary(v1)).unwrap();
            var manifest = manifestText(ArtifactFile.primary(v1));

            failureOf(store.deploy(v1, CONTENT));
            store.archive(v1).await().onFailureRun(Assertions::fail);

            assertThat(dht.removes).as("archive replaces delete: no key is ever removed").isEmpty();
            assertThat(dht.puts).as("the DHT holds no artifact key at all").isEmpty();
            assertThat(pointerOf(ArtifactFile.primary(v1)).unwrap().manifestBlockId()).as("the pointer is never re-pointed")
                                                                                      .isEqualTo(pointer.manifestBlockId());
            assertThat(pointerOf(ArtifactFile.primary(v1)).unwrap().archivedAt()).as("the archive stamp is written once")
                                                                                 .isEqualTo(pointer.archivedAt());
            assertThat(manifestText(ArtifactFile.primary(v1))).as("the manifest is written exactly once").isEqualTo(manifest);
        }

        @Test
        void resolve_staysArchived_whenOneReplicaMissedTheArchiveWrite() {
            // Restated: the archive writes the pointer stamps and then the versions-list flag. When the flag write never lands,
            // the pointers still carry archivedAt, and every reader obeys them.
            deploy(v2, CONTENT);
            now.addAndGet(7 * DAY);
            index.failing = true;
            failureOf(store.archive(v2));
            index.failing = false;

            assertThat(index.isArchived(v2).await().unwrap()).as("the flag missed the archive").isFalse();
            assertThat(failureOf(store.resolve(v2))).as("resolve").isInstanceOf(ArtifactStoreError.Archived.class);
            assertThat(failureOf(store.deploy(v2, CONTENT))).as("re-put").isInstanceOf(ArtifactStoreError.Archived.class);
            assertThat(store.exists(v2).await().unwrap()).as("exists").isFalse();
        }

        @Test
        void resolve_staysArchived_whenTheMarkerIsLostOnEveryReplicaThatAnswers() {
            // Restated: the flag is not backed up, so a restore loses it on every node while every pointer keeps archivedAt.
            deploy(v2, CONTENT);
            now.addAndGet(7 * DAY);
            store.archive(v2).await().onFailureRun(Assertions::fail);
            index.flagLost = true;

            assertThat(failureOf(store.resolve(v2))).as("resolve").isInstanceOf(ArtifactStoreError.Archived.class);
            assertThat(failureOf(store.deploy(v2, CONTENT))).as("re-put").isInstanceOf(ArtifactStoreError.Archived.class);
            assertThat(store.exists(v2).await().unwrap()).as("exists").isFalse();
        }

        @Test
        void publishingAnotherVersion_doesNotUnflagTheArchivedOne() {
            deploy(v2, CONTENT);

            assertThat(listedVersions()).as("v1 stays archived, v2 is listed").containsExactly("2.0.0");
        }
    }

    /// The versions list moved to the consensus KV plane (#1778); its concurrency is pinned where the applier lives,
    /// in `aether/node` (`ArtifactVersionsConsensusTest`). What stays here is the per-version FILE list in the DHT.
    /// A1/A3 (#1778): the index bounds the PRESENT versions of one artifact. A new version past the bound is refused
    /// before anything is uploaded; nothing present is dropped and nothing archived is resurrected.
    @Nested
    class VersionBound {
        private ArtifactVersionIndex boundedIndex;

        private ArtifactStore bounded(int maxLive) {
            boundedIndex = ArtifactVersionIndex.inMemory(maxLive);

            return new ArtifactStoreImpl(dht, storage, SEVEN_DAYS, now::get, boundedIndex);
        }

        @Test
        void deploy_refusesANewVersionPastTheBound_uploadsNothing_andKeepsTheExistingOnes() {
            var small = bounded(1);

            small.deploy(v1, CONTENT).await().onFailureRun(Assertions::fail);

            var cause = failureOf(small.deploy(v2, OTHER));

            assertThat(cause).isInstanceOf(ArtifactStoreError.VersionLimitReached.class);
            assertThat(cause.message()).contains("org.example:lib").contains("1 present versions").contains("artifact_max_versions");
            assertThat(chunkStored(OTHER)).as("a refused version uploads nothing").isFalse();
            assertThat(boundedIndex.pointers(v2).await().unwrap()).as("and commits no pointer").isEmpty();
            assertThat(small.versions(v1.groupId(), v1.artifactId()).await().unwrap()).extracting(v -> v.withQualifier()).containsExactly("1.0.0");
            assertThat(small.resolve(v1).await().isSuccess()).isTrue();
        }

        @Test
        void deploy_refusedForWantOfRoom_leavesTheCoordinateUnbound() {
            var small = bounded(1);

            small.deploy(v1, CONTENT).await().onFailureRun(Assertions::fail);
            assertThat(failureOf(small.deploy(v2, CONTENT))).isInstanceOf(ArtifactStoreError.VersionLimitReached.class);
            now.addAndGet(7 * DAY);
            small.archive(v1).await().onFailureRun(Assertions::fail);

            small.deploy(v2, OTHER).await().onFailureRun(Assertions::fail);
        }

        @Test
        void deploy_stillAcceptsAFileOfAnExistingVersion_atTheBound() {
            var small = bounded(1);

            small.deploy(v1, CONTENT).await().onFailureRun(Assertions::fail);

            small.deploy(ArtifactFile.artifactFile(v1, "", "pom"), OTHER).await().onFailureRun(Assertions::fail);
        }

        @Test
        void archivingAVersion_freesRoom_butAnArchivedVersionStaysArchived() {
            var small = bounded(1);

            small.deploy(v1, CONTENT).await().onFailureRun(Assertions::fail);
            now.addAndGet(7 * DAY);
            small.archive(v1).await().onFailureRun(Assertions::fail);

            small.deploy(v2, CONTENT).await().onFailureRun(Assertions::fail);

            assertThat(failureOf(small.deploy(v1, CONTENT))).as("room was freed, the archived version was not brought back")
                                                            .isInstanceOf(ArtifactStoreError.Archived.class);
            assertThat(small.versions(v1.groupId(), v1.artifactId()).await().unwrap()).extracting(v -> v.withQualifier()).containsExactly("2.0.0");
        }
    }

    @Nested
    class GrowOnlyFiles {
        @Test
        void files_keepEveryFile_whenPublishedConcurrentlyThroughOneNode() {
            // Restated: the per-version file list is the set of committed pointers, one per file, each a grow-only put. There is no
            // list to read, merge and rewrite, so two deploys in flight cannot erase each other's file.
            var jar = store.deploy(v1, CONTENT);
            var pom = store.deploy(ArtifactFile.artifactFile(v1, "", "pom"), OTHER);

            jar.await().onFailureRun(Assertions::fail);
            pom.await().onFailureRun(Assertions::fail);

            assertThat(committedPointers(v1).keySet()).containsExactlyInAnyOrder("lib-1.0.0.jar", "lib-1.0.0.pom");
        }

        @Test
        void versions_keepEveryVersion_whenManyArePublishedAtOnce() {
            var publishes = new ArrayList<Promise<DeployResult>>();

            for (var i = 1; i <= 12; i++) {
                publishes.add(store.deploy(Artifact.artifact("org.example:lib:" + i + ".0.0").unwrap(), CONTENT));
            }

            publishes.forEach(p -> p.await().onFailureRun(Assertions::fail));

            assertThat(listedVersions()).hasSize(12);
        }
    }
}
