// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment;

import org.pragmatica.aether.slice.kvstore.AetherKey;
import org.pragmatica.aether.slice.kvstore.AetherValue;
import org.pragmatica.cluster.node.ClusterNode;
import org.pragmatica.cluster.state.kvstore.KVCommand;
import org.pragmatica.cluster.state.kvstore.KVStore;
import org.pragmatica.cluster.state.kvstore.StaleSubmission;
import org.pragmatica.consensus.ConsensusError;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.rabia.CommittedOutcome;
import org.pragmatica.consensus.rabia.CorrelationId;
import org.pragmatica.consensus.topology.TopologyManager;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Unit;
import org.pragmatica.utility.ULID;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.IntUnaryOperator;
import java.util.function.Predicate;

import org.junit.jupiter.api.Assertions;

/// Two cores with one committed log, for the retry loops of #4333. A submission is its id AND its commands (the batch id is a
/// hash of both): it takes one slot however many times it is submitted and to whichever core, and a submission that is
/// already committed is answered `AlreadyCommitted`. A repeat with another id or other commands is another submission.
/// The engine's own tests prove that behaviour on the real engine; this double states it so that a loop can be driven through it.
/// The twin of the double in aether-invoke's `HttpRoutePublisher` tests, plus [#onEachAttempt] for writes that carry the clock.
/// With [#oneCore(NodeId, KVStore)] a committed submission is applied by that store, the real applier, under its own batch id.
public final class TwoCoreCluster implements ClusterNode<KVCommand<AetherKey>> {
    /// What one attempt meets. Attempts after the script are [#COMMITS].
    public enum Fate {
        /// Not committed yet, the caller times out; [#deliverPending] commits it later.
        STAYS_PENDING,
        COMMITS,
        /// Committed, but the caller times out.
        COMMITS_UNANSWERED,
        /// Answered with an outcome this node cannot name; nothing says that it was applied.
        OUTCOME_UNKNOWN,
        /// Answered `AlreadyCommitted` with an outcome other than applied.
        COMMITTED_NOT_APPLIED,
        /// The state machine refused the submission: nothing of it is applied (#4334).
        REFUSED
    }

    public record Attempt(int core, CorrelationId submissionId, List<KVCommand<AetherKey>> commands) {
        boolean sameSubmission(Attempt other) {
            return submissionId.equals(other.submissionId) && commands.equals(other.commands);
        }
    }

    private static final ULID REFUSING_STAMP = ULID.ulid();

    private final NodeId self;
    private final IntUnaryOperator coreOfAttempt;
    private final Deque<Fate> script = new ArrayDeque<>();
    private final List<Attempt> attempts = new ArrayList<>();
    private final List<Attempt> pending = new ArrayList<>();
    private final List<Attempt> slots = new ArrayList<>();
    private final Applier applier;
    private Runnable eachAttempt = () -> {};
    private long refusalRevision = 1;
    private Option<Predicate<KVCommand<AetherKey>>> held = Option.none();

    private TwoCoreCluster(NodeId self, IntUnaryOperator coreOfAttempt, Applier applier) {
        this.self = self;
        this.coreOfAttempt = coreOfAttempt;
        this.applier = applier;
    }

    /// Every attempt reaches the same core, as on a node that is a core itself.
    public static TwoCoreCluster oneCore(NodeId self) {
        return new TwoCoreCluster(self, _ -> 0, new LastWriteWins(new HashMap<>()));
    }

    /// As [#oneCore(NodeId)], with `store` applying what commits: its rules decide, and it notifies its router.
    public static TwoCoreCluster oneCore(NodeId self, KVStore<AetherKey, AetherValue> store) {
        return new TwoCoreCluster(self, _ -> 0, new StoreApplier(store));
    }

    /// Each attempt reaches the other core than the one before, as on a worker.
    public static TwoCoreCluster alternatingCores(NodeId self) {
        return new TwoCoreCluster(self, attempt -> attempt % 2, new LastWriteWins(new HashMap<>()));
    }

    public synchronized void script(Fate... fates) {
        script.addAll(List.of(fates));
    }

    /// The revision every later refusal carries: the one after the slot of the refused batch.
    public synchronized void refuseAt(long revision) {
        refusalRevision = revision;
    }

    /// The next attempt carrying a command that matches `write` is [Fate#STAYS_PENDING]; the script is not consulted for it.
    public synchronized void holdNext(Predicate<KVCommand<AetherKey>> write) {
        held = Option.some(write);
    }

    public synchronized int pendingCount() {
        return pending.size();
    }

    /// Runs `action` at every attempt, before its answer: a test advances its clock here, so commands built per attempt differ.
    public synchronized void onEachAttempt(Runnable action) {
        eachAttempt = action;
    }

    public synchronized List<Attempt> attempts() {
        return List.copyOf(attempts);
    }

    public synchronized int slotCount() {
        return slots.size();
    }

    public synchronized Object stored(AetherKey key) {
        return applier.stored(key);
    }

    public synchronized void deliverPending() {
        pending.forEach(this::commit);
        pending.clear();
    }

    @Override
    public NodeId self() {
        return self;
    }

    @Override
    public TopologyManager topologyManager() {
        return Assertions.fail("topologyManager() is not exercised by a retry loop");
    }

    @Override
    public Promise<Unit> start() {
        return Promise.unitPromise();
    }

    @Override
    public Promise<Unit> stop() {
        return Promise.unitPromise();
    }

    @Override
    public <R> Promise<List<R>> apply(List<KVCommand<AetherKey>> commands) {
        return apply(CorrelationId.randomCorrelationId(), commands);
    }

    @Override
    public synchronized <R> Promise<List<R>> apply(CorrelationId submissionId, List<KVCommand<AetherKey>> commands) {
        var attempt = new Attempt(coreOfAttempt.applyAsInt(attempts.size()), submissionId, List.copyOf(commands));

        attempts.add(attempt);
        eachAttempt.run();

        return switch (fateOf(attempt)) {
            case STAYS_PENDING -> {
                pending.add(attempt);
                yield new ConsensusError.ApplyTimeout(1).promise();
            }
            case COMMITS -> commit(attempt).fold(() -> alreadyCommitted(CommittedOutcome.APPLIED), TwoCoreCluster::answer);
            case COMMITS_UNANSWERED -> {
                commit(attempt);
                yield new ConsensusError.ApplyTimeout(1).promise();
            }
            case OUTCOME_UNKNOWN -> new ConsensusError.CommittedOutcomeUnknown(self, "batch").promise();
            case COMMITTED_NOT_APPLIED -> alreadyCommitted(CommittedOutcome.UNKNOWN);
            case REFUSED -> refusal(commands.getFirst().key(), refusalRevision).promise();
        };
    }

    static StaleSubmission refusal(AetherKey key, long revision) {
        return StaleSubmission.staleSubmission(key, REFUSING_STAMP, revision);
    }

    private <R> Promise<List<R>> alreadyCommitted(CommittedOutcome outcome) {
        return new ConsensusError.AlreadyCommitted(self, "batch", outcome).promise();
    }

    private Fate fateOf(Attempt attempt) {
        if (held.filter(write -> attempt.commands().stream().anyMatch(write)).isPresent()) {
            held = Option.none();

            return Fate.STAYS_PENDING;
        }

        return script.isEmpty() ? Fate.COMMITS : script.poll();
    }

    @SuppressWarnings("unchecked")
    private static <R> Promise<List<R>> answer(List<Object> results) {
        return Promise.success((List<R>) results);
    }

    /// The applier's results; empty when the submission already has a slot.
    private Option<List<Object>> commit(Attempt attempt) {
        if (slots.stream().anyMatch(attempt::sameSubmission)) {
            return Option.none();
        }

        slots.add(attempt);

        return Option.some(applier.apply(attempt));
    }

    private interface Applier {
        List<Object> apply(Attempt attempt);

        Object stored(AetherKey key);
    }

    private record LastWriteWins(Map<AetherKey, Object> store) implements Applier {
        @Override
        public List<Object> apply(Attempt attempt) {
            attempt.commands().forEach(this::applyCommand);

            return List.of();
        }

        @Override
        public Object stored(AetherKey key) {
            return store.get(key);
        }

        private void applyCommand(KVCommand<AetherKey> command) {
            switch (command) {
                case KVCommand.Put<AetherKey, ?> put -> store.put(put.key(), put.value());
                case KVCommand.Remove<AetherKey> remove -> store.remove(remove.key());
                default -> Assertions.fail("not a command of the retry loops under test: " + command);
            }
        }
    }

    private record StoreApplier(KVStore<AetherKey, AetherValue> store) implements Applier {
        @Override
        public List<Object> apply(Attempt attempt) {
            return store.process(store.createBatch(attempt.submissionId(), attempt.commands()));
        }

        @Override
        public Object stored(AetherKey key) {
            return store.snapshot().get(key);
        }
    }
}
