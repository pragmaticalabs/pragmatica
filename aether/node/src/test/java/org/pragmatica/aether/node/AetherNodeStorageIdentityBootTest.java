// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.node;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.pragmatica.aether.config.StorageConfig;
import org.pragmatica.aether.node.storage.StorageIdentityError;
import org.pragmatica.aether.node.storage.StorageIdentityLock;
import org.pragmatica.aether.resource.ResourceProvider;
import org.pragmatica.config.ConfigService;
import org.pragmatica.config.ConfigurationProvider;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Result;
import org.pragmatica.storage.MountClaim;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.fail;
import static org.pragmatica.lang.io.TimeSpan.timeSpan;

/// #3923, through the REAL boot path (`AetherNode.aetherNode`): a node takes its data volume's [StorageIdentityLock] before it
/// writes anything there, refuses to boot when the volume cannot be identified, and gives the volume up when it stops.
/// The volume is the parent of the `artifacts` disk path, the root every other data directory is derived from.
class AetherNodeStorageIdentityBootTest {
    private static final String OTHER_HOLDER = "another-node";

    @TempDir
    Path tempDir;

    private AetherNode node;

    @AfterEach
    void tearDown() {
        if (node != null) {
            node.stop().await(timeSpan(10).seconds()).onFailure(_ -> {});
        }

        ConfigService.clear();
        ResourceProvider.clear();
    }

    @Test
    @Timeout(value = 60, unit = SECONDS)
    void freshVolume_bootMintsTheId_andHoldsTheVolumeWhileTheNodeRuns() {
        var volume = freshVolume();

        node = bootOver(volume).unwrap();

        assertThat(volume.resolve(StorageIdentityLock.ID_FILE)).as("the boot mints the volume's id").isRegularFile();
        assertThat(causeOf(StorageIdentityLock.acquire(volume, OTHER_HOLDER))).isInstanceOf(MountClaim.Held.class);
    }

    @Test
    @Timeout(value = 60, unit = SECONDS)
    void stop_givesTheVolumeUp_withTheIdTheBootMinted() throws Exception {
        var volume = freshVolume();

        node = bootOver(volume).unwrap();
        assertThat(volume.resolve(StorageIdentityLock.ID_FILE)).as("the boot mints the volume's id").isRegularFile();

        var minted = Files.readString(volume.resolve(StorageIdentityLock.ID_FILE));

        node.stop().await(timeSpan(30).seconds()).unwrap();
        node = null;

        var next = StorageIdentityLock.acquire(volume, OTHER_HOLDER).unwrap();

        next.release();
        assertThat(next.storageId().value()).isEqualTo(minted);
    }

    @Test
    @Timeout(value = 60, unit = SECONDS)
    void malformedIdFile_refusesTheBoot_andLeavesTheFileAlone() throws Exception {
        var volume = freshVolume();

        Files.createDirectories(volume);
        Files.writeString(volume.resolve(StorageIdentityLock.ID_FILE), "not-a-uuid");

        assertThat(refusalOf(bootOver(volume))).isInstanceOf(StorageIdentityError.Malformed.class);
        assertThat(volume.resolve(StorageIdentityLock.ID_FILE)).hasContent("not-a-uuid");
    }

    @Test
    @Timeout(value = 60, unit = SECONDS)
    void streamDataWithoutAnId_refusesTheBoot_andMintsNothing() throws Exception {
        var volume = freshVolume();
        var segments = volume.resolve("stream-segments").resolve("node-from-the-previous-run").resolve("segments");

        Files.createDirectories(segments);
        Files.write(segments.resolve("a.blk"), new byte[321]);

        assertThat(refusalOf(bootOver(volume))).isInstanceOf(StorageIdentityError.DataWithoutIdentity.class);
        assertThat(volume.resolve(StorageIdentityLock.ID_FILE)).doesNotExist();
    }

    @Test
    @Timeout(value = 60, unit = SECONDS)
    void volumeHeldByAnotherNode_refusesTheBoot() {
        var volume = freshVolume();
        var other = StorageIdentityLock.acquire(volume, OTHER_HOLDER).unwrap();

        try {
            assertThat(refusalOf(bootOver(volume))).isInstanceOf(MountClaim.Held.class);
        } finally {
            other.release();
        }
    }

    /// Control, green before and after: an embedded node (it never passes through `Main`) over a volume that cannot be created
    /// keeps booting without durable storage.
    @Test
    @Timeout(value = 60, unit = SECONDS)
    void uncreatableVolume_embeddedNodeStillBoots() {
        node = boot(HermeticStorage.nodeStorageIn(tempDir, false)).unwrap();
        assertThat(HermeticStorage.uncreatableRootIn(tempDir)).doesNotExist();
    }

    private Path freshVolume() {
        return tempDir.resolve("volume");
    }

    private static Result<AetherNode> bootOver(Path volume) {
        return boot(Map.of("artifacts", HermeticStorage.storageConfigAt(volume, false)));
    }

    private static Result<AetherNode> boot(Map<String, StorageConfig> storage) {
        return AetherNode.aetherNode(AetherNodeContentStorageWarnBootTest.minimalConfig(Option.none(),
                                                                                       Option.none(),
                                                                                       ConfigurationProvider.builder().build(),
                                                                                       storage),
                                     () -> {});
    }

    private Cause refusalOf(Result<AetherNode> result) {
        result.onSuccess(booted -> node = booted);

        return causeOf(result);
    }

    private static Cause causeOf(Result<?> result) {
        return result.fold(cause -> cause, _ -> fail("expected a refusal, but it succeeded"));
    }
}
