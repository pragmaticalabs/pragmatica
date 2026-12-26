package org.pragmatica.storage;

import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Unit;


/// Storage tier interface -- implementations provide get/put/delete for content-addressed blocks.
public interface StorageTier {
    Promise<Option<byte[]>> get(BlockId id);
    Promise<Unit> put(BlockId id, byte[] content);
    Promise<Unit> delete(BlockId id);
    Promise<Boolean> exists(BlockId id);
    TierLevel level();
    long usedBytes();
    long maxBytes();

    /// True when this tier is a cluster-wide shared store (e.g. DHT-backed) rather than
    /// node-private. Node-local garbage collection must never delete a block from a shared
    /// tier on the strength of this node's own refcount belief -- another node may still hold
    /// a live reference. Defaults to false; only a shared-tier implementation overrides it.
    default boolean isShared() {
        return false;
    }

    /// True when a successful [#put] means the block survives a power loss or a kernel crash on
    /// this node -- the bytes and the entries naming them are on the device, not only in the page
    /// cache or in memory. Every write a storage instance acknowledges must have landed on every
    /// durable tier it holds (#1567); a non-durable tier is a cache. Defaults to false. True for
    /// [LocalDiskTier], for the [RemoteTier] a node builds from `[storage.<instance>.shared] kind = "s3"`
    /// ([RemoteTier#durableRemoteTier], #249: the put resolved on the provider's 200, so "survives" means
    /// the provider's durability, not Aether's), and for a wrapper delegating to either. An in-memory DHT
    /// tier is NOT durable however many peers hold a copy (#1544), and a [RemoteTier] built by its test or
    /// pre-#249 factories reports false.
    default boolean isDurable() {
        return false;
    }

    /// What this tier holds of `id` (A2b): its size and when it was last written or refreshed ([BlockStat]), or none when
    /// the tier does not hold it. A tier that cannot answer fails; it never reports none for "unknown". The default
    /// refuses with [StorageError.OperationUnsupported].
    default Promise<Option<BlockStat>> stat(BlockId id) {
        return StorageError.OperationUnsupported.operationUnsupported(level(), "stat").promise();
    }

    /// One page of at most `limit` blocks this tier holds in `shard`, after `after` (A2b). Paging and ordering are
    /// [KeyShard]'s: ascending hex id, the next cursor present only on a full page. A block written or deleted while the
    /// pages are walked may or may not appear; every block held throughout appears exactly once. A limit below 1 or a
    /// cursor no scan handed out fails with [StorageError.InvalidScan]. Anchors and other non-block files are never
    /// listed. The default refuses with [StorageError.OperationUnsupported]: a sweep must not read a tier it cannot list
    /// as an empty one.
    default Promise<Page<BlockStat>> scan(KeyShard shard, Option<Cursor> after, int limit) {
        return StorageError.OperationUnsupported.operationUnsupported(level(), "scan").promise();
    }

    /// Refreshes the write time [#stat] reports for `id` to the time of this call, without the caller rewriting the
    /// block's bytes (A2b, G2: the freshness refresh of cluster GC, spec v2 §A1.5). Resolves `true` once the refresh
    /// would survive what [#put] survives on this tier, `false` when the tier does not hold the block -- nothing is
    /// created then. The default refuses with [StorageError.OperationUnsupported].
    default Promise<Boolean> touch(BlockId id) {
        return StorageError.OperationUnsupported.operationUnsupported(level(), "touch").promise();
    }

    /// Writes `value` as version `version` (at least 0) of anchor `name`, and resolves once that version would survive
    /// what [#put] survives on this tier: on a durable tier, the device (file and directory forced) or the provider's
    /// acknowledgement. Writing a version again replaces it. Every write of one version must carry the same value: that is
    /// the caller's duty, not checked here, so a different value replaces the old one silently; only a read across
    /// tiers notices ([AnchorError.AnchorDiverged]).
    ///
    /// The default stores nothing on a non-durable tier, which was never a cold-boot source, and REFUSES on a durable one
    /// with [AnchorError.AnchorsUnsupported]: a durable tier that answered "nothing stored" would lose every name
    /// anchored on it at the next cold boot.
    default Promise<Unit> putAnchor(AnchorName name, long version, byte[] value) {
        return isDurable()
               ? AnchorError.AnchorsUnsupported.anchorsUnsupported(level()).promise()
               : Promise.unitPromise();
    }

    /// The highest version of anchor `name` this tier holds, or none. A newest version that cannot be read back as
    /// written fails with [AnchorError.AnchorCorrupt]; an older version is never returned in its place. The default is
    /// none on a non-durable tier and [AnchorError.AnchorsUnsupported] on a durable one, as for [#putAnchor].
    default Promise<Option<Anchor>> latestAnchor(AnchorName name) {
        return isDurable()
               ? AnchorError.AnchorsUnsupported.anchorsUnsupported(level()).promise()
               : Promise.success(Option.none());
    }

    /// Removes versions of anchor `name` below `below`, examining at most `scanLimit` versions from the newest end (a
    /// tier that lists cheaply may examine all of them). Never removes a version at or above `below`. Best effort: a
    /// version missed now is removed by a later call. The default removes nothing.
    default Promise<Unit> pruneAnchors(AnchorName name, long below, int scanLimit) {
        return Promise.unitPromise();
    }

    /// Gives up whatever the tier holds exclusively: the mount claim of a [LocalDiskTier]. Called once, when the
    /// storage instance shuts down. Defaults to nothing.
    default Unit release() {
        return Unit.unit();
    }

    /// Resolves when what [#release] gives up has been given up, which is after the last change to it has ended. It has no bound of its
    /// own; the caller sets one. A tier that holds nothing has nothing to wait for.
    default Promise<Unit> released() {
        return Promise.unitPromise();
    }

    /// Hands the tier the degrade reporter of the instance it belongs to, so a condition only the tier can see (a durable disk
    /// tier that is full) reaches the operator. Called once, when the instance is assembled. Defaults to nothing.
    default Unit reportTo(DegradeReporter reporter) {
        return Unit.unit();
    }
}
