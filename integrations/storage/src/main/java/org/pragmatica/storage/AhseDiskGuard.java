package org.pragmatica.storage;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.LongSupplier;

import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Functions.Fn0;
import org.pragmatica.lang.Functions.Fn1;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;

import static org.pragmatica.lang.Unit.unit;


/// The disk-full guard of one volume (#4197, C-STR-Q10): the write-ahead log's frame writes and the local disk tier's block
/// and anchor puts on the volume ask it before they write, and it refuses a write that would take the volume's usable space too low with the retryable
/// [StorageError.StorageFull], before any byte or file of the write exists.
///
/// [#admit] is the one enforcer. It compares the last reading of the volume's usable space, minus the bytes of every
/// write it has admitted that is still in flight or completed since that reading (the ledger), against a floor that
/// depends on the write's [WriteClass]:
///   - [#NORMAL] writes stop at the critical watermark;
///   - [ReclaimProgress] writes -- a seal's block put, the only writes that free space by letting the log truncate -- may
///     use the band between the critical watermark and the hard floor. A seal that does not fit is refused whole and
///     retried; it is never torn;
///   - [LogRewrite] writes -- the temporary file of a log's compaction and the rewrite of its epoch sidecar -- may use the
///     same band down to the hard floor plus one seal (a maximum block and a maximum anchor write), so what they take is
///     never the room the next seal needs.
///
/// The band is at least three maximum blocks plus two maximum anchor writes, refused at construction otherwise: with the
/// volume at the critical watermark, one seal is written, the log it sealed is compacted down to a suffix of at most one
/// block, and the room of one more seal is still left.
///
/// Space is reclaimed by one log at a time: a seal, its anchor write and the compaction after it take the volume's one
/// [ReclaimTurn], which reads the volume again as it ends.
///
/// One guard serves one volume: every log and tier on it is given the same instance. Two guards on one volume each count only
/// their own writes, and nothing here detects that.
///
/// Deletes need no admission. The usable space is read again at most once per second ([#REFRESH_NANOS]), at the first
/// admission after the reading turned a second old, and a changed [Pressure] level is handed to the listener then. The
/// cost of reading lazily (C-A3-1 (b)): a volume with no writes emits no pressure signal until the next write.
///
/// What the guard provides, exactly (D2): AHSE's own ADMITTED writes -- the log's frames, the tier's block puts and anchor
/// puts, the log compaction's temporary file and the rewrite of the epoch sidecar -- never take the volume below the hard
/// floor minus what writers outside AHSE consumed within one refresh interval. The log's other small files (the acked
/// marker, the tail index, the fail-stop mark) are not admitted and so are outside D2. Writes by other processes are not seen until the next reading, so
/// ENOSPC is not prevented: when a foreign writer fills the volume, a tier write that meets it fails with the ordinary
/// storage write error and the block is not torn (the partial-then-rename write applies as before), and a log write
/// that meets it fail-stops the log. Thread-safe: the ledger is one atomically replaced value.
public final class AhseDiskGuard {
    /// One second: the longest a reading is used before the volume is read again.
    static final long REFRESH_NANOS = TimeUnit.SECONDS.toNanos(1);
    private static final long UNBOUNDED = Long.MAX_VALUE / 4;
    private static final long GIB = 1L << 30;
    private static final long LOW_PERCENT = 10;
    private static final long LOW_BYTES = 2 * GIB;
    private static final long CRITICAL_PERCENT = 5;
    private static final long CRITICAL_BYTES = GIB;

    /// The class of a write, which picks its floor in [#admit].
    public sealed interface WriteClass permits Normal, ReclaimProgress, LogRewrite {}

    /// Every write that is neither a seal's nor a log's own rewrite: stops at the critical watermark. Its one instance is [#NORMAL].
    public static final class Normal implements WriteClass {
        private Normal() {}
    }

    /// The capability to write into the band below the critical watermark. Constructed only by
    /// `DefaultStorageInstance#seal` (package-private constructor; a reference test pins the one creation site), because
    /// only a seal's write lets the log truncate and so frees space.
    public static final class ReclaimProgress implements WriteClass {
        ReclaimProgress() {}
    }

    /// The capability of a log to write the temporary file of its compaction, and to rewrite its epoch sidecar, in the band
    /// below the critical watermark, down to the hard floor plus one seal. Constructed only by [AppendLog] (package-private
    /// constructor; a reference test pins the one creation site).
    public static final class LogRewrite implements WriteClass {
        LogRewrite() {}
    }

    /// The write class of every write that is neither a seal's nor a log's own rewrite.
    public static final WriteClass NORMAL = new Normal();

    /// How full the volume is, against the watermarks, at the last reading.
    public enum Pressure {
        /// At or above the low watermark.
        CLEAR,
        /// Below the low watermark: reclaim should start.
        LOW,
        /// Below the critical watermark: ordinary writes are refused.
        CRITICAL
    }

    /// Receives each change of [Pressure], with the usable bytes after in-flight writes. Called on the thread of the
    /// admission that read the volume, so it must not block. Reclaim subscribes here (wired in wave 2).
    @FunctionalInterface
    public interface PressureListener {
        Unit pressureChanged(Pressure pressure, long availableBytes);
    }

    /// The thresholds, in usable bytes: `low >= critical > hardFloor >= 0`.
    public record Watermarks(long lowBytes, long criticalBytes, long hardFloorBytes) {
        static final Watermarks NONE = new Watermarks(0, 0, 0);

        public static Result<Watermarks> watermarks(long lowBytes, long criticalBytes, long hardFloorBytes) {
            return hardFloorBytes >= 0 && hardFloorBytes < criticalBytes && criticalBytes <= lowBytes
                   ? Result.success(new Watermarks(lowBytes, criticalBytes, hardFloorBytes))
                   : GuardError.InvalidWatermarks.invalidWatermarks(lowBytes, criticalBytes, hardFloorBytes).result();
        }

        /// The hard floor defaults to half the critical watermark [provisional: taste] -- 2.5% or 512 MiB against a 5% or
        /// 1 GiB critical watermark.
        public static Result<Watermarks> watermarks(long lowBytes, long criticalBytes) {
            return watermarks(lowBytes, criticalBytes, criticalBytes / 2);
        }

        /// The spec defaults for a volume of `volumeBytes` (d-04/Q10, ruling C-A3-1 (c)): low at 10% or 2 GiB free,
        /// critical at 5% or 1 GiB free, hard floor at half the critical watermark. "Or" means either condition crosses
        /// the threshold, so the threshold is the larger of the two: a large volume is decided by the percentage, a small
        /// one by the bytes. The percentage is taken of whole hundredths of the volume (at most 99 bytes lost).
        public static Result<Watermarks> defaults(long volumeBytes) {
            return watermarks(either(volumeBytes, LOW_PERCENT, LOW_BYTES),
                              either(volumeBytes, CRITICAL_PERCENT, CRITICAL_BYTES));
        }

        private static long either(long volumeBytes, long percent, long bytes) {
            return Math.max(volumeBytes / 100 * percent, bytes);
        }

        long band() {
            return criticalBytes - hardFloorBytes;
        }
    }

    /// Why a guard could not be built, or the volume could not be read.
    public sealed interface GuardError extends Cause {
        record InvalidWatermarks(long lowBytes, long criticalBytes, long hardFloorBytes) implements GuardError {
            static InvalidWatermarks invalidWatermarks(long lowBytes, long criticalBytes, long hardFloorBytes) {
                return new InvalidWatermarks(lowBytes, criticalBytes, hardFloorBytes);
            }

            @Override
            public String message() {
                return "Disk guard watermarks must satisfy low >= critical > hard floor >= 0, got low " + lowBytes
                     + ", critical " + criticalBytes
                     + ", hard floor " + hardFloorBytes;
            }
        }

        /// The band between the critical watermark and the hard floor cannot hold a seal, the compaction that follows it and
        /// the next seal: three maximum blocks plus two maximum anchor writes. Below the critical watermark a seal could then
        /// use the room its log's compaction needs, and no space would come back.
        record BandTooSmall(long bandBytes, long requiredBytes) implements GuardError {
            static BandTooSmall bandTooSmall(long bandBytes, long requiredBytes) {
                return new BandTooSmall(bandBytes, requiredBytes);
            }

            @Override
            public String message() {
                return "Disk guard band (critical watermark minus hard floor) is " + bandBytes
                     + " bytes; a seal and the compaction after it need at least " + requiredBytes
                     + " (three maximum blocks plus two maximum anchor writes)";
            }
        }

        record VolumeUnreadable(Path volume, String detail) implements GuardError {
            static VolumeUnreadable volumeUnreadable(Path volume, Throwable thrown) {
                return new VolumeUnreadable(volume,
                                            String.valueOf(thrown.getMessage()));
            }

            @Override
            public String clientMessage() {
                return "Storage volume could not be measured";
            }

            @Override
            public String message() {
                return "Usable space of volume " + volume + " could not be read: " + detail;
            }
        }
    }

    /// A write's admitted size, held in the ledger until [#settle] hands it the write's outcome: a completed write's bytes
    /// stay counted until the next reading sees them on the volume, a failed write's bytes are given back.
    public static final class Reservation {
        private final AhseDiskGuard guard;
        private final long bytes;
        private final AtomicBoolean settled = new AtomicBoolean();

        private Reservation(AhseDiskGuard guard, long bytes) {
            this.guard = guard;
            this.bytes = bytes;
        }

        /// Settles this reservation with `outcome` and returns it unchanged. Only the first settle counts.
        public <T> Result<T> settle(Result<T> outcome) {
            return outcome.onResult(this::release);
        }

        /// Settles this reservation once `outcome` resolves, as a dependent step: the ledger is updated before the
        /// returned promise resolves. Only the first settle counts.
        public <T> Promise<T> settle(Promise<T> outcome) {
            return outcome.withResult(this::release);
        }

        private Unit release(Result<?> outcome) {
            return settled.compareAndSet(false, true)
                   ? guard.release(bytes, outcome.isSuccess())
                   : unit();
        }
    }

    /// The volume's one turn at reclaiming space (#4212): the seal of a log, its anchor write and the compaction that follows,
    /// or a compaction alone. While one turn is held no other begins, so the band has to hold one seal and one compaction,
    /// not one per log. Taken with [#tryReclaimTurn] or [#inReclaimTurn].
    public static final class ReclaimTurn {
        private final AhseDiskGuard guard;
        private final Promise<Unit> ended = Promise.promise();

        private ReclaimTurn(AhseDiskGuard guard) {
            this.guard = guard;
        }

        /// Ends this turn and returns `outcome` unchanged, whatever it is.
        public <T> Result<T> endWith(Result<T> outcome) {
            return outcome.onResultRun(this::end);
        }

        /// Whether this turn is on `volumeGuard` and has not ended.
        boolean isHeldOn(AhseDiskGuard volumeGuard) {
            return guard == volumeGuard && !ended.isResolved();
        }

        /// The volume is read again before the next turn begins, so that turn is admitted against what this one freed. FER: when
        /// it cannot be read the turn ends all the same, and the next [#admit] whose reading is due reads it again.
        private Unit end() {
            return guard.refresh(guard.ledger.get())
                        .onResultRun(() -> ended.succeed(unit()))
                        .or(unit());
        }
    }

    /// What the guard knows of the volume: the last reading, the bytes admitted and still in flight, the bytes of writes
    /// completed since the reading, when the reading was taken, and a generation that orders readings.
    private record Ledger(long reading, long reserved, long consumed, long readAtNanos, long generation) {
        static Ledger ledger(long reading, long readAtNanos) {
            return new Ledger(reading, 0, 0, readAtNanos, 0);
        }

        long available() {
            return reading - reserved - consumed;
        }

        boolean fits(long bytes, long floor) {
            return available() - bytes >= floor;
        }

        Ledger withReserved(long bytes) {
            return new Ledger(reading, reserved + bytes, consumed, readAtNanos, generation);
        }

        Ledger withReleased(long bytes, boolean written) {
            return new Ledger(reading,
                              reserved - bytes,
                              written
                              ? consumed + bytes
                              : consumed,
                              readAtNanos,
                              generation);
        }

        /// A completed write counted before `usable` was read is in it; one counted after may be in it too and stays
        /// counted, which only overstates what the volume holds.
        Ledger refreshed(long usable, long consumedSeen, long nowNanos) {
            return new Ledger(usable, reserved, consumed - consumedSeen, nowNanos, generation + 1);
        }
    }

    private final Fn0<Result<Long>> reading;
    private final LongSupplier nanoClock;
    private final Watermarks watermarks;
    private final PressureListener listener;
    private final long maxBlockBytes;
    private final long sealReserveBytes;  // one seal: a maximum block and a maximum anchor write
    private final AtomicReference<Ledger> ledger;
    private final AtomicReference<ReclaimTurn> lastTurn = new AtomicReference<>(new ReclaimTurn(this));
    private final AtomicReference<Pressure> pressure = new AtomicReference<>(Pressure.CLEAR);

    private AhseDiskGuard(Fn0<Result<Long>> reading,
                          LongSupplier nanoClock,
                          Watermarks watermarks,
                          PressureListener listener,
                          long maxBlockBytes,
                          long sealReserveBytes,
                          long initialReading) {
        this.reading = reading;
        this.nanoClock = nanoClock;
        this.watermarks = watermarks;
        this.listener = listener;
        this.maxBlockBytes = maxBlockBytes;
        this.sealReserveBytes = sealReserveBytes;
        this.ledger = new AtomicReference<>(Ledger.ledger(initialReading, nanoClock.getAsLong()));
        this.lastTurn.get().ended.succeed(unit());
    }

    /// The guard of the volume holding `volume`, reading its usable space through [java.nio.file.FileStore#getUsableSpace].
    public static Result<AhseDiskGuard> ahseDiskGuard(Path volume,
                                                      Watermarks watermarks,
                                                      long maxBlockBytes,
                                                      long maxAnchorWriteBytes,
                                                      PressureListener listener) {
        return ahseDiskGuard(() -> usableSpace(volume),
                             System::nanoTime,
                             watermarks,
                             maxBlockBytes,
                             maxAnchorWriteBytes,
                             listener);
    }

    /// Variant with an injected reading of the usable space and an injected nanosecond clock, for tests. Refused with
    /// [GuardError.BandTooSmall] when the band cannot hold `3 * maxBlockBytes + 2 * maxAnchorWriteBytes`, and with the reading's
    /// failure when the volume cannot be read now.
    public static Result<AhseDiskGuard> ahseDiskGuard(Fn0<Result<Long>> reading,
                                                      LongSupplier nanoClock,
                                                      Watermarks watermarks,
                                                      long maxBlockBytes,
                                                      long maxAnchorWriteBytes,
                                                      PressureListener listener) {
        return checkBand(watermarks, 3 * maxBlockBytes + 2 * maxAnchorWriteBytes).flatMap(_ -> reading.apply())
                        .map(initial -> new AhseDiskGuard(reading,
                                                          nanoClock,
                                                          watermarks,
                                                          listener,
                                                          maxBlockBytes,
                                                          maxBlockBytes + maxAnchorWriteBytes,
                                                          initial))
                        .onSuccess(AhseDiskGuard::publishPressure);
    }

    /// A guard that admits every write: the default of a log or tier built without one.
    public static AhseDiskGuard unguarded() {
        return new AhseDiskGuard(() -> Result.success(UNBOUNDED),
                                 () -> 0L,
                                 Watermarks.NONE,
                                 (_, _) -> unit(),
                                 0,
                                 0,
                                 UNBOUNDED);
    }

    /// Admits a write of `bytes` of class `writeClass`, reserving them in the ledger, or refuses it with
    /// [StorageError.StorageFull] when the usable space after in-flight writes, less `bytes`, would fall below the
    /// class's floor. The caller settles the returned reservation with the write's outcome. Fails with the reading's
    /// cause when the reading is due and the volume cannot be read.
    public Result<Reservation> admit(WriteClass writeClass, long bytes) {
        return current().flatMap(_ -> reserve(floorOf(writeClass), bytes));
    }

    /// Whether an ordinary write may be refused for space now: one of a maximum block would go below the critical watermark. A
    /// log then compacts whatever its size (#4212). One block wider than [Pressure#CRITICAL], because just above the watermark
    /// ordinary writes are refused already, and the logs' own waste may be all that holds the volume there. A volume that
    /// cannot be read now is judged by its last reading; the next [#admit] reports the failure.
    boolean isShortForOrdinaryWrites() {
        return current().map(_ -> lacksRoomForOneBlock())
                      .or(this::lacksRoomForOneBlock);
    }

    private boolean lacksRoomForOneBlock() {
        return ! ledger.get()
                       .fits(maxBlockBytes,
                             watermarks.criticalBytes());
    }

    /// The volume's reclaim turn, or none while another holds it. The holder ends it with [ReclaimTurn#endWith]. For a caller
    /// that cannot wait and has a later occasion: a compaction outside a seal.
    Option<ReclaimTurn> tryReclaimTurn() {
        var last = lastTurn.get();
        var next = new ReclaimTurn(this);

        return last.ended.isResolved() && lastTurn.compareAndSet(last, next)
               ? Option.some(next)
               : Option.none();
    }

    /// Runs `work` in the volume's reclaim turn, once every turn asked for before has ended, and ends the turn when the promise
    /// `work` returns resolves, before the returned one does. For a seal: `work` writes the block and the anchor and then calls
    /// [AppendLog#truncate(long, ReclaimTurn)] with the turn it is given, so the compaction runs in this turn. `work` must not
    /// ask for another turn of this guard and wait for it, and a promise it never resolves keeps the turn.
    public <T> Promise<T> inReclaimTurn(Fn1<Promise<T>, ReclaimTurn> work) {
        var turn = new ReclaimTurn(this);
        var previous = lastTurn.getAndSet(turn);

        return previous.ended.flatMap(_ -> work.apply(turn))
                             .withResult(turn::endWith);
    }

    private long floorOf(WriteClass writeClass) {
        return switch (writeClass) {
            case Normal _ -> watermarks.criticalBytes();
            case ReclaimProgress _ -> watermarks.hardFloorBytes();
            case LogRewrite _ -> watermarks.hardFloorBytes() + sealReserveBytes;
        };
    }

    private Result<Reservation> reserve(long floor, long bytes) {
        var before = ledger.getAndUpdate(current -> current.fits(bytes, floor)
                                                    ? current.withReserved(bytes)
                                                    : current);

        return before.fits(bytes, floor)
               ? Result.success(new Reservation(this, bytes))
               : StorageError.StorageFull.storageFull(before.available(),
                                                      bytes,
                                                      floor)
                                         .result();
    }

    private Result<Unit> current() {
        var seen = ledger.get();

        return nanoClock.getAsLong() - seen.readAtNanos() < REFRESH_NANOS
               ? Result.unitResult()
               : refresh(seen);
    }

    /// A refresh that lost the race to another one (a newer generation is installed) drops its reading.
    private Result<Unit> refresh(Ledger seen) {
        return reading.apply()
                      .map(usable -> install(seen, usable))
                      .map(_ -> publishPressure());
    }

    private Unit install(Ledger seen, long usable) {
        var now = nanoClock.getAsLong();

        ledger.updateAndGet(current -> current.generation() == seen.generation()
                                       ? current.refreshed(usable, seen.consumed(), now)
                                       : current);

        return unit();
    }

    private Unit publishPressure() {
        var available = ledger.get().available();
        var level = pressureAt(available);

        return pressure.getAndSet(level) == level
               ? unit()
               : listener.pressureChanged(level, available);
    }

    private Pressure pressureAt(long available) {
        if (available < watermarks.criticalBytes()) {
            return Pressure.CRITICAL;
        }

        return available < watermarks.lowBytes()
               ? Pressure.LOW
               : Pressure.CLEAR;
    }

    private Unit release(long bytes, boolean written) {
        ledger.updateAndGet(current -> current.withReleased(bytes, written));

        return unit();
    }

    private static Result<Watermarks> checkBand(Watermarks watermarks, long requiredBytes) {
        return watermarks.band() >= requiredBytes
               ? Result.success(watermarks)
               : GuardError.BandTooSmall.bandTooSmall(watermarks.band(),
                                                      requiredBytes)
                                        .result();
    }

    private static Result<Long> usableSpace(Path volume) {
        return Result.lift(thrown -> GuardError.VolumeUnreadable.volumeUnreadable(volume, thrown),
                           () -> Files.getFileStore(volume).getUsableSpace());
    }
}
