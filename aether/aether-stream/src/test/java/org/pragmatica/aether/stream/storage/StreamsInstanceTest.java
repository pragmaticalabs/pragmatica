// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.stream.storage;

import java.lang.reflect.Proxy;
import java.nio.file.Path;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.pragmatica.aether.stream.storage.PartitionStorageError.TierRefused;
import org.pragmatica.cloud.aws.s3.S3Client;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;
import org.pragmatica.storage.BlockId;
import org.pragmatica.storage.LocalDiskTier;
import org.pragmatica.storage.MemoryTier;
import org.pragmatica.storage.MetadataStore;
import org.pragmatica.storage.RemoteTier;
import org.pragmatica.storage.StorageTier;
import org.pragmatica.storage.TierLevel;

import static org.assertj.core.api.Assertions.assertThat;
import static org.pragmatica.aether.stream.storage.BlockFixtures.failureOf;

/// I-11, zero DHT writes: the builder refuses every tier that is not one of the three concrete types, even one that reports
/// the same level as a [RemoteTier].
class StreamsInstanceTest {
    @TempDir
    Path root;

    @Test
    void aRemoteLevelTierThatIsNotARemoteTier_isRefused() {
        var failure = failureOf(build(List.of(new DhtLikeTier())));

        assertThat(new DhtLikeTier().level()).isEqualTo(TierLevel.REMOTE);
        assertThat(failure).isInstanceOf(TierRefused.class);
        assertThat(((TierRefused) failure).tierType()).isEqualTo(DhtLikeTier.class.getName());
    }

    @Test
    void theFirstRefusedTierRefusesTheWholeBuild_evenBesideAllowedOnes() {
        assertThat(failureOf(build(List.of(MemoryTier.memoryTier(1024), new DhtLikeTier())))).isInstanceOf(TierRefused.class);
    }

    @Test
    void memoryLocalDiskAndRemoteTiers_areAccepted() {
        var disk = LocalDiskTier.localDiskTier(root.resolve("blocks"), 1 << 20).unwrap().open().unwrap();

        assertThat(build(List.of(MemoryTier.memoryTier(1024))).isSuccess()).isTrue();
        assertThat(build(List.of(disk)).isSuccess()).isTrue();
        assertThat(build(List.of(RemoteTier.remoteTier(unusedS3(), "streams", 1024))).isSuccess()).isTrue();
    }

    private Result<StreamsInstance> build(List<StorageTier> tiers) {
        return StreamsInstance.streamsInstance("streams", tiers, MetadataStore.inMemoryMetadataStore("streams"), root.resolve("logs"));
    }

    private static S3Client unusedS3() {
        return (S3Client) Proxy.newProxyInstance(S3Client.class.getClassLoader(), new Class<?>[]{S3Client.class}, (_, _, _) -> null);
    }

    /// Reports `REMOTE` the way `DhtStorageTier` does, without being a `RemoteTier`.
    private static final class DhtLikeTier implements StorageTier {
        @Override
        public Promise<Option<byte[]>> get(BlockId id) {
            return Promise.success(Option.none());
        }

        @Override
        public Promise<Unit> put(BlockId id, byte[] content) {
            return Promise.success(Unit.unit());
        }

        @Override
        public Promise<Unit> delete(BlockId id) {
            return Promise.success(Unit.unit());
        }

        @Override
        public Promise<Boolean> exists(BlockId id) {
            return Promise.success(false);
        }

        @Override
        public TierLevel level() {
            return TierLevel.REMOTE;
        }

        @Override
        public long usedBytes() {
            return 0;
        }

        @Override
        public long maxBytes() {
            return 1024;
        }
    }
}
