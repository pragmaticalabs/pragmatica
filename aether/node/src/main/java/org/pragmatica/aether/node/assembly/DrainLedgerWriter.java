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
import org.pragmatica.aether.slice.kvstore.DrainLedgerTransitions.Floor;
import org.pragmatica.aether.slice.kvstore.DrainLedgerTransitions.Input;
import org.pragmatica.aether.slice.kvstore.DrainLedgerTransitions.Refusal.DuplicateOpenEntry;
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
import org.pragmatica.consensus.drain.TokenCompare;
import org.pragmatica.consensus.net.BootTokens;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Contract;
import org.pragmatica.lang.Functions.Fn1;
import org.pragmatica.lang.Functions.Fn2;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.utils.Causes;

import static org.pragmatica.lang.Option.some;


/// The one writer of the drain ledger (#3413 P11a, G24.1 and G24.4). A step is [DrainLedger#apply] over the ledger READ from the store on
/// each attempt, committed as one leader transaction through the cluster apply seam, whose mutation comes from [DrainLedger#commitMutation]
/// and whose guards are the step's own. A commit refused as WITNESS or EXPECTED lost a race on a key it read: the writer re-reads the ledger
/// and re-runs the whole step, budget included, up to [#MAX_ATTEMPTS] times (a marked guess: it bounds a livelock, and no measurement
/// stands behind the number); any other refusal is deterministic for the same step and fails the request.
///
/// ACCEPT resolves the target's process token from [BootTokens] here and nowhere else (G24.4). The token is non-optional: a target with no
/// recorded token (`0`) is refused as a failed [Promise], and nothing is committed. A step whose precondition does not hold on the ledger
/// (the transition function refused it) fails with that refusal.
///
/// The answer is decided by what the ledger HOLDS (G28 r2 to r4), never by how the transition ended: one predicate, [#holds], is applied
/// to the ledger the request left (the committed one, or the one read when nothing was committed) and succeeds exactly when the ledger now
/// holds the input. ACCEPT holds iff an open entry of the target has a KNOWN_EQUAL token and the same origin (an UNKNOWN comparison does
/// not hold: a replay cannot be told from another process). A withdrawal END holds iff the target has no open entry of the origin that
/// withdraws; a fact END holds iff the target has no open entry. A request the ledger does not hold fails with [Failure.NotHeld], or with
/// [Failure.OpenEntryOfAnotherOrigin] when the target's open entry is another issuer's (G27 r2: the issuer never believes that entry is
/// its own). A replay that holds succeeds without a commit.
///
/// A request succeeds only when the ledger holds its input after its transaction is committed; it is never reported as done while the
/// commit is in flight or refused.
///
/// The [DrainCommandRegistry] is a DERIVED mirror of the committed ledger (G24.2), and this is its only writer: after a request is answered
/// by the ledger (the ledger holds the input), the target's entry in the registry is made to match the ledger's: an open entry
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

        /// The ledger does not hold the input (G28): the request is refused. `input` is the step's kind (`Accept`, `End`), `target` the node
        /// it named.
        record NotHeld(String input, NodeId target, String message) implements Failure {
            static final Fn2<NotHeld, String, NodeId> FACTORY = Causes.forTwoValues("Drain ledger %s for node %s was refused: the ledger does not hold it",
                                                                                    NotHeld::new);
        }

        /// ACCEPT against an open entry of `target` that another issuer owns (G27 r2): an entry has one origin, and the request is refused so
        /// the issuer never believes that entry is its own.
        record OpenEntryOfAnotherOrigin(NodeId target, String message) implements Failure {
            static final Fn1<OpenEntryOfAnotherOrigin, NodeId> FACTORY = Causes.forOneValue("Node %s has an open drain entry of another origin; the request is refused",
                                                                                            OpenEntryOfAnotherOrigin::new);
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

    /// ACCEPT `target` (r5 section 2.1). `budget` and `floor` are read on every attempt: a re-run after a lost race judges the current
    /// voters and the current slice rows.
    public Promise<Unit> accept(NodeId target,
                                Origin origin,
                                AcceptId acceptId,
                                TargetRole role,
                                Supplier<Budget> budget,
                                Supplier<Floor> floor) {
        var token = tokens.tokenOf(target);

        return token == 0L
               ? Failure.NoBootToken.FACTORY.apply(target).promise()
               : attempt(target,
                         () -> Input.Accept.accept(target, token, origin, acceptId, role, budget.get(), floor.get()),
                         1);
    }

    /// END the unstarted entry of `target`; `kind` tells the operator-attention path why.
    public Promise<Unit> end(NodeId target, EndKind kind) {
        return attempt(target, () -> Input.End.end(target, kind), 1);
    }

    private Promise<Unit> attempt(NodeId target, Supplier<Input> input, int number) {
        var expected = ledger.get();
        var step = input.get();

        return DrainLedger.apply(expected, step).fold(refusal -> refused(expected, step, refusal),
                                                      transition -> applied(expected,
                                                                            step,
                                                                            transition,
                                                                            retry(target, input, number)));
    }

    private Supplier<Promise<Unit>> retry(NodeId target, Supplier<Input> input, int number) {
        return () -> rerun(target, input, number);
    }

    private Promise<Unit> rerun(NodeId target, Supplier<Input> input, int number) {
        return number < MAX_ATTEMPTS
               ? attempt(target, input, number + 1)
               : Failure.Contended.FACTORY.apply(target).promise();
    }

    private Promise<Unit> applied(Option<DrainLedger> expected,
                                  Input step,
                                  Transition transition,
                                  Supplier<Promise<Unit>> again) {
        return submit(expected, transition).flatMap(verdict -> settle(verdict,
                                                                      afterOf(expected, transition),
                                                                      step,
                                                                      again));
    }

    private Promise<Unit> settle(Verdict verdict,
                                 Option<DrainLedger> after,
                                 Input step,
                                 Supplier<Promise<Unit>> again) {
        return switch (verdict) {
            case COMMITTED -> answered(after, step, unheld(after, step));
            case CONTENDED -> again.get();
        };
    }

    /// The transition function refused the step: the ledger may still hold its input (a replay), and a refusal that is no duplicate of an
    /// open entry (the budget) passes through unchanged.
    private Promise<Unit> refused(Option<DrainLedger> expected, Input step, Cause refusal) {
        return answered(expected,
                        step,
                        refusal instanceof DuplicateOpenEntry
                        ? unheld(expected, step)
                        : refusal);
    }

    /// The one answer (G28 r2): the request succeeds iff `after` holds `step`, and only then is the mirror written. `notHeld` is the failure
    /// otherwise.
    private Promise<Unit> answered(Option<DrainLedger> after, Input step, Cause notHeld) {
        return holds(after, step)
               ? Promise.unitPromise().onSuccess(_ -> mirror(step.target(), after))
               : notHeld.promise();
    }

    private static Option<DrainLedger> afterOf(Option<DrainLedger> expected, Transition transition) {
        return switch (transition) {
            case Transition.Unchanged _ -> expected;
            case Transition.Next next -> some(next.next());
        };
    }

    private Promise<Verdict> submit(Option<DrainLedger> expected, Transition transition) {
        return switch (transition) {
            case Transition.Unchanged _ -> Promise.success(Verdict.COMMITTED);
            case Transition.Next next -> authority.get().fold(() -> Failure.NotActive.NOT_ACTIVE.<Verdict> promise(),
                                                              leader -> commit(leader, expected, next));
        };
    }

    /// Whether `ledger` holds `input` (G28 r2 to r4). The writer issues only ACCEPT and END; any other input is not a request it answers,
    /// so it never holds (fail closed).
    static boolean holds(Option<DrainLedger> ledger, Input input) {
        return switch (input) {
            case Input.Accept accept -> replayed(ledger, accept);
            case Input.End end -> unended(ledger, end);
            default -> false;
        };
    }

    private static boolean replayed(Option<DrainLedger> ledger, Input.Accept accept) {
        return openEntry(ledger,
                         accept.target()).filter(entry -> replaysAccept(entry, accept))
                        .isPresent();
    }

    private static boolean unended(Option<DrainLedger> ledger, Input.End end) {
        return openEntry(ledger,
                         end.target()).filter(entry -> endsBy(end.kind(),
                                                              entry))
                        .isEmpty();
    }

    private static boolean replaysAccept(OpenDrain entry, Input.Accept accept) {
        return TokenCompare.compare(entry.processToken(), accept.processToken()) == TokenCompare.KNOWN_EQUAL && entry.origin() == accept.origin();
    }

    /// An open entry `kind` concerns: a withdrawal kind only its issuer's origin, a fact kind any entry.
    private static boolean endsBy(EndKind kind, OpenDrain entry) {
        return kind.withdrawnBy()
                   .map(origin -> origin == entry.origin())
                   .or(true);
    }

    private static Cause unheld(Option<DrainLedger> ledger, Input step) {
        return switch (step) {
            case Input.Accept accept when ownedByAnother(ledger, accept) -> Failure.OpenEntryOfAnotherOrigin.FACTORY.apply(accept.target());
            default -> Failure.NotHeld.FACTORY.apply(step.getClass().getSimpleName(),
                                                     step.target());
        };
    }

    private static boolean ownedByAnother(Option<DrainLedger> ledger, Input.Accept accept) {
        return openEntry(ledger,
                         accept.target()).filter(entry -> entry.origin() != accept.origin())
                        .isPresent();
    }

    /// Makes the registry mirror match `answered`, the ledger as the request left it, once the ledger holds the request's input.
    @Contract
    private void mirror(NodeId target, Option<DrainLedger> answered) {
        openEntry(answered, target).onPresent(entry -> registry.requestDrain(target,
                                                                             requesterOf(entry.origin())))
                 .onEmpty(() -> registry.clearEndedLife(target, Long.MAX_VALUE));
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
