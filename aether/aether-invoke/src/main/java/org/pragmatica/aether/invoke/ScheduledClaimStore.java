// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.invoke;

import java.util.List;
import java.util.UUID;
import java.util.function.UnaryOperator;

import org.pragmatica.aether.slice.kvstore.AetherKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.ScheduledTaskClaimKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.ScheduledTaskStateKey;
import org.pragmatica.aether.slice.kvstore.AetherValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.ScheduledTaskClaimValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.ScheduledTaskStateValue;
import org.pragmatica.cluster.state.kvstore.KVCommand;
import org.pragmatica.cluster.state.kvstore.KVStore;
import org.pragmatica.cluster.state.kvstore.LeaderKey;
import org.pragmatica.cluster.state.kvstore.LeaderValue;
import org.pragmatica.consensus.StateMachine.Batch;
import org.pragmatica.consensus.rabia.CorrelationId;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Functions.Fn1;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Unit;
import org.pragmatica.messaging.MessageRouter;
import org.pragmatica.serialization.FrameworkCodecs;

import static org.pragmatica.lang.Option.none;
import static org.pragmatica.lang.Option.some;


/// The committed state a scheduled fire decides from and writes to: the durable in-flight claims of SINGLE-mode tasks
/// (#1155) and the late answer of an UNKNOWN fire (#3857). It is the committed cluster state in a node, and an applier of
/// its own in a scheduler that does not share claims with another.
///
/// `read` and `readState` return the COMMITTED row as this node sees it. `write` resolves once the command has been
/// applied, and a write the applier refused still resolves: a refused write mutates nothing and says nothing, so the writer
/// confirms by reading the row back (see [ScheduledTaskClaims]).
public interface ScheduledClaimStore {
    /// How many times a late answer is applied to the committed row before it is given up.
    int LATE_ROUNDS = 5;

    /// Why a late answer was not recorded although the store answered.
    enum LateAnswerError implements Cause {
        ROW_KEPT_CHANGING("the outcome row or the leader changed on every attempt");
        private final String message;
        LateAnswerError(String message) {
            this.message = message;
        }
        @Override
        public String message() {
            return message;
        }
    }

    /// A late answer that was committed: the committed row it replaced, the row it was applied to, and the result.
    record LateResolved(ScheduledTaskStateValue expected,
                        ScheduledTaskStateValue base,
                        ScheduledTaskStateValue resolved) {
        static LateResolved lateResolved(ScheduledTaskStateValue expected,
                                         ScheduledTaskStateValue base,
                                         ScheduledTaskStateValue resolved) {
            return new LateResolved(expected, base, resolved);
        }
    }

    Option<ScheduledTaskClaimValue> read(ScheduledTaskClaimKey key);
    Promise<Unit> write(KVCommand<AetherKey> command);
    /// Read from the store itself: a registry fed by its notifications can lag it.
    Option<ScheduledTaskStateValue> readState(ScheduledTaskStateKey key);

    /// Replaces the outcome row only while it still equals `expected` under the committed leader; `false` when refused.
    Promise<Boolean> replaceState(ScheduledTaskStateKey key,
                                  ScheduledTaskStateValue expected,
                                  ScheduledTaskStateValue replacement);

    /// Applies the late answer of the fire that wrote `fired` to the COMMITTED row, by compare-and-set: what a newer fire
    /// committed meanwhile is never overwritten, and after a refusal the answer is applied again to the row as it is then.
    /// None when there is no row (the task was removed). Fails with [LateAnswerError] after [#LATE_ROUNDS] refusals, and
    /// with the submission's own cause, not retried, when its outcome is unknown: applying it again could count it twice.
    ///
    /// Accepted limit: ordinary state writes are whole rows, so any one built on the row from before this answer and still
    /// in flight (a skipped tick, the next fire, an injected fire, also from the same leader) may drop the answered fire's
    /// counters and, while it is the newest fire, its outcome, until the next completed run. Status and events only.
    default Promise<Option<LateResolved>> resolveLate(ScheduledTaskStateKey key,
                                                      ScheduledTaskStateValue fired,
                                                      UnaryOperator<ScheduledTaskStateValue> resolution) {
        return lateRound(key, fired, resolution, 1);
    }

    private Promise<Option<LateResolved>> lateRound(ScheduledTaskStateKey key,
                                                    ScheduledTaskStateValue fired,
                                                    UnaryOperator<ScheduledTaskStateValue> resolution,
                                                    int round) {
        return readState(key).fold(() -> Promise.success(none()), row -> attemptLate(key, row, fired, resolution, round));
    }

    private Promise<Option<LateResolved>> attemptLate(ScheduledTaskStateKey key,
                                                      ScheduledTaskStateValue row,
                                                      ScheduledTaskStateValue fired,
                                                      UnaryOperator<ScheduledTaskStateValue> resolution,
                                                      int round) {
        var base = ScheduledTaskStateValue.resolutionBase(row, fired);
        var attempt = LateResolved.lateResolved(row, base, resolution.apply(base));

        return replaceState(key, row, attempt.resolved()).flatMap(accepted -> settleLateRound(accepted,
                                                                                              key,
                                                                                              attempt,
                                                                                              fired,
                                                                                              resolution,
                                                                                              round));
    }

    private Promise<Option<LateResolved>> settleLateRound(boolean accepted,
                                                          ScheduledTaskStateKey key,
                                                          LateResolved attempt,
                                                          ScheduledTaskStateValue fired,
                                                          UnaryOperator<ScheduledTaskStateValue> resolution,
                                                          int round) {
        if (accepted) {
            return Promise.success(some(attempt));
        }

        return round < LATE_ROUNDS
               ? lateRound(key, fired, resolution, round + 1)
               : LateAnswerError.ROW_KEPT_CHANGING.promise();
    }

    /// A store private to one scheduler: the cluster's own applier ([KVStore]) over a map nobody else writes, so every
    /// fence the cluster enforces is enforced here by the same code, not by a copy of its rules. A scheduler that does not
    /// share it with another sees exactly the pre-#1155 behaviour: a claim that holds on its own node only. It holds no
    /// outcome rows (the state writer of such a scheduler writes elsewhere), so a late answer finds none and is dropped.
    static ScheduledClaimStore inMemory() {
        // The applier is fed commands directly and never snapshotted, so the codec is only what its constructor asks for.
        var codec = FrameworkCodecs.frameworkCodecs();

        return over(new KVStore<>(MessageRouter.mutable(), codec, codec));
    }

    /// A store over `applier`, which several schedulers (and the state writes of their fires) can share, as they share the
    /// committed state in a node. Commands are applied one batch at a time, in the order they arrive.
    static ScheduledClaimStore over(KVStore<AetherKey, AetherValue> applier) {
        return scheduledClaimStore(applier, commands -> Promise.success(applyInOrder(applier, commands)));
    }

    /// A store reading `committed` and writing through `apply`, which resolves with the applier's results once the commands
    /// have been applied to `committed`.
    static ScheduledClaimStore scheduledClaimStore(KVStore<AetherKey, AetherValue> committed,
                                                   Fn1<Promise<List<Object>>, List<KVCommand<AetherKey>>> apply) {
        record scheduledClaimStore(KVStore<AetherKey, AetherValue> committed,
                                   Fn1<Promise<List<Object>>, List<KVCommand<AetherKey>>> apply) implements ScheduledClaimStore {
            @Override
            public Option<ScheduledTaskClaimValue> read(ScheduledTaskClaimKey key) {
                return committed.getTyped(key, ScheduledTaskClaimValue.class);
            }

            @Override
            public Promise<Unit> write(KVCommand<AetherKey> command) {
                return apply.apply(List.of(command))
                            .mapToUnit();
            }

            @Override
            public Option<ScheduledTaskStateValue> readState(ScheduledTaskStateKey key) {
                return committed.getTyped(key, ScheduledTaskStateValue.class);
            }

            @Override
            public Promise<Boolean> replaceState(ScheduledTaskStateKey key,
                                                 ScheduledTaskStateValue expected,
                                                 ScheduledTaskStateValue replacement) {
                return committed.getTyped(LeaderKey.INSTANCE, LeaderValue.class)
                                .fold(() -> Promise.success(false),
                                      leader -> swap(leader, key, expected, replacement));
            }

            private Promise<Boolean> swap(LeaderValue leader,
                                          ScheduledTaskStateKey key,
                                          ScheduledTaskStateValue expected,
                                          ScheduledTaskStateValue replacement) {
                var mutation = new KVCommand.Mutation<AetherKey, AetherValue>(key, some(expected), some(replacement));
                var transaction = new KVCommand.LeaderTransaction<AetherKey, AetherValue>(key,
                                                                                          UUID.randomUUID().toString(),
                                                                                          leader,
                                                                                          List.of(),
                                                                                          List.of(mutation));

                return apply.apply(List.of(transaction))
                            .map(results -> accepted(results,
                                                     transaction.transactionId()));
            }

            private static boolean accepted(List<Object> results, String transactionId) {
                return results.stream()
                              .anyMatch(result -> result instanceof KVCommand.TransactionResult outcome
                                                  && outcome.transactionId()
                                                            .equals(transactionId)
                                                  && outcome.accepted());
            }
        }

        return new scheduledClaimStore(committed, apply);
    }

    private static List<Object> applyInOrder(KVStore<AetherKey, AetherValue> applier,
                                             List<KVCommand<AetherKey>> commands) {
        synchronized (applier) {
            return applier.process(batchOf(commands));
        }
    }

    /// A batch built without `createBatch`, which hashes the encoded command into the id: the codec of an in-memory applier
    /// has no encoding for the claim types (it is never asked to encode anything else either).
    private static Batch<KVCommand<AetherKey>> batchOf(List<KVCommand<AetherKey>> commands) {
        return new Batch<>(Batch.Id.randomId(),
                           commands.stream().map(_ -> CorrelationId.randomCorrelationId()).toList(),
                           System.nanoTime(),
                           commands);
    }
}
