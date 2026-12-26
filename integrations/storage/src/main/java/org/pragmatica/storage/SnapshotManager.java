package org.pragmatica.storage;

import org.pragmatica.lang.Contract;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;


/// Manages automatic metadata snapshots to local disk.
/// Runs on each node independently -- dual-condition trigger (mutation count OR time interval).
public interface SnapshotManager {
    /// Check if a snapshot is needed and take one if so.
    /// Called after metadata mutations.
    @Contract
    void maybeSnapshot();

    /// Force a snapshot regardless of triggers.
    @Contract
    void forceSnapshot();

    /// Force a snapshot and return exactly what was written, or why nothing was (#1604) -- for a caller that
    /// acts on "this state is now on disk" and must not act when the write failed.
    default Result<MetadataSnapshot> snapshotNow() {
        return SnapshotError.General.SNAPSHOT_NOW_UNSUPPORTED.result();
    }

    /// Ends the writing for good (#4735): no snapshot write starts after this call, whoever asks for one, and the returned promise
    /// resolves when the write that is running, if any, has ended. The wait has no bound of its own; the caller sets one. An
    /// implementation that writes nothing has nothing to wait for.
    default Promise<Unit> stopWriting() {
        return Promise.unitPromise();
    }

    /// Restore metadata from the latest local disk snapshot. Three outcomes, kept apart (#1013):
    /// success with the snapshot when one restored (#1353: possibly an older retained one, WARNed);
    /// success with none when NOTHING is on disk -- no `LATEST` and no snapshot file, established
    /// by looking, never inferred from a read that failed; failure when something is on disk and
    /// none of it restores. A caller that signals readiness must not do so on the third.
    Result<Option<MetadataSnapshot>> restoreFromLatest();
    /// Current snapshot epoch.
    long lastSnapshotEpoch();
    /// Timestamp of the last snapshot in milliseconds since epoch.
    long lastSnapshotTimestamp();

    /// Factory method.
    static SnapshotManager snapshotManager(MetadataStore metadataStore, SnapshotConfig config) {
        return new DefaultSnapshotManager(metadataStore, config);
    }

    /// Factory method for an instance that reports its snapshot failures and fallbacks through `degrade`.
    static SnapshotManager snapshotManager(MetadataStore metadataStore,
                                           SnapshotConfig config,
                                           DegradeReporter degrade) {
        return new DefaultSnapshotManager(metadataStore, config, degrade);
    }

    /// As above, on a volume that `writerGate` gives up: no snapshot file is written or deleted once the gate is closed.
    static SnapshotManager snapshotManager(MetadataStore metadataStore,
                                           SnapshotConfig config,
                                           DegradeReporter degrade,
                                           WriterGate writerGate) {
        return new DefaultSnapshotManager(metadataStore, config, degrade, writerGate);
    }

    /// Inert implementation for an instance that keeps nothing on disk (#3923): it writes no snapshot, a restore finds none, and
    /// [#snapshotNow] fails, because its callers act on "this state is now on disk".
    SnapshotManager NOOP = new NoOpSnapshotManager();
}

final class NoOpSnapshotManager implements SnapshotManager {
    @Contract
    @Override
    public void maybeSnapshot() {}

    @Contract
    @Override
    public void forceSnapshot() {}

    @Override
    public Result<MetadataSnapshot> snapshotNow() {
        return SnapshotError.General.NO_SNAPSHOTS_ON_DISK.result();
    }

    @Override
    public Result<Option<MetadataSnapshot>> restoreFromLatest() {
        return Result.success(Option.none());
    }

    @Override
    public long lastSnapshotEpoch() {
        return 0L;
    }

    @Override
    public long lastSnapshotTimestamp() {
        return 0L;
    }
}
