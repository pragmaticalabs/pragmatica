// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.slice.kvstore;

import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.pragmatica.aether.slice.kvstore.AetherValue.DrainLedger;
import org.pragmatica.cluster.state.kvstore.KVCommand.ReadWitness;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.drain.AcceptId;
import org.pragmatica.consensus.drain.DrainEnd;
import org.pragmatica.consensus.drain.EndCause;
import org.pragmatica.consensus.drain.OpenDrain;
import org.pragmatica.consensus.drain.Origin;
import org.pragmatica.consensus.drain.ReportedInstance;
import org.pragmatica.consensus.drain.TokenCompare;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Functions.Fn1;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.utils.Causes;

import static java.util.function.Predicate.not;
import static org.pragmatica.lang.Option.none;
import static org.pragmatica.lang.Option.some;
import static org.pragmatica.lang.Result.success;


/// #3413 P5b, r3 Enforcer 3: the legality of a drain-ledger step is ONE pure function, [#apply]. It reads only its arguments: no clock, no
/// `KVStore`, no `BootTokens` (E2a's values and E4's token arrive in the input). Parts of the input table (r5 section 2.1) are implemented
/// here as they land: ACCEPT, E1 SETTLED, E5 ATTESTED and END.
///
/// A started core entry leaves the queue only through E1, E4 or E5; ACCEPT and END never dequeue one.
public interface DrainLedgerTransitions {
    /// What a step does to the ledger: nothing (a refused precondition the writer need not commit), or the next ledger with the reads that
    /// must still hold when it commits.
    sealed interface Transition {
        /// The input changes nothing: its precondition does not hold on `expected`.
        record Unchanged() implements Transition {
            public static Unchanged unchanged() {
                return new Unchanged();
            }
        }

        /// The ledger after the step, and the committed records the step was decided on.
        record Next(DrainLedger next, List<ReadWitness<AetherKey>> guards) implements Transition {
            public Next {
                guards = List.copyOf(guards);
            }

            public static Next next(DrainLedger next, List<ReadWitness<AetherKey>> guards) {
                return new Next(next, guards);
            }
        }
    }

    /// Whether the ACCEPT target is a core node (the Budget applies) or a worker (it does not, NLR:897-898).
    enum TargetRole {
        CORE,
        WORKER
    }

    /// The leader's reads at submit time: the installed voters and the members the FSM counts. A value captured at read, not a committed key.
    record Budget(Set<NodeId> voters, Set<NodeId> counted) {
        public Budget {
            voters = Set.copyOf(voters);
            counted = Set.copyOf(counted);
        }

        public static Budget budget(Set<NodeId> voters, Set<NodeId> counted) {
            return new Budget(voters, counted);
        }

        /// `|(counted ∩ voters) − targets(queue) − {target}| ≥ |voters|/2 + 1` (r3 Budget): draining `target` still leaves a voter majority
        /// that is counted and not already being drained.
        public boolean holds(Set<NodeId> queuedTargets, NodeId target) {
            return counted.stream()
                          .filter(voters::contains)
                          .filter(not(queuedTargets::contains))
                          .filter(not(target::equals))
                          .count() >= voters.size() / 2 + 1;
        }
    }

    /// Why an END ends an unstarted entry. The end is recorded as CANCELLED whatever the kind; the kind tells the writer whether to raise
    /// the operator-attention `DRAIN_DROPPED`.
    enum EndKind {
        CLEARED,
        REPLACEMENT_ENDED,
        DEPARTED,
        DEAD,
        IDENTITY_REMOVED,
        INCARNATION_CHANGED
    }

    /// The inputs of [#apply] implemented in this part (r5 section 2.1).
    sealed interface Input {
        NodeId target();

        record Accept(NodeId target,
                      long processToken,
                      Origin origin,
                      AcceptId acceptId,
                      TargetRole role,
                      Budget budget) implements Input {
            public static Accept accept(NodeId target,
                                        long processToken,
                                        Origin origin,
                                        AcceptId acceptId,
                                        TargetRole role,
                                        Budget budget) {
                return new Accept(target, processToken, origin, acceptId, role, budget);
            }
        }

        /// E1: the target's own pong reports SETTLED.
        record Settled(NodeId target, long incarnation) implements Input {
            public static Settled settled(NodeId target, long incarnation) {
                return new Settled(target, incarnation);
            }
        }

        /// E5: an operator attests that the process is gone.
        record Attested(NodeId target) implements Input {
            public static Attested attested(NodeId target) {
                return new Attested(target);
            }
        }

        /// Every other end of an unstarted entry.
        record End(NodeId target, EndKind kind) implements Input {
            public static End end(NodeId target, EndKind kind) {
                return new End(target, kind);
            }
        }

        /// AUTHORIZE: the leader's pong ingest saw the head's own process report `incarnation` (the pong's raw value) in a lifecycle state
        /// whose `isDraining()` is `draining`, naming `reported` (empty when the pong reports no instance).
        record Authorize(NodeId target, long incarnation, boolean draining, Option<ReportedInstance> reported) implements Input {
            public static Authorize authorize(NodeId target,
                                              long incarnation,
                                              boolean draining,
                                              Option<ReportedInstance> reported) {
                return new Authorize(target, incarnation, draining, reported);
            }
        }

        /// E2a: the leader's own `BootTokens` retired `target`'s token; `recorded` is the token it recorded (0 once forgotten). Apply does not
        /// read it: an unstarted entry ends on any end fact (r2, L2).
        record TokenRetired(NodeId target, long recorded) implements Input {
            public static TokenRetired tokenRetired(NodeId target, long recorded) {
                return new TokenRetired(target, recorded);
            }
        }

        /// E2b: a committed admission named another known process `token` for `target`.
        record NewProcess(NodeId target, long token) implements Input {
            public static NewProcess newProcess(NodeId target, long token) {
                return new NewProcess(target, token);
            }
        }

        /// E3: the identity of `target` was removed (C17b); only a started worker ends by it.
        record IdentityRemoved(NodeId target, TargetRole role) implements Input {
            public static IdentityRemoved identityRemoved(NodeId target, TargetRole role) {
                return new IdentityRemoved(target, role);
            }
        }

        /// E4: the instance `reported` of started `target`, whose process token is `token`, is gone. Both are the entry's own values, read
        /// by the one reader and carried here, so apply reads no key.
        record Terminated(NodeId target, long token, ReportedInstance reported) implements Input {
            public static Terminated terminated(NodeId target, long token, ReportedInstance reported) {
                return new Terminated(target, token, reported);
            }
        }
    }

    /// An ACCEPT the ledger refuses: the writer re-reads the ledger and decides again.
    sealed interface Refusal extends Cause {
        /// `target` already has an open entry whose token is the same or unknown.
        record DuplicateOpenEntry(NodeId target, String message) implements Refusal {
            static final Fn1<DuplicateOpenEntry, NodeId> FACTORY = Causes.forOneValue("Node %s already has an open drain entry",
                                                                                      DuplicateOpenEntry::new);
        }

        /// Accepting a drain of core node `target` would leave fewer counted voters than a majority.
        record BudgetNotHeld(NodeId target, String message) implements Refusal {
            static final Fn1<BudgetNotHeld, NodeId> FACTORY = Causes.forOneValue("Draining core node %s would leave less than a voter majority",
                                                                                 BudgetNotHeld::new);
        }
    }

    /// The one transition function of the ledger. Reads only its arguments and builds a ledger only by removing entries, appending an
    /// unstarted one and replacing an end, so INV-L2 holds for every result. `expected` absent is the empty ledger.
    static Result<Transition> apply(Option<DrainLedger> expected, Input input) {
        return switch (input) {
            case Input.Accept accept -> acceptEntry(ledgerOf(expected), accept);
            case Input.Settled settled -> success(settle(ledgerOf(expected), settled));
            case Input.Attested attested -> success(attest(ledgerOf(expected), attested));
            case Input.End end -> success(endUnstarted(ledgerOf(expected), end));
            case Input.Authorize _, Input.TokenRetired _, Input.NewProcess _, Input.IdentityRemoved _, Input.Terminated _ -> success(stay());
        };
    }

    private static DrainLedger ledgerOf(Option<DrainLedger> expected) {
        return expected.or(DrainLedgerTransitions::emptyLedger);
    }

    private static DrainLedger emptyLedger() {
        return DrainLedger.drainLedger(List.of(), List.of());
    }

    private static Transition stay() {
        return Transition.Unchanged.unchanged();
    }

    private static boolean isFor(NodeId target, OpenDrain entry) {
        return entry.target()
                    .equals(target);
    }

    private static boolean isOther(NodeId target, OpenDrain entry) {
        return ! isFor(target, entry);
    }

    private static boolean isUnstarted(OpenDrain entry) {
        return ! entry.started();
    }

    private static boolean endsOther(NodeId target, DrainEnd end) {
        return ! end.target()
                    .equals(target);
    }

    private static Option<OpenDrain> entryOf(DrainLedger ledger, NodeId target) {
        return Option.from(ledger.queue().stream().filter(entry -> isFor(target, entry)).findFirst());
    }

    private static List<OpenDrain> queueWithout(DrainLedger ledger, NodeId target) {
        return ledger.queue()
                     .stream()
                     .filter(entry -> isOther(target, entry))
                     .toList();
    }

    /// A target is named at most once in `ends` (INV-L2): the new end of `end.target()` replaces an earlier one.
    private static List<DrainEnd> endsWith(DrainLedger ledger, DrainEnd end) {
        return Stream.concat(ledger.ends().stream().filter(earlier -> endsOther(end.target(),
                                                                                earlier)),
                             Stream.of(end))
                     .toList();
    }

    private static DrainEnd endOf(OpenDrain entry, EndCause cause, boolean authorized) {
        return DrainEnd.drainEnd(entry.target(), entry.acceptId(), entry.processToken(), cause, authorized);
    }

    private static Transition dequeue(DrainLedger ledger, DrainEnd end) {
        return Transition.Next.next(DrainLedger.drainLedger(queueWithout(ledger, end.target()), endsWith(ledger, end)),
                                    List.of());
    }

    private static Transition completed(DrainLedger ledger, OpenDrain entry) {
        return dequeue(ledger, endOf(entry, EndCause.COMPLETED, entry.started()));
    }

    private static Transition attested(DrainLedger ledger, OpenDrain entry) {
        return dequeue(ledger, endOf(entry, EndCause.ATTESTED, entry.started()));
    }

    private static Transition cancelled(DrainLedger ledger, OpenDrain entry) {
        return dequeue(ledger, endOf(entry, EndCause.CANCELLED, false));
    }

    private static boolean sameProcess(OpenDrain entry, long incarnation) {
        return TokenCompare.compare(entry.processToken(), incarnation) != TokenCompare.KNOWN_DIFFERENT;
    }

    /// E1: at any position, `COMPLETED` marked with whether the entry was started; a KNOWN_DIFFERENT incarnation is another process's report.
    private static Transition settle(DrainLedger ledger, Input.Settled settled) {
        return settleable(ledger, settled).fold(DrainLedgerTransitions::stay, entry -> completed(ledger, entry));
    }

    private static Option<OpenDrain> settleable(DrainLedger ledger, Input.Settled settled) {
        return entryOf(ledger, settled.target()).filter(entry -> sameProcess(entry, settled.incarnation()));
    }

    /// E5: at any position, `ATTESTED` marked with whether the entry was started.
    private static Transition attest(DrainLedger ledger, Input.Attested attested) {
        return entryOf(ledger, attested.target()).fold(DrainLedgerTransitions::stay, entry -> attested(ledger, entry));
    }

    /// END: only an unstarted entry; a started one leaves only through E1, E4 or E5.
    private static Transition endUnstarted(DrainLedger ledger, Input.End end) {
        return unstartedEntryOf(ledger, end.target()).fold(DrainLedgerTransitions::stay,
                                                           entry -> cancelled(ledger, entry));
    }

    private static Option<OpenDrain> unstartedEntryOf(DrainLedger ledger, NodeId target) {
        return entryOf(ledger, target).filter(DrainLedgerTransitions::isUnstarted);
    }

    private static Result<Transition> acceptEntry(DrainLedger ledger, Input.Accept accept) {
        return entryOf(ledger, accept.target()).fold(() -> admit(ledger, accept, none()),
                                                     existing -> againstExisting(ledger, accept, existing));
    }

    /// The fence over `queue`: a same or UNKNOWN token is a duplicate; a KNOWN_DIFFERENT token supersedes an unstarted entry and leaves a
    /// started one to the E-rows.
    private static Result<Transition> againstExisting(DrainLedger ledger, Input.Accept accept, OpenDrain existing) {
        return switch (TokenCompare.compare(existing.processToken(), accept.processToken())) {
            case KNOWN_EQUAL, UNKNOWN -> Refusal.DuplicateOpenEntry.FACTORY.apply(accept.target()).result();
            case KNOWN_DIFFERENT -> existing.started()
                                    ? success(stay())
                                    : admit(ledger, accept, some(existing));
        };
    }

    private static Result<Transition> admit(DrainLedger ledger, Input.Accept accept, Option<OpenDrain> superseded) {
        return budgetHolds(ledger, accept)
               ? success(appended(ledger, accept, superseded))
               : Refusal.BudgetNotHeld.FACTORY.apply(accept.target()).result();
    }

    private static boolean budgetHolds(DrainLedger ledger, Input.Accept accept) {
        return accept.role() == TargetRole.WORKER || accept.budget()
                                                           .holds(queuedTargets(ledger),
                                                                  accept.target());
    }

    private static Set<NodeId> queuedTargets(DrainLedger ledger) {
        return ledger.queue()
                     .stream()
                     .map(OpenDrain::target)
                     .collect(Collectors.toSet());
    }

    private static OpenDrain unstartedEntry(Input.Accept accept) {
        return OpenDrain.openDrain(accept.target(),
                                   accept.acceptId(),
                                   accept.processToken(),
                                   accept.origin(),
                                   false,
                                   none());
    }

    private static Transition appended(DrainLedger ledger, Input.Accept accept, Option<OpenDrain> superseded) {
        var queue = Stream.concat(queueWithout(ledger,
                                               accept.target()).stream(),
                                  Stream.of(unstartedEntry(accept)))
                          .toList();

        return Transition.Next.next(DrainLedger.drainLedger(queue, endsAfterSupersede(ledger, superseded)), List.of());
    }

    private static List<DrainEnd> endsAfterSupersede(DrainLedger ledger, Option<OpenDrain> superseded) {
        return superseded.fold(ledger::ends, old -> endsWith(ledger, endOf(old, EndCause.SUPERSEDED, false)));
    }
}
