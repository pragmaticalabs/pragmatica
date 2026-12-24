// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.node.backup;

import java.util.List;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;

import org.pragmatica.aether.node.ClusterIncarnationRegistrar.RetryScheduler;
import org.pragmatica.aether.slice.kvstore.AetherKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.BackupRemoteKey;
import org.pragmatica.aether.slice.kvstore.AetherValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.BackupRemoteState;
import org.pragmatica.aether.slice.kvstore.AetherValue.BackupRemoteValue;
import org.pragmatica.aether.slice.kvstore.RemoteBackup;
import org.pragmatica.cluster.state.kvstore.KVCommand;
import org.pragmatica.cluster.state.kvstore.KVStore;
import org.pragmatica.cluster.state.kvstore.KVStoreNotification.ValuePut;
import org.pragmatica.cluster.state.kvstore.LeaderKey;
import org.pragmatica.cluster.state.kvstore.LeaderValue;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.leader.LeaderNotification;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Contract;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.io.TimeSpan;
import org.pragmatica.lang.utils.Causes;
import org.pragmatica.lang.utils.SharedScheduler;
import org.pragmatica.utility.ULID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;


/// #2981 — commits whether the cluster has a remote backup ([BackupRemoteKey]) from the leader's own `[backup]`, and warns on every node whose
/// `[backup]` says something else.
///
/// Leader-armed, confirmed by a fresh read and retried on bounded backoff, like [org.pragmatica.aether.node.ClusterIncarnationRegistrar]. Unlike it,
/// nothing latches for good: every leadership runs a pass, because a leader without a remote can have written the key first.
///
///   - **What is written.** Over an absent key, the leader's own setting. Over anything else, only "remote", and only by a leader that has one.
///     Over a committed "remote" nothing is submitted, and a leader without a remote submits nothing over a value it cannot read either.
///   - **By whom.** Only under a committed leader record that names this node, so a node just deposed cannot write under its successor's authority.
///   - **The warning.** Once per committed answer and leadership. A leader that has a remote does not warn: it is about to replace the value.
public final class BackupRemoteRegistrar {
    private static final Logger LOG = LoggerFactory.getLogger(BackupRemoteRegistrar.class);
    static final TimeSpan INITIAL_BACKOFF = TimeSpan.timeSpan(500L).millis();
    static final TimeSpan MAX_BACKOFF = TimeSpan.timeSpan(30L).seconds();

    private static final Cause NOT_THE_COMMITTED_LEADER = Causes.cause("Not the committed leader: the remote backup setting is not written");

    private static final Cause NOT_YET_COMMITTED = Causes.cause("The remote backup setting is not yet committed");

    private final NodeId self;
    private final KVStore<AetherKey, AetherValue> kvStore;
    private final Function<List<KVCommand<AetherKey>>, Promise<List<Object>>> applier;
    private final boolean hasRemote;
    private final BackupWarning.Sink warnings;
    private final RetryScheduler scheduler;
    private final AtomicBoolean leader = new AtomicBoolean(false);

    private final AtomicReference<Option<ScheduledFuture<?>>> pendingRetry = new AtomicReference<>(Option.none());

    private final AtomicReference<TimeSpan> nextBackoff = new AtomicReference<>(INITIAL_BACKOFF);
    /// The committed answer already warned about under the current leadership; [RemoteBackup#ABSENT] when none was.
    private final AtomicReference<RemoteBackup> warned = new AtomicReference<>(RemoteBackup.ABSENT);

    private BackupRemoteRegistrar(NodeId self,
                                  KVStore<AetherKey, AetherValue> kvStore,
                                  Function<List<KVCommand<AetherKey>>, Promise<List<Object>>> applier,
                                  boolean hasRemote,
                                  BackupWarning.Sink warnings,
                                  RetryScheduler scheduler) {
        this.self = self;
        this.kvStore = kvStore;
        this.applier = applier;
        this.hasRemote = hasRemote;
        this.warnings = warnings;
        this.scheduler = scheduler;
    }

    /// Production factory bound to the process-wide [SharedScheduler].
    public static BackupRemoteRegistrar backupRemoteRegistrar(NodeId self,
                                                              KVStore<AetherKey, AetherValue> kvStore,
                                                              Function<List<KVCommand<AetherKey>>, Promise<List<Object>>> applier,
                                                              boolean hasRemote,
                                                              BackupWarning.Sink warnings) {
        return backupRemoteRegistrar(self, kvStore, applier, hasRemote, warnings, SharedScheduler::schedule);
    }

    /// Test factory accepting an explicit scheduler seam.
    static BackupRemoteRegistrar backupRemoteRegistrar(NodeId self,
                                                       KVStore<AetherKey, AetherValue> kvStore,
                                                       Function<List<KVCommand<AetherKey>>, Promise<List<Object>>> applier,
                                                       boolean hasRemote,
                                                       BackupWarning.Sink warnings,
                                                       RetryScheduler scheduler) {
        return new BackupRemoteRegistrar(self, kvStore, applier, hasRemote, warnings, scheduler);
    }

    /// `LeaderChange` route hook: a gained leadership runs a pass at once, a lost one stops the retries. A change that names a leader starts a new
    /// period of warnings; one that names none only ends a leadership, and the change to the next leader follows it.
    @Contract
    public void onLeaderChange(LeaderNotification.LeaderChange change) {
        change.leaderId().onPresent(_ -> warned.set(RemoteBackup.ABSENT));
        if (change.localNodeIsLeader()) {
            activate();
        } else {
            deactivate();
            change.leaderId().onPresent(_ -> warnIfDifferent());
        }
    }

    /// `ValuePut` route hook: a committed setting reaches every node here, by a write or by a snapshot install.
    @Contract
    public void onValuePut(ValuePut<?, ?> put) {
        if (BackupRemoteKey.INSTANCE.equals(put.cause().key())) {
            warnIfDifferent();
        }
    }

    @Contract
    private void activate() {
        if (!leader.compareAndSet(false, true)) {
            return;
        }

        nextBackoff.set(INITIAL_BACKOFF);
        runPass();
    }

    @Contract
    private void deactivate() {
        leader.set(false);
        cancelPendingRetry();
    }

    @Contract
    private void runPass() {
        if (!leader.get()) {
            return;
        }

        pass().withSuccess(_ -> onSettled()).withFailure(this::onUnsettled);
    }

    /// One pass. The raw value is read before the setting is judged: it is the value the transaction expects, so a change in between refuses the
    /// transaction instead of being overwritten.
    private Promise<Unit> pass() {
        var committed = kvStore.get(BackupRemoteKey.INSTANCE);

        return settled(committed)
               ? Promise.unitPromise()
               : commitAndConfirm(committed);
    }

    /// Whether this leader has nothing to write. Without a remote ANY committed value settles it, readable or not: it may stand for a remote.
    private boolean settled(Option<AetherValue> committed) {
        return hasRemote
               ? RemoteBackup.remoteBackup(kvStore) == RemoteBackup.REMOTE
               : committed.isPresent();
    }

    private Promise<Unit> commitAndConfirm(Option<AetherValue> committed) {
        return ownLeadership().async(NOT_THE_COMMITTED_LEADER)
                            .map(authority -> settingTransaction(authority, committed))
                            .flatMap(command -> applier.apply(List.of(command)))
                            .flatMap(_ -> confirmCommitted());
    }

    private Option<LeaderValue> ownLeadership() {
        return kvStore.getTyped(LeaderKey.INSTANCE, LeaderValue.class)
                      .filter(authority -> self.equals(authority.leader()));
    }

    /// A fresh transaction id per pass: an identical retry would merge into a batch that is stuck (#2143).
    private KVCommand<AetherKey> settingTransaction(LeaderValue authority, Option<AetherValue> committed) {
        return new KVCommand.LeaderTransaction<AetherKey, AetherValue>(BackupRemoteKey.INSTANCE,
                                                                       "backup-remote-" + ULID.ulid().encoded(),
                                                                       authority,
                                                                       List.of(),
                                                                       List.of(new KVCommand.Mutation<AetherKey, AetherValue>(BackupRemoteKey.INSTANCE,
                                                                                                                              committed,
                                                                                                                              Option.some(ownSetting()))));
    }

    private AetherValue ownSetting() {
        return BackupRemoteValue.backupRemoteValue(hasRemote
                                                   ? BackupRemoteState.REMOTE
                                                   : BackupRemoteState.NO_REMOTE);
    }

    /// A refused transaction still completes, so only what is committed now counts.
    private Promise<Unit> confirmCommitted() {
        return settled(kvStore.get(BackupRemoteKey.INSTANCE))
               ? Promise.unitPromise()
               : NOT_YET_COMMITTED.promise();
    }

    @Contract
    private void onSettled() {
        cancelPendingRetry();
        warnIfDifferent();
    }

    @Contract
    private void onUnsettled(Cause cause) {
        LOG.debug("Remote backup setting: {}; will retry", cause.message());
        scheduleRetry();
    }

    @Contract
    private void scheduleRetry() {
        if (pendingRetry.get().isPresent()) {
            return;
        }

        var delay = nextBackoff.get();
        var retry = Option.<ScheduledFuture<?>> some(scheduler.schedule(this::onRetryFire, delay));

        cancel(pendingRetry.getAndSet(retry));
        nextBackoff.set(nextBackoffAfter(delay));
        if (!leader.get()) {
            cancelPendingRetry();
        }
    }

    @Contract
    private void onRetryFire() {
        pendingRetry.set(Option.none());
        runPass();
    }

    @Contract
    private void cancelPendingRetry() {
        cancel(pendingRetry.getAndSet(Option.none()));
    }

    @Contract
    private static void cancel(Option<ScheduledFuture<?>> retry) {
        retry.onPresent(future -> future.cancel(false));
    }

    private static TimeSpan nextBackoffAfter(TimeSpan current) {
        return TimeSpan.timeSpan(Math.min(current.nanos() * 2, MAX_BACKOFF.nanos())).nanos();
    }

    @Contract
    private void warnIfDifferent() {
        var committed = RemoteBackup.remoteBackup(kvStore);

        if (differs(committed) && warned.getAndSet(committed) != committed) {
            warnings.emit(BackupWarning.backupWarning(BackupWarning.Code.BACKUP_REMOTE_SETTING_DIFFERS,
                                                      detail(committed)));
        }
    }

    private boolean differs(RemoteBackup committed) {
        return switch (committed) {
            case ABSENT -> false;
            case NO_REMOTE -> hasRemote && !leader.get();
            case REMOTE -> !hasRemote;
        };
    }

    private static String detail(RemoteBackup committed) {
        return committed == RemoteBackup.REMOTE
               ? "the cluster is recorded as having a remote backup (REMOTE), but [backup] of this node names no remote (NO_REMOTE). The recorded "
                + "setting stays. While this node leads, nothing reaches the remote. Configure "
                + "[backup] with the remote of the cluster on this node"
               : "the cluster is recorded as having no remote backup (NO_REMOTE), but [backup] of this node names a remote (REMOTE). The recorded "
                + "setting is replaced when a node with a remote leads. Configure [backup] with the same remote on every node";
    }
}
