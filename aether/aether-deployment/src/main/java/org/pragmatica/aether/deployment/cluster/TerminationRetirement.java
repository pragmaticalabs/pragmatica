// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.cluster;

import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import java.util.function.LongSupplier;

import org.pragmatica.aether.deployment.cluster.fsm2.RetirementUnit;
import org.pragmatica.aether.slice.kvstore.AetherKey;
import org.pragmatica.aether.slice.kvstore.AetherValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.IncarnationPair;
import org.pragmatica.cluster.state.kvstore.KVCommand;
import org.pragmatica.cluster.state.kvstore.KVStore;
import org.pragmatica.cluster.state.kvstore.LeaderKey;
import org.pragmatica.cluster.state.kvstore.LeaderValue;
import org.pragmatica.cluster.state.kvstore.StaleSubmission;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Contract;
import org.pragmatica.lang.Functions.Fn1;
import org.pragmatica.lang.Functions.Fn2;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.io.TimeSpan;
import org.pragmatica.lang.utils.Causes;
import org.pragmatica.lang.utils.Retry;
import org.pragmatica.lang.utils.Retry.BackoffStrategy;
import org.pragmatica.utility.warning.OperatorWarningCode;
import org.pragmatica.utility.warning.OperatorWarningSink;
import org.pragmatica.utility.warning.OperatorWarnings;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import static org.pragmatica.aether.deployment.cluster.fsm2.RetirementUnit.retirementUnit;


/// What a termination authority does to a node's deployment identity once its termination is confirmed (phase-3 design 12 item 4b, CTO
/// ruling session 35): remove its `ActivationDirectiveKey` AND its `NodeDepartureKey` in ONE leader transaction, each expecting the value
/// read, so the directive and the record go together or not at all. The CTM's confirmed reap (B18) and the operator `--force` clear (B19)
/// use it under FSM2; community placement COMPLETE writes the same pair inside its own transaction.
///
/// **A refused retirement is retried, but only for the unit the decision read** (CTO rulings `c0b4ae539` (2), amended by `4c533461f`; #3828
/// design 3.4, TR's one rule): the unit is the node's record, directive and receipt, read once by `RetirementUnit.retirementUnit`. Every attempt,
/// the first included, reads the unit again and asks `firstRead.decide(reference, now)`, the reference being the decided pair `d` of
/// [#retire(NodeId, IncarnationPair)] or else the first read's pair, at every read (#4226 I-ID): an empty unit is done, a record that is not
/// the reference's incarnation (`Incarnations.sameIncarnation`) ends the retirement `Readmitted` and leaves whatever of the unit is present,
/// an ADMITTED record of that incarnation is waited on
/// (`AwaitingDeparture`, not terminal, so the retry asks again), and a DEPARTED record of that incarnation, or an absent one, is removed with the unit it was
/// read in, in ONE leader transaction guarded by the unit's witnesses. The compare-and-set refusal protects the unit read, and a retry must not
/// turn it into a delayed removal of a new state. The retry also ends when it commits and when the node stops. Nothing else deletes the unit
/// under FSM2, so a transient refusal (leadership moved) dropped after one attempt would leave it in place until the next termination.
@FunctionalInterface
public interface TerminationRetirement {
    /// Retires nothing (LEGACY: the cluster deployment FSM deletes the directive at `NodeRemoved`).
    TerminationRetirement NONE = _ -> Promise.unitPromise();
    Promise<Unit> retire(NodeId node);

    /// The pinned retire (#4226 3.5, C-4226-R5): `decided` is the pair the caller's chain decided, carried and never re-read, and the reference
    /// of every read of this retirement. A retirement with no reference pair (`NONE`, the LEGACY gate, test doubles) retires as [#retire(NodeId)].
    default Promise<Unit> retire(NodeId node, IncarnationPair decided) {
        return retire(node);
    }

    /// The `path` label of [Counter] and of the unknown-token event raised by this retirement.
    String PATH = "termination-retirement";

    /// `aether_reap_decided_unknown_token_total{path}` (#4226 C-4226-R10(2), R11): one count per retire decided on a pair whose token is
    /// unknown (0).
    interface Counter {
        @Contract
        void counted(String path);

        Counter NONE = _ -> {};
    }

    /// The retirement was refused: the directive, the record or the committed leader moved since they were read. `origin` is there when the
    /// applier refused the submission as older than a newer write ([StaleSubmission]). That refusal is terminal for its own stamp only, so it does
    /// not end the retirement: the next attempt reads the unit again and submits anew.
    @SuppressWarnings("JBCT-CAUSE-04")
    record Refused(NodeId node, Option<Cause> origin, String message) implements Cause {
        private static final Fn2<Refused, NodeId, Option<Cause>> WITH_ORIGIN = Causes.forTwoValues("Retirement of the directive and departure record of %s was refused: one of them, or the leader, moved",
                                                                                                   Refused::new);

        static final Fn1<Refused, NodeId> FACTORY = node -> WITH_ORIGIN.apply(node, Option.none());

        static Refused refused(NodeId node, Cause origin) {
            return WITH_ORIGIN.apply(node, Option.some(origin));
        }

        @Override
        public Option<Cause> source() {
            return origin;
        }
    }

    /// The unit is no longer the reference incarnation (a re-admitted process, a different known process at the same epoch, or a directive that moved): the retirement ends, and
    /// whatever of the record, the directive and the receipt is present stays.
    record Readmitted(NodeId node, String message) implements Cause.Terminal {
        static final Fn1<Readmitted, NodeId> FACTORY = Causes.forOneValue("Retirement of the directive and departure record of %s ended: the unit is no longer the reference incarnation, so what is present stays",
                                                                          Readmitted::new);
    }

    /// The node is stopping: the retirement ends where it is.
    record Stopped(NodeId node, String message) implements Cause.Terminal {
        static final Fn1<Stopped, NodeId> FACTORY = Causes.forOneValue("Retirement of the directive and departure record of %s ended: the node is stopping",
                                                                       Stopped::new);
    }

    /// The record is ADMITTED of the reference incarnation: its departure has not committed yet, so nothing is removed and the retry asks again.
    record AwaitingDeparture(NodeId node, String message) implements Cause {
        static final Fn1<AwaitingDeparture, NodeId> FACTORY = Causes.forOneValue("Retirement of the directive, departure record and receipt of %s waits for the departure of its record to commit",
                                                                                 AwaitingDeparture::new);
    }

    /// No leader is committed, so no retirement can be witnessed yet.
    record NoCommittedLeader(NodeId node, String message) implements Cause {
        static final Fn1<NoCommittedLeader, NodeId> FACTORY = Causes.forOneValue("Retirement of the directive and departure record of %s waits for a committed leader",
                                                                                 NoCommittedLeader::new);
    }

    /// The production retry: from 500 ms, doubling, capped at 30 s, with no attempt limit; it ends when the retirement commits or there is
    /// nothing left to retire.
    Retry UNTIL_RETIRED = Retry.retry()
                               .attempts(Integer.MAX_VALUE)
                               .strategy(BackoffStrategy.exponential()
                                                        .initialDelay(TimeSpan.timeSpan(500).millis())
                                                        .maxDelay(TimeSpan.timeSpan(30).seconds())
                                                        .factor(2.0)
                                                        .withJitter());

    /// The production retirement (B18, B19): [#directiveAndRecord] under [#UNTIL_RETIRED], ending when `stopped` reports the node stopping (the
    /// node's periodic-task holder, the same stop signal its other retry loops read), and raising its overdue event to `warnings`.
    static TerminationRetirement production(KVStore<AetherKey, AetherValue> store,
                                            Function<List<KVCommand<AetherKey>>, Promise<List<Object>>> applier,
                                            BooleanSupplier stopped,
                                            OperatorWarningSink warnings) {
        return production(store, applier, stopped, warnings, Counter.NONE);
    }

    /// [#production] counting each retire decided on an unknown token in `counter`.
    static TerminationRetirement production(KVStore<AetherKey, AetherValue> store,
                                            Function<List<KVCommand<AetherKey>>, Promise<List<Object>>> applier,
                                            BooleanSupplier stopped,
                                            OperatorWarningSink warnings,
                                            Counter counter) {
        return directiveAndRecord(store,
                                  applier,
                                  UNTIL_RETIRED,
                                  stopped,
                                  Overdue.overdue(warnings, System::nanoTime, OVERDUE_AFTER),
                                  UnknownToken.unknownToken(warnings, counter));
    }

    /// How long a retirement may stay refused before it is an operator's concern. Under [#UNTIL_RETIRED] two minutes is about eight attempts
    /// (500 ms doubling to the 30 s cap), every one refused; a transient refusal (a leader change, a compare-and-set race) clears in one or
    /// two attempts, within seconds, and a leader election in tens of seconds. So a retirement refused for two minutes is stuck, not racing.
    TimeSpan OVERDUE_AFTER = TimeSpan.timeSpan(2).minutes();

    /// [#directiveAndRecord] that raises no overdue event.
    static TerminationRetirement directiveAndRecord(KVStore<AetherKey, AetherValue> store,
                                                    Function<List<KVCommand<AetherKey>>, Promise<List<Object>>> applier,
                                                    Retry retry,
                                                    BooleanSupplier stopped) {
        return directiveAndRecord(store,
                                  applier,
                                  retry,
                                  stopped,
                                  Overdue.overdue(OperatorWarningSink.logOnly(), System::nanoTime, OVERDUE_AFTER));
    }

    /// Reads both keys and the committed leader from `store`, submits through `applier`, and retries under `retry` while the record is the
    /// reference pair's incarnation and `stopped` is false, until the transaction commits or the node holds neither key. A node holding neither key writes
    /// nothing. Refused past `overdue`'s bound, it raises one overdue event, and one resolved event when it ends. The retirement runs on the
    /// one node whose authority started it (the leader's reap, or the node the operator's clear reached), so these events have one emitter.
    static TerminationRetirement directiveAndRecord(KVStore<AetherKey, AetherValue> store,
                                                    Function<List<KVCommand<AetherKey>>, Promise<List<Object>>> applier,
                                                    Retry retry,
                                                    BooleanSupplier stopped,
                                                    Overdue overdue) {
        return directiveAndRecord(store,
                                  applier,
                                  retry,
                                  stopped,
                                  overdue,
                                  UnknownToken.unknownToken(OperatorWarningSink.logOnly(), Counter.NONE));
    }

    /// [#directiveAndRecord] raising the unknown-token event and count through `unknownToken`.
    static TerminationRetirement directiveAndRecord(KVStore<AetherKey, AetherValue> store,
                                                    Function<List<KVCommand<AetherKey>>, Promise<List<Object>>> applier,
                                                    Retry retry,
                                                    BooleanSupplier stopped,
                                                    Overdue overdue,
                                                    UnknownToken unknownToken) {
        return UnitRetirement.unitRetirement(store, applier, retry, stopped, overdue, unknownToken);
    }

    /// The retirement of [#directiveAndRecord]: both verbs read the unit once and retry against one reference pair, the decided `d` when given,
    /// else the first read's pair.
    record UnitRetirement(KVStore<AetherKey, AetherValue> store,
                          Function<List<KVCommand<AetherKey>>, Promise<List<Object>>> applier,
                          Retry retry,
                          BooleanSupplier stopped,
                          Overdue overdue,
                          UnknownToken unknownToken) implements TerminationRetirement {
        static UnitRetirement unitRetirement(KVStore<AetherKey, AetherValue> store,
                                             Function<List<KVCommand<AetherKey>>, Promise<List<Object>>> applier,
                                             Retry retry,
                                             BooleanSupplier stopped,
                                             Overdue overdue,
                                             UnknownToken unknownToken) {
            return new UnitRetirement(store, applier, retry, stopped, overdue, unknownToken);
        }

        @Override
        public Promise<Unit> retire(NodeId node) {
            return retireFrom(node, retirementUnit(store::get, node));
        }

        @Override
        public Promise<Unit> retire(NodeId node, IncarnationPair decided) {
            unknownToken.decided(node, decided);

            return retireTheUnitRead(node, retirementUnit(store::get, node), decided);
        }

        private Promise<Unit> retireFrom(NodeId node, RetirementUnit firstRead) {
            return retireTheUnitRead(node, firstRead, firstRead.pair());
        }

        private Promise<Unit> retireTheUnitRead(NodeId node, RetirementUnit firstRead, IncarnationPair reference) {
            var watch = overdue.watch(node);

            return retry.execute(() -> guardedAttempt(node, firstRead, reference).onFailure(watch::refused))
                        .withResult(watch::ended);
        }

        /// An attempt unless the node is stopping.
        private Promise<Unit> guardedAttempt(NodeId node, RetirementUnit firstRead, IncarnationPair reference) {
            return stopped.getAsBoolean()
                   ? Stopped.FACTORY.apply(node).promise()
                   : attempt(store, applier, node, firstRead, reference, retirementUnit(store::get, node));
        }
    }

    /// The unknown-token decision (#4226 C-4226-R10(2), R-ABA0's observer): a retire decided on a pair whose token is 0 counts once per decision
    /// in `counter` and raises [OperatorWarningCode#REAP_DECIDED_UNKNOWN_TOKEN] once per (node, epoch), `raised` holding the pairs already
    /// raised by this retirement.
    record UnknownToken(OperatorWarningSink warnings, Counter counter, Set<Decided> raised) {
        private static final Logger LOG = LoggerFactory.getLogger(TerminationRetirement.class);

        static UnknownToken unknownToken(OperatorWarningSink warnings, Counter counter) {
            return new UnknownToken(warnings, counter, ConcurrentHashMap.newKeySet());
        }

        /// One (node, epoch) whose unknown-token event is raised.
        record Decided(NodeId node, long epoch) {
            static Decided decided(NodeId node, long epoch) {
                return new Decided(node, epoch);
            }
        }

        @Contract
        void decided(NodeId node, IncarnationPair decided) {
            if (decided.process().bootToken() != 0L) {
                return;
            }

            counter.counted(PATH);
            if (raised.add(Decided.decided(node, decided.epoch()))) {
                OperatorWarnings.raise(LOG,
                                       warnings,
                                       OperatorWarningCode.REAP_DECIDED_UNKNOWN_TOKEN,
                                       node.id(),
                                       "The retirement of node {} was decided on admission epoch {} with an unknown process token (path {}): a second process"
                                      + " of that node id under the same admission cannot be told apart from the decided one",
                                       node.id(),
                                       decided.epoch(),
                                       PATH);
            }
        }
    }

    /// The overdue bound of a retirement and where its events go (owner rule 2026-10-03: an operator-visible condition raises one event on
    /// entering it and one on leaving it).
    ///
    /// **One emitter.** Both retirements run on the leader: the confirmed reap (B18) and the operator `--force` clear (B19) are reached only
    /// through an active topology manager (`ClusterTopologyManagerRecord.clearUnconfirmed` refuses with `NotActive` otherwise, and the manager
    /// is active only on the leader: `AetherNode.toggleCtmOnLeaderChange`). The two can still overlap on that one node for the same terminated
    /// node, so `open` holds the subjects whose overdue warning is raised: a second retirement of the same node raises nothing while the first
    /// one's warning is open. **Accepted limit** (CTO ruling `41eb76809`): a retirement started under an earlier leader keeps retrying after leadership moved, so if
    /// the new leader starts one for the same node, each node raises its own warning. The event aggregator dedupes per node instance and the
    /// operator-warning sink is not owner-gated, a product-wide property to be fixed at the aggregator, not here.
    record Overdue(OperatorWarningSink warnings, LongSupplier clockNs, TimeSpan after, Set<NodeId> open) {
        static Overdue overdue(OperatorWarningSink warnings, LongSupplier clockNs, TimeSpan after) {
            return new Overdue(warnings, clockNs, after, ConcurrentHashMap.newKeySet());
        }

        Watch watch(NodeId node) {
            return new Watch(this, node, clockNs.getAsLong(), new AtomicBoolean());
        }

        /// One retirement's watch: raises [OperatorWarningCode#TERMINATION_RETIREMENT_OVERDUE] once, on the first refusal past the bound, and
        /// [OperatorWarningCode#TERMINATION_RETIREMENT_RESOLVED] once, when the retirement ends, only if the overdue event was raised.
        record Watch(Overdue overdue, NodeId node, long startedNs, AtomicBoolean raised) {
            private static final Logger LOG = LoggerFactory.getLogger(TerminationRetirement.class);

            @Contract
            void refused(Cause cause) {
                if (!cause.isTerminal() && overdue.clockNs().getAsLong() - startedNs >= overdue.after().nanos() && overdue.open()
                                                                                                                          .add(node) && raised.compareAndSet(false,
                                                                                                                                                             true)) {
                    OperatorWarnings.raise(LOG,
                                           overdue.warnings(),
                                           OperatorWarningCode.TERMINATION_RETIREMENT_OVERDUE,
                                           node.id(),
                                           "The directive and departure record of terminated node {} are still not retired after {}: the last attempt was refused ({}). Nothing else removes them under FSM2; the retirement keeps retrying while the unit is the one first read",
                                           node.id(),
                                           overdue.after(),
                                           cause);
                }
            }

            @Contract
            void ended(Result<Unit> outcome) {
                if (raised.get() && overdue.open().remove(node)) {
                    OperatorWarnings.raise(LOG,
                                           overdue.warnings(),
                                           OperatorWarningCode.TERMINATION_RETIREMENT_RESOLVED,
                                           node.id(),
                                           "The retirement of the directive and departure record of node {} ended: {}",
                                           node.id(),
                                           outcome.<Object> fold(cause -> cause,
                                                                 _ -> "it committed, or neither key was left"));
                }
            }
        }
    }

    /// One attempt, on the unit read now, as `firstRead` decides: done when the unit is empty, ended or waiting without a write, and for REMOVE
    /// the transaction built from that same read, refused when the applier refuses it.
    private static Promise<Unit> attempt(KVStore<AetherKey, AetherValue> store,
                                         Function<List<KVCommand<AetherKey>>, Promise<List<Object>>> applier,
                                         NodeId node,
                                         RetirementUnit firstRead,
                                         IncarnationPair reference,
                                         RetirementUnit now) {
        return switch (firstRead.decide(reference, now)) {
            case DONE -> Promise.unitPromise();
            case END -> Readmitted.FACTORY.apply(node).promise();
            case WAIT -> AwaitingDeparture.FACTORY.apply(node).promise();
            case REMOVE -> remove(store, applier, node, now);
        };
    }

    /// The removal of the unit read now. A departed worker's is not submitted here (#3374): C17b is its one remover, with its rows, once the
    /// worker's stop bound has passed. The retry asks again until the unit is empty.
    private static Promise<Unit> remove(KVStore<AetherKey, AetherValue> store,
                                        Function<List<KVCommand<AetherKey>>, Promise<List<Object>>> applier,
                                        NodeId node,
                                        RetirementUnit now) {
        return now.isDepartedWorker()
               ? AwaitingDeparture.FACTORY.apply(node).promise()
               : transactionOn(store, now).async(NoCommittedLeader.FACTORY.apply(node))
                              .flatMap(transaction -> submit(applier, node, transaction));
    }

    /// The transaction for `node` on the unit the store holds now, none when it holds no member or no leader is committed.
    static Option<KVCommand.LeaderTransaction<AetherKey, AetherValue>> transactionFor(KVStore<AetherKey, AetherValue> store,
                                                                                      NodeId node) {
        return transactionOn(store, retirementUnit(store::get, node));
    }

    /// The unit's removals, the record's FIRST: a transaction's notifications follow its mutation order, and a directive removed while the
    /// cluster FSM still mirrors a DEPARTED record is the case its R-4.3.3 fallback collects, which would submit a removal of a record this
    /// transaction already removed. The unit's witnesses guard each member it did not hold.
    private static Option<KVCommand.LeaderTransaction<AetherKey, AetherValue>> transactionOn(KVStore<AetherKey, AetherValue> store,
                                                                                             RetirementUnit unit) {
        return unit.isEmpty()
               ? Option.none()
               : store.getTyped(LeaderKey.INSTANCE, LeaderValue.class)
                      .flatMap(leader -> transaction(unit, leader));
    }

    /// None when the unit has no removal (the guarding form, which holds no removal; not reached by a correct unit): the retirement then fails
    /// as a typed refusal, never as a `NoSuchElementException` out of the first-element read.
    private static Option<KVCommand.LeaderTransaction<AetherKey, AetherValue>> transaction(RetirementUnit unit,
                                                                                           LeaderValue leader) {
        var removals = unit.removals();
        var transactionId = "retire:" + unit.node().id() + ":" + UUID.randomUUID();

        return Option.from(removals.stream().findFirst()).map(first -> new KVCommand.LeaderTransaction<>(first.key(),
                                                                                                         transactionId,
                                                                                                         leader,
                                                                                                         unit.witnesses(),
                                                                                                         removals));
    }

    private static Promise<Unit> submit(Function<List<KVCommand<AetherKey>>, Promise<List<Object>>> applier,
                                        NodeId node,
                                        KVCommand.LeaderTransaction<AetherKey, AetherValue> transaction) {
        return applier.apply(List.of(transaction))
                      .mapError(cause -> attemptFailure(node, cause))
                      .flatMap(results -> accepted(results,
                                                   transaction.transactionId())
                                          ? Promise.unitPromise()
                                          : Refused.FACTORY.apply(node).promise());
    }

    private static Cause attemptFailure(NodeId node, Cause cause) {
        return cause instanceof StaleSubmission
               ? Refused.refused(node, cause)
               : cause;
    }

    private static boolean accepted(List<Object> results, String transactionId) {
        return results.stream()
                      .filter(KVCommand.TransactionResult.class::isInstance)
                      .map(KVCommand.TransactionResult.class::cast)
                      .anyMatch(result -> result.transactionId()
                                                .equals(transactionId) && result.accepted());
    }
}
