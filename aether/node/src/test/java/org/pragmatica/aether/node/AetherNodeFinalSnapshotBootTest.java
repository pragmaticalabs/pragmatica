// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.node;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;

import org.apache.logging.log4j.Level;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.pragmatica.aether.node.storage.StorageIdentityLock;
import org.pragmatica.aether.resource.ResourceProvider;
import org.pragmatica.config.ConfigService;
import org.pragmatica.config.ConfigurationProvider;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.utils.Causes;
import org.pragmatica.storage.BlockId;
import org.pragmatica.storage.MetadataSnapshot;
import org.pragmatica.storage.MountClaim;
import org.pragmatica.storage.SnapshotManager;
import org.pragmatica.testlogging.LogCapture;
import org.pragmatica.testlogging.SourceWalk;

import static java.nio.charset.StandardCharsets.UTF_8;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/// #4419, through the REAL boot and stop: an orderly stop writes a final metadata snapshot of every storage instance before it gives that
/// instance's claim up, so a reference confirmed before the stop began is there after the restart.
class AetherNodeFinalSnapshotBootTest {
    private static final String NODE = "final-snapshot-boot-test";
    private static final String NODE_PACKAGE = "org.pragmatica.aether.node";
    private static final String REF = "confirmed-before-the-stop";
    private static final BlockId BLOCK = BlockId.blockId("confirmed".getBytes(UTF_8)).unwrap();

    @TempDir
    Path tempDir;
    @TempDir
    Path movedAway;

    private AetherNode node;
    /// Holds the final snapshot writes of a test that asks for it; released in tearDown, so no write outlives its test.
    private final CountDownLatch held = new CountDownLatch(1);

    @AfterEach
    void tearDown() {
        held.countDown();
        Option.option(node).onPresent(booted -> booted.stop().await(AetherNode.STOP_BUDGET));
        ConfigService.clear();
        ResourceProvider.clear();
    }

    /// No periodic snapshot can have written the reference: the node is not started, so its tick is never armed.
    @Test
    @Timeout(value = 90, unit = SECONDS)
    void restart_rightAfterAWrite_findsTheReference_inEveryStorageInstance() {
        node = boot();

        assertThat(node.storageSetups()).as("fixture: the streams instance and at least one other").containsKey(StorageFactory.STREAMS_NAME).hasSizeGreaterThan(1);
        node.storageSetups().values().forEach(setup -> setup.metadataStore().putRef(REF, BLOCK));
        node.stop().await(AetherNode.STOP_BUDGET).unwrap();
        node = boot();

        assertThat(node.storageSetups()).allSatisfy((name, setup) -> assertThat(setup.metadataStore().resolveRef(REF)).as("the reference in '%s' after the restart", name)
                                                                                                                      .isEqualTo(Option.some(BLOCK)));
    }

    /// The writes are held past their bound: the stop ends without them, and every volume stays claimed until its own write has ended.
    @Test
    @Timeout(value = 120, unit = SECONDS)
    void stop_whileTheFinalSnapshotsStillRun_goesOn_warnsOncePerInstance_andKeepsTheClaimsUntilTheyEnd() {
        node = boot();
        node.holdStop(AetherNode.StopStage.FINAL_SNAPSHOT, held);

        try (var logs = LogCapture.capture(NODE_PACKAGE, Level.WARN, false)) {
            var report = node.stop().await(AetherNode.STOP_BUDGET).unwrap();

            assertThat(report.isClean()).as("the report carries the overrun").isFalse();
            assertThat(node.storageSetups().keySet()).allSatisfy(name -> assertThat(finalSnapshotLines(logs, name)).as("warnings about '%s'", name)
                                                                                                                   .hasSize(1));
        }

        // Listed once, while the writes are held: a walk beside a running write would meet its temporary files.
        var volumes = claimedVolumes();

        assertThat(volumes).as("fixture: volumes of several instances are claimed").hasSizeGreaterThan(1);
        assertThat(volumes).as("no claim is given up while the writes run").allMatch(volume -> !isFree(volume));

        held.countDown();

        await().atMost(Duration.ofSeconds(20))
               .untilAsserted(() -> assertThat(volumes).as("every claim is given up once its write has ended")
                                                       .allMatch(AetherNodeFinalSnapshotBootTest::isFree));
    }

    /// Only the streams' own write is held: another instance's write ending must not give the stream volume up.
    @Test
    @Timeout(value = 90, unit = SECONDS)
    void stop_whileOnlyTheStreamsSnapshotRuns_keepsTheStreamVolumeClaimedUntilItEnds() {
        node = boot();
        node.storageSetups().computeIfPresent(StorageFactory.STREAMS_NAME, (_, setup) -> withSnapshotsHeld(setup));

        var streamVolume = tempDir.resolve("stream-segments").resolve(StorageIdentityLock.CLAIM_DIR);

        assertThat(isFree(streamVolume)).as("fixture: the node claims the stream volume").isFalse();

        try (var logs = LogCapture.capture(NODE_PACKAGE, Level.WARN, false)) {
            node.stop().await(AetherNode.STOP_BUDGET).unwrap();

            assertThat(node.storageSetups().keySet()).filteredOn(name -> !finalSnapshotLines(logs, name).isEmpty())
                                                     .as("fixture: only the streams write is still running")
                                                     .containsExactly(StorageFactory.STREAMS_NAME);
        }

        assertThat(isFree(streamVolume)).as("the stream volume is kept while the streams write runs").isFalse();

        held.countDown();

        await().atMost(Duration.ofSeconds(20))
               .untilAsserted(() -> assertThat(isFree(streamVolume)).as("the stream volume is given up once the streams write has ended")
                                                                    .isTrue());
    }

    /// One instance's snapshot directory cannot be written: the stop names it once and the other instances are written.
    @Test
    @Timeout(value = 90, unit = SECONDS)
    void stop_withAFinalSnapshotThatFails_goesOn_isReportedWithItsCause_andWarnsOnceAboutThatInstance() throws IOException {
        node = boot();
        replaceWithAFile(tempDir.resolve("metadata-snapshots"));

        try (var logs = LogCapture.capture(NODE_PACKAGE, Level.WARN, false)) {
            var report = node.stop().await(AetherNode.STOP_BUDGET).unwrap();

            assertThat(report.isClean()).as("a stop that did not save the metadata is not clean").isFalse();
            assertThat(report.summary()).contains("final metadata snapshot of storage 'artifacts' was not written", "metadata-snapshots");
            assertThat(finalSnapshotLines(logs, "artifacts")).hasSize(1);
            assertThat(finalSnapshotLines(logs, StorageFactory.STREAMS_NAME)).isEmpty();
        }

        assertThat(claimedVolumes()).as("every claim is given up").isNotEmpty().allMatch(AetherNodeFinalSnapshotBootTest::isFree);
    }

    /// A node without a storage id keeps no stream data on disk, so its streams instance expects no snapshot, and the stop says nothing.
    @Test
    @Timeout(value = 90, unit = SECONDS)
    void stop_ofANodeThatKeepsNoStreamDataOnDisk_isClean_andSaysNothingOfItsSnapshot() throws IOException {
        var streamVolume = Files.createDirectories(tempDir.resolve("stream-segments"));

        Files.writeString(streamVolume.resolve(StorageIdentityLock.CLAIM_DIR), "not a directory");
        node = boot();

        assertThat(node.storageSetups().get(StorageFactory.STREAMS_NAME).snapshotManager()).as("fixture: streams keeps nothing on disk")
                                                                                          .isSameAs(SnapshotManager.NOOP);

        try (var logs = LogCapture.capture(NODE_PACKAGE, Level.WARN, false)) {
            var report = node.stop().await(AetherNode.STOP_BUDGET).unwrap();

            assertThat(report.isClean()).as(report.summary()).isTrue();
            assertThat(finalSnapshotLines(logs, StorageFactory.STREAMS_NAME)).isEmpty();
        }
    }

    /// `setup` with a snapshot manager whose final write waits for [#held].
    private StorageFactory.StorageSetup withSnapshotsHeld(StorageFactory.StorageSetup setup) {
        return new StorageFactory.StorageSetup(setup.name(),
                                               setup.instance(),
                                               HeldSnapshotManager.heldSnapshotManager(setup.snapshotManager(), held),
                                               setup.readinessGate(),
                                               setup.metadataStore(),
                                               setup.demotionManager(),
                                               setup.garbageCollector(),
                                               setup.dhtMarkerCheck(),
                                               setup.committedDiskMarker(),
                                               setup.promotionManager(),
                                               setup.prefetchManager(),
                                               setup.degrade());
    }

    private static List<String> finalSnapshotLines(LogCapture logs, String instance) {
        return logs.messages().stream().filter(line -> line.contains("final metadata snapshot of storage '" + instance + "'")).toList();
    }

    /// Every directory below the node's storage that a claim was taken on.
    private List<Path> claimedVolumes() {
        try {
            return SourceWalk.files(tempDir).stream().filter(file -> file.endsWith(MountClaim.CLAIM_FILE)).map(Path::getParent).toList();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /// Whether another node can take the volume now; it is given back at once.
    private static boolean isFree(Path volume) {
        return MountClaim.claim(volume, "another-node").onSuccess(MountClaim::release).isSuccess();
    }

    private void replaceWithAFile(Path directory) throws IOException {
        if (Files.exists(directory)) {
            Files.move(directory, movedAway.resolve("directory"));
        }

        Files.writeString(directory, "not a directory");
    }

    private AetherNode boot() {
        return AetherNode.aetherNode(AetherNodeContentStorageWarnBootTest.minimalConfig(NodeId.nodeId(NODE).unwrap(),
                                                                                        Option.none(),
                                                                                        Option.none(),
                                                                                        ConfigurationProvider.builder().build(),
                                                                                        Map.of("artifacts", HermeticStorage.storageConfigAt(tempDir, false))),
                                     () -> {})
                         .unwrap();
    }

    /// Every call goes to `delegate`; [#snapshotNow] first waits until `release` opens.
    private record HeldSnapshotManager(SnapshotManager delegate, CountDownLatch release) implements SnapshotManager {
        static HeldSnapshotManager heldSnapshotManager(SnapshotManager delegate, CountDownLatch release) {
            return new HeldSnapshotManager(delegate, release);
        }

        @Override
        public Result<MetadataSnapshot> snapshotNow() {
            return Result.lift(Causes::fromThrowable, release::await).flatMap(delegate::snapshotNow);
        }

        @Override
        public void maybeSnapshot() {
            delegate.maybeSnapshot();
        }

        @Override
        public void forceSnapshot() {
            delegate.forceSnapshot();
        }

        @Override
        public Result<Option<MetadataSnapshot>> restoreFromLatest() {
            return delegate.restoreFromLatest();
        }

        @Override
        public long lastSnapshotEpoch() {
            return delegate.lastSnapshotEpoch();
        }

        @Override
        public long lastSnapshotTimestamp() {
            return delegate.lastSnapshotTimestamp();
        }
    }
}
