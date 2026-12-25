// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.generation;

import org.apache.logging.log4j.Level;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.pragmatica.aether.deployment.generation.BootstrapModuleTest.RecordingClusterNode;
import org.pragmatica.aether.slice.generation.Epoch;
import org.pragmatica.aether.slice.kvstore.AetherKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.DhtPartitionOwnershipKey;
import org.pragmatica.aether.slice.kvstore.AetherValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.DhtPartitionOwnershipValue;
import org.pragmatica.cluster.state.kvstore.KVCommand;
import org.pragmatica.cluster.state.kvstore.StaleSubmission;
import org.pragmatica.consensus.ConsensusError;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.hlc.HlcClock;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.io.TimeSpan;
import org.pragmatica.lang.utils.Causes;
import org.pragmatica.testing.PollUntil;
import org.pragmatica.testlogging.LogCapture;
import org.pragmatica.utility.ULID;
import org.pragmatica.utility.react.ReactExecutor;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Delayed;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;


/// #4585: a failed core-partition ownership write is retried on a timer. A quiet cluster, a single node above all, delivers no
/// further membership or KV event that would re-drive it, and the node is not ready until the record is committed.
@Timeout(value = 60, unit = TimeUnit.SECONDS)
class BootstrapRetryTimerTest {
    private static final NodeId SELF = new NodeId("node-self");
    private static final NodeId OTHER = new NodeId("node-other");
    private static final long INCARNATION = 1L;
    private static final long RABIA_TERM = 1L;

    private final RecordingClusterNode cluster = new RecordingClusterNode();
    private final ManualScheduler scheduler = new ManualScheduler();
    private final AtomicLong incarnation = new AtomicLong(INCARNATION);
    private final AtomicLong clockNanos = new AtomicLong();
    private final AtomicLong leaderEpoch = new AtomicLong(1L);
    /// The leader epoch moves right after each of this many next reads.
    private final AtomicInteger leaderEpochMoves = new AtomicInteger();

    /// Real scheduler, no event after the failure: only the module's own timer can commit the record.
    @Test
    void singleNode_firstRewriteAfterTheIncarnationCommitFails_noFurtherEvent_recordIsStillCommitted() {
        var module = productionModule();

        incarnation.set(Epoch.NO_INCARNATION);
        module.onLeaderGained();
        assertThat(committedCoreIncarnation()).as("the provisional record is committed first").isEqualTo(Option.some(Epoch.NO_INCARNATION));

        incarnation.set(INCARNATION);
        cluster.failCoreWrites(1, new ConsensusError.ApplyTimeout(1L));
        module.onIncarnationCommitted();
        assertThat(committedCoreIncarnation()).as("the rewrite failed").isEqualTo(Option.some(Epoch.NO_INCARNATION));

        assertThat(rewrittenWithin(10_000L)).as("the core record is rewritten under the committed incarnation without any further event")
                                            .isTrue();
    }

    /// The first mint, written at leader gain, is covered as the rewrite is.
    @Test
    void firstMintFails_timerCommitsIt() {
        var module = module();

        cluster.failCoreWrites(1, new ConsensusError.QuorumPaused(SELF));
        module.onLeaderGained();
        assertThat(committedCoreIncarnation()).isEqualTo(Option.none());
        assertThat(scheduler.pending()).as("one retry is pending").hasSize(1);

        scheduler.fireNext();

        assertThat(committedCoreIncarnation()).isEqualTo(Option.some(INCARNATION));
        assertThat(scheduler.pending()).as("nothing is left to retry").isEmpty();
    }

    /// The leadership ends while a retry is pending. The leader supplier keeps answering true: the module's own term must stop it.
    @Test
    void leaderLost_withARetryPending_writesNothing() {
        var module = module();

        cluster.failCoreWrites(1);
        module.onLeaderGained();
        var retry = scheduler.pending().getFirst();
        module.onLeaderLost();

        assertThat(retry.isCancelled()).as("the pending retry is cancelled").isTrue();
        retry.run();
        assertThat(cluster.batches).as("only the failed write of the lost leadership").hasSize(1);
        assertThat(scheduler.pending()).isEmpty();
    }

    /// The retry fired, and its reaction was queued, before the leadership ended: a cancel cannot reach it any more.
    @Test
    void leaderLost_afterTheRetryFired_beforeItsReactionRuns_writesNothing() {
        var module = module();
        var held = new HeldReactExecutor();

        module.installReactExecutor(held);
        cluster.failCoreWrites(1);
        module.onLeaderGained();
        scheduler.fireNext();
        assertThat(held.queued).as("the retry's reaction is queued").hasSize(1);
        module.onLeaderLost();
        held.runAll();

        assertThat(cluster.batches).as("only the failed write of the lost leadership").hasSize(1);
        assertThat(scheduler.pending()).isEmpty();
    }

    /// A write of the old leadership fails after the leadership ended: its failure must not arm a retry.
    @Test
    void writeFailingAfterLeaderLoss_schedulesNothing() {
        var module = module();
        var control = cluster.holdCoreWrite();

        module.onLeaderGained();
        control.fail(new ConsensusError.ApplyTimeout(1L));
        assertThat(scheduler.pending()).as("control: the same failure while leading arms a retry").hasSize(1);
        module.onLeaderLost();
        scheduler.scheduled.clear();

        var inFlight = cluster.holdCoreWrite();

        module.onLeaderGained();
        module.onLeaderLost();
        inFlight.fail(new ConsensusError.ApplyTimeout(1L));

        assertThat(scheduler.scheduled).isEmpty();
    }

    /// The first mint is still unanswered when the leadership ends. Another leader commits its record and leaves, this node leads
    /// again, its rewrite fails, and only then does the first mint answer success.
    @Test
    void lateSuccessOfAnEarlierTermsFirstWrite_doesNotEndTheRetry() {
        var module = module();
        var earlier = cluster.holdCoreWrite();

        module.onLeaderGained();
        replacedByAnotherLeader(module);
        cluster.failCoreWrites(1, new ConsensusError.ApplyTimeout(1L));
        module.onLeaderGained();
        earlier.succeed(List.of());
        scheduler.fireNext();

        assertThat(committedCoreOwner()).isEqualTo(Option.some(SELF));
    }

    /// As above, with the unanswered write made by a retry.
    @Test
    void lateSuccessOfAnEarlierTermsRetry_doesNotEndTheRetry() {
        var module = module();

        cluster.failCoreWrites(1);
        var earlier = cluster.holdCoreWrite();

        module.onLeaderGained();
        scheduler.fireNext();
        replacedByAnotherLeader(module);
        cluster.failCoreWrites(1, new ConsensusError.ApplyTimeout(1L));
        module.onLeaderGained();
        earlier.succeed(List.of());
        scheduler.fireNext();

        assertThat(committedCoreOwner()).isEqualTo(Option.some(SELF));
    }

    /// The late answer says nothing about the current term's write, so it does not report a success either.
    @Test
    void lateSuccessOfAnEarlierTerm_isNotLoggedAsTheEndOfTheFailures() {
        try (var logged = LogCapture.capture(BootstrapFailureLog.class, Level.INFO, false)) {
            var module = module();
            var earlier = cluster.holdCoreWrite();

            module.onLeaderGained();
            module.onLeaderLost();
            cluster.failCoreWrites(1);
            module.onLeaderGained();
            earlier.succeed(List.of());
            assertThat(logged.messages(Level.INFO)).as("the current term's write failed").isEmpty();

            scheduler.fireNext();
            assertThat(logged.messages(Level.INFO)).as("control: the current term's retry succeeded").hasSize(1);
        }
    }

    @Test
    void stop_withARetryPending_writesNothing_andNothingIsScheduledLater() {
        var module = module();

        cluster.failCoreWrites(2);
        module.onLeaderGained();
        var retry = scheduler.pending().getFirst();
        module.stop();

        assertThat(retry.isCancelled()).as("the pending retry is cancelled").isTrue();
        retry.run();
        module.retryIfNeeded();
        module.onLeaderGained();
        assertThat(cluster.batches).as("only the write that failed before the stop").hasSize(1);
        assertThat(scheduler.pending()).isEmpty();
    }

    @Test
    void stop_afterTheRetryFired_beforeItsReactionRuns_writesNothing() {
        var module = module();
        var held = new HeldReactExecutor();

        module.installReactExecutor(held);
        cluster.failCoreWrites(1);
        module.onLeaderGained();
        scheduler.fireNext();
        module.stop();
        held.runAll();

        assertThat(cluster.batches).as("only the write that failed before the stop").hasSize(1);
    }

    @Test
    void severalFailures_keepOneRetryPending() {
        var module = module();

        cluster.failCoreWrites(3, new ConsensusError.BackpressureExceeded(1, 1));
        module.onLeaderGained();
        module.retryIfNeeded();
        module.retryIfNeeded();

        assertThat(cluster.batches).hasSize(3);
        assertThat(scheduler.pending()).hasSize(1);
    }

    @Test
    void timeoutBackpressureAndPause_keepRetrying_untilTheWriteSucceeds() {
        retriesUntilTheWriteSucceeds(new ConsensusError.ApplyTimeout(1L));
        retriesUntilTheWriteSucceeds(new ConsensusError.BackpressureExceeded(1, 1));
        retriesUntilTheWriteSucceeds(new ConsensusError.QuorumPaused(SELF));
    }

    @Test
    void otherFailures_keepRetrying_untilTheWriteSucceeds() {
        retriesUntilTheWriteSucceeds(new ConsensusError.NodeInactive(SELF));
        retriesUntilTheWriteSucceeds(new ConsensusError.SnapshotOutcomeUnknown(SELF, 1L));
        retriesUntilTheWriteSucceeds(Causes.cause("a failure the module does not know"));
    }

    private void retriesUntilTheWriteSucceeds(Cause cause) {
        var module = module();
        var failures = 12;

        cluster.batches.clear();
        cluster.committed.clear();
        cluster.failCoreWrites(failures, cause);
        module.onLeaderGained();
        for (var pass = 0; pass < failures; pass++) {
            assertThat(scheduler.pending()).as("a retry is pending after failure %d: %s", pass + 1, cause.message()).hasSize(1);
            scheduler.fireNext();
        }

        assertThat(cluster.batches).hasSize(failures + 1);
        assertThat(committedCoreIncarnation()).as("committed after %d x %s", failures, cause.message())
                                              .isEqualTo(Option.some(INCARNATION));
        assertThat(scheduler.pending()).as("nothing is left to retry").isEmpty();
    }

    /// The failed write was committed after all: the retry reads the record again and has nothing to write.
    @Test
    void failedWriteCommittedLate_theRetryLeavesTheRecordAlone() {
        var module = module();

        cluster.failCoreWrites(1, new ConsensusError.ApplyTimeout(1L));
        module.onLeaderGained();
        cluster.committed.add(cluster.batches.getFirst());
        scheduler.fireNext();

        assertThat(cluster.batches).as("only the write that was answered with a timeout").hasSize(1);
        assertThat(scheduler.pending()).isEmpty();
    }

    /// An event during the backoff writes at once. That write takes the place of the pending retry, and its failure goes on with the
    /// backoff.
    @Test
    void eventDuringTheBackoff_replacesThePendingRetry_andItsFailureContinuesTheBackoff() {
        var module = module();

        cluster.failCoreWrites(3);
        module.onLeaderGained();
        scheduler.fireNext();
        var replaced = scheduler.pending().getFirst();

        module.retryIfNeeded();

        assertThat(cluster.batches).as("the event writes at once").hasSize(3);
        assertThat(replaced.isCancelled()).as("the retry pending before the event").isTrue();
        assertThat(scheduler.pending()).hasSize(1);
        assertThat(scheduler.delaysMillis()).containsExactly(500L, 1_000L, 2_000L);
    }

    @Test
    void incarnationCommitDuringTheBackoff_replacesThePendingRetry_andItsFailureContinuesTheBackoff() {
        var module = module();

        incarnation.set(Epoch.NO_INCARNATION);
        cluster.failCoreWrites(2);
        module.onLeaderGained();
        var replaced = scheduler.pending().getFirst();

        incarnation.set(INCARNATION);
        module.onIncarnationCommitted();

        assertThat(replaced.isCancelled()).as("the retry pending before the commit").isTrue();
        assertThat(scheduler.pending()).hasSize(1);
        assertThat(scheduler.delaysMillis()).containsExactly(500L, 1_000L);
    }

    /// A success ends the run of failures: the first failure after it starts the backoff again.
    @Test
    void failureAfterASuccess_startsTheBackoffAgain() {
        var module = module();

        incarnation.set(Epoch.NO_INCARNATION);
        cluster.failCoreWrites(2);
        module.onLeaderGained();
        scheduler.fireNext();
        scheduler.fireNext();
        assertThat(committedCoreIncarnation()).as("the provisional record is committed").isEqualTo(Option.some(Epoch.NO_INCARNATION));

        incarnation.set(INCARNATION);
        cluster.failCoreWrites(1);
        module.onIncarnationCommitted();

        assertThat(scheduler.delaysMillis()).containsExactly(500L, 1_000L, 500L);
    }

    @Test
    void lastingFailure_warnsAtOnce_thenAtMostOnceAMinute_withTheCauseAndTheFailureCount() {
        try (var logged = LogCapture.capture(BootstrapFailureLog.class, Level.INFO, false)) {
            var module = module();

            cluster.failCoreWrites(Integer.MAX_VALUE, Causes.cause("disk on fire"));
            module.onLeaderGained();
            assertThat(logged.messages(Level.WARN)).as("the first failure").hasSize(1);

            fireAfter(Duration.ZERO);
            fireAfter(Duration.ofSeconds(59));
            assertThat(logged.messages(Level.WARN)).as("within a minute of the first WARN").hasSize(1);

            fireAfter(Duration.ofSeconds(1));
            fireAfter(Duration.ofSeconds(59));

            assertThat(logged.messages(Level.WARN)).as("one more after the minute").hasSize(2);
            assertThat(logged.messages(Level.WARN).getFirst()).contains("1 failed attempts", "disk on fire");
            assertThat(logged.messages(Level.WARN).getLast()).contains("4 failed attempts", "disk on fire");
            assertThat(logged.messages(Level.INFO)).as("nothing succeeded").isEmpty();
        }
    }

    /// The clock stands still, so only the leadership edge can start the new run.
    @Test
    void firstFailureOfANewLeadership_withinAMinuteOfTheLastWarn_warnsAgain_andCountsFromOne() {
        try (var logged = LogCapture.capture(BootstrapFailureLog.class, Level.INFO, false)) {
            var module = module();

            cluster.failCoreWrites(Integer.MAX_VALUE);
            module.onLeaderGained();
            fireAfter(Duration.ZERO);
            module.onLeaderLost();
            module.onLeaderGained();

            assertThat(logged.messages(Level.WARN)).as("one WARN for each leadership").hasSize(2);
            assertThat(logged.messages(Level.WARN).getLast()).contains("1 failed attempts");
        }
    }

    @Test
    void attemptsDuringARunOfFailures_areLoggedAtDebug_andTheFirstAtInfo() {
        try (var logged = LogCapture.capture(BootstrapModuleRecord.class, Level.DEBUG, false)) {
            var module = module();

            cluster.failCoreWrites(Integer.MAX_VALUE);
            module.onLeaderGained();
            fireAfter(Duration.ZERO);
            fireAfter(Duration.ZERO);

            assertThat(attempts(logged, Level.INFO)).as("the first attempt").isEqualTo(1L);
            assertThat(attempts(logged, Level.DEBUG)).as("the two attempts after a failure").isEqualTo(2L);
        }
    }

    @Test
    void successAfterFailures_isOneInfo_withTheFailureCount() {
        try (var logged = LogCapture.capture(BootstrapFailureLog.class, Level.INFO, false)) {
            var module = module();

            cluster.failCoreWrites(3);
            module.onLeaderGained();
            fireAfter(Duration.ZERO);
            fireAfter(Duration.ZERO);
            assertThat(logged.messages(Level.INFO)).as("every write failed so far").isEmpty();

            fireAfter(Duration.ZERO);
            module.retryIfNeeded();

            assertThat(logged.messages(Level.INFO)).hasSize(1);
            assertThat(logged.messages(Level.INFO).getFirst()).contains("after 3 failed attempts");
        }
    }

    @Test
    void leaderEpochMovesWhilePlanningTheFirstWrite_theSkippedWriteIsRetried() {
        var module = module();

        leaderEpochMoves.set(1);
        module.onLeaderGained();
        assertThat(cluster.batches).as("the write is skipped").isEmpty();
        assertThat(scheduler.pending()).as("one retry is pending").hasSize(1);

        scheduler.fireNext();

        assertThat(committedCoreIncarnation()).isEqualTo(Option.some(INCARNATION));
    }

    @Test
    void leaderEpochMovesWhilePlanningARetry_theSkippedWriteIsRetried() {
        var module = module();

        cluster.failCoreWrites(1);
        module.onLeaderGained();
        leaderEpochMoves.set(1);
        scheduler.fireNext();
        assertThat(cluster.batches).as("the retry's write is skipped").hasSize(1);
        assertThat(scheduler.pending()).as("one retry is pending").hasSize(1);

        scheduler.fireNext();

        assertThat(committedCoreIncarnation()).isEqualTo(Option.some(INCARNATION));
    }

    @Test
    void backoff_doublesToTheMaximum_andRestartsWithTheNextLeadership() {
        var module = module();

        cluster.failCoreWrites(Integer.MAX_VALUE, new ConsensusError.QuorumPaused(SELF));
        module.onLeaderGained();
        for (var pass = 0; pass < 7; pass++) {
            scheduler.fireNext();
        }
        module.onLeaderLost();
        module.onLeaderGained();

        assertThat(scheduler.delaysMillis()).containsExactly(500L, 1_000L, 2_000L, 4_000L, 8_000L, 16_000L, 30_000L, 30_000L, 500L);
    }

    /// Three provisional mints are unanswered when the incarnation commits. They answer success after the rewrite failed, so the
    /// provisional cap is reached while the rewrite is still open: the cap must not hold the rewrite back.
    @Test
    void provisionalMintsAnsweringAfterTheIncarnationCommit_doNotHoldTheFailedRewriteBack() {
        var module = module();

        incarnation.set(Epoch.NO_INCARNATION);
        var mints = List.of(heldWrite(module::onLeaderGained), heldWrite(module::retryIfNeeded), heldWrite(module::retryIfNeeded));

        incarnation.set(INCARNATION);
        cluster.failCoreWrites(1, new ConsensusError.ApplyTimeout(1L));
        module.onIncarnationCommitted();
        mints.forEach(mint -> mint.succeed(List.of()));
        assertThat(committedCoreIncarnation()).as("the rewrite failed").isEqualTo(Option.none());

        scheduler.fireNext();

        assertThat(committedCoreIncarnation()).isEqualTo(Option.some(INCARNATION));
    }

    /// The committed incarnation is visible to an event before the commit's own hook clears the count of the provisional mints: a write
    /// under it does not read that count.
    @Test
    void eventAfterTheIncarnationCommits_beforeTheCountIsCleared_rewritesTheRecordAtTheCap() {
        var module = module();

        incarnation.set(Epoch.NO_INCARNATION);
        heldWrite(module::onLeaderGained);
        heldWrite(module::retryIfNeeded);
        heldWrite(module::retryIfNeeded);

        incarnation.set(INCARNATION);
        module.retryIfNeeded();

        assertThat(committedCoreIncarnation()).isEqualTo(Option.some(INCARNATION));
    }

    /// An unanswered mint takes its place under the cap when it is submitted, and a failed one gives the place back.
    @Test
    void eventsWhileProvisionalMintsAreUnanswered_stayWithinTheCap_andAFailedMintGivesItsPlaceBack() {
        var module = module();

        incarnation.set(Epoch.NO_INCARNATION);
        var first = heldWrite(module::onLeaderGained);

        for (var event = 0; event < 2 * BootstrapModule.BOOTSTRAP_MAX_ATTEMPTS; event++) {
            heldWrite(module::retryIfNeeded);
        }
        assertThat(cluster.coreWrites()).as("unanswered mints").isEqualTo(BootstrapModule.BOOTSTRAP_MAX_ATTEMPTS);

        first.fail(new ConsensusError.ApplyTimeout(1L));
        scheduler.fireNext();
        module.retryIfNeeded();

        assertThat(cluster.coreWrites()).as("one more mint, in the place of the failed one").isEqualTo(BootstrapModule.BOOTSTRAP_MAX_ATTEMPTS + 1L);
    }

    /// The count was cleared after the failed mint was submitted, so its failure takes nothing from the mints counted since.
    @Test
    void provisionalMintFailingAfterTheIncarnationClear_leavesTheNewCountAlone() {
        var module = module();

        incarnation.set(Epoch.NO_INCARNATION);
        var earlier = heldWrite(module::onLeaderGained);

        failsAfterTheClear(module, earlier, module::onIncarnationCommitted);
    }

    /// As above, with the count cleared by a new leadership.
    @Test
    void provisionalMintFailingInTheNextLeadership_leavesTheNewCountAlone() {
        var module = module();

        incarnation.set(Epoch.NO_INCARNATION);
        var earlier = heldWrite(module::onLeaderGained);

        module.onLeaderLost();
        failsAfterTheClear(module, earlier, module::onLeaderGained);
    }

    private void failsAfterTheClear(BootstrapModule module, Promise<List<Object>> earlier, Runnable clearAndMint) {
        heldWrite(clearAndMint);
        earlier.fail(new ConsensusError.ApplyTimeout(1L));
        for (var event = 0; event < 2 * BootstrapModule.BOOTSTRAP_MAX_ATTEMPTS; event++) {
            heldWrite(module::retryIfNeeded);
        }

        assertThat(cluster.coreWrites()).as("the earlier mint and a full cap after the clear").isEqualTo(BootstrapModule.BOOTSTRAP_MAX_ATTEMPTS + 1L);
    }

    /// A refused write (#4334) is decided again at once, within a bound; past the bound the timer takes it over (#4585), so a quiet
    /// cluster still gets the record.
    @Test
    void refusedPastTheResubmissionBound_isRetriedOnTheTimer() {
        var refused = 4;
        var module = module();

        cluster.failCoreWrites(refused,
                               StaleSubmission.staleSubmission(DhtPartitionOwnershipKey.dhtPartitionOwnershipKey(BootstrapModule.CORE_PARTITION_ID),
                                                               ULID.ulid(),
                                                               1L));
        module.onLeaderGained();
        assertThat(cluster.coreWrites()).as("the first write and its bounded repeats").isEqualTo((long) refused);
        assertThat(scheduler.pending()).as("the retry that takes over").hasSize(1);

        scheduler.fireNext();

        assertThat(committedCoreIncarnation()).isEqualTo(Option.some(INCARNATION));
    }

    /// Runs `step` with its core write left unanswered.
    private Promise<List<Object>> heldWrite(Runnable step) {
        var answer = cluster.holdCoreWrite();

        step.run();

        return answer;
    }

    private static long attempts(LogCapture logged, Level level) {
        return logged.messages(level)
                     .stream()
                     .filter(message -> message.startsWith("Bootstrapping DhtPartitionOwnershipKey"))
                     .count();
    }

    private void fireAfter(Duration elapsed) {
        clockNanos.addAndGet(elapsed.toNanos());
        scheduler.fireNext();
    }

    private void replacedByAnotherLeader(BootstrapModule module) {
        module.onLeaderLost();
        module(OTHER).onLeaderGained();
        assertThat(committedCoreOwner()).as("the other leader's record is committed").isEqualTo(Option.some(OTHER));
    }

    private boolean rewrittenWithin(long millis) {
        return PollUntil.pollUntil(this::committedCoreIncarnation,
                                   Option.some(INCARNATION)::equals,
                                   Duration.ofMillis(millis))
                        .met();
    }

    private BootstrapModule module() {
        return module(SELF);
    }

    /// The module of the node `self`, the only core member it sees. Every module shares the cluster and the committed store.
    private BootstrapModule module(NodeId self) {
        return BootstrapModule.bootstrapModule(() -> true,
                                               this::generationEpoch,
                                               this::currentLeaderEpoch,
                                               HlcClock.hlcClock(new NodeId("test-self")),
                                               () -> Set.of(self),
                                               this::committedKv,
                                               () -> self,
                                               () -> new BootstrapModule.ClusterConfigBaseline(1, 1, 0),
                                               cluster,
                                               scheduler,
                                               clockNanos::get);
    }

    private BootstrapModule productionModule() {
        return BootstrapModule.bootstrapModule(() -> true,
                                               this::generationEpoch,
                                               this::currentLeaderEpoch,
                                               HlcClock.hlcClock(new NodeId("test-self")),
                                               () -> Set.of(SELF),
                                               this::committedKv,
                                               () -> SELF,
                                               () -> new BootstrapModule.ClusterConfigBaseline(1, 1, 0),
                                               cluster);
    }

    private Epoch generationEpoch() {
        return Epoch.epoch(incarnation.get(), RABIA_TERM, 0L);
    }

    private Option<Long> currentLeaderEpoch() {
        var moves = leaderEpochMoves.getAndUpdate(left -> Math.max(0, left - 1)) > 0;

        return Option.some(moves ? leaderEpoch.getAndIncrement() : leaderEpoch.get());
    }

    private Option<Long> committedCoreIncarnation() {
        return committedCoreRecord().map(record -> record.ownerEpoch().incarnation());
    }

    private Option<NodeId> committedCoreOwner() {
        return committedCoreRecord().map(DhtPartitionOwnershipValue::ownerNodeId);
    }

    private Option<DhtPartitionOwnershipValue> committedCoreRecord() {
        return Option.option(committedKv().get(DhtPartitionOwnershipKey.dhtPartitionOwnershipKey(BootstrapModule.CORE_PARTITION_ID)))
                     .map(DhtPartitionOwnershipValue.class::cast);
    }

    private Map<AetherKey, AetherValue> committedKv() {
        var kv = new HashMap<AetherKey, AetherValue>();

        cluster.committed.stream()
                         .flatMap(List::stream)
                         .forEach(command -> putInto(kv, command));

        return Map.copyOf(kv);
    }

    private static void putInto(Map<AetherKey, AetherValue> kv, KVCommand<AetherKey> command) {
        if (command instanceof KVCommand.Put<?, ?> put) {
            kv.put((AetherKey) put.key(), (AetherValue) put.value());
        }
    }

    /// Captures each scheduled retry instead of timing it. A cancelled one can still be run by a test: a cancel can lose to a
    /// retry that is already firing.
    private static final class ManualScheduler implements BootstrapModule.RetryScheduler {
        private final List<ScheduledRetry> scheduled = new ArrayList<>();

        @Override
        public ScheduledFuture<?> schedule(Runnable runnable, TimeSpan delay) {
            var retry = new ScheduledRetry(runnable, delay);

            scheduled.add(retry);

            return retry;
        }

        List<ScheduledRetry> pending() {
            return scheduled.stream().filter(retry -> !retry.isDone()).toList();
        }

        void fireNext() {
            pending().getFirst().run();
        }

        List<Long> delaysMillis() {
            return scheduled.stream().map(retry -> retry.getDelay(TimeUnit.MILLISECONDS)).toList();
        }
    }

    private static final class ScheduledRetry implements ScheduledFuture<Object> {
        private final Runnable runnable;
        private final TimeSpan delay;
        private boolean cancelled;
        private boolean fired;

        private ScheduledRetry(Runnable runnable, TimeSpan delay) {
            this.runnable = runnable;
            this.delay = delay;
        }

        void run() {
            fired = true;
            runnable.run();
        }

        @Override public long getDelay(TimeUnit unit) {return unit.convert(delay.nanos(), TimeUnit.NANOSECONDS);}

        @Override public int compareTo(Delayed other) {
            return Long.compare(getDelay(TimeUnit.NANOSECONDS), other.getDelay(TimeUnit.NANOSECONDS));
        }

        @Override public boolean cancel(boolean mayInterruptIfRunning) {
            cancelled = !fired;

            return cancelled;
        }

        @Override public boolean isCancelled() {return cancelled;}

        @Override public boolean isDone() {return cancelled || fired;}

        @Override public Object get() {return Unit.unit();}

        @Override public Object get(long timeout, TimeUnit unit) {return Unit.unit();}
    }

    /// Queues every reaction until the test runs them.
    private static final class HeldReactExecutor implements ReactExecutor {
        private final List<Runnable> queued = new ArrayList<>();

        void runAll() {
            var reactions = List.copyOf(queued);

            queued.clear();
            reactions.forEach(Runnable::run);
        }

        @Override public Unit react(String reaction, Runnable call) {
            queued.add(call);

            return Unit.unit();
        }

        @Override public Unit undo(String reaction, Runnable call) {return react(reaction, call);}

        @Override public String component() {return "BootstrapModule";}

        @Override public long queueDepth() {return queued.size();}

        @Override public long highWater() {return queued.size();}

        @Override public long droppedEngineStopped() {return 0L;}

        @Override public Unit close() {return Unit.unit();}
    }
}
