// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.node;

import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import org.pragmatica.aether.config.StorageConfig;
import org.pragmatica.aether.config.StreamingConfig;
import org.pragmatica.aether.resource.ResourceProvider;
import org.pragmatica.config.ConfigService;
import org.pragmatica.config.ConfigurationProvider;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Result;
import org.pragmatica.storage.BlockEncryptor;
import org.pragmatica.storage.DegradeReporter;
import org.pragmatica.storage.EncryptionKeyring;
import org.pragmatica.storage.MemoryTier;
import org.pragmatica.storage.StorageInstance;
import org.pragmatica.storage.StorageTier;
import org.pragmatica.storage.TierLevel;
import org.pragmatica.utility.warning.OperatorWarningCode;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.fail;
import static org.pragmatica.lang.io.TimeSpan.timeSpan;

/// #4381: how the node wires the memory tier of its `streams` instance. It drops blocks only where a disk tier opened to hold
/// them, no demotion manager moves blocks out of it, and its size is one number: what the tier holds is what the other
/// instances' heap share is reduced by.
class StreamsMemoryTierWiringTest {
    private static final String NODE = "node-a";
    private static final int MIB = 1024 * 1024;
    private static final long LARGE_HEAP = 16L * 1024 * MIB;

    @TempDir
    Path tempDir;

    // --- evicting only over an opened disk tier ---
    @Test
    void plainStreams_withADisk_dropAnOlderBlockForANewOne() {
        assertDropsTheOlderBlock(boot(Option.none(), 16L * MIB, LARGE_HEAP).get("streams"));
    }

    @Test
    void encryptedStreams_withADisk_dropAnOlderBlockForANewOne() {
        assertDropsTheOlderBlock(boot(Option.some(keyring()), 16L * MIB, LARGE_HEAP).get("streams"));
    }

    private static void assertDropsTheOlderBlock(StorageFactory.StorageSetup streams) {
        var older = streams.instance().put(new byte[12 * MIB]).await().unwrap();
        streams.instance().put(new byte[8 * MIB]).await().unwrap();

        assertThat(memoryOf(streams).usedBytes()).as("the 12 MiB block made room for the 8 MiB one").isEqualTo(8L * MIB);
        assertThat(streams.instance().get(older).await().unwrap().map(bytes -> bytes.length))
            .as("the dropped block is still read from disk").isEqualTo(Option.some(12 * MIB));
    }

    /// Without a durable tier the evicting and the plain tier behave alike from outside, so this looks at the tier itself.
    @Test
    void plainStreams_withoutADisk_keepThePlainMemoryTier() {
        var build = StorageFactory.buildStreamTiers(Option.none(), noDisk(), 16L * MIB, 1024L * MIB, reporter());

        assertThat(memoryTiersOf(build.tiers())).singleElement().satisfies(tier -> assertThat(tier.isEvicting()).isFalse());
    }

    @Test
    void encryptedStreams_withoutADisk_keepThePlainMemoryTier() {
        var build = StorageFactory.armEncryptedStreamTiers(Option.none(), noDisk(), keyring(), 16L * MIB, 1024L * MIB, reporter()).unwrap();

        assertThat(memoryTiersOf(build.tiers())).singleElement().satisfies(tier -> assertThat(tier.isEvicting()).isFalse());
    }

    // --- no demotion manager touches it ---
    /// The evicting tier is left out of new block records, so only a record restored from the snapshot of a node that still
    /// kept the plain tier names it. Such a record is what a demotion manager would act on.
    @Test
    void demotion_leavesTheStreamsMemoryTierAlone() {
        var streams = boot(Option.none(), 16L * MIB, LARGE_HEAP).get("streams");

        for (var size : List.of(8 * MIB, 7 * MIB)) {
            var block = streams.instance().put(new byte[size]).await().unwrap();

            streams.metadataStore().computeLifecycle(block, record -> record.withTierAdded(TierLevel.MEMORY));
        }
        assertThat(streams.metadataStore().listBlocksByTier(TierLevel.MEMORY)).as("control: two candidates").hasSize(2);
        assertThat(memoryOf(streams).usedBytes()).as("control: above the 90 % demotion mark").isEqualTo(15L * MIB);

        streams.demotionManager().activate().unwrap();

        assertThat(streams.demotionManager().demote()).isZero();
        assertThat(streams.demotionManager().stats().blocksDemoted()).isZero();
        assertThat(memoryOf(streams).usedBytes()).isEqualTo(15L * MIB);
    }

    // --- one number for the tier and for the heap reserve ---
    @Test
    void unsetSize_isDerivedFromTheHeap_andReservedFromTheOthers() {
        assertMemory(boot(Option.none(), StorageConfig.DERIVE_STREAMS_MEMORY_MAX_BYTES, 256L * MIB), 32, 16);
    }

    @Test
    void writtenSize_isTheTiersSize_andReservedFromTheOthers() {
        var setups = boot(Option.none(), 40L * MIB, 256L * MIB);

        assertMemory(setups, 40, 12);
        assertThat(isClamped(setups)).isFalse();
    }

    @Test
    void writtenSizeOfExactlyAQuarterOfTheHeap_isKept() {
        var setups = boot(Option.none(), 64L * MIB, 256L * MIB);

        assertMemory(setups, 64, 1);
        assertThat(isClamped(setups)).isFalse();
    }

    @Test
    void writtenSizeAboveAQuarterOfTheHeap_isCutToIt_withAWarning() {
        var setups = boot(Option.none(), 100L * MIB, 256L * MIB);

        assertMemory(setups, 64, 1);
        assertThat(isClamped(setups)).isTrue();
    }

    @Test
    void writtenSizeAboveAQuarterOfASmallHeap_isNeverCutBelowTwoBlocks() {
        var setups = boot(Option.none(), 20L * MIB, 32L * MIB);

        assertMemory(setups, 16, 1);
        assertThat(isClamped(setups)).isTrue();
    }

    @Test
    void sizeBelowTwoBlocks_isRefused_namingTheKey() {
        tryBoot(Option.none(), 16L * MIB - 1, LARGE_HEAP).onSuccess(_ -> fail("a tier below two blocks must be refused"))
                                                         .onFailure(cause -> assertThat(cause.message()).contains("[storage.streams] memory_max_bytes")
                                                                                                        .contains("16777215"));
    }

    /// 24 MiB is below every derived size, so only the written value can produce it.
    @Test
    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    void aBootedNode_usesTheWrittenSize() {
        var storage = new HashMap<>(HermeticStorage.nodeStorageIn(tempDir, false));

        storage.put("streams", storage.get("artifacts").withMemoryMaxBytes(24L * MIB));
        var node = AetherNode.aetherNode(AetherNodeContentStorageWarnBootTest.minimalConfig(Option.none(),
                                                                                            Option.none(),
                                                                                            ConfigurationProvider.builder().build(),
                                                                                            Map.copyOf(storage)),
                                         () -> {})
                             .onFailure(cause -> fail("boot must succeed: " + cause.message()))
                             .unwrap();

        try {
            assertThat(memoryOf(node.storageSetups().get("streams")).maxBytes()).isEqualTo(24L * MIB);
        } finally {
            node.stop().await(timeSpan(10).seconds());
            ConfigService.clear();
            ResourceProvider.clear();
        }
    }

    // --- helpers ---
    private Map<String, StorageFactory.StorageSetup> boot(Option<EncryptionKeyring> keyring, long memoryMaxBytes, long heapBytes) {
        return tryBoot(keyring, memoryMaxBytes, heapBytes).unwrap();
    }

    private Result<Map<String, StorageFactory.StorageSetup>> tryBoot(Option<EncryptionKeyring> keyring, long memoryMaxBytes, long heapBytes) {
        var request = new StorageFactory.StreamSetupRequest(Option.none(),
                                                            tempDir.resolve("streams"),
                                                            NODE,
                                                            keyring,
                                                            StreamingConfig.DERIVE_SEGMENT_DISK_MAX_BYTES,
                                                            Option.none(),
                                                            memoryMaxBytes);

        return StorageFactory.createAll(Map.of(),
                                        NODE,
                                        Option.none(),
                                        Option.none(),
                                        request,
                                        HermeticStorage.synthesisDefaultsIn(tempDir),
                                        () -> heapBytes);
    }

    private static void assertMemory(Map<String, StorageFactory.StorageSetup> setups, int streamsMib, int othersMib) {
        assertThat(memoryOf(setups.get("streams")).maxBytes()).as("streams").isEqualTo((long) streamsMib * MIB);
        assertThat(memoryOf(setups.get("artifacts")).maxBytes()).as("artifacts").isEqualTo((long) othersMib * MIB);
        assertThat(memoryOf(setups.get("content")).maxBytes()).as("content").isEqualTo((long) othersMib * MIB);
    }

    private static boolean isClamped(Map<String, StorageFactory.StorageSetup> setups) {
        return setups.get("streams").degrade().isDegraded(OperatorWarningCode.STORAGE_MEMORY_TIER_CLAMPED);
    }

    private static StorageInstance.TierInfo memoryOf(StorageFactory.StorageSetup setup) {
        return setup.instance()
                    .tierInfo()
                    .stream()
                    .filter(tier -> tier.level() == TierLevel.MEMORY)
                    .findFirst()
                    .orElseThrow();
    }

    private static List<MemoryTier> memoryTiersOf(List<StorageTier> tiers) {
        return tiers.stream()
                    .filter(MemoryTier.class::isInstance)
                    .map(MemoryTier.class::cast)
                    .toList();
    }

    private Path noDisk() {
        return HermeticStorage.uncreatableRootIn(tempDir).resolve("segments");
    }

    private static DegradeReporter reporter() {
        return DegradeReporter.degradeReporter("streams");
    }

    private static EncryptionKeyring keyring() {
        return EncryptionKeyring.encryptionKeyring(Map.of("k1", BlockEncryptor.aesGcm(new byte[32], "k1").unwrap()), "k1").unwrap();
    }
}
