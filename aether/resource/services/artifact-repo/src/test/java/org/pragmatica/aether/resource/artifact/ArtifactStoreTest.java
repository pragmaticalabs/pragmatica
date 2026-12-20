// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.

package org.pragmatica.aether.resource.artifact;

import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.pragmatica.aether.artifact.Artifact;
import org.pragmatica.aether.artifact.Version;
import org.pragmatica.aether.resource.artifact.ArtifactStore.ArtifactStoreError;
import org.pragmatica.aether.slice.kvstore.AetherValue.ArtifactPointerValue;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.storage.BlockId;
import org.pragmatica.storage.MemoryTier;
import org.pragmatica.storage.StorageInstance;
import org.pragmatica.storage.StorageInstance.TierInfo;
import org.pragmatica.dht.DHTClient;
import org.pragmatica.dht.DHTConfig;
import org.pragmatica.dht.DHTError;
import org.pragmatica.dht.Partition;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.io.CoreError;
import org.pragmatica.lang.io.TimeSpan;
import org.pragmatica.lang.utils.SharedScheduler;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.pragmatica.lang.io.TimeSpan.timeSpan;

class ArtifactStoreTest {
    private static final int CHUNK_SIZE = 64 * 1024;

    private ConcurrentHashMap<String, byte[]> dhtStorage;
    private ArtifactStore store;
    private ArtifactVersionIndex versionIndex;
    private StorageInstance storageInstance;

    @BeforeEach
    void setup() {
        dhtStorage = new ConcurrentHashMap<>();
        storageInstance = StorageInstance.storageInstance("test-artifacts",
                                                             List.of(MemoryTier.memoryTier(64 * 1024 * 1024)));
        versionIndex = ArtifactVersionIndex.inMemory();
        store = ArtifactStore.artifactStore(testDht(), storageInstance, ArtifactStore.ArchivePolicy.DEFAULT, versionIndex);
    }

    @Nested
    class DeployTests {
        @Test
        void deploy_smallContent_storesChunksAndMetadata() {
            var artifact = Artifact.artifact("org.example:test-artifact:1.0.0").unwrap();
            var content = "small test content".getBytes(StandardCharsets.UTF_8);

            store.deploy(artifact, content)
                 .await()
                 .onFailureRun(Assertions::fail);

            store.exists(artifact)
                 .await()
                 .onFailureRun(Assertions::fail)
                 .onSuccess(exists -> assertThat(exists).isTrue());
        }

        @Test
        void deploy_largeContent_chunksCorrectly() {
            var artifact = Artifact.artifact("org.example:large-artifact:1.0.0").unwrap();
            var content = new byte[CHUNK_SIZE * 3 + 100];
            fillWithPattern(content);

            store.deploy(artifact, content)
                 .await()
                 .onFailureRun(Assertions::fail);

            store.resolveWithMetadata(artifact)
                 .await()
                 .onFailureRun(Assertions::fail)
                 .onSuccess(resolved -> {
                     assertThat(resolved.content()).isEqualTo(content);
                     assertThat(resolved.metadata().chunkCount()).isEqualTo(4);
                 });
        }

        @Test
        void deploy_exactChunkSize_noExtraChunk() {
            var artifact = Artifact.artifact("org.example:exact-chunk:1.0.0").unwrap();
            var content = new byte[CHUNK_SIZE];
            fillWithPattern(content);

            store.deploy(artifact, content)
                 .await()
                 .onFailureRun(Assertions::fail);

            store.resolveWithMetadata(artifact)
                 .await()
                 .onFailureRun(Assertions::fail)
                 .onSuccess(resolved -> assertThat(resolved.metadata().chunkCount()).isEqualTo(1));
        }

        @Test
        void deploy_oneByteOverChunkSize_twoChunks() {
            var artifact = Artifact.artifact("org.example:over-chunk:1.0.0").unwrap();
            var content = new byte[CHUNK_SIZE + 1];
            fillWithPattern(content);

            store.deploy(artifact, content)
                 .await()
                 .onFailureRun(Assertions::fail);

            store.resolveWithMetadata(artifact)
                 .await()
                 .onFailureRun(Assertions::fail)
                 .onSuccess(resolved -> assertThat(resolved.metadata().chunkCount()).isEqualTo(2));
        }

        @Test
        void deploy_returnsBlockIdsInMetadata() {
            var artifact = Artifact.artifact("org.example:blockid-test:1.0.0").unwrap();
            var content = new byte[CHUNK_SIZE * 2 + 500];
            fillWithPattern(content);

            store.deploy(artifact, content)
                 .await()
                 .onFailureRun(Assertions::fail);

            store.resolveWithMetadata(artifact)
                 .await()
                 .onFailureRun(Assertions::fail)
                 .onSuccess(resolved -> {
                     assertThat(resolved.metadata().blockIds()).hasSize(3);
                     resolved.metadata().blockIds()
                             .forEach(hex -> assertThat(hex).matches("[0-9a-f]{64}"));
                 });
        }
    }

    @Nested
    class ResolveTests {
        @Test
        void resolve_deployedArtifact_returnsOriginalContent() {
            var artifact = Artifact.artifact("org.example:resolve-test:1.0.0").unwrap();
            var content = "content to deploy and then resolve".getBytes(StandardCharsets.UTF_8);

            store.deploy(artifact, content)
                 .await()
                 .onFailureRun(Assertions::fail);

            store.resolve(artifact)
                 .await()
                 .onFailureRun(Assertions::fail)
                 .onSuccess(resolved -> assertThat(resolved).isEqualTo(content));
        }

        @Test
        void resolveWithMetadata_deployedArtifact_returnsCorrectMetadata() {
            var artifact = Artifact.artifact("org.example:meta-test:1.0.0").unwrap();
            var content = new byte[CHUNK_SIZE * 2 + 500];
            fillWithPattern(content);

            store.deploy(artifact, content)
                 .await()
                 .onFailureRun(Assertions::fail);

            store.resolveWithMetadata(artifact)
                 .await()
                 .onFailureRun(Assertions::fail)
                 .onSuccess(resolved -> {
                     assertThat(resolved.metadata().size()).isEqualTo(content.length);
                     assertThat(resolved.metadata().chunkCount()).isEqualTo(3);
                     assertThat(resolved.metadata().md5()).isNotEmpty();
                     assertThat(resolved.metadata().sha1()).isNotEmpty();
                     assertThat(resolved.metadata().deployedAt()).isGreaterThan(0);
                 });
        }
    }

    @Nested
    class ExistsTests {
        @Test
        void exists_nonExistentArtifact_returnsFalse() {
            var artifact = Artifact.artifact("org.example:missing:1.0.0").unwrap();

            store.exists(artifact)
                 .await()
                 .onFailureRun(Assertions::fail)
                 .onSuccess(exists -> assertThat(exists).isFalse());
        }
    }

    /// #281, restated by D7 (U2 artifact pointers): the storage format is one committed POINTER per file, keyed by the EXACT file
    /// name, the primary jar included; the DHT holds no artifact key, and a pre-#281 or pre-D7 DHT key is never read.
    @Nested
    class KeyShapeTests {
        @Test
        void deploy_writesOneMetaKeyPerFile_underTheLiteralShape() {
            var artifact = Artifact.artifact("org.example:keyed:1.0.0-rc4").unwrap();
            var content = "bytes".getBytes(StandardCharsets.UTF_8);

            store.deploy(artifact, content).await().onFailureRun(Assertions::fail);
            store.deploy(ArtifactFile.artifactFile(artifact, "", "pom"), content).await().onFailureRun(Assertions::fail);
            store.deploy(ArtifactFile.artifactFile(artifact, "sources", "jar"), content).await().onFailureRun(Assertions::fail);

            assertThat(versionIndex.pointers(artifact).await().unwrap().keySet()).containsExactlyInAnyOrder(
                "keyed-1.0.0-rc4.jar",
                "keyed-1.0.0-rc4.pom",
                "keyed-1.0.0-rc4-sources.jar");
            assertThat(dhtStorage.keySet()).as("no artifact key in the DHT").noneMatch(key -> key.startsWith("artifacts/"));
        }

        @Test
        void legacyGavOnlyKey_isNotRead() {
            var artifact = Artifact.artifact("org.example:legacy:1.0.0").unwrap();
            var bytes = "bytes".getBytes(StandardCharsets.UTF_8);

            // The pre-#281 GAV-only key and the pre-D7 per-file key: neither names a deployed file any more.
            dhtStorage.put("artifacts/org.example/legacy/1.0.0/meta", bytes);
            dhtStorage.put("artifacts/org.example/legacy/1.0.0/legacy-1.0.0.jar/meta", bytes);

            store.exists(artifact)
                 .await()
                 .onFailureRun(Assertions::fail)
                 .onSuccess(exists -> assertThat(exists).as("no legacy read fallback").isFalse());
        }
    }

    @Nested
    class VersionsTests {
        @Test
        void versions_afterMultipleDeploys_listsAll() {
            var v1 = Artifact.artifact("org.example:versioned:1.0.0").unwrap();
            var v2 = Artifact.artifact("org.example:versioned:2.0.0").unwrap();
            var content = "version content".getBytes(StandardCharsets.UTF_8);

            store.deploy(v1, content)
                 .await()
                 .onFailureRun(Assertions::fail);

            store.deploy(v2, content)
                 .await()
                 .onFailureRun(Assertions::fail);

            store.versions(v1.groupId(), v1.artifactId())
                 .await()
                 .onFailureRun(Assertions::fail)
                 .onSuccess(versions -> {
                     assertThat(versions).hasSize(2);
                     assertThat(versions.stream().map(v -> v.withQualifier()).toList())
                             .containsExactlyInAnyOrder("1.0.0", "2.0.0");
                 });
        }
    }

    @Nested
    class BoundedFanOutTests {
        private static final int MAX_CONCURRENT_CHUNKS = 8;

        /// Round-trip proof that order is preserved across batch boundaries: 21 distinct
        /// chunks (> MAX_CONCURRENT_CHUNKS=8 → 3 batches of 8/8/5) deployed and resolved must
        /// reassemble byte-exactly. Distinct per-chunk content guarantees 21 distinct BlockIds,
        /// so any cross-batch reordering of blockIds (deploy metadata) or block fetches
        /// (resolve) corrupts the result and fails equality.
        @Test
        void deployResolve_multiChunkAcrossBatchBoundaries_roundTripsByteExact() {
            var artifact = Artifact.artifact("org.example:bounded-roundtrip:1.0.0").unwrap();
            var content = new byte[CHUNK_SIZE * 20 + 100];  // 21 chunks
            fillWithDistinctChunks(content);

            store.deploy(artifact, content)
                 .await()
                 .onFailureRun(Assertions::fail);

            store.resolveWithMetadata(artifact)
                 .await()
                 .onFailureRun(Assertions::fail)
                 .onSuccess(resolved -> {
                     assertThat(resolved.metadata().chunkCount()).isEqualTo(21);
                     assertThat(resolved.content()).isEqualTo(content);
                 });
        }

        /// Concurrency-cap proof for the DEPLOY fan-out. A gating storage releases each `put`
        /// only once a full batch (MAX_CONCURRENT_CHUNKS, or the remainder) is concurrently
        /// in-flight, recording the peak. With 21 chunks the peak must equal exactly 8 (a full
        /// batch fills) and NEVER exceed it (the next batch starts only after the current one
        /// resolves).
        @Test
        void deploy_multiChunk_capsConcurrentPutsAtMax() {
            var gating = new GatingStorage();
            var gatedStore = ArtifactStore.artifactStore(testDht(), gating);
            var artifact = Artifact.artifact("org.example:bounded-put-cap:1.0.0").unwrap();
            var content = new byte[CHUNK_SIZE * 20 + 100];  // 21 chunks
            fillWithDistinctChunks(content);

            gatedStore.deploy(artifact, content)
                      .await(timeSpan(30).seconds())
                      .onFailureRun(Assertions::fail);

            assertThat(gating.peakConcurrentPuts()).isEqualTo(MAX_CONCURRENT_CHUNKS);
        }

        /// Concurrency-cap proof for the RESOLVE fan-out. Same gating mechanism applied to
        /// `get`: the peak concurrent block fetch must equal exactly 8 and never exceed it.
        @Test
        void resolve_multiChunk_capsConcurrentGetsAtMax() {
            var gating = new GatingStorage();
            var gatedStore = ArtifactStore.artifactStore(testDht(), gating);
            var artifact = Artifact.artifact("org.example:bounded-get-cap:1.0.0").unwrap();
            var content = new byte[CHUNK_SIZE * 20 + 100];  // 21 chunks
            fillWithDistinctChunks(content);

            gatedStore.deploy(artifact, content)
                      .await(timeSpan(30).seconds())
                      .onFailureRun(Assertions::fail);

            gating.resetPeak();

            gatedStore.resolveWithMetadata(artifact)
                      .await(timeSpan(30).seconds())
                      .onFailureRun(Assertions::fail)
                      .onSuccess(resolved -> assertThat(resolved.content()).isEqualTo(content));

            assertThat(gating.peakConcurrentGets()).isEqualTo(MAX_CONCURRENT_CHUNKS);
        }
    }

    /// #1818, the owner's fence ruling: a put that lost its quorum to owner-epoch fences is INDETERMINATE — it may have been
    /// applied. ArtifactStore treats it as retryable, like an unreachable quorum: the retry is stamped with the owner epoch as it
    /// stands by then. Since D7 the metadata write is the manifest block's storage put (the pointer commits in KV after it), so the
    /// refusal is injected on that put.
    @Nested
    class WriteIndeterminateTests {
        @Test
        void deploy_metadataPutIndeterminateOnce_isRetriedAndSucceeds() {
            assertDeployRetriedOver(DHTError.writeIndeterminate(2, 1, 1));
        }

        /// #3720: the put a node stamped before it applied the ownership record is the same unknown outcome, and retried the same way.
        @Test
        void deploy_metadataPutOwnershipNotAppliedOnce_isRetriedAndSucceeds() {
            assertDeployRetriedOver(DHTError.ownershipNotApplied(2, 1, 1));
        }

        private void assertDeployRetriedOver(Cause refusal) {
            var refusalsLeft = new AtomicInteger(1);
            var storageInstance = new ManifestPutRefused(StorageInstance.storageInstance("indeterminate-artifacts",
                                                                                         List.of(MemoryTier.memoryTier(64 * 1024 * 1024))),
                                                         refusal,
                                                         refusalsLeft);
            var retryStore = ArtifactStore.artifactStore(testDht(),
                                                         storageInstance,
                                                         new DHTConfig.DhtRetryPolicy(3, List.of(timeSpan(1).millis())));
            var artifact = Artifact.artifact("org.example:indeterminate:1.0.0").unwrap();
            var content = "x".getBytes(StandardCharsets.UTF_8);

            retryStore.deploy(artifact, content)
                      .await()
                      .onFailure(cause -> Assertions.fail(cause.message()));
            assertThat(refusalsLeft.get()).as("control: the indeterminate manifest put was injected and then retried").isNegative();
            assertThat(retryStore.resolve(artifact).await().unwrap()).as("the retried manifest put landed").isEqualTo(content);
        }
    }

    @Nested
    class ChunkRetryTests {
        /// Regression: 1MB+ artifact pushes returned HTTP 500 because the chunk fan-out
        /// in `ArtifactStoreImpl.deploy` invoked `storage.put` directly with no retry,
        /// while the durable DHT tier surfaces transient `BackpressureRefused` as
        /// `DHTError.PeerUnreachable` synchronously (`dht-resilience-spec.md` Layer 3).
        /// With N=16 chunks for a 1MB payload, any single replica's backpressure window
        /// failed the whole deploy. Fix wraps each chunk write in the same bounded retry
        /// (`storagePutWithRetry`) already used for metadata/versions DHT writes.
        ///
        /// Fixture uses `FlakyStorage` (a `StorageInstance` mock) instead of a
        /// `FlakyTier` plugged into the real `DefaultStorageInstance`. The real
        /// implementation dedups put attempts by content hash via `metadataStore.claimBlock`
        /// — once a `put` is in-flight or completed, subsequent puts of the same content
        /// short-circuit via `deduplicateBlock`. That makes the underlying-tier retry
        /// invisible from the StorageInstance API and would silently mask the retry
        /// behavior we're testing here.
        @Test
        void deploy_transientChunkFailure_retriesAndSucceeds() {
            var flakyStorage = new FlakyStorage(1);  // 1 transient failure, then success
            var flakyStore = ArtifactStore.artifactStore(testDht(), flakyStorage);
            var artifact = Artifact.artifact("org.example:retry-test:1.0.0").unwrap();
            var content = new byte[CHUNK_SIZE * 2 + 100];  // 3 chunks
            fillWithPattern(content);

            flakyStore.deploy(artifact, content)
                      .await()
                      .onFailureRun(Assertions::fail);

            assertThat(flakyStorage.transientFailuresInjected()).isGreaterThanOrEqualTo(1);
        }

        @Test
        void deploy_exhaustedRetries_failsWithLastCause() {
            var flakyStorage = new FlakyStorage(99);  // always fail with PeerUnreachable
            var flakyStore = ArtifactStore.artifactStore(testDht(), flakyStorage);
            var artifact = Artifact.artifact("org.example:exhaust-retry:1.0.0").unwrap();
            var content = new byte[CHUNK_SIZE + 1];  // 2 chunks

            flakyStore.deploy(artifact, content)
                      .await()
                      .onSuccessRun(Assertions::fail)
                      .onFailure(cause -> assertThat(cause).isInstanceOf(DHTError.PeerUnreachable.class));
        }

        @Test
        void deploy_nonTransientFailure_failsWithoutRetry() {
            var flakyStorage = new FlakyStorage(1, FlakyStorage.Mode.NON_TRANSIENT);
            var flakyStore = ArtifactStore.artifactStore(testDht(), flakyStorage);
            var artifact = Artifact.artifact("org.example:no-retry:1.0.0").unwrap();
            var content = "small".getBytes(StandardCharsets.UTF_8);

            flakyStore.deploy(artifact, content)
                      .await()
                      .onSuccessRun(Assertions::fail)
                      .onFailure(cause -> assertThat(cause).isInstanceOf(NonTransientCause.class));

            // Non-transient failure → must surface on the first attempt, NOT after exhausting MAX_DHT_PUT_ATTEMPTS
            assertThat(flakyStorage.totalPutAttempts()).isEqualTo(1);
        }
    }

    @Nested
    class ResolveRetryTests {
        /// Regression for the storage READ/resolve path. The write path already had bounded retry
        /// (`storagePutWithRetry`), but the resolve issued a bare read. A quorum read targeting a still-JOINING
        /// peer surfaces a transient `QuorumNotReached` that hung until the 30s `operationTimeout`, manifesting as
        /// HTTP 500 on `/api/blueprints/deploy`. D7 restated: the metadata is the manifest block a committed pointer
        /// names, so the read that must retry past the transient failure is the manifest read (`storageGetWithRetry`).
        ///
        /// Uses a tight test policy (3 attempts, 1ms backoff) so the test is fast and
        /// deterministic.
        private static final DHTConfig.DhtRetryPolicy FAST_RETRY =
                new DHTConfig.DhtRetryPolicy(3, List.of(timeSpan(1).millis()));

        private final FlakyGetStorage flakyStorage = new FlakyGetStorage(() -> DHTError.quorumNotReached(2, 1));

        @Test
        void resolveWithMetadata_transientGetFailureThenSuccess_retriesAndSucceeds() {
            var artifact = Artifact.artifact("org.example:transient-get:1.0.0").unwrap();
            var content = "resolve after transient failure".getBytes(StandardCharsets.UTF_8);

            var flakyStore = ArtifactStore.artifactStore(testDht(), flakyStorage, FAST_RETRY);

            // Deploy cleanly (no injected failures), then arm a single transient failure that
            // the resolve path's manifest get must retry past.
            flakyStore.deploy(artifact, content)
                      .await()
                      .onFailureRun(Assertions::fail);

            flakyStorage.armFailures(1);

            flakyStore.resolveWithMetadata(artifact)
                      .await()
                      .onFailureRun(Assertions::fail)
                      .onSuccess(resolved -> assertThat(resolved.content()).isEqualTo(content));

            assertThat(flakyStorage.transientFailuresInjected()).isGreaterThanOrEqualTo(1);
        }

        /// Restated: an artifact with no committed pointer is a legitimate not-found, answered before any block is read, so
        /// there is no read to retry. The "empty read is never retried" half now lives in
        /// [#resolveWithMetadata_missingManifestBlock_isNotRetriedAndFailsResolveFailed].
        @Test
        void resolveWithMetadata_emptyMetadata_doesNotRetryAndReturnsNotFound() {
            var artifact = Artifact.artifact("org.example:never-deployed:1.0.0").unwrap();

            var flakyStore = ArtifactStore.artifactStore(testDht(), flakyStorage, FAST_RETRY);

            flakyStorage.armFailures(0);
            flakyStore.resolveWithMetadata(artifact)
                      .await()
                      .onSuccessRun(Assertions::fail)
                      .onFailure(cause -> assertThat(cause).isInstanceOf(ArtifactStoreError.NotFound.class));

            assertThat(flakyStorage.getsAfterArm()).as("no pointer, so no block read and no retry burst").isZero();
        }

        /// An empty answer for a block a committed pointer names is a lost block (C-D7U2-1.am3), and an empty answer is never a
        /// transient failure: the read is issued exactly once.
        @Test
        void resolveWithMetadata_missingManifestBlock_isNotRetriedAndFailsResolveFailed() {
            var artifact = Artifact.artifact("org.example:lost-manifest:1.0.0").unwrap();
            var file = ArtifactFile.primary(artifact);
            var index = ArtifactVersionIndex.inMemory();
            var flakyStore = ArtifactStore.artifactStore(testDht(), flakyStorage, ArtifactStore.ArchivePolicy.DEFAULT, index);

            flakyStore.deploy(file, "manifest to lose".getBytes(StandardCharsets.UTF_8)).await().onFailureRun(Assertions::fail);

            var manifestId = ArtifactLiveSet.manifestId(index.pointer(file).await().unwrap().unwrap()).unwrap();

            flakyStorage.delete(manifestId).await().onFailureRun(Assertions::fail);
            flakyStorage.armFailures(0);

            flakyStore.resolveWithMetadata(artifact)
                      .await()
                      .onSuccessRun(Assertions::fail)
                      .onFailure(cause -> assertThat(cause).isInstanceOf(ArtifactStoreError.ResolveFailed.class));

            assertThat(flakyStorage.getsAfterArm()).as("an empty read is answered once, never retried").isEqualTo(1);
        }
    }

    /// #1777 track 2: a read that meets replicas still catching up after a ring change fails
    /// [DHTError.NotCaughtUp]. That is not an answer about the artifact: it is retried like any transient DHT
    /// failure, and if it persists the resolve fails with it — never with "not found", which would let the
    /// slice loader conclude the artifact is gone. D7 restated: the read is the manifest block a committed pointer
    /// names, so these tests deploy first (without a pointer the answer is a plain, correct not-found).
    @Nested
    class NotCaughtUpResolveTests {
        private final FlakyGetStorage catchingUp = new FlakyGetStorage(() -> DHTError.notCaughtUp(2, 0));

        private ArtifactStore storeOverCatchingUp() {
            return ArtifactStore.artifactStore(testDht(),
                                               catchingUp,
                                               new DHTConfig.DhtRetryPolicy(3, List.of(timeSpan(1).millis())));
        }

        @Test
        void resolveWithMetadata_notCaughtUpOnce_isRetriedAndResolves() {
            var artifact = Artifact.artifact("org.example:catching-up:1.0.0").unwrap();
            var store = storeOverCatchingUp();

            store.deploy(artifact, "x".getBytes(StandardCharsets.UTF_8)).await().onFailureRun(Assertions::fail);
            catchingUp.armFailures(1);

            store.resolveWithMetadata(artifact).await().onFailure(cause -> Assertions.fail(cause.message()));
        }

        @Test
        void resolveWithMetadata_notCaughtUpThroughout_failsNotCaughtUp_neverNotFound() {
            var artifact = Artifact.artifact("org.example:never-caught-up:1.0.0").unwrap();
            var store = storeOverCatchingUp();

            store.deploy(artifact, "x".getBytes(StandardCharsets.UTF_8)).await().onFailureRun(Assertions::fail);
            catchingUp.armFailures(Integer.MAX_VALUE);

            store.resolveWithMetadata(artifact)
                 .await()
                 .onSuccessRun(Assertions::fail)
                 .onFailure(cause -> assertThat(cause).isInstanceOf(DHTError.NotCaughtUp.class));
            assertThat(catchingUp.getsAfterArm()).as("the bounded retry re-issued the manifest read").isEqualTo(3);
        }
    }

    /// Absence and corruption look alike above a read that answers `Option`. These pin the two resolve failures
    /// apart, and pin that "not found" names the pointer key the failure line names. (The `keyHex` component name
    /// is kept; it now carries the pointer key text.)
    @Nested
    class MetadataAttributionTests {
        @Test
        void resolveWithMetadata_absentKey_notFoundNamesTheDhtKeyHex() {
            var artifact = Artifact.artifact("org.example:absent:1.0.0").unwrap();
            var key = pointerKeyOf(artifact);

            store.resolveWithMetadata(artifact)
                 .await()
                 .onSuccessRun(Assertions::fail)
                 .onFailure(cause -> {
                     assertThat(cause).isInstanceOf(ArtifactStoreError.NotFound.class);
                     assertThat(cause.message()).contains("dht key " + key);
                     assertThat(cause.message()).contains("outcome=dht-returned-empty").contains("elapsedMs=");
                 });
        }

        @Test
        void readFailureLine_timeout_isTimedOutWithKeyAndElapsed() {
            var line = ArtifactStoreImpl.readFailureLine("ab12", new CoreError.Timeout("resolve"), 15003L);

            assertThat(line).contains("Artifact manifest read did not complete key=ab12")
                            .contains("outcome=timed-out")
                            .contains("elapsedMs=15003");
        }

        @Test
        void readFailureLine_otherFailure_isReadFailed() {
            var line = ArtifactStoreImpl.readFailureLine("ab12", DHTError.quorumNotReached(2, 1), 40L);

            assertThat(line).contains("outcome=read-failed").doesNotContain("timed-out");
        }

        @Test
        void resolveWithMetadata_unparseableMetadata_isNotNotFound() {
            var artifact = Artifact.artifact("org.example:garbled:1.0.0").unwrap();
            var garbled = storageInstance.put("not metadata".getBytes(StandardCharsets.UTF_8)).await().unwrap();

            versionIndex.commitPointers(artifact,
                                        Map.of(ArtifactFile.primary(artifact).fileName(),
                                               ArtifactPointerValue.artifactPointerValue(garbled.hash(), Option.none())))
                        .await()
                        .onFailureRun(Assertions::fail);

            store.resolveWithMetadata(artifact)
                 .await()
                 .onSuccessRun(Assertions::fail)
                 .onFailure(cause -> {
                     assertThat(cause).isInstanceOf(ArtifactStoreError.MetadataUnparseable.class);
                     assertThat(cause).isNotInstanceOf(ArtifactStoreError.NotFound.class);
                 });
        }
    }

    @Nested
    class ResolveTimeoutTests {
        /// Regression for the Hetzner 3h hang: `resolveWithMetadata` had NO aggregate timeout,
        /// so a single block `get` whose durable tier never answers (never-resolving promise)
        /// hung the whole resolve forever — the bounded read RETRY only fires on a delivered
        /// transient FAILURE, never on a promise that simply never resolves. `deploy()` was
        /// bounded by DEPLOY_TIMEOUT; `resolve()` now has a symmetric chunk-count-scaled budget.
        ///
        /// Uses a tight resolve budget (base 200ms / per-chunk 50ms / ceiling 1s) and a storage
        /// whose `get` returns a never-resolving promise so the deadline must fire deterministically
        /// rather than the test hanging. Deploy uses the SAME storage with `get` armed only after
        /// deploy completes, so the clean write path is unaffected.
        private static final TimeSpan FAST_BASE = timeSpan(200).millis();
        private static final TimeSpan FAST_PER_CHUNK = timeSpan(50).millis();
        private static final TimeSpan FAST_CEILING = timeSpan(1).seconds();

        /// The manifest read never completes (a target departed mid-read, so nothing answers). No all-miss line exists
        /// for it, so the store's own line is the only attribution: it must reach the sink, name the pointer key and say
        /// `timed-out`. Deleting the sink call (the whole attribution) must redden this.
        @Test
        void resolveWithMetadata_neverResolvingMetadataRead_writesTimedOutLineToSink() {
            var lines = new CopyOnWriteArrayList<String>();
            var hangingStorage = new HangingGetStorage();
            var store = new ArtifactStoreImpl(testDht(), hangingStorage, new DHTConfig.DhtRetryPolicy(3, List.of(timeSpan(1).millis())), FAST_BASE, FAST_PER_CHUNK, FAST_CEILING, lines::add);
            var artifact = Artifact.artifact("org.example:hang-meta:1.0.0").unwrap();
            var key = pointerKeyOf(artifact);

            store.deploy(artifact, "x".getBytes(StandardCharsets.UTF_8))
                 .await(timeSpan(10).seconds())
                 .onFailureRun(Assertions::fail);

            hangingStorage.armHang();

            store.resolveWithMetadata(artifact)
                 .await(timeSpan(10).seconds())
                 .onSuccessRun(Assertions::fail)
                 .onFailure(cause -> assertThat(cause).isInstanceOf(CoreError.Timeout.class));

            assertThat(lines).hasSize(1);
            assertThat(lines.getFirst()).contains("key=" + key).contains("outcome=timed-out").contains("elapsedMs=");
        }

        @Test
        void resolveWithMetadata_neverResolvingChunkRead_failsWithTimeoutNotHang() {
            var hangingStorage = new HangingGetStorage();
            var store = ArtifactStore.artifactStore(testDht(), hangingStorage,
                                                    FAST_BASE, FAST_PER_CHUNK, FAST_CEILING);
            var artifact = Artifact.artifact("org.example:resolve-timeout:1.0.0").unwrap();
            var content = new byte[CHUNK_SIZE + 1];  // 2 chunks
            fillWithPattern(content);

            store.deploy(artifact, content)
                 .await(timeSpan(10).seconds())
                 .onFailureRun(Assertions::fail);

            hangingStorage.armChunkHang();

            store.resolveWithMetadata(artifact)
                 .await(timeSpan(10).seconds())
                 .onSuccessRun(Assertions::fail)
                 .onFailure(cause -> assertThat(cause).isInstanceOf(CoreError.Timeout.class));
        }

        @Test
        void resolveWithMetadata_healthyRead_succeedsWithinBudget() {
            var hangingStorage = new HangingGetStorage();
            var store = ArtifactStore.artifactStore(testDht(), hangingStorage,
                                                    FAST_BASE, FAST_PER_CHUNK, FAST_CEILING);
            var artifact = Artifact.artifact("org.example:resolve-healthy:1.0.0").unwrap();
            var content = new byte[CHUNK_SIZE + 1];  // 2 chunks
            fillWithPattern(content);

            store.deploy(artifact, content)
                 .await(timeSpan(10).seconds())
                 .onFailureRun(Assertions::fail);

            // No armHang(): reads serve normally and must complete well within FAST budget.
            store.resolveWithMetadata(artifact)
                 .await(timeSpan(10).seconds())
                 .onFailureRun(Assertions::fail)
                 .onSuccess(resolved -> assertThat(resolved.content()).isEqualTo(content));
        }
    }

    private static String pointerKeyOf(Artifact artifact) {
        return ArtifactVersionIndex.keyOf(ArtifactFile.primary(artifact)).unwrap().asString();
    }

    private static void fillWithPattern(byte[] content) {
        for (int i = 0; i < content.length; i++) {
            content[i] = (byte) (i % 256);
        }
    }

    /// Fills `content` so that each 64KB chunk is byte-distinct from every other chunk.
    /// `fillWithPattern` repeats every 256 bytes, making all full chunks identical → identical
    /// content-addressed BlockIds → dedup collapses them, defeating a multi-chunk order test.
    /// Mixing in the chunk index per byte guarantees N distinct chunks (hence N distinct
    /// BlockIds) so reordering across batches is observable.
    private static void fillWithDistinctChunks(byte[] content) {
        for (int i = 0; i < content.length; i++) {
            int chunkIndex = i / CHUNK_SIZE;
            content[i] = (byte) ((i + chunkIndex * 31 + 1) % 256);
        }
    }

    private DHTClient testDht() {
        return new DHTClient() {
            @Override
            public Promise<Unit> put(byte[] key, byte[] value) {
                dhtStorage.put(new String(key, StandardCharsets.UTF_8), value);
                return Promise.unitPromise();
            }

            @Override
            public Promise<Option<byte[]>> get(byte[] key) {
                return Promise.success(Option.option(dhtStorage.get(new String(key, StandardCharsets.UTF_8))));
            }

            @Override
            public Promise<Boolean> exists(byte[] key) {
                return Promise.success(dhtStorage.containsKey(new String(key, StandardCharsets.UTF_8)));
            }

            @Override
            public Promise<Boolean> remove(byte[] key) {
                return Promise.success(dhtStorage.remove(new String(key, StandardCharsets.UTF_8)) != null);
            }

            @Override
            public Partition partitionFor(byte[] key) {
                return Partition.partition(Math.abs(new String(key, StandardCharsets.UTF_8).hashCode()) % 1024).unwrap();
            }
        };
    }

    /// Storage instance mock that injects a configurable number of failures into `put`
    /// before serving them normally. Bypasses the real `DefaultStorageInstance` dedup
    /// machinery (`metadataStore.claimBlock` → `deduplicateBlock`) which would otherwise
    /// short-circuit a retry of a previously-failed put, masking the chunk-retry policy
    /// in `ArtifactStoreImpl.deploy`.
    private static final class FlakyStorage implements StorageInstance {
        enum Mode {TRANSIENT, NON_TRANSIENT}

        private final int failuresToInject;
        private final Mode mode;
        private final AtomicInteger putAttempts = new AtomicInteger(0);
        private final AtomicInteger transientFailuresInjected = new AtomicInteger(0);
        private final ConcurrentHashMap<BlockId, byte[]> blocks = new ConcurrentHashMap<>();

        FlakyStorage(int failuresToInject) {
            this(failuresToInject, Mode.TRANSIENT);
        }

        FlakyStorage(int failuresToInject, Mode mode) {
            this.failuresToInject = failuresToInject;
            this.mode = mode;
        }

        int totalPutAttempts() {
            return putAttempts.get();
        }

        int transientFailuresInjected() {
            return transientFailuresInjected.get();
        }

        @Override
        public Promise<BlockId> put(byte[] content) {
            int n = putAttempts.incrementAndGet();
            if (n <= failuresToInject) {
                if (mode == Mode.TRANSIENT) {
                    transientFailuresInjected.incrementAndGet();
                    return new DHTError.PeerUnreachable(NodeId.randomNodeId(), "flaky-storage-injected").promise();
                }
                return new NonTransientCause("non-transient flaky failure").promise();
            }
            return BlockId.blockId(content).async()
                          .onSuccess(id -> blocks.put(id, content));
        }

        @Override
        public Promise<Option<byte[]>> get(BlockId id) {
            return Promise.success(Option.option(blocks.get(id)));
        }

        @Override
        public Promise<Boolean> exists(BlockId id) {
            return Promise.success(blocks.containsKey(id));
        }

        @Override
        public Promise<Unit> createRef(String name, BlockId id) {
            return Promise.unitPromise();
        }

        @Override
        public Option<BlockId> resolveRef(String name) {
            return Option.none();
        }

        @Override
        public Promise<Unit> deleteRef(String name) {
            return Promise.unitPromise();
        }

        /// This double keeps no ref map -- `createRef`/`resolveRef` are no-ops -- so the write-and-ref
        /// primitive is exactly the write. Routed through `put` so this double's put behaviour
        /// (failure injection, concurrency accounting) still applies (#812).
        @Override
        public Promise<BlockId> putRef(String name, byte[] content) {
            return put(content);
        }

        @Override
        public Promise<Unit> delete(BlockId id) {
            blocks.remove(id);
            return Promise.unitPromise();
        }

        @Override
        public String name() {
            return "flaky-storage";
        }

        @Override
        public List<TierInfo> tierInfo() {
            return List.of();
        }

        @Override
        public void shutdown() {
        }
    }

    /// A storage that refuses the manifest block's put (content that parses as [ArtifactStore.ArtifactMetadata]) with `refusal`
    /// while `refusalsLeft` is positive, counting down on every manifest put; every other operation goes to the delegate.
    private record ManifestPutRefused(StorageInstance delegate, Cause refusal, AtomicInteger refusalsLeft) implements StorageInstance {
        @Override
        public Promise<BlockId> put(byte[] content) {
            return ArtifactStore.ArtifactMetadata.fromBytes(content).isPresent() && refusalsLeft.getAndDecrement() > 0
                   ? refusal.promise()
                   : delegate.put(content);
        }

        @Override
        public Promise<Option<byte[]>> get(BlockId id) {
            return delegate.get(id);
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

    private record NonTransientCause(String message) implements org.pragmatica.lang.Cause {}

    /// Storage mock that injects a configurable number of transient `get` failures before serving reads normally. The artifact
    /// manifest is a storage block, so this is where the resolve path's manifest read is driven. `armFailures`/`getsAfterArm`
    /// let a test re-arm the injection window after the deploy phase and observe how many gets the resolve path issued
    /// (proving an empty result is not retried and a bounded retry stops at its budget).
    private static final class FlakyGetStorage implements StorageInstance {
        private final Supplier<Cause> failure;
        private final ConcurrentHashMap<BlockId, byte[]> blocks = new ConcurrentHashMap<>();
        private final AtomicInteger failuresToInject = new AtomicInteger();
        private final AtomicInteger transientFailuresInjected = new AtomicInteger();
        private final AtomicInteger getsAfterArm = new AtomicInteger();

        FlakyGetStorage(Supplier<Cause> failure) {
            this.failure = failure;
        }

        void armFailures(int count) {
            failuresToInject.set(count);
            getsAfterArm.set(0);
        }

        int transientFailuresInjected() {
            return transientFailuresInjected.get();
        }

        int getsAfterArm() {
            return getsAfterArm.get();
        }

        @Override
        public Promise<BlockId> put(byte[] content) {
            return BlockId.blockId(content).async().onSuccess(id -> blocks.put(id, content));
        }

        @Override
        public Promise<Option<byte[]>> get(BlockId id) {
            getsAfterArm.incrementAndGet();
            if (failuresToInject.getAndUpdate(n -> n > 0 ? n - 1 : 0) > 0) {
                transientFailuresInjected.incrementAndGet();
                return failure.get().promise();
            }
            return Promise.success(Option.option(blocks.get(id)));
        }

        @Override
        public Promise<Boolean> exists(BlockId id) {
            return Promise.success(blocks.containsKey(id));
        }

        @Override
        public Promise<Unit> createRef(String name, BlockId id) {
            return Promise.unitPromise();
        }

        @Override
        public Option<BlockId> resolveRef(String name) {
            return Option.none();
        }

        @Override
        public Promise<Unit> deleteRef(String name) {
            return Promise.unitPromise();
        }

        /// This double keeps no ref map -- `createRef`/`resolveRef` are no-ops -- so the write-and-ref
        /// primitive is exactly the write.
        @Override
        public Promise<BlockId> putRef(String name, byte[] content) {
            return put(content);
        }

        @Override
        public Promise<Unit> delete(BlockId id) {
            blocks.remove(id);
            return Promise.unitPromise();
        }

        @Override
        public String name() {
            return "flaky-get-storage";
        }

        @Override
        public List<TierInfo> tierInfo() {
            return List.of();
        }

        @Override
        public void shutdown() {
        }
    }

    /// Instrumented `StorageInstance` that proves the deploy/resolve fan-out keeps at most
    /// `expectedBatch` operations in flight at once. Each `put`/`get` increments an in-flight
    /// counter, records the running peak, then defers completion by a short delay via
    /// `SharedScheduler`. Because `boundedFanOut` dispatches a whole batch synchronously
    /// through `Promise.allOf` before any deferred completion fires — and only starts the next
    /// batch after the current one resolves — the peak observed equals the batch size and never
    /// exceeds it. The deferral (not an instantaneous return) is what lets a full batch's
    /// operations genuinely overlap so the peak is observable.
    private static final class GatingStorage implements StorageInstance {
        private static final TimeSpan COMPLETION_DELAY = timeSpan(40).millis();

        private final ConcurrentHashMap<BlockId, byte[]> blocks = new ConcurrentHashMap<>();
        private final AtomicInteger inFlightPuts = new AtomicInteger(0);
        private final AtomicInteger inFlightGets = new AtomicInteger(0);
        private final AtomicInteger peakPuts = new AtomicInteger(0);
        private final AtomicInteger peakGets = new AtomicInteger(0);

        int peakConcurrentPuts() {
            return peakPuts.get();
        }

        int peakConcurrentGets() {
            return peakGets.get();
        }

        void resetPeak() {
            peakPuts.set(0);
            peakGets.set(0);
        }

        private static void recordPeak(AtomicInteger current, AtomicInteger peak) {
            int now = current.incrementAndGet();
            peak.updateAndGet(prev -> Math.max(prev, now));
        }

        @Override
        public Promise<BlockId> put(byte[] content) {
            recordPeak(inFlightPuts, peakPuts);
            var result = Promise.<BlockId>promise();
            SharedScheduler.schedule(() -> completePut(content, result), COMPLETION_DELAY);
            return result;
        }

        private void completePut(byte[] content, Promise<BlockId> result) {
            inFlightPuts.decrementAndGet();
            BlockId.blockId(content).onSuccess(id -> blocks.put(id, content)).onResult(result::resolve);
        }

        @Override
        public Promise<Option<byte[]>> get(BlockId id) {
            recordPeak(inFlightGets, peakGets);
            var result = Promise.<Option<byte[]>>promise();
            SharedScheduler.schedule(() -> completeGet(id, result), COMPLETION_DELAY);
            return result;
        }

        private void completeGet(BlockId id, Promise<Option<byte[]>> result) {
            inFlightGets.decrementAndGet();
            result.succeed(Option.option(blocks.get(id)));
        }

        @Override
        public Promise<Boolean> exists(BlockId id) {
            return Promise.success(blocks.containsKey(id));
        }

        @Override
        public Promise<Unit> createRef(String name, BlockId id) {
            return Promise.unitPromise();
        }

        @Override
        public Option<BlockId> resolveRef(String name) {
            return Option.none();
        }

        @Override
        public Promise<Unit> deleteRef(String name) {
            return Promise.unitPromise();
        }

        /// This double keeps no ref map -- `createRef`/`resolveRef` are no-ops -- so the write-and-ref
        /// primitive is exactly the write. Routed through `put` so this double's put behaviour
        /// (failure injection, concurrency accounting) still applies (#812).
        @Override
        public Promise<BlockId> putRef(String name, byte[] content) {
            return put(content);
        }

        @Override
        public Promise<Unit> delete(BlockId id) {
            blocks.remove(id);
            return Promise.unitPromise();
        }

        @Override
        public String name() {
            return "gating-storage";
        }

        @Override
        public List<TierInfo> tierInfo() {
            return List.of();
        }

        @Override
        public void shutdown() {
        }
    }

    /// Storage instance whose `get` returns a NEVER-resolving promise once armed, modeling a
    /// durable tier whose underlying transport silently drops the read (the Hetzner 3h hang).
    /// `put` and pre-arm `get` serve normally so deploy succeeds; `armHang()` flips every read to
    /// hang so the resolve aggregate timeout must fire on the manifest read, and `armChunkHang()`
    /// hangs every read but the manifest's so the timeout must fire on the chunk fan-out.
    private static final class HangingGetStorage implements StorageInstance {
        private final ConcurrentHashMap<BlockId, byte[]> blocks = new ConcurrentHashMap<>();
        private final AtomicReference<BlockId> lastPut = new AtomicReference<>();
        private volatile boolean hang = false;
        private volatile boolean hangChunks = false;

        void armHang() {
            hang = true;
        }

        /// A deploy puts the manifest after every chunk, so the last block put is the manifest: it keeps answering.
        void armChunkHang() {
            hangChunks = true;
        }

        @Override
        public Promise<BlockId> put(byte[] content) {
            return BlockId.blockId(content).async().onSuccess(id -> record(id, content));
        }

        private void record(BlockId id, byte[] content) {
            blocks.put(id, content);
            lastPut.set(id);
        }

        @Override
        public Promise<Option<byte[]>> get(BlockId id) {
            return hang || (hangChunks && !id.equals(lastPut.get()))
                   ? Promise.promise()  // never resolves
                   : Promise.success(Option.option(blocks.get(id)));
        }

        @Override
        public Promise<Boolean> exists(BlockId id) {
            return Promise.success(blocks.containsKey(id));
        }

        @Override
        public Promise<Unit> createRef(String name, BlockId id) {
            return Promise.unitPromise();
        }

        @Override
        public Option<BlockId> resolveRef(String name) {
            return Option.none();
        }

        @Override
        public Promise<Unit> deleteRef(String name) {
            return Promise.unitPromise();
        }

        /// This double keeps no ref map -- `createRef`/`resolveRef` are no-ops -- so the write-and-ref
        /// primitive is exactly the write. Routed through `put` so this double's put behaviour
        /// (failure injection, concurrency accounting) still applies (#812).
        @Override
        public Promise<BlockId> putRef(String name, byte[] content) {
            return put(content);
        }

        @Override
        public Promise<Unit> delete(BlockId id) {
            blocks.remove(id);
            return Promise.unitPromise();
        }

        @Override
        public String name() {
            return "hanging-get-storage";
        }

        @Override
        public List<TierInfo> tierInfo() {
            return List.of();
        }

        @Override
        public void shutdown() {
        }
    }
}
