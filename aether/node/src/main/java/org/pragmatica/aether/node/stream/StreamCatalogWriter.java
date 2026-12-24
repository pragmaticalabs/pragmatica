// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.node.stream;

import java.security.SecureRandom;
import java.time.Clock;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.pragmatica.aether.node.ClusterIncarnationRegistrar.RetryScheduler;
import org.pragmatica.aether.node.stream.StreamCatalogPlan.Step;
import org.pragmatica.aether.slice.kvstore.AetherKey;
import org.pragmatica.aether.slice.kvstore.AetherValue;
import org.pragmatica.aether.slice.kvstore.StreamCatalog;
import org.pragmatica.aether.slice.stream.StreamUid;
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
import org.pragmatica.utility.warning.OperatorWarning;
import org.pragmatica.utility.warning.OperatorWarningCode;
import org.pragmatica.utility.warning.OperatorWarningSink;
import org.pragmatica.utility.warning.OperatorWarnings;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;


/// #4470: the leader keeps the stream catalog ([StreamCatalog]) equal to the committed stream configurations. It is the only writer of the
/// definition and name rows, so every way a configuration row appears or goes is covered by the one place that reads those rows.
///
///   - **What is written.** Whatever [StreamCatalogPlan] finds in the committed rows, never what a notification says: notifications only start a
///     pass. A pass also starts with every leadership, so streams that existed before, and changes no leader acted on, are found.
///   - **Under which condition.** One leader transaction per name, with every row it was derived from expected unchanged, under a committed leader
///     record that names this node. A transaction that lost a race changes nothing; the next pass reads again.
///   - **A missing configuration** ends a stream only from a read made after a no-op of this leader was applied here: the no-op is ordered behind
///     every row committed before it, so a configuration missing from that read is missing from the log.
///   - **Until when.** Passes run one at a time and repeat at once while the rows change, on bounded backoff while they do not. A leadership that
///     ends stops them, and so does [#stop].
public final class StreamCatalogWriter {
    private static final Logger LOG = LoggerFactory.getLogger(StreamCatalogWriter.class);
    static final TimeSpan INITIAL_BACKOFF = TimeSpan.timeSpan(500L).millis();
    static final TimeSpan MAX_BACKOFF = TimeSpan.timeSpan(30L).seconds();
    /// Names written per submission; the rest follow in the next pass, which starts at once.
    static final int MAX_STEPS = 64;

    private static final Cause NOT_THE_COMMITTED_LEADER = Causes.cause("Not the committed leader: the stream catalog is not written");

    private final NodeId self;
    private final KVStore<AetherKey, AetherValue> kvStore;
    private final Function<List<KVCommand<AetherKey>>, Promise<List<Object>>> applier;
    private final Supplier<StreamUid> mint;
    private final Consumer<OperatorWarning> warnings;
    private final RetryScheduler scheduler;
    private final AtomicBoolean leader = new AtomicBoolean(false);
    /// Set once by [#stop] and never cleared: a leadership announced after the stop starts nothing.
    private final AtomicBoolean stopped = new AtomicBoolean(false);
    /// Passes asked for and not yet covered by one that ended; a pass runs exactly while this is positive.
    private final AtomicInteger requests = new AtomicInteger(0);
    /// True from before a retry timer is armed until it fires or is cancelled. Kept apart from [#pendingRetry], which can only be stored after the
    /// timer is armed: a timer that fires before that leaves its own spent handle there, and the handle says nothing about a retry to come.
    ///
    /// A cancel takes the pending timer before it clears this. The other way round, a retry armed between the two steps would be cancelled while
    /// this stayed true, and no retry would be armed again. In this order a retry asked for between the two steps is dropped, which the pass that
    /// every gained leadership asks for makes up for (leader changes are delivered one at a time), or one extra timer stays behind.
    private final AtomicBoolean retryArmed = new AtomicBoolean(false);

    private final AtomicReference<Option<ScheduledFuture<?>>> pendingRetry = new AtomicReference<>(Option.none());

    private final AtomicReference<TimeSpan> nextBackoff = new AtomicReference<>(INITIAL_BACKOFF);
    /// The alarms the last pass of the current leadership found; a pass raises only those that are not among them,
    /// and a recovery for those that are gone.
    private final AtomicReference<Set<OperatorWarning>> raised = new AtomicReference<>(Set.of());
    /// True while the current leadership has warned that its writes do not go through and has not seen the catalog settle since.
    private final AtomicBoolean stalled = new AtomicBoolean(false);

    private enum Outcome {
        /// The catalog says what the configurations say.
        SETTLED,
        /// Rows changed since the read the pass was planned from: read again at once.
        CHANGED,
        /// Something is left to write and nothing changed.
        STUCK
    }

    private record Submission(String transactionId, Step step) {
        /// A fresh transaction id per attempt: [#acceptedIds] matches an answer to its attempt by the id.
        static Submission submission(Step step) {
            return new Submission("stream-catalog-" + ULID.ulid().encoded(),
                                  step);
        }

        KVCommand<AetherKey> command(LeaderValue authority) {
            return new KVCommand.LeaderTransaction<>(step.key(),
                                                     transactionId,
                                                     authority,
                                                     step.guards(),
                                                     step.mutations());
        }
    }

    private StreamCatalogWriter(NodeId self,
                                KVStore<AetherKey, AetherValue> kvStore,
                                Function<List<KVCommand<AetherKey>>, Promise<List<Object>>> applier,
                                Supplier<StreamUid> mint,
                                Consumer<OperatorWarning> warnings,
                                RetryScheduler scheduler) {
        this.self = self;
        this.kvStore = kvStore;
        this.applier = applier;
        this.mint = mint;
        this.warnings = warnings;
        this.scheduler = scheduler;
    }

    /// Production factory bound to the process-wide [SharedScheduler]. `applier` must complete every submission in bounded time, as the consensus
    /// apply does: a pass that never ends keeps the next one from starting.
    public static StreamCatalogWriter streamCatalogWriter(NodeId self,
                                                          KVStore<AetherKey, AetherValue> kvStore,
                                                          Function<List<KVCommand<AetherKey>>, Promise<List<Object>>> applier,
                                                          OperatorWarningSink warnings) {
        var random = new SecureRandom();

        return streamCatalogWriter(self,
                                   kvStore,
                                   applier,
                                   () -> StreamUid.mint(Clock.systemUTC(), random),
                                   warning -> raise(warnings, warning),
                                   SharedScheduler::schedule);
    }

    /// Test factory accepting explicit uid, warning and scheduler seams.
    static StreamCatalogWriter streamCatalogWriter(NodeId self,
                                                   KVStore<AetherKey, AetherValue> kvStore,
                                                   Function<List<KVCommand<AetherKey>>, Promise<List<Object>>> applier,
                                                   Supplier<StreamUid> mint,
                                                   Consumer<OperatorWarning> warnings,
                                                   RetryScheduler scheduler) {
        return new StreamCatalogWriter(self, kvStore, applier, mint, warnings, scheduler);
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

    /// Route hook for a put and for a removal of a stream configuration row. The leader's own later rows start no pass; the pass that wrote them
    /// reads them.
    @Contract
    public void onStreamConfigChange() {
        requestPass();
    }

    /// The node stop's end of the writer, for good. The stop also announces the end of the leadership, but waits for that announcement only for a
    /// bounded time, and a retry left armed would run on the process-wide scheduler without end.
    @Contract
    public void stop() {
        stopped.set(true);
        deactivate();
    }

    private boolean isActive() {
        return leader.get() && !stopped.get();
    }

    @Contract
    private void activate() {
        if (leader.compareAndSet(false, true)) {
            raised.set(Set.of());
            stalled.set(false);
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
            case SETTLED -> settle();
            case CHANGED -> repeatAtOnce();
            case STUCK -> scheduleRetry();
        }
    }

    /// FER: a failed pass is dropped and run again on backoff. No row is lost by it: the next pass plans from the committed rows, whether or not
    /// this one's writes landed. The event of a write that landed without an answer is lost: nothing is left to write, so nothing reports it.
    @Contract
    private void onFailedPass(Cause cause) {
        LOG.debug("Stream catalog: {}; will retry", cause.message());
        scheduleRetry();
    }

    @Contract
    private void settle() {
        resetRetry();
        if (isActive() && stalled.compareAndSet(true, false)) {
            raiseStall(OperatorWarningCode.STREAM_CATALOG_WRITE_RESUMED, "The stream catalog is up to date again");
        }
    }

    /// Once per stall: the backoff reaches its maximum only after about half a minute of attempts that did not go through.
    @Contract
    private void reportStall(TimeSpan delay) {
        if (delay.nanos() >= MAX_BACKOFF.nanos() && stalled.compareAndSet(false, true)) {
            raiseStall(OperatorWarningCode.STREAM_CATALOG_WRITE_STALLED,
                       "The stream catalog is not written after repeated attempts; the leader keeps retrying at its longest interval");
        }
    }

    @Contract
    private void raiseStall(OperatorWarningCode code, String message) {
        warnings.accept(OperatorWarning.operatorWarning(code, self.id(), message));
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

        var rows = StreamCatalog.rows(kvStore);
        var plan = StreamCatalogPlan.streamCatalogPlan(rows, mint);

        return plan.retirements()
                   .isEmpty()
               ? submit(rows, plan)
               : everyCommittedRowApplied(plan).flatMap(_ -> submitCurrent());
    }

    private Promise<List<Object>> everyCommittedRowApplied(StreamCatalogPlan plan) {
        return applier.apply(List.of(new KVCommand.Noop<>(plan.retirements().getFirst().key())));
    }

    /// The plan made before the no-op is dropped: a configuration it missed may have been applied since. So is the pass, when the leadership ended
    /// meanwhile: its alarms would be raised by a node that never closes them.
    private Promise<Outcome> submitCurrent() {
        if (!isActive()) {
            return Promise.success(Outcome.SETTLED);
        }

        var rows = StreamCatalog.rows(kvStore);

        return submit(rows, StreamCatalogPlan.streamCatalogPlan(rows, mint));
    }

    private Promise<Outcome> submit(Map<AetherKey, AetherValue> rows, StreamCatalogPlan plan) {
        raiseChanges(plan);
        var submissions = Stream.concat(plan.steps().stream(),
                                        plan.retirements().stream())
                                .limit(MAX_STEPS)
                                .map(Submission::submission)
                                .toList();

        return submissions.isEmpty()
               ? Promise.success(Outcome.SETTLED)
               : submit(submissions).map(_ -> outcomeSince(rows));
    }

    private Promise<List<Object>> submit(List<Submission> submissions) {
        return ownLeadership().async(NOT_THE_COMMITTED_LEADER)
                            .flatMap(authority -> applier.apply(commands(submissions, authority)))
                            .withSuccess(results -> raiseEvents(submissions, results));
    }

    private Option<LeaderValue> ownLeadership() {
        return kvStore.getTyped(LeaderKey.INSTANCE, LeaderValue.class)
                      .filter(authority -> self.equals(authority.leader()));
    }

    private static List<KVCommand<AetherKey>> commands(List<Submission> submissions, LeaderValue authority) {
        return submissions.stream()
                          .map(submission -> submission.command(authority))
                          .toList();
    }

    /// A refused transaction still completes, so what counts is whether the committed rows moved.
    private Outcome outcomeSince(Map<AetherKey, AetherValue> rows) {
        return StreamCatalog.rows(kvStore).equals(rows)
               ? Outcome.STUCK
               : Outcome.CHANGED;
    }

    @Contract
    private void raiseChanges(StreamCatalogPlan plan) {
        var known = raised.getAndSet(plan.alarms());

        plan.recoveriesOf(known).forEach(warnings);
        plan.alarms().stream().filter(alarm -> !known.contains(alarm)).forEach(warnings);
    }

    @Contract
    private void raiseEvents(List<Submission> submissions, List<Object> results) {
        var accepted = acceptedIds(results);

        submissions.stream()
                   .filter(submission -> accepted.contains(submission.transactionId()))
                   .flatMap(submission -> submission.step()
                                                    .event()
                                                    .stream())
                   .forEach(warnings);
    }

    private static Set<String> acceptedIds(List<Object> results) {
        return results.stream()
                      .filter(KVCommand.TransactionResult.class::isInstance)
                      .map(KVCommand.TransactionResult.class::cast)
                      .filter(KVCommand.TransactionResult::accepted)
                      .map(KVCommand.TransactionResult::transactionId)
                      .collect(Collectors.toSet());
    }

    @Contract
    private static void raise(OperatorWarningSink sink, OperatorWarning warning) {
        OperatorWarnings.raise(LOG, sink, warning.code(), warning.subject(), "{}", warning.message());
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
        if (isActive()) {
            reportStall(delay);
        } else {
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
