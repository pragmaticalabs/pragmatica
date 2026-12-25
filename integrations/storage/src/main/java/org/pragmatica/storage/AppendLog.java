package org.pragmatica.storage;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.Channels;
import java.nio.channels.ClosedChannelException;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import java.util.function.ToLongFunction;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import java.util.zip.CRC32;

import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Contract;
import org.pragmatica.lang.Functions.Fn1;
import org.pragmatica.lang.Functions.Fn2;
import org.pragmatica.lang.Functions.Fn3;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.Verify;
import org.pragmatica.lang.io.FileError;
import org.pragmatica.lang.io.FileOps;
import org.pragmatica.lang.utils.Causes;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import static org.pragmatica.lang.Option.some;
import static org.pragmatica.lang.Promise.promise;
import static org.pragmatica.lang.Result.success;
import static org.pragmatica.lang.Result.unitResult;
import static org.pragmatica.lang.Unit.unit;


/// Crash-durable, append-only log: the storage engine's single append-log component (#1567). It was
/// the stream partition WAL (`PartitionWal`, streaming-persistence Phase A-WAL) and is relocated here
/// unchanged in its fsync, framing, fail-stop and recovery code; a stream opens one per
/// `(stream, partition)`.
///
/// A [StorageInstance] opens its logs with [StorageInstance#openLog], under the instance's log root,
/// so whatever adopts the instance's storage (#1569) adopts its logs with it. Local disk only: a log is
/// never written behind, and never placed on a memory, DHT or remote tier. **Never used for consensus
/// or KV state** -- KV is in-memory and restored from backup (owner ruling, #1569).
///
/// Every record is appended and **fsync'd before the append resolves**; on recovery the log is
/// replayed, and records are truncated once a [StorageInstance#seal] has made a block holding them
/// durable.
///
/// ## Owner-epoch history (#1567 A11)
/// Beside the log sits `<log>.epochs`, the durable history of which owner epoch began writing at which
/// offset ([#recordEpochStart], [#epochHistory]) -- what ranks replicas by `(last owner epoch, head)` after
/// an ownership move or a cold restart. It is a separate file written by temp, force, rename and directory
/// force ([EpochHistory]); the record framing below is unchanged by it. An epoch is an opaque [EpochKey]:
/// the caller encodes it and supplies its order ([EpochOrder]), so the log knows nothing of what an owner
/// epoch is made of (#1596).
///
/// ## Acked marker (#2201 B-04/B-17, I-05)
/// Beside the log sits `<log>.acked` ([AckedMarker]): the highest offset the owner had made visible, which a restarted
/// owner may restore without waiting for its replicas to re-ack ([#recordAckedMarker], [#takeAckedRestore]). A log this
/// class CREATES is born with a durable `-1` marker; a log that has none (written by an older build), or whose marker is
/// torn or CRC-bad, has no marker. The marker is never above `max(lastOffset, sealed floor)`: a raise above it is refused,
/// [#truncateSuffix] lowers it durably BEFORE it cuts, and [#clampAckedMarker] lowers it to the caller's head at open. It
/// is never a write offset, so the offset-order rule below does not read it.
///
/// ## Seal-gated truncation (#1567)
/// [#truncate] never discards past [#sealedThrough], and only [StorageInstance#seal] advances that
/// watermark -- after the block holding the sealed range is durable on every durable tier and its ref
/// is recorded. So no caller, whatever bound it passes, can truncate a record whose only other copy is
/// a block still in the page cache. Block durability is enforced here; ref durability is bounded by
/// the snapshot lag (#1345) until #1570: a ref reaches disk with the next metadata snapshot, so a
/// caller must also bound truncation by the refs in the latest snapshot on disk, as the stream
/// truncation tick does. The watermark is in memory and starts at `-1` on every open, so after a
/// restart nothing is truncated -- and the log grows -- until the first seal of the new process.
///
/// ## On-disk record format (fixed framing + payload), BIG_ENDIAN
/// ```
/// [ u32 payloadLen ][ u64 offset ][ u64 timestampMillis ][ u32 crc32 ][ payload (payloadLen) ]
/// ```
/// The 24-byte header is fixed; `payloadLen` is framing only. `crc32` is the CRC-32 (low 32 bits)
/// over `offset:8 || timestampMillis:8 || payload` — it deliberately EXCLUDES the leading
/// `payloadLen` so a torn header and a corrupted payload are both caught (a record is replayed
/// only when its length frames a region whose CRC matches). All integers are BIG_ENDIAN.
///
/// ## Group-commit fsync
/// `append` resolves its `Promise` ONLY after the record's bytes are `force(false)`-durable, while
/// still batching concurrent appends into a single fsync. It is `write` then `commit`:
///   - `write` runs in the CALLER's thread, before `append` returns (#1232): a serialized write
///     section (`writeLock`) refuses an offset the order rule below does not admit
///     ([WalError.OffsetRegression]), assigns a monotonic write-seq, writes the framed bytes at the
///     current end position, and publishes `writtenSeq = seq` AFTER the write completes — so any
///     reader of `writtenSeq` sees a seq whose bytes are in the channel. File order is therefore CALL
///     order, and a caller that assigns offsets inside its own ordered section (the partition's append
///     section) gets a file in offset order — which recovery relies on;
///   - `groupCommit(mySeq)` returns immediately if `syncedSeq >= mySeq`; otherwise, under
///     `syncLock`, it snapshots `target = writtenSeq`, issues ONE `force(false)` (covering every
///     completed write up to `target`, possibly many appenders' bytes), and publishes
///     `syncedSeq = target`.
/// An append resolves only after `syncedSeq >= mySeq`, i.e. after a fsync that happened-after a
/// write covering its own bytes — so no append acks before it is durable, yet a burst of N
/// concurrent appends typically costs far fewer than N fsyncs. Only `commit` runs on the async executor
/// (`Promise.promise`), so a pipelined publisher that fires without awaiting maximizes batching, and a
/// caller holding an ordered section can `write` inside it and wait for the fsync outside it.
///
/// ## Offset order (I-04, #2201)
/// The log validates offsets and never assigns them: its writer assigns each offset inside its own ordered section. A write at
/// offset `o` is accepted when `o == lastOffset + 1`; when the log holds no record (`lastOffset == -1`: nothing since open, or a
/// cut to empty), at any offset; or when `lastOffset < o <= floor + 1`, a forward jump across a range the sealed tier already holds,
/// where `floor` is read LIVE, at the write, from the supplier installed by [#withSealedFloor] (a log opened without one has no
/// floor, `-1`, and admits only `lastOffset + 1`). Any other offset is refused with [WalError.OffsetRegression]: nothing is written,
/// no epoch entry is recorded, and the log stays writable. The floor is read only off the contiguous path, so a contiguous write
/// costs nothing extra.
///
/// ## Fail-stop on fsync or frame-write failure (#634-7, #1232)
/// A FAILED group-commit `force` fail-stops the WAL: the covered appends resolve failure, and every
/// later append AND truncate is refused with [WalError.FailStopped] without writing or forcing
/// anything. The OS may drop the dirty pages while clearing the error, so a RETRIED force can
/// report success for bytes that never reached disk (the fsyncgate lesson); acking on such a
/// success could leave a silent mid-file hole, and recovery's contiguous scan would then discard
/// every ACKED record after it. A FAILED frame write fail-stops it the same way (#1232): the caller
/// has already been assigned that record's offset, so any later frame that did land would leave a
/// hole at it, and recovery refuses a hole rather than renumbering past it — fail-stopping keeps the
/// file a contiguous prefix, which the restart then recovers. Truncate is included because compaction re-reads the file through
/// the same suspect page cache and republishes `syncedSeq`, which would un-freeze the fail-stop for
/// an in-flight append. A failed post-compaction channel reopen fail-stops the same way (the
/// alternative is a zombie with a closed channel). The state is operator-visible as
/// `WalStats.failStopped`. Recovery action: reopen (node restart) — the scan trims to the valid
/// prefix, and nothing acked is lost because refused appends were never acked.
///
/// A channel found closed (`ClosedChannelException` and its interrupt and asynchronous-close subclasses) while [#close] is in
/// progress is NOT a fail-stop (#2539): it is the stop's own doing, so the log reports [WalError.General#WAL_CLOSED] -- no error
/// log, no mark -- as after [#close]. "In progress" is the intent flag [#close] sets before it takes any lock. The same
/// exception with no [#close] begun (a stray interrupt, a close beneath the log) is a fault: it fail-stops with a typed detail
/// (the message, else the exception class name), so a dead WAL raises the alarm. An append admitted before [#close] is committed
/// (the close-time force covers it, even on an interrupted closer); one that loses to close or follows it gets `WAL_CLOSED`.
///
/// The transition also leaves a mark beside the log, `<name>.failstopped` ([#failStopMarkOf]), written best-effort (a volume that
/// refused the fsync may refuse the mark too). A later open that finds the mark reports the recovery ([#onFailStopRecovered]) at its
/// FIRST successful group commit, so the closing event says the reopened log accepted a durable write, not merely that it opened,
/// and deletes the mark. A mark that cannot be deleted repeats that report at the next open.
///
/// ## What each force covers (#4547)
/// An append is acknowledged when its bytes and the directory entry of the file holding them are on disk.
///   - Group commit and close: a power loss takes appended bytes that were only in the page cache.
///   - Creation: a power loss takes the new file's directory entry.
///   - Compaction, temp file then directory: a power loss after the rename brings back the old file, without later appends.
///   - Open, the file, then every directory from the log's own up to the log root: a record, a rename or a mkdir a dead
///     process never forced is read back from the page cache.
///
/// Not covered: a page an EARLIER failed fsync left clean in the cache. The open force reports success without writing it,
/// so after a process restart without a reboot the record is published as durable. The fail-stop mark does not close this:
/// it only makes the next successful commit report the recovery.
///
/// ## Recovery (torn-write + CRC)
/// `open` scans from byte 0, validating each record by length-frame + CRC, and positions further
/// appends AFTER the last VALID record; a torn trailing record (fewer bytes than its frame needs)
/// or a CRC mismatch ends the scan and the stray tail is physically truncated. `replay` applies
/// the same scan, stopping cleanly at the first torn/CRC boundary and returning the valid prefix
/// (a partial tail after a crash is expected, NOT a failure). Earlier records are never corrupted
/// by a bad tail. Recovery restores the valid prefix regardless of ACK status: a record whose
/// append FAILED (bytes written, fsync failed) may legitimately reappear — it was never acked, so
/// this is at-least-once territory the ring/seal floors above already tolerate, never invented
/// durability.
///
/// ## Truncate (threshold-lazy compaction)
/// `truncate(uptoOffset)` advances an in-memory discard watermark (`truncatedUpto`) in O(1); it
/// only rewrites the file (surviving records → temp + `force(true)` → atomic rename) once the file
/// has grown past `COMPACTION_THRESHOLD_BYTES`, reclaiming disk in one pass. A crash in the
/// temp+rename window is safe at every point: before the rename the live file is untouched (a stale
/// temp is ignored by recovery and overwritten by the next compaction); the temp is fully synced
/// BEFORE the rename, so after it the survivors are already durable; and a power-loss that undoes
/// the un-fsynced rename resurfaces the OLD file, which is a superset of the survivors — so no
/// directory fsync is issued. `[mechanism: the superset argument covers the undone-rename case; a
/// non-durable directory entry not resolving to EITHER file rests on ordered metadata journaling
/// (ext4/XFS/APFS defaults), not on POSIX]`. `replay` always filters by
/// `max(afterOffset, truncatedUpto)`, so records discarded by a still-lazy truncate are never
/// observed regardless of the caller's `afterOffset`. The watermark is in-memory: after a crash it
/// resets and previously-truncated records reappear, but recovery filters them out via the durable
/// last-sealed offset (W4), so no double-apply — the watermark is purely a reclamation hint.
public final class AppendLog implements AutoCloseable {
    private static final Logger log = LoggerFactory.getLogger(AppendLog.class);
    /// Design-out: every Java SE implementation must provide SHA-256 (`MessageDigest`'s contract), so the failure branch of
    /// [#historyDigestOf] is unreachable. Were it reached, this value equals no real digest, so an inventory compared on it
    /// reads as a different history -- closed, never open.
    private static final String DIGEST_UNAVAILABLE = "sha-256-unavailable";
    /// Fixed framing header: u32 payloadLen + u64 offset + u64 timestampMillis + u32 crc32.
    private static final int HEADER_BYTES = 4 + 8 + 8 + 4;
    /// CRC pre-image header (offset + timestampMillis); payload is appended after it.
    private static final int CRC_HEADER_BYTES = 8 + 8;
    /// File-size watermark past which a `truncate` triggers a compaction rewrite (else O(1) lazy).
    private static final long COMPACTION_THRESHOLD_BYTES = 8L * 1024 * 1024;
    /// The one instance of the capability this log's own rewrites -- compaction's temp file, the epoch sidecar -- are admitted with.
    private static final AhseDiskGuard.WriteClass LOG_REWRITE = new AhseDiskGuard.LogRewrite();
    /// The floor of a log opened without one ([#withSealedFloor]): nothing sealed, so only `lastOffset + 1` follows a record.
    private static final LongSupplier NO_SEALED_FLOOR = () -> - 1L;

    /// Test seam: the open and compaction forces run through it, each named by the file or directory it covers.
    static volatile Fn3<Result<Unit>, AppendLog, Path, Supplier<Result<Unit>>> forceSeam = (_, _, force) -> force.get();

    private static final Fn1<Cause, Throwable> TRUNCATE_FAILED = t -> new WalError.TruncateFailed(t.getMessage());

    private static final Fn1<Cause, Throwable> CLOSE_FAILED = t -> new WalError.CloseFailed(t.getMessage());

    private final Path file;
    private final Object writeLock = new Object();
    private final Object syncLock = new Object();
    private volatile FileChannel channel;
    private long nextSeq;  // guarded by writeLock
    private volatile long writtenSeq;  // published under writeLock AFTER the write completes
    private volatile long syncedSeq;  // published under syncLock AFTER force(false)
    private volatile long writePosition;  // end of valid data; guarded by writeLock
    private volatile long lastOffset;  // last appended offset (-1 when none)
    private volatile long syncedOffset;  // last offset covered by a successful force (#1234); guarded by syncLock
    private volatile long truncatedUpto = -1;  // in-memory discard watermark
    private final AtomicLong sealedThrough = new AtomicLong(-1);  // highest offset a durable seal covers; advanced only by StorageInstance.seal
    private volatile long lastCompactedUpto = -1;  // last physical compaction point
    private final AtomicLong commitRequests = new AtomicLong();  // group commits requested, any thread
    private volatile long fsyncCount;  // group commits completed; guarded by syncLock
    private volatile long fsyncTotalNanos;  // guarded by syncLock
    private volatile long fsyncMaxNanos;  // guarded by syncLock
    private volatile Option<Cause> syncFailure = Option.none();  // set once under syncLock on fail-stop; never cleared
    private volatile boolean closed;
    private boolean released;  // the channel and the tail index were closed by close(); guarded by the locks close() takes
    private volatile boolean closing;  // set first thing in close(), before any lock: a closed channel then means a stop (#2539)
    private volatile LongSupplier sealedFloor = NO_SEALED_FLOOR;  // the live floor of the order rule (I-04); read under writeLock
    private volatile AhseDiskGuard diskGuard = AhseDiskGuard.unguarded();  // admits each frame before it is written (#4197); read under writeLock
    private volatile Option<Consumer<Cause>> failStopListener = Option.none();  // replaces sink.failStopped when installed (D-01)
    private volatile Option<Runnable> failStopRecoveryListener = Option.none();  // the closing report of an earlier fail-stop (D-01)
    private volatile boolean failStopMarked;  // the mark of an earlier fail-stop was found at open; cleared by the first successful force
    private final EpochHistory epochs;
    private final AckedMarker acked;
    /// The sparse tail index sidecar (A2, d-05): a hint for the next open. Staged under `writeLock`, published under `syncLock`
    /// after the force that covers the frame (C-A2-2).
    private final TailIndex tailIndex;
    /// Serialises every marker change; a cut takes it inside `writeLock` and `syncLock` and holds it across the shortening,
    /// so a raise that reads the bound under it never sees the head from before a cut it lost the race to.
    private final Object markerLock = new Object();
    private volatile Supplier<Result<Unit>> cutWindowProbe = Result::unitResult;  // test seam: runs between the marker lowering and the cut
    /// Seqlock sequence of suffix cuts (streams I-7) and compaction swaps (#4190): odd from before the cut's first state change until
    /// after its last, even otherwise, so it never decreases and a value that differs from a snapshot says a cut began or ended since. Written under
    /// `writeLock`, read by any thread.
    private final AtomicLong cutGeneration = new AtomicLong();
    private volatile Supplier<Result<Unit>> readWindowProbe = Result::unitResult;  // test seam: runs between an instance read's scan and its generation compare
    private volatile Supplier<Result<Unit>> promiseWindowProbe = Result::unitResult;  // test seam: runs between an instance read's promise and its file open
    private volatile Supplier<Result<Unit>> swapWindowProbe = Result::unitResult;  // test seam: runs three times in a compaction swap: before the rename, between the rename and the reopen, after the reopen
    private final TornTailSink sink;
    private volatile Option<WriterGate.Permit> permit = Option.none();  // held from the open until close has returned; none for a log opened without a gate

    private AppendLog(Path file,
                      FileChannel channel,
                      long writePosition,
                      long lastOffset,
                      EpochHistory epochs,
                      AckedMarker acked,
                      TailIndex tailIndex,
                      TornTailSink sink) {
        this.file = file;
        this.epochs = epochs;
        this.acked = acked;
        this.tailIndex = tailIndex;
        this.sink = sink;
        this.channel = channel;
        this.writePosition = writePosition;
        this.lastOffset = lastOffset;
        this.syncedOffset = -1;  // nothing is published before [#forceRecovered] has forced it
        this.failStopMarked = Files.exists(failStopMarkOf(file));
    }

    /// Open-or-create the log at `file`, positioned for further appends AFTER its last VALID
    /// record (a torn trailing record is physically truncated). Creates parent directories.
    ///
    /// Creation is durable (#1567): missing parent directories are created with their entries forced
    /// ([FileOps#createDirectoriesDurable]), and a log file this call CREATES has its directory forced
    /// before the log is returned. The group-commit `force(false)` covers the file's bytes, never the
    /// directory entry naming it, so without this a power loss after the first acked appends could lose
    /// the whole file. A file that exists is forced again, then its directory, before the log is returned
    /// (see "What each force covers").
    ///
    /// A storage instance's logs are opened through [StorageInstance#openLog]; this is the standalone
    /// entry for a reader of a known file (a verification or tool). Its truncation is seal-gated all
    /// the same.
    public static Result<AppendLog> open(Path file) {
        return open(file, TornTailSink.logOnly());
    }

    /// [#open], reporting a torn tail the recovery cut off to `sink` as well as at WARN (#1569 A10).
    /// Recovery -- the only step of a log's life that rewrites bytes it did not append -- runs HERE, on
    /// an explicit open, and never on a read-only path ([#inspect], [StorageInstance#listLogs]).
    public static Result<AppendLog> open(Path file, TornTailSink sink) {
        return open(file, sink, FileOps::writeBytesForced);
    }

    /// [#open(Path, TornTailSink)] with recovery on the storage layer's bounded I/O executor ([RecoveryPool]) instead of the
    /// calling thread. The result is the one the synchronous open answers for the same file, and a failure is that open's typed
    /// failure, carried by the promise. No existing caller of the synchronous open moves here (streams A2; Wave 2 moves them).
    public static Promise<AppendLog> openAsync(Path file, TornTailSink sink) {
        return RecoveryPool.recover(() -> open(file, sink));
    }

    /// [#openAsync(Path, TornTailSink)] for a caller that has published `processPromise`: as [#open(Path, TornTailSink, long)].
    static Promise<AppendLog> openAsync(Path file, TornTailSink sink, long processPromise) {
        return RecoveryPool.recover(() -> open(file, sink, processPromise));
    }

    /// Test-only (#3128): `probe` runs on the calling thread at the start of every epoch-history persist (a synchronous file
    /// and directory force), before any I/O. It lets a test observe WHICH thread pays that fsync without sampling stacks.
    /// Install `() -> {}` to remove it. Process-wide: it sees every log in the JVM.
    @Contract
    public static void epochPersistProbe(Runnable probe) {
        EpochHistory.persistProbe = probe;
    }

    /// [#open(Path, TornTailSink)] for a caller that has published `processPromise` for this file ([#NO_HELD_BOUND] for none): a log
    /// that is not there, or whose valid prefix reaches less than the promise, fails [WalError.LogDamaged] (C-A2-5).
    static Result<AppendLog> open(Path file, TornTailSink sink, long processPromise) {
        return open(file, sink, FileOps::writeBytesForced, FileOps::writeBytesForced, processPromise);
    }

    /// Test seam: `sidecarWriter` writes (and forces) the epoch history's temp file ([EpochHistory]).
    static Result<AppendLog> open(Path file, TornTailSink sink, Fn2<Result<Unit>, Path, byte[]> sidecarWriter) {
        return open(file, sink, sidecarWriter, FileOps::writeBytesForced);
    }

    /// Test seam: as above, and `markerWriter` writes (and forces) the temp file of every durable acked-marker write
    /// ([AckedMarker]).
    static Result<AppendLog> open(Path file,
                                  TornTailSink sink,
                                  Fn2<Result<Unit>, Path, byte[]> sidecarWriter,
                                  Fn2<Result<Unit>, Path, byte[]> markerWriter) {
        return open(file, sink, sidecarWriter, markerWriter, NO_HELD_BOUND);
    }

    /// [#open] for a caller that has published `processPromise`, the highest record offset its process has acknowledged as durable
    /// ([#NO_HELD_BOUND] for none): recovery ends at a bad frame only through [#endAt], so a log whose valid prefix reaches
    /// less than the promise fails [WalError.LogDamaged] instead of being cut there (C-A2-5).
    static Result<AppendLog> open(Path file,
                                  TornTailSink sink,
                                  Fn2<Result<Unit>, Path, byte[]> sidecarWriter,
                                  Fn2<Result<Unit>, Path, byte[]> markerWriter,
                                  long processPromise) {
        return openWithin(file.toAbsolutePath().getParent(),
                          file,
                          sink,
                          sidecarWriter,
                          markerWriter,
                          processPromise);
    }

    /// [#open] for a log laid out under `walBase` ([StorageInstance#openLog]): every directory from the log's own up to
    /// `walBase` is forced into place, and none above it. An open that names no base forces the log's own directory only.
    static Result<AppendLog> openUnder(Path walBase, Path file, TornTailSink sink, long processPromise) {
        return openWithin(walBase, file, sink, FileOps::writeBytesForced, FileOps::writeBytesForced, processPromise);
    }

    private static Result<AppendLog> openWithin(Path walBase,
                                                Path file,
                                                TornTailSink sink,
                                                Fn2<Result<Unit>, Path, byte[]> sidecarWriter,
                                                Fn2<Result<Unit>, Path, byte[]> markerWriter,
                                                long processPromise) {
        var absolute = file.toAbsolutePath();
        var existed = Files.exists(absolute);

        return missingFileEnd(absolute, existed, processPromise).flatMap(_ -> FileOps.createDirectoriesDurable(absolute.getParent()))
                             .flatMap(_ -> recover(absolute, sink, sidecarWriter, markerWriter, processPromise))
                             .flatMap(log -> publishRecovered(log, existed, walBase));
    }

    /// A file that is not there ends every answer at `-1`, before any record ([#endAt]): under a published promise that is
    /// [WalError.LogDamaged], under none (`processPromise` below zero) it is the log that was never created (C-A2-5-X2).
    private static Result<Unit> missingFileEnd(Path file, boolean existed, long processPromise) {
        return existed || processPromise < 0
               ? unitResult()
               : endAt(file, 0, 0, -1, processPromise);
    }

    /// What a log file holds, read without opening, recovering or writing it (#1569 A3/A4): the lowest and
    /// highest valid offsets (`-1` for none), the bytes of the valid prefix, and the file's size -- a larger
    /// size means a torn tail that the next [#open] would cut. A log that was never created holds nothing:
    /// [LogExtent#EMPTY], not a failure. The inventory probe reads this from a volume
    /// it may not end up owning, so it must leave the volume byte-identical.
    ///
    /// The file is scanned in a fixed [#INSPECT_BUFFER_BYTES] buffer, never held whole: a probe of several large logs
    /// at once must not allocate their sizes (the whole-file read was 262 MiB for a 262 MiB log). Same validity rules
    /// as recovery's scan (length frame, then CRC-32 over `offset || timestamp || payload`).
    ///
    /// Every offset it reports is a fact of the WAL file: `low`, `head` and `lastEpoch` are the WAL's own, not a copy's rank.
    /// After a full seal-truncate with compaction the WAL is empty (`low` and `head` are `-1`, no `lastEpoch`) while the data
    /// continues in the sealed tier, and `low` depends on the compaction threshold. A caller ranking copies therefore combines
    /// this with what the sealed tier holds, and never ranks or compares on `low` alone (know 744c149fe4).
    ///
    /// A read never returns a wrong record; damage above the last covered entry can be reported one read later when an append
    /// runs at the same time.
    public static Result<LogExtent> inspect(Path file) {
        return inspect(file, NO_HELD_BOUND);
    }

    /// [#inspect] for a caller that has published `processPromise` for this file ([#NO_HELD_BOUND] for none): a log that is not
    /// there, or whose valid prefix reaches less than the promise, fails [WalError.LogDamaged] instead of reporting a lower head
    /// (C-A2-5, [#endAt]).
    public static Result<LogExtent> inspect(Path file, long processPromise) {
        return inspect(file, INSPECT_BUFFER_BYTES, processPromise);
    }

    /// [#inspect] with an explicit scan buffer size (test seam for the bounded-memory pin).
    static Result<LogExtent> inspect(Path file, int bufferBytes) {
        return inspect(file, bufferBytes, NO_HELD_BOUND);
    }

    private static Result<LogExtent> inspect(Path file, int bufferBytes, long processPromise) {
        return inspect(file, bufferBytes, processPromise, Result::unitResult);
    }

    /// [#inspect] with `endWindowProbe` run after the scan and before its end is judged (test seam for a writer that moves the log
    /// in that window, #4410).
    static Result<LogExtent> inspect(Path file,
                                     int bufferBytes,
                                     long processPromise,
                                     Supplier<Result<Unit>> endWindowProbe) {
        return Files.exists(file)
               ? Result.lift(t -> new WalError.OpenFailed(file,
                                                          String.valueOf(t.getMessage())),
                             () -> scanExtent(file, bufferBytes, processPromise, endWindowProbe))
                       .flatMap(scan -> scan)
                       .flatMap(extent -> withHistory(file, extent))
               : missingFileEnd(file, false, processPromise).map(_ -> LogExtent.EMPTY);
    }

    /// READ-ONLY (#1569 A3): the sidecar is read, never loaded for writing; a damaged one fails the look rather than
    /// reporting a log with no history.
    private static Result<LogExtent> withHistory(Path file, LogExtent extent) {
        return EpochHistory.read(file.toAbsolutePath()).map(extent::withHistory);
    }

    /// Up to `maxRecords` records of the log at `file` with offsets at or above `fromOffset`, in file order (which the order
    /// rule makes offset order, [WalError.OffsetRegression]), READ-ONLY as [#inspect] (#1759, I-27): nothing is opened,
    /// recovered or cut. The scan starts at byte `startPosition`, the [RangePage#endPosition] of an earlier page of the same
    /// file, or `0`; the caller checks that a page read from a remembered position begins where it expects.
    ///
    /// A bad frame -- a CRC mismatch, a negative length, a length that runs past the end of the file, a payload the file cannot
    /// supply -- is decided by [#endAt], the one rule [#open] and [#inspect] use (C-A2-5): it is the torn end of the
    /// log, and the intact prefix is the page as [#replay] recovers it (#1759, CTO A2), only if the last good offset reaches every
    /// durable bound the caller knows -- the highest tail-index entry the WAL confirms, and `heldBound`, the highest record offset the
    /// caller has acknowledged as durable ([#NO_HELD_BOUND] when it has acknowledged none). Below either it is damage inside the log
    /// and the scan fails with [WalError.LogDamaged] rather than return the valid prefix as if it were the log's end; a page that
    /// fills is not an end. A scan resumed
    /// from `startPosition` is taken to resume where `fromOffset` begins, so the record before it is `fromOffset - 1`. A log that
    /// was never created holds nothing, an empty page, unless `heldBound` is not [#NO_HELD_BOUND]: a log the caller has acknowledged
    /// offsets of is not a log that was never created, and the missing file is [WalError.LogDamaged] (C-A2-5-X2). Same validity rules and the same fixed [#REPLAY_BUFFER_BYTES] buffer as
    /// [#replay]; only delivered payloads are allocated.
    ///
    /// A read never returns a wrong record; damage above the last covered entry can be reported one read later when an append
    /// runs at the same time.
    public static Result<RangePage> readRange(Path file,
                                              long fromOffset,
                                              int maxRecords,
                                              long startPosition,
                                              long heldBound) {
        return readRange(file, fromOffset, maxRecords, startPosition, heldBound, Result::unitResult);
    }

    /// [#readRange] with `endWindowProbe` run after the scan and before its end is judged (test seam, as [#inspect]'s).
    static Result<RangePage> readRange(Path file,
                                       long fromOffset,
                                       int maxRecords,
                                       long startPosition,
                                       long heldBound,
                                       Supplier<Result<Unit>> endWindowProbe) {
        return Files.exists(file)
               ? Result.lift(t -> new FileError.ReadFailed(file,
                                                           String.valueOf(t.getMessage())),
                             () -> rangeScan(file, fromOffset, maxRecords, startPosition, heldBound, endWindowProbe))
                       .flatMap(scan -> scan)
               : missingFileEnd(file, false, heldBound).map(_ -> RangePage.EMPTY);
    }

    /// The `heldBound` of a reader that has acknowledged no durable offset (offsets are never negative).
    public static final long NO_HELD_BOUND = -1L;
    static final int INSPECT_BUFFER_BYTES = 64 * 1024;
    /// The [#replay] scan buffer. [guess: the size of the inspect buffer; nothing measured it]
    static final int REPLAY_BUFFER_BYTES = 64 * 1024;

    /// Streaming scan: one reusable buffer, CRC updated chunk by chunk. Imperative I/O leaf, as [#writeSynced].
    @SuppressWarnings("JBCT-EX-01")
    private static Result<LogExtent> scanExtent(Path file,
                                                int bufferBytes,
                                                long processPromise,
                                                Supplier<Result<Unit>> endWindowProbe) throws IOException {
        var chunk = new byte[Math.max(bufferBytes, HEADER_BYTES)];
        var header = ByteBuffer.wrap(chunk, 0, HEADER_BYTES).order(ByteOrder.BIG_ENDIAN);
        var low = -1L;
        var last = -1L;
        var validEnd = 0L;

        try (var channel = FileChannel.open(file, StandardOpenOption.READ); var in = Channels.newInputStream(channel)) {
            var size = channel.size();

            while (size - validEnd >= HEADER_BYTES && in.readNBytes(chunk, 0, HEADER_BYTES) == HEADER_BYTES) {
                header.clear();
                var payloadLen = header.getInt();
                var offset = header.getLong();
                var timestamp = header.getLong();
                var storedCrc = header.getInt();

                if (payloadLen < 0 || payloadLen > size - validEnd - HEADER_BYTES) {
                    break;
                }

                var crc = new CRC32();

                crc.update(chunk, 4, CRC_HEADER_BYTES);
                if (!crcOfPayload(in, payloadLen, chunk, crc) || (int) crc.getValue() != storedCrc) {
                    break;
                }

                validEnd += HEADER_BYTES + payloadLen;
                last = offset;
                low = low == -1L
                      ? offset
                      : low;
            }

            var extent = new LogExtent(low, last, validEnd, size);

            return endWindowProbe.get()
                                 .flatMap(_ -> endAt(file,
                                                     channel,
                                                     extent.validBytes(),
                                                     extent.fileBytes(),
                                                     extent.headOffset(),
                                                     processPromise))
                                 .map(_ -> extent);
        }
    }

    @SuppressWarnings("JBCT-EX-01")
    private static boolean crcOfPayload(InputStream in, int payloadLen, byte[] chunk, CRC32 crc) throws IOException {
        var remaining = payloadLen;

        while (remaining > 0) {
            var read = in.readNBytes(chunk, 0, Math.min(remaining, chunk.length));

            if (read <= 0) {
                return false;
            }

            crc.update(chunk, 0, read);
            remaining -= read;
        }

        return true;
    }

    private static LogExtent extentOf(byte[] bytes) {
        var low = new AtomicLong(-1);
        var result = scan(wrapBigEndian(bytes),
                          Long.MIN_VALUE,
                          record -> low.compareAndSet(-1, record.offset()));

        return new LogExtent(low.get(), result.lastOffset(), result.validEnd(), bytes.length);
    }

    /// A created log gets its born marker BEFORE anything that can fail the open: a retry finds the file, and only a file
    /// this call created is given one. A log that cannot be made durable is not handed out, and its descriptor is closed.
    private static Result<AppendLog> publishRecovered(AppendLog log, boolean existed, Path walBase) {
        return closingOnFailure(log::abandon,
                                () -> withBornMarker(log, existed).flatMap(marked -> marked.forceRecovered(walBase)));
    }

    private static Result<AppendLog> withBornMarker(AppendLog log, boolean existed) {
        return existed
               ? Result.success(log)
               : bornWithMarker(log);
    }

    @Contract
    private void abandon() {
        closeQuietly(file, channel);
        tailIndex.close();
    }

    /// Runs one step of an open. A step that fails or throws ends the open, so `close` runs and no descriptor of the file is
    /// left behind; a throw becomes the failure, except a `VirtualMachineError`, which propagates after the close.
    private static Result<AppendLog> closingOnFailure(Runnable close, Supplier<Result<AppendLog>> step) {
        var succeeded = false;

        try {
            var result = Result.lift(Causes::fromThrowable, step::get).flatMap(opened -> opened);

            succeeded = result.isSuccess();

            return result;
        } finally {
            if (!succeeded) {
                close.run();
            }
        }
    }

    /// A log this call CREATES has acked nothing: it is born with a durable `-1` marker (know `6665558916`, S6), so a
    /// prefix sealed before anything is acknowledged is not visible after a restart.
    ///
    /// FER (degrade forward): a born marker that cannot be written is a WARN and the log opens anyway, holding whatever
    /// marker the volume now has -- two opens of one new log race to the same temp file (a duplicate create that loses the
    /// install race opens the winner's log), and the loser's rename then fails. A log left with no marker gets no #1463
    /// lowering on its next restart: the stated residual of a log with no marker, never an exposure the build did not have.
    private static Result<AppendLog> bornWithMarker(AppendLog log) {
        synchronized (log.markerLock) {
            return log.acked.create()
                            .onFailure(log::bornMarkerFailed)
                            .recover(_ -> log.acked.reload(log.file))
                            .map(_ -> log);
        }
    }

    @Contract
    private void bornMarkerFailed(Cause cause) {
        log.warn("Append log {} was created without its acked marker; it reads the marker the volume holds: {}",
                 file,
                 cause.message());
    }

    /// Append a record and GROUP-COMMIT fsync: [#write] in the caller's thread, then [#commit]. The
    /// returned `Promise` resolves ONLY after this record's bytes are `force(false)`-durable; concurrent
    /// appends may share one fsync. Refused once a fsync has failed (see the fail-stop section of the
    /// class doc), and for an offset the offset-order rule does not admit (class doc, I-04).
    public Promise<Unit> append(long offset, byte[] payload, long timestampMillis) {
        return write(offset, payload, timestampMillis).async()
                    .flatMap(this::commit);
    }

    /// Write the record's frame NOW, in the caller's thread, and return its write sequence for
    /// [#commit]. The frame is in the channel (not yet durable) when this returns, so file order is call
    /// order. Refused unwritten when closed, fail-stopped, or when the offset-order rule does not admit `offset`
    /// ([WalError.OffsetRegression]: at or below the last written offset, or a gap above it the sealed floor does not cover) —
    /// recovery places records by stored offset and refuses a duplicate or a gap, so the writer never produces one.
    /// Refused unwritten, without fail-stopping the log, with [StorageError.StorageFull] when the installed disk guard
    /// ([#withDiskGuard]) finds the volume too full.
    public Result<Long> write(long offset, byte[] payload, long timestampMillis) {
        return closed
               ? WalError.General.WAL_CLOSED.result()
               : syncFailure.fold(() -> writeRecord(offset, payload, timestampMillis), Cause::result);
    }

    /// [#write], first recording -- durably, inside the same write section -- that owner epoch `key` begins
    /// at `offset` when `key` is not the last recorded epoch (#1596). The history entry is durable before the
    /// frame is written, so no record is ever on disk without the entry that attributes it. Refused unwritten
    /// with [WalError.EpochRegression] when `key` does not follow the last epoch under `order`, exactly as an
    /// [WalError.OffsetRegression] is. A history that cannot be made durable FAIL-STOPS the log, as a failed
    /// frame write does: the caller has already been assigned `offset`, so a later frame that did land would
    /// leave a hole at it.
    public Result<Long> write(long offset, byte[] payload, long timestampMillis, EpochKey key, EpochOrder order) {
        return closed
               ? WalError.General.WAL_CLOSED.result()
               : syncFailure.fold(() -> writeAttributed(offset, payload, timestampMillis, key, order), Cause::result);
    }

    /// GROUP-COMMIT the write with sequence `writeSeq` (from [#write]): resolves once a `force(false)`
    /// covering it has completed, sharing that fsync with every write queued before it. Runs on the
    /// async executor, so a caller can release its own ordered section before the fsync.
    public Promise<Unit> commit(long writeSeq) {
        commitRequests.incrementAndGet();

        return promise(() -> groupCommit(writeSeq));
    }

    /// Group commits REQUESTED since open — every [#commit] call, counted before it runs. `stats()`'s
    /// `fsyncCount` is how many `force` calls those requests turned into; the gap is coalescing under
    /// `syncLock`, which is why a request count is the only measurement a "one commit per batch"
    /// contract can be pinned on: N per-record requests may cost anywhere from 1 to N fsyncs (#1244).
    public long commitRequests() {
        return commitRequests.get();
    }

    /// Replay records in file order, skipping `offset <= afterOffset` (and any discarded by a lazy
    /// truncate), invoking `consumer` for each remaining VALID record. Stops cleanly at a torn
    /// final record (a header or payload that runs past the end of the file) once the valid prefix reaches [#promisedHead] (read
    /// at the start of the replay), returning the valid prefix consumed so far.
    /// A bad frame -- a CRC mismatch or a negative length -- that ends the valid prefix short of that promise is damage, not a tail:
    /// the records before it are delivered, nothing at or after it is, and the replay fails with [WalError.LogDamaged] naming the
    /// byte position (C-A2-5, [#endAt]: open leaves such damage in place below its tail-index hint, so a replay must never return
    /// success with a prefix shorter than the log). So is a frame whose length runs past the end of the file, a payload the file
    /// cannot supply, and a file that ends short of the promise.
    ///
    /// The file is scanned in a fixed [#REPLAY_BUFFER_BYTES] buffer, never held whole (#2201 C-02): every record is
    /// CRC-checked chunk by chunk before any of it is materialized, and only a delivered record is, so a replay allocates
    /// the buffer and the records it delivers, and a corrupt length that fits the file ends the valid prefix without
    /// allocating what it claims (v-2520). A spilled seal replays its range this way; the whole-file read cost the file's
    /// size per seal and failed past 2 GiB. Time stays O(file); a delivered payload is read twice.
    ///
    /// The start waits for a running append, cut or compaction ([#replaySource]); the scan runs beside them.
    public Result<Unit> replay(long afterOffset, Consumer<WalRecord> consumer) {
        return closed
               ? WalError.General.WAL_CLOSED.result()
               : replaySource().flatMap(source -> replayFrom(source, afterOffset, consumer));
    }

    /// The promise, the compaction point and the open file of one replay, taken together under `writeLock` (#4410): a compaction or a
    /// cut between them would judge the file it left by a promise made for the file before it. The lock is released before the scan.
    private Result<ReplaySource> replaySource() {
        synchronized (writeLock) {
            return openedForReplay(promisedHead(), lastCompactedUpto);
        }
    }

    /// The probe sits directly before the open, so a test that drives it observes the hold the open is under.
    private Result<ReplaySource> openedForReplay(long promised, long seed) {
        return promiseWindowProbe.get()
                                 .flatMap(_ -> openedChannel())
                                 .map(opened -> ReplaySource.replaySource(opened, promised, seed));
    }

    private Result<FileChannel> openedChannel() {
        return Result.lift(t -> new FileError.ReadFailed(file,
                                                         String.valueOf(t.getMessage())),
                           () -> FileChannel.open(file, StandardOpenOption.READ));
    }

    private Result<Unit> replayFrom(ReplaySource source, long afterOffset, Consumer<WalRecord> consumer) {
        return Result.lift(t -> new FileError.ReadFailed(file,
                                                         String.valueOf(t.getMessage())),
                           () -> replayScan(source,
                                            Math.max(afterOffset, truncatedUpto),
                                            consumer))
                     .flatMap(scanned -> scanned);
    }

    /// The cut generation: it never decreases, it is odd while a [#truncateSuffix] or a compaction is in progress, and it differs
    /// between two observations exactly when a suffix cut or a compaction began or ended between them. A prefix [#truncate] moves
    /// it only when it compacts, because compaction moves every frame to a new file position (#4190).
    public long cutGeneration() {
        return cutGeneration.get();
    }

    /// [#readRange(Path, long, int, long, long)] of this log, fenced against a concurrent suffix cut (streams I-7) and compaction
    /// (#4190): a read whose scan overlaps any part of a [#truncateSuffix] -- from its first state change to its last -- or of a
    /// compaction's swap answers [WalError.CutRaced], never a record the cut removed, never a page read at a position of the old
    /// layout, and never a mix of bytes from before and after it. The caller retries, after a compaction from a position of the
    /// new layout.
    /// A read that overlaps no cut answers exactly what the static read answers for the same arguments, with the promise
    /// `max(heldBound, promisedHead())` (C-A2-5-X3): the caller's bound can be below what this live log has appended, and a file
    /// that ends below that is damage, never a short answer. A fail-stopped log answers its stored fail-stop cause at once, as a write does.
    public Result<RangePage> readRange(long fromOffset, int maxRecords, long startPosition, long heldBound) {
        return syncFailure.fold(() -> readUnlessFailStopped(fromOffset, maxRecords, startPosition, heldBound),
                                Cause::result);
    }

    /// [#readRange(long, int, long, long)] for a caller that remembers no position: the scan starts at the nearest record at or below
    /// `fromOffset` that the tail index names and the WAL confirms ([#indexedStart]), at byte 0 when there is none. So damage below
    /// that record does not fail a read above it. A read that starts below or on damage and reaches it before its page is full fails
    /// with [WalError.LogDamaged], also when it starts above the damage and no index entry lies between: where a record begins there is
    /// not known.
    public Result<RangePage> readIndexed(long fromOffset, int maxRecords) {
        return syncFailure.fold(() -> readIndexedUnlessCut(fromOffset, maxRecords), Cause::result);
    }

    private Result<RangePage> readIndexedUnlessCut(long fromOffset, int maxRecords) {
        var before = cutGeneration.get();

        return cutInProgress(before)
               ? new WalError.CutRaced(before, before).result()
               : fenced(before, scanIndexed(fromOffset, maxRecords, promisedHead()));
    }

    private Result<RangePage> scanIndexed(long fromOffset, int maxRecords, long promise) {
        return indexedStart(file, fromOffset).flatMap(start -> scanPromised(fromOffset, maxRecords, start, promise));
    }

    /// The position of the last tail-index entry at or below `fromOffset` whose frame in `file` has a valid CRC and carries the
    /// entry's offset, `0` when there is none. An entry the WAL does not confirm (stale, or its frame is damaged) is passed over for
    /// the one before it: it names no place where a record is known to begin.
    private static Result<Long> indexedStart(Path file, long fromOffset) {
        var entries = TailIndex.load(file).upTo(fromOffset);

        return entries.isEmpty()
               ? success(0L)
               : Result.lift(t -> new FileError.ReadFailed(file,
                                                           String.valueOf(t.getMessage())),
                             () -> confirmedStart(file, entries));
    }

    /// Imperative I/O leaf, as [#replayScan].
    @SuppressWarnings("JBCT-EX-01")
    private static long confirmedStart(Path file, List<TailIndex.Entry> newestFirst) throws IOException {
        try (var channel = FileChannel.open(file, StandardOpenOption.READ)) {
            for (var entry : newestFirst) {
                if (frameEnd(channel, entry) != NO_FRAME) {
                    return entry.filePos();
                }
            }

            return 0L;
        }
    }

    /// A fail-stopped log is refused the read like the write: its file may be half-swapped (a failed compaction reopen) or behind a page
    /// cache the failed fsync desynchronized, and a reopen (restart) is what recovers it.
    private Result<RangePage> readUnlessFailStopped(long fromOffset,
                                                    int maxRecords,
                                                    long startPosition,
                                                    long heldBound) {
        var before = cutGeneration.get();

        return cutInProgress(before)
               ? new WalError.CutRaced(before, before).result()
               : fenced(before, scanPromised(fromOffset, maxRecords, startPosition, Math.max(heldBound, promisedHead())));
    }

    private Result<RangePage> scanPromised(long fromOffset, int maxRecords, long startPosition, long promise) {
        return promiseWindowProbe.get()
                                 .flatMap(_ -> readRange(file, fromOffset, maxRecords, startPosition, promise));
    }

    private Result<RangePage> fenced(long before, Result<RangePage> scanned) {
        return readWindowProbe.get()
                              .flatMap(_ -> checkCutGeneration(before, scanned));
    }

    /// The compare of the stream partition model's `FinishRead`: a page scanned across a cut is refused, never served. The stream read path that
    /// calls it is PENDING-CODE Wave 2.
    ///
    /// ```tla StreamPartition:FinishRead
    /// FinishRead(n) ==
    ///   /\ up[n]
    ///   /\ readSnap[n] # NoRead
    ///   /\ LET s == readSnap[n]
    ///          proceed == (Mut = "no_cut_check" \/ cutGen[n] = s.cut)
    ///          cutChanged == (cutGen[n] # s.cut)
    ///      IN /\ readSnap' = [readSnap EXCEPT ![n] = NoRead]
    ///         /\ servedReads' = IF proceed
    ///                           THEN servedReads \cup { [uid |-> s.uid, off |-> s.off, v |-> s.v] }
    ///                           ELSE servedReads
    ///         /\ servedAfterCut' = (servedAfterCut \/ (proceed /\ cutChanged))
    ///   /\ UNCHANGED <<prom, fins, damaged, damages, streamUid, hist, applied, up, role, localUid, localEp, log,
    ///                  durable, hw, cutGen, pendingIsr, pendingFrom, promoStart, fencedAt,
    ///                  leaseAnc, floor, nodeFloor, pend, msgs, acked, crashes>>
    /// ```
    private Result<RangePage> checkCutGeneration(long before, Result<RangePage> scanned) {
        var after = cutGeneration.get();

        return after == before
               ? scanned
               : new WalError.CutRaced(before, after).result();
    }

    private static boolean cutInProgress(long generation) {
        return (generation & 1L) == 1L;
    }

    /// Discard all records with `offset <= min(uptoOffset, sealedThrough())`; later records remain
    /// replayable. The seal bound is not the caller's to lift (see the class doc): a `uptoOffset` past
    /// it discards only up to it, and before any seal nothing is discarded. Threshold-lazy: O(1) watermark bump until the file grows past the compaction
    /// threshold -- or, at any size, while the volume is short of space (#4212) -- then a single survivors-rewrite
    /// reclaims disk. A rewrite the disk guard refuses, or that finds another log
    /// reclaiming on a volume short of space, is skipped, not failed (#4212):
    /// the truncate stays the watermark bump and a later one tries again. Refused once fail-stopped:
    /// compaction re-reads the file through a page cache the failed fsync may have desynchronized
    /// from disk, and its `syncedSeq = writtenSeq` publication would un-freeze the fail-stop for an
    /// in-flight append (the silent-hole ack the fail-stop exists to prevent).
    public Result<Unit> truncate(long uptoOffset) {
        return closed
               ? WalError.General.WAL_CLOSED.result()
               : syncFailure.fold(() -> advanceWatermark(Math.min(uptoOffset, sealedThrough.get()),
                                                         this::compactInOwnTurn),
                                  Cause::result);
    }

    /// [#truncate(long)] inside `turn`, the volume's reclaim turn its caller already holds ([AhseDiskGuard#inReclaimTurn]): a
    /// compaction runs in that turn, which stays the caller's to end. A turn of another guard, or one that has ended, is not
    /// used, and the compaction asks for its own.
    public Result<Unit> truncate(long uptoOffset, AhseDiskGuard.ReclaimTurn turn) {
        return closed
               ? WalError.General.WAL_CLOSED.result()
               : syncFailure.fold(() -> advanceWatermark(Math.min(uptoOffset, sealedThrough.get()),
                                                         () -> compactInTurn(turn)),
                                  Cause::result);
    }

    /// Discard every record with `offset > keepThrough` and every owner-epoch entry that began above it, durably
    /// (#1730 phase 2, KIP-101): the log's tail diverged from the committed owner's, and the records above the last
    /// common offset were never acknowledged, so they leave the log instead of coming back at the next restart.
    /// `keepThrough` at or above the last offset changes nothing; `-1` empties the log. A cut that has to shorten a log with damage
    /// below its tail-index hint is refused with [WalError.LogDamaged], also at `-1`; only [#discardAll] empties such a log.
    ///
    /// Order: an acked marker above `keepThrough` is lowered to it durably (file and directory forced) BEFORE anything is
    /// cut, and a marker that cannot be lowered refuses the cut; a crash after the lowering leaves a marker at or below
    /// `keepThrough` over a file that may still be longer, which is safe. Then the shortened file is forced WITH its
    /// metadata, and the epoch history is rewritten last. A crash
    /// between them leaves an epoch entry above the head, which the head-bounded trim at open removes
    /// ([#truncateEpochsAboveHead]); a crash before the force may bring the tail back, which the next comparison
    /// with the owner detects again, so the operation is idempotent.
    ///
    /// Refused when `keepThrough` lies below the discarded prefix ([#truncate]'s watermark): replay filters by that
    /// watermark, so a record re-appended below it would be invisible to recovery. The caller owns the rest of the
    /// bound (never below the durable sealed floor), and must hold its ordered append section: a commit already
    /// requested for a record above the cut would resolve against the shortened file.
    public Result<Unit> truncateSuffix(long keepThrough) {
        return closed
               ? WalError.General.WAL_CLOSED.result()
               : syncFailure.fold(() -> cutSuffix(keepThrough, () -> keptRecords(keepThrough)), Cause::result);
    }

    /// [#truncateSuffix] at `-1` for a caller that gives up every record, the damaged ones too: nothing is kept, so nothing is scanned
    /// for, and damage does not refuse it. Everything else is as there, the refusal below the discarded prefix included.
    public Result<Unit> discardAll() {
        return cutSuffix(-1L, () -> Result.success(new ScanResult(0L, -1L)));
    }

    /// Takes `writeLock` then `syncLock`, the order [#compact] uses; the in-lock `syncFailure` check closes the race
    /// with a fail-stop recorded after the entry check, as there. The in-lock `closed` check (#2859) closes the race with a
    /// [#close] that completed between the entry check and these locks: the channel is gone, and a cut would fail-stop the log.
    private Result<Unit> cutSuffix(long keepThrough, Supplier<Result<ScanResult>> kept) {
        synchronized (writeLock) {
            synchronized (syncLock) {
                return closed
                       ? WalError.General.WAL_CLOSED.result()
                       : syncFailure.fold(() -> cutSuffixLocked(keepThrough, kept), Cause::result);
            }
        }
    }

    private Result<Unit> cutSuffixLocked(long keepThrough, Supplier<Result<ScanResult>> kept) {
        if (keepThrough < truncatedUpto) {
            return new WalError.TruncateFailed("cut at %d is below the discarded prefix (%d)".formatted(keepThrough,
                                                                                                        truncatedUpto)).result();
        }

        return rewriteEpochs(epochsThrough(keepThrough), () -> cutFenced(keepThrough, kept));
    }

    /// Runs under `writeLock` and `syncLock`, after the disk guard admitted the epoch history's rewrite, the cut's last step: a
    /// refusal comes before the marker is lowered and before a record is cut (#4212).
    private Result<Unit> cutFenced(long keepThrough, Supplier<Result<ScanResult>> kept) {
        synchronized (markerLock) {
            return fencingReads(() -> lowerAckedMarker(keepThrough).flatMap(_ -> cutWindowProbe.get())
                                                      .flatMap(_ -> cutRecords(keepThrough, kept)));
        }
    }

    /// Runs under `writeLock`, `syncLock` and `markerLock`. The generation goes odd before the cut's first state change and even
    /// after its last, on every outcome: a failed cut is over too, and an instance read must not be refused for good.
    private Result<Unit> fencingReads(Supplier<Result<Unit>> cut) {
        bumpCutGeneration();

        return cut.get()
                  .onResultRun(this::bumpCutGeneration);
    }

    private Unit bumpCutGeneration() {
        cutGeneration.incrementAndGet();

        return unit();
    }

    private Result<Unit> cutRecords(long keepThrough, Supplier<Result<ScanResult>> kept) {
        return keepThrough >= lastOffset
               ? epochs.truncateAbove(keepThrough)
               : kept.get()
                     .flatMap(this::shorten)
                     .flatMap(_ -> epochs.truncateAbove(keepThrough));
    }

    private Result<ScanResult> keptRecords(long keepThrough) {
        return readRegion().flatMap(buf -> keptPrefix(buf, keepThrough));
    }

    /// Runs under `markerLock`. The lowered marker names the epoch the history attributes `ceiling` to.
    private Result<Unit> lowerAckedMarker(long ceiling) {
        return acked.lowerTo(new AckedMark(attributedEpoch(ceiling), ceiling));
    }

    @Contract
    void cutWindowProbe(Supplier<Result<Unit>> probe) {
        cutWindowProbe = probe;
    }

    @Contract
    void readWindowProbe(Supplier<Result<Unit>> probe) {
        readWindowProbe = probe;
    }

    @Contract
    void promiseWindowProbe(Supplier<Result<Unit>> probe) {
        promiseWindowProbe = probe;
    }

    @Contract
    void swapWindowProbe(Supplier<Result<Unit>> probe) {
        swapWindowProbe = probe;
    }

    /// The byte length of the leading run of records with `offset <= keepThrough`, and the last offset in it. Runs under `writeLock`.
    /// A file whose valid prefix ends short of `writePosition` holds damage that open left in place below the tail-index hint (E2):
    /// the cut would measure its prefix at the damage and silently drop every kept record above it, so it fails [WalError.LogDamaged].
    private Result<ScanResult> keptPrefix(ByteBuffer buf, long keepThrough) {
        var kept = new ScanResult(0L, -1L);
        var open = new boolean[]{true};
        var holder = new ScanResult[]{kept};
        var scanned = scan(buf,
                           Long.MIN_VALUE,
                           record -> {
                               if (open[0] && record.offset() <= keepThrough) {
                                   holder[0] = new ScanResult(buf.position(), record.offset());
                               } else {
                                   open[0] = false;
                               }
                           });

        return endedAt(buf, scanned).map(_ -> holder[0]);
    }

    /// Under `writeLock`: where a scan of the region `buf` stopped, decided by the one end rule ([#endAt]) against what this log
    /// promises ([#promisedHead]).
    private Result<Unit> endedAt(ByteBuffer buf, ScanResult scanned) {
        return endAt(file, scanned.validEnd(), buf.limit(), scanned.lastOffset(), promisedHead());
    }

    /// Runs under `writeLock` and `syncLock`. Everything left is forced, so the durable offset is the new last offset.
    private Result<Unit> shorten(ScanResult kept) {
        return Result.lift(TRUNCATE_FAILED,
                           () -> {
                               channel.truncate(kept.validEnd());
                               channel.force(true);
                           })
                     .onFailure(this::failStop)
                     .map(_ -> installShortened(kept));
    }

    private Unit installShortened(ScanResult kept) {
        tailIndex.dropFrom(kept.validEnd());
        writePosition = kept.validEnd();
        lastOffset = kept.lastOffset();
        advanceSynced(kept.lastOffset());

        return unit();
    }

    /// Highest offset covered by a seal of this process whose block is durable and whose ref is
    /// recorded (#1567); `-1` before the first seal since open. The ceiling of [#truncate].
    public long sealedThrough() {
        return sealedThrough.get();
    }

    /// Record, durably, that owner epoch `key` begins writing this log at `startOffset` (#1567 A11,
    /// KIP-101's leader-epoch checkpoint). Durable before it returns -- see [EpochHistory] for the write
    /// sequence -- and monotonic under `order`: refused with [WalError.EpochRegression] for a key that does
    /// not follow the last one or a start below the last start, a no-op when it repeats the last entry
    /// exactly.
    public Result<Unit> recordEpochStart(EpochKey key, long startOffset, EpochOrder order) {
        return unlessClosed(() -> rewriteEpochs(epochsAfterStart(key, startOffset),
                                                () -> epochs.recordStart(key, startOffset, order)));
    }

    /// Runs under `writeLock`. The history [EpochHistory#recordStart] leaves: unchanged when it repeats the last entry.
    private List<EpochStart> epochsAfterStart(EpochKey key, long startOffset) {
        var current = epochs.entries();

        return ! current.isEmpty() && current.getLast()
                                             .equals(new EpochStart(key, startOffset))
               ? current
               : epochsWith(key, startOffset);
    }

    /// Runs `operation` under `writeLock` unless the log is closed (#2859): the epoch sidecar is a file of this log, so a
    /// closed log refuses to rewrite it with `WAL_CLOSED`, as [#close] (which takes `writeLock` first) orders it. The
    /// history's own lock is taken inside `operation`, innermost, as in [#writeAttributed]; no path holds it while taking this one.
    private Result<Unit> unlessClosed(Supplier<Result<Unit>> operation) {
        synchronized (writeLock) {
            return closed
                   ? WalError.General.WAL_CLOSED.result()
                   : operation.get();
        }
    }

    /// The owner-epoch history, oldest first, as last made durable. Reads memory only.
    public List<EpochStart> epochHistory() {
        return epochs.entries();
    }

    /// The key of the last recorded owner epoch, [Option#none] when the history is empty (#2201 A-01). O(1) and allocation-free: the
    /// history publishes it with every change, so a per-append check (the ordered section's guard) never walks the list.
    public Option<EpochKey> lastEpochKey() {
        return epochs.lastKey();
    }

    /// Drop every epoch entry starting above `offset`, durably -- for a log truncated back to `offset`,
    /// where no epoch began past it.
    public Result<Unit> truncateEpochsAbove(long offset) {
        return unlessClosed(() -> dropEpochsAbove(offset));
    }

    /// Runs under `writeLock`.
    private Result<Unit> dropEpochsAbove(long offset) {
        return rewriteEpochs(epochsThrough(offset), () -> epochs.truncateAbove(offset));
    }

    /// Drop every epoch entry that no written record reaches (#1596): an entry is recorded durably BEFORE the first
    /// frame of its epoch, so a crash between the two, or a caller whose appends after recording did not happen,
    /// leaves an entry starting above the head. `knownHead` is the caller's head of the log's data -- a log whose
    /// sealed prefix was truncated away reopens with no records while the data continues in sealed blocks -- and
    /// the bound is the larger of it and the last written offset, read under the write lock, so an entry a
    /// concurrent attributed write has just used is never dropped. With neither known (`-1`), nothing is dropped.
    public Result<Unit> truncateEpochsAboveHead(long knownHead) {
        return unlessClosed(() -> truncateEpochsAboveHeadLocked(knownHead));
    }

    /// Runs under `writeLock`.
    private Result<Unit> truncateEpochsAboveHeadLocked(long knownHead) {
        var head = Math.max(knownHead, lastOffset);

        return head < 0
               ? Result.unitResult()
               : dropEpochsAbove(head);
    }

    /// Drop the given epoch entries that no written record reaches (#1638 F1): each of `entries` whose start lies
    /// above the larger of `knownHead` and the last written offset (read under the write lock, so an entry a
    /// concurrent attributed write has just used is kept). Every other entry is kept, whatever its start -- an entry
    /// above the head that the caller did not name belongs to someone else. Unlike [#truncateEpochsAboveHead] a head of
    /// `-1` is not "unknown": the caller names entries it recorded itself, over a head it knows.
    public Result<Unit> dropEpochStartsAboveHead(long knownHead, List<EpochStart> entries) {
        return unlessClosed(() -> dropNamedEpochsAbove(Math.max(knownHead, lastOffset), entries));
    }

    /// Runs under `writeLock`.
    private Result<Unit> dropNamedEpochsAbove(long head, List<EpochStart> named) {
        var kept = epochs.entries()
                         .stream()
                         .filter(entry -> entry.startOffset() <= head || !named.contains(entry))
                         .toList();

        return rewriteEpochs(kept, () -> epochs.removeAbove(head, named));
    }

    /// Delete the log's files -- the log, its epoch history, its acked marker, its tail index, any stale temp and its fail-stop mark -- after
    /// [#close], when the log itself is being discarded (a deleted stream). The mark goes too, so a log later created at the same
    /// path does not report the recovery of a fail-stop it never had. Best effort per file; the first failure is returned.
    /// Fails with [WriterGate.Closed], deleting nothing, once the gate the log was opened through is closed.
    public Result<Unit> deleteFiles() {
        return whilePermitted("delete of " + file, this::deleteEveryFile);
    }

    private Result<Unit> deleteEveryFile() {
        var sidecar = EpochHistory.sidecarOf(file);
        var marker = acked.sidecar();

        return Result.allOf(FileOps.deleteIfExists(file),
                            FileOps.deleteIfExists(sidecar),
                            FileOps.deleteIfExists(sidecar.resolveSibling(sidecar.getFileName() + ".tmp")),
                            FileOps.deleteIfExists(failStopMarkOf(file)),
                            FileOps.deleteIfExists(marker),
                            FileOps.deleteIfExists(AckedMarker.tempOf(marker)),
                            FileOps.deleteIfExists(TailIndex.sidecarOf(file)))
                     .mapToUnit();
    }

    /// The acked marker as last written or read, [Option#none] when the log has none. Reads memory only.
    public Option<AckedMark> ackedMarker() {
        return acked.mark();
    }

    /// READ-ONLY: the acked marker of the log at `file` as it is on the volume, without opening the log; [Option#none]
    /// when it has none, or when it is torn or damaged.
    public static Option<AckedMark> readAckedMarker(Path file) {
        return AckedMarker.read(file.toAbsolutePath());
    }

    /// Raise the acked marker to `offset` (the owner's visible position), attributed to the epoch the history attributes
    /// `offset` to. Written through a temp file and a rename, NOT forced: a power loss may lose the last raise, and the
    /// records it covered then wait for replica re-acks. A no-op unless `offset` exceeds the last marker written, read, or
    /// set as the [#ackedMarkerBaseline]. Refused unwritten when closed, and with [WalError.AckedMarkerAboveHead] above
    /// `max(lastOffset, sealed floor)`. The bound is read under the marker lock, which a cut holds until it has shortened
    /// the log, so a raise never lands above a cut it raced with. Off the write section: it takes neither `writeLock` nor
    /// `syncLock`.
    public Result<Unit> recordAckedMarker(long offset) {
        return closed
               ? WalError.General.WAL_CLOSED.result()
               : raiseAckedMarker(offset);
    }

    /// The in-lock `closed` check (#2859) pairs with [#close] taking `markerLock`: a raise either finished before the log
    /// closed or is refused, so no marker file is rewritten after close.
    private Result<Unit> raiseAckedMarker(long offset) {
        synchronized (markerLock) {
            return closed
                   ? WalError.General.WAL_CLOSED.result()
                   : acked.advance(new AckedMark(attributedEpoch(offset), offset),
                                   Math.max(lastOffset, sealedFloor.getAsLong()));
        }
    }

    /// The visible position the caller seeded its ring at: a later [#recordAckedMarker] must exceed it, so a log with no
    /// marker (written by an older build) is never given one that only repeats its own seed.
    public Unit ackedMarkerBaseline(long seededVisible) {
        synchronized (markerLock) {
            return acked.baseline(seededVisible);
        }
    }

    /// Lower the acked marker, durably, to the larger of `knownHead` and the last written offset (S3, know `6665558916`):
    /// the caller's head of the log's data -- a log whose sealed prefix was compacted away reopens with no records while
    /// the data continues in sealed blocks -- so a crash that left the marker above the data cannot vouch for records the
    /// log no longer reaches. A marker at or below the bound, or none, is left unwritten.
    public Result<Unit> clampAckedMarker(long knownHead) {
        synchronized (writeLock) {
            synchronized (markerLock) {
                return closed
                       ? WalError.General.WAL_CLOSED.result()
                       : lowerAckedMarker(Math.max(knownHead, lastOffset));
            }
        }
    }

    /// The marker read at open, once per log: the first call returns it -- as lowered since by a cut or [#clampAckedMarker],
    /// or raised by a later write -- and every later call [Option#none]. A log with no marker, or a `-1` one, has nothing
    /// to restore.
    public Option<AckedMark> takeAckedRestore() {
        return acked.takeRestore();
    }

    /// Whether [#takeAckedRestore] would still return the open-time marker. One volatile read, so an owner admission can
    /// skip the restore in O(1) once it has run.
    public boolean hasAckedRestore() {
        return acked.restorePending();
    }

    /// The digest of an owner-epoch history (#1569 A4): SHA-256, lowercase hex, over `<token> <startOffset>\n` of every
    /// entry, oldest first. The one definition both the log's inventory and a caller holding the same history (as
    /// provenance entries re-encoded to keys) compute, so equal histories digest equal. An empty history digests the
    /// empty input.
    public static String historyDigestOf(List<EpochStart> history) {
        return Result.lift(Causes::fromThrowable,
                           () -> MessageDigest.getInstance("SHA-256"))
                     .map(sha -> HexFormat.of().formatHex(sha.digest(digestInput(history))))
                     .or(DIGEST_UNAVAILABLE);
    }

    private static byte[] digestInput(List<EpochStart> history) {
        return history.stream()
                      .map(entry -> entry.key()
                                         .token() + " " + entry.startOffset() + "\n")
                      .collect(Collectors.joining())
                      .getBytes(StandardCharsets.UTF_8);
    }

    /// The owner epoch the history attributes `offset` to: the last entry starting at or below it, [Option#none] when none
    /// does. Reads memory only.
    public Option<EpochKey> attributedEpoch(long offset) {
        return Option.from(epochs.entries()
                                 .stream()
                                 .filter(entry -> entry.startOffset() <= offset)
                                 .reduce((_, later) -> later)).map(EpochStart::key);
    }

    /// READ-ONLY (#1569 A3): the owner-epoch history of the log at `file` as it is on the volume, without
    /// opening the log; empty when it has none, a failure when its sidecar is damaged.
    public static Result<List<EpochStart>> readEpochHistory(Path file) {
        return EpochHistory.read(file.toAbsolutePath());
    }

    /// Called by [StorageInstance#seal] only, after the sealed block is durable and its ref recorded --
    /// package-private so the ordering stays inside the storage engine. Never lowers the watermark.
    Unit markSealed(long toOffset) {
        sealedThrough.accumulateAndGet(toOffset, Math::max);

        return unit();
    }

    /// Flush + fsync + close the channel. Best-effort: a close-time I/O fault is logged, not
    /// thrown — and the `force` and `close` are chained INDEPENDENTLY, so a failed close-time
    /// fsync never leaks the channel. A fail-stopped WAL SKIPS the close-time force entirely —
    /// that would be the retried fsync the fail-stop exists to prevent.
    ///
    /// The log's [WriterGate.Permit] is returned last, once the channel is closed, whatever the close did: until then the
    /// log may still write. A second close returns it again, which changes nothing.
    @Contract
    @Override
    public void close() {
        closing = true;
        try {
            synchronized (writeLock) {
                synchronized (syncLock) {
                    synchronized (markerLock) {
                        closeLocked();
                    }
                }
            }
        } finally {
            permit.onPresent(WriterGate.Permit::giveBack);
        }
    }

    /// Runs `operation`, a change to a file that belongs to this log but is not written through it, under a permit of its own at the
    /// gate the log was opened through ([WriterGate#whilePermitted]). The log's own permit does not cover such a file: the log
    /// may be closed already. A log opened without a gate has nothing to ask and runs it.
    public <T> Result<T> whilePermitted(String writer, Supplier<Result<T>> operation) {
        return permit.map(held -> held.whilePermitted(writer, operation))
                     .or(operation);
    }

    /// Ties `held` to this log, which returns it when it closes. Called once, by [WriterGate], before the log is handed out.
    AppendLog holding(WriterGate.Permit held) {
        permit = some(held);

        return this;
    }

    /// Runs under `writeLock`, `syncLock` and `markerLock` (#2855, #2859): an in-flight write or group commit finishes before
    /// the channel closes, and the close-time force publishes `syncedSeq`, so a commit that runs later resolves from it and touches no file. A commit
    /// the close-time force did not cover is refused by [#forceUpTo] without forcing the closed channel -- which would
    /// fail-stop the log and write its mark beside a log that is gone.
    private void closeLocked() {
        if (released) {
            return;
        }

        released = true;
        if (!closed) {
            forceAtClose();
        }

        Result.lift(CLOSE_FAILED,
                    () -> channel.close())
              .onFailure(cause -> log.warn("AppendLog close issue for {}: {}",
                                           file,
                                           cause.message()));
        tailIndex.close();
    }

    private void forceAtClose() {
        closed = true;
        var interrupted = Thread.interrupted();

        syncFailure.fold(this::closeTimeSync, _ -> unit());
        restoreInterrupt(interrupted);
    }

    /// An interrupted closer would close the channel at the close-time force (`ClosedByInterruptException`) and leave admitted
    /// appends uncommitted, so [#forceAtClose] clears the interrupt around the force and puts it back here (#2539).
    @Contract
    private static void restoreInterrupt(boolean interrupted) {
        if (interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    private Unit closeTimeSync() {
        var target = writtenSeq;
        var covered = lastOffset;
        var coveredEnd = writePosition;
        var startedAt = System.nanoTime();

        Result.lift(CLOSE_FAILED,
                    () -> channel.force(false))
              .onSuccess(_ -> publishSync(target,
                                          covered,
                                          System.nanoTime() - startedAt))
              .onSuccess(_ -> tailIndex.publishThrough(coveredEnd))
              .onFailure(cause -> log.warn("AppendLog close-time fsync issue for {}: {}",
                                           file,
                                           cause.message()));

        return unit();
    }

    public Path path() {
        return file;
    }

    /// Whether the log refuses every later append after a failed fsync, frame write or reopen (see the fail-stop section of the class
    /// doc). Never cleared in this incarnation; a reopen recovers the valid prefix. One volatile read.
    public boolean failStopped() {
        return syncFailure.isPresent();
    }

    /// The refusal [#write] would return for any offset before looking at it: [WalError.General#WAL_CLOSED] when closed, the stored
    /// fail-stop cause when fail-stopped, success otherwise (#2201 A-01: the ordered section checks it before an offset exists). Two
    /// volatile reads, no allocation on success.
    public Result<Unit> writable() {
        return closed
               ? WalError.General.WAL_CLOSED.result()
               : syncFailure.fold(Result::unitResult, Cause::result);
    }

    /// Installs `floor`, the live sealed floor of the offset-order rule (see the class doc, I-04): the highest offset the sealed tier
    /// durably holds for this log's partition, `-1` when nothing is sealed. Read at each write that does not follow `lastOffset`
    /// contiguously, never captured, because the floor rises while the log runs. Installed once by the opener before the first write;
    /// returns this log.
    public AppendLog withSealedFloor(LongSupplier floor) {
        sealedFloor = floor;

        return this;
    }

    /// Installs `guard`, the disk guard of the volume this log is on (#4197, C-STR-Q10): every frame is admitted as an
    /// ordinary write before it is written, and a frame the guard refuses fails with the retryable
    /// [StorageError.StorageFull], unwritten and WITHOUT fail-stopping the log, so the same offset can be written once
    /// there is room. A frame that begins an owner epoch is admitted together with the epoch sidecar's rewrite. The log's own
    /// rewrites -- the compaction's temp file, and the sidecar when no frame goes with it -- are admitted as
    /// [AhseDiskGuard.LogRewrite] (#4212). Without one every write is admitted. Installed once by the opener before the first write; returns
    /// this log.
    public AppendLog withDiskGuard(AhseDiskGuard guard) {
        diskGuard = guard;

        return this;
    }

    /// Installs `listener` as the receiver of this log's fail-stop (#2201 D-01), in place of the sink's
    /// [TornTailSink#failStopped]: an owner that knows what the log holds (a stream partition) reports it under its own subject, and
    /// the instance-level report would only repeat it under a vaguer one. Invoked once, on the transition to fail-stopped, under the
    /// log's sync lock, so it must not block. Installed once by the opener before the first write; returns this log.
    public AppendLog onFailStop(Consumer<Cause> listener) {
        failStopListener = some(listener);

        return this;
    }

    /// Installs `listener` as the receiver of this log's recovery from a fail-stop recorded by an EARLIER open (#2201 D-01): invoked
    /// once, at the first successful group commit of this open, when the open found the log's fail-stop mark ([#failStopMarkOf]).
    /// Never invoked for a log that has no mark. Runs under the log's sync lock, so it must not block. Installed once by the opener
    /// before the first write; returns this log.
    public AppendLog onFailStopRecovered(Runnable listener) {
        failStopRecoveryListener = some(listener);

        return this;
    }

    /// The fail-stop mark of `logFile`: `<name>.failstopped` beside `<name>.wal` (any other log file name gets `.failstopped`
    /// appended), as [EpochHistory#sidecarOf] names the epoch sidecar. Not a log file, so [#logNamesUnder] never lists it.
    static Path failStopMarkOf(Path logFile) {
        var name = logFile.getFileName().toString();
        var stem = name.endsWith(LOG_SUFFIX)
                   ? name.substring(0,
                                    name.length() - LOG_SUFFIX.length())
                   : name;

        return logFile.resolveSibling(stem + ".failstopped");
    }

    /// Last appended offset, or `-1` when the WAL holds no valid record.
    public long lastOffset() {
        return lastOffset;
    }

    /// Highest offset known to be on disk: covered by a successful `force` of this process, the one at open included
    /// (the class doc names what that one does not cover). A record above it may still be only in the page cache, so nothing that relies on the WAL as the
    /// durable copy of a record may do so above this offset (#1234). `-1` when nothing is durable.
    public long durableOffset() {
        return syncedOffset;
    }

    /// Point-in-time observability view (#634-3): live bytes on disk (the write position — a lazy
    /// truncate does not shrink it until compaction), the truncation watermark, the last physical
    /// compaction point, and the group-commit fsync counters. Reads of independently-published
    /// volatiles — values are individually current but NOT one atomic cut, which is the right trade
    /// for a snapshot surface that must add zero cost to the append path. Latency derivations
    /// (mean = totalNanos/count) belong to the reader; this reports the raw accumulators.
    public WalStats stats() {
        return new WalStats(writePosition,
                            lastOffset,
                            truncatedUpto,
                            lastCompactedUpto,
                            fsyncCount,
                            fsyncTotalNanos,
                            fsyncMaxNanos,
                            syncFailure.isPresent());
    }

    /// @param sizeBytes        end of valid data in the file (live bytes; lazy-truncated records
    ///                         still count until compaction reclaims them)
    /// @param lastOffset       last appended offset, `-1` when none
    /// @param truncatedUpto    in-memory discard watermark (`-1` when nothing truncated); resets on
    ///                         crash by design — a reclamation hint, not a durability fact
    /// @param lastCompactedUpto last offset physically reclaimed by a compaction rewrite, `-1` when
    ///                         the file was never compacted
    /// @param fsyncCount       group commits completed since open
    /// @param fsyncTotalNanos  total wall time spent inside `force` since open
    /// @param fsyncMaxNanos    slowest single `force` since open
    /// @param failStopped      the WAL refused further appends after a failed fsync, a failed frame
    ///                         write or a failed post-compaction reopen; publishes on this partition fail until the
    ///                         node restarts (#634-7 operator surface)
    public record WalStats(long sizeBytes,
                           long lastOffset,
                           long truncatedUpto,
                           long lastCompactedUpto,
                           long fsyncCount,
                           long fsyncTotalNanos,
                           long fsyncMaxNanos,
                           boolean failStopped) {}

    // === append path ===
    /// The in-lock `closed` check (#2859) closes the race with a [#close] that completed between [#write]'s entry check and
    /// `writeLock`: the channel is gone, and the frame write would fail-stop the log and write `<log>.failstopped`.
    private Result<Long> writeRecord(long offset, byte[] payload, long timestampMillis) {
        synchronized (writeLock) {
            return closed
                   ? WalError.General.WAL_CLOSED.result()
                   : writeAdmitted(offset, payload, timestampMillis);
        }
    }

    /// Runs under `writeLock`.
    private Result<Long> writeAdmitted(long offset, byte[] payload, long timestampMillis) {
        return admitsOffset(offset)
               ? writeGuarded(offset, payload, timestampMillis)
               : new WalError.OffsetRegression(offset, lastOffset).result();
    }

    /// Runs under `writeLock`. The disk guard's refusal returns before any byte is written and before the fail-stop path.
    private Result<Long> writeGuarded(long offset, byte[] payload, long timestampMillis) {
        return diskGuard.admit(AhseDiskGuard.NORMAL,
                               frameLength(payload))
                        .flatMap(reservation -> reservation.settle(writeNext(offset, payload, timestampMillis)));
    }

    private static long frameLength(byte[] payload) {
        return HEADER_BYTES + (long) payload.length;
    }

    /// The offset-order rule (I-04, class doc), under `writeLock`: `o == lastOffset + 1`, any `o` on an empty log, or
    /// `lastOffset < o <= floor + 1`. The floor supplier is consulted only when the first two do not hold.
    private boolean admitsOffset(long offset) {
        return offset == lastOffset + 1 || (offset > lastOffset && (lastOffset == -1 || offset <= sealedFloor.getAsLong() + 1));
    }

    /// The in-lock `closed` check (#2859), as in [#writeRecord]: a closed log must not rewrite `<log>.epochs`.
    private Result<Long> writeAttributed(long offset,
                                         byte[] payload,
                                         long timestampMillis,
                                         EpochKey key,
                                         EpochOrder order) {
        synchronized (writeLock) {
            return closed
                   ? WalError.General.WAL_CLOSED.result()
                   : writeAttributedAdmitted(offset, payload, timestampMillis, key, order);
        }
    }

    /// Runs under `writeLock`.
    private Result<Long> writeAttributedAdmitted(long offset,
                                                 byte[] payload,
                                                 long timestampMillis,
                                                 EpochKey key,
                                                 EpochOrder order) {
        return admitsOffset(offset)
               ? writeAttributedGuarded(offset, payload, timestampMillis, key, order)
               : new WalError.OffsetRegression(offset, lastOffset).result();
    }

    /// Runs under `writeLock`. Admitted before the epoch entry, so a refused write leaves neither the entry nor the frame.
    /// One reservation covers the frame and, when `key` begins an epoch, the sidecar's rewrite (#4212).
    private Result<Long> writeAttributedGuarded(long offset,
                                                byte[] payload,
                                                long timestampMillis,
                                                EpochKey key,
                                                EpochOrder order) {
        return diskGuard.admit(AhseDiskGuard.NORMAL,
                               frameLength(payload) + newEpochBytes(key, offset))
                        .flatMap(reservation -> reservation.settle(writeEpochThenFrame(offset,
                                                                                       payload,
                                                                                       timestampMillis,
                                                                                       key,
                                                                                       order)));
    }

    /// Runs under `writeLock`, which every writer of the history holds. The bytes [EpochHistory#recordIfNew] will write: none
    /// for the epoch already current.
    private long newEpochBytes(EpochKey key, long startOffset) {
        return epochs.lastKey()
                     .filter(key::equals)
                     .fold(() -> sidecarBytes(epochsWith(key, startOffset)),
                           _ -> 0L);
    }

    private List<EpochStart> epochsWith(EpochKey key, long startOffset) {
        return Stream.concat(epochs.entries().stream(),
                             Stream.of(new EpochStart(key, startOffset)))
                     .toList();
    }

    private List<EpochStart> epochsThrough(long offset) {
        return epochs.entries()
                     .stream()
                     .filter(entry -> entry.startOffset() <= offset)
                     .toList();
    }

    private static long sidecarBytes(List<EpochStart> history) {
        return EpochHistory.encode(history).length;
    }

    /// Runs under `writeLock`. A sidecar rewrite no frame goes with, `next` being the history it leaves (#4212): admitted as the
    /// log's own rewrite before `rewrite` changes anything, and refused with the retryable [StorageError.StorageFull], without
    /// fail-stopping the log. A history that stays as it is writes nothing and asks for nothing.
    private Result<Unit> rewriteEpochs(List<EpochStart> next, Supplier<Result<Unit>> rewrite) {
        return next.size() == epochs.entries()
                                    .size()
               ? rewrite.get()
               : diskGuard.admit(LOG_REWRITE,
                                 sidecarBytes(next))
                          .flatMap(reservation -> reservation.settle(rewrite.get()));
    }

    /// Runs under `writeLock`.
    private Result<Long> writeEpochThenFrame(long offset,
                                             byte[] payload,
                                             long timestampMillis,
                                             EpochKey key,
                                             EpochOrder order) {
        return epochs.recordIfNew(key, offset, order)
                     .onFailure(this::failStopOnEpochWriteFailure)
                     .flatMap(_ -> writeNext(offset, payload, timestampMillis));
    }

    /// Runs under `writeLock`. A refused key wrote nothing and leaves the log writable; only an entry that could
    /// not be made durable fail-stops it.
    private void failStopOnEpochWriteFailure(Cause cause) {
        if (cause instanceof WalError.EpochWriteFailed) {
            failStopOnWriteFailure(cause);
        }
    }

    /// Runs under `writeLock`.
    private Result<Long> writeNext(long offset, byte[] payload, long timestampMillis) {
        var seq = nextSeq + 1;
        var position = writePosition;
        var frame = ByteBuffer.wrap(frameBytes(offset, payload, timestampMillis));

        return writeFrameAt(frame, position).onFailure(this::failStopOnWriteFailure)
                           .onSuccess(_ -> tailIndex.stage(offset, position))
                           .map(_ -> publishWrite(seq,
                                                  offset,
                                                  position + frame.capacity()));
    }

    /// A closed channel (`ClosedChannelException`: an interrupt, an asynchronous close, or a plain close by another operation's
    /// interrupt) is classified by the [#close] intent flag, whatever the subclass (#2539). With [#close] begun it is the stop's
    /// doing: [WalError.General#WAL_CLOSED]. Without it, and for every other fault, the log fail-stops with the detail kept,
    /// falling back to the exception class name, since these exceptions carry a null message.
    private Cause appendFailure(Throwable failure) {
        return closing && failure instanceof ClosedChannelException
               ? WalError.General.WAL_CLOSED
               : new WalError.AppendFailed(Option.option(failure.getMessage()).or(failure.getClass().getSimpleName()));
    }

    private Result<Unit> writeFrameAt(ByteBuffer frame, long position) {
        return Result.lift(this::appendFailure,
                           () -> channel.write(frame, position))
                     .flatMap(written -> requireFullWrite(written,
                                                          frame.capacity()));
    }

    private static Result<Unit> requireFullWrite(int written, int expected) {
        return written == expected
               ? unitResult()
               : new WalError.AppendFailed("short write: %d of %d bytes".formatted(written, expected)).result();
    }

    /// Runs under `writeLock`, and takes `syncLock` — the only guard of `syncFailure` — in the same
    /// writeLock-then-syncLock order `compact` uses.
    private void failStopOnWriteFailure(Cause cause) {
        synchronized (syncLock) {
            refuseClosedOrFailStop(cause);
        }
    }

    /// Runs under `syncLock`. A channel found closed while [#close] is in progress (#2539, [#appendFailure]) is a log that is
    /// closed: it stays refused with `WAL_CLOSED`, with no fail-stop, no error log and no `<log>.failstopped` mark.
    private void refuseClosedOrFailStop(Cause cause) {
        if (cause == WalError.General.WAL_CLOSED) {
            closed = true;
        } else {
            failStop(cause);
        }
    }

    private long publishWrite(long seq, long offset, long newPosition) {
        nextSeq = seq;
        writePosition = newPosition;
        lastOffset = offset;
        writtenSeq = seq;

        return seq;
    }

    private Result<Unit> groupCommit(long mySeq) {
        return syncedSeq >= mySeq
               ? unitResult()
               : forceUpTo(mySeq);
    }

    /// The `syncedSeq` check comes FIRST: an in-flight append whose bytes were covered by an
    /// earlier SUCCESSFUL force may still ack honestly even after a later force failed. Past that,
    /// a recorded fsync failure refuses the commit WITHOUT retrying `force` — a retry can falsely
    /// succeed after the OS dropped the dirty pages (see the fail-stop section of the class doc).
    private Result<Unit> forceUpTo(long mySeq) {
        synchronized (syncLock) {
            return syncedSeq >= mySeq
                   ? unitResult()
                   : closed
                     ? WalError.General.WAL_CLOSED.result()
                     : syncFailure.fold(this::forceAndPublish, Cause::result);
        }
    }

    /// `covered` is read before `force`: every record whose write completed before that read is in the
    /// channel, so the force makes it durable, whatever `writtenSeq` said. `coveredEnd` is read with it for the same reason, and
    /// is the only position the tail index may publish through (C-A2-2).
    private Result<Unit> forceAndPublish() {
        var target = writtenSeq;
        var covered = lastOffset;
        var coveredEnd = writePosition;
        var startedAt = System.nanoTime();

        return Result.lift(this::appendFailure,
                           () -> channel.force(false))
                     .onSuccess(_ -> publishSync(target,
                                                 covered,
                                                 System.nanoTime() - startedAt))
                     .onSuccess(_ -> tailIndex.publishThrough(coveredEnd))
                     .onSuccess(_ -> reportRecoveryOnce())
                     .onFailure(this::refuseClosedOrFailStop);
    }

    /// Runs under `syncLock`, after a successful force: the first one of an open that found the fail-stop mark deletes the mark and
    /// reports the recovery. One volatile read otherwise.
    private void reportRecoveryOnce() {
        if (failStopMarked) {
            failStopMarked = false;
            FileOps.deleteIfExists(failStopMarkOf(file)).onFailure(cause -> log.warn("AppendLog {} could not delete its fail-stop mark: {}",
                                                                                     file,
                                                                                     cause.message()));
            log.info("AppendLog {} accepted a durable write after an earlier fail-stop", file);
            failStopRecoveryListener.onPresent(Runnable::run);
        }
    }

    /// Runs under `syncLock` (the only writer of `syncFailure`). Loud once at the moment of
    /// failure (a failed fsync, frame write or post-compaction reopen); every later append (and
    /// truncate) is refused with the stored cause.
    private void failStop(Cause cause) {
        var first = syncFailure.isEmpty();

        syncFailure = some(new WalError.FailStopped(cause.message(), cause.clientMessage()));
        log.error("AppendLog fail-stopped for {} — appends refused; "
                 + "reopen (node restart) recovers the valid prefix: {}",
                  file,
                  cause.message());
        if (first) {
            markFailStop(cause);
            reportFailStop(cause);
        }
    }

    /// Best-effort: the volume that refused the force may refuse the mark too, and then a restart reports no recovery.
    private void markFailStop(Cause cause) {
        FileOps.writeBytesDurable(failStopMarkOf(file),
                                  cause.message().getBytes(StandardCharsets.UTF_8))
               .onFailure(markFailure -> log.warn("AppendLog {} could not write its fail-stop mark: {}",
                                                  file,
                                                  markFailure.message()));
    }

    /// Once per log: to the installed [#onFailStop] listener when there is one, to the sink otherwise. Two writers that both passed
    /// the health check before the first failure can each fail their frame, so the transition, not the call, is reported.
    private void reportFailStop(Cause cause) {
        failStopListener.onPresent(listener -> listener.accept(cause)).onEmpty(() -> sink.failStopped(file, cause));
    }

    /// Runs under `syncLock` (the only writer of these fields). The timing wraps ONLY the
    /// `force` call — one nanoTime pair per GROUP COMMIT, not per append, so a burst of N
    /// pipelined appends still pays for one measurement (#634-3).
    private void publishSync(long target, long covered, long elapsedNanos) {
        syncedSeq = target;
        syncedOffset = Math.max(syncedOffset, covered);
        fsyncCount = fsyncCount + 1;
        fsyncTotalNanos = fsyncTotalNanos + elapsedNanos;
        fsyncMaxNanos = Math.max(fsyncMaxNanos, elapsedNanos);
    }

    // === replay path ===
    private Result<ByteBuffer> readRegion() {
        return FileOps.readBytes(file).map(AppendLog::wrapBigEndian);
    }

    /// The streaming form of [#scan]: the same validity rules (length frame, then CRC-32 over `offset || timestamp ||
    /// payload`), the same stop at the first torn or corrupt record -- which ends the replay with success only when the last good
    /// offset reaches the promise of `source`, else with `LogDamaged` ([#endAt]). Closes the channel of `source`.
    /// Positional reads through one fixed buffer: a record is
    /// CRC-checked chunk by chunk FIRST, and only a record that passes and is delivered is materialized, so a length that
    /// fits the file but whose CRC is wrong (a flipped bit in a header) never allocates its payload. Imperative I/O leaf, as
    /// [#scanExtent].
    @SuppressWarnings("JBCT-EX-01")
    private Result<Unit> replayScan(ReplaySource source, long afterOffset, Consumer<WalRecord> consumer) throws IOException {
        try (var channel = source.channel()) {
            var chunk = new byte[REPLAY_BUFFER_BYTES];
            var window = ByteBuffer.wrap(chunk);
            var header = ByteBuffer.wrap(chunk, 0, HEADER_BYTES).order(ByteOrder.BIG_ENDIAN);
            var promised = source.promised();
            var position = 0L;
            var last = source.seed();
            var size = channel.size();

            while (size - position >= HEADER_BYTES && readAt(channel, window, HEADER_BYTES, position) == HEADER_BYTES) {
                header.clear();
                var payloadLen = header.getInt();
                var offset = header.getLong();
                var timestampMillis = header.getLong();
                var storedCrc = header.getInt();

                if (payloadLen < 0) {
                    return endAt(file, channel, position, size, last, promised);
                }

                if (payloadLen > size - position - HEADER_BYTES) {
                    return endAt(file, channel, position, size, last, promised);
                }

                var crc = new CRC32();

                crc.update(chunk, 4, CRC_HEADER_BYTES);
                if (!crcOfPayloadAt(channel, window, position + HEADER_BYTES, payloadLen, crc)) {
                    return endAt(file, channel, position, size, last, promised);
                }

                if ((int) crc.getValue() != storedCrc) {
                    return endAt(file, channel, position, size, last, promised);
                }

                if (offset > afterOffset) {
                    var payload = new byte[payloadLen];

                    if (readAt(channel, ByteBuffer.wrap(payload), payloadLen, position + HEADER_BYTES) != payloadLen) {
                        return endAt(file, channel, position, size, last, promised);
                    }

                    consumer.accept(new WalRecord(offset, timestampMillis, payload));
                }

                position += HEADER_BYTES + payloadLen;
                last = offset;
            }

            return endAt(file, channel, position, size, last, promised);
        }
    }

    /// The scan of [#readRange]. Imperative I/O leaf, as [#replayScan]; its one refusal is returned, not thrown.
    @SuppressWarnings("JBCT-EX-01")
    private static Result<RangePage> rangeScan(Path file,
                                               long fromOffset,
                                               int maxRecords,
                                               long startPosition,
                                               long processPromise,
                                               Supplier<Result<Unit>> endWindowProbe) throws IOException {
        var chunk = new byte[REPLAY_BUFFER_BYTES];
        var window = ByteBuffer.wrap(chunk);
        var header = ByteBuffer.wrap(chunk, 0, HEADER_BYTES).order(ByteOrder.BIG_ENDIAN);
        var records = new ArrayList<WalRecord>();
        var position = startPosition;
        var last = startPosition == 0
                   ? -1L
                   : fromOffset - 1;

        try (var channel = FileChannel.open(file, StandardOpenOption.READ)) {
            var size = channel.size();

            while (records.size() < maxRecords && size - position >= HEADER_BYTES) {
                if (readAt(channel, window, HEADER_BYTES, position) != HEADER_BYTES) {
                    break;
                }

                header.clear();
                var payloadLen = header.getInt();
                var offset = header.getLong();
                var timestampMillis = header.getLong();
                var storedCrc = header.getInt();

                if (payloadLen < 0 || payloadLen > size - position - HEADER_BYTES) {
                    break;
                }

                var crc = new CRC32();

                crc.update(chunk, 4, CRC_HEADER_BYTES);
                if (!crcOfPayloadAt(channel, window, position + HEADER_BYTES, payloadLen, crc) || (int) crc.getValue() != storedCrc) {
                    break;
                }

                if (offset >= fromOffset) {
                    var payload = new byte[payloadLen];

                    if (readAt(channel, ByteBuffer.wrap(payload), payloadLen, position + HEADER_BYTES) != payloadLen) {
                        break;
                    }

                    records.add(new WalRecord(offset, timestampMillis, payload));
                }

                position += HEADER_BYTES + payloadLen;
                last = offset;
            }

            var page = new RangePage(List.copyOf(records), position);

            return records.size() == maxRecords
                   ? success(page)
                   : rangeEnd(file, channel, page, size, last, processPromise, endWindowProbe);
        }
    }

    private static Result<RangePage> rangeEnd(Path file,
                                              FileChannel scanned,
                                              RangePage page,
                                              long size,
                                              long last,
                                              long processPromise,
                                              Supplier<Result<Unit>> endWindowProbe) {
        return endWindowProbe.get()
                             .flatMap(_ -> endAt(file,
                                                 scanned,
                                                 page.endPosition(),
                                                 size,
                                                 last,
                                                 processPromise))
                             .map(_ -> page);
    }

    /// The one end decision of every AppendLog reader (C-A2-5): a reader of WAL file `file` may end an answer after record
    /// `lastGood` (the last good offset; `-1` when none) without failing only if `lastGood` reaches every promise on the file --
    /// `processPromise`, the highest record offset the caller's process has published as durable, and the offset of the last
    /// tail-index entry the WAL confirms within the first `fileBytes` bytes, the size the reader scanned up to. Any other end is
    /// [WalError.LogDamaged] at `stopPosition` of `fileBytes`. Both promises
    /// are compared by record offset; a bad frame's own offset is never read from its bytes. `processPromise` covers only offsets
    /// above the compaction point ([#promisedHead]), `-1` when the caller has published nothing.
    ///
    /// The hint is read only when `processPromise` has not already decided: a sidecar that cannot be read is no hint, a WAL that
    /// cannot be read fails with [FileError.ReadFailed]. A scan that fills its page is not an end and does not come here.
    ///
    /// This form confirms the hint in the file now at `file`: for a caller no append or compaction can overlap (open, or under
    /// `writeLock`). A scan that a live writer can overlap passes the channel it read.
    static Result<Unit> endAt(Path file, long stopPosition, long fileBytes, long lastGood, long processPromise) {
        return endAt(file, stopPosition, fileBytes, lastGood, processPromise, entry -> frameEndIn(file, entry));
    }

    /// [#endAt] for a scan of `scanned` that a live writer can overlap (#4410): the hint is loaded after the scan, so it may name a
    /// frame appended after `fileBytes` was taken, or a frame of the compacted file that has since replaced the one scanned. It is
    /// confirmed in `scanned` itself, never in the file now at `file`, and neither kind says anything about this scan.
    private static Result<Unit> endAt(Path file,
                                      FileChannel scanned,
                                      long stopPosition,
                                      long fileBytes,
                                      long lastGood,
                                      long processPromise) {
        return endAt(file, stopPosition, fileBytes, lastGood, processPromise, entry -> frameEndOf(file, scanned, entry));
    }

    private static Result<Unit> endAt(Path file,
                                      long stopPosition,
                                      long fileBytes,
                                      long lastGood,
                                      long processPromise,
                                      Fn1<Result<Long>, TailIndex.Entry> frameEnd) {
        return lastGood < processPromise
               ? damagedAt(file, stopPosition, fileBytes)
               : confirmedHintOffset(file, fileBytes, frameEnd).flatMap(hint -> endBelowHint(file,
                                                                                             stopPosition,
                                                                                             fileBytes,
                                                                                             lastGood,
                                                                                             hint));
    }

    private static Result<Unit> endBelowHint(Path file, long stopPosition, long fileBytes, long lastGood, long hint) {
        return lastGood < hint
               ? damagedAt(file, stopPosition, fileBytes)
               : unitResult();
    }

    private static Result<Unit> damagedAt(Path file, long stopPosition, long fileBytes) {
        return new WalError.LogDamaged(file, stopPosition, fileBytes).result();
    }

    /// The offset of the last entry of the tail-index sidecar of `file` when its WAL frame decodes with a valid CRC and carries
    /// exactly the entry's offset (open's `hintHolds`), else `-1`: an entry the WAL does not confirm is not walked back from. One
    /// that is confirmed but ends above `fileBytes` shows that the file has grown since that size was taken, and the last entry
    /// whose frame ends within it is asked instead.
    private static Result<Long> confirmedHintOffset(Path file,
                                                    long fileBytes,
                                                    Fn1<Result<Long>, TailIndex.Entry> frameEnd) {
        var loaded = TailIndex.load(file);

        return confirmedWithin(loaded, loaded.hint(), fileBytes, frameEnd);
    }

    /// At most three frames are decoded: the newest entry, the last that starts below `fileBytes`, and, when that one straddles it,
    /// the entry before.
    private static Result<Long> confirmedWithin(TailIndex.Loaded loaded,
                                                Option<TailIndex.Entry> hint,
                                                long fileBytes,
                                                Fn1<Result<Long>, TailIndex.Entry> frameEnd) {
        return hint.fold(() -> Result.success(-1L),
                         entry -> frameEnd.apply(entry)
                                          .flatMap(end -> end > fileBytes
                                                          ? confirmedWithin(loaded,
                                                                            loaded.hintBelow(Math.min(entry.filePos(),
                                                                                                      fileBytes)),
                                                                            fileBytes,
                                                                            frameEnd)
                                                          : Result.success(confirmedOffset(entry, end))));
    }

    private static long confirmedOffset(TailIndex.Entry entry, long frameEnd) {
        return frameEnd == NO_FRAME
               ? -1L
               : entry.offset();
    }

    private static Result<Long> frameEndIn(Path file, TailIndex.Entry entry) {
        return Result.lift(t -> new FileError.ReadFailed(file,
                                                         String.valueOf(t.getMessage())),
                           () -> openedFrameEnd(file, entry));
    }

    private static Result<Long> frameEndOf(Path file, FileChannel scanned, TailIndex.Entry entry) {
        return Result.lift(t -> new FileError.ReadFailed(file,
                                                         String.valueOf(t.getMessage())),
                           () -> frameEnd(scanned, entry));
    }

    /// What this log promises a reader of its WAL file: the last appended offset, or `-1` when compaction has emptied the file or
    /// nothing was appended (`lastOffset` is not above `lastCompactedUpto`). The one formula for the process promise -- the
    /// live readers ([#replay], the cut, compaction) pass it as `processPromise`, and the next lane passes it as the release value
    /// of a reader that holds no log (C-A2-5-R1).
    public long promisedHead() {
        return lastOffset > lastCompactedUpto
               ? lastOffset
               : -1L;
    }

    /// [#frameEnd]'s answer when there is no such frame.
    private static final long NO_FRAME = -1L;

    @SuppressWarnings("JBCT-EX-01")
    private static long openedFrameEnd(Path file, TailIndex.Entry entry) throws IOException {
        try (var channel = FileChannel.open(file, StandardOpenOption.READ)) {
            return frameEnd(channel, entry);
        }
    }

    /// The position behind the frame at `entry.filePos()` when that frame is whole inside the file, has a valid CRC and carries
    /// exactly `entry.offset()`, else [#NO_FRAME]. Imperative I/O leaf, as [#replayScan].
    @SuppressWarnings("JBCT-EX-01")
    private static long frameEnd(FileChannel channel, TailIndex.Entry entry) throws IOException {
        var chunk = new byte[REPLAY_BUFFER_BYTES];
        var window = ByteBuffer.wrap(chunk);
        var header = ByteBuffer.wrap(chunk, 0, HEADER_BYTES).order(ByteOrder.BIG_ENDIAN);
        var at = entry.filePos();
        var size = channel.size();

        if (at < 0 || size - at < HEADER_BYTES || readAt(channel, window, HEADER_BYTES, at) != HEADER_BYTES) {
            return NO_FRAME;
        }

        var payloadLen = header.getInt();
        var offset = header.getLong();

        header.getLong();
        var storedCrc = header.getInt();
        var crc = new CRC32();

        crc.update(chunk, 4, CRC_HEADER_BYTES);

        return payloadLen >= 0 && payloadLen <= size - at - HEADER_BYTES && offset == entry.offset() && crcOfPayloadAt(channel,
                                                                                                                       window,
                                                                                                                       at + HEADER_BYTES,
                                                                                                                       payloadLen,
                                                                                                                       crc) && (int) crc.getValue() == storedCrc
               ? at + HEADER_BYTES + payloadLen
               : NO_FRAME;
    }

    @SuppressWarnings("JBCT-EX-01")
    private static boolean crcOfPayloadAt(FileChannel channel,
                                          ByteBuffer window,
                                          long from,
                                          int payloadLen,
                                          CRC32 crc) throws IOException {
        var done = 0;

        while (done < payloadLen) {
            var want = Math.min(payloadLen - done, window.capacity());

            if (readAt(channel, window, want, from + done) != want) {
                return false;
            }

            crc.update(window.array(), 0, want);
            done += want;
        }

        return true;
    }

    /// Reads `length` bytes into the start of `window` from `position`; fewer only at the end of the file.
    @SuppressWarnings("JBCT-EX-01")
    private static int readAt(FileChannel channel, ByteBuffer window, int length, long position) throws IOException {
        var read = 0;

        window.clear().limit(length);
        while (window.hasRemaining() && read >= 0) {
            read = channel.read(window, position + window.position());
        }

        return window.position();
    }

    // === truncate / compaction path ===
    private Result<Unit> advanceWatermark(long uptoOffset, Supplier<Result<Unit>> compaction) {
        truncatedUpto = Math.max(truncatedUpto, uptoOffset);

        return shouldCompact()
               ? compaction.get()
               : unitResult();
    }

    /// One log at a time reclaims on a volume short of space (#4212). FER while another holds the turn: this compaction is skipped as a refused
    /// one is, and a later truncate tries again. The turn is taken and ended outside the log's locks.
    private Result<Unit> compactInOwnTurn() {
        return diskGuard.tryReclaimTurn()
                        .fold(Result::unitResult,
                              turn -> turn.endWith(compact()));
    }

    private Result<Unit> compactInTurn(AhseDiskGuard.ReclaimTurn turn) {
        return turn.isHeldOn(diskGuard)
               ? compact()
               : compactInOwnTurn();
    }

    /// The size threshold saves rewrites, not space, so it is dropped while the volume is short of space (#4212): many logs below it would
    /// hold what their truncates discarded for good.
    private boolean shouldCompact() {
        return truncatedUpto > lastCompactedUpto && (writePosition >= COMPACTION_THRESHOLD_BYTES || diskGuard.isShort());
    }

    /// The in-lock `syncFailure` check (not just `truncate`'s entry check) is what closes the
    /// race: fail-stop is only ever recorded under `syncLock`, so a poison landing after the entry
    /// check but before these locks is still seen here — race-free by mutual exclusion.
    private Result<Unit> compact() {
        synchronized (writeLock) {
            synchronized (syncLock) {
                return closed
                       ? WalError.General.WAL_CLOSED.result()
                       : syncFailure.fold(() -> rewriteSurvivors(truncatedUpto), Cause::result);
            }
        }
    }

    private Result<Unit> rewriteSurvivors(long uptoOffset) {
        var layout = new ArrayList<TailIndex.Entry>();

        return survivorBytes(uptoOffset, layout).flatMap(survivors -> swapInAdmitted(survivors, layout, uptoOffset));
    }

    /// The disk guard admits the survivors, the bytes the temp file will hold, before the file exists (#4212); they are given
    /// back when the swap fails. FER on a refusal: the compaction is skipped and the truncate succeeds as the lazy watermark it is
    /// below the threshold. Nothing was written, the log stays usable, and `lastCompactedUpto` has not moved, so the next
    /// truncate tries again.
    private Result<Unit> swapInAdmitted(byte[] survivors, List<TailIndex.Entry> layout, long uptoOffset) {
        return diskGuard.admit(LOG_REWRITE, survivors.length)
                        .fold(this::skipCompaction,
                              reservation -> reservation.settle(fencedSwapIn(survivors, layout, uptoOffset)));
    }

    /// A temp file a crash left behind holds room the next attempt needs, so it goes here too.
    private Result<Unit> skipCompaction(Cause refusal) {
        log.debug("Compaction of {} skipped, a later truncate retries it: {}", file, refusal.message());

        return success(discardTemp());
    }

    /// FER: a temp file that cannot be deleted costs its room until the next compaction overwrites it, and is reported.
    private Unit discardTemp() {
        return FileOps.deleteIfExists(tempPath())
                      .onFailure(cause -> log.warn("Compaction temp file {} could not be deleted: {}",
                                                   tempPath(),
                                                   cause.message()))
                      .mapToUnit()
                      .or(unit());
    }

    private Result<byte[]> survivorBytes(long uptoOffset, List<TailIndex.Entry> layout) {
        return readRegion().flatMap(buf -> collectSurvivors(buf, uptoOffset, layout));
    }

    /// #4190: compaction moves every frame, so to an instance read it is a cut. The generation is odd from before the rename until
    /// after the reopen, and a read whose scan overlaps any of it answers [WalError.CutRaced] from [#checkCutGeneration], the one
    /// place that decides.
    private Result<Unit> fencedSwapIn(byte[] survivors, List<TailIndex.Entry> layout, long uptoOffset) {
        bumpCutGeneration();

        return swapIn(survivors, layout, uptoOffset).onFailure(_ -> discardTemp())
                     .onResultRun(this::bumpCutGeneration);
    }

    /// C-A2-1 enforcer 3: the sidecar becomes the index of the compacted file once that file is synced and BEFORE the rename makes
    /// it the log. A stop between the two leaves the new index beside the old file; recovery's exact-offset check ([#hintHolds])
    /// rejects it there and scans the whole log: a survivor keeps its position only when nothing below it was dropped, and then
    /// both layouts agree at it. A failed rename keeps the old file, so the index of the new layout is cleared at once (BER: the inverse of the
    /// rebuild, back to an index that names no frame of the wrong file; the compaction still fails with the rename's cause).
    private Result<Unit> swapIn(byte[] survivors, List<TailIndex.Entry> layout, long uptoOffset) {
        return writeTempSynced(survivors).onSuccess(_ -> tailIndex.rebuild(layout))
                              .flatMap(_ -> swapWindowProbe.get())
                              .flatMap(_ -> renameDurably().onFailure(_ -> tailIndex.clear()))
                              .flatMap(_ -> swapWindowProbe.get())
                              .flatMap(_ -> reopenAfterCompaction(survivors.length, uptoOffset))
                              .flatMap(_ -> swapWindowProbe.get());
    }

    private Result<Unit> writeTempSynced(byte[] survivors) {
        return Result.lift(TRUNCATE_FAILED, () -> writeSynced(tempPath(), survivors));
    }

    /// The rename is durable only once the directory is forced, and it must be before the first append into the new file can
    /// be acknowledged: the caller holds `writeLock` and `syncLock`. A failed force fail-stops, as a failed reopen does: the
    /// path names the new file while the disk may still name the old one, and a retried force can report success without
    /// writing what the failed one lost. The synced marks do not move, so a pending commit is refused. Both files hold every
    /// acknowledged record above the compaction point.
    private Result<Unit> renameDurably() {
        return renameTempOverFile().flatMap(_ -> forceEntry().onFailure(this::failStop));
    }

    private Result<Unit> renameTempOverFile() {
        return Result.lift(TRUNCATE_FAILED,
                           () -> Files.move(tempPath(),
                                            file,
                                            StandardCopyOption.REPLACE_EXISTING,
                                            StandardCopyOption.ATOMIC_MOVE))
                     .mapToUnit();
    }

    /// Runs under `syncLock` (via `compact`). A failed reopen would otherwise leave a ZOMBIE — a
    /// closed channel on an instance that is neither closed nor fail-stopped — so the reopen
    /// failure fail-stops the instance immediately and loudly.
    private Result<Unit> reopenAfterCompaction(int newSize, long uptoOffset) {
        return Result.lift(TRUNCATE_FAILED,
                           () -> channel.close())
                     .flatMap(_ -> openChannel(file))
                     .onFailure(this::failStop)
                     .map(reopened -> installCompacted(reopened, newSize, uptoOffset));
    }

    private Unit installCompacted(FileChannel reopened, int newSize, long uptoOffset) {
        channel = reopened;
        writePosition = newSize;
        advanceSynced(lastOffset);
        lastCompactedUpto = uptoOffset;

        return unit();
    }

    private Path tempPath() {
        return file.resolveSibling(file.getFileName() + ".compact");
    }

    // === open / recovery ===
    private static Result<AppendLog> recover(Path file,
                                             TornTailSink sink,
                                             Fn2<Result<Unit>, Path, byte[]> sidecarWriter,
                                             Fn2<Result<Unit>, Path, byte[]> markerWriter,
                                             long processPromise) {
        return openChannel(file).flatMap(channel -> closingOnFailure(() -> closeQuietly(file, channel),
                                                                     () -> recoverFrom(file,
                                                                                       channel,
                                                                                       sink,
                                                                                       sidecarWriter,
                                                                                       markerWriter,
                                                                                       processPromise)));
    }

    /// The epoch history is loaded before the torn tail is cut: a sidecar that cannot be read refuses the
    /// open with the log file untouched -- the ranking it feeds cannot be trusted, and
    /// an operator must look before anything is discarded.
    private static Result<AppendLog> recoverFrom(Path file,
                                                 FileChannel channel,
                                                 TornTailSink sink,
                                                 Fn2<Result<Unit>, Path, byte[]> sidecarWriter,
                                                 Fn2<Result<Unit>, Path, byte[]> markerWriter,
                                                 long processPromise) {
        return EpochHistory.load(file, sidecarWriter).flatMap(history -> recoverWith(file,
                                                                                     channel,
                                                                                     sink,
                                                                                     history,
                                                                                     AckedMarker.load(file,
                                                                                                      markerWriter,
                                                                                                      FileOps::writeBytes),
                                                                                     processPromise));
    }

    private static Result<AppendLog> recoverWith(Path file,
                                                 FileChannel channel,
                                                 TornTailSink sink,
                                                 EpochHistory history,
                                                 AckedMarker acked,
                                                 long processPromise) {
        var loaded = TailIndex.load(file);

        return recoveredExtent(file, loaded, processPromise).onSuccess(recovered -> reportTornTail(file, recovered, sink))
                              .flatMap(recovered -> truncateAndBuild(file,
                                                                     channel,
                                                                     new ScanResult(recovered.validEnd(),
                                                                                    recovered.lastOffset()),
                                                                     history,
                                                                     acked,
                                                                     TailIndex.open(file,
                                                                                    loaded,
                                                                                    recovered.validEnd(),
                                                                                    recovered.hinted()),
                                                                     sink));
    }

    /// E1 (C-A2-1): the extent of the log, from the last valid index entry when the WAL confirms it, else from byte 0. A hint
    /// the WAL does not confirm -- past the end of the file, not at a frame, a frame that fails its CRC or carries another
    /// offset -- is not walked back from: the full scan is always correct, so it is the conservative side. Bytes below a confirmed
    /// hint are not read, so damage there stays in the file (E2) instead of being cut.
    private static Result<Recovered> recoveredExtent(Path file, TailIndex.Loaded loaded, long processPromise) {
        return loaded.hint()
                     .fold(() -> fullExtent(file, processPromise),
                           entry -> hintedExtent(file, entry, processPromise).onFailure(cause -> log.info("Tail index of {} is not used, scanning the whole log: {}",
                                                                                                          file,
                                                                                                          cause.message()))
                                                .orElse(() -> fullExtent(file, processPromise)));
    }

    private static Result<Recovered> hintedExtent(Path file, TailIndex.Entry entry, long processPromise) {
        return TailIndex.tailOf(file,
                                entry.filePos())
                        .flatMap(tail -> confirmedHint(file, entry, tail, processPromise));
    }

    private static Result<Recovered> confirmedHint(Path file, TailIndex.Entry entry, byte[] tail, long processPromise) {
        var first = new AtomicLong(-1);
        var scanned = scan(wrapBigEndian(tail),
                           Long.MIN_VALUE,
                           record -> first.compareAndSet(-1, record.offset()));

        return hintHolds(entry, first.get(), scanned)
               ? endOfTail(file, entry, tail, scanned, processPromise).map(_ -> Recovered.recovered(entry.filePos() + scanned.validEnd(),
                                                                                                    scanned.lastOffset(),
                                                                                                    entry.filePos() + tail.length,
                                                                                                    true))
               : Causes.cause("no frame for offset %d at byte %d".formatted(entry.offset(), entry.filePos())).<Recovered> result();
    }

    /// Where the scan of a confirmed hint's tail ended, at the tail's end or at a bad frame inside it: the one end decision
    /// ([#endAt]). The tail's first record is the hint's, so `lastOffset` is at or above the hint and only a promise above it makes
    /// this damage; otherwise it is the torn end that open cuts.
    private static Result<Unit> endOfTail(Path file,
                                          TailIndex.Entry entry,
                                          byte[] tail,
                                          ScanResult scanned,
                                          long processPromise) {
        return endAt(file,
                     entry.filePos() + scanned.validEnd(),
                     entry.filePos() + tail.length,
                     scanned.lastOffset(),
                     processPromise);
    }

    /// The WAL frame at the hint decoded with a valid CRC (`scan` found one) AND carries exactly the hinted offset.
    private static boolean hintHolds(TailIndex.Entry entry, long firstOffset, ScanResult scanned) {
        return scanned.validEnd() > 0 && firstOffset == entry.offset();
    }

    private static Result<Recovered> fullExtent(Path file, long processPromise) {
        return FileOps.readBytes(file)
                      .map(AppendLog::extentOf)
                      .flatMap(extent -> endAt(file,
                                               extent.validBytes(),
                                               extent.fileBytes(),
                                               extent.headOffset(),
                                               processPromise).map(_ -> fullyScanned(extent)));
    }

    private static Recovered fullyScanned(LogExtent extent) {
        return Recovered.recovered(extent.validBytes(), extent.headOffset(), extent.fileBytes(), false);
    }

    private static void closeQuietly(Path file, FileChannel channel) {
        Result.lift(CLOSE_FAILED, channel::close).onFailure(cause -> log.warn("AppendLog close issue for {}: {}",
                                                                              file,
                                                                              cause.message()));
    }

    /// #1569 A10: cutting a torn tail discards bytes, so it is never silent -- a WARN naming the log, the
    /// byte range cut and the last valid offset, and the same fact to `sink`, which the node turns into a
    /// cluster event. The WARN is written here, first and unconditionally, so a sink only emits.
    private static void reportTornTail(Path file, Recovered recovered, TornTailSink sink) {
        if (recovered.fileBytes() > recovered.validEnd()) {
            var torn = new TornTail(file, recovered.validEnd(), recovered.fileBytes(), recovered.lastOffset());

            log.warn("{}", torn.message());
            sink.accept(torn);
        }
    }

    private static Result<AppendLog> truncateAndBuild(Path file,
                                                      FileChannel channel,
                                                      ScanResult result,
                                                      EpochHistory history,
                                                      AckedMarker acked,
                                                      TailIndex tailIndex,
                                                      TornTailSink sink) {
        return Result.lift(t -> new WalError.OpenFailed(file,
                                                        t.getMessage()),
                           () -> channel.truncate(result.validEnd()))
                     .map(_ -> new AppendLog(file,
                                             channel,
                                             result.validEnd(),
                                             result.lastOffset(),
                                             history,
                                             acked,
                                             tailIndex,
                                             sink));
    }

    /// The scan read through the page cache, so a record a dead process wrote and never forced is found like any other. Forces
    /// the cut file and then the directory entries naming it (a process may have died between a rename or a mkdir and its
    /// directory force) before any offset is published and before the log is handed out.
    private Result<AppendLog> forceRecovered(Path walBase) {
        return forced(file, this::forceFile).flatMap(_ -> forceEntriesUpTo(file.getParent().normalize(),
                                                                           walBase.toAbsolutePath().normalize()))
                     .onSuccess(_ -> advanceSynced(lastOffset))
                     .map(_ -> this);
    }

    private Result<Unit> forceEntriesUpTo(Path directory, Path walBase) {
        return forced(directory, () -> FileOps.forceDirectory(directory)).flatMap(_ -> directory.equals(walBase)
                                                                                       ? unitResult()
                                                                                       : forceEntriesUpTo(directory.getParent(),
                                                                                                          walBase));
    }

    private Result<Unit> forceFile() {
        return Result.lift(t -> new WalError.OpenFailed(file, t.getMessage()),
                           () -> channel.force(true));
    }

    private Result<Unit> forceEntry() {
        var directory = file.getParent();

        return forced(directory, () -> FileOps.forceDirectory(directory));
    }

    private Result<Unit> forced(Path target, Supplier<Result<Unit>> force) {
        return forceSeam.apply(this, target, force);
    }

    /// Runs under `syncLock`, or before the log is handed out. The one place the synced offset and sequence advance together
    /// when a whole file was forced: at open, after a suffix cut and after a compaction.
    private void advanceSynced(long coveredOffset) {
        syncedOffset = coveredOffset;
        syncedSeq = writtenSeq;
    }

    private static Result<FileChannel> openChannel(Path file) {
        return Result.lift(t -> new WalError.OpenFailed(file, t.getMessage()),
                           () -> FileChannel.open(file,
                                                  StandardOpenOption.CREATE,
                                                  StandardOpenOption.READ,
                                                  StandardOpenOption.WRITE));
    }

    // === framing / scan helpers ===
    /// Scan `buf` in record order, invoking `consumer` for each VALID record whose
    /// `offset > afterOffset`. Returns the byte offset just past the last fully-valid record and
    /// that record's offset; stops at the first torn/CRC boundary without throwing.
    private static ScanResult scan(ByteBuffer buf, long afterOffset, Consumer<WalRecord> consumer) {
        var validEnd = 0L;
        var lastOffset = -1L;

        while (buf.remaining() >= HEADER_BYTES) {
            var recordStart = buf.position();
            var payloadLen = buf.getInt();
            var offset = buf.getLong();
            var timestampMillis = buf.getLong();
            var storedCrc = buf.getInt();

            if (payloadLen < 0 || payloadLen > buf.remaining()) {
                buf.position(recordStart);
                break;
            }

            var payload = new byte[payloadLen];

            buf.get(payload);
            if (crc32(offset, timestampMillis, payload) != storedCrc) {
                buf.position(recordStart);
                break;
            }

            validEnd = buf.position();
            lastOffset = offset;
            if (offset > afterOffset) {
                consumer.accept(new WalRecord(offset, timestampMillis, payload));
            }
        }

        return new ScanResult(validEnd, lastOffset);
    }

    /// Runs under `writeLock`. As [#keptPrefix]: a file with damage left below the tail-index hint (E2) is not compacted, because
    /// the survivors would end at the damage and the rewrite would silently drop every record above it.
    /// Each survivor's frame lands at the compacted file's current length, which is where `layout` records it when it is the first
    /// to start in a new 64 KiB span (the writer's own rule, [TailIndex#stage]).
    private Result<byte[]> collectSurvivors(ByteBuffer buf, long uptoOffset, List<TailIndex.Entry> layout) {
        var out = new ByteArrayOutputStream();
        var scanned = scan(buf, uptoOffset, record -> copySurvivor(out, layout, record));

        return endedAt(buf, scanned).map(_ -> out.toByteArray());
    }

    private static Unit copySurvivor(ByteArrayOutputStream out, List<TailIndex.Entry> layout, WalRecord record) {
        TailIndex.addSpanStart(layout, record.offset(), out.size());
        out.writeBytes(frameBytes(record.offset(), record.payload(), record.timestampMillis()));

        return unit();
    }

    private static byte[] frameBytes(long offset, byte[] payload, long timestampMillis) {
        var buf = ByteBuffer.allocate(HEADER_BYTES + payload.length).order(ByteOrder.BIG_ENDIAN);

        buf.putInt(payload.length);
        buf.putLong(offset);
        buf.putLong(timestampMillis);
        buf.putInt(crc32(offset, timestampMillis, payload));
        buf.put(payload);

        return buf.array();
    }

    private static int crc32(long offset, long timestampMillis, byte[] payload) {
        var header = ByteBuffer.allocate(CRC_HEADER_BYTES).order(ByteOrder.BIG_ENDIAN);

        header.putLong(offset);
        header.putLong(timestampMillis);
        var crc = new CRC32();

        crc.update(header.array());
        crc.update(payload);

        return (int) crc.getValue();
    }

    private static ByteBuffer wrapBigEndian(byte[] bytes) {
        return ByteBuffer.wrap(bytes).order(ByteOrder.BIG_ENDIAN);
    }

    /// Open a fresh temp file, write `data` in full and `force(true)` it before the caller renames
    /// it over the live WAL — so a crash during compaction can never expose a half-written file.
    /// Suppressed: open+write+fsync+close is a cohesive I/O leaf with no single-op equivalent, and
    /// try-with-resources guarantees the channel is closed even if `force` fails (resource safety a
    /// hand-composed `Result` chain could not provide). Matches the codebase's `readStreamBytes`
    /// idiom for unavoidable imperative I/O leaves.
    @SuppressWarnings("JBCT-EX-01")
    private static Unit writeSynced(Path path, byte[] data) throws IOException {
        try (var channel = FileChannel.open(path,
                                            StandardOpenOption.CREATE,
                                            StandardOpenOption.WRITE,
                                            StandardOpenOption.TRUNCATE_EXISTING)) {
            var buf = ByteBuffer.wrap(data);

            while (buf.hasRemaining()) {
                channel.write(buf);
            }

            channel.force(true);
        }

        return unit();
    }

    private static final String LOG_SUFFIX = ".wal";

    /// The names of the logs under `root`, as an [Opener] takes them (`<dir>/<name>`, no suffix), sorted; empty when `root` does not
    /// exist. READ-ONLY: files are listed and none is opened.
    static Result<List<String>> logNamesUnder(Path root) {
        return FileOps.exists(root)
               ? FileOps.walk(root, AppendLog::isLogFile).map(files -> logNames(root, files))
               : success(List.of());
    }

    private static boolean isLogFile(Path path) {
        return FileOps.isRegularFile(path) && path.getFileName()
                                                  .toString()
                                                  .endsWith(LOG_SUFFIX);
    }

    private static List<String> logNames(Path root, List<Path> files) {
        return files.stream()
                    .map(file -> root.relativize(file)
                                     .toString())
                    .map(relative -> relative.substring(0,
                                                        relative.length() - LOG_SUFFIX.length()))
                    .sorted()
                    .toList();
    }

    /// Opens a log by name: [StorageInstance#openLog] is the production opener, so a caller holding one
    /// never learns where the storage instance keeps its logs.
    @FunctionalInterface
    public interface Opener {
        /// Opens log `name` for a caller whose process has published `processPromise`, the highest record offset it has acknowledged
        /// as durable for this log ([AppendLog#NO_HELD_BOUND] for none): a log that holds less fails [WalError.LogDamaged] (C-A2-5).
        Result<AppendLog> open(String name, long processPromise);

        /// [#open(String, long)] at boot, before this process has published anything for the log.
        default Result<AppendLog> open(String name) {
            return open(name, NO_HELD_BOUND);
        }

        /// The extent of log `name`, READ-ONLY ([AppendLog#inspect]): nothing is opened, recovered or cut,
        /// so it is safe beside a materialization of the same log. `processPromise` is as in [#open(String, long)]. An opener
        /// with no way to look refuses, and the caller must treat that as "unknown", never as an empty log.
        default Result<LogExtent> inspect(String name, long processPromise) {
            return StorageError.InspectUnsupported.inspectUnsupported(name).result();
        }

        /// [#inspect(String, long)] at boot, before this process has published anything for the log.
        default Result<LogExtent> inspect(String name) {
            return inspect(name, NO_HELD_BOUND);
        }

        /// The names of the logs this opener can open, READ-ONLY: files are listed and none is opened or recovered. An opener with no way
        /// to list refuses, and the caller must treat that as "unknown", never as "none".
        default Result<List<String>> listLogs() {
            return StorageError.LogsUnsupported.logsUnsupported("opener").result();
        }

        /// A page of log `name`, READ-ONLY ([AppendLog#readRange], #1759): nothing is opened, recovered or cut, so it is
        /// safe beside a materialization of the same log. `heldBound` is the highest offset the caller has acknowledged as
        /// durable ([AppendLog#NO_HELD_BOUND] for none); a log that holds less, or is not there, fails [WalError.LogDamaged] (C-A2-5). An opener
        /// with no way to look refuses.
        default Result<RangePage> readRange(String name,
                                            long fromOffset,
                                            int maxRecords,
                                            long startPosition,
                                            long heldBound) {
            return StorageError.InspectUnsupported.inspectUnsupported(name).result();
        }

        /// The owner-epoch history of log `name`, READ-ONLY ([AppendLog#readEpochHistory], #1759). An opener with no way to
        /// look refuses, and the caller must treat that as "unknown", never as an empty history.
        default Result<List<EpochStart>> readEpochHistory(String name) {
            return StorageError.InspectUnsupported.inspectUnsupported(name).result();
        }

        /// A view of this opener whose [#open(String, long)] raises the caller's promise to what `promiseOf` says this process has
        /// promised for the log of that name (C-A2-5-R1): the opener of a path that holds no live log, so every open of it carries R(F)
        /// without each caller knowing it. Every other operation is this opener's own.
        default Opener promising(ToLongFunction<String> promiseOf) {
            var delegate = this;

            return new Opener() {
                @Override
                public Result<AppendLog> open(String name, long processPromise) {
                    return delegate.open(name,
                                         Math.max(processPromise, promiseOf.applyAsLong(name)));
                }

                @Override
                public Result<LogExtent> inspect(String name, long processPromise) {
                    return delegate.inspect(name, processPromise);
                }

                @Override
                public Result<List<String>> listLogs() {
                    return delegate.listLogs();
                }

                @Override
                public Result<RangePage> readRange(String name,
                                                   long fromOffset,
                                                   int maxRecords,
                                                   long startPosition,
                                                   long heldBound) {
                    return delegate.readRange(name, fromOffset, maxRecords, startPosition, heldBound);
                }

                @Override
                public Result<List<EpochStart>> readEpochHistory(String name) {
                    return delegate.readEpochHistory(name);
                }
            };
        }

        /// The opener of `instance`'s logs: every operation, the read-only ones included, goes through the instance.
        static Opener storage(StorageInstance instance) {
            return new Opener() {
                @Override
                public Result<AppendLog> open(String name, long processPromise) {
                    return instance.openLog(name, processPromise);
                }

                @Override
                public Result<LogExtent> inspect(String name, long processPromise) {
                    return instance.inspectLog(name, processPromise);
                }

                @Override
                public Result<List<String>> listLogs() {
                    return instance.listLogs();
                }

                @Override
                public Result<RangePage> readRange(String name,
                                                   long fromOffset,
                                                   int maxRecords,
                                                   long startPosition,
                                                   long heldBound) {
                    return instance.readLogRange(name, fromOffset, maxRecords, startPosition, heldBound);
                }

                @Override
                public Result<List<EpochStart>> readEpochHistory(String name) {
                    return instance.readLogEpochHistory(name);
                }
            };
        }

        /// An opener that can also inspect, over the same log names.
        static Opener opener(Fn2<Result<AppendLog>, String, Long> open, Fn2<Result<LogExtent>, String, Long> inspect) {
            return new Opener() {
                @Override
                public Result<AppendLog> open(String name, long processPromise) {
                    return open.apply(name, processPromise);
                }

                @Override
                public Result<LogExtent> inspect(String name, long processPromise) {
                    return inspect.apply(name, processPromise);
                }
            };
        }

        /// An opener that can also inspect and list, over the same log names.
        static Opener opener(Fn2<Result<AppendLog>, String, Long> open,
                             Fn2<Result<LogExtent>, String, Long> inspect,
                             Supplier<Result<List<String>>> list) {
            return new Opener() {
                @Override
                public Result<AppendLog> open(String name, long processPromise) {
                    return open.apply(name, processPromise);
                }

                @Override
                public Result<LogExtent> inspect(String name, long processPromise) {
                    return inspect.apply(name, processPromise);
                }

                @Override
                public Result<List<String>> listLogs() {
                    return list.get();
                }
            };
        }

        /// A standalone opener laying logs out as `<root>/<name>.wal` -- the layout of
        /// [StorageInstance#openLog] -- for wiring that has no storage instance (tests, tools).
        static Opener directory(Path root) {
            return new Opener() {
                @Override
                public Result<AppendLog> open(String name, long processPromise) {
                    return AppendLog.openUnder(root,
                                               root.resolve(name + LOG_SUFFIX),
                                               TornTailSink.logOnly(),
                                               processPromise);
                }

                @Override
                public Result<LogExtent> inspect(String name, long processPromise) {
                    return AppendLog.inspect(root.resolve(name + LOG_SUFFIX), processPromise);
                }

                @Override
                public Result<List<String>> listLogs() {
                    return logNamesUnder(root);
                }

                @Override
                public Result<RangePage> readRange(String name,
                                                   long fromOffset,
                                                   int maxRecords,
                                                   long startPosition,
                                                   long heldBound) {
                    return AppendLog.readRange(root.resolve(name + LOG_SUFFIX),
                                               fromOffset,
                                               maxRecords,
                                               startPosition,
                                               heldBound);
                }

                @Override
                public Result<List<EpochStart>> readEpochHistory(String name) {
                    return AppendLog.readEpochHistory(root.resolve(name + LOG_SUFFIX));
                }
            };
        }
    }

    /// A single replayable event: caller-supplied `offset`, append `timestampMillis`, opaque `payload`.
    public record WalRecord(long offset, long timestampMillis, byte[] payload) {}

    private record ScanResult(long validEnd, long lastOffset) {}

    /// What one replay reads and is judged by: the open WAL file, the promise for it ([#promisedHead]), and `seed`, the last good
    /// offset before its first record.
    private record ReplaySource(FileChannel channel, long promised, long seed) {
        static ReplaySource replaySource(FileChannel channel, long promised, long seed) {
            return new ReplaySource(channel, promised, seed);
        }
    }

    /// What recovery settled on: the end of the valid prefix, the last offset in it, the file's size, and whether the extent came from
    /// a confirmed tail-index hint (`true`) or the full scan.
    private record Recovered(long validEnd, long lastOffset, long fileBytes, boolean hinted) {
        static Recovered recovered(long validEnd, long lastOffset, long fileBytes, boolean hinted) {
            return new Recovered(validEnd, lastOffset, fileBytes, hinted);
        }
    }

    /// One page of [#readRange]: the records, in offset order, and the byte position just past the last one scanned -- where a
    /// following page of the same, unchanged file may start.
    public record RangePage(List<WalRecord> records, long endPosition) {
        /// The page of a log that does not exist.
        public static final RangePage EMPTY = new RangePage(List.of(), 0L);

        public RangePage {
            records = List.copyOf(records);
        }
    }

    /// Owner epoch `key` began writing the log at `startOffset`.
    public record EpochStart(EpochKey key, long startOffset) {}

    /// The owner had made every offset up to `offset` visible, and the log's history attributed `offset` to `epoch`
    /// ([Option#none] when no entry did, and for the `-1` marker a log is born with).
    public record AckedMark(Option<EpochKey> epoch, long offset) {}

    /// An owner epoch as the log's caller encodes it (#1596): an opaque token of printable, non-space
    /// characters. Equality is token equality; order is the caller's ([EpochOrder]).
    public record EpochKey(String token) {
        private static final Pattern TOKEN = Pattern.compile("\\p{Graph}+");

        public static Result<EpochKey> epochKey(String token) {
            return Verify.ensure(token, Verify.Is::matches, TOKEN).map(EpochKey::new);
        }
    }

    /// The caller's order over [EpochKey]s: `later` may start after `earlier` in one history. Not required
    /// to be total -- two keys neither of which follows the other refuse the second.
    @FunctionalInterface
    public interface EpochOrder {
        boolean follows(EpochKey later, EpochKey earlier);
    }

    /// See [#inspect]. `lowOffset`/`headOffset` are `-1` when the log holds no valid record. The WAL's own extent is
    /// `lowOffset`/`headOffset`/`validBytes`/`fileBytes`; these are WAL facts, not a copy's rank: after a full seal-truncate
    /// with compaction the WAL is empty while data continues in the sealed tier. The other three describe the owner-epoch
    /// history beside it, read the way the provenance comparison reads a log (#1569 A4): `lastEpoch` is the key of the last
    /// entry the WAL's held records reach (a ghost entry starting above the WAL's `headOffset` never ranks), `firstStart` the
    /// first entry's start (`-1` for no history), and `historyDigest` the [#historyDigestOf] of EVERY entry, ghosts included.
    public record LogExtent(long lowOffset,
                            long headOffset,
                            long validBytes,
                            long fileBytes,
                            Option<EpochKey> lastEpoch,
                            long firstStart,
                            String historyDigest) {
        /// The extent of a log that does not exist: no valid record, no bytes, no history.
        public static final LogExtent EMPTY = new LogExtent(-1L, -1L, 0L, 0L);

        /// An extent whose log has no epoch history.
        public LogExtent(long lowOffset, long headOffset, long validBytes, long fileBytes) {
            this(lowOffset, headOffset, validBytes, fileBytes, Option.none(), -1L, historyDigestOf(List.of()));
        }

        /// This WAL extent combined with the epoch `history` read beside it.
        LogExtent withHistory(List<EpochStart> history) {
            return new LogExtent(lowOffset,
                                 headOffset,
                                 validBytes,
                                 fileBytes,
                                 lastReached(history, headOffset),
                                 firstStartOf(history),
                                 historyDigestOf(history));
        }

        private static Option<EpochKey> lastReached(List<EpochStart> history, long head) {
            return Option.from(history.stream().filter(entry -> entry.startOffset() <= head).reduce((_, later) -> later)).map(EpochStart::key);
        }

        private static long firstStartOf(List<EpochStart> history) {
            return history.stream()
                          .findFirst()
                          .map(EpochStart::startOffset)
                          .orElse(-1L);
        }
    }

    /// A torn tail cut by recovery: bytes `[validEnd, fileBytes)` of `file` were discarded, and
    /// `lastValidOffset` (`-1` for none) is the last record kept.
    public record TornTail(Path file, long validEnd, long fileBytes, long lastValidOffset) {
        /// What the warning is about: the log file.
        public String subject() {
            return file.toString();
        }

        /// The operator-facing text, identical in the WARN and in whatever the sink emits.
        public String message() {
            return "Append log " + file
                 + " has a torn tail: truncating bytes [" + validEnd
                 + ", " + fileBytes
                 + ") past the last valid record (offset " + lastValidOffset
                 + "); a record in that range was never acknowledged";
        }
    }

    /// Receives every [TornTail] a recovery cuts (#1569 A10). Shaped like #1574's `OperatorWarningSink` --
    /// one `accept`, a [#logOnly] default, one sink per storage instance and never a static one -- so the
    /// node wires it with a single adapter, `tail -> operatorSink.accept(OperatorWarning.operatorWarning(code,
    /// tail.subject(), tail.message()))`, calling the sink directly because the WARN is already written here.
    /// The storage engine has no event plumbing of its own.
    @FunctionalInterface
    public interface TornTailSink {
        @Contract
        void accept(TornTail tornTail);

        /// Emits nothing: the WARN [AppendLog] writes is the whole report.
        static TornTailSink logOnly() {
            return TornTailSink::ignore;
        }

        /// Receives the fail-stop of a log (after its ERROR log line): a failed fsync, frame write or reopen has refused every later
        /// append until the node restarts. Defaults to nothing, so a sink written for torn tails alone keeps compiling.
        @Contract
        default void failStopped(Path file, Cause cause) {}

        @Contract
        private static void ignore(TornTail tornTail) {}
    }

    /// Failures surfaced by the WAL surface. I/O faults carry the underlying detail message; the
    /// enum holds the single fixed-message state error.
    public sealed interface WalError extends Cause {
        enum General implements WalError {
            WAL_CLOSED("Partition WAL is closed");
            private final String message;
            General(String message) {
                this.message = message;
            }
            @Override
            public String message() {
                return message;
            }
        }

        record OpenFailed(Path file, String detail) implements WalError {
            @Override
            public String clientMessage() {
                return "Log open failed";
            }

            @Override
            public String message() {
                return "WAL open failed for %s: %s".formatted(file, detail);
            }
        }

        record AppendFailed(String detail) implements WalError {
            @Override
            public String clientMessage() {
                return "Log append failed";
            }

            @Override
            public String message() {
                return "WAL append failed: " + detail;
            }
        }

        /// An append whose offset the order rule does not admit (#1232; I-04, #2201): one that does not exceed the last written
        /// offset, or that leaves a gap above `lastOffset + 1` not covered by the sealed floor. File order must be offset order and
        /// contiguous above the sealed floor — recovery places records by stored offset, refuses a duplicate and refuses a gap above
        /// the seed — so the frame is refused before it is written, and the log stays writable.
        record OffsetRegression(long offset, long lastOffset) implements WalError {
            @Override
            public String message() {
                return "WAL append refused: offset %d does not follow last written offset %d".formatted(offset,
                                                                                                        lastOffset);
            }
        }

        /// Permanent per-instance state after a failed group-commit fsync, a failed frame write, or a
        /// failed post-compaction reopen (see the fail-stop section of the class doc). Clears on reopen:
        /// recovery re-scans the file and trims the unacked tail.
        ///
        /// `detail` is the failure's log text; `clientDetail` is its client-safe counterpart, built from the failure's
        /// `clientMessage()` so a client never reads what the failure hides (#2108).
        record FailStopped(String detail, String clientDetail) implements WalError {
            @Override
            public String message() {
                return "WAL is fail-stopped, appends refused" + " (reopen recovers the valid prefix): " + detail;
            }

            @Override
            public String clientMessage() {
                return "WAL is fail-stopped, appends refused" + " (reopen recovers the valid prefix): " + clientDetail;
            }
        }

        record TruncateFailed(String detail) implements WalError {
            @Override
            public String clientMessage() {
                return "Log truncate failed";
            }

            @Override
            public String message() {
                return "WAL truncate failed: " + detail;
            }
        }

        record CloseFailed(String detail) implements WalError {
            @Override
            public String clientMessage() {
                return "Log close failed";
            }

            @Override
            public String message() {
                return "WAL close failed: " + detail;
            }
        }

        /// A read-only range scan ([AppendLog#readRange]) met a damaged frame -- a CRC mismatch or an impossible length, inside the
        /// file -- at byte `position` of a `fileBytes`-byte log before the page was full (#1759). The records past it are unknown, so the
        /// scan answers nothing rather than a partial range. (A torn FINAL frame is not damage: it ends the log.) The log needs inspecting.
        record LogDamaged(Path file, long position, long fileBytes) implements WalError {
            @Override
            public String message() {
                return "WAL %s cannot be read past byte %d of %d: the frame there is torn or damaged".formatted(file,
                                                                                                                position,
                                                                                                                fileBytes);
            }
        }

        /// An instance range read ([AppendLog#readRange(long, int, long, long)]) overlapped a suffix cut or a compaction swap: the cut
        /// generation was `before` when the read began and `after` when its scan ended (odd: one was in progress). Nothing was
        /// returned; retry.
        record CutRaced(long before, long after) implements WalError {
            @Override
            public String message() {
                return "WAL range read raced a suffix cut or a compaction (cut generation %d then %d): retry".formatted(before,
                                                                                                                        after);
            }
        }

        /// A [#recordEpochStart] that would move the history backwards (#1567 A11).
        record EpochRegression(EpochKey key, long startOffset, EpochKey lastKey, long lastStart) implements WalError {
            @Override
            public String message() {
                return "Epoch start refused: epoch %s at offset %d does not follow epoch %s at offset %d".formatted(key.token(),
                                                                                                                    startOffset,
                                                                                                                    lastKey.token(),
                                                                                                                    lastStart);
            }
        }

        /// The epoch-history sidecar is damaged; the log is not opened. Recovery: inspect the sidecar -- it
        /// ranks this replica against others after an ownership move, so it is never silently dropped.
        record EpochHistoryCorrupt(Path sidecar, String detail) implements WalError {
            @Override
            public String message() {
                return "Epoch history %s is damaged: %s".formatted(sidecar, detail);
            }
        }

        /// `detail` is the failure's log text; `clientDetail` is its client-safe counterpart (#2108).
        record EpochWriteFailed(Path sidecar, String detail, String clientDetail) implements WalError {
            @Override
            public String message() {
                return "Epoch history %s could not be written durably: %s".formatted(sidecar, detail);
            }

            @Override
            public String clientMessage() {
                return "Epoch history %s could not be written durably: %s".formatted(sidecar, clientDetail);
            }
        }

        /// The acked marker could not be written ([AckedMarker]); the file it replaces is untouched. A raise that fails is
        /// ignored by its caller; a lowering that fails refuses the cut it precedes.
        @SuppressWarnings("JBCT-CAUSE-04")
        record AckedMarkerWriteFailed(Path sidecar, Cause origin, String message) implements WalError, Cause.Wrapped {
            static final Fn2<AckedMarkerWriteFailed, Path, Cause> FACTORY = Causes.forTwoValues("Acked marker %s could not be written",
                                                                                                AckedMarkerWriteFailed::new);
        }

        /// A raise of the acked marker above the highest offset the log's data reaches: refused unwritten.
        record AckedMarkerAboveHead(Path sidecar, long offset, long bound, String message) implements WalError {
            static final Fn3<AckedMarkerAboveHead, Path, Long, Long> FACTORY = Causes.forThreeValues("Acked marker %s refused: offset %d is above the log's head %d",
                                                                                                     AckedMarkerAboveHead::new);
        }

        /// The acked marker on the volume is torn or damaged: it is read as no marker.
        record AckedMarkerCorrupt(Path sidecar, String detail, String message) implements WalError {
            static final Fn2<AckedMarkerCorrupt, Path, String> FACTORY = Causes.forTwoValues("Acked marker %s is damaged: %s",
                                                                                             AckedMarkerCorrupt::new);
        }
    }
}
