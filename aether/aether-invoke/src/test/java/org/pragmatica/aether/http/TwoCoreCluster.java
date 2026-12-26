// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.http;

import org.pragmatica.aether.slice.kvstore.AetherKey;
import org.pragmatica.cluster.node.ClusterNode;
import org.pragmatica.cluster.state.kvstore.IncarnationMismatch;
import org.pragmatica.cluster.state.kvstore.IncarnationTag;
import org.pragmatica.cluster.state.kvstore.KVCommand;
import org.pragmatica.cluster.state.kvstore.StaleSubmission;
import org.pragmatica.consensus.ConsensusError;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.rabia.CommittedOutcome;
import org.pragmatica.consensus.rabia.CorrelationId;
import org.pragmatica.consensus.rabia.SubmissionIds;
import org.pragmatica.consensus.topology.TopologyManager;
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

import org.junit.jupiter.api.Assertions;

/// Two cores with one committed log, for the retry loops of #4333. A submission is its id AND its commands (the batch id is a
/// hash of both): it takes one slot however many times it is submitted and to whichever core, and a submission that is
/// already committed is answered `AlreadyCommitted`. A repeat with another id or other commands is another submission.
/// The engine's own tests prove that behaviour on the real engine; this double states it so that a loop can be driven through it.
final class TwoCoreCluster implements ClusterNode<KVCommand<AetherKey>> {
    /// What one attempt meets. Attempts after the script are [#COMMITS].
    enum Fate {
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
        REFUSED,
        /// The core refused the submission because it was decided under another cluster incarnation (#4334): nothing of it was submitted.
        DECIDED_ELSEWHERE
    }

    private static final IncarnationTag CORE_INCARNATION = IncarnationTag.incarnationTag(1L, "core-id", "core-lineage");

    record Attempt(int core, CorrelationId submissionId, List<KVCommand<AetherKey>> commands) {
        boolean sameSubmission(Attempt other) {
            return submissionId.equals(other.submissionId) && commands.equals(other.commands);
        }
    }

    private static final ULID REFUSING_STAMP = ULID.ulid();

    private final SubmissionIds submissionIds = SubmissionIds.submissionIds();
    private final NodeId self;
    private final IntUnaryOperator coreOfAttempt;
    private final Deque<Fate> script = new ArrayDeque<>();
    private final List<Attempt> attempts = new ArrayList<>();
    private final List<Attempt> pending = new ArrayList<>();
    private final List<Attempt> slots = new ArrayList<>();
    private final Map<AetherKey, Object> store = new HashMap<>();

    private TwoCoreCluster(NodeId self, IntUnaryOperator coreOfAttempt) {
        this.self = self;
        this.coreOfAttempt = coreOfAttempt;
    }

    /// Every attempt reaches the same core, as on a node that is a core itself.
    static TwoCoreCluster oneCore(NodeId self) {
        return new TwoCoreCluster(self, _ -> 0);
    }

    /// Each attempt reaches the other core than the one before, as on a worker.
    static TwoCoreCluster alternatingCores(NodeId self) {
        return new TwoCoreCluster(self, attempt -> attempt % 2);
    }

    synchronized void script(Fate... fates) {
        script.addAll(List.of(fates));
    }

    synchronized List<Attempt> attempts() {
        return List.copyOf(attempts);
    }

    synchronized int slotCount() {
        return slots.size();
    }

    synchronized Object stored(AetherKey key) {
        return store.get(key);
    }

    synchronized void deliverPending() {
        pending.forEach(this::commit);
        pending.clear();
    }

    @Override
    public NodeId self() {
        return self;
    }

    @Override
    public SubmissionIds submissionIds() {
        return submissionIds;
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

        return switch (script.isEmpty() ? Fate.COMMITS : script.poll()) {
            case STAYS_PENDING -> {
                pending.add(attempt);
                yield new ConsensusError.ApplyTimeout(1).promise();
            }
            case COMMITS -> commit(attempt)
                            ? Promise.success(List.of())
                            : alreadyCommitted(CommittedOutcome.APPLIED);
            case COMMITS_UNANSWERED -> {
                commit(attempt);
                yield new ConsensusError.ApplyTimeout(1).promise();
            }
            case OUTCOME_UNKNOWN -> new ConsensusError.CommittedOutcomeUnknown(self, "batch").promise();
            case COMMITTED_NOT_APPLIED -> alreadyCommitted(CommittedOutcome.UNKNOWN);
            case REFUSED -> refusal(commands.getFirst().key()).promise();
            case DECIDED_ELSEWHERE -> IncarnationMismatch.incarnationMismatch(IncarnationTag.NONE, CORE_INCARNATION, 1L).promise();
        };
    }

    static StaleSubmission refusal(AetherKey key) {
        return StaleSubmission.staleSubmission(key, REFUSING_STAMP, 1);
    }

    private <R> Promise<List<R>> alreadyCommitted(CommittedOutcome outcome) {
        return new ConsensusError.AlreadyCommitted(self, "batch", outcome).promise();
    }

    private boolean commit(Attempt attempt) {
        if (slots.stream().anyMatch(attempt::sameSubmission)) {
            return false;
        }

        slots.add(attempt);
        attempt.commands().forEach(this::applyCommand);

        return true;
    }

    private void applyCommand(KVCommand<AetherKey> command) {
        switch (command) {
            case KVCommand.Put<AetherKey, ?> put -> store.put(put.key(), put.value());
            case KVCommand.Remove<AetherKey> remove -> store.remove(remove.key());
            default -> Assertions.fail("not a command of the retry loops under test: " + command);
        }
    }
}
