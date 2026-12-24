package org.pragmatica.storage;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.io.FileOps;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.fail;
import static org.pragmatica.lang.Option.none;
import static org.pragmatica.lang.Option.some;
import static org.pragmatica.lang.io.TimeSpan.timeSpan;

/// Every operation that changes the volume outside an open log holds a permit of the writer gate: once the gate is closed the
/// operation is refused with the typed cause and the volume keeps every file, with its content and its modification time.
@Timeout(60)
class WriterGateOperationsTest {
    private static final byte[] STORED = {1, 2, 3};
    private static final byte[] NEW = {4, 5, 6, 7};
    private static final AnchorName ANCHOR = AnchorName.anchorName("orders").unwrap();
    private static final FileTime LONG_AGO = FileTime.fromMillis(1_000_000L);

    @TempDir
    Path dir;

    private final AtomicBoolean released = new AtomicBoolean();
    private WriterGate gate;
    private LocalDiskTier tier;
    private AppendLog closedLog;

    /// One row per operation. A row whose operation takes no permit succeeds here and changes the volume.
    enum Operation {
        SEGMENT_PUT(test -> test.tier.put(idOf(NEW), NEW).await()),
        SEGMENT_DELETE(test -> test.tier.delete(idOf(STORED)).await()),
        SEGMENT_TOUCH(test -> test.tier.touch(idOf(STORED)).await()),
        ANCHOR_PUT(test -> test.tier.putAnchor(ANCHOR, 2L, NEW).await()),
        ANCHOR_PRUNE(test -> test.tier.pruneAnchors(ANCHOR, 1L, 10).await()),
        TIER_OPEN(test -> test.tier.open()),
        ENCRYPTION_MARKER_WRITE(test -> test.armed(some("key-1")).commitMarker()),
        ENCRYPTION_MARKER_DELETE(test -> test.armed(some("key-1")).rollbackMarker()),
        SNAPSHOT_WRITE(test -> test.snapshots().snapshotNow()),
        WAL_OPEN(test -> test.storage().openLog("orders/1")),
        WAL_DELETE(test -> test.closedLog.deleteFiles());

        private final Function<WriterGateOperationsTest, Result<?>> call;

        Operation(Function<WriterGateOperationsTest, Result<?>> call) {
            this.call = call;
        }
    }

    @BeforeEach
    void fillTheVolume() throws IOException {
        gate = WriterGate.writerGate(this::markReleased);
        tier = LocalDiskTier.localDiskTier(blocks(), 1 << 20, gate).unwrap();
        tier.put(idOf(STORED), STORED).await().unwrap();
        tier.putAnchor(ANCHOR, 0L, STORED).await().unwrap();
        tier.putAnchor(ANCHOR, 1L, STORED).await().unwrap();
        Files.write(blocks().resolve("left.0.partial"), STORED);
        Files.createDirectories(markerDirectory());
        Files.writeString(marker(), "key-1");
        closedLog = storage().openLog("orders/0").unwrap();
        closedLog.append(0, STORED, 1L).await().unwrap();
        closedLog.close();
        for (var file : FileOps.walk(dir, FileOps::isRegularFile).unwrap()) {
            Files.setLastModifiedTime(file, LONG_AGO);
        }
    }

    @ParameterizedTest
    @EnumSource(Operation.class)
    void operation_afterTheGateClosed_isRefusedAndChangesNothing(Operation operation) {
        gate.close();
        var before = volume();

        operation.call.apply(this)
                      .onSuccess(_ -> fail(operation + " ran on a volume that was given up"))
                      .onFailure(cause -> assertThat(cause).isInstanceOf(WriterGate.Closed.class));
        assertThat(volume()).isEqualTo(before);
    }

    @ParameterizedTest
    @EnumSource(Operation.class)
    void operation_whileTheGateIsOpen_changesTheVolume_andGivesItsPermitBack(Operation operation) {
        var before = volume();
        var result = operation.call.apply(this);

        result.onFailure(cause -> fail(operation + " failed: " + cause.message()));
        assertThat(volume()).isNotEqualTo(before);
        result.onSuccess(WriterGateOperationsTest::closeIfLog);
        gate.close();
        assertThat(released).isTrue();
    }

    /// A snapshot that began before the gate closed is finished under its permit; the prune and the volume identity that follow it
    /// are changes of their own and find the gate closed.
    @Test
    void snapshotPrune_afterTheGateClosedDuringTheWrite_deletesNothing() throws IOException {
        Files.createDirectories(snapshotDirectory());
        Files.writeString(snapshotDirectory().resolve("snapshot-000001.dat"), "older");
        Files.writeString(snapshotDirectory().resolve("snapshot-000002.dat"), "old");
        var before = snapshotFiles();

        snapshotsClosingTheGate().snapshotNow().onFailure(cause -> fail(cause.message()));

        assertThat(snapshotFiles()).containsAllEntriesOf(before);
    }

    @Test
    void volumeIdentity_afterTheGateClosedDuringTheSnapshotWrite_isNotWritten() {
        snapshotsClosingTheGate().snapshotNow().onFailure(cause -> fail(cause.message()));

        assertThat(sentinel()).doesNotExist();
        assertThat(released).isTrue();
    }

    @Test
    void segmentPut_whileItsWriteIsRunning_keepsTheVolume() throws InterruptedException {
        var entered = new CountDownLatch(1);
        var resume = new CountDownLatch(1);
        var slow = LocalDiskTier.localDiskTier(blocks(),
                                               1 << 20,
                                               timeSpan(30).seconds(),
                                               none(),
                                               some((path, bytes) -> pausedWrite(entered, resume, path, bytes)),
                                               none(),
                                               _ -> Unit.unit(),
                                               AhseDiskGuard.unguarded(),
                                               gate)
                                .unwrap();
        var put = slow.put(idOf(NEW), NEW);

        assertThat(entered.await(30, TimeUnit.SECONDS)).isTrue();
        gate.close();
        assertThat(released).as("the write is still running").isFalse();
        resume.countDown();
        put.await().onFailure(cause -> fail(cause.message()));
        assertThat(released).isTrue();
    }

    private static Result<Unit> pausedWrite(CountDownLatch entered, CountDownLatch resume, Path path, byte[] bytes) {
        entered.countDown();

        return Result.lift(() -> resume.await(30, TimeUnit.SECONDS))
                     .flatMap(_ -> FileOps.writeBytesForced(path, bytes))
                     .mapToUnit();
    }

    private static void closeIfLog(Object result) {
        if (result instanceof AppendLog log) {
            log.close();
        }
    }

    private Unit markReleased() {
        released.set(true);

        return Unit.unit();
    }

    private static BlockId idOf(byte[] content) {
        return BlockId.blockId(content).unwrap();
    }

    private EncryptingStorageTier.ArmedLocalDisk armed(Option<String> pendingKeyId) {
        return new EncryptingStorageTier.ArmedLocalDisk(tier, tier, marker(), pendingKeyId);
    }

    private SnapshotManager snapshots() {
        return SnapshotManager.snapshotManager(MetadataStore.inMemoryMetadataStore("streams"),
                                               snapshotConfig(),
                                               DegradeReporter.degradeReporter("snapshot"),
                                               gate);
    }

    private SnapshotManager snapshotsClosingTheGate() {
        return new DefaultSnapshotManager(MetadataStore.inMemoryMetadataStore("streams"),
                                          snapshotConfig(),
                                          _ -> Result.success(gate.close()),
                                          gate);
    }

    private SnapshotConfig snapshotConfig() {
        return SnapshotConfig.snapshotConfig(snapshotDirectory(), 1000, 60_000, 1, "node-a")
                             .withVolumeSentinel(some(sentinel()));
    }

    private StorageInstance storage() {
        return StorageInstance.storageInstance("streams",
                                               List.of(tier),
                                               MetadataStore.inMemoryMetadataStore("streams"),
                                               WritePolicy.WRITE_THROUGH,
                                               some(dir.resolve("wal")),
                                               AppendLog.TornTailSink.logOnly(),
                                               _ -> {},
                                               1 << 20,
                                               AnchorRetention.DEFAULT,
                                               gate);
    }

    /// Every path under the test directory with its content (a directory: none) and, for a file, its modification time.
    private Map<Path, String> volume() {
        return contentOf(dir);
    }

    private Map<Path, String> snapshotFiles() {
        return contentOf(snapshotDirectory());
    }

    private static Map<Path, String> contentOf(Path directory) {
        var content = new TreeMap<Path, String>();

        FileOps.walk(directory, _ -> true)
               .unwrap()
               .forEach(path -> content.put(path, describe(path)));

        return content;
    }

    private static String describe(Path path) {
        try {
            return Files.isDirectory(path)
                   ? "directory"
                   : Files.getLastModifiedTime(path) + " " + Arrays.toString(Files.readAllBytes(path));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private Path blocks() {
        return dir.resolve("segments");
    }

    private Path markerDirectory() {
        return dir.resolve("encrypted");
    }

    private Path marker() {
        return markerDirectory().resolve(".encryption-enabled");
    }

    private Path snapshotDirectory() {
        return dir.resolve("snapshots");
    }

    private Path sentinel() {
        return dir.resolve("sentinel");
    }
}
