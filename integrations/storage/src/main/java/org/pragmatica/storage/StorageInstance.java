package org.pragmatica.storage;

import java.nio.file.Path;
import java.util.Arrays;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.ConcurrentHashMap;
import java.util.Map;
import java.util.function.Consumer;
import java.util.function.LongSupplier;
import java.util.function.Predicate;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.pragmatica.lang.Contract;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Functions.Fn2;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.io.FileOps;
import org.pragmatica.utility.warning.OperatorWarningCode;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import static org.pragmatica.lang.Option.none;
import static org.pragmatica.lang.Option.option;
import static org.pragmatica.lang.Option.some;
import static org.pragmatica.lang.Promise.resolved;
import static org.pragmatica.lang.Unit.unit;


/// Hierarchical storage instance with write-through and tier-waterfall reads.
/// Each instance has its own name, tier configuration, and metadata tracking.
public interface StorageInstance {
    /// The largest block an instance accepts unless built with another limit (`max_block_bytes` in the instance's
    /// `[storage.<name>]` section). A put, putRef, swapRef or seal of more bytes fails with [StorageError.BlockTooLarge]
    /// before anything is claimed or written. Callers that split larger content (the content store, the artifact
    /// store) cut it into blocks that fit: the content store refuses, when it is provisioned, a chunk size whose
    /// blocks would not ([ContentStoreConfig#validatedAgainst]).
    int DEFAULT_MAX_BLOCK_BYTES = 16 * 1024 * 1024;
    /// Store content -- computes SHA-256, deduplicates, writes through tiers. Content over the instance's maximum
    /// block size fails with [StorageError.BlockTooLarge].
    Promise<BlockId> put(byte[] content);

    /// Hands the instance the degrade reporter it reports through (A0b): a block that fails its integrity check on read and a
    /// write-behind flush that fails reach the operator. Called once, when the instance is assembled. Defaults to nothing.
    default Unit reportTo(DegradeReporter reporter) {
        return unit();
    }

    /// The largest block this instance accepts, in bytes ([#DEFAULT_MAX_BLOCK_BYTES] unless it was built with another).
    default int maxBlockBytes() {
        return DEFAULT_MAX_BLOCK_BYTES;
    }

    /// Read content by block ID -- waterfall through tiers by latency.
    Promise<Option<byte[]>> get(BlockId id);
    /// Check if a block exists in any tier.
    ///
    /// A shared tier answers for the whole cluster, so `true` here does NOT mean this node holds the block:
    /// it never makes a block local. [#warm] does.
    Promise<Boolean> exists(BlockId id);

    /// Makes this node hold a copy of `id` in its own cache tiers, fetched from wherever the read
    /// waterfall finds it (in practice the cluster-shared tier). Resolves `true` when a copy was made,
    /// and `false` when nothing was to be done or nothing could be: a node-private tier already holds the
    /// block, the block is absent everywhere, or every cache tier refused it (full, or failing).
    ///
    /// Not a read: it counts no access, so a prefetch cannot make a block look popular. The copy is recorded
    /// as a cache-only marker when this node holds no record of the block ([BlockLifecycle#cacheOnly]), so
    /// demotion can see and evict it. Only cache tiers are written -- never a durable one: a warmed copy is
    /// not this node's data.
    ///
    /// The default warms nothing: an implementation without cache tiers has nowhere to put the copy.
    default Promise<Boolean> warm(BlockId id) {
        return Promise.success(false);
    }

    /// Whether a node-private durable tier of this instance holds `id`: a tier that is neither cluster-shared nor a cache
    /// ([StorageTier#isShared], [StorageTier#isDurable]). Unlike [#exists], a shared tier never answers, so `true` here means
    /// this node itself keeps the block across a restart; and unlike the check [#warm] makes, a cache copy (one a read or a
    /// warm promoted from the shared tier) does not count either.
    ///
    /// The default answers `false`: an implementation that cannot tell holds no private durable copy, so a caller that
    /// skips work on `true` does that work.
    default Promise<Boolean> holdsPrivateDurableCopy(BlockId id) {
        return Promise.success(false);
    }

    /// Adds a named reference to a block this instance ALREADY holds, crediting one reference for the
    /// new name. This is the aliasing primitive -- a second (third, ...) name for a block that some
    /// other reference is already keeping alive.
    ///
    /// NEVER pair it with [#put] for the same block. [#put] already credits the block it writes -- a
    /// fresh write starts at refCount 1, a deduplicating write increments an existing one -- so
    /// `put`-then-`createRef` leaves refCount 2 for ONE logical reference, and an explicit
    /// [#deleteRef] afterwards only brings it back to 1. The block never reaches zero, never reports
    /// [BlockLifecycle#isOrphaned], and [StorageGarbageCollector] can never collect it (#812). To
    /// write content and name it, use [#putRef], which credits exactly once.
    Promise<Unit> createRef(String name, BlockId id);
    /// Resolve a named reference to its block ID.
    Option<BlockId> resolveRef(String name);

    /// The names of the references this instance holds that start with `prefix`, in no particular order. The v2 content store
    /// lists its objects from this; the default lists nothing, so a double that delegates to a real instance must delegate
    /// this too.
    default List<String> listRefs(String prefix) {
        return List.of();
    }

    /// Delete a named reference.
    Promise<Unit> deleteRef(String name);

    /// [#deleteRef] carrying `authority` over a cluster-shared tier (#2258): if this release orphans the block, its record
    /// keeps the authority and [StorageGarbageCollector] then deletes the block from every tier ([#deleteEverywhere]). A
    /// release that leaves another reference standing records nothing. The default carries no authority, which is the safe
    /// direction for an implementation without a lifecycle record.
    default Promise<Unit> deleteRef(String name, SharedDelete authority) {
        return deleteRef(name);
    }

    /// Releases one reference credited by [#put] -- the debit for a block that carries no name of its
    /// own. [ContentStore] stores chunk blocks with plain `put` and names only the manifest, so
    /// `put`'s credit is the only thing holding a chunk; this is how that credit is given back when the
    /// manifest is superseded or deleted (#981). Decrements only: at zero the block reports
    /// [BlockLifecycle#isOrphaned] and [StorageGarbageCollector] collects it through the same lifecycle
    /// record it already reads -- there is no second delete path. Never removes anything from a tier,
    /// so a block another reference still holds stays readable through it.
    ///
    /// The default releases nothing: an implementation without a lifecycle record has no credit to give
    /// back. A double that delegates to a real instance must override this too, or its chunks leak.
    default Promise<Unit> release(BlockId id) {
        return Promise.success(unit());
    }

    /// [#putRef] that also reports which block the swap DISPLACED -- the id `name` pointed at until this
    /// call, taken from the same atomic pointer swap that installs the new one, so each displaced id is
    /// handed out exactly once however many writers race on `name`. [ContentStore] releases the
    /// displaced manifest's chunks from this, never from a pre-read of the name: two overwrites of one
    /// name that both pre-read the same manifest would both release its chunks, and a third name
    /// deduplicating to them would lose them (#981 round 2). Counting is [#putRef]'s: the displaced
    /// block is already decremented when this resolves.
    ///
    /// The default composes a pre-read with [#putRef] -- correct for one writer per name, NOT under
    /// contention; an implementation with an atomic swap (`DefaultStorageInstance`) overrides it, and a
    /// double that delegates to one must delegate this too or it re-opens the race.
    default Promise<RefSwap> swapRef(String name, byte[] content) {
        var displaced = resolveRef(name);

        return putRef(name, content).map(current -> RefSwap.refSwap(current, displaced));
    }

    /// [#deleteRef] that reports which block `name` pointed at, from the same atomic removal --
    /// exactly once per removal, so two deletes of one name release its manifest's chunks once. Same
    /// default caveat as [#swapRef].
    default Promise<Option<BlockId>> dropRef(String name) {
        var displaced = resolveRef(name);

        return deleteRef(name).map(_ -> displaced);
    }

    /// What a ref swap did: the block `name` now points at, and the one it displaced, if any.
    record RefSwap(BlockId current, Option<BlockId> displaced) {
        static RefSwap refSwap(BlockId current, Option<BlockId> displaced) {
            return new RefSwap(current, displaced);
        }
    }

    /// Writes (or deduplicates) `content` and points `name` at the resulting block -- the write-and-ref
    /// primitive, and the only correct way to store content under a name.
    ///
    /// Credits the block EXACTLY ONE reference, for the one named reference it creates, and releases
    /// whatever `name` previously pointed to. Both halves are load-bearing: crediting twice ([#put]
    /// followed by [#createRef]) produces a block that can never reach refCount 0 (#812), and failing
    /// to release the displaced target leaks that block's count forever. Creating and replacing are
    /// therefore the same operation -- creating replaces nothing -- so `name` never has to be known to
    /// be absent for this to be correct, and re-storing the SAME content under the same name is a
    /// no-op on the count rather than a leak.
    ///
    /// Never leaves `name` absent: it resolves to the old target or the new one at every instant,
    /// unlike [#deleteRef] followed by [#createRef] (#264).
    Promise<BlockId> putRef(String name, byte[] content);

    /// Replaces what `name` points to. The replace-oriented name for [#putRef] -- the same operation
    /// with the same counting -- kept because #737's caller (cursor commits) expresses replacement
    /// rather than creation.
    ///
    /// Routing the default through [#putRef] is what keeps it honest on every implementor: the
    /// previous default composed [#put] with [#createRef] and so carried two independent counting
    /// defects onto anything that did not override it -- it never decremented the superseded block,
    /// AND it double-counted the new one (#812).
    ///
    /// [DefaultStorageInstance]'s composite: the metadata pointer swap itself is atomic, but the new
    /// block's credit and the displaced block's decrement are only ordered, not atomic together -- a
    /// crash between them over-counts the displaced block (#737).
    default Promise<BlockId> replaceRef(String name, byte[] content) {
        return putRef(name, content);
    }

    /// [#putRef] landing on the tiers `scope` names ([TierScope]). The default writes every tier, today's behaviour.
    default Promise<BlockId> putRef(String name, byte[] content, TierScope scope) {
        return putRef(name, content);
    }

    /// [#replaceRef] landing on the tiers `scope` names.
    default Promise<BlockId> replaceRef(String name, byte[] content, TierScope scope) {
        return putRef(name, content, scope);
    }

    /// How many [TierScope#PRIVATE] writes fell back to every tier because the instance has no private durable tier.
    default long privateScopeFallbacks() {
        return 0L;
    }

    /// The predicate an [SharedDelete#IF_IDENTIFIED] orphan's block must pass to be deleted from a shared tier: true only
    /// for a block whose own bytes confine it to one owner's fact (a sealed segment's identity header). Without one, no
    /// such orphan is deleted from a shared tier. The default ignores it.
    default Unit sharedDeleteIdentification(java.util.function.Predicate<byte[]> identified) {
        return unit();
    }

    /// Collect `orphan` -- the record exactly as the caller's scan saw it -- from EVERY tier, the shared tier first, when its
    /// record carries shared-delete authority ([BlockLifecycle#sharedDelete]); otherwise exactly as
    /// [#deleteFromPrivateTiers]. Same claim and the same `false` for a record touched since the scan. The default collects
    /// from private tiers only, the safe direction.
    default Promise<Boolean> deleteEverywhere(BlockLifecycle orphan) {
        return deleteFromPrivateTiers(orphan);
    }

    /// Delete a block from all tiers and remove its lifecycle metadata, whatever its references. Its one production caller is
    /// the entity checkpoint writer (`StreamEntityLogSubstrate`, PR-3c): after a confirmed pointer swap it deletes the block the
    /// replaced pointer named, and after a refused one its own new block, each only when the block's claim is below the committed
    /// claim, so no pointer can name it again. It deletes rather than releases because it may hold no lifecycle record for the
    /// block (a previous owner wrote it). Content/manifest deletion releases (#981), and stream retention releases a segment's ref
    /// with shared-delete authority ([#deleteRef(String, SharedDelete)]) and leaves the block to the collector's
    /// [#deleteEverywhere] (#2258).
    Promise<Unit> delete(BlockId id);

    /// Collect `orphan` -- the lifecycle record exactly as the caller's scan saw it -- from
    /// node-private tiers. A tier reporting [StorageTier#isShared] is skipped -- this node's local
    /// refcount belief is not authoritative for a cluster-shared tier, so orphan-driven garbage
    /// collection must never issue a delete against it. Used by [StorageGarbageCollector] for an orphan without
    /// shared-delete authority; one with it goes through [#deleteEverywhere] (#2258).
    ///
    /// Resolves to `true` when the block was collected and `false` when it was NOT, because its
    /// record no longer equals `orphan` -- something (a deduplicating [#put], a read, a
    /// [#createRef]) touched it after the scan, and the scan's orphan verdict is stale (#801).
    /// Only the scanned record is a valid argument: a caller that constructs one gets `false`.
    ///
    /// Default falls back to [#delete] -- correct for any implementation with no
    /// tier-sharing concept (e.g. test doubles). Only [DefaultStorageInstance], where the
    /// real hazard exists, overrides this with tier-filtered, record-conditional deletion.
    default Promise<Boolean> deleteFromPrivateTiers(BlockLifecycle orphan) {
        return delete(orphan.blockId()).map(_ -> true);
    }

    /// The directory under which [#openLog] places this instance's append logs, when it has one. It
    /// belongs to the instance, so whatever adopts the instance's storage adopts its logs (#1569).
    default Option<Path> logRoot() {
        return none();
    }

    /// Open-or-create the append log `name` under [#logRoot], as `<logRoot>/<name>.wal` -- a stream
    /// names its partition logs `<stream>/<partition>`. Fails with [StorageError.InvalidLogName] for a
    /// name outside the log-name grammar (segments of letters, digits, `_`, `-`, and `.`, `@`, `:` after the first
    /// character, joined by single `/`), with [StorageError.ReservedLogName] for a name whose first segment is one
    /// the storage keeps for its own files (compared case-insensitively), and with [StorageError.LogsUnsupported] on an
    /// instance without a log root. Fails with [WriterGate.Closed], creating nothing, once the instance's [WriterGate] is closed.
    /// See [AppendLog] for what a log is, and what it is never used for.
    default Result<AppendLog> openLog(String name) {
        return openLog(name, AppendLog.NO_HELD_BOUND);
    }

    /// [#openLog(String)] for a caller whose process has published `processPromise`, the highest record offset it has acknowledged
    /// as durable for the log ([AppendLog#NO_HELD_BOUND] for none): a log that holds less, or is not there, fails
    /// [AppendLog.WalError.LogDamaged] (C-A2-5).
    default Result<AppendLog> openLog(String name, long processPromise) {
        return StorageError.LogsUnsupported.logsUnsupported(name()).result();
    }

    /// The names of the append logs under [#logRoot], as [#openLog] takes them. READ-ONLY (#1569 A3): it
    /// lists files and opens none, so no log is recovered and nothing on the volume changes. Empty when the
    /// root does not exist yet.
    default Result<List<String>> listLogs() {
        return StorageError.LogsUnsupported.logsUnsupported(name()).result();
    }

    /// The extent of log `name` -- lowest and highest valid offsets, valid and total bytes -- READ-ONLY
    /// ([AppendLog#inspect]; #1569 A3/A4): a torn tail is reported, never cut.
    default Result<AppendLog.LogExtent> inspectLog(String name) {
        return inspectLog(name, AppendLog.NO_HELD_BOUND);
    }

    /// [#inspectLog(String)] for a caller that has published `processPromise` for the log ([AppendLog#inspect(Path, long)]).
    default Result<AppendLog.LogExtent> inspectLog(String name, long processPromise) {
        return StorageError.LogsUnsupported.logsUnsupported(name()).result();
    }

    /// A page of log `name` -- up to `maxRecords` records at or above `fromOffset`, scanned from byte `startPosition` --
    /// READ-ONLY ([AppendLog#readRange]; #1759): nothing is opened, recovered or cut. `heldBound` is the highest offset the
    /// caller has acknowledged as durable ([AppendLog#NO_HELD_BOUND] for none).
    default Result<AppendLog.RangePage> readLogRange(String name,
                                                     long fromOffset,
                                                     int maxRecords,
                                                     long startPosition,
                                                     long heldBound) {
        return StorageError.LogsUnsupported.logsUnsupported(name()).result();
    }

    /// The owner-epoch history of log `name`, READ-ONLY ([AppendLog#readEpochHistory]; #1759).
    default Result<List<AppendLog.EpochStart>> readLogEpochHistory(String name) {
        return StorageError.LogsUnsupported.logsUnsupported(name()).result();
    }

    /// Seal offsets `[fromOffset, toOffset]` of `log`: store `block` -- the caller's encoding of that
    /// range -- under `refName`, and only then let `log` be truncated through `toOffset` (#1567).
    ///
    /// The order is the guarantee, and it is enforced here rather than by callers:
    ///   1. the block is written to every durable tier ([StorageTier#isDurable]) -- and to the instance's
    ///      last tier -- and each of those writes must succeed; for [LocalDiskTier] that is a forced file
    ///      and a forced directory. Other tiers are best-effort cache. The write policy is ignored: a seal
    ///      is never written behind. A block already stored is written to those tiers again, because its
    ///      existing record may belong to a write still in flight;
    ///   2. `refName` is pointed at the block, with [#putRef]'s counting;
    ///   3. [AppendLog#sealedThrough] advances to `toOffset`, which is what lets [AppendLog#truncate] pass it.
    /// A block over the instance's maximum block size ([#maxBlockBytes]) is refused with [StorageError.BlockTooLarge]
    /// before anything is written: the room a disk guard keeps for a seal is one maximum block, so a larger one could find
    /// the volume too full for good. The sealer cuts its range so that the packed block fits.
    /// A failure at any step leaves the log's seal bound where it was, so its records stay. "Durable" here
    /// means a tier reporting [StorageTier#isDurable] -- the local disk, or an S3 tier built from config (#249): an
    /// in-memory DHT tier never counts (#1544), and an instance with no
    /// durable tier refuses with [StorageError.NoDurableTier]. The ref itself reaches disk only with the
    /// next metadata snapshot (#1345) -- see [AppendLog]'s class doc.
    default Promise<BlockId> seal(AppendLog log, long fromOffset, long toOffset, String refName, byte[] block) {
        return StorageError.NoDurableTier.noDurableTier(name()).promise();
    }

    /// Writes `value` as version `version` of anchor `name` on EVERY durable tier ([StorageTier#isDurable]) at once, and
    /// resolves only when all of them have: the acknowledgement rule of a block write (#1567). Any tier's failure fails
    /// the call; the tiers that did succeed keep the version, which a later write of the same version replaces with the
    /// same value. An instance with no durable tier refuses with [AnchorError.NoDurableTier].
    ///
    /// Once the write has succeeded, versions more than the instance's [AnchorRetention] below `version` are pruned in
    /// the background, at most one prune per anchor at a time. A prune failure is logged and counted, never returned.
    ///
    /// An ordinary write for the disk guard ([AhseDiskGuard]): refused below the critical watermark.
    default Promise<Unit> putAnchor(AnchorName name, long version, byte[] value) {
        return AnchorError.NoDurableTier.noDurableTier(name()).promise();
    }

    /// [#putAnchor] for the anchor that frees space once it is durable: a seal's, after which its log truncates, and
    /// retention's, after which blocks are deleted (#4212). For the disk guard it is of the same class as [#seal]'s block, so it
    /// may use the band below the critical watermark: as an ordinary write it would be refused on a full volume, and nothing
    /// could then free space there again. For no other anchor. Every other guarantee is [#putAnchor]'s.
    default Promise<Unit> putReclaimAnchor(AnchorName name, long version, byte[] value) {
        return AnchorError.NoDurableTier.noDurableTier(name()).promise();
    }

    /// The highest version of anchor `name` that ANY durable tier holds, or none when no tier holds one. That is not
    /// "the highest acknowledged version": a version whose [#putAnchor] failed may be on some tiers and is then returned,
    /// so a caller treats the version of a failed put as possibly visible. Every durable tier is asked and any failure
    /// fails the call: a partial view could miss the newest version.
    ///
    /// Fails closed, never with an older version in its place: a corrupt newest version on any tier fails with
    /// [AnchorError.AnchorCorrupt], an object under the anchor's versions that is no version key with
    /// [AnchorError.AnchorKeyMalformed], and one version holding different values on two tiers with
    /// [AnchorError.AnchorDiverged]. Each raises `storage-anchor-corrupt` once per tier and anchor; a tier that merely
    /// cannot answer fails the call without it. A later read that finds that tier's newest version whole again (a newer
    /// version was written, or an operator accepted one) raises `storage-anchor-readable`. An instance with no durable
    /// tier refuses with [AnchorError.NoDurableTier].
    default Promise<Option<Anchor>> latestAnchor(AnchorName name) {
        return AnchorError.NoDurableTier.noDurableTier(name()).promise();
    }

    /// Makes this instance's tier at `level` hold block `id`, written or refreshed no earlier than this call (A2b, G2):
    /// the re-seed of boot reconciliation and the freshness refresh of cluster GC (spec v2 §A1.5, §A5.3). Neither may go
    /// through [#put], which deduplicates onto the block's record and writes nothing when one exists.
    ///
    /// A tier that holds the block is touched ([StorageTier#touch]); its bytes are not rewritten. A tier that does not is
    /// written directly with the bytes another tier of this instance holds, hash-checked against `id` first. So is a tier
    /// that refuses the touch with [StorageError.OperationUnsupported] (it keeps no write time, as the in-memory DHT),
    /// whether it holds the block or not: written is the only way such a tier meets this guarantee. Waits for a
    /// write or a collection of the same id in flight here before it starts. Records the tier's presence on the block's
    /// record if there is one, as an observation ([MetadataStore#observeLifecycle]): tier presence is not snapshot state,
    /// and no record or reference count is created or changed.
    ///
    /// Fails with [StorageError.NoSuchTier] when the instance has no tier at `level`, [StorageError.BlockNotFound] when the
    /// tier must be written and no other tier holds the block, [StorageError.IntegrityError] when the copy found does not hash to `id`, and with the
    /// tier's failure otherwise. The default refuses with [StorageError.OperationUnsupported].
    default Promise<Unit> ensureHeld(BlockId id, TierLevel level) {
        return StorageError.OperationUnsupported.operationUnsupported(level, "ensureHeld").promise();
    }

    /// Instance name.
    String name();
    /// Tier utilization info.
    List<TierInfo> tierInfo();

    record TierInfo(TierLevel level, long usedBytes, long maxBytes) {
        static TierInfo tierInfo(TierLevel level, long usedBytes, long maxBytes) {
            return new TierInfo(level, usedBytes, maxBytes);
        }
    }

    /// Graceful shutdown — drains pending writes (write-behind) and releases resources.
    @Contract
    void shutdown();

    /// Resolves when, after [#shutdown], every tier has given up what it held ([StorageTier#released]): no write or delete is running in a
    /// claimed directory any more, and none starts. It has no bound of its own; the caller sets one.
    default Promise<Unit> released() {
        return Promise.unitPromise();
    }

    /// Create a storage instance with write-through policy and in-memory metadata store.
    static StorageInstance storageInstance(String name, List<StorageTier> tiers) {
        return storageInstance(name, tiers, WritePolicy.WRITE_THROUGH);
    }

    /// Create a storage instance with specified write policy and in-memory metadata store.
    static StorageInstance storageInstance(String name, List<StorageTier> tiers, WritePolicy writePolicy) {
        return storageInstance(name, tiers, InMemoryMetadataStore.inMemoryMetadataStore(name), writePolicy);
    }

    /// Create a storage instance with a custom metadata store and write-through policy.
    static StorageInstance storageInstance(String name, List<StorageTier> tiers, MetadataStore metadataStore) {
        return storageInstance(name, tiers, metadataStore, WritePolicy.WRITE_THROUGH);
    }

    /// Create a storage instance with a custom metadata store and write policy.
    static StorageInstance storageInstance(String name,
                                           List<StorageTier> tiers,
                                           MetadataStore metadataStore,
                                           WritePolicy writePolicy) {
        return storageInstance(name, tiers, metadataStore, writePolicy, none());
    }

    /// Create a storage instance with a custom metadata store, write policy and append-log root
    /// ([#openLog]).
    static StorageInstance storageInstance(String name,
                                           List<StorageTier> tiers,
                                           MetadataStore metadataStore,
                                           WritePolicy writePolicy,
                                           Option<Path> logRoot) {
        return storageInstance(name, tiers, metadataStore, writePolicy, logRoot, AppendLog.TornTailSink.logOnly());
    }

    /// As above, with the sink every log this instance opens reports a torn tail to (#1569 A10).
    static StorageInstance storageInstance(String name,
                                           List<StorageTier> tiers,
                                           MetadataStore metadataStore,
                                           WritePolicy writePolicy,
                                           Option<Path> logRoot,
                                           AppendLog.TornTailSink tornTailSink) {
        return storageInstance(name,
                               tiers,
                               metadataStore,
                               writePolicy,
                               logRoot,
                               tornTailSink,
                               DefaultStorageInstance::ignoreAccess);
    }

    /// As above, plus `accessListener`, told of every [#get] that found its block -- after the access is
    /// recorded, once per caller (callers sharing one in-flight read are each counted). It runs on the
    /// reading thread, so it must be cheap and must not throw. [#warm] never reports to it.
    static StorageInstance storageInstance(String name,
                                           List<StorageTier> tiers,
                                           MetadataStore metadataStore,
                                           WritePolicy writePolicy,
                                           Option<Path> logRoot,
                                           AppendLog.TornTailSink tornTailSink,
                                           Consumer<BlockId> accessListener) {
        return storageInstance(name,
                               tiers,
                               metadataStore,
                               writePolicy,
                               logRoot,
                               tornTailSink,
                               accessListener,
                               DEFAULT_MAX_BLOCK_BYTES);
    }

    /// As above, with the largest block the instance accepts (`maxBlockBytes`, at least 1).
    static StorageInstance storageInstance(String name,
                                           List<StorageTier> tiers,
                                           MetadataStore metadataStore,
                                           WritePolicy writePolicy,
                                           Option<Path> logRoot,
                                           AppendLog.TornTailSink tornTailSink,
                                           Consumer<BlockId> accessListener,
                                           int maxBlockBytes) {
        return storageInstance(name,
                               tiers,
                               metadataStore,
                               writePolicy,
                               logRoot,
                               tornTailSink,
                               accessListener,
                               maxBlockBytes,
                               AnchorRetention.DEFAULT);
    }

    /// As above, with how many anchor versions the instance keeps below the newest ([#putAnchor]).
    static StorageInstance storageInstance(String name,
                                           List<StorageTier> tiers,
                                           MetadataStore metadataStore,
                                           WritePolicy writePolicy,
                                           Option<Path> logRoot,
                                           AppendLog.TornTailSink tornTailSink,
                                           Consumer<BlockId> accessListener,
                                           int maxBlockBytes,
                                           AnchorRetention anchorRetention) {
        return storageInstance(name,
                               tiers,
                               metadataStore,
                               writePolicy,
                               logRoot,
                               tornTailSink,
                               accessListener,
                               maxBlockBytes,
                               anchorRetention,
                               WriterGate.unguarded());
    }

    /// As above, with the gate every log this instance opens holds a permit of ([#openLog]). The caller closes the gate; an
    /// instance built without one has a gate of its own that nobody closes.
    static StorageInstance storageInstance(String name,
                                           List<StorageTier> tiers,
                                           MetadataStore metadataStore,
                                           WritePolicy writePolicy,
                                           Option<Path> logRoot,
                                           AppendLog.TornTailSink tornTailSink,
                                           Consumer<BlockId> accessListener,
                                           int maxBlockBytes,
                                           AnchorRetention anchorRetention,
                                           WriterGate writerGate) {
        return new DefaultStorageInstance(name,
                                          tiers,
                                          metadataStore,
                                          writePolicy,
                                          logRoot,
                                          tornTailSink,
                                          accessListener,
                                          DefaultStorageInstance.CacheMarkerLimits.DEFAULT,
                                          System::currentTimeMillis,
                                          maxBlockBytes,
                                          anchorRetention,
                                          writerGate);
    }
}

final class DefaultStorageInstance implements StorageInstance {
    private static final Logger log = LoggerFactory.getLogger(DefaultStorageInstance.class);
    private static final long PROMOTION_FAILURE_WARN_EVERY = 1_000;

    private static final String LOG_SUFFIX = ".wal";

    /// #2836: the names the storage keeps for its own files, lower-case: a log name's FIRST segment is compared to
    /// them CASE-INSENSITIVELY, because a case-insensitive filesystem would put `ASIDE` in `aside`. Only a name that
    /// first matched [#LOG_NAME] is compared, so the first segment is a plain path segment (`aside@1/0` is a stream
    /// log and stays legal: its first segment is `aside@1`).
    private static final Set<String> RESERVED_LOG_SEGMENTS = Set.of("storage_id", "claim", "lock", "aside");

    /// #2836: the ONE grammar of a log name: segments joined by single `/`; each segment starts with a letter, digit,
    /// `_` or `-` (so no `.` or `..` segment) and continues with those, `.`, `@` or `:` (a stream log is
    /// `<stream>@<incarnation>/<partition>` and a topic stream is named `topic:<address>`). ASCII only: no
    /// backslash, whitespace, leading, trailing or doubled `/`. `[guess: @ and : are admitted beyond the minimal
    /// set because production stream and topic log names carry them]`
    private static final Pattern LOG_NAME = Pattern.compile("[A-Za-z0-9_-][A-Za-z0-9._@:-]*(/[A-Za-z0-9_-][A-Za-z0-9._@:-]*)*");

    private final String name;
    private final List<StorageTier> tiers;
    /// Tiers a write-through put must land on, in write order: every durable tier
    /// ([StorageTier#isDurable]) before the last, then the last. A failure on any of them fails the put
    /// (#1567). Before #1567 only the last tier was required -- on the `streams` instance that is the
    /// in-memory DHT tier, so a local-disk failure was absorbed as a cache miss (#910) and the block lived
    /// in memory. Durable tiers go first so that a failure of the last (shared) tier is compensated on
    /// node-private tiers only ([#undoRequiredWrites]).
    private final List<StorageTier> requiredTiers;
    /// [#requiredTiers] without the shared ones: where a [TierScope#PRIVATE] write lands (#2258).
    private final List<StorageTier> privateRequiredTiers;
    /// The tier a [TierScope#PRIVATE] claim names, the last of [#privateRequiredTiers]; none when a private write falls back
    /// to every tier: no private durable tier, or write-behind (#2258).
    private final Option<TierLevel> privateClaimLevel;
    /// [TierScope#PRIVATE] writes that fell back to every tier: no private durable tier (#2258).
    private final AtomicLong privateFallbacks = new AtomicLong();

    /// What an [SharedDelete#IF_IDENTIFIED] orphan's block must pass to leave a shared tier; none passes until one is set.
    private final AtomicReference<java.util.function.Predicate<byte[]>> sharedDeleteIdentified = new AtomicReference<>(_ -> false);

    /// Every other tier: best-effort cache, a failure there is absorbed (#910).
    private final List<StorageTier> cacheTiers;
    private final MetadataStore metadataStore;
    private final WritePolicy writePolicy;
    private final Option<Path> logRoot;
    private final WriterGate writerGate;
    private final AppendLog.TornTailSink tornTailSink;
    private final Option<WriteBehindQueue> writeBehindQueue;

    private final AtomicReference<DegradeReporter> degrade = new AtomicReference<>(DegradeReporter.degradeReporter("storage"));

    /// Non-capacity promotion failures per cache tier, for the WARN-once-then-every-N policy (#910).
    private final Map<TierLevel, AtomicLong> promotionFailures = new ConcurrentHashMap<>();
    private final SingleFlightCache readCache = SingleFlightCache.singleFlightCache();
    /// Blocks whose private-tier bytes GC is deleting right now, keyed by id, each resolving when that
    /// deletion has finished. A [#put] whose claim succeeds while its id is here has claimed the slot
    /// GC just vacated and must not write until GC's tier deletes are done, or GC deletes the bytes
    /// it has just written (#801). One collection per id at a time: the only caller is the single
    /// scheduled maintenance tick, which awaits each block in turn, so `putIfAbsent` never loses --
    /// it is there so that a second collector for the same id would wait on the first's promise
    /// rather than replace it.
    private final Map<BlockId, Promise<Unit>> collecting = new ConcurrentHashMap<>();
    /// Claimed writes in flight, keyed by id, each resolving with its claimant's outcome once the claim is
    /// finalized or released (#1567). A put of the same content registers here BEFORE it claims, so a put
    /// that finds a registration waits for that write instead of deduplicating onto a claim whose bytes may
    /// never land -- a ref, cursor or checkpoint naming it would then name nothing.
    private final Map<BlockId, Promise<Unit>> writing = new ConcurrentHashMap<>();
    private final Consumer<BlockId> accessListener;
    private final int maxBlockBytes;
    private final List<StorageTier> durableTiers;
    private final AnchorRetention anchorRetention;
    /// The prune running for each anchor, resolving when it has finished; a write that finds one running starts none.
    private final Map<AnchorName, Promise<Unit>> anchorPrunes = new ConcurrentHashMap<>();
    private final Map<AnchorName, Long> anchorPrunePending = new ConcurrentHashMap<>();
    private final AtomicLong anchorPruneFailures = new AtomicLong();
    /// Levels of the tiers that are cluster-shared: a copy there is not this node's, so a record that places
    /// the block only on these tiers holds nothing of this node's to track.
    private final Set<TierLevel> sharedLevels;
    private final CacheMarkerLimits markerLimits;
    private final LongSupplier clockMillis;
    /// The cache-only markers in the metadata store: counted exactly on first use (a snapshot restore puts markers
    /// there before any read), then kept by every creation here, and re-counted by every [#sweepIdleMarkers]. A
    /// removal elsewhere is not seen until the next sweep, so it can only over-count, never let the table grow.
    ///
    /// A slot is RESERVED before the marker is claimed and confirmed (or given back) after, all under one lock, so
    /// racing readers cannot all pass a room check and overshoot the cap, and a recount never wipes a reservation
    /// that is still in flight: it can over-count for a moment (a marker already in the store whose claim has not
    /// been confirmed yet), never under-count.
    private final Set<WarmTicket> warmsInFlight = ConcurrentHashMap.newKeySet();
    private final Set<BlockId> deletesInFlight = ConcurrentHashMap.newKeySet();
    private final Object markerLock = new Object();
    private int cacheMarkers;
    private int pendingMarkerClaims;
    private boolean markersCounted;
    private final AtomicLong lastMarkerSweepMillis = new AtomicLong();

    /// Bounds on the cache-only markers that READS create for blocks this node does not own. A marker is
    /// created for every distinct block read from a shared tier, so without a bound the metadata store would
    /// grow with the cluster's whole working set. At `maxMarkers` no new marker is created until a sweep
    /// (at most one per `sweepIntervalMs`) has dropped the markers that hold nothing of this node's and have
    /// been idle for `idleMs`. A block read while the table is full is simply not tracked: it counts no
    /// access, exactly like the prefetch observation table at its cap.
    record CacheMarkerLimits(int maxMarkers, long idleMs, long sweepIntervalMs) {
        static final CacheMarkerLimits DEFAULT = cacheMarkerLimits(100_000, 600_000L, 5_000L);

        static CacheMarkerLimits cacheMarkerLimits(int maxMarkers, long idleMs, long sweepIntervalMs) {
            return new CacheMarkerLimits(maxMarkers, idleMs, sweepIntervalMs);
        }
    }

    DefaultStorageInstance(String name,
                           List<StorageTier> tiers,
                           MetadataStore metadataStore,
                           WritePolicy writePolicy,
                           Option<Path> logRoot,
                           AppendLog.TornTailSink tornTailSink) {
        this(name,
             tiers,
             metadataStore,
             writePolicy,
             logRoot,
             tornTailSink,
             DefaultStorageInstance::ignoreAccess,
             CacheMarkerLimits.DEFAULT);
    }

    DefaultStorageInstance(String name,
                           List<StorageTier> tiers,
                           MetadataStore metadataStore,
                           WritePolicy writePolicy,
                           Option<Path> logRoot,
                           AppendLog.TornTailSink tornTailSink,
                           Consumer<BlockId> accessListener,
                           CacheMarkerLimits markerLimits) {
        this(name,
             tiers,
             metadataStore,
             writePolicy,
             logRoot,
             tornTailSink,
             accessListener,
             markerLimits,
             System::currentTimeMillis);
    }

    /// Test seam: the clock marker idleness and sweep spacing are measured on.
    DefaultStorageInstance(String name,
                           List<StorageTier> tiers,
                           MetadataStore metadataStore,
                           WritePolicy writePolicy,
                           Option<Path> logRoot,
                           AppendLog.TornTailSink tornTailSink,
                           Consumer<BlockId> accessListener,
                           CacheMarkerLimits markerLimits,
                           LongSupplier clockMillis) {
        this(name,
             tiers,
             metadataStore,
             writePolicy,
             logRoot,
             tornTailSink,
             accessListener,
             markerLimits,
             clockMillis,
             DEFAULT_MAX_BLOCK_BYTES);
    }

    DefaultStorageInstance(String name,
                           List<StorageTier> tiers,
                           MetadataStore metadataStore,
                           WritePolicy writePolicy,
                           Option<Path> logRoot,
                           AppendLog.TornTailSink tornTailSink,
                           Consumer<BlockId> accessListener,
                           CacheMarkerLimits markerLimits,
                           LongSupplier clockMillis,
                           int maxBlockBytes) {
        this(name,
             tiers,
             metadataStore,
             writePolicy,
             logRoot,
             tornTailSink,
             accessListener,
             markerLimits,
             clockMillis,
             maxBlockBytes,
             AnchorRetention.DEFAULT,
             WriterGate.unguarded());
    }

    DefaultStorageInstance(String name,
                           List<StorageTier> tiers,
                           MetadataStore metadataStore,
                           WritePolicy writePolicy,
                           Option<Path> logRoot,
                           AppendLog.TornTailSink tornTailSink,
                           Consumer<BlockId> accessListener,
                           CacheMarkerLimits markerLimits,
                           LongSupplier clockMillis,
                           int maxBlockBytes,
                           AnchorRetention anchorRetention,
                           WriterGate writerGate) {
        this.maxBlockBytes = maxBlockBytes;
        this.anchorRetention = anchorRetention;
        this.accessListener = accessListener;
        this.markerLimits = markerLimits;
        this.clockMillis = clockMillis;
        this.name = name;
        this.tiers = List.copyOf(tiers);
        this.requiredTiers = requiredTiersOf(this.tiers);
        this.privateRequiredTiers = this.requiredTiers.stream().filter(tier -> !tier.isShared()).toList();
        this.durableTiers = this.tiers.stream().filter(StorageTier::isDurable).toList();
        this.cacheTiers = this.tiers.stream().filter(tier -> !requiredTiers.contains(tier)).toList();
        this.sharedLevels = sharedLevelsOf(this.tiers);
        this.metadataStore = metadataStore;
        this.writePolicy = writePolicy;
        this.privateClaimLevel = writePolicy == WritePolicy.WRITE_BEHIND || privateRequiredTiers.stream()
                                                                                                .noneMatch(StorageTier::isDurable)
                                 ? none()
                                 : some(privateRequiredTiers.getLast().level());
        this.logRoot = logRoot;
        this.writerGate = writerGate;
        this.tornTailSink = tornTailSink;
        this.writeBehindQueue = writePolicy == WritePolicy.WRITE_BEHIND
                                ? some(WriteBehindQueue.writeBehindQueue())
                                : none();
        writeBehindQueue.onPresent(WriteBehindQueue::activate);
        log.info("Storage instance '{}' created with {} tier(s), policy={}", name, tiers.size(), writePolicy);
    }

    @Override
    public int maxBlockBytes() {
        return maxBlockBytes;
    }

    @Override
    public Promise<BlockId> put(byte[] content) {
        return BlockId.blockId(content)
                      .async()
                      .flatMap(id -> handlePut(id, content));
    }

    @Override
    public Promise<Option<byte[]>> get(BlockId id) {
        return readCache.deduplicate(id,
                                     () -> waterfallRead(id))
                        .withSuccess(opt -> opt.onPresent(_ -> recordAccess(id)));
    }

    @Override
    public Promise<Boolean> exists(BlockId id) {
        return holdsOwnedRecord(id)
               ? Promise.success(true)
               : checkTiersForExistence(id, 0, _ -> true);
    }

    /// "Exists" means readable. A cache-only marker records that the block was read here once; the shared copy it
    /// pointed at may be gone, so a marker does not make the block exist -- the tiers are asked.
    ///
    /// A claim whose write has not reached its ack point is no record of a block either (SB-02): the tiers are
    /// asked, so `exists` answers what `get` would find. The same holds for a record whose bytes are in doubt (#4427).
    private boolean holdsOwnedRecord(BlockId id) {
        return ! metadataStore.isUnacknowledged(id)
               && metadataStore.bytesInDoubt(id)
                               .isEmpty()
               && metadataStore.getLifecycle(id)
                               .map(lc -> !lc.cacheOnly())
                               .or(false);
    }

    /// Fetches the block through the read waterfall only when no node-private tier holds it, and copies it
    /// into the cache tiers. The waterfall read is the one [#get] shares (single flight, integrity verified),
    /// but no access is recorded: this is this node acting on a hint, not a reader asking for the block.
    @Override
    public Promise<Boolean> warm(BlockId id) {
        return checkTiersForExistence(id, 0, tier -> !tier.isShared()).flatMap(held -> fetchUnlessHeld(held, id));
    }

    /// Asks only the tiers that are neither shared nor caches; see [StorageInstance#holdsPrivateDurableCopy].
    @Override
    public Promise<Boolean> holdsPrivateDurableCopy(BlockId id) {
        return checkTiersForExistence(id, 0, DefaultStorageInstance::isPrivateDurableTier);
    }

    private static boolean isPrivateDurableTier(StorageTier tier) {
        return ! tier.isShared() && tier.isDurable();
    }

    private Promise<Boolean> fetchUnlessHeld(boolean held, BlockId id) {
        return held || cacheTiers.isEmpty() || !roomToTrack(id)
               ? Promise.success(false)
               : warmGuarded(new WarmTicket(id, new AtomicBoolean()));
    }

    /// A prefetch in flight, which a [#delete] of the same block cancels: the bytes it is fetching are the block a
    /// delete is removing, and storing them afterwards would bring the deleted block back on this node.
    private record WarmTicket(BlockId id, AtomicBoolean cancelled) {
        void cancel() {
            cancelled.set(true);
        }

        boolean isCancelled() {
            return cancelled.get();
        }

        boolean isFor(BlockId block) {
            return id.equals(block);
        }
    }

    /// The ticket is registered BEFORE the tombstone is read, and [#delete] sets the tombstone BEFORE it looks for
    /// tickets, so a warm and a delete of one block cannot both miss each other: either the warm sees the delete in
    /// flight and does not start, or the delete finds the ticket and cancels it.
    private Promise<Boolean> warmGuarded(WarmTicket ticket) {
        warmsInFlight.add(ticket);

        return (deletesInFlight.contains(ticket.id())
                ? Promise.success(false)
                : readCache.deduplicate(ticket.id(),
                                        () -> waterfallRead(ticket.id()))
                           .flatMap(opt -> copyIfFound(ticket, opt))).withResult(_ -> warmsInFlight.remove(ticket));
    }

    /// A prefetch is refused, not half done, when the copy could not be tracked: a record already exists, or the
    /// marker table has room for one.
    private boolean roomToTrack(BlockId id) {
        return metadataStore.containsBlock(id) || hasRoomForMarker();
    }

    private Promise<Boolean> copyIfFound(WarmTicket ticket, Option<byte[]> found) {
        return found.fold(() -> Promise.success(false), content -> copyToCacheTiers(ticket, content));
    }

    /// The record comes first: a copy with no record is invisible to demotion (#886). The read that fetched
    /// the block normally created it; if it did not, a counted marker is claimed here and given back unless a
    /// cache tier accepted the copy, so a failed warm leaves no empty marker of its own. When there is neither a
    /// record nor a slot for one (another reader took the last slot since the room check), no copy is made.
    private Promise<Boolean> copyToCacheTiers(WarmTicket ticket, byte[] content) {
        var id = ticket.id();
        var created = claimWarmMarker(id);

        return created.isPresent() || metadataStore.containsBlock(id)
               ? promoteToCacheTiers(id, content).flatMap(_ -> settleWarm(ticket, created))
               : Promise.success(false);
    }

    private Option<BlockLifecycle> claimWarmMarker(BlockId id) {
        var marker = BlockLifecycle.cacheOnlyLifecycle(id, EnumSet.noneOf(TierLevel.class));

        return metadataStore.containsBlock(id) || !reserveMarkerSlot()
               ? Option.none()
               : claimReservedMarker(id, marker);
    }

    private Option<BlockLifecycle> claimReservedMarker(BlockId id, BlockLifecycle marker) {
        if (metadataStore.claimBlock(id, marker)) {
            confirmMarkerSlot();

            return Option.some(marker);
        }

        giveBackMarkerSlot();

        return Option.none();
    }

    private Promise<Boolean> settleWarm(WarmTicket ticket, Option<BlockLifecycle> created) {
        return ticket.isCancelled()
               ? takeBackCancelledWarm(ticket.id())
               : Promise.success(settleKeptWarm(ticket.id(), created));
    }

    private boolean settleKeptWarm(BlockId id, Option<BlockLifecycle> created) {
        var held = holdsPrivateCopy(id);

        if (!held) {
            created.onPresent(marker -> dropUnusedMarker(id, marker));
        }

        return held;
    }

    /// BER (compensate by inverse): a delete of this block landed while the warm was fetching it, so what the warm
    /// just stored is the deleted block coming back. The cache copies and the cache marker (the warm's own, or the
    /// one the read made) are taken out again. The delete's own pass may have run before they existed, so it cannot be
    /// relied on to remove them. Only the cache tiers are cleared, all a warm writes: a copy on a required tier belongs to a
    /// store that came after the delete, and that store was confirmed (#4427). Guarantee: a cancelled warm leaves on this
    /// node nothing that it stored; the mechanism is the ticket [#delete] cancels, checked after the store.
    private Promise<Boolean> takeBackCancelledWarm(BlockId id) {
        return deleteFromPrivateTiers(cacheTiers, id, 0).map(_ -> forgetCancelledMarker(id));
    }

    /// Test observation: prefetches that have not finished yet.
    int inFlightWarms() {
        return warmsInFlight.size();
    }

    private boolean forgetCancelledMarker(BlockId id) {
        metadataStore.getLifecycle(id)
                     .filter(BlockLifecycle::cacheOnly)
                     .onPresent(marker -> dropUnusedMarker(id, marker));

        return false;
    }

    private void dropUnusedMarker(BlockId id, BlockLifecycle marker) {
        if (metadataStore.releaseClaim(id, marker)) {
            forgetMarker();
        }
    }

    private boolean holdsPrivateCopy(BlockId id) {
        return metadataStore.getLifecycle(id)
                            .map(lc -> lc.presentIn()
                                         .stream()
                                         .anyMatch(level -> !sharedLevels.contains(level)))
                            .or(false);
    }

    @Override
    public Promise<Unit> createRef(String refName, BlockId id) {
        return metadataStore.computeLifecycle(id, BlockLifecycle::withRefCountIncrementedIfOwned)
                            .filter(BlockLifecycle::cacheOnly)
                            .isPresent()
               ? StorageError.CacheOnlyBlock.cacheOnlyBlock(id).promise()
               : Promise.success(nameBlock(refName, id));
    }

    private Unit nameBlock(String refName, BlockId id) {
        metadataStore.putRef(refName, id);

        return unit();
    }

    @Override
    public Option<BlockId> resolveRef(String refName) {
        return metadataStore.resolveRef(refName);
    }

    @Override
    public List<String> listRefs(String prefix) {
        return metadataStore.listAllRefs()
                            .keySet()
                            .stream()
                            .filter(name -> name.startsWith(prefix))
                            .toList();
    }

    @Override
    public Promise<Unit> deleteRef(String refName) {
        return dropRef(refName).mapToUnit();
    }

    @Override
    public Promise<Option<BlockId>> dropRef(String refName) {
        var displaced = metadataStore.removeRef(refName);

        displaced.onPresent(id -> metadataStore.computeLifecycle(id, BlockLifecycle::withRefCountDecremented));

        return Promise.success(displaced);
    }

    @Override
    public Promise<Unit> deleteRef(String refName, SharedDelete authority) {
        metadataStore.removeRef(refName)
                     .onPresent(id -> metadataStore.computeLifecycle(id,
                                                                     lc -> lc.withRefCountDecremented(authority)));

        return Promise.success(unit());
    }

    @Override
    public Promise<BlockId> putRef(String refName, byte[] content, TierScope scope) {
        return scope == TierScope.ALL
               ? putRef(refName, content)
               : BlockId.blockId(content)
                        .async()
                        .flatMap(id -> handlePrivatePut(id, content))
                        .map(id -> repointRef(refName, id).current());
    }

    @Override
    public Promise<BlockId> replaceRef(String refName, byte[] content, TierScope scope) {
        return putRef(refName, content, scope);
    }

    @Override
    public long privateScopeFallbacks() {
        return privateFallbacks.get();
    }

    @Override
    public Unit sharedDeleteIdentification(java.util.function.Predicate<byte[]> identified) {
        sharedDeleteIdentified.set(identified);

        return unit();
    }

    @Override
    public Promise<Unit> release(BlockId id) {
        metadataStore.computeLifecycle(id, BlockLifecycle::withRefCountDecremented);

        return Promise.success(unit());
    }

    @Override
    public Promise<BlockId> putRef(String refName, byte[] content) {
        return swapRef(refName, content).map(RefSwap::current);
    }

    @Override
    public Promise<RefSwap> swapRef(String refName, byte[] content) {
        return BlockId.blockId(content)
                      .async()
                      .flatMap(id -> handlePut(id, content))
                      .map(id -> repointRef(refName, id));
    }

    @Override
    public Promise<Unit> delete(BlockId id) {
        return Promise.success(id)
                      .map(this::announceDelete)
                      .flatMap(_ -> deleteFromAllTiers(id, 0))
                      .withFailure(_ -> metadataStore.doubtBytes(id))
                      .withSuccess(_ -> removeLifecycleMetadata(id, "deleted from all tiers"))
                      .withResult(_ -> deletesInFlight.remove(id));
    }

    /// The tombstone first, then the cancellation of every prefetch of this block already in flight (see
    /// [#warmGuarded] for why that order).
    private Unit announceDelete(BlockId id) {
        deletesInFlight.add(id);
        warmsInFlight.stream().filter(ticket -> ticket.isFor(id)).forEach(WarmTicket::cancel);

        return unit();
    }

    /// #801: the scan's verdict is only good until something touches the record, so the record is
    /// taken FIRST, by compare-and-remove against the scanned value -- a deduplicating put, a read
    /// or a ref that landed after the scan has changed it, the remove fails and nothing is deleted.
    /// Once the record is gone no put can deduplicate onto this block (its claim succeeds instead);
    /// `collecting` makes that claimant wait for the tier deletes so they cannot wipe its fresh
    /// write. A tier delete that fails puts the scanned record back (if no claimant has taken the
    /// slot) so the next cycle retries it, as it did when the record was removed last -- and does so
    /// INSIDE the resolution of the failed delete, before the claimant is released and before the
    /// returned promise resolves, never as an `onFailure` side effect (those run on the executor,
    /// after the caller has already seen the result).
    @Override
    public Promise<Boolean> deleteFromPrivateTiers(BlockLifecycle orphan) {
        var id = orphan.blockId();
        var done = Promise.<Unit> promise();

        collecting.putIfAbsent(id, done);
        if (!metadataStore.releaseClaim(id, orphan)) {
            finishCollecting(id, done);
            log.debug("Block {} touched since the GC scan, not collected", id);

            return Promise.success(false);
        }

        return deleteFromPrivateTiers(tiers, id, 0).fold(result -> collected(orphan, done, result));
    }

    /// #2258: [#deleteFromPrivateTiers]'s claim, then the SHARED tier first and the private tiers after, for an orphan whose
    /// record carries shared-delete authority. Shared first: the private copies are what this node still serves from, and a
    /// failed shared delete must leave them, so the record goes back and the next run retries the whole delete. An
    /// [SharedDelete#IF_IDENTIFIED] orphan is read first and goes the shared way only if [#sharedDeleteIdentification]'s
    /// predicate accepts its bytes; a block that fails it, or cannot be read, goes the private way.
    @Override
    public Promise<Boolean> deleteEverywhere(BlockLifecycle orphan) {
        if (orphan.sharedDelete() == SharedDelete.NONE) {
            return deleteFromPrivateTiers(orphan);
        }

        var id = orphan.blockId();
        var done = Promise.<Unit> promise();

        collecting.putIfAbsent(id, done);
        if (!metadataStore.releaseClaim(id, orphan)) {
            finishCollecting(id, done);
            log.debug("Block {} touched since the GC scan, not collected", id);

            return Promise.success(false);
        }

        return identifiedForSharedDelete(orphan).flatMap(shared -> deleteAuthorised(id, shared))
                                        .fold(result -> collected(orphan, done, result));
    }

    private Promise<Unit> deleteAuthorised(BlockId id, boolean shared) {
        return shared
               ? deleteFromSharedTiers(id, 0).flatMap(_ -> deleteFromPrivateTiers(tiers, id, 0))
               : deleteFromPrivateTiers(tiers, id, 0);
    }

    private Promise<Boolean> identifiedForSharedDelete(BlockLifecycle orphan) {
        return switch (orphan.sharedDelete()) {
            case AUTHORISED -> Promise.success(true);
            case NONE -> Promise.success(false);
            case IF_IDENTIFIED -> readFromAnyTier(orphan.blockId(), 0).map(read -> read.map(sharedDeleteIdentified.get()::test)
                                                                                       .or(false));
        };
    }

    /// The block's bytes from the first tier that holds them, private tiers first: no cache marker, no promotion, no record.
    /// A tier read that fails counts as "not there"; nothing found reads as none, which goes the private way.
    private Promise<Option<byte[]>> readFromAnyTier(BlockId id, int tierIndex) {
        if (tierIndex >= tiers.size()) {
            return Promise.success(none());
        }

        return tiers.get(tierIndex)
                    .get(id)
                    .recover(_ -> none())
                    .flatMap(read -> read.isPresent()
                                     ? Promise.success(read)
                                     : readFromAnyTier(id, tierIndex + 1));
    }

    private Promise<Boolean> collected(BlockLifecycle orphan, Promise<Unit> done, Result<Unit> result) {
        var id = orphan.blockId();

        result.onFailure(_ -> putBackInDoubt(orphan));
        finishCollecting(id, done);
        result.onSuccess(_ -> log.debug("Block {} deleted from private tiers; shared copy retained", id));

        return resolved(result.map(_ -> true));
    }

    /// The failed delete may have removed the block from an earlier tier, so the record comes back in doubt (#4427). The doubt
    /// is raised first: no put can find the record without it.
    @Contract
    private void putBackInDoubt(BlockLifecycle orphan) {
        metadataStore.doubtBytes(orphan.blockId());
        metadataStore.claimBlock(orphan.blockId(), orphan);
    }

    private void finishCollecting(BlockId id, Promise<Unit> done) {
        collecting.remove(id, done);
        done.succeed(unit());
    }

    @Override
    public Unit reportTo(DegradeReporter reporter) {
        degrade.set(reporter);
        writeBehindQueue.onPresent(queue -> queue.reportTo(reporter));

        return unit();
    }

    @Override
    @Contract
    public void shutdown() {
        writeBehindQueue.onPresent(WriteBehindQueue::deactivate);
        tiers.forEach(StorageTier::release);
        log.info("Storage instance '{}' shut down", name);
    }

    @Override
    public Promise<Unit> released() {
        return Promise.allOf(tiers.stream().map(StorageTier::released).toList()).mapToUnit();
    }

    @Override
    public Option<Path> logRoot() {
        return logRoot;
    }

    @Override
    public Result<AppendLog> openLog(String logName, long processPromise) {
        return logRoot.toResult(StorageError.LogsUnsupported.logsUnsupported(name))
                      .flatMap(root -> openLogUnder(root, logName, processPromise));
    }

    private Result<AppendLog> openLogUnder(Path root, String logName, long processPromise) {
        return logFileUnlessReserved(root, logName).flatMap(file -> writerGate.openLog(file,
                                                                                       () -> AppendLog.openUnder(root,
                                                                                                                 file,
                                                                                                                 tornTailSink,
                                                                                                                 processPromise)));
    }

    @Override
    public Result<List<String>> listLogs() {
        return logRoot.toResult(StorageError.LogsUnsupported.logsUnsupported(name))
                      .flatMap(DefaultStorageInstance::logNamesUnder);
    }

    @Override
    public Result<AppendLog.LogExtent> inspectLog(String logName, long processPromise) {
        return logRoot.toResult(StorageError.LogsUnsupported.logsUnsupported(name))
                      .flatMap(root -> logFile(root, logName))
                      .flatMap(file -> AppendLog.inspect(file, processPromise));
    }

    @Override
    public Result<AppendLog.RangePage> readLogRange(String logName,
                                                    long fromOffset,
                                                    int maxRecords,
                                                    long startPosition,
                                                    long heldBound) {
        return logRoot.toResult(StorageError.LogsUnsupported.logsUnsupported(name))
                      .flatMap(root -> logFile(root, logName))
                      .flatMap(file -> AppendLog.readRange(file, fromOffset, maxRecords, startPosition, heldBound));
    }

    @Override
    public Result<List<AppendLog.EpochStart>> readLogEpochHistory(String logName) {
        return logRoot.toResult(StorageError.LogsUnsupported.logsUnsupported(name))
                      .flatMap(root -> logFile(root, logName))
                      .flatMap(AppendLog::readEpochHistory);
    }

    /// Steps 1-3 of the interface doc, as a data dependency: the ref is repointed only in a continuation
    /// of the durable write, and the log's bound moves only in a continuation of the repoint. The block's writes carry
    /// [AhseDiskGuard.ReclaimProgress] (#4197, C-STR-Q10): a seal is what lets the log truncate, so it may use the disk
    /// guard's band below the critical watermark. The capability is created here and in [#putReclaimAnchor] only.
    @Override
    public Promise<BlockId> seal(AppendLog log, long fromOffset, long toOffset, String refName, byte[] block) {
        return checkSealable(fromOffset, toOffset).flatMap(_ -> checkBlockSize(block))
                            .async()
                            .flatMap(_ -> storeDurably(block,
                                                       new AhseDiskGuard.ReclaimProgress()))
                            .map(id -> repointRef(refName, id).current())
                            .map(id -> markSealed(log, toOffset, id));
    }

    @Override
    public Promise<Unit> putAnchor(AnchorName name, long version, byte[] value) {
        return putAnchor(name, version, value, AhseDiskGuard.NORMAL);
    }

    @Override
    public Promise<Unit> putReclaimAnchor(AnchorName name, long version, byte[] value) {
        return putAnchor(name, version, value, new AhseDiskGuard.ReclaimProgress());
    }

    private Promise<Unit> putAnchor(AnchorName name, long version, byte[] value, AhseDiskGuard.WriteClass writeClass) {
        if (version < 0) {
            return AnchorError.NegativeVersion.negativeVersion(name, version).promise();
        }

        return durableTiers.isEmpty()
               ? AnchorError.NoDurableTier.noDurableTier(this.name).promise()
               : allSucceeded(durableTiers.stream()
                                          .map(tier -> TierWrites.putAnchor(tier, name, version, value, writeClass))
                                          .toList()).withSuccess(_ -> startAnchorPrune(name, version))
                             .mapToUnit();
    }

    @Override
    public Promise<Option<Anchor>> latestAnchor(AnchorName name) {
        return durableTiers.isEmpty()
               ? AnchorError.NoDurableTier.noDurableTier(this.name).promise()
               : allSucceeded(durableTiers.stream()
                                          .map(tier -> tier.latestAnchor(name)
                                                           .withSuccess(_ -> reportAnchorReadable(anchorPart(tier, name)))
                                                           .withFailure(cause -> reportAnchorCorrupt(anchorPart(tier,
                                                                                                                name),
                                                                                                     cause)))
                                          .toList()).flatMap(found -> newestAnchor(name, found));
    }

    /// The prune running for `name`, if any. Test seam.
    Option<Promise<Unit>> anchorPruneInFlight(AnchorName name) {
        return option(anchorPrunes.get(name));
    }

    /// Tier prunes that failed since the instance was built. Test seam.
    long anchorPruneFailures() {
        return anchorPruneFailures.get();
    }

    /// Waits for every promise, so no write is still in flight when the call fails; then fails with the first failure's
    /// own cause, so a caller can tell [AnchorError.AnchorCorrupt] from a tier that could not answer.
    private static <T> Promise<List<T>> allSucceeded(List<Promise<T>> promises) {
        return Promise.allOf(promises).flatMap(DefaultStorageInstance::firstFailureOrValues);
    }

    private static <T> Promise<List<T>> firstFailureOrValues(List<Result<T>> results) {
        return Option.from(results.stream().filter(Result::isFailure).findFirst()).fold(() -> Result.allOf(results.stream()).async(),
                                                                                        failed -> failed.<List<T>> flatMap(_ -> Result.allOf(results.stream()))
                                                                                                        .async());
    }

    private Promise<Option<Anchor>> newestAnchor(AnchorName name, List<Option<Anchor>> found) {
        var held = found.stream().flatMap(Option::stream).toList();
        var newest = held.stream().max(Comparator.comparingLong(Anchor::version));

        return Option.from(newest).fold(() -> Promise.success(Option.<Anchor> none()),
                                        anchor -> held.stream()
                                                      .allMatch(other -> other.version() != anchor.version() || Arrays.equals(other.value(),
                                                                                                                              anchor.value()))
                                                  ? agreed(name, anchor)
                                                  : diverged(name, anchor.version()));
    }

    private Promise<Option<Anchor>> agreed(AnchorName name, Anchor anchor) {
        reportAnchorReadable(name.value() + "@diverged");

        return Promise.success(some(anchor));
    }

    private Unit reportAnchorReadable(String part) {
        degrade.get()
               .recoveredFor(OperatorWarningCode.STORAGE_ANCHOR_CORRUPT,
                             part,
                             "Anchor {} reads back as written again",
                             part);

        return unit();
    }

    private Promise<Option<Anchor>> diverged(AnchorName name, long version) {
        var cause = AnchorError.AnchorDiverged.anchorDiverged(name, version);

        reportAnchorCorrupt(name.value() + "@diverged", cause);

        return cause.promise();
    }

    /// What one anchor condition is keyed by: the tier's place among the durable tiers (two tiers may share a level) and
    /// the anchor's name.
    private String anchorPart(StorageTier tier, AnchorName name) {
        return name.value() + "@" + durableTiers.indexOf(tier) + ":" + tier.level();
    }

    private Unit reportAnchorCorrupt(String part, Cause cause) {
        if (cause instanceof AnchorError.AnchorCorrupt || cause instanceof AnchorError.AnchorDiverged || cause instanceof AnchorError.AnchorKeyMalformed) {
            degrade.get().degradedFor(OperatorWarningCode.STORAGE_ANCHOR_CORRUPT, part, "{}", cause);
        }

        return unit();
    }

    /// Records `version` as the newest one whose prune is owed, then runs a prune if none is running for `name`. A write
    /// that lands while a prune runs is not dropped: its version waits in `anchorPrunePending` and the running prune's
    /// finish starts the next one, so the last write is always pruned to (a skipped request would leave the newest
    /// retention + 2 versions on disk until some later write, which a final write never gets).
    private Unit startAnchorPrune(AnchorName name, long version) {
        anchorPrunePending.merge(name, version, Math::max);

        return runOwedAnchorPrune(name);
    }

    private Unit runOwedAnchorPrune(AnchorName name) {
        var running = Promise.<Unit> promise();

        if (anchorPrunes.putIfAbsent(name, running) == null) {
            Option.option(anchorPrunePending.remove(name))
                  .map(version -> version - anchorRetention.versions())
                  .filter(below -> below > 0)
                  .fold(() -> finishAnchorPrune(name, running),
                        below -> pruneBelow(name, below, running));
        }

        return unit();
    }

    private Unit pruneBelow(AnchorName name, long below, Promise<Unit> running) {
        Promise.allOf(durableTiers.stream()
                                  .map(tier -> tier.pruneAnchors(name,
                                                                 below,
                                                                 anchorRetention.scanLimit())
                                                   .withFailure(cause -> countPruneFailure(tier, name, cause)))
                                  .toList()).onResult(_ -> finishAnchorPrune(name, running));

        return unit();
    }

    private Unit countPruneFailure(StorageTier tier, AnchorName name, Cause cause) {
        anchorPruneFailures.incrementAndGet();
        log.warn("Pruning anchor {} on the {} tier of '{}' failed; a later write prunes again: {}",
                 name.value(),
                 tier.level(),
                 this.name,
                 cause.message());

        return unit();
    }

    /// Releases `name`, starts the prune a write owed meanwhile, and only then resolves `running`: a waiter on `running`
    /// that looks again finds the successor already registered.
    private Unit finishAnchorPrune(AnchorName name, Promise<Unit> running) {
        anchorPrunes.remove(name, running);
        if (anchorPrunePending.containsKey(name)) {
            runOwedAnchorPrune(name);
        }

        running.succeed(unit());

        return unit();
    }

    /// G2: never through [#put] -- see the interface doc. The touch is tried first, so a tier that holds the block costs
    /// one metadata-only refresh and no read.
    @Override
    public Promise<Unit> ensureHeld(BlockId id, TierLevel level) {
        return tierAt(level).fold(() -> noSuchTier(level), tier -> afterInFlight(id).flatMap(_ -> holdOn(tier, id)));
    }

    private Option<StorageTier> tierAt(TierLevel level) {
        return Option.from(tiers.stream().filter(tier -> tier.level() == level).findFirst());
    }

    private Promise<Unit> noSuchTier(TierLevel level) {
        return StorageError.NoSuchTier.noSuchTier(name, level).promise();
    }

    /// A write of the id in flight here ([#writing]) is waited for whatever its outcome -- a failed write undoes the copies
    /// it created, which must not include this one -- and then a collection ([#afterCollection]).
    private Promise<Unit> afterInFlight(BlockId id) {
        return option(writing.get(id)).or(Promise.success(unit()))
                     .fold(_ -> afterCollection(id));
    }

    private Promise<Unit> holdOn(StorageTier tier, BlockId id) {
        return refreshed(tier, id).flatMap(held -> held
                                                   ? Promise.success(unit())
                                                   : copyOnto(tier, id))
                        .map(_ -> observePresence(id,
                                                  tier.level()));
    }

    /// The tier's touch; false, so the block is written, when the tier refuses it with [StorageError.OperationUnsupported].
    /// Design-out, not a recovery: a tier without write times has no refresh to fail, and the write gives the same
    /// guarantee ("written no earlier than this call"). Every other failure of the touch fails the call.
    private static Promise<Boolean> refreshed(StorageTier tier, BlockId id) {
        return tier.touch(id)
                   .fold(touched -> touched.fold(DefaultStorageInstance::writtenInstead, Promise::success));
    }

    private static Promise<Boolean> writtenInstead(Cause cause) {
        return cause instanceof StorageError.OperationUnsupported
               ? Promise.success(false)
               : cause.promise();
    }

    private Promise<Unit> copyOnto(StorageTier target, BlockId id) {
        return verifiedCopy(id, target, 0).flatMap(found -> found.fold(() -> StorageError.BlockNotFound.blockNotFound(id).promise(),
                                                                       content -> target.put(id, content)));
    }

    /// The block's bytes from the first tier other than `target` that holds them, hash-checked against `id`. Unlike a
    /// read it leaves no cache marker, access or presence behind: it is a copy between this instance's own tiers.
    private Promise<Option<byte[]>> verifiedCopy(BlockId id, StorageTier target, int tierIndex) {
        if (tierIndex >= tiers.size()) {
            return Promise.success(none());
        }

        var tier = tiers.get(tierIndex);

        return tier == target
               ? verifiedCopy(id, target, tierIndex + 1)
               : tier.get(id)
                     .flatMap(found -> found.fold(() -> verifiedCopy(id, target, tierIndex + 1),
                                                  content -> hashChecked(id, content)));
    }

    private static Promise<Option<byte[]>> hashChecked(BlockId id, byte[] content) {
        return BlockId.blockId(content)
                      .async()
                      .flatMap(actual -> actual.equals(id)
                                         ? Promise.success(some(content))
                                         : StorageError.IntegrityError.integrityError(id, actual).promise());
    }

    private Unit observePresence(BlockId id, TierLevel level) {
        metadataStore.observeLifecycle(id, lc -> lc.withTierAdded(level));

        return unit();
    }

    @Override
    public String name() {
        return name;
    }

    @Override
    public List<TierInfo> tierInfo() {
        return tiers.stream()
                    .map(DefaultStorageInstance::toTierInfo)
                    .toList();
    }

    // --- Write flow ---
    private Promise<BlockId> handlePut(BlockId id, byte[] content) {
        return content.length > maxBlockBytes
               ? StorageError.BlockTooLarge.blockTooLarge(content.length, maxBlockBytes).promise()
               : claimOrAwait(id,
                              content,
                              sentinelFor(id),
                              this::writeThroughTiers,
                              this::deduplicateBlock,
                              this::handlePut);
    }

    /// #1567: one writer per id at a time. The caller registers its own promise in [#writing] before it
    /// claims. If another write is registered, this put waits for it and then goes round again (`again`):
    /// after a successful write its claim fails and it deduplicates onto the finished block; after a failed
    /// write the claim was released, so it claims and writes the block itself. Retrying rather than failing
    /// is deliberate: this put holds the content, and a first writer's failure (a full tier, a flaky disk)
    /// says nothing about whether this write can land -- if it cannot, this put fails on its own attempt.
    private Promise<BlockId> claimOrAwait(BlockId id,
                                          byte[] content,
                                          BlockLifecycle sentinel,
                                          Fn2<Promise<BlockId>, BlockId, byte[]> write,
                                          Fn2<Promise<BlockId>, BlockId, byte[]> deduplicate,
                                          Fn2<Promise<BlockId>, BlockId, byte[]> again) {
        var mine = Promise.<Unit> promise();

        return option(writing.putIfAbsent(id, mine)).fold(() -> claimAndWrite(id,
                                                                              content,
                                                                              sentinel,
                                                                              mine,
                                                                              write,
                                                                              deduplicate),
                                                          inFlight -> inFlight.fold(_ -> again.apply(id, content)));
    }

    /// No registered writer: either this put claims the id and writes it, or the block is already complete
    /// (every claimant registers first, so a claim that fails here is never someone's in-flight write).
    private Promise<BlockId> claimAndWrite(BlockId id,
                                           byte[] content,
                                           BlockLifecycle sentinel,
                                           Promise<Unit> mine,
                                           Fn2<Promise<BlockId>, BlockId, byte[]> write,
                                           Fn2<Promise<BlockId>, BlockId, byte[]> deduplicate) {
        if (!metadataStore.claimUnacknowledged(id, sentinel)) {
            finishWriting(id, mine, Result.unitResult());

            return deduplicate.apply(id, content);
        }

        return afterCollection(id).flatMap(_ -> write.apply(id, content))
                              .fold(result -> claimantDone(id, sentinel, mine, result));
    }

    /// The claim is released BEFORE the waiters are resumed, as a dependent step rather than an `onFailure`
    /// callback, so a waiter going round again finds the id free and claims it itself.
    private Promise<BlockId> claimantDone(BlockId id,
                                          BlockLifecycle sentinel,
                                          Promise<Unit> mine,
                                          Result<BlockId> result) {
        return result.fold(_ -> releaseOwnClaim(id),
                           _ -> Promise.success(unit()))
                     .flatMap(_ -> finishedWriting(id, mine, result));
    }

    private Promise<BlockId> finishedWriting(BlockId id, Promise<Unit> mine, Result<BlockId> result) {
        finishWriting(id, mine, result.mapToUnit());

        return resolved(result);
    }

    /// Released by id, not by comparison with the sentinel (#1602 B1): a read of the id during the write can
    /// add presence or an access to the claim record, and a compare-and-remove would then miss and leave a
    /// record claiming a block no tier holds -- which a retry deduplicates onto and "succeeds". The record is
    /// this writer's own: every other put of the id waits in [#writing] and adds nothing to it.
    ///
    /// A cache copy the failed put found already there (the claim replaced the cache-only marker that tracked it)
    /// is not the failed write's to lose: the record is put back as a marker over the cache tiers that still hold
    /// the block, or the copy would sit in memory where demotion cannot see it (#886). BER: the inverse of the
    /// claim's replacement.
    private Promise<Unit> releaseOwnClaim(BlockId id) {
        return checkTiersForExistence(id, 0, DefaultStorageInstance::isPrivateCacheTier).map(held -> settleReleasedClaim(id,
                                                                                                                         held));
    }

    private static boolean isPrivateCacheTier(StorageTier tier) {
        return ! tier.isShared() && !tier.isDurable();
    }

    private Unit settleReleasedClaim(BlockId id, boolean cacheCopyHeld) {
        if (cacheCopyHeld) {
            metadataStore.computeLifecycle(id, lc -> BlockLifecycle.cacheOnlyLifecycle(id, cacheLevelsIn(lc)));
        } else {
            metadataStore.removeLifecycle(id);
        }

        return unit();
    }

    private Set<TierLevel> cacheLevelsIn(BlockLifecycle record) {
        var cacheLevels = tiers.stream().filter(tier -> !tier.isDurable()).map(StorageTier::level).toList();

        return record.presentIn()
                     .stream()
                     .filter(cacheLevels::contains)
                     .collect(Collectors.toCollection(() -> EnumSet.noneOf(TierLevel.class)));
    }

    private void finishWriting(BlockId id, Promise<Unit> mine, Result<Unit> outcome) {
        writing.remove(id, mine);
        mine.resolve(outcome);
    }

    /// #801: a claim that succeeded because GC has just compare-and-removed this id's orphan record
    /// must let GC's in-flight tier deletes finish before writing. Registered before the remove, so
    /// a claimant that observed the removal observes the registration too.
    private Promise<Unit> afterCollection(BlockId id) {
        return option(collecting.get(id)).or(Promise.success(unit()));
    }

    /// Points `refName` at `newId`, decrementing whatever it previously pointed to. `newId`'s own
    /// reference count was already accounted for by [#handlePut] -- a fresh block starts at refCount
    /// 1, deduplication already incremented an existing one -- so this only has to release the
    /// superseded target. The metadata pointer swap itself is atomic; the credit (already applied by
    /// [#handlePut], before this call) and the decrement (applied here, after the swap) are only
    /// ordered, not atomic together -- a crash between the swap and the decrement over-counts the
    /// displaced block (never decremented, stays live). The swap-then-decrement order is still load-
    /// bearing for a different hazard: a concurrent GC scan can never observe a floor-clamped
    /// transient zero on a block that is, at that same instant, still genuinely live (#737).
    private RefSwap repointRef(String refName, BlockId newId) {
        var displaced = metadataStore.replaceRef(refName, newId);

        displaced.onPresent(oldId -> metadataStore.computeLifecycle(oldId, BlockLifecycle::withRefCountDecremented));

        return RefSwap.refSwap(newId, displaced);
    }

    /// The claim IS the block's lifecycle record -- there is no second one. It names the tier the
    /// active policy writes first, and [#trackNewBlock] finalizes it in place once the write lands. Until then
    /// it is an unacknowledged claim ([MetadataStore#claimUnacknowledged]): the record asserts "durably held
    /// per the ack point" and the write has not reached it, so no snapshot captures the claim and nothing
    /// reads it as the block (SB-02).
    private BlockLifecycle sentinelFor(BlockId id) {
        return BlockLifecycle.blockLifecycle(id, initialTier());
    }

    private TierLevel initialTier() {
        return writePolicy == WritePolicy.WRITE_BEHIND
               ? tiers.getFirst()
                      .level()
               : tiers.getLast()
                      .level();
    }

    /// The increment is the claim on an existing block, and it only counts if it LANDED: an empty
    /// result means the record vanished between the failed claim and this call -- GC compare-and-
    /// removed it (#801) -- so the id must not be handed out and the put goes round again, where its
    /// claim now succeeds and [#afterCollection] orders its write behind GC's tier deletes.
    private Promise<BlockId> deduplicateBlock(BlockId id, byte[] content) {
        return creditOwnedBlock(id).fold(() -> handlePut(id, content), _ -> reuseCredited(id, content, requiredTiers));
    }

    /// #4427: the credited record is reused as it is, unless its bytes are in doubt: then this node's tiers are asked first,
    /// and a block they do not hold is written to `required`. The credit is already taken, so the collector cannot remove what
    /// the tiers were found to hold; a write that fails gives it back and leaves the doubt for the next put.
    private Promise<BlockId> reuseCredited(BlockId id, byte[] content, List<StorageTier> required) {
        return metadataStore.bytesInDoubt(id)
                            .fold(() -> Promise.success(id),
                                  doubt -> heldOrWritten(id, content, required).withSuccess(_ -> metadataStore.confirmBytes(id,
                                                                                                                            doubt)))
                            .map(DefaultStorageInstance::deduplicated);
    }

    private Promise<BlockId> heldOrWritten(BlockId id, byte[] content, List<StorageTier> required) {
        return heldByEach(id, tiersProvingBytes(), 0).flatMap(held -> writeUnlessHeld(held, id, content, required));
    }

    private Promise<BlockId> writeUnlessHeld(boolean held, BlockId id, byte[] content, List<StorageTier> required) {
        return held
               ? Promise.success(id)
               : rewriteRequiredTiers(id, content, required, AhseDiskGuard.NORMAL);
    }

    /// The bytes must be on this node, so the shared tier is asked (a network round trip) only when no other tier is required.
    private List<StorageTier> tiersProvingBytes() {
        return privateRequiredTiers.isEmpty()
               ? requiredTiers
               : privateRequiredTiers;
    }

    /// A tier that cannot answer counts as not holding the block. FER toward writing: the write settles it, and fails the put
    /// if the tier is really down, as it does for a new block.
    private static Promise<Boolean> heldByEach(BlockId id, List<StorageTier> asked, int index) {
        if (index >= asked.size()) {
            return Promise.success(true);
        }

        return asked.get(index)
                    .exists(id)
                    .recover(_ -> false)
                    .flatMap(held -> heldByRest(held, id, asked, index + 1));
    }

    private static Promise<Boolean> heldByRest(boolean held, BlockId id, List<StorageTier> asked, int next) {
        return held
               ? heldByEach(id, asked, next)
               : Promise.success(false);
    }

    /// Credits a reference to the block's record, but only to a record this node owns. A cache-only marker
    /// is no duplicate to deduplicate onto -- it records that the block was READ here, never that it was
    /// written to this node's required tiers -- so it is left as it is and reported as empty, which sends
    /// the put round again to claim the id (a claim replaces a marker, see [MetadataStore#claimBlock]).
    private Option<BlockLifecycle> creditOwnedBlock(BlockId id) {
        return metadataStore.computeLifecycle(id, BlockLifecycle::withRefCountIncrementedIfOwned)
                            .filter(lc -> !lc.cacheOnly());
    }

    private static BlockId deduplicated(BlockId id) {
        log.debug("Block {} already stored, incremented refCount", id);

        return id;
    }

    /// #2258: [#handlePut] onto [#privateRequiredTiers]. The claim names the last private tier, so the record says where the
    /// block is and not REMOTE. With no private durable tier, or under write-behind, the write falls back to every tier and
    /// is counted: a cursor commit keeps working in that degraded mode at today's cost.
    private Promise<BlockId> handlePrivatePut(BlockId id, byte[] content) {
        return privateClaimLevel.fold(() -> privateFallbackPut(id, content), level -> claimPrivately(id, content, level));
    }

    private Promise<BlockId> privateFallbackPut(BlockId id, byte[] content) {
        privateFallbacks.incrementAndGet();

        return handlePut(id, content);
    }

    private Promise<BlockId> claimPrivately(BlockId id, byte[] content, TierLevel level) {
        return content.length > maxBlockBytes
               ? StorageError.BlockTooLarge.blockTooLarge(content.length, maxBlockBytes).promise()
               : claimOrAwait(id,
                              content,
                              BlockLifecycle.blockLifecycle(id, level),
                              (claimed, bytes) -> writeScoped(claimed, bytes, privateRequiredTiers, AhseDiskGuard.NORMAL),
                              (held, bytes) -> creditOwnedBlock(held).fold(() -> handlePrivatePut(held, bytes),
                                                                           _ -> reuseCredited(held,
                                                                                              bytes,
                                                                                              privateRequiredTiers)),
                              this::handlePrivatePut);
    }

    private Promise<BlockId> writeThroughTiers(BlockId id, byte[] content) {
        return writePolicy == WritePolicy.WRITE_BEHIND
               ? writeBehindToTiers(id, content)
               : writeToAllTiers(id, content);
    }

    /// The claimant's write: a required tier that fails after earlier ones succeeded undoes those first
    /// ([#undoRequiredWrites]), while the claim is still held.
    private Promise<BlockId> writeToAllTiers(BlockId id, byte[] content) {
        return writeScoped(id, content, requiredTiers, AhseDiskGuard.NORMAL);
    }

    private Promise<BlockId> writeScoped(BlockId id,
                                         byte[] content,
                                         List<StorageTier> required,
                                         AhseDiskGuard.WriteClass writeClass) {
        var lastLevel = required.getLast().level();

        return writeRequiredTiers(id,
                                  content,
                                  required,
                                  0,
                                  List.of(),
                                  writeClass).fold(result -> undoOnFailure(id, result))
                                 .map(_ -> recordRequiredPresence(id, required))
                                 .flatMap(_ -> promoteToCacheTiers(id, content))
                                 .map(_ -> trackNewBlock(id, lastLevel));
    }

    /// Sequential and fail-fast: a required tier that fails ends the write with a [RequiredTierFailed]
    /// listing the tiers on which THIS write created the copy. Presence is recorded only once every
    /// required tier holds the block ([#recordRequiredPresence]), so a failed write leaves no record saying
    /// a tier has it (#1602 B1).
    private Promise<Unit> writeRequiredTiers(BlockId id,
                                             byte[] content,
                                             List<StorageTier> required,
                                             int index,
                                             List<StorageTier> created,
                                             AhseDiskGuard.WriteClass writeClass) {
        if (index >= required.size()) {
            return Promise.success(unit());
        }

        var tier = required.get(index);

        return createdByThisWrite(tier, id).flatMap(fresh -> putRequired(tier, id, content, created, fresh, writeClass))
                                 .flatMap(next -> writeRequiredTiers(id, content, required, index + 1, next, writeClass));
    }

    private static Promise<List<StorageTier>> putRequired(StorageTier tier,
                                                          BlockId id,
                                                          byte[] content,
                                                          List<StorageTier> created,
                                                          boolean fresh,
                                                          AhseDiskGuard.WriteClass writeClass) {
        return TierWrites.put(tier, id, content, writeClass)
                         .mapError(cause -> RequiredTierFailed.requiredTierFailed(created, cause))
                         .map(_ -> withCreated(created, tier, fresh));
    }

    private static List<StorageTier> withCreated(List<StorageTier> created, StorageTier tier, boolean fresh) {
        return fresh
               ? Stream.concat(created.stream(),
                               Stream.of(tier))
                       .toList()
               : created;
    }

    /// Whether this write creates the tier's copy -- only such a copy may be undone (#1602 B2): a copy that
    /// was there before (written after the last metadata snapshot, say, and named by a KV checkpoint) is
    /// not this write's to delete. A shared tier is never undone, so it is not asked (its `exists` is a
    /// network round trip). An `exists` that fails counts as "was there": FER toward keeping a copy this
    /// write cannot prove it made.
    private static Promise<Boolean> createdByThisWrite(StorageTier tier, BlockId id) {
        return tier.isShared()
               ? Promise.success(false)
               : tier.exists(id)
                     .map(existed -> !existed)
                     .recover(_ -> false);
    }

    /// A required write that failed, and the tiers on which it had already CREATED the block. Internal to
    /// the write path: the caller sees `origin`.
    record RequiredTierFailed(List<StorageTier> created, Cause origin, String message) implements Cause.Wrapped {
        static RequiredTierFailed requiredTierFailed(List<StorageTier> created, Cause origin) {
            return new RequiredTierFailed(created, origin, origin.message());
        }
    }

    private static Cause originOf(Cause cause) {
        return cause instanceof RequiredTierFailed failed
               ? failed.origin()
               : cause;
    }

    /// #910's orphan, not reintroduced: a copy this write created on a required tier before a later required
    /// tier failed would sit there with no record once the claim is released, and GC -- driven by records --
    /// never collects it. So those copies, and only those (#1602 B2), are deleted first, as a dependent step,
    /// before the failure (its original cause) reaches the caller and before the claim is released.
    /// BER, best effort: a failed delete is logged at WARN and absorbed -- the orphan it leaves is the
    /// pre-fix outcome, and failing the put for it would change nothing the caller can act on. A shared
    /// tier is never undone: another node's copy of the same content-addressed block may live there.
    private Promise<Unit> undoOnFailure(BlockId id, Result<Unit> result) {
        return result.fold(cause -> undoRequiredWrites(id, cause), _ -> Promise.success(unit()));
    }

    private Promise<Unit> undoRequiredWrites(BlockId id, Cause cause) {
        var created = cause instanceof RequiredTierFailed failed
                      ? failed.created()
                      : List.<StorageTier> of();

        return deleteCreated(id, created, created.size() - 1).flatMap(_ -> originOf(cause).<Unit> promise());
    }

    private Promise<Unit> deleteCreated(BlockId id, List<StorageTier> created, int index) {
        if (index < 0) {
            return Promise.success(unit());
        }

        var tier = created.get(index);

        return tier.delete(id)
                   .recover(cause -> undoFailed(tier, id, cause))
                   .flatMap(_ -> deleteCreated(id, created, index - 1));
    }

    private static Unit undoFailed(StorageTier tier, BlockId id, Cause cause) {
        log.warn("Could not remove block {} from tier {} after a later required tier failed; it stays there "
                + "unreferenced and garbage collection will not find it: {}",
                 id,
                 tier.level(),
                 cause.message());

        return unit();
    }

    /// Every required tier now holds the block: record that on the block's record. The last tier's presence
    /// is the claim record itself ([#trackNewBlock]); the others are added to it.
    private Unit recordRequiredPresence(BlockId id, List<StorageTier> required) {
        required.stream()
                .filter(tier -> tier != required.getLast())
                .forEach(tier -> recordTierPresence(id,
                                                    tier.level()));

        return unit();
    }

    private static List<StorageTier> requiredTiersOf(List<StorageTier> tiers) {
        var last = tiers.getLast();
        var durableBefore = tiers.stream().filter(tier -> tier != last && tier.isDurable());

        return Stream.concat(durableBefore,
                             Stream.of(last))
                     .toList();
    }

    private Promise<BlockId> writeBehindToTiers(BlockId id, byte[] content) {
        var fastTier = tiers.getFirst();

        return fastTier.put(id, content)
                       .flatMap(_ -> enqueueRemainingTiers(id, content, fastTier))
                       .map(_ -> trackNewBlock(id,
                                               fastTier.level()));
    }

    private Promise<Unit> enqueueRemainingTiers(BlockId id, byte[] content, StorageTier fastTier) {
        var remaining = tiers.stream().filter(t -> t != fastTier).toList();

        return writeBehindQueue.fold(() -> Promise.success(unit()),
                                     queue -> enqueueNextTier(queue, id, content, remaining, 0));
    }

    private Promise<Unit> enqueueNextTier(WriteBehindQueue queue,
                                          BlockId id,
                                          byte[] content,
                                          List<StorageTier> remaining,
                                          int index) {
        if (index >= remaining.size()) {
            return Promise.success(unit());
        }

        return queue.enqueue(id,
                             content,
                             remaining.get(index))
                    .flatMap(_ -> enqueueNextTier(queue, id, content, remaining, index + 1));
    }

    private Promise<Unit> promoteToCacheTiers(BlockId id, byte[] content) {
        if (cacheTiers.isEmpty()) {
            return Promise.success(unit());
        }

        return promoteToNextCacheTier(id, content, cacheTiers, 0);
    }

    private Promise<Unit> promoteToNextCacheTier(BlockId id, byte[] content, List<StorageTier> cacheTiers, int index) {
        if (index >= cacheTiers.size()) {
            return Promise.success(unit());
        }

        var tier = cacheTiers.get(index);
        // The durable write has already succeeded by the time a cache tier is asked; a cache-tier
        // failure is recovered, not propagated, or the caller is told its durably stored data
        // failed (#910). The old chain logged "skipped" and then flatMapped the failure through.
        return tier.put(id, content)
                   .withSuccess(_ -> recordTierPresence(id,
                                                        tier.level()))
                   .fold(result -> result.fold(cause -> discardFailedPromotion(tier, id, cause),
                                               Promise::success))
                   .flatMap(_ -> promoteToNextCacheTier(id, content, cacheTiers, index + 1));
    }

    /// A cache tier that failed MID-WRITE can hold a truncated copy, and the read waterfall stops
    /// at the first tier that returns bytes — the corrupt copy would then fail every read with
    /// `IntegrityError` while the durable copy sits unreachable behind it (review of #1095, B-1,
    /// reproduced on a real `LocalDiskTier` under ENOSPC). So the failed promotion is followed by a
    /// best-effort `delete` on that tier, itself absorbed, before the chain moves on. A tier that
    /// refused BEFORE writing (`TierFull`) wrote nothing to discard, and the id may already hold a
    /// valid copy there from an earlier promotion — deleting it would evict a good cache entry on
    /// every re-promotion against a full tier (r3, a).
    private Promise<Unit> discardFailedPromotion(StorageTier tier, BlockId id, Cause cause) {
        logPromotionFailure(tier, id, cause);
        if (cause instanceof StorageError.TierFull) {
            return Promise.success(unit());
        }

        return tier.delete(id)
                   .recover(deleteCause -> discardFailed(tier, id, deleteCause));
    }

    private static Unit discardFailed(StorageTier tier, BlockId id, Cause cause) {
        log.warn("Cache tier {} could not discard the failed write of {}; a partial copy may remain and reads of it will fail their integrity check: {}",
                 tier.level(),
                 id,
                 cause.message());

        return unit();
    }

    /// `TierFull` is steady state on a hot tier and logs at DEBUG (a per-put WARN there is the
    /// #718 flood). Any OTHER cause means the tier is not working: the FIRST such failure per
    /// tier logs at WARN, then every `PROMOTION_FAILURE_WARN_EVERY`th with the running count, the
    /// rest at DEBUG — a dead cache tier is visible at INFO without flooding it (review of #1095,
    /// SF-1).
    private void logPromotionFailure(StorageTier tier, BlockId id, Cause cause) {
        if (cause instanceof StorageError.TierFull) {
            log.debug("Cache promotion to {} skipped for {}: tier full ({})", tier.level(), id, cause.message());

            return;
        }

        var failures = promotionFailures.computeIfAbsent(tier.level(), _ -> new AtomicLong()).incrementAndGet();

        if (failures == 1 || failures % PROMOTION_FAILURE_WARN_EVERY == 0) {
            log.warn("Cache promotion to {} FAILED for {} (failure #{} on this tier; the block is durable and reads fall through to the durable tier; further failures at DEBUG, next WARN at #{}): {}",
                     tier.level(),
                     id,
                     failures,
                     failures + PROMOTION_FAILURE_WARN_EVERY - failures % PROMOTION_FAILURE_WARN_EVERY,
                     cause.message());
        } else {
            log.debug("Cache promotion to {} failed for {} (failure #{}): {}",
                      tier.level(),
                      id,
                      failures,
                      cause.message());
        }
    }

    /// Finalizes the record that [#handlePut]'s claim already created -- an UPDATE, never a re-create.
    /// On the write-through path the cache-tier promotions have by now accumulated their presence
    /// onto that record via [#recordTierPresence]; the previous unconditional `createLifecycle`
    /// (a plain `put`) overwrote it with a durable-only record, so a block that was written and
    /// never read sat physically in the memory tier while `listBlocksByTier(MEMORY)` could not
    /// see it, and demotion was blind to it however far over its watermark the tier was (#886).
    /// The add is idempotent by construction (the claim names the same tier); the fallback keeps
    /// the pre-existing post-condition that a successful put always leaves a record, for the one
    /// case where the claim can vanish mid-write (a metadata restore that clears the map).
    ///
    /// This is the ack point: the claim is acknowledged last, once the record holds everything the write
    /// established, which is what makes it visible to snapshots and to presence checks (SB-02).
    private BlockId trackNewBlock(BlockId id, TierLevel initialTier) {
        metadataStore.computeLifecycle(id,
                                       lc -> lc.withTierAdded(initialTier))
                     .onEmpty(() -> metadataStore.createLifecycle(BlockLifecycle.blockLifecycle(id, initialTier)));
        metadataStore.acknowledgeClaim(id);
        log.debug("Block {} stored in tier {}", id, initialTier);

        return id;
    }

    // --- Log / seal flow ---
    private static Result<List<String>> logNamesUnder(Path root) {
        return AppendLog.logNamesUnder(root);
    }

    /// #2836: a name is accepted only if it matches the [#LOG_NAME] grammar, and only then is its first segment
    /// checked against the reserved set; nothing is resolved for a refused name, so no path is built for it.
    private static Result<Path> logFileUnlessReserved(Path root, String logName) {
        return Result.success(logName)
                     .filter(StorageError.InvalidLogName.invalidLogName(logName),
                             name -> LOG_NAME.matcher(name).matches())
                     .filter(StorageError.ReservedLogName.reservedLogName(logName),
                             DefaultStorageInstance::isNotReserved)
                     .flatMap(name -> logFile(root, name));
    }

    private static boolean isNotReserved(String validLogName) {
        return ! RESERVED_LOG_SEGMENTS.contains(firstSegment(validLogName).toLowerCase(Locale.ROOT));
    }

    private static String firstSegment(String logName) {
        var slash = logName.indexOf('/');

        return slash < 0
               ? logName
               : logName.substring(0, slash);
    }

    /// `name` resolves strictly under `root`: relative, and never climbing out of it with `..`.
    private static Result<Path> logFile(Path root, String logName) {
        var invalid = StorageError.InvalidLogName.invalidLogName(logName);

        return Result.lift(_ -> invalid,
                           () -> root.resolve(logName + LOG_SUFFIX))
                     .filter(invalid,
                             file -> isStrictlyUnder(root, file, logName));
    }

    private static boolean isStrictlyUnder(Path root, Path file, String logName) {
        var normalizedRoot = root.toAbsolutePath().normalize();
        var normalizedFile = file.toAbsolutePath().normalize();

        return ! logName.isBlank()
               && !Path.of(logName).isAbsolute()
               && normalizedFile.startsWith(normalizedRoot)
               && !normalizedFile.equals(normalizedRoot);
    }

    private Result<Unit> checkSealable(long fromOffset, long toOffset) {
        if (fromOffset < 0 || toOffset < fromOffset) {
            return StorageError.InvalidSealRange.invalidSealRange(fromOffset, toOffset).result();
        }

        return tiers.stream()
                    .anyMatch(StorageTier::isDurable)
               ? Result.unitResult()
               : StorageError.NoDurableTier.noDurableTier(name).result();
    }

    private Result<Unit> checkBlockSize(byte[] block) {
        return block.length > maxBlockBytes
               ? StorageError.BlockTooLarge.blockTooLarge(block.length, maxBlockBytes).result()
               : Result.unitResult();
    }

    /// A write-through put whatever the instance's policy. A block this instance already holds is
    /// credited and then written to the required tiers again: it may have been written behind
    /// ([WritePolicy#WRITE_BEHIND]) or before its durable tier existed, and a seal must not name a block
    /// it has not itself seen become durable. An in-flight write of the same block is waited for first
    /// ([#claimOrAwait]).
    private Promise<BlockId> storeDurably(byte[] content, AhseDiskGuard.WriteClass writeClass) {
        return BlockId.blockId(content)
                      .async()
                      .flatMap(id -> handleDurablePut(id, content, writeClass));
    }

    private Promise<BlockId> handleDurablePut(BlockId id, byte[] content, AhseDiskGuard.WriteClass writeClass) {
        var sentinel = BlockLifecycle.blockLifecycle(id,
                                                     tiers.getLast().level());

        return claimOrAwait(id,
                            content,
                            sentinel,
                            (claimed, bytes) -> writeScoped(claimed, bytes, requiredTiers, writeClass),
                            (held, bytes) -> rewriteDeduplicated(held, bytes, writeClass),
                            (again, bytes) -> handleDurablePut(again, bytes, writeClass));
    }

    /// The credit is taken first so GC cannot collect the block under the rewrite (#801); if the rewrite
    /// fails the credit is given back as a dependent step, before the caller sees the failure -- BER:
    /// the increment's inverse restores the count, and no ref names the block. An empty increment means
    /// GC removed the record meanwhile; the put goes round again as a fresh claim, as [#deduplicateBlock]
    /// does.
    private Promise<BlockId> rewriteDeduplicated(BlockId id, byte[] content, AhseDiskGuard.WriteClass writeClass) {
        return creditOwnedBlock(id).fold(() -> handleDurablePut(id, content, writeClass),
                                         _ -> rewriteRequiredTiers(id, content, requiredTiers, writeClass));
    }

    private Promise<BlockId> rewriteRequiredTiers(BlockId id,
                                                  byte[] content,
                                                  List<StorageTier> required,
                                                  AhseDiskGuard.WriteClass writeClass) {
        return writeRequiredTiers(id,
                                  content,
                                  required,
                                  0,
                                  List.of(),
                                  writeClass).mapError(DefaultStorageInstance::originOf)
                                 .withFailure(_ -> giveBackCredit(id))
                                 .map(_ -> recordRequiredPresence(id, required))
                                 .map(_ -> id);
    }

    private void giveBackCredit(BlockId id) {
        metadataStore.computeLifecycle(id, BlockLifecycle::withRefCountDecremented);
    }

    private static BlockId markSealed(AppendLog log, long toOffset, BlockId id) {
        log.markSealed(toOffset);

        return id;
    }

    // --- Read flow ---
    private Promise<Option<byte[]>> waterfallRead(BlockId id) {
        return waterfallReadFromTier(id, 0);
    }

    private Promise<Option<byte[]>> waterfallReadFromTier(BlockId id, int tierIndex) {
        if (tierIndex >= tiers.size()) {
            return Promise.success(none());
        }

        var tier = tiers.get(tierIndex);

        return tier.get(id)
                   .flatMap(opt -> handleTierReadResult(opt, id, tierIndex, tier));
    }

    private Promise<Option<byte[]>> handleTierReadResult(Option<byte[]> opt,
                                                         BlockId id,
                                                         int tierIndex,
                                                         StorageTier tier) {
        return opt.fold(() -> waterfallReadFromTier(id, tierIndex + 1),
                        content -> verifyAndReturn(id, content, tier));
    }

    private Promise<Option<byte[]>> verifyAndReturn(BlockId id, byte[] content, StorageTier tier) {
        return BlockId.blockId(content)
                      .async()
                      .flatMap(computedId -> completeVerification(computedId, id, content, tier));
    }

    private Promise<Option<byte[]>> completeVerification(BlockId computedId,
                                                         BlockId expectedId,
                                                         byte[] content,
                                                         StorageTier tier) {
        if (!computedId.equals(expectedId)) {
            log.warn("Integrity check failed in tier {} for block {}", tier.level(), expectedId);
            degrade.get()
                   .degraded(OperatorWarningCode.STORAGE_INTEGRITY_FAILED,
                             "Integrity check failed in tier {} for block {}: the stored copy does not hash to its id and the read failed; later failures of this instance are in the node log only",
                             tier.level(),
                             expectedId);

            return StorageError.IntegrityError.integrityError(expectedId, computedId).promise();
        }

        recordReadPresence(expectedId, tier);

        return Promise.success(some(content));
    }

    // --- Existence check ---
    private Promise<Boolean> checkTiersForExistence(BlockId id, int tierIndex, Predicate<StorageTier> inScope) {
        if (tierIndex >= tiers.size()) {
            return Promise.success(false);
        }

        return existsInScope(tiers.get(tierIndex), id, inScope).flatMap(found -> foundOrNext(found,
                                                                                             id,
                                                                                             tierIndex,
                                                                                             inScope));
    }

    private static Promise<Boolean> existsInScope(StorageTier tier, BlockId id, Predicate<StorageTier> inScope) {
        return inScope.test(tier)
               ? tier.exists(id)
               : Promise.success(false);
    }

    private Promise<Boolean> foundOrNext(boolean found, BlockId id, int tierIndex, Predicate<StorageTier> inScope) {
        return found
               ? Promise.success(true)
               : checkTiersForExistence(id, tierIndex + 1, inScope);
    }

    // --- Lifecycle helpers ---
    /// A read is an observation, not a metadata mutation (C-08): it lands in the metadata store's in-memory
    /// [AccessTracker], never in the block record, so it cannot move the snapshot trigger or the snapshot's bytes.
    private void recordAccess(BlockId id) {
        metadataStore.accessTracker().record(id);
        accessListener.accept(id);
    }

    @Contract
    static void ignoreAccess(BlockId id) {}

    private static Set<TierLevel> sharedLevelsOf(List<StorageTier> tiers) {
        var shared = EnumSet.noneOf(TierLevel.class);

        tiers.stream().filter(StorageTier::isShared).map(StorageTier::level).forEach(shared::add);

        return shared;
    }

    /// A read found `id` in `tier`. A node with a record just adds the presence. A node with none -- it did
    /// not write the block -- gets a cache-only marker, so its accesses are counted (promotion reads them)
    /// and any copy it keeps is visible to demotion. Two cases are not a cache and get none: the copy it just
    /// read is on a DURABLE tier (the block is this node's own data whose record was lost, and calling it a
    /// cache would let demotion evict the only durable copy), or the instance has no shared tier (nothing else
    /// holds the block, so this node's copy is the block).
    private void recordReadPresence(BlockId id, StorageTier tier) {
        metadataStore.observeLifecycle(id,
                                       lc -> lc.withTierAdded(tier.level()))
                     .onEmpty(() -> trackReadOnlyBlock(id, tier));
    }

    private void trackReadOnlyBlock(BlockId id, StorageTier tier) {
        if (!sharedLevels.isEmpty() && !tier.isDurable() && reserveMarkerSlot()) {
            createMarker(id, tier.level());
        }
    }

    /// The slot is already reserved ([#reserveMarkerSlot]). The claim loses to a writer or another reader that got
    /// there first; the slot is then given back and the presence is added to whatever record that left.
    private void createMarker(BlockId id, TierLevel level) {
        if (metadataStore.claimBlock(id,
                                     BlockLifecycle.cacheOnlyLifecycle(id, EnumSet.of(level)))) {
            confirmMarkerSlot();
        } else {
            giveBackMarkerSlot();
            metadataStore.observeLifecycle(id, lc -> lc.withTierAdded(level));
        }
    }

    /// Takes one marker slot atomically, so racing readers cannot all pass a room check and overshoot the cap.
    /// The caller must make the marker or give the slot back.
    private boolean reserveMarkerSlot() {
        countMarkersOnFirstUse();

        return tryReserveSlot() || sweepIdleMarkers() && tryReserveSlot();
    }

    private boolean tryReserveSlot() {
        synchronized (markerLock) {
            var hasRoom = cacheMarkers + pendingMarkerClaims < markerLimits.maxMarkers();

            if (hasRoom) {
                pendingMarkerClaims++;
            }

            return hasRoom;
        }
    }

    private void confirmMarkerSlot() {
        synchronized (markerLock) {
            pendingMarkerClaims--;
            cacheMarkers++;
        }
    }

    private void giveBackMarkerSlot() {
        synchronized (markerLock) {
            pendingMarkerClaims--;
        }
    }

    private void forgetMarker() {
        synchronized (markerLock) {
            cacheMarkers--;
        }
    }

    private boolean hasRoomForMarker() {
        countMarkersOnFirstUse();

        return markersInUse() < markerLimits.maxMarkers() || sweepIdleMarkers();
    }

    private int markersInUse() {
        synchronized (markerLock) {
            return cacheMarkers + pendingMarkerClaims;
        }
    }

    private void countMarkersOnFirstUse() {
        synchronized (markerLock) {
            if (!markersCounted) {
                markersCounted = true;
                cacheMarkers = (int) metadataStore.listAllLifecycles()
                                                  .stream()
                                                  .filter(BlockLifecycle::cacheOnly)
                                                  .count();
            }
        }
    }

    /// At most one sweep per interval; true when it left room for another marker.
    private boolean sweepIdleMarkers() {
        var now = clockMillis.getAsLong();
        var last = lastMarkerSweepMillis.get();

        return now - last >= markerLimits.sweepIntervalMs()
               && lastMarkerSweepMillis.compareAndSet(last, now)
               && reclaimIdleMarkers(now) < markerLimits.maxMarkers();
    }

    /// Drops the markers that track nothing of this node's -- every tier in the record is shared -- and have
    /// not been touched for the idle window, by compare-and-remove against the record as scanned (a read or
    /// put that landed since wins). Re-counts the markers left, which also corrects the drift in
    /// [#cacheMarkers]; returns that count.
    private int reclaimIdleMarkers(long now) {
        synchronized (markerLock) {
            var markers = metadataStore.listAllLifecycles().stream().filter(BlockLifecycle::cacheOnly).toList();
            var reclaimed = markers.stream()
                                   .filter(marker -> isIdleSharedOnly(marker, now))
                                   .filter(marker -> metadataStore.releaseClaim(marker.blockId(),
                                                                                marker))
                                   .count();
            var remaining = markers.size() - (int) reclaimed;

            cacheMarkers = remaining;
            log.debug("Cache marker sweep on '{}': {} reclaimed, {} left", name, reclaimed, remaining);

            return remaining + pendingMarkerClaims;
        }
    }

    private boolean isIdleSharedOnly(BlockLifecycle marker, long now) {
        return now - metadataStore.accessTracker()
                                  .lastAccessedAt(marker) >= markerLimits.idleMs() && sharedLevels.containsAll(marker.presentIn());
    }

    private void recordTierPresence(BlockId id, TierLevel tier) {
        metadataStore.computeLifecycle(id, lc -> lc.withTierAdded(tier));
    }

    private static TierInfo toTierInfo(StorageTier tier) {
        return TierInfo.tierInfo(tier.level(), tier.usedBytes(), tier.maxBytes());
    }

    // --- Delete flow ---
    private Promise<Unit> deleteFromAllTiers(BlockId id, int tierIndex) {
        if (tierIndex >= tiers.size()) {
            return Promise.success(unit());
        }

        return tiers.get(tierIndex)
                    .delete(id)
                    .flatMap(_ -> deleteFromAllTiers(id, tierIndex + 1));
    }

    /// The tiers of `from` that are not shared, in order, fail-fast.
    private static Promise<Unit> deleteFromPrivateTiers(List<StorageTier> from, BlockId id, int tierIndex) {
        if (tierIndex >= from.size()) {
            return Promise.success(unit());
        }

        var tier = from.get(tierIndex);

        return (tier.isShared()
                ? Promise.<Unit> success(unit())
                : tier.delete(id)).flatMap(_ -> deleteFromPrivateTiers(from, id, tierIndex + 1));
    }

    /// #2258: only the shared tiers, in tier order, fail-fast: the first half of [#deleteEverywhere].
    private Promise<Unit> deleteFromSharedTiers(BlockId id, int tierIndex) {
        if (tierIndex >= tiers.size()) {
            return Promise.success(unit());
        }

        var tier = tiers.get(tierIndex);

        return (tier.isShared()
                ? tier.delete(id)
                : Promise.<Unit> success(unit())).flatMap(_ -> deleteFromSharedTiers(id, tierIndex + 1));
    }

    /// #250 review: `delete` and `deleteFromPrivateTiers` diverge in what actually happened to the
    /// shared (DHT) tier -- one message for both hid that a "private tiers" deletion leaves the
    /// cluster-shared copy alive, which reads as data loss it is not.
    private void removeLifecycleMetadata(BlockId id, String outcome) {
        metadataStore.removeLifecycle(id);
        log.debug("Block {} {}", id, outcome);
    }
}
