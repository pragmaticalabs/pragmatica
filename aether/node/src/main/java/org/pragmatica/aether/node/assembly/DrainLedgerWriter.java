// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.node.assembly;

import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.stream.Collectors;

import org.pragmatica.aether.metrics.DrainCommandRegistry;
import org.pragmatica.aether.slice.kvstore.AetherKey;
import org.pragmatica.aether.slice.kvstore.AetherValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.DrainLedger;
import org.pragmatica.aether.slice.kvstore.DrainLedgerTransitions.Budget;
import org.pragmatica.aether.slice.kvstore.DrainLedgerTransitions.EndKind;
import org.pragmatica.aether.slice.kvstore.DrainLedgerTransitions.Input;
import org.pragmatica.aether.slice.kvstore.DrainLedgerTransitions.TargetRole;
import org.pragmatica.aether.slice.kvstore.DrainLedgerTransitions.Transition;
import org.pragmatica.cluster.state.kvstore.KVCommand;
import org.pragmatica.cluster.state.kvstore.KVCommand.RefusalKind;
import org.pragmatica.cluster.state.kvstore.KVCommand.TransactionResult;
import org.pragmatica.cluster.state.kvstore.LeaderValue;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.drain.AcceptId;
import org.pragmatica.consensus.drain.OpenDrain;
import org.pragmatica.consensus.drain.Origin;
import org.pragmatica.consensus.net.BootTokens;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Contract;
import org.pragmatica.lang.Functions.Fn1;
import org.pragmatica.lang.Functions.Fn2;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.utils.Causes;


/// The one writer of the drain ledger (#3413 P11a, G24.1 and G24.4). A step is [DrainLedger#apply] over the ledger READ from the store on
/// each attempt, committed as one leader transaction through the cluster apply seam, whose mutation comes from [DrainLedger#commitMutation]
/// and whose guards are the step's own. A commit refused as WITNESS or EXPECTED lost a race on a key it read: the writer re-reads the ledger
/// and re-runs the whole step, budget included, up to [#MAX_ATTEMPTS] times (a marked guess: it bounds a livelock, and no measurement
/// stands behind the number); any other refusal is deterministic for the same step and fails the request.
///
/// ACCEPT resolves the target's process token from [BootTokens] here and nowhere else (G24.4). The token is non-optional: a target with no
/// recorded token (`0`) is refused as a failed [Promise], and nothing is committed. A step whose precondition does not hold on the ledger
/// (the transition function refused it) fails with that refusal; a step that changes nothing (`Unchanged`: an ACCEPT against a started
/// head, an END with no entry it may end) fails with [Failure.NotHeld] and commits nothing (G28: the answer "done" claims the ledger now
/// holds the input, and `Unchanged` means it does not; a caller decides what the refusal means).
///
/// A request succeeds only when its transaction is committed; it is never reported as done while the commit is in flight or refused.
///
/// The [DrainCommandRegistry] is a DERIVED mirror of the committed ledger (G24.2), and this is its only writer: after a request is answered
/// by the ledger (committed, or a step that changes nothing), the target's entry in the registry is made to match the ledger's: an open entry
/// is requested there under the requester its origin names, no entry clears every pin of the target. The mirror is written only after the
/// ledger answered, so it never shows a drain the ledger does not hold; a mirror write the process does not survive is re-derived by the
/// next request for the target. Readers of the registry (ping export, alerts, the DEAD-edge clear) move to the ledger in P10b, P10c and
/// P11c; the registry is deleted by the last of them, and the two edge clears below go with it.
public record DrainLedgerWriter(Supplier<Option<DrainLedger>> ledger,
                                Supplier<Option<LeaderValue>> authority,
                                Function<List<KVCommand<AetherKey>>, Promise<List<Object>>> apply,
                                BootTokens tokens,
                                DrainCommandRegistry registry) {
    static final int MAX_ATTEMPTS = 5;

    /// Why a request did not commit. The transition function's own refusals pass through unchanged.
    public sealed interface Failure extends Cause {
        /// ACCEPT for a target with no recorded boot token (G24.4): nothing is committed.
        record NoBootToken(NodeId target, String message) implements Failure {
            static final Fn1<NoBootToken, NodeId> FACTORY = Causes.forOneValue("No boot token is recorded for node %s; its drain is refused",
                                                                               NoBootToken::new);
        }

        /// The committed core authority is not available, so no leader transaction can be formed.
        enum NotActive implements Failure {
            NOT_ACTIVE("No committed core authority; the drain ledger step is not committed");
            private final String message;
            NotActive(String message) {
                this.message = message;
            }
            @Override
            public String message() {
                return message;
            }
        }

        /// The transition function answered `Unchanged` (G28): the ledger does not hold the input, so the request is refused. `input` is the
        /// step's kind (`Accept`, `End`), `target` the node it named.
        record NotHeld(String input, NodeId target, String message) implements Failure {
            static final Fn2<NotHeld, String, NodeId> FACTORY = Causes.forTwoValues("Drain ledger %s for node %s was refused: the ledger does not hold it",
                                                                                    NotHeld::new);
        }

        /// The apply seam refused a transaction for a reason a re-read does not cure.
        record Refused(RefusalKind kind, String message) implements Failure {
            static final Fn1<Refused, RefusalKind> FACTORY = Causes.forOneValue("Drain ledger transaction refused: %s",
                                                                                Refused::new);
        }

        /// Every attempt lost its race: the ledger kept changing under the writer.
        record Contended(NodeId target, String message) implements Failure {
            static final Fn1<Contended, NodeId> FACTORY = Causes.forOneValue("Drain ledger step for node %s lost every compare-and-set attempt",
                                                                             Contended::new);
        }

        /// The apply seam returned no result under the transaction's id.
        record NoResult(String transactionId, String message) implements Failure {
            static final Fn1<NoResult, String> FACTORY = Causes.forOneValue("No result for drain ledger transaction %s",
                                                                            NoResult::new);
        }
    }

    private enum Verdict {
        COMMITTED,
        UNCHANGED,
        CONTENDED
    }

    public static DrainLedgerWriter drainLedgerWriter(Supplier<Option<DrainLedger>> ledger,
                                                      Supplier<Option<LeaderValue>> authority,
                                                      Function<List<KVCommand<AetherKey>>, Promise<List<Object>>> apply,
                                                      BootTokens tokens,
                                                      DrainCommandRegistry registry) {
        return new DrainLedgerWriter(ledger, authority, apply, tokens, registry);
    }

    /// The targets with an open entry in the committed ledger: the drains commanded and not yet ended.
    public Set<NodeId> queuedTargets() {
        return ledger.get()
                     .map(DrainLedger::queue)
                     .or(List.of())
                     .stream()
                     .map(OpenDrain::target)
                     .collect(Collectors.toUnmodifiableSet());
    }

    /// The edge into DEAD ended the life of `node` that reached `incarnation` (G24.3: the DEAD-edge clear stays here until P11c moves it
    /// to an END of the ledger entry): the mirror drops the entry unless it is pinned at a later incarnation.
    @Contract
    public void clearEndedLife(NodeId node, long incarnation) {
        registry.clearEndedLife(node, incarnation);
    }

    /// The edge out of DEAD re-admitted `node` at `incarnation` (G24.3, as [#clearEndedLife]): the mirror drops an entry pinned earlier.
    @Contract
    public void clearPriorLives(NodeId node, long incarnation) {
        registry.clearPriorLives(node, incarnation);
    }

    /// ACCEPT `target` (r5 section 2.1). `budget` is read on every attempt: a re-run after a lost race judges the current voters.
    public Promise<Unit> accept(NodeId target,
                                Origin origin,
                                AcceptId acceptId,
                                TargetRole role,
                                Supplier<Budget> budget) {
        var token = tokens.tokenOf(target);

        return token == 0L
               ? Failure.NoBootToken.FACTORY.apply(target).promise()
               : attempt(target,
                         () -> Input.Accept.accept(target, token, origin, acceptId, role, budget.get()),
                         1);
    }

    /// END the unstarted entry of `target`; `kind` tells the operator-attention path why.
    public Promise<Unit> end(NodeId target, EndKind kind) {
        return attempt(target, () -> Input.End.end(target, kind), 1);
    }

    private Promise<Unit> attempt(NodeId target, Supplier<Input> input, int number) {
        var expected = ledger.get();
        var step = input.get();

        return DrainLedger.apply(expected, step)
                          .async()
                          .flatMap(transition -> submit(target, expected, transition))
                          .flatMap(verdict -> settle(verdict, target, step, input, number));
    }

    private Promise<Unit> settle(Verdict verdict, NodeId target, Input step, Supplier<Input> input, int number) {
        return switch (verdict) {
            case COMMITTED -> Promise.unitPromise();
            case UNCHANGED -> Failure.NotHeld.FACTORY.apply(step.getClass().getSimpleName(),
                                                            target).promise();
            case CONTENDED -> number < MAX_ATTEMPTS
                              ? attempt(target, input, number + 1)
                              : Failure.Contended.FACTORY.apply(target).promise();
        };
    }

    private Promise<Verdict> submit(NodeId target, Option<DrainLedger> expected, Transition transition) {
        return switch (transition) {
            case Transition.Unchanged _ -> mirrored(target, expected, Promise.success(Verdict.UNCHANGED));
            case Transition.Next next -> authority.get().fold(() -> Failure.NotActive.NOT_ACTIVE.<Verdict> promise(),
                                                              leader -> mirrored(target,
                                                                                 Option.some(next.next()),
                                                                                 commit(leader, expected, next)));
        };
    }

    /// Makes the registry mirror match `answered`, the ledger as the request left it, once `verdict` says the ledger answered.
    private Promise<Verdict> mirrored(NodeId target, Option<DrainLedger> answered, Promise<Verdict> verdict) {
        return verdict.onSuccess(answer -> mirrorIfAnswered(answer, target, answered));
    }

    @Contract
    private void mirrorIfAnswered(Verdict verdict, NodeId target, Option<DrainLedger> answered) {
        if (verdict != Verdict.CONTENDED) {
            openEntry(answered, target).onPresent(entry -> registry.requestDrain(target,
                                                                                 requesterOf(entry.origin())))
                     .onEmpty(() -> registry.clearEndedLife(target, Long.MAX_VALUE));
        }
    }

    private static Option<OpenDrain> openEntry(Option<DrainLedger> ledger, NodeId target) {
        return ledger.flatMap(l -> Option.from(l.queue()
                                                .stream()
                                                .filter(entry -> entry.target()
                                                                      .equals(target))
                                                .findFirst()));
    }

    private static DrainCommandRegistry.Requester requesterOf(Origin origin) {
        return origin == Origin.MANAGER
               ? DrainCommandRegistry.Requester.MANAGER
               : DrainCommandRegistry.Requester.OPERATOR;
    }

    private Promise<Verdict> commit(LeaderValue leader, Option<DrainLedger> expected, Transition.Next next) {
        var mutation = DrainLedger.commitMutation(expected, next.next());
        var id = UUID.randomUUID().toString();
        var command = new KVCommand.LeaderTransaction<AetherKey, AetherValue>(mutation.key(),
                                                                              id,
                                                                              leader,
                                                                              next.guards(),
                                                                              List.of(mutation));

        return apply.apply(List.of(command))
                    .flatMap(results -> verdictOf(id, results));
    }

    private static Promise<Verdict> verdictOf(String id, List<Object> results) {
        return Option.from(results.stream()
                                  .filter(TransactionResult.class::isInstance)
                                  .map(TransactionResult.class::cast)
                                  .filter(result -> result.transactionId()
                                                          .equals(id))
                                  .findFirst()).fold(() -> Failure.NoResult.FACTORY.apply(id).<Verdict> promise(),
                                                     DrainLedgerWriter::verdictOf);
    }

    private static Promise<Verdict> verdictOf(TransactionResult result) {
        return result.refusal()
                     .fold(() -> Promise.success(Verdict.COMMITTED),
                           refusal -> refusedVerdict(refusal.kind()));
    }

    private static Promise<Verdict> refusedVerdict(RefusalKind kind) {
        return isTransient(kind)
               ? Promise.success(Verdict.CONTENDED)
               : Failure.Refused.FACTORY.apply(kind).<Verdict> promise();
    }

    /// WITNESS and EXPECTED name a key the transaction read that changed since: a re-read may pass. The other kinds are deterministic for the
    /// same step (LEADER is the authority's own change: the next request reads the new one).
    private static boolean isTransient(RefusalKind kind) {
        return kind == RefusalKind.WITNESS || kind == RefusalKind.EXPECTED;
    }
}
