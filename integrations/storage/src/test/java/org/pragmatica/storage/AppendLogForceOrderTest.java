package org.pragmatica.storage;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Supplier;

import org.pragmatica.lang.Option;
import org.pragmatica.lang.Functions.Fn3;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.io.FileError;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.fail;


/// #4547: a power failure cannot be played, so the ORDER of forces is pinned through [AppendLog#forceSeam].
@Timeout(60)
class AppendLogForceOrderTest {
    private static final int RECORDS = 200;  // 200 frames of 64 KiB: past the 8 MiB compaction threshold
    private static final long SEALED = 99L;

    private final Fn3<Result<Unit>, AppendLog, Path, Supplier<Result<Unit>>> original = AppendLog.forceSeam;

    @TempDir
    Path dir;

    @AfterEach
    void restoreSeam() {
        AppendLog.forceSeam = original;
    }

    @Test
    void aCompaction_forcesTheDirectoryAfterTheRename_andBeforeAnAppendIsAcknowledged() {
        var wal = sealedLog();
        var events = new ArrayList<String>();
        var appended = new ArrayList<Promise<?>>();

        wal.swapWindowProbe(() -> recorded(events, "probe"));
        AppendLog.forceSeam = (_, target, force) -> {
            events.add("directory-force renamed=" + !Files.exists(dir.resolve("p.wal.compact"))
                      + " parent=" + target.equals(dir));
            var racer = new Thread(() -> appended.add(wal.append(RECORDS, payload(), RECORDS)));

            racer.start();
            awaitBlocked(racer);
            events.add("acknowledged=" + !appended.isEmpty());

            return force.get();
        };
        wal.truncate(SEALED).onFailure(cause -> fail(cause.message()));
        assertThat(events).containsExactly("probe",
                                           "directory-force renamed=true parent=true",
                                           "acknowledged=false",
                                           "probe",
                                           "probe");
        wal.close();
    }

    @Test
    void aFailedDirectoryForce_failStopsTheLog_refusesThePendingCommit_andKeepsTheAcknowledgedRecords() {
        var wal = sealedLog();
        var pending = wal.write(RECORDS, payload(), RECORDS).unwrap();
        var durable = wal.durableOffset();

        AppendLog.forceSeam = (_, target, _) -> new FileError.WriteFailed(target, "injected").result();
        wal.truncate(SEALED).onSuccess(_ -> fail("the compaction must fail"));
        assertThat(wal.failStopped()).isTrue();
        assertThat(wal.durableOffset()).isEqualTo(durable);
        wal.commit(pending).await().onSuccess(_ -> fail("a record in the unforced file must not be acknowledged"));
        wal.append(RECORDS + 1, payload(), 1L).await().onSuccess(_ -> fail("appends are refused"));
        wal.close();
        AppendLog.forceSeam = original;
        var reopened = AppendLog.open(dir.resolve("p.wal")).unwrap();

        assertThat(reopened.lastOffset()).as("every acknowledged record is still there")
                  .isGreaterThanOrEqualTo(RECORDS - 1L);
        assertThat(reopened.readRange(150L, 3, 0L, AppendLog.NO_HELD_BOUND).unwrap().records()).extracting(AppendLog.WalRecord::offset)
                  .containsExactly(150L, 151L, 152L);
        reopened.close();
    }

    @Test
    void aCompaction_advancesTheDurableOffsetWithTheSyncedSequence() {
        var wal = sealedLog();

        wal.write(RECORDS, payload(), RECORDS).unwrap();
        assertThat(wal.durableOffset()).as("control: written, not forced").isEqualTo(RECORDS - 1L);
        wal.truncate(SEALED).onFailure(cause -> fail(cause.message()));
        assertThat(wal.durableOffset()).isEqualTo(RECORDS);
        wal.close();
    }

    @Test
    void open_forcesTheFileThenItsDirectory_beforeAnyOffsetIsPublished() {
        var copy = logWithAnUnforcedRecord();
        var seen = new ArrayList<String>();

        AppendLog.forceSeam = (log, target, force) -> {
            seen.add((target.equals(copy)
                      ? "file"
                      : "directory") + " durable=" + log.durableOffset());

            return force.get();
        };
        var wal = AppendLog.open(copy).unwrap();

        assertThat(seen).containsExactly("file durable=-1", "directory durable=-1");
        assertThat(wal.durableOffset()).isEqualTo(1L);
        wal.close();
    }

    @Test
    void open_forcesTheFileOfAnExistingLog() {
        var copy = logWithAnUnforcedRecord();
        var opened = new ArrayList<AppendLog>();
        // close() forces the file too, so it runs after the recording: only what open itself forced counts
        var forced = FileForceRecording.forcedFilesDuring(() -> AppendLog.open(copy)
                                                                         .onSuccess(opened::add)
                                                                         .onFailure(c -> fail(c.message())));

        opened.forEach(AppendLog::close);
        assertThat(forced.stream().map(FileForceRecording.ForcedFile::path).toList()).contains(copy.toAbsolutePath());
    }

    @Test
    void newLog_whoseFirstOpenFailedItsForce_stillHasABornMarkerAfterTheRetry() {
        var path = dir.resolve("retry.wal");

        AppendLog.forceSeam = (_, target, force) -> target.equals(dir)
                                                    ? new FileError.WriteFailed(target, "injected").result()
                                                    : force.get();
        AppendLog.open(path).onSuccess(_ -> fail("the first open must fail"));
        AppendLog.forceSeam = (_, _, force) -> force.get();
        AppendLog.open(path).onSuccess(AppendLog::close).onFailure(c -> fail(c.message()));
        assertThat(AppendLog.readAckedMarker(path).map(AppendLog.AckedMark::offset)).isEqualTo(Option.some(-1L));
    }

    @Test
    void open_underABase_forcesEveryDirectoryUpToTheBase_andNoneAboveIt() {
        var base = dir.resolve("walbase");
        var forced = new ArrayList<Path>();
        var opener = AppendLog.Opener.directory(base);

        opener.open("orders/eu/0", AppendLog.NO_HELD_BOUND)
              .onSuccess(AppendLog::close)
              .onFailure(c -> fail(c.message()));
        AppendLog.forceSeam = (_, target, force) -> {
            forced.add(target);

            return force.get();
        };
        opener.open("orders/eu/0", AppendLog.NO_HELD_BOUND)
              .onSuccess(AppendLog::close)
              .onFailure(c -> fail(c.message()));
        assertThat(forced).containsExactly(base.resolve("orders/eu/0.wal"),
                                           base.resolve("orders/eu"),
                                           base.resolve("orders"),
                                           base);
    }

    @Test
    void openLog_ofAStorageInstance_forcesTheDirectoriesUpToItsLogRoot() {
        var root = dir.resolve("logs");
        var forced = new ArrayList<Path>();
        var storage = StorageInstance.storageInstance("streams",
                                                      List.of(MemoryTier.memoryTier(1 << 20)),
                                                      MetadataStore.inMemoryMetadataStore("streams"),
                                                      WritePolicy.WRITE_THROUGH,
                                                      Option.some(root));

        AppendLog.forceSeam = (_, target, force) -> {
            forced.add(target);

            return force.get();
        };
        storage.openLog("orders/0").onSuccess(AppendLog::close).onFailure(c -> fail(c.message()));
        assertThat(forced).containsExactly(root.resolve("orders/0.wal"), root.resolve("orders"), root);
    }

    @Test
    void open_whoseForceFails_handsOutNoLog() {
        var copy = logWithAnUnforcedRecord();

        for (var failing : List.of(copy, copy.getParent())) {
            AppendLog.forceSeam = (_, target, force) -> target.equals(failing)
                                                        ? new FileError.WriteFailed(target, "injected").result()
                                                        : force.get();
            AppendLog.open(copy).onSuccess(_ -> fail("opened although the force of " + failing + " failed"));
        }
    }

    /// The bytes a process that died between `write` and the force leaves in the page cache: record 1 was never forced.
    private Path logWithAnUnforcedRecord() {
        var source = dir.resolve("source.wal");
        var copy = dir.resolve("copy.wal");
        var wal = AppendLog.open(source).unwrap();

        wal.append(0L, new byte[16], 1L).await().onFailure(c -> fail(c.message()));
        wal.write(1L, new byte[16], 2L).unwrap();
        try {
            Files.copy(source, copy);
        } catch (IOException e) {
            fail(e);
        }

        wal.close();

        return copy;
    }

    private AppendLog sealedLog() {
        var wal = AppendLog.open(dir.resolve("p.wal")).unwrap();

        for (var i = 0; i < RECORDS; i++) {
            wal.append(i, payload(), i).await().onFailure(c -> fail(c.message()));
        }

        wal.markSealed(SEALED);

        return wal;
    }

    private static Result<Unit> recorded(List<String> events, String event) {
        events.add(event);

        return Result.unitResult();
    }

    private static void awaitBlocked(Thread thread) {
        while (thread.isAlive() && thread.getState() != Thread.State.BLOCKED) {
            Thread.onSpinWait();
        }
    }

    private static byte[] payload() {
        return new byte[64 * 1024];
    }
}
