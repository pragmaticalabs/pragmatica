// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.stream;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Collection;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.pragmatica.aether.slice.ConsistencyMode;
import org.pragmatica.aether.slice.RetentionPolicy;
import org.pragmatica.aether.slice.StreamCompression;
import org.pragmatica.aether.slice.StreamConfig;
import org.pragmatica.aether.stream.replication.ReplicaSetController.Role;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.utils.Causes;
import org.pragmatica.storage.AppendLog;
import org.pragmatica.storage.StorageInstance;
import org.pragmatica.storage.WriterGate;
import org.pragmatica.testing.PollUntil;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.fail;

/// A partition log holds a permit of the volume's gate from its open until its close has returned, on every path by which the
/// stream manager stops holding a log. The races are driven from inside the log open, on one thread: what the hook does is
/// what the other thread would have done in that window.
@Timeout(120)
class StreamWalPermitTest {
    private static final String STREAM = "orders";
    private static final StreamConfig CONFIG = config(1);
    private static final StreamConfig TWO_PARTITIONS = config(2);

    @TempDir
    Path dir;

    private final AtomicBoolean released = new AtomicBoolean();
    private final AtomicInteger opened = new AtomicInteger();
    private final AtomicReference<Runnable> insideNextOpen = new AtomicReference<>(StreamWalPermitTest::nothing);
    private volatile Role role = Role.OWNER;
    private Option<String> refusedLog = Option.none();
    private WriterGate gate;
    private StorageInstance storage;
    private StreamPartitionManager manager;

    /// Every path by which the manager stops holding a log, and how many logs it opens.
    enum ClosePath {
        FAILED_SIBLING_OPEN(1, StreamWalPermitTest::failTheOpenOfASibling),
        FAILED_RECOVERY_AT_CREATE(1, StreamWalPermitTest::failRecoveryAtCreate),
        FAILED_RECOVERY_AT_MATERIALIZE(1, StreamWalPermitTest::failRecoveryAtMaterialize),
        LOST_INSTALL(2, StreamWalPermitTest::loseTheInstall),
        LOST_ENTRY_RACE(2, StreamWalPermitTest::loseTheEntryRace),
        ROLE_LOSS(1, StreamWalPermitTest::loseTheRole),
        DESTROY_DURING_STOP(1, StreamWalPermitTest::destroyDuringStop);

        private final int opens;
        private final Consumer<StreamWalPermitTest> drive;

        ClosePath(int opens, Consumer<StreamWalPermitTest> drive) {
            this.opens = opens;
            this.drive = drive;
        }
    }

    @BeforeEach
    void start() {
        gate = WriterGate.writerGate(this::markReleased);
        storage = GatedTestStorage.gatedStorage(dir, gate);
        manager = StreamPartitionManager.streamPartitionManagerOverLogs(Long.MAX_VALUE,
                                                                        Option.some(this::openLog),
                                                                        LastSealedOffsetSource.none());
        manager.placementRoleSupplier((_, _) -> role);
    }

    @AfterEach
    void stop() {
        manager.close();
        gate.close();
    }

    /// The manager's own stop closes the logs it still holds (a race winner), so a permit left after it is one that a path lost.
    @ParameterizedTest
    @EnumSource(ClosePath.class)
    void closePath_givesThePermitBack(ClosePath path) {
        path.drive.accept(this);

        assertThat(opened).as("logs opened on the way").hasValue(path.opens);
        manager.close();
        assertThat(permitsOut()).isZero();
        gate.close();
        assertThat(released).isTrue();
    }

    @Test
    void destroy_whileItsLogCloseIsBlocked_keepsTheVolumeUntilTheCloseReturns() throws Exception {
        createWithOneEvent();
        var blocked = GatedWalFsync.inject(GatedWalFsync.walOf(manager, STREAM, 0));
        var destroy = Thread.ofVirtual().start(() -> manager.destroyStream(STREAM));

        assertThat(blocked.forceEntered.await(30, TimeUnit.SECONDS)).isTrue();
        manager.close();
        gate.close();
        assertThat(permitsOut()).as("the log is still open").isEqualTo(1);
        assertThat(released).as("the log is still open").isFalse();

        blocked.forceProceed.countDown();
        assertThat(destroy.join(Duration.ofSeconds(30))).isTrue();
        assertReleasedSoon();
    }

    /// The destroy found nothing to close and the manager no longer knows the entry, so only the gate can close this log.
    @Test
    void install_intoAnEntryTheDestroyHasClosed_isClosedByTheGate() {
        createHoldingNothing();
        insideNextOpen.set(this::destroy);
        materialize();
        manager.close();
        assertThat(permitsOut()).as("nobody has closed the installed log").isEqualTo(1);

        gate.close();
        assertReleasedSoon();
        assertThat(permitsOut()).isZero();
    }

    /// One partition's log is open when the log of the other cannot be opened.
    private void failTheOpenOfASibling() {
        refusedLog = Option.some(StreamPartitionManager.StreamEntry.logName(TWO_PARTITIONS, 1));
        manager.createStream(TWO_PARTITIONS).onSuccess(_ -> fail("a stream was created without one of its logs"));
    }

    private void failRecoveryAtCreate() {
        writeLogWithoutItsHead();
        manager.createStream(CONFIG).onSuccess(_ -> fail("a log without its head was recovered"));
    }

    private void failRecoveryAtMaterialize() {
        writeLogWithoutItsHead();
        createHoldingNothing();
        manager.materializePartition(STREAM, 0).onSuccess(_ -> fail("a log without its head was recovered"));
    }

    private void loseTheInstall() {
        createHoldingNothing();
        insideNextOpen.set(this::materialize);
        materialize();
    }

    /// The loser answers as for any duplicate create, so its answer is not looked at.
    private void loseTheEntryRace() {
        insideNextOpen.set(this::create);
        manager.createStream(CONFIG);
    }

    private void loseTheRole() {
        createWithOneEvent();
        manager.replicaCatchupSource((_, _) -> new StreamPartitionManager.ReplicaCatchupSource.CatchupView(Integer.MAX_VALUE, true));
        manager.clusterSizeSupplier(() -> 3);
        manager.ownerReleaseGuard((_, _) -> true);
        role = Role.NONE;
        for (var tick = 0; tick <= StreamPartitionManager.RELEASE_DEBOUNCE_TICKS; tick++) {
            manager.reconcileReshuffle();
        }
        assertThat(manager.partitionBuffer(STREAM, 0).isPresent()).as("the partition is held after the role loss").isFalse();
    }

    /// The destroy takes the entry after the stop has begun and before the stop closes the entries it finds.
    private void destroyDuringStop() {
        createWithOneEvent();
        manager.afterCloseDrainProbe(this::destroy);
        manager.close();
        manager.afterCloseDrainProbe(StreamWalPermitTest::nothing);
    }

    private void create() {
        manager.createStream(CONFIG).onFailure(cause -> fail(cause.message()));
    }

    private void createHoldingNothing() {
        role = Role.NONE;
        create();
        role = Role.OWNER;
        assertThat(opened).as("a partition without a role opens no log").hasValue(0);
    }

    private void createWithOneEvent() {
        create();
        manager.publishLocal(STREAM, 0, payload(), 1000L).onFailure(cause -> fail(cause.message()));
    }

    private void materialize() {
        manager.materializePartition(STREAM, 0).onFailure(cause -> fail(cause.message()));
    }

    private void destroy() {
        manager.destroyStream(STREAM).onFailure(cause -> fail(cause.message()));
    }

    /// The first record is offset 5 and nothing below it was sealed, so the recovery refuses the log after opening it.
    private void writeLogWithoutItsHead() {
        var log = storage.openLog(StreamPartitionManager.StreamEntry.logName(CONFIG, 0)).unwrap();

        log.append(5L, payload(), 1000L).await().onFailure(cause -> fail(cause.message()));
        log.close();
    }

    private Result<AppendLog> openLog(String name, long processPromise) {
        insideNextOpen.getAndSet(StreamWalPermitTest::nothing).run();

        return refusedLog.filter(name::equals)
                         .fold(() -> storage.openLog(name, processPromise).onSuccess(_ -> opened.incrementAndGet()),
                               refused -> Causes.cause("no log at " + refused).result());
    }

    private static StreamConfig config(int partitions) {
        return StreamConfig.streamConfig(STREAM,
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

    private void assertReleasedSoon() {
        var report = PollUntil.pollUntil(released::get, settled -> settled, Duration.ofSeconds(30));

        assertThat(report.met()).as(report.describe("the volume is released")).isTrue();
    }

    /// The gate shows only whether it settled, and closing it closes a leaked log, which would hide the leak.
    private int permitsOut() {
        try {
            var permits = WriterGate.class.getDeclaredField("permits");

            permits.setAccessible(true);
            return ((Collection<?>) permits.get(gate)).size();
        } catch (ReflectiveOperationException e) {
            throw new AssertionError(e);
        }
    }

    private Unit markReleased() {
        released.set(true);

        return Unit.unit();
    }

    private static byte[] payload() {
        return "event".getBytes(StandardCharsets.UTF_8);
    }

    private static void nothing() {}
}
