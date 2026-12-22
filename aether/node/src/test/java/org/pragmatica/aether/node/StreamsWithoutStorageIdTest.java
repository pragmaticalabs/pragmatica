// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.node;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Function;
import java.util.stream.Stream;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.pragmatica.aether.config.AppHttpConfig;
import org.pragmatica.aether.config.HttpProtocol;
import org.pragmatica.aether.config.SliceConfig;
import org.pragmatica.aether.config.StorageConfig;
import org.pragmatica.aether.config.StorageEncryptionConfig;
import org.pragmatica.aether.node.StorageFactory.StorageSetup;
import org.pragmatica.aether.node.assembly.StorageAssembly;
import org.pragmatica.aether.node.storage.StorageIdentityLock;
import org.pragmatica.aether.node.storage.StorageIdentityLock.Outcome;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.net.NodeInfo;
import org.pragmatica.dht.DHTConfig;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.io.FileOps;
import org.pragmatica.lang.utils.Causes;
import org.pragmatica.net.tcp.TlsConfig;
import org.pragmatica.storage.AppendLog;
import org.pragmatica.storage.BlockEncryptor;
import org.pragmatica.storage.EncryptionKeyring;
import org.pragmatica.storage.TierLevel;
import org.pragmatica.storage.WriterGate;
import org.pragmatica.testing.PollUntil;
import org.pragmatica.utility.warning.OperatorWarning;
import org.pragmatica.utility.warning.OperatorWarningCode;
import org.pragmatica.utility.warning.OperatorWarningSink;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.fail;
import static org.pragmatica.net.tcp.NodeAddress.nodeAddress;

/// #3923: a node without a storage id keeps no stream data on disk: no stream directory, no WAL (an explicit `wal_path` is off
/// too), no segment, no snapshot, no marker. Every volume here is writable, so what keeps the files away is the missing id and
/// not a failing disk; the first test is the control that the same calls do write when the node has one.
///
/// A node with a storage id writes only while it holds the volume: every stream writer the node assembles takes its permits from
/// the gate of the lock on that volume, so releasing the lock refuses each of them.
class StreamsWithoutStorageIdTest {
    private static final String NODE = "node-without-id";
    private static final String STATE_DIR_PROPERTY = "aether.state.dir";
    private static final Cause NO_ID = Causes.cause("the volume is held read-only");

    @TempDir
    Path tempDir;

    private final Map<String, StorageSetup> setups = new HashMap<>();
    private String previousStateDir;

    /// One row per stream writer that is handed the gate on its own. A row whose writer has another gate still writes after the
    /// lock is released.
    enum VolumeWrite {
        BLOCK_PUT(false, streams -> streams.instance().put("a block".getBytes()).await()),
        ENCRYPTED_BLOCK_PUT(true, streams -> streams.instance().put("a block".getBytes()).await()),
        LOG_OPEN(false, streams -> streams.instance().openLog("orders/0").onSuccess(AppendLog::close)),
        SNAPSHOT(false, streams -> streams.snapshotManager().snapshotNow());

        private final boolean encrypted;
        private final Function<StorageSetup, Result<?>> call;

        VolumeWrite(boolean encrypted, Function<StorageSetup, Result<?>> call) {
            this.encrypted = encrypted;
            this.call = call;
        }
    }

    @BeforeEach
    void useAStateDirOfThisTest() {
        previousStateDir = System.getProperty(STATE_DIR_PROPERTY);
        System.setProperty(STATE_DIR_PROPERTY, tempDir.resolve("state").toString());
    }

    @AfterEach
    void shutDownAndRestoreTheStateDir() {
        setups.values().forEach(setup -> setup.instance().shutdown());

        if (previousStateDir == null) {
            System.clearProperty(STATE_DIR_PROPERTY);
        } else {
            System.setProperty(STATE_DIR_PROPERTY, previousStateDir);
        }
    }

    @Test
    void nodeWithAStorageId_writesTheStreamDirectoryTheWalAndTheSnapshot() {
        var streams = streams(config(explicitWal()), Option.none(), withId());

        useTheStorage(streams);

        assertThat(volume().resolve(NODE).resolve("segments")).isDirectory();
        assertThat(volume().resolve(NODE).resolve("snapshots")).isNotEmptyDirectory();
        assertThat(walRoot().resolve(NODE)).isDirectory();
        assertThat(sentinel()).exists();
        assertThat(streams.instance().logRoot().isPresent()).isTrue();
    }

    @Test
    void nodeWithoutAStorageId_writesNoStreamFile() {
        var streams = streams(config(Map.of()), Option.none(), withoutId());

        useTheStorage(streams);

        assertNoStreamFile(streams);
    }

    @Test
    void nodeWithoutAStorageId_writesNoWal_underAnExplicitWalPath() {
        var streams = streams(config(explicitWal()), Option.none(), withoutId());

        useTheStorage(streams);

        assertNoStreamFile(streams);
        assertThat(walRoot()).doesNotExist();
    }

    @Test
    void nodeWithoutAStorageId_writesNoEncryptionMarker_whenStreamsAreEncrypted() {
        var streams = streams(encrypted(config(Map.of())), Option.some(keyring()), withoutId());

        useTheStorage(streams);

        assertNoStreamFile(streams);
    }

    /// The snapshot manager answers as one that has nothing: a restore finds none, so the storage is ready, and a snapshot asked
    /// for by a caller that needs it on disk fails instead of claiming to be written.
    @Test
    void nodeWithoutAStorageId_isReady_andNeverClaimsASnapshotOnDisk() {
        var streams = streams(config(Map.of()), Option.none(), withoutId());

        assertThat(streams.readinessGate().isReadReady()).isTrue();
        assertThat(streams.snapshotManager().snapshotNow().isFailure()).isTrue();
        assertThat(streams.snapshotManager().restoreFromLatest().unwrap().isEmpty()).isTrue();
    }

    @Test
    void nodeWithoutAStorageId_tellsTheOperatorThatStreamsAreInMemoryOnly_andWhy() throws Exception {
        var raised = new CopyOnWriteArrayList<OperatorWarning>();
        var streams = streams(config(explicitWal()), Option.none(), withoutId());

        streams.degrade().bind(OperatorWarningSink.handingOffTo(raised::add));
        awaitOne(raised);

        assertThat(raised).hasSize(1);
        assertThat(raised.getFirst().code()).isEqualTo(OperatorWarningCode.STORAGE_DISK_TIER_UNAVAILABLE);
        assertThat(raised.getFirst().message()).contains("streams run in memory only: no WAL, no segments on disk; "
                                                         + "a restart loses records that no other node holds")
                  .contains(NO_ID.message())
                  .doesNotContain("WAL keeps every record");
    }

    @ParameterizedTest
    @EnumSource(VolumeWrite.class)
    void volumeWrite_afterTheLockIsReleased_isRefusedAndChangesNoFile(VolumeWrite write) {
        var lock = lock();
        var streams = streamsFor(write, lock);

        lock.release();
        var before = streamPaths();

        write.call.apply(streams)
                  .onSuccess(_ -> fail(write + " ran on a volume that was given up"))
                  .onFailure(cause -> assertThat(cause).isInstanceOf(WriterGate.Closed.class));
        assertThat(streamPaths()).isEqualTo(before);
    }

    @ParameterizedTest
    @EnumSource(VolumeWrite.class)
    void volumeWrite_whileTheLockIsHeld_writesAFile(VolumeWrite write) {
        var lock = lock();
        var streams = streamsFor(write, lock);
        var before = streamPaths();

        write.call.apply(streams).onFailure(cause -> fail(write + " failed: " + cause.message()));
        assertThat(streamPaths()).isNotEqualTo(before);
        lock.release();
    }

    /// The marker of the abandoned-data report is the stream write that no storage setup makes. A report with another gate than
    /// the lock's writes it after the release.
    @Test
    void abandonedDataReport_afterTheLockIsReleased_writesNoMarker() throws Exception {
        var lock = lock();

        writeDataOfAnotherNode();
        lock.release();
        var warning = reportAbandonedData(lock);

        assertThat(volume().resolve(AbandonedStreamData.MARKER)).doesNotExist();
        assertThat(warning.message()).contains("Storage is closed to writers");
    }

    @Test
    void abandonedDataReport_whileTheLockIsHeld_writesItsMarker() throws Exception {
        var lock = lock();

        writeDataOfAnotherNode();
        reportAbandonedData(lock);

        assertThat(volume().resolve(AbandonedStreamData.MARKER)).hasContent(NODE);
        lock.release();
    }

    private void writeDataOfAnotherNode() throws IOException {
        Files.writeString(Files.createDirectories(volume().resolve("node-old")).resolve("a.blk"), "a block");
    }

    /// The report as the boot of a node makes it, with the gate the node picks for it.
    private OperatorWarning reportAbandonedData(StorageIdentityLock lock) throws ReflectiveOperationException {
        var raised = new CopyOnWriteArrayList<OperatorWarning>();
        var report = AetherNode.class.getDeclaredMethod("reportAbandonedStreamData",
                                                        OperatorWarningSink.class,
                                                        AetherNodeConfig.class,
                                                        Outcome.class);

        report.setAccessible(true);
        report.invoke(null,
                      OperatorWarningSink.handingOffTo(raised::add),
                      config(explicitWal()),
                      Outcome.Identified.identified(lock));
        awaitOne(raised);
        assertThat(raised.getFirst().code()).isEqualTo(OperatorWarningCode.STREAM_DATA_ABANDONED);

        return raised.getFirst();
    }

    private StorageSetup streamsFor(VolumeWrite write, StorageIdentityLock lock) {
        var identified = Outcome.Identified.identified(lock);

        return write.encrypted
               ? streams(encrypted(config(explicitWal())), Option.some(keyring()), identified)
               : streams(config(explicitWal()), Option.none(), identified);
    }

    private List<Path> streamPaths() {
        return Stream.of(volume().resolve(NODE), walRoot())
                     .flatMap(root -> FileOps.walk(root).unwrap().stream())
                     .sorted()
                     .toList();
    }

    private void assertNoStreamFile(StorageSetup streams) {
        assertThat(volume()).doesNotExist();
        assertThat(sentinel()).doesNotExist();
        assertThat(streams.instance().logRoot().isPresent()).as("WAL").isFalse();
        assertThat(streams.instance().tierInfo()).as("tiers").noneMatch(tier -> tier.level() == TierLevel.LOCAL_DISK);
    }

    /// Everything a running node does that writes: a block, a referenced block, the periodic and the forced snapshot.
    private static void useTheStorage(StorageSetup streams) {
        streams.instance().put("a block".getBytes()).await().unwrap();
        streams.instance().putRef("streams/orders/0", "a sealed segment".getBytes()).await().unwrap();
        streams.snapshotManager().maybeSnapshot();
        streams.snapshotManager().forceSnapshot();
    }

    private StorageSetup streams(AetherNodeConfig config, Option<EncryptionKeyring> keyring, Outcome storageIdentity) {
        setups.putAll(StorageAssembly.createStorageSetups(new StorageAssembly.CreateStorageSetupsInputs(config,
                                                                                                        keyring,
                                                                                                        Option.none(),
                                                                                                        storageIdentity))
                                     .unwrap());

        return setups.get(StorageFactory.STREAMS_NAME);
    }

    private Outcome withId() {
        return Outcome.Identified.identified(lock());
    }

    private StorageIdentityLock lock() {
        return StorageIdentityLock.acquire(volume(), NODE).unwrap();
    }

    private static Outcome withoutId() {
        return Outcome.WithoutId.withoutId(NO_ID);
    }

    private Path volume() {
        return tempDir.resolve("data").resolve("stream-segments");
    }

    private Path walRoot() {
        return tempDir.resolve("wal");
    }

    private Path sentinel() {
        return StorageFactory.sentinelFor(volume().resolve(NODE).resolve("snapshots")).unwrap();
    }

    private Map<String, StorageConfig> explicitWal() {
        return Map.of("streams", storageAt(tempDir.resolve("unused"), walRoot().toString()));
    }

    private static StorageConfig storageAt(Path root, String walPath) {
        var defaults = StorageConfig.storageConfig();

        return StorageConfig.storageConfig(defaults.memoryMaxBytes(),
                                           defaults.diskMaxBytes(),
                                           root.resolve("storage").toString(),
                                           root.resolve("metadata-snapshots").toString(),
                                           defaults.snapshotMutationThreshold(),
                                           defaults.snapshotMaxInterval(),
                                           defaults.snapshotRetentionCount(),
                                           walPath,
                                           false);
    }

    private AetherNodeConfig config(Map<String, StorageConfig> streamsSection) {
        var self = NodeId.nodeId(NODE).unwrap();
        var selfInfo = NodeInfo.nodeInfo(self, nodeAddress("localhost", ClusterTestPorts.freeClusterPort()).unwrap());
        var storage = new HashMap<>(streamsSection);

        storage.put("artifacts", storageAt(tempDir.resolve("data"), StorageConfig.storageConfig().walPath()));

        return AetherNodeConfig.builder()
                               .self(self)
                               .coreNodes(List.of(selfInfo))
                               .managementPort(AetherNodeConfig.MANAGEMENT_DISABLED)
                               .sliceConfig(SliceConfig.sliceConfig())
                               .artifactRepo(DHTConfig.FULL)
                               .coreMax(1)
                               .appHttp(AppHttpConfig.appHttpConfig())
                               .tls(Option.none())
                               .quicTls(TlsConfig.selfSignedMutual())
                               .certificateProvider(Option.none())
                               .configProvider(Option.none())
                               .environment(Option.none())
                               .managementHttpProtocol(HttpProtocol.H1)
                               .storageConfig(storage)
                               .build();
    }

    private static AetherNodeConfig encrypted(AetherNodeConfig config) {
        return config.withStorageEncryption(Option.some(StorageEncryptionConfig.storageEncryptionConfig(Map.of(), "k1", true)));
    }

    private static EncryptionKeyring keyring() {
        return EncryptionKeyring.encryptionKeyring(Map.of("k1", BlockEncryptor.aesGcm(new byte[32], "k1").unwrap()), "k1").unwrap();
    }

    private static void awaitOne(List<OperatorWarning> raised) {
        PollUntil.pollUntil(raised::size, count -> count > 0, Duration.ofSeconds(5)).assertMet("an operator warning");
    }
}
