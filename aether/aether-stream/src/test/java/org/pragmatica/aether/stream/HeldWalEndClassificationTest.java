package org.pragmatica.aether.stream;

import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.channels.FileChannel;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Stream;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.pragmatica.aether.slice.ConsistencyMode;
import org.pragmatica.aether.slice.RetentionPolicy;
import org.pragmatica.aether.slice.StreamCompression;
import org.pragmatica.aether.slice.StreamConfig;
import org.pragmatica.aether.slice.kvstore.AetherKey.StreamConfigKey;
import org.pragmatica.aether.slice.kvstore.AetherValue.StreamConfigValue;
import org.pragmatica.aether.stream.replication.ReplicaSetController.Role;
import org.pragmatica.cluster.state.kvstore.KVCommand;
import org.pragmatica.cluster.state.kvstore.KVStoreNotification.ValuePut;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Result;
import org.pragmatica.storage.AppendLog;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.fail;
import static org.pragmatica.aether.stream.StreamPartitionManager.streamPartitionManager;

/// Ruling C-A2-5 (table `a2-invariant-table.md` section 6), manager rows: the end of a WAL answer is decided by what THIS PROCESS
/// has promised for that file, whichever reader meets it. Every case goes through the production entry points of the manager: the
/// held catch-up read, the held watermark, the materialize, the ring install and the role-loss release. `held[0]` holds the WAL
/// of a previous run (offsets 0..N-1, payload `event-i`); the manager has not materialized it.
class HeldWalEndClassificationTest {
    private static final int FRAME_HEADER_BYTES = 4 + 8 + 8 + 4;
    private static final int PAGE = 64;
    private static final String HELD = "held";

    @TempDir
    Path walDir;

    private final ConcurrentHashMap<String, Role> roles = new ConcurrentHashMap<>();
    private StreamPartitionManager manager;

    @AfterEach
    void stop() {
        if (manager != null) {
            manager.close();
        }
    }

    /// F1b: five records published as 4; frame 4's header is then torn. After the 10 s cache expires the watermark is recomputed from
    /// the disk: the WAL cannot vouch for the 4 this process named, so there is no watermark (not local), never a lowered head of 3.
    /// The torn-header shape of the table's F1b row; the author's TTL test (`ReplicaWalCatchupTest`) is the damaged-payload shape of the same row.
    @Test
    void heldWatermark_afterTheCacheExpires_tornHeaderAtThePublishedFrame_isNone() throws Exception {
        startWithEvents(5);
        assertThat(manager.heldNotMaterializedWatermark(HELD, 0)).as("published").isEqualTo(Option.some(4L));
        truncateTo(frameStart(Files.readAllBytes(walFile()), 4) + 10);
        manager.durableClockNanos(() -> System.nanoTime() + 11_000_000_000L);

        assertThat(manager.heldNotMaterializedWatermark(HELD, 0)).as("recomputed from the torn disk").isEqualTo(Option.none());
    }

    /// F1 through the manager: the same torn header, a held catch-up read. The records 0..3 are below the published 4: LogDamaged.
    @Test
    void readHeldDurable_tornHeaderAtThePublishedFrame_failsLogDamaged() throws Exception {
        startWithEvents(5);
        assertThat(manager.heldNotMaterializedWatermark(HELD, 0)).as("published").isEqualTo(Option.some(4L));
        truncateTo(frameStart(Files.readAllBytes(walFile()), 4) + 10);

        assertLogDamaged(heldRead());
    }

    /// G1: 4 published, frame 4 damaged, then the partition is materialized. The open must not cut below the promise: the
    /// materialize fails LogDamaged and the file keeps its bytes. Today the open cuts the WAL to 3 and the ring starts at 3.
    @Test
    void materialize_overADamagedFrameBelowAPublishedHead_failsLogDamaged_andCutsNothing() throws Exception {
        startWithEvents(5);
        assertThat(manager.heldNotMaterializedWatermark(HELD, 0)).as("published").isEqualTo(Option.some(4L));
        damageFrame(4);
        var before = Files.size(walFile());
        var materialized = manager.materializePartition(HELD, 0);

        assertThat(materialized.isFailure()).as("materialize=%s", materialized).isTrue();
        materialized.onFailure(cause -> assertThat(cause.message()).contains("cannot be read past byte"));
        assertThat(Files.size(walFile())).as("the file is not cut to the valid prefix").isEqualTo(before);
    }

    /// T-R1b: 9 published, the ring installed and released with no cut, then frame 7 of 0..9 is damaged. The release keeps the
    /// process's promise (the closed log's synced head, 9): LogDamaged. Today the install drops the bound and 0..6 is served as the end.
    @Test
    void readHeldDurable_publishedThenInstalledAndReleasedWithNoCut_damageAtFrame7_failsLogDamaged() throws Exception {
        startWithEvents(10);
        assertThat(manager.heldNotMaterializedWatermark(HELD, 0)).as("published").isEqualTo(Option.some(9L));
        installThenRelease();
        damageFrame(7);

        assertLogDamaged(heldRead());
    }

    /// G2: a replica that was acknowledged records 0..9 through its own ring (never published a held watermark), released, then frame 7
    /// is damaged. The records are this process's own: LogDamaged. Today nothing remembers them after the release.
    @Test
    void readHeldDurable_ownAppendsThenReleased_damageAtFrame7_failsLogDamaged() throws Exception {
        start();
        manager.materializePartition(HELD, 0).onFailure(cause -> fail(cause.message()));
        for (var i = 0; i < 10; i++) {
            manager.appendRecovered(HELD, 0, i, payload(i), 1000L + i).onFailure(cause -> fail(cause.message()));
        }
        manager.syncReplicated(HELD, 0).await();
        release();
        damageFrame(7);

        assertLogDamaged(heldRead());
    }

    /// F3 / T-R1: 9 published, the ring installed, cut back to 5 (a divergent tail), released: the promise is the 5 the closed log kept
    /// (SET at release, not the 9 published before the install). The WAL ends after frame 5 and is served through 5.
    /// A guard for the fix: it passes today because the install drops the bound; it goes red under a release that keeps the 9 (max).
    @Test
    void readHeldDurable_publishedInstalledCutAndReleased_servesThroughTheCut() throws Exception {
        startWithEvents(10);
        assertThat(manager.heldNotMaterializedWatermark(HELD, 0)).as("published").isEqualTo(Option.some(9L));
        manager.materializePartition(HELD, 0).onFailure(cause -> fail(cause.message()));
        manager.appendRecovered(HELD, 0, 6, "owner-different".getBytes(), 1006L);
        assertThat(manager.quarantinedAt(HELD, 0).or(-1L)).as("quarantined at the divergent record").isEqualTo(6L);
        var cut = manager.repairDivergence(HELD, 0, _ -> true).unwrap().unwrap();

        assertThat(cut.keptThrough()).isEqualTo(5L);
        release();

        var read = heldRead();

        assertThat(read.isSuccess()).as("read=%s", read).isTrue();
        assertThat(read.unwrap().stream().map(OffHeapRingBuffer.RawEvent::offset).toList()).containsExactly(0L, 1L, 2L, 3L, 4L, 5L);
    }

    private void startWithEvents(int count) {
        var previous = streamPartitionManager(Long.MAX_VALUE, Option.some(walDir), LastSealedOffsetSource.none());

        previous.createStream(config(HELD, 1)).onFailure(_ -> fail("previous run should create"));
        for (var i = 0; i < count; i++) {
            previous.publishLocal(HELD, 0, payload(i), 1000L + i).onFailure(cause -> fail(cause.message()));
        }
        previous.close();
        start();
    }

    private void start() {
        manager = StreamPartitionManager.streamPartitionManagerOverLogs(Long.MAX_VALUE,
                                                                        Option.some(AppendLog.Opener.directory(walDir)),
                                                                        (_, _) -> -1L);
        manager.placementRoleSupplier((stream, _) -> roles.getOrDefault(stream, Role.NONE));
        manager.onStreamConfigPut(configPut(config(HELD, 1)));
        roles.put(HELD, Role.REPLICA);
    }

    private void installThenRelease() {
        manager.materializePartition(HELD, 0).onFailure(cause -> fail(cause.message()));
        release();
    }

    /// Role loss: the debounce, then the release gates (both forced open), WAL kept; the role comes back so the partition is held again.
    private void release() {
        manager.replicaCatchupSource((_, _) -> new StreamPartitionManager.ReplicaCatchupSource.CatchupView(Integer.MAX_VALUE, true));
        manager.clusterSizeSupplier(() -> 3);
        manager.ownerReleaseGuard((_, _) -> true);
        roles.put(HELD, Role.NONE);
        for (var tick = 0; tick < 4; tick++) {
            manager.reconcileReshuffle();
        }
        assertThat(manager.partitionBuffer(HELD, 0).isPresent()).as("ring released, WAL kept").isFalse();
        roles.put(HELD, Role.REPLICA);
    }

    private Result<List<OffHeapRingBuffer.RawEvent>> heldRead() {
        return manager.readHeldDurable(HELD, 0, 0L, PAGE).or(() -> fail("held without a ring"));
    }

    private static void assertLogDamaged(Result<List<OffHeapRingBuffer.RawEvent>> read) {
        var causes = new ArrayList<Cause>();

        read.onSuccess(events -> fail("expected LogDamaged, served " + events.stream().map(OffHeapRingBuffer.RawEvent::offset).toList()))
            .onFailure(causes::add);
        assertThat(causes.getFirst()).isInstanceOf(AppendLog.WalError.LogDamaged.class);
    }

    private void damageFrame(int index) throws Exception {
        var bytes = Files.readAllBytes(walFile());

        bytes[frameStart(bytes, index) + FRAME_HEADER_BYTES + 1] ^= 0x5A;
        Files.write(walFile(), bytes);
    }

    private void truncateTo(long length) throws Exception {
        try (var channel = FileChannel.open(walFile(), StandardOpenOption.WRITE)) {
            channel.truncate(length);
        }
    }

    private static int frameStart(byte[] bytes, int index) {
        var position = 0;

        for (var i = 0; i < index; i++) {
            position += FRAME_HEADER_BYTES + ByteBuffer.wrap(bytes, position, 4).getInt();
        }
        return position;
    }

    private Path walFile() {
        try (Stream<Path> files = Files.walk(walDir)) {
            var wals = files.filter(file -> file.getFileName().toString().endsWith(".wal"))
                            .filter(file -> file.toString().contains(HELD))
                            .toList();

            assertThat(wals).as("one WAL of held").hasSize(1);

            return wals.getFirst();
        } catch (Exception e) {
            return fail(e);
        }
    }

    private static byte[] payload(int i) {
        return ("event-" + i).getBytes();
    }

    private static StreamConfig config(String name, int partitions) {
        return StreamConfig.streamConfig(name,
                                         partitions,
                                         RetentionPolicy.retentionPolicy(100, 64 * 1024L, 3_600_000L),
                                         "latest",
                                         1_048_576L,
                                         ConsistencyMode.EVENTUAL,
                                         1,
                                         1,
                                         StreamCompression.NONE,
                                         Option.none());
    }

    private static ValuePut<StreamConfigKey, StreamConfigValue> configPut(StreamConfig config) {
        return new ValuePut<>(new KVCommand.Put<>(StreamConfigKey.streamConfigKey(config.name()),
                                                  StreamConfigValue.streamConfigValue(config)),
                              Option.none());
    }
}
