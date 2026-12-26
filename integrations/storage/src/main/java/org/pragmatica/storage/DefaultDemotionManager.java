package org.pragmatica.storage;

import java.util.Comparator;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Collectors;

import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.utils.Causes;
import org.pragmatica.utility.warning.OperatorWarningCode;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.event.Level;

import static org.pragmatica.lang.Unit.unit;


/// Default implementation of DemotionManager.
/// Checks each tier's utilization against the high watermark, selects candidates
/// using the configured strategy, copies blocks to the next-slower tier,
/// and removes them from the current tier.
final class DefaultDemotionManager implements DemotionManager {
    private static final Logger log = LoggerFactory.getLogger(DefaultDemotionManager.class);

    private final List<StorageTier> tiers;
    private final MetadataStore metadataStore;
    private final DemotionConfig config;

    private static final Cause BLOCK_MISSING = Causes.cause("Block not present in source tier");
    /// In place of the bytes moved: the source tier is closed to writers, the pass has nothing left to do (#4748).
    private static final long SOURCE_CLOSED = -1L;

    private final AtomicReference<DemotionStats> stats = new AtomicReference<>(DemotionStats.empty());
    private volatile boolean active = false;
    private final AtomicBoolean refusing = new AtomicBoolean(false);
    /// Blocks whose delete at the source failed in this process and has not worked since (#4748).
    private final Set<BlockId> deleteFailed = ConcurrentHashMap.newKeySet();
    private final DegradeReporter degrade;

    DefaultDemotionManager(List<StorageTier> tiers, MetadataStore metadataStore, DemotionConfig config) {
        this(tiers, metadataStore, config, DegradeReporter.degradeReporter("demotion"));
    }

    DefaultDemotionManager(List<StorageTier> tiers,
                           MetadataStore metadataStore,
                           DemotionConfig config,
                           DegradeReporter degrade) {
        this.tiers = List.copyOf(tiers);
        this.metadataStore = metadataStore;
        this.config = config;
        this.degrade = degrade;
    }

    @Override
    public Result<Unit> activate() {
        active = true;

        return Result.success(unit());
    }

    @Override
    public Result<Unit> deactivate() {
        active = false;

        return Result.success(unit());
    }

    @Override
    public boolean isActive() {
        return active;
    }

    @Override
    public int demote() {
        if (!active) {
            return 0;
        }

        return timedDemotion();
    }

    @Override
    public DemotionStats stats() {
        return stats.get();
    }

    private int timedDemotion() {
        var startMs = System.currentTimeMillis();
        var result = demoteAllTiers();
        var endMs = System.currentTimeMillis();

        stats.updateAndGet(s -> s.withDemoted(result.count(), result.bytes(), endMs));
        log.debug("Demotion cycle completed: {} block(s) demoted, {} bytes moved in {}ms",
                  result.count(),
                  result.bytes(),
                  endMs - startMs);

        return result.count();
    }

    private DemotionResult demoteAllTiers() {
        var totalDemoted = 0;
        var totalBytes = 0L;

        for (var i = 0; i < tiers.size() - 1; i++) {
            var result = demoteFrom(i);

            totalDemoted += result.count();
            totalBytes += result.bytes();
        }

        return new DemotionResult(totalDemoted, totalBytes);
    }

    /// #1602 B3: a block never leaves its last durable copy. Demotion out of a durable tier
    /// ([StorageTier#isDurable]) goes to the next durable tier below it, skipping non-durable ones; when there
    /// is none, that tier is not demoted at all. Moving a block from the local disk to the in-memory DHT tier
    /// would discard the only copy that survives a power loss -- for a sealed segment, after its WAL range
    /// was truncated -- so capacity pressure there is refused rather than paid for with durability. The
    /// pressure surfaces instead as [StorageError.TierFull] on the next write that needs the tier (a required
    /// tier, so the write fails, typed) and as the WARN in [#refuseDurableDemotion].
    private DemotionResult demoteFrom(int sourceIndex) {
        var sourceTier = tiers.get(sourceIndex);

        return sourceTier.isDurable()
               ? nextDurableTier(sourceIndex).fold(() -> refuseDurableDemotion(sourceTier),
                                                   target -> demoteTier(sourceTier, target))
               : demoteTier(sourceTier, tiers.get(sourceIndex + 1));
    }

    private Option<StorageTier> nextDurableTier(int sourceIndex) {
        return Option.from(tiers.subList(sourceIndex + 1,
                                         tiers.size())
                                .stream()
                                .filter(StorageTier::isDurable)
                                .findFirst());
    }

    /// Once per pressure episode (reset when the tier drops back under its high watermark), so a tick every
    /// few minutes does not flood the log. The episode is also raised as an operator warning through [DegradeReporter].
    private DemotionResult refuseDurableDemotion(StorageTier sourceTier) {
        if (!isAboveHighWatermark(sourceTier)) {
            refusing.set(false);
            degrade.recovered(OperatorWarningCode.STORAGE_DEMOTION_REFUSED,
                              "Tier {} is back under its high watermark; demotion is no longer refused",
                              sourceTier.level());

            return DemotionResult.NONE;
        }

        if (refusing.compareAndSet(false, true)) {
            degrade.degraded(OperatorWarningCode.STORAGE_DEMOTION_REFUSED,
                             "Tier {} is above its high watermark ({} of {} bytes) and holds the only durable copy of its blocks: "
                            + "nothing is demoted. Writes that need it fail with TierFull once it is full; add capacity or a durable tier below it",
                             sourceTier.level(),
                             sourceTier.usedBytes(),
                             sourceTier.maxBytes());
        }

        return DemotionResult.NONE;
    }

    /// #250 review: mirrors the GC-side guard (`StorageInstance#deleteFromPrivateTiers`) rather than
    /// relying on the convention that a cluster-shared tier is placed last. A shared tier's local
    /// occupancy belief is not authoritative for demotion decisions any more than it is for deletion --
    /// treating it as a demotion SOURCE could evict a block this node still needs to serve locally on
    /// the strength of a watermark reading that has nothing to do with cluster-wide liveness.
    private DemotionResult demoteTier(StorageTier sourceTier, StorageTier targetTier) {
        if (sourceTier.isShared()) {
            return DemotionResult.NONE;
        }

        if (!isAboveHighWatermark(sourceTier)) {
            return DemotionResult.NONE;
        }

        return demoteCandidates(sourceTier, targetTier);
    }

    private DemotionResult demoteCandidates(StorageTier sourceTier, StorageTier targetTier) {
        var candidates = selectCandidates(sourceTier.level());
        var demotedCount = 0;
        var demotedBytes = 0L;

        for (var candidate : candidates) {
            if (isBelowLowWatermark(sourceTier)) {
                break;
            }

            var moved = demoteBlock(candidate, sourceTier, targetTier);

            if (moved == SOURCE_CLOSED) {
                break;
            }

            if (moved > 0) {
                demotedCount++;
                demotedBytes += moved;
            }
        }

        return new DemotionResult(demotedCount, demotedBytes);
    }

    private List<BlockLifecycle> selectCandidates(TierLevel tierLevel) {
        var candidates = metadataStore.listBlocksByTier(tierLevel);
        var access = metadataStore.accessTracker();
        var heldBack = readsDecide()
                       ? candidates.stream()
                                   .filter(access::isHeldBack)
                                   .map(BlockLifecycle::blockId)
                                   .collect(Collectors.toSet())
                       : Set.<BlockId> of();

        deleteFailed.removeIf(id -> !metadataStore.containsBlock(id));

        return candidates.stream()
                         .sorted(lastOf(Set.copyOf(deleteFailed)).thenComparing(rankingFor(heldBack,
                                                                                           comparatorForStrategy(access))))
                         .limit(config.batchSize())
                         .toList();
    }

    /// Files that cannot be deleted must not fill every batch: they are tried again after all other blocks.
    private static Comparator<BlockLifecycle> lastOf(Set<BlockId> failed) {
        return Comparator.comparing(lc -> failed.contains(lc.blockId()));
    }

    /// Candidates are only selected for a tier above its high watermark (see [#demoteTier]), so a block whose
    /// access is unknown is still eligible: pressure overrides the hold-back. The hold-back only orders them --
    /// before every block whose reads are known, oldest-created first among themselves. A block read since boot
    /// is proven active inside the window, an unknown one is colder evidence, so the unknown ones go first and the
    /// blocks read since boot keep the order the strategy gives them.
    private static Comparator<BlockLifecycle> rankingFor(Set<BlockId> heldBack, Comparator<BlockLifecycle> byStrategy) {
        Comparator<BlockLifecycle> byCreation = Comparator.comparingLong(BlockLifecycle::createdAt);
        Comparator<BlockLifecycle> heldBackFirst = Comparator.comparingInt(lc -> heldBack.contains(lc.blockId())
                                                                                 ? 0
                                                                                 : 1);

        return heldBackFirst.thenComparing((a, b) -> heldBack.contains(a.blockId())
                                                     ? byCreation.compare(a, b)
                                                     : byStrategy.compare(a, b));
    }

    /// Whether the strategy ranks by reads. AGE ranks by creation alone, so it has no use for access and an
    /// unknown access (a block untouched since boot) changes nothing for it.
    private boolean readsDecide() {
        return config.strategy() != DemotionStrategy.AGE;
    }

    private Comparator<BlockLifecycle> comparatorForStrategy(AccessTracker access) {
        return switch (config.strategy()) {
            case AGE -> Comparator.comparingLong(BlockLifecycle::createdAt);
            case LFU -> Comparator.comparingInt(access::accessCount);
            case LRU -> Comparator.comparingLong(access::lastAccessedAt);
            case SIZE_PRESSURE -> Comparator.comparingLong(access::lastAccessedAt);
        };
    }

    /// Synchronous block demotion. Uses .await() because demotion runs on a dedicated
    /// background thread, not on the hot path. Blocking here is intentional.
    private long demoteBlock(BlockLifecycle candidate, StorageTier sourceTier, StorageTier targetTier) {
        var blockId = candidate.blockId();

        return sourceTier.get(blockId)
                         .await()
                         .flatMap(opt -> opt.toResult(BLOCK_MISSING))
                         .fold(_ -> 0L,
                               content -> demoteContent(candidate, content, sourceTier, targetTier));
    }

    private long demoteContent(BlockLifecycle candidate,
                               byte[] content,
                               StorageTier sourceTier,
                               StorageTier targetTier) {
        if (isEvictable(candidate, sourceTier)) {
            return evictCopy(candidate.blockId(), content.length, sourceTier);
        }

        return isCopied(candidate, targetTier)
               ? completeBlockDemotion(candidate.blockId(), content.length, sourceTier, targetTier)
               : writeThenDelete(candidate.blockId(), content, sourceTier, targetTier);
    }

    /// Whether an earlier pass copied the block and only its delete is left. The record alone is no proof (a claim names a
    /// tier before the write lands), so the target is asked; one that cannot answer gets the copy again.
    private boolean isCopied(BlockLifecycle candidate, StorageTier targetTier) {
        return deleteFailed.contains(candidate.blockId()) && targetTier.exists(candidate.blockId())
                                                                       .await()
                                                                       .or(false);
    }

    /// A copy this node only cached ([BlockLifecycle#cacheOnly]) is dropped under pressure, never moved down:
    /// the block is held elsewhere, and moving it would turn a read or a prefetch into a permanent copy on
    /// a slower tier that nothing collects. Never from a durable tier -- a marker is created for blocks
    /// served from non-durable tiers only, so one naming a durable tier is not what it says.
    private static boolean isEvictable(BlockLifecycle candidate, StorageTier sourceTier) {
        return candidate.cacheOnly() && !sourceTier.isDurable();
    }

    /// Synchronous deletion. Uses .await() on a dedicated background thread.
    private long evictCopy(BlockId blockId, int contentLength, StorageTier sourceTier) {
        return sourceTier.delete(blockId)
                         .await()
                         .fold(cause -> logDeleteFailure(blockId, sourceTier, cause),
                               _ -> forgetEvictedCopy(blockId, contentLength, sourceTier));
    }

    private long forgetEvictedCopy(BlockId blockId, int contentLength, StorageTier sourceTier) {
        deleteFailed.remove(blockId);
        metadataStore.computeLifecycle(blockId,
                                       lc -> lc.withTierRemoved(sourceTier.level()));

        return contentLength;
    }

    /// Synchronous write-then-delete. Uses .await() on a dedicated background thread.
    private long writeThenDelete(BlockId blockId, byte[] content, StorageTier sourceTier, StorageTier targetTier) {
        return targetTier.put(blockId, content)
                         .await()
                         .fold(cause -> logWriteFailure(blockId, targetTier, cause),
                               _ -> completeBlockDemotion(blockId, content.length, sourceTier, targetTier));
    }

    private long logWriteFailure(BlockId blockId, StorageTier targetTier, Cause cause) {
        log.debug("Demotion write to {} failed for {}: {}", targetTier.level(), blockId, cause.message());

        return 0L;
    }

    /// Synchronous deletion. Uses .await() on a dedicated background thread.
    private long completeBlockDemotion(BlockId blockId,
                                       int contentLength,
                                       StorageTier sourceTier,
                                       StorageTier targetTier) {
        return sourceTier.delete(blockId)
                         .await()
                         .fold(cause -> keepBothCopies(blockId, sourceTier, targetTier, cause),
                               _ -> recordMove(blockId, contentLength, sourceTier, targetTier));
    }

    private long recordMove(BlockId blockId, int contentLength, StorageTier sourceTier, StorageTier targetTier) {
        deleteFailed.remove(blockId);
        updateMetadataAfterDemotion(blockId, sourceTier.level(), targetTier.level());

        return contentLength;
    }

    /// #4748: the copy in the target tier is written and the one at the source is still there, so the record names both.
    private long keepBothCopies(BlockId blockId, StorageTier sourceTier, StorageTier targetTier, Cause cause) {
        metadataStore.computeLifecycle(blockId,
                                       lc -> lc.withTierAdded(targetTier.level()));

        return logDeleteFailure(blockId, sourceTier, cause);
    }

    /// FER (degrade forward): a failed delete at the source is absorbed, because the record still names the source tier and
    /// a later pass tries the delete again. The first failure of a block is logged at WARN, the next ones at DEBUG. A source
    /// closed to writers refuses every later delete too: that ends the pass, quietly.
    private long logDeleteFailure(BlockId blockId, StorageTier sourceTier, Cause cause) {
        var closed = cause instanceof WriterGate.Closed;
        var level = !closed && deleteFailed.add(blockId)
                    ? Level.WARN
                    : Level.DEBUG;

        log.atLevel(level).log("Demotion could not delete {} from {}: {}", blockId, sourceTier.level(), cause.message());

        return closed
               ? SOURCE_CLOSED
               : 0L;
    }

    private void updateMetadataAfterDemotion(BlockId blockId, TierLevel sourceLevel, TierLevel targetLevel) {
        metadataStore.computeLifecycle(blockId,
                                       lc -> lc.withTierRemoved(sourceLevel)
                                               .withTierAdded(targetLevel));
    }

    private boolean isAboveHighWatermark(StorageTier tier) {
        return utilization(tier) > config.highWatermark();
    }

    private boolean isBelowLowWatermark(StorageTier tier) {
        return utilization(tier) < config.lowWatermark();
    }

    private static double utilization(StorageTier tier) {
        return tier.maxBytes() == 0
               ? 0.0
               : (double) tier.usedBytes() / tier.maxBytes();
    }

    private record DemotionResult(int count, long bytes) {
        static final DemotionResult NONE = new DemotionResult(0, 0);
    }
}
