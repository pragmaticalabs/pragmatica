// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.node.stream;

import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.stream.Collectors;

import org.pragmatica.aether.node.ClusterIncarnationRegistrar.RetryScheduler;
import org.pragmatica.aether.node.stream.PartitionMetaPlan.Reason;
import org.pragmatica.aether.node.stream.PartitionMetaPlan.Step;
import org.pragmatica.aether.slice.kvstore.AetherKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.Streams.PartitionMetaKey;
import org.pragmatica.aether.slice.kvstore.AetherValue;
import org.pragmatica.cluster.state.kvstore.KVCommand;
import org.pragmatica.cluster.state.kvstore.KVStore;
import org.pragmatica.cluster.state.kvstore.LeaderKey;
import org.pragmatica.cluster.state.kvstore.LeaderValue;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.leader.LeaderNotification;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Contract;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.io.TimeSpan;
import org.pragmatica.lang.utils.Causes;
import org.pragmatica.lang.utils.SharedScheduler;
import org.pragmatica.utility.ULID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;


/// The leader's writes of the committed stream partition metadata: the first row of a partition, the move of its owner, and the new epoch of an
/// owner in a new term.
///
///   - **What is written.** Whatever [PartitionMetaPlan] finds in the committed rows and one [StorageView]. Every step is one the table of legal
///     steps admits, so a partition has one owner per epoch and its epochs only rise.
///   - **Under which condition.** One leader transaction per partition, under a committed leader record that names this node, with the replaced
///     row, the stream's definition and the cluster incarnation expected unchanged. A transaction that lost a race changes nothing. It is never
///     sent again: the next pass decides from the rows as they are then.
///   - **While a restore runs** nothing is written: it commits the incarnation last, and without one no partition gets a step.
///   - **Until when.** Passes run one at a time. They repeat at once while the rows change, and on bounded backoff while a write does not go
///     through or a partition is [#blocked], so a storage that becomes eligible is noticed without a notice. A leadership that ends stops them,
///     and so does [#stop].
public final class PartitionMetaWriter {
    private static final Logger LOG = LoggerFactory.getLogger(PartitionMetaWriter.class);
    static final TimeSpan INITIAL_BACKOFF = TimeSpan.timeSpan(500L).millis();
    static final TimeSpan MAX_BACKOFF = TimeSpan.timeSpan(30L).seconds();
    /// Partitions written per submission; the rest follow in the next pass, which starts at once.
    static final int MAX_STEPS = 64;

    private static final Cause NOT_THE_COMMITTED_LEADER = Causes.cause("Not the committed leader: no partition metadata is written");

    private final NodeId self;
    private final KVStore<AetherKey, AetherValue> kvStore;
    private final Function<List<KVCommand<AetherKey>>, Promise<List<Object>>> applier;
    private final Supplier<StorageView> storages;
    private final RetryScheduler scheduler;
    private final AtomicBoolean leader = new AtomicBoolean(false);
    /// Set once by [#stop] and never cleared: a leadership announced after the stop starts nothing.
    private final AtomicBoolean stopped = new AtomicBoolean(false);
    /// Passes asked for and not yet covered by one that ended; a pass runs exactly while this is positive.
    private final AtomicInteger requests = new AtomicInteger(0);
    /// True from before a retry timer is armed until it fires or is cancelled. A cancel takes the pending timer before it clears this, as
    /// [StreamCatalogWriter] does and for the reason given there.
    private final AtomicBoolean retryArmed = new AtomicBoolean(false);

    private final AtomicReference<Option<ScheduledFuture<?>>> pendingRetry = new AtomicReference<>(Option.none());

    private final AtomicReference<TimeSpan> nextBackoff = new AtomicReference<>(INITIAL_BACKOFF);

    private final AtomicReference<Map<PartitionMetaKey, Reason>> blocked = new AtomicReference<>(Map.of());

    private enum Outcome {
        /// Every partition has what it needs.
        SETTLED,
        /// Rows changed since the read the pass was planned from: read again at once.
        CHANGED,
        /// A partition is blocked, or something is left to write, and nothing changed.
        STUCK
    }

    private PartitionMetaWriter(NodeId self,
                                KVStore<AetherKey, AetherValue> kvStore,
                                Function<List<KVCommand<AetherKey>>, Promise<List<Object>>> applier,
                                Supplier<StorageView> storages,
                                RetryScheduler scheduler) {
        this.self = self;
        this.kvStore = kvStore;
        this.applier = applier;
        this.storages = storages;
        this.scheduler = scheduler;
    }

    /// Bound to the process-wide [SharedScheduler]. `applier` must complete every submission in bounded time, as the consensus apply does: a pass
    /// that never ends keeps the next one from starting. `storages` is asked once per pass.
    public static PartitionMetaWriter partitionMetaWriter(NodeId self,
                                                          KVStore<AetherKey, AetherValue> kvStore,
                                                          Function<List<KVCommand<AetherKey>>, Promise<List<Object>>> applier,
                                                          Supplier<StorageView> storages) {
        return partitionMetaWriter(self, kvStore, applier, storages, SharedScheduler::schedule);
    }

    /// Test factory accepting an explicit scheduler seam.
    static PartitionMetaWriter partitionMetaWriter(NodeId self,
                                                   KVStore<AetherKey, AetherValue> kvStore,
                                                   Function<List<KVCommand<AetherKey>>, Promise<List<Object>>> applier,
                                                   Supplier<StorageView> storages,
                                                   RetryScheduler scheduler) {
        return new PartitionMetaWriter(self, kvStore, applier, storages, scheduler);
    }

    /// `LeaderChange` route hook: a gained leadership runs a pass at once, a lost one stops the retries.
    @Contract
    public void onLeaderChange(LeaderNotification.LeaderChange change) {
        if (change.localNodeIsLeader()) {
            activate();
        } else {
            deactivate();
        }
    }

    /// Hook for a change of anything a pass reads: a stream definition, partition metadata, the cluster incarnation or the [StorageView].
    @Contract
    public void onInputChange() {
        requestPass();
    }

    /// The node stop's end of the writer, for good.
    @Contract
    public void stop() {
        stopped.set(true);
        deactivate();
    }

    /// The partitions the last pass found no step for although they may need one, each with the reason. Empty on a node that does not lead.
    public Map<PartitionMetaKey, Reason> blocked() {
        return isActive()
               ? blocked.get()
               : Map.of();
    }

    private boolean isActive() {
        return leader.get() && !stopped.get();
    }

    @Contract
    private void activate() {
        if (leader.compareAndSet(false, true)) {
            blocked.set(Map.of());
            nextBackoff.set(INITIAL_BACKOFF);
        }

        requestPass();
    }

    @Contract
    private void deactivate() {
        leader.set(false);
        cancelPendingRetry();
    }

    @Contract
    private void requestPass() {
        if (isActive() && requests.getAndIncrement() == 0) {
            runPass();
        }
    }

    @Contract
    private void runPass() {
        var covered = requests.get();

        pass().withResult(result -> onPassEnd(covered, result));
    }

    @Contract
    private void onPassEnd(int covered, Result<Outcome> result) {
        result.onSuccess(this::onOutcome).onFailure(this::onFailedPass);
        if (requests.addAndGet(-covered) > 0) {
            runPass();
        }
    }

    @Contract
    private void onOutcome(Outcome outcome) {
        switch (outcome) {
            case SETTLED -> resetRetry();
            case CHANGED -> repeatAtOnce();
            case STUCK -> scheduleRetry();
        }
    }

    /// FER: a failed pass is dropped and run again on backoff. No row is lost by it: the next pass plans from the committed rows, whether or not
    /// this one's writes landed.
    @Contract
    private void onFailedPass(Cause cause) {
        LOG.debug("Stream partition metadata: {}; will retry", cause.message());
        scheduleRetry();
    }

    @Contract
    private void repeatAtOnce() {
        resetRetry();
        requests.incrementAndGet();
    }

    private Promise<Outcome> pass() {
        if (!isActive()) {
            return Promise.success(Outcome.SETTLED);
        }

        var rows = rows();
        var plan = PartitionMetaPlan.partitionMetaPlan(rows, storages.get());

        reportBlocked(plan.blocked());

        return plan.steps()
                   .isEmpty()
               ? Promise.success(restingOutcome(plan))
               : submit(plan.steps()).map(_ -> outcomeSince(rows));
    }

    private static Outcome restingOutcome(PartitionMetaPlan plan) {
        return plan.blocked()
                   .isEmpty()
               ? Outcome.SETTLED
               : Outcome.STUCK;
    }

    private Map<AetherKey, AetherValue> rows() {
        return kvStore.snapshotWithRevision(PartitionMetaPlan::isPlannedFrom)
                      .entries();
    }

    private Promise<List<Object>> submit(List<Step> steps) {
        return ownLeadership().async(NOT_THE_COMMITTED_LEADER)
                            .flatMap(authority -> applier.apply(commands(steps, authority)));
    }

    private Option<LeaderValue> ownLeadership() {
        return kvStore.getTyped(LeaderKey.INSTANCE, LeaderValue.class)
                      .filter(authority -> self.equals(authority.leader()));
    }

    private static List<KVCommand<AetherKey>> commands(List<Step> steps, LeaderValue authority) {
        return steps.stream()
                    .limit(MAX_STEPS)
                    .map(step -> command(step, authority))
                    .toList();
    }

    private static KVCommand<AetherKey> command(Step step, LeaderValue authority) {
        return new KVCommand.LeaderTransaction<>(step.key(),
                                                 "partition-meta-" + ULID.ulid().encoded(),
                                                 authority,
                                                 step.guards(),
                                                 step.mutations());
    }

    /// A refused transaction still completes, so what counts is whether the committed rows moved.
    private Outcome outcomeSince(Map<AetherKey, AetherValue> rows) {
        return rows().equals(rows)
               ? Outcome.STUCK
               : Outcome.CHANGED;
    }

    @Contract
    private void reportBlocked(Map<PartitionMetaKey, Reason> found) {
        if (!blocked.getAndSet(found).equals(found)) {
            LOG.warn("Stream partitions without a metadata step they may need, by reason: {}", countByReason(found));
        }
    }

    private static Map<Reason, Long> countByReason(Map<PartitionMetaKey, Reason> found) {
        return found.values()
                    .stream()
                    .collect(Collectors.groupingBy(Function.identity(),
                                                   TreeMap::new,
                                                   Collectors.counting()));
    }

    @Contract
    private void resetRetry() {
        cancelPendingRetry();
        nextBackoff.set(INITIAL_BACKOFF);
    }

    @Contract
    private void scheduleRetry() {
        if (!retryArmed.compareAndSet(false, true)) {
            return;
        }

        var delay = nextBackoff.get();
        var retry = Option.<ScheduledFuture<?>> some(scheduler.schedule(this::onRetryFire, delay));

        cancel(pendingRetry.getAndSet(retry));
        nextBackoff.set(nextBackoffAfter(delay));
        if (!isActive()) {
            cancelPendingRetry();
        }
    }

    @Contract
    private void onRetryFire() {
        retryArmed.set(false);
        requestPass();
    }

    @Contract
    private void cancelPendingRetry() {
        cancel(pendingRetry.getAndSet(Option.none()));
        retryArmed.set(false);
    }

    @Contract
    private static void cancel(Option<ScheduledFuture<?>> retry) {
        retry.onPresent(future -> future.cancel(false));
    }

    private static TimeSpan nextBackoffAfter(TimeSpan current) {
        return TimeSpan.timeSpan(Math.min(current.nanos() * 2, MAX_BACKOFF.nanos())).nanos();
    }
}
