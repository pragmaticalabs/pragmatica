// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.node;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.pragmatica.aether.config.SharedTierConfig;
import org.pragmatica.aether.config.StorageConfig;
import org.pragmatica.aether.environment.ComputeProvider;
import org.pragmatica.aether.environment.DiscoveryProvider;
import org.pragmatica.aether.environment.EnvironmentIntegration;
import org.pragmatica.aether.environment.LoadBalancerProvider;
import org.pragmatica.aether.environment.SecretsProvider;
import org.pragmatica.aether.node.storage.StorageIdentityError;
import org.pragmatica.aether.node.storage.StorageIdentityLock;
import org.pragmatica.aether.resource.ResourceProvider;
import org.pragmatica.config.ConfigService;
import org.pragmatica.config.ConfigurationProvider;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.io.FileOps;
import org.pragmatica.storage.MountClaim;
import org.pragmatica.consensus.NodeId;
import org.apache.logging.log4j.Level;
import org.pragmatica.testlogging.LogCapture;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.fail;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.when;
import static org.pragmatica.lang.io.TimeSpan.timeSpan;

/// #3923, through the REAL boot path (`AetherNode.aetherNode`): a node takes its data volume's [StorageIdentityLock] before it
/// writes anything there, refuses to boot when the volume cannot be identified, and gives the volume up when it stops.
/// The volume is the `stream-segments` directory beside the `artifacts` disk path: Aether alone creates it, so whatever it holds is
/// stream data, and nothing else on that disk is.
class AetherNodeStorageIdentityBootTest {
    private static final String OTHER_HOLDER = "another-node";
    private static final String NODE = "storage-identity-boot-test";
    private static final String NON_DURABLE_PROPERTY = "aether.allowNonDurableStreams";
    private static final String STATE_DIR_PROPERTY = "aether.state.dir";

    @TempDir
    Path tempDir;

    private AetherNode node;
    private Option<String> previousNonDurable;
    private Option<String> previousStateDir;

    @BeforeEach
    void rememberProperties() {
        previousNonDurable = Option.option(System.getProperty(NON_DURABLE_PROPERTY));
        previousStateDir = Option.option(System.getProperty(STATE_DIR_PROPERTY));
    }

    @AfterEach
    void tearDown() {
        if (node != null) {
            node.stop().await(timeSpan(10).seconds()).onFailure(_ -> {});
        }

        ConfigService.clear();
        ResourceProvider.clear();
        restore(NON_DURABLE_PROPERTY, previousNonDurable);
        restore(STATE_DIR_PROPERTY, previousStateDir);
    }

    private static void restore(String property, Option<String> previous) {
        previous.onPresent(value -> System.setProperty(property, value))
                .onEmpty(() -> System.clearProperty(property));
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

    /// The volume is taken by ANOTHER holder afterwards: the same node taking it again would succeed over a claim that was kept.
    @Test
    @Timeout(value = 60, unit = SECONDS)
    void stop_whoseComponentThrows_stillGivesTheVolumeUp() {
        var volume = freshVolume();
        var discovery = mock(DiscoveryProvider.class);

        when(discovery.stopWatching()).thenThrow(new IllegalStateException("the discovery watch cannot be stopped"));
        node = AetherNode.aetherNode(configOf(NODE, Option.some(discoveryOnly(discovery)), artifactsBeside(volume)), () -> {}).unwrap();

        assertThat(failedSteps(stopNode())).containsExactly("Node components");
        assertFree(volume);
    }

    @Test
    @Timeout(value = 60, unit = SECONDS)
    void stop_whosePrologueThrows_stillCompletes_andGivesUpTheVolumeAndTheDiskTier() {
        var volume = freshVolume();
        var uncancellable = spy(PeriodicTasks.periodicTasks());

        doThrow(new IllegalStateException("the periodic tasks cannot be cancelled")).when(uncancellable).cancel();

        try (var periodicTasks = mockStatic(PeriodicTasks.class)) {
            periodicTasks.when(PeriodicTasks::periodicTasks).thenReturn(uncancellable);
            node = bootOver(volume).unwrap();
        }

        assertThat(failedSteps(stopNode())).containsExactly("Stop prologue");
        assertFree(volume);
        assertDiskTierFree(volume);
    }

    /// A construction that ends without a node, one test per way out. ANOTHER holder takes the volume afterwards, as after a stop.
    @Test
    @Timeout(value = 60, unit = SECONDS)
    void construction_refusedByAHeldDiskPath_givesTheVolumeUp() {
        var volume = freshVolume();
        var diskPath = MountClaim.claim(diskMount(volume), OTHER_HOLDER).unwrap();

        refusalOf(bootOver(volume));
        diskPath.release();

        assertThat(volume.resolve(StorageIdentityLock.ID_FILE)).as("control: the boot had taken the volume").isRegularFile();
        assertFree(volume);
    }

    @Test
    @Timeout(value = 60, unit = SECONDS)
    void construction_refusedByAStreamDirectoryThatIsAFile_givesTheVolumeUp() throws Exception {
        var volume = freshVolume();

        // The volume has an id already, so the file is not taken for stream data without one.
        StorageIdentityLock.acquire(volume, NODE).unwrap().release();
        Files.writeString(volume.resolve(NODE), "not a directory");

        refusalOf(bootRequired(volume));

        assertFree(volume);
    }

    @Test
    @Timeout(value = 60, unit = SECONDS)
    void construction_thatThrowsBeforeThePartitionManager_isRefused_andGivesUpTheVolumeAndTheDiskTier() {
        var volume = freshVolume();

        var refusal = refusalOf(AetherNode.aetherNode(configOf(NODE, Option.some(unreadableDiscovery()), artifactsBeside(volume)), () -> {}));

        assertThat(refusal.message()).contains("the discovery cannot be read");
        assertFree(volume);
        assertDiskTierFree(volume);
    }

    /// The last thing the assembly evaluates before the node exists, so everything it opens is open.
    @Test
    @Timeout(value = 60, unit = SECONDS)
    void construction_thatThrowsAfterThePartitionManager_isRefused_andGivesUpTheVolumeAndTheDiskTier() {
        var volume = freshVolume();

        try (var startAfterStop = mockStatic(AetherNode.StartAfterStop.class)) {
            startAfterStop.when(() -> AetherNode.StartAfterStop.startAfterStop(any()))
                          .thenThrow(new IllegalStateException("the node cannot be assembled"));

            assertThat(refusalOf(bootOver(volume)).message()).contains("the node cannot be assembled");
        }

        assertFree(volume);
        assertDiskTierFree(volume);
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
        var segments = volume.resolve("node-from-the-previous-run").resolve("segments");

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

    /// A node restarted in one JVM while its earlier run is still stopping: the boot waits for that run to give the volume up.
    @Test
    @Timeout(value = 60, unit = SECONDS)
    void volumeHeldByAnEarlierRunOfTheNode_bootWaitsForItsRelease() {
        var volume = freshVolume();
        var earlier = StorageIdentityLock.acquire(volume, NODE).unwrap();

        assertBootWaitsFor(volume, earlier::release);
    }

    @Test
    @Timeout(value = 60, unit = SECONDS)
    void diskMountHeldByAnEarlierRunOfTheNode_bootWaitsForItsRelease() {
        var volume = freshVolume();
        var earlier = MountClaim.claim(diskMount(volume), NODE).unwrap();

        assertBootWaitsFor(volume, earlier::release);
    }

    private void assertBootWaitsFor(Path volume, Supplier<Unit> release) {
        var released = new AtomicBoolean();

        Thread.ofPlatform().daemon().start(() -> releaseLater(release, released));
        node = bootOver(volume).unwrap();

        assertThat(released).as("the boot ended only after the earlier run's release").isTrue();
    }

    // The delay outlasts a boot that does not wait.
    private static void releaseLater(Supplier<Unit> release, AtomicBoolean released) {
        try {
            SECONDS.sleep(8);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        released.set(true);
        release.get();
    }

    /// The operator's `disk_path` may sit beside files that are not Aether's (`/var/aether`, `/srv/aether`): they are not data without an id.
    @Test
    @Timeout(value = 60, unit = SECONDS)
    void unrelatedFilesBesideTheDiskPath_doNotRefuseAFreshNode() throws Exception {
        var volume = freshVolume();

        Files.createDirectories(volume.getParent().resolve("log"));
        Files.writeString(volume.getParent().resolve("log").resolve("syslog"), "not Aether's");
        node = bootOver(volume).unwrap();

        assertThat(volume.resolve(StorageIdentityLock.ID_FILE)).as("a fresh stream volume gets its id").isRegularFile();
    }

    /// The claim cannot be taken (a file stands where its directory goes) while the volume itself is writable. An embedded node boots
    /// without an id, and a node without an id writes no stream data.
    @Test
    @Timeout(value = 60, unit = SECONDS)
    void claimThatCannotBeTaken_embeddedNodeBoots_andWritesNothingToTheVolume() throws Exception {
        var volume = freshVolume();

        Files.createDirectories(volume);
        Files.writeString(volume.resolve(StorageIdentityLock.CLAIM_DIR), "not a directory");
        node = bootOver(volume).unwrap();

        try (var entries = Files.list(volume)) {
            assertThat(entries.map(entry -> entry.getFileName().toString())).as("a node without an id writes no stream data")
                                                                            .containsExactly(StorageIdentityLock.CLAIM_DIR);
        }
    }

    /// The same with an explicit `wal_path`: without an id nothing goes to the WAL disk either.
    @Test
    @Timeout(value = 60, unit = SECONDS)
    void claimThatCannotBeTaken_withAnExplicitWalPath_writesNothingToTheWalDiskEither() throws Exception {
        var volume = freshVolume();

        plantUnclaimable(volume);
        Files.createDirectories(walDisk());
        node = boot(NODE, storageOver(volume, walDisk())).unwrap();

        assertThat(namesIn(volume)).containsExactly(StorageIdentityLock.CLAIM_DIR);
        assertThat(namesIn(walDisk())).as("a node without an id writes no WAL").isEmpty();
    }

    /// The production boot with non-durable streams allowed. Its directory gates create `<volume>/<node>/...`, which a later boot would
    /// take for stream data without an id, so they are skipped when the node has none.
    @Test
    @Timeout(value = 60, unit = SECONDS)
    void optedInProductionBootWithoutAnId_leavesNoDirectory_soTheRepairedVolumeBoots() throws Exception {
        var volume = freshVolume();

        plantUnclaimable(volume);
        System.setProperty(NON_DURABLE_PROPERTY, "true");
        node = bootRequired(volume).unwrap();
        assertThat(namesIn(volume)).containsExactly(StorageIdentityLock.CLAIM_DIR);
        stopNode();
        Files.delete(volume.resolve(StorageIdentityLock.CLAIM_DIR));
        node = bootRequired(volume).unwrap();

        assertThat(volume.resolve(StorageIdentityLock.ID_FILE)).as("the repaired volume gets its id").isRegularFile();
    }

    @Test
    @Timeout(value = 60, unit = SECONDS)
    void productionBoot_overAVolumeThatCannotBeClaimed_refuses() throws Exception {
        var volume = freshVolume();

        plantUnclaimable(volume);

        assertThat(refusalOf(bootRequired(volume))).isInstanceOf(StorageIdentityError.Unavailable.class);
    }

    /// The production gates run after the volume is taken: the volume has its id before a stream directory appears in it.
    @Test
    @Timeout(value = 60, unit = SECONDS)
    void productionBoot_overAFreshVolume_mintsTheId_andCreatesTheStreamDirectories() {
        var volume = freshVolume();

        node = bootRequired(volume).unwrap();

        assertThat(volume.resolve(StorageIdentityLock.ID_FILE)).isRegularFile();
        assertThat(volume.resolve(NODE).resolve("wal")).isDirectory();
        assertThat(volume.resolve(NODE).resolve("segments")).isDirectory();
    }

    @Test
    @Timeout(value = 60, unit = SECONDS)
    void uncreatableVolume_withASentinelThatSaysItWasUsed_refusesTheBoot() throws Exception {
        System.setProperty(STATE_DIR_PROPERTY, tempDir.resolve("state").toString());

        var storage = HermeticStorage.nodeStorageIn(tempDir, false);
        var sentinel = StorageFactory.sentinelFor(AetherNode.streamDataDir(storage, NodeId.nodeId(NODE).unwrap()).resolve("snapshots"))
                                     .unwrap();

        Files.createDirectories(sentinel.getParent());
        Files.writeString(sentinel, "written before");

        assertThat(refusalOf(boot(NODE, storage))).isInstanceOf(StorageIdentityError.VolumeMissing.class);
    }

    @Test
    @Timeout(value = 60, unit = SECONDS)
    void missingExplicitWalPath_refusesTheBoot_andIsNotCreated() {
        assertThat(refusalOf(boot(NODE, storageOver(freshVolume(), walDisk())))).isInstanceOf(StorageIdentityError.ConfiguredPathMissing.class);
        assertThat(walDisk()).doesNotExist();
    }

    /// The volume and its WAL disk moved to a node with a new NodeId: the id directory on the WAL disk belongs to the volume, not the node.
    @Test
    @Timeout(value = 60, unit = SECONDS)
    void freshNodeId_overTheSameVolumeAndWalDisk_boots_withTheSameId() throws Exception {
        var volume = freshVolume();

        Files.createDirectories(walDisk());

        var id = identify(volume, walDisk());

        Files.createDirectories(walDisk().resolve("earlier-node"));
        Files.writeString(walDisk().resolve("earlier-node").resolve("0.wal"), "records");
        node = boot(NODE, storageOver(volume, walDisk())).unwrap();

        assertThat(idOn(volume)).isEqualTo(id);
        assertThat(walDisk().resolve(NODE)).as("the node writes its WAL").isDirectory();
    }

    @Test
    @Timeout(value = 60, unit = SECONDS)
    void walDiskReplacedByAnEmptyOne_refusesTheBoot_andNamesBothCauses() throws Exception {
        var volume = freshVolume();
        var replacement = tempDir.resolve("wal-replacement");

        Files.createDirectories(walDisk());
        Files.createDirectories(replacement);
        identify(volume, walDisk());

        var refusal = refusalOf(boot(NODE, storageOver(volume, replacement)));

        assertThat(refusal).isInstanceOf(StorageIdentityError.WalDirectoryMissing.class);
        assertThat(refusal.message()).contains("the WAL disk was replaced").contains("wal_path was set for the first time");
        assertThat(namesIn(replacement)).isEmpty();
    }

    /// A crash between the id directory and the id file leaves an empty directory with an unused id: it is no data.
    @Test
    @Timeout(value = 60, unit = SECONDS)
    void unusedIdDirectoryOnTheWalDisk_doesNotRefuse_andTheNodeGetsANewId() throws Exception {
        var volume = freshVolume();
        var unused = "0b5c3c0e-6d2f-4c0e-9a53-3f1f0b7c2d11";

        Files.createDirectories(walDisk().resolve(unused));
        node = boot(NODE, storageOver(volume, walDisk())).unwrap();

        assertThat(idOn(volume)).isNotEqualTo(unused);
        assertThat(walDisk().resolve(idOn(volume))).isDirectory();
    }

    @Test
    @Timeout(value = 120, unit = SECONDS)
    void twoNodesOnOneWalPath_bothRestart_andNeitherIsWarnedAboutTheOthersIdDirectory() throws Exception {
        var first = tempDir.resolve("first").resolve("stream-segments");
        var second = tempDir.resolve("second").resolve("stream-segments");

        Files.createDirectories(walDisk());

        try (var capture = LogCapture.capture(AbandonedStreamData.class.getName(), Level.INFO, false)) {
            bootAndStop("node-1", first);
            bootAndStop("node-2", second);
            bootAndStop("node-1", first);
            bootAndStop("node-2", second);

            assertThat(idOn(first)).isNotEqualTo(idOn(second));
            assertThat(capture.messages()).noneMatch(message -> message.contains(idOn(first)) || message.contains(idOn(second)));
        }
    }

    @Test
    @Timeout(value = 60, unit = SECONDS)
    void streamsSnapshot_isStampedWithTheVolumesId() {
        var volume = freshVolume();

        node = bootOver(volume).unwrap();

        var snapshot = node.storageSetups().get(StorageFactory.STREAMS_NAME).snapshotManager().snapshotNow().unwrap();

        assertThat(snapshot.storageId().or("no stamp")).isEqualTo(idOn(volume));
    }

    /// A shared-only `artifacts` section that was never derived has a blank `disk_path`, which places the stream volume under the
    /// process's working directory. The node refuses that section, so taking the volume must not create it first.
    @Test
    @Timeout(value = 60, unit = SECONDS)
    void underivedArtifactsSection_isRefused_beforeAnythingIsCreatedInTheWorkingDirectory() throws Exception {
        var misplaced = Path.of("stream-segments");

        assertThat(misplaced).as("precondition: nothing of an earlier run").doesNotExist();

        try {
            assertThat(refusalOf(boot(NODE, Map.of("artifacts", StorageConfig.sharedOnly(SharedTierConfig.dht())))))
                .isInstanceOf(StorageFactory.UnderivedStoragePaths.class);
            assertThat(misplaced).as("a refused section leaves nothing behind").doesNotExist();
        } finally {
            deleteTree(misplaced);
        }
    }

    /// Control, green before and after: an embedded node (it never passes through `Main`) over a volume that cannot be created
    /// keeps booting without durable storage.
    @Test
    @Timeout(value = 60, unit = SECONDS)
    void uncreatableVolume_embeddedNodeStillBoots() {
        node = boot(NODE, HermeticStorage.nodeStorageIn(tempDir, false)).unwrap();
        assertThat(HermeticStorage.uncreatableRootIn(tempDir)).doesNotExist();
    }

    private Path freshVolume() {
        return tempDir.resolve("data").resolve("stream-segments");
    }

    private Path walDisk() {
        return tempDir.resolve("wal-disk");
    }

    private void bootAndStop(String id, Path volume) {
        node = boot(id, storageOver(volume, walDisk())).unwrap();
        stopNode();
    }

    private StopReport stopNode() {
        var report = node.stop().await(timeSpan(30).seconds()).unwrap();

        node = null;

        return report;
    }

    private static List<String> failedSteps(StopReport report) {
        return report.failures().stream().map(StopReport.StepFailure::step).toList();
    }

    private static void assertFree(Path volume) {
        StorageIdentityLock.acquire(volume, OTHER_HOLDER)
                           .onFailure(cause -> fail("the volume must be free: " + cause.message()))
                           .onSuccess(StorageIdentityLock::release);
    }

    private static EnvironmentIntegration unreadableDiscovery() {
        return new EnvironmentIntegration() {
            @Override
            public Option<ComputeProvider> compute() {
                return Option.none();
            }

            @Override
            public Option<SecretsProvider> secrets() {
                return Option.none();
            }

            @Override
            public Option<LoadBalancerProvider> loadBalancer() {
                return Option.none();
            }

            @Override
            public Option<DiscoveryProvider> discovery() {
                throw new IllegalStateException("the discovery cannot be read");
            }
        };
    }

    /// Where [HermeticStorage#storageConfigAt] puts the disk tier of [#artifactsBeside].
    private static Path diskMount(Path volume) {
        return volume.resolveSibling("storage");
    }

    /// The claim file outlives the claim, so its presence shows that the boot had taken the mount that is free now.
    private static void assertDiskTierFree(Path volume) {
        assertThat(diskMount(volume).resolve(MountClaim.CLAIM_FILE)).as("control: the disk tier had claimed its mount").isRegularFile();
        MountClaim.claim(diskMount(volume), OTHER_HOLDER)
                  .onFailure(cause -> fail("the disk tier must be free: " + cause.message()))
                  .onSuccess(MountClaim::release);
    }

    private static EnvironmentIntegration discoveryOnly(DiscoveryProvider discovery) {
        return EnvironmentIntegration.environmentIntegration(Option.none(), Option.none(), Option.none(), Option.some(discovery));
    }

    private static void plantUnclaimable(Path volume) throws Exception {
        Files.createDirectories(volume);
        Files.writeString(volume.resolve(StorageIdentityLock.CLAIM_DIR), "not a directory");
    }

    private static void deleteTree(Path root) throws Exception {
        if (Files.notExists(root)) {
            return;
        }

        try (var paths = Files.walk(root)) {
            for (var path : paths.sorted(Comparator.reverseOrder()).toList()) {
                Files.delete(path);
            }
        }
    }

    private static List<String> namesIn(Path directory) throws Exception {
        try (var entries = Files.list(directory)) {
            return entries.map(entry -> entry.getFileName().toString()).toList();
        }
    }

    private static String identify(Path volume, Path walDisk) {
        return HermeticStorage.identify(StorageIdentityLock.Request.request(volume,
                                                                            "earlier-node",
                                                                            Option.none(),
                                                                            Option.some(walDisk),
                                                                            Option.none(),
                                                                            StorageIdentityLock.Mode.REQUIRED,
                                                                            false,
                                                                            timeSpan(0).millis()))
                              .value();
    }

    private static String idOn(Path volume) {
        return FileOps.readString(volume.resolve(StorageIdentityLock.ID_FILE)).unwrap();
    }

    private static Map<String, StorageConfig> storageOver(Path volume, Path walDisk) {
        return Map.of("artifacts",
                      HermeticStorage.storageConfigAt(volume.getParent(), false),
                      "streams",
                      HermeticStorage.storageConfigAt(volume.getParent().resolve("unused"), walDisk.toString(), false));
    }

    private static Result<AetherNode> bootRequired(Path volume) {
        return AetherNode.aetherNode(configOf(NODE, Map.of("artifacts", HermeticStorage.storageConfigAt(volume.getParent(), false))),
                                     (_, _) -> Unit.unit(),
                                     StorageIdentityLock.Mode.REQUIRED);
    }

    private static Result<AetherNode> bootOver(Path volume) {
        return boot(NODE, artifactsBeside(volume));
    }

    private static Map<String, StorageConfig> artifactsBeside(Path volume) {
        return Map.of("artifacts", HermeticStorage.storageConfigAt(volume.getParent(), false));
    }

    private static Result<AetherNode> boot(String id, Map<String, StorageConfig> storage) {
        return AetherNode.aetherNode(configOf(id, storage), () -> {});
    }

    private static AetherNodeConfig configOf(String id, Map<String, StorageConfig> storage) {
        return configOf(id, Option.none(), storage);
    }

    private static AetherNodeConfig configOf(String id, Option<EnvironmentIntegration> environment, Map<String, StorageConfig> storage) {
        return AetherNodeContentStorageWarnBootTest.minimalConfig(NodeId.nodeId(id).unwrap(),
                                                                  environment,
                                                                  Option.none(),
                                                                  ConfigurationProvider.builder().build(),
                                                                  storage);
    }

    private Cause refusalOf(Result<AetherNode> result) {
        result.onSuccess(booted -> node = booted);

        return causeOf(result);
    }

    private static Cause causeOf(Result<?> result) {
        return result.fold(cause -> cause, _ -> fail("expected a refusal, but it succeeded"));
    }
}
