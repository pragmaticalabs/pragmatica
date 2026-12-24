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
///   - [ReclaimProgress] writes -- a seal's block put, and the anchor writes of a partition -- may use the band between the
///     critical watermark and the hard floor. A seal, retention and a restart free space, by letting a log truncate or be
///     emptied, or a block be deleted; the anchor an open writes frees none, but a full volume must not keep a partition from
///     being opened. One that does not fit is refused whole and retried; it is never torn;
///   - [LogRewrite] writes -- the temporary file of a log's compaction and the rewrite of its epoch sidecar -- may use the
///     same band down to the hard floor plus one seal (a maximum block and a maximum anchor write), so what they take is
///     never the room the next seal needs. A rewrite of no bytes -- the compaction of a log whose every record is sealed --
///     has no floor: it takes no room and gives back the whole log, so it is never refused.
///
/// The band is at least three maximum blocks plus two maximum anchor writes, refused at construction otherwise: with the
/// volume at the critical watermark, one seal is written, the log it sealed is compacted if the suffix it leaves unsealed is at
/// most one block, and the room of one more seal is still left.
///
/// Nothing bounds that suffix. A log gives space back only while its unsealed suffix fits in the room above the hard floor plus
/// one seal, or once it has none: a log sealed in full is never refused its compaction. A seal takes at least as much room as
/// it takes off the suffix, so when no suffix fits and the hard floor is reached before a log is sealed in full, nothing is
/// freed, and an operator has to free space or grow the volume. Seals that run outside a turn are each admitted down to the
/// hard floor, so together they can use the room a compaction needs.
///
/// A cut of a log's suffix that drops an epoch entry rewrites the epoch sidecar as well, and is refused whole while the volume
/// has less than the sidecar's size above the hard floor plus one seal, although the cut would shorten the log.
///
/// The volume is short of space ([#isShort]) while an ordinary write may not fit above the critical watermark: one maximum
/// block, or a larger write that was refused. That begins above the watermark, because a write is refused there already when it
/// would cross it, and nothing would free space otherwise. The largest size of a refused ordinary write is remembered until it would
/// fit, so the state ends without a retry; it is remembered up to the distance between the low and the critical watermark
/// (one maximum block if that is more), so the state ends at the low watermark at the latest. A write still refused there is too
/// large for the volume: each attempt is refused with a [StorageError.StorageFull] that names its size.
///
/// While the volume is short, space is reclaimed by one log at a time: a seal, its anchor write and the compaction after it
/// are one [ReclaimTurn], which reads the volume again as it ends. Otherwise they run in parallel, and those still running when
/// the volume becomes short finish: the ledger and the floors cover them, so one that does not fit is refused.
///
/// A maximum block is counted in its size on disk, here and in the floors and the band: with encryption on, the content and the
/// frame around it; with several storage instances on the volume, the largest of theirs. The caller of the factory passes it,
/// and must not pass the size of an instance without a limit (`Integer.MAX_VALUE`): the band check refuses it on a volume below
/// about 258 GB with the default watermarks, and accepts it on a larger one.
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
/// floor minus what writers outside AHSE consumed within one refresh interval. An anchor put is counted by its value; the frame
/// around it is not counted. These files are written without asking the guard, so none is refused, and each that shares the
/// volume can take it below the hard floor: a log's acked marker, tail index and fail-stop mark; the metadata snapshots with
/// their latest pointer, volume marker and sentinel; the encryption marker; the mount claim; and, written by the callers of this
/// package, the storage id, the marker of abandoned stream data, the truncation witness beside a log, and the recovery segment,
/// which holds every record a suffix cut removes. Writes by other processes are not seen until the next reading, so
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

    /// Every write that is neither a seal's, nor retention's anchor, nor a log's own rewrite: stops at the critical watermark. Its one instance is [#NORMAL].
    public static final class Normal implements WriteClass {
        private Normal() {}
    }

    /// The capability to write into the band below the critical watermark. Constructed only by `DefaultStorageInstance#seal` and
    /// `DefaultStorageInstance#putReclaimAnchor` (package-private constructor; a reference test pins the two creation sites),
    /// because only their writes free space (the log truncates or is emptied, or a block is deleted, once the anchor is durable)
    /// or let a partition be opened on a full volume.
    public static final class ReclaimProgress implements WriteClass {
        ReclaimProgress() {}
    }

    /// The capability of a log to write the temporary file of its compaction, and to rewrite its epoch sidecar, in the band
    /// below the critical watermark, down to the hard floor plus one seal. Constructed only by [AppendLog] (package-private
    /// constructor; a reference test pins the one creation site).
    public static final class LogRewrite implements WriteClass {
        LogRewrite() {}
    }

    /// The write class of every write that is neither a seal's, nor retention's anchor, nor a log's own rewrite.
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

    /// A turn at reclaiming space (#4212): the seal of a log, its anchor write and the compaction that follows, or a compaction
    /// alone. Of the turns asked for while the volume is short of space one is held at a time, so the band has to hold one seal and
    /// one compaction, not one per log. A turn asked for otherwise waits for none and holds off none. Taken with
    /// [#tryReclaimTurn] or [#inReclaimTurn].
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

        /// Begins `work`, whose result resolves `outcome` after this turn has ended. An `outcome` resolved otherwise, by its caller's
        /// timeout, ends this turn too; resolved before the turn began, it leaves `work` undone.
        private <T> Unit begin(Fn1<Promise<T>, ReclaimTurn> work, Promise<T> outcome) {
            outcome.onResultRun(this::end);

            return outcome.isResolved()
                   ? unit()
                   : run(work, outcome);
        }

        private <T> Unit run(Fn1<Promise<T>, ReclaimTurn> work, Promise<T> outcome) {
            work.apply(this).withResult(this::endWith).onResult(outcome::resolve);

            return unit();
        }

        /// The volume is read again before the next turn begins, so that turn is admitted against what this one freed. FER: when
        /// it cannot be read the turn ends all the same, and the next [#admit] whose reading is due reads it again.
        private Unit end() {
            return ended.isResolved()
                   ? unit()
                   : guard.refresh(guard.ledger.get())
                          .onResultRun(() -> ended.succeed(unit()))
                          .or(unit());
        }
    }

    /// What the guard knows of the volume: the last reading, the bytes admitted and still in flight, the bytes of writes
    /// completed since the reading, the largest refused ordinary write that would not fit yet (0 for none), when the reading was
    /// taken, and a generation that orders readings.
    private record Ledger(long reading, long reserved, long consumed, long refused, long readAtNanos, long generation) {
        static Ledger ledger(long reading, long readAtNanos) {
            return new Ledger(reading, 0, 0, 0, readAtNanos, 0);
        }

        long available() {
            return reading - reserved - consumed;
        }

        boolean fits(long bytes, long floor) {
            return available() - bytes >= floor;
        }

        Ledger withReserved(long bytes) {
            return new Ledger(reading, reserved + bytes, consumed, refused, readAtNanos, generation);
        }

        Ledger withReleased(long bytes, boolean written) {
            return new Ledger(reading,
                              reserved - bytes,
                              written
                              ? consumed + bytes
                              : consumed,
                              refused,
                              readAtNanos,
                              generation);
        }

        /// A completed write counted before `usable` was read is in it; one counted after may be in it too and stays
        /// counted, which only overstates what the volume holds.
        Ledger refreshed(long usable, long consumedSeen, long nowNanos) {
            return new Ledger(usable, reserved, consumed - consumedSeen, refused, nowNanos, generation + 1);
        }

        /// The larger of the refused size known and `bytes`, forgotten if it fits above `floor`.
        Ledger withRefused(long bytes, long floor) {
            var largest = Math.max(refused, bytes);

            return new Ledger(reading,
                              reserved,
                              consumed,
                              fits(largest, floor)
                              ? 0
                              : largest,
                              readAtNanos,
                              generation);
        }
    }

    private final Fn0<Result<Long>> reading;
    private final LongSupplier nanoClock;
    private final Watermarks watermarks;
    private final PressureListener listener;
    private final long maxBlockBytes;  // on disk
    private final long maxAnchorWriteBytes;
    private final AtomicReference<Ledger> ledger;
    private final AtomicReference<ReclaimTurn> lastTurn = new AtomicReference<>(new ReclaimTurn(this));
    private final AtomicReference<Pressure> pressure = new AtomicReference<>(Pressure.CLEAR);

    private AhseDiskGuard(Fn0<Result<Long>> reading,
                          LongSupplier nanoClock,
                          Watermarks watermarks,
                          PressureListener listener,
                          long maxBlockBytes,
                          long maxAnchorWriteBytes,
                          long initialReading) {
        this.reading = reading;
        this.nanoClock = nanoClock;
        this.watermarks = watermarks;
        this.listener = listener;
        this.maxBlockBytes = maxBlockBytes;
        this.maxAnchorWriteBytes = maxAnchorWriteBytes;
        this.ledger = new AtomicReference<>(Ledger.ledger(initialReading, nanoClock.getAsLong()));
        this.lastTurn.get().ended.succeed(unit());
    }

    /// The guard of the volume holding `volume`, reading its usable space through [java.nio.file.FileStore#getUsableSpace].
    /// `maxBlockBytes` is the size of a maximum block on disk, the encryption frame included where encryption is on, and the
    /// largest over the storage instances on the volume.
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
                                                          maxAnchorWriteBytes,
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
    /// cause when the reading is due and the volume cannot be read. A log's rewrite of no bytes is admitted always, before either
    /// check: refusing it would keep the space it gives back.
    public Result<Reservation> admit(WriteClass writeClass, long bytes) {
        return onlyFreesSpace(writeClass, bytes)
               ? Result.success(new Reservation(this, bytes))
               : current().flatMap(_ -> reserve(floorOf(writeClass), bytes, rememberedIfRefused(writeClass, bytes)));
    }

    /// Of the log's own rewrites only: an empty anchor value asks for no bytes too, and its frame still takes room.
    private static boolean onlyFreesSpace(WriteClass writeClass, long bytes) {
        return writeClass instanceof LogRewrite && bytes == 0;
    }

    /// Whether the volume is short of space: an ordinary write of one maximum block, or of the largest refused size remembered,
    /// would not fit, on the reading and the ledger [#admit] decides by. The one limit for what is done differently then (#4212):
    /// space is reclaimed in turns, and a log compacts whatever its size. A volume that cannot be read now is judged by its last
    /// reading; the next [#admit] reports the failure.
    boolean isShort() {
        return current().map(_ -> isShort(ledger.get()))
                      .or(() -> isShort(ledger.get()));
    }

    private boolean isShort(Ledger known) {
        return ! known.fits(Math.max(maxBlockBytes, known.refused()),
                            watermarks.criticalBytes());
    }

    /// A reclaim turn, or none while the volume is short of space and another holds its turn. The holder ends it with
    /// [ReclaimTurn#endWith]. For a caller that cannot wait and has a later occasion: a compaction outside a seal.
    Option<ReclaimTurn> tryReclaimTurn() {
        var turn = new ReclaimTurn(this);

        return isShort()
               ? takeIfFree(turn)
               : Option.some(turn);
    }

    private Option<ReclaimTurn> takeIfFree(ReclaimTurn turn) {
        var last = lastTurn.get();

        return last.ended.isResolved() && lastTurn.compareAndSet(last, turn)
               ? Option.some(turn)
               : Option.none();
    }

    /// Runs `work` in a reclaim turn: at once unless the volume is short of space, otherwise once every turn asked for while it
    /// was short has ended. For a seal: `work` writes the block and the anchor and then calls
    /// [AppendLog#truncate(long, ReclaimTurn)] with the turn it is given, so the compaction runs in this turn.
    ///
    /// The turn ends on every end: when the promise `work` returns resolves, with success or failure, before the returned one
    /// does; and when the returned promise is resolved by its caller's [Promise#timeout], although `work` may still be running
    /// then. A caller that timed out while queued has its `work` never begun. The guard sets no limit of its own: without a
    /// timeout, a promise `work` never resolves keeps the turn. `work` must not wait for another turn of this guard.
    public <T> Promise<T> inReclaimTurn(Fn1<Promise<T>, ReclaimTurn> work) {
        var turn = new ReclaimTurn(this);
        var outcome = Promise.<T> promise();

        turnBefore(turn).onResultRun(() -> turn.begin(work, outcome));

        return outcome;
    }

    /// Resolved once `turn` may begin.
    private Promise<Unit> turnBefore(ReclaimTurn turn) {
        return isShort()
               ? lastTurn.getAndSet(turn).ended
               : Promise.unitPromise();
    }

    private long floorOf(WriteClass writeClass) {
        return switch (writeClass) {
            case Normal _ -> watermarks.criticalBytes();
            case ReclaimProgress _ -> watermarks.hardFloorBytes();
            case LogRewrite _ -> watermarks.hardFloorBytes() + maxBlockBytes + maxAnchorWriteBytes;
        };
    }

    /// The size to remember when a write is refused: an ordinary write's, up to what fits at the low watermark or one maximum
    /// block. A refused seal or log rewrite is retried by the reclaim itself and says nothing about ordinary writes.
    private long rememberedIfRefused(WriteClass writeClass, long bytes) {
        return switch (writeClass) {
            case Normal _ -> Math.min(bytes,
                                      Math.max(maxBlockBytes,
                                               watermarks.lowBytes() - watermarks.criticalBytes()));
            case ReclaimProgress _, LogRewrite _ -> 0;
        };
    }

    private Result<Reservation> reserve(long floor, long bytes, long refusedBytes) {
        var before = ledger.getAndUpdate(current -> current.fits(bytes, floor)
                                                    ? current.withReserved(bytes)
                                                    : current.withRefused(refusedBytes, watermarks.criticalBytes()));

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
                                       ? current.refreshed(usable,
                                                           seen.consumed(),
                                                           now)
                                                .withRefused(0,
                                                             watermarks.criticalBytes())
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
        ledger.updateAndGet(current -> current.withReleased(bytes, written)
                                              .withRefused(0,
                                                           watermarks.criticalBytes()));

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
