package org.pragmatica.storage;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.fail;
import static org.pragmatica.lang.Option.some;

/// The gate gives a volume up only after the last write to it has ended. A log holds a permit from before its file is opened
/// until its close has returned, on every path; each test takes the real mount claim and asks whether another node could
/// have it.
@Timeout(60)
class WriterGateTest {
    private static final String LOG = "orders/0";
    private static final String OTHER_LOG = "orders/1";
    private static final long ABOVE_EVERY_RECORD = 1_000L;

    @TempDir
    Path dir;

    private final AtomicInteger releases = new AtomicInteger();
    private WriterGate gate;

    @BeforeEach
    void takeTheVolume() {
        var claim = MountClaim.claim(volume(), "node-a").unwrap();

        gate = WriterGate.writerGate(() -> countedRelease(claim));
    }

    @Test
    void close_whileAWriterHoldsAPermit_keepsTheClaimUntilThePermitIsBack() {
        var permit = gate.permit("snapshot").unwrap();

        gate.close();
        assertHeld("a writer is still running");
        permit.giveBack();
        assertReleasedOnce();
    }

    @Test
    void close_withNoPermitOut_releasesAtOnce_andOnlyOnce() {
        gate.close();
        gate.close();

        assertReleasedOnce();
    }

    @Test
    void permit_afterClose_isRefusedWithTheTypedCause() {
        gate.close();

        assertRefused(gate.permit("snapshot"));
    }

    @Test
    void openLog_afterClose_isRefusedAndLeavesTheVolumeUnchanged() {
        var storage = storage(AppendLog.TornTailSink.logOnly());

        gate.close();
        assertRefused(storage.openLog(LOG));
        assertThat(logs()).as("a refused open creates neither the log nor its directory").doesNotExist();
    }

    /// The open is stopped inside recovery, after its permit was taken and before the log exists.
    @Test
    void openLog_whenTheGateClosesDuringTheOpen_isRefusedAndTheLogIsClosed() throws Exception {
        writeTornLog();
        var entered = new CountDownLatch(1);
        var resume = new CountDownLatch(1);
        var opened = new AtomicReference<Result<AppendLog>>();
        var storage = storage(_ -> pause(entered, resume));
        var opener = Thread.ofPlatform().daemon().start(() -> opened.set(storage.openLog(LOG)));

        assertThat(entered.await(20, TimeUnit.SECONDS)).as("control: the open reached recovery").isTrue();
        gate.close();
        assertHeld("the open is still running");
        resume.countDown();
        opener.join();

        assertRefused(opened.get());
        assertReleasedOnce();
    }

    @Test
    void openLog_thatFails_returnsThePermit() {
        writeLog();

        assertThat(storage(AppendLog.TornTailSink.logOnly()).openLog(LOG, ABOVE_EVERY_RECORD).isFailure()).isTrue();
        gate.close();
        assertReleasedOnce();
    }

    @Test
    void openLog_thatThrows_returnsThePermit() {
        writeTornLog();

        assertThat(storage(WriterGateTest::throwingSink).openLog(LOG).isFailure()).isTrue();
        gate.close();
        assertReleasedOnce();
    }

    /// `Result.lift` does not turn a `VirtualMachineError` into a failure: it passes through, and the permit still comes back.
    @Test
    void openLog_thatThrowsAFatalError_returnsThePermit_andTheErrorPropagates() {
        writeTornLog();

        assertThatThrownBy(() -> storage(WriterGateTest::fatalSink).openLog(LOG)).isInstanceOf(InternalError.class);
        gate.close();
        assertReleasedOnce();
    }

    @Test
    @EnabledOnOs(OS.LINUX)
    void openLog_thatThrowsAFatalError_closesItsChannel() {
        writeTornLog();

        assertThatThrownBy(() -> storage(WriterGateTest::fatalSink).openLog(LOG)).isInstanceOf(InternalError.class);
        assertThat(descriptorsOfTheLog()).isZero();
    }

    /// A descriptor left behind by a failed open is one no close will ever reach.
    @Test
    @EnabledOnOs(OS.LINUX)
    void openLog_thatFails_closesItsChannel() {
        writeLog();
        var storage = storage(AppendLog.TornTailSink.logOnly());
        var log = storage.openLog(LOG).unwrap();

        assertThat(descriptorsOfTheLog()).as("control: an open log is seen").isEqualTo(1);
        log.close();
        assertThat(storage.openLog(LOG, ABOVE_EVERY_RECORD).isFailure()).isTrue();
        assertThat(descriptorsOfTheLog()).as("the failed open closed its channel").isZero();
    }

    @Test
    @EnabledOnOs(OS.LINUX)
    void openLog_thatThrows_closesItsChannel() {
        writeTornLog();

        assertThat(storage(WriterGateTest::throwingSink).openLog(LOG).isFailure()).isTrue();
        assertThat(descriptorsOfTheLog()).as("the throwing open closed its channel").isZero();
    }

    @Test
    void close_whileALogCloseIsBlocked_keepsTheClaimUntilThatCloseReturns() {
        var log = storage(AppendLog.TornTailSink.logOnly()).openLog(LOG).unwrap();
        var cut = HeldCut.heldCut(log);

        startBlockedClose(log);
        gate.close();
        assertHeld("the log's close has not returned");
        assertThat(gate.status().oldestWriter().or("nobody")).as("the hanging log is named by its path").isEqualTo(logFile().toString());
        cut.resume();
        assertReleasedOnce();
    }

    /// A double close is ordinary: the owner of a log and the gate both close it. The second return must not stand in for the
    /// permit of the log that is still open.
    @Test
    void close_afterOneLogWasClosedTwice_stillWaitsForTheOtherLog() {
        var storage = storage(AppendLog.TornTailSink.logOnly());
        var closedTwice = storage.openLog(LOG).unwrap();
        var stillOpen = storage.openLog(OTHER_LOG).unwrap();
        var cut = HeldCut.heldCut(stillOpen);

        closedTwice.close();
        closedTwice.close();
        startBlockedClose(stillOpen);
        gate.close();
        assertHeld("the other log is still open");
        cut.resume();
        assertReleasedOnce();
    }

    @Test
    void close_closesTheLogsNobodyClosed() {
        var storage = storage(AppendLog.TornTailSink.logOnly());
        var first = storage.openLog(LOG).unwrap();
        var second = storage.openLog(OTHER_LOG).unwrap();

        gate.close();
        assertReleasedOnce();
        assertClosed(first);
        assertClosed(second);
        first.close();
        assertThat(releases).as("a close after the release releases nothing again").hasValue(1);
    }

    @Test
    void close_oneBlockedLog_doesNotDelayTheOthers() {
        var storage = storage(AppendLog.TornTailSink.logOnly());
        var blocked = storage.openLog(LOG).unwrap();
        var other = storage.openLog(OTHER_LOG).unwrap();
        var cut = HeldCut.heldCut(blocked);

        gate.close();
        awaitTrue("the other log is closed while the first one's close blocks", () -> isClosed(other));
        assertHeld("the first log is still open");
        cut.resume();
        assertReleasedOnce();
    }

    /// A log whose close waits, because a cut holds the log's locks until [#resume].
    private record HeldCut(CountDownLatch release) {
        static HeldCut heldCut(AppendLog log) {
            var entered = new CountDownLatch(1);
            var release = new CountDownLatch(1);

            log.cutWindowProbe(() -> pausedCut(entered, release));
            Thread.ofPlatform().daemon().start(() -> log.truncateSuffix(ABOVE_EVERY_RECORD));
            awaitTrue("control: the cut holds the log's locks", () -> entered.getCount() == 0);

            return new HeldCut(release);
        }

        private static Result<Unit> pausedCut(CountDownLatch entered, CountDownLatch release) {
            pause(entered, release);

            return Result.unitResult();
        }

        void resume() {
            release.countDown();
        }
    }

    private static void startBlockedClose(AppendLog log) {
        var closer = Thread.ofPlatform().daemon().start(log::close);

        awaitTrue("control: the close waits for the cut", () -> closer.getState() == Thread.State.BLOCKED);
    }

    private static void pause(CountDownLatch entered, CountDownLatch resume) {
        entered.countDown();
        try {
            resume.await();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static void throwingSink(AppendLog.TornTail tail) {
        throw new IllegalStateException("injected: the sink throws for " + tail.file());
    }

    private static void fatalSink(AppendLog.TornTail tail) {
        throw new InternalError("injected: a fatal error for " + tail.file());
    }

    private Unit countedRelease(MountClaim claim) {
        claim.release();
        releases.incrementAndGet();

        return Unit.unit();
    }

    private void assertHeld(String why) {
        var second = MountClaim.claim(volume(), "node-b");

        boolean held = second.fold(cause -> cause instanceof MountClaim.Held, _ -> false);

        second.onSuccess(MountClaim::release);
        assertThat(held).as("held: %s", why).isTrue();
    }

    private void assertReleasedOnce() {
        awaitTrue("the gate settles", () -> releases.get() > 0);
        assertThat(releases).hasValue(1);
        MountClaim.claim(volume(), "node-b")
                  .onFailure(cause -> fail(cause.message()))
                  .onSuccess(MountClaim::release);
    }

    private static void assertRefused(Result<?> result) {
        boolean refused = result.fold(cause -> cause instanceof WriterGate.Closed, _ -> false);

        assertThat(refused).as("refused by the closed gate: %s", result).isTrue();
    }

    private static void assertClosed(AppendLog log) {
        assertThat(isClosed(log)).isTrue();
    }

    private static boolean isClosed(AppendLog log) {
        return log.write(0, new byte[]{1}, 1L).fold(cause -> cause == AppendLog.WalError.General.WAL_CLOSED, _ -> false);
    }

    private static void awaitTrue(String what, BooleanSupplier condition) {
        var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);

        while (!condition.getAsBoolean() && System.nanoTime() < deadline) {
            Thread.onSpinWait();
        }

        assertThat(condition.getAsBoolean()).as(what).isTrue();
    }

    private StorageInstance storage(AppendLog.TornTailSink sink) {
        return StorageInstance.storageInstance("streams",
                                               List.of(MemoryTier.memoryTier(1 << 20)),
                                               MetadataStore.inMemoryMetadataStore("streams"),
                                               WritePolicy.WRITE_THROUGH,
                                               some(logs()),
                                               sink,
                                               _ -> {},
                                               1 << 20,
                                               AnchorRetention.DEFAULT,
                                               gate);
    }

    private void writeLog() {
        var log = AppendLog.open(logFile()).unwrap();

        log.append(0, new byte[]{1}, 1L).await().onFailure(cause -> fail(cause.message()));
        log.close();
    }

    private void writeTornLog() {
        writeLog();
        try {
            Files.write(logFile(), new byte[]{1, 2, 3}, StandardOpenOption.APPEND);
        } catch (IOException e) {
            fail("could not tear the log", e);
        }
    }

    private long descriptorsOfTheLog() {
        try (var descriptors = Files.list(Path.of("/proc/self/fd"))) {
            var file = logFile().toRealPath();

            return descriptors.filter(descriptor -> pointsAt(descriptor, file)).count();
        } catch (IOException e) {
            return fail("could not list the open descriptors", e);
        }
    }

    /// The listing's own descriptor is gone by the time its link is read; that one is not the log.
    private static boolean pointsAt(Path descriptor, Path file) {
        try {
            return Files.readSymbolicLink(descriptor).equals(file);
        } catch (IOException e) {
            return false;
        }
    }

    private Path volume() {
        return dir.resolve("volume");
    }

    private Path logs() {
        return dir.resolve("logs");
    }

    private Path logFile() {
        return logs().resolve("orders").resolve("0.wal");
    }
}
