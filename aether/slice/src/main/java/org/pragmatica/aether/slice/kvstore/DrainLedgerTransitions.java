// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.slice.kvstore;

import java.util.Comparator;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.pragmatica.aether.artifact.Artifact;
import org.pragmatica.aether.slice.kvstore.AetherValue.DrainLedger;
import org.pragmatica.cluster.state.kvstore.KVCommand.ReadWitness;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.drain.AcceptId;
import org.pragmatica.consensus.drain.DeadLife;
import org.pragmatica.consensus.drain.DrainEnd;
import org.pragmatica.consensus.drain.EndCause;
import org.pragmatica.consensus.drain.EndedAttempt;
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
/// here: ACCEPT, AUTHORIZE, E1 SETTLED, E2a TOKEN_RETIRED, E2b NEW_PROCESS, E3 IDENTITY_REMOVED, E4 TERMINATED, E5 ATTESTED and END.
///
/// A started core entry leaves the queue only through E1, E4 or E5; no other input dequeues one (E3 ends a started worker, the one stated
/// exception). AUTHORIZE is the only step that starts an entry, and it starts one only with a known (non-zero) process token.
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

    /// The leader's slice reads at submit time (#1720's floor, moved into the ledger's one admission by #3413 P11a B5): the members the FSM
    /// counts and, per hosted slice, its `minAvailable` with the nodes that hold a live and an ACTIVE instance of it. A value captured at read,
    /// not a committed key. [#none] answers every slice as held: a forced request, or a target that has already left the membership.
    record Floor(Set<NodeId> counted, List<Hosting> hostings) {
        public Floor {
            counted = Set.copyOf(counted);
            hostings = List.copyOf(hostings);
        }

        public static Floor floor(Set<NodeId> counted, List<Hosting> hostings) {
            return new Floor(counted, hostings);
        }

        public static Floor none() {
            return floor(Set.of(), List.of());
        }

        /// Every slice `target` hosts that draining it would leave below its `minAvailable`, sorted by artifact, with
        /// `remaining = counted - targets(queue) - {target}`: a drain already in the ledger is not capacity (the automatic drain's rule).
        public List<Breach> breaches(Set<NodeId> queuedTargets, NodeId target) {
            return breachesAmong(counted.stream()
                                        .filter(not(queuedTargets::contains))
                                        .filter(not(target::equals))
                                        .collect(Collectors.toSet()),
                                 target);
        }

        /// The same test over an explicit `remaining` set: only ACTIVE instances on `remaining` count, so an instance still loading is not
        /// availability.
        public List<Breach> breachesAmong(Set<NodeId> remaining, NodeId target) {
            return hostings.stream()
                           .filter(hosting -> hosting.hosts()
                                                     .contains(target))
                           .sorted(Comparator.comparing(hosting -> hosting.artifact()
                                                                          .asString()))
                           .flatMap(hosting -> hosting.breachIn(remaining)
                                                      .stream())
                           .toList();
        }
    }

    /// One slice as the floor reads it: `hosts` hold a live placement of `artifact`, `active` the ACTIVE ones among them.
    record Hosting(Artifact artifact, int minAvailable, Set<NodeId> hosts, Set<NodeId> active) {
        public Hosting {
            hosts = Set.copyOf(hosts);
            active = Set.copyOf(active);
        }

        public static Hosting hosting(Artifact artifact, int minAvailable, Set<NodeId> hosts, Set<NodeId> active) {
            return new Hosting(artifact, minAvailable, hosts, active);
        }

        Option<Breach> breachIn(Set<NodeId> remaining) {
            return remainingActive(remaining) >= minAvailable
                   ? none()
                   : some(Breach.breach(artifact, remainingActive(remaining), minAvailable));
        }

        private long remainingActive(Set<NodeId> remaining) {
            return active.stream()
                         .filter(remaining::contains)
                         .count();
        }
    }

    /// `artifact` would be left with `remainingActive` ACTIVE instances, below its `minAvailable`.
    record Breach(Artifact artifact, long remainingActive, int minAvailable) {
        public static Breach breach(Artifact artifact, long remainingActive, int minAvailable) {
            return new Breach(artifact, remainingActive, minAvailable);
        }

        public String describe() {
            return artifact.asString()
                 + " with " + remainingActive
                 + " ACTIVE instance(s), below its minAvailable " + minAvailable;
        }
    }

    /// Why an END ends an unstarted entry. The end is recorded as CANCELLED whatever the kind; the kind tells the writer whether to raise
    /// the operator-attention `DRAIN_DROPPED`.
    ///
    /// A fact kind (DEPARTED, DEAD, IDENTITY_REMOVED, INCARNATION_CHANGED) is a fact about the node and ends an unstarted entry of any origin.
    /// A withdrawal kind is an issuer taking back its own request, so [#withdrawnBy] names that issuer and the END ends only an entry of that
    /// origin (G27: the manager's clear never ends an operator's drain of the same node, #2315). REPLACEMENT_ENDED is a fact kind until the
    /// REPLACEMENT caller exists (B5); `EndKindNoCallerScanTest` goes red when one is added, and B5 then classifies it.
    enum EndKind {
        CLEARED,
        REPLACEMENT_ENDED,
        DEPARTED,
        DEAD,
        IDENTITY_REMOVED,
        INCARNATION_CHANGED;
        /// The only origin whose entry this kind may end; empty for a fact kind. No default: a new kind must be classified to compile.
        public Option<Origin> withdrawnBy() {
            return switch (this) {
                case CLEARED -> some(Origin.MANAGER);
                case REPLACEMENT_ENDED, DEPARTED, DEAD, IDENTITY_REMOVED, INCARNATION_CHANGED -> none();
            };
        }
    }

    /// How the settled target's departure push ended, as the ledger needs it. Mirrors `DepartureOutcome` (aether-deployment, which this
    /// module cannot see): whoever feeds E1 maps `COMPLETED` to [#ALL_ACKED] and `COMPLETED_WITH_DATA_AT_RISK` to [#DATA_AT_RISK].
    enum SettleOutcome {
        /// No sole-copy page was left unacknowledged: the end is `COMPLETED`.
        ALL_ACKED,
        /// Not every sole-copy page was acknowledged (or the push failed): the end is `COMPLETED_WITH_DATA_AT_RISK`.
        DATA_AT_RISK;
        /// The end cause this outcome is recorded as. No default: a new outcome must be classified to compile.
        public EndCause cause() {
            return switch (this) {
                case ALL_ACKED -> EndCause.COMPLETED;
                case DATA_AT_RISK -> EndCause.COMPLETED_WITH_DATA_AT_RISK;
            };
        }
    }

    /// The inputs of [#apply] (r5 section 2.1).
    sealed interface Input {
        NodeId target();

        /// ACCEPT of a drain of `target`. `incarnation` is the life of `target` the request is for (G41.1): the membership view's incarnation at
        /// admission, the one the registry pins a drain with; the entry it opens carries it. 0 is unknown.
        record Accept(NodeId target,
                      long processToken,
                      Origin origin,
                      AcceptId acceptId,
                      TargetRole role,
                      Budget budget,
                      Floor floor,
                      long incarnation) implements Input {
            public static Accept accept(NodeId target,
                                        long processToken,
                                        Origin origin,
                                        AcceptId acceptId,
                                        TargetRole role,
                                        Budget budget,
                                        Floor floor,
                                        long incarnation) {
                return new Accept(target, processToken, origin, acceptId, role, budget, floor, incarnation);
            }
        }

        /// E1: the target's own pong reports SETTLED. `outcome` is required, so a producer cannot settle without saying whether every
        /// sole-copy page was acked (#3980 D2): [SettleOutcome#DATA_AT_RISK] is recorded as an end `plannedGone` does not read.
        record Settled(NodeId target, long incarnation, SettleOutcome outcome) implements Input {
            public static Settled settled(NodeId target, long incarnation, SettleOutcome outcome) {
                return new Settled(target, incarnation, outcome);
            }
        }

        /// E5: an operator attests that the process is gone. The statement is about ONE entry: `attempt` and `processToken` are the AcceptId and the
        /// process token of the entry the manager checked at commit time, and the transition ends only an entry that [#names] (P14c: an entry replaced
        /// between that check and the apply is another statement and is refused).
        record Attested(NodeId target, AcceptId attempt, long processToken) implements Input {
            public static Attested attested(NodeId target, AcceptId attempt, long processToken) {
                return new Attested(target, attempt, processToken);
            }

            /// Whether `entry` is the one this statement was made about: the same attempt and the same process.
            public boolean names(OpenDrain entry) {
                return entry.acceptId()
                            .equals(attempt) && entry.processToken() == processToken;
            }
        }

        /// Every other end of an unstarted entry. A withdrawal kind ends an entry only when `attempt` names the attempt that opened it
        /// (G35 E1: an end is scoped to its own attempt); a fact kind names none. `life` is the life of the target that attempt's ACCEPT named (G44.1a:
        /// captured when the attempt was accepted, carried here, never read at END time); it is the life of the marker an END that finds no entry
        /// records, and 0 (unknown) when no attempt is named.
        record End(NodeId target, EndKind kind, Option<AcceptId> attempt, long life) implements Input {
            public static End end(NodeId target, EndKind kind) {
                return new End(target, kind, none(), 0L);
            }

            public static End end(NodeId target, EndKind kind, AcceptId attempt, long life) {
                return new End(target, kind, some(attempt), life);
            }

            /// Whether this end concerns `entry`: a fact kind any entry, a withdrawal kind only the entry of its issuer's origin that the
            /// named attempt opened. The one predicate the transition and the writer's hold check share.
            public boolean concerns(OpenDrain entry) {
                return kind.withdrawnBy()
                           .map(origin -> origin == entry.origin() && opened(entry))
                           .or(true);
            }

            private boolean opened(OpenDrain entry) {
                return attempt.map(entry.acceptId()::equals)
                              .or(false);
            }
        }

        /// G41.1 E6: a terminal fact of the life `incarnation` of `target` (its DEAD edge; DEPARTED and IDENTITY_REMOVED when their edges exist). It
        /// records the dead life in the ledger (G44), whether or not an entry is open, so that no later ACCEPT for that life or an earlier one opens an entry
        /// for the dead target, and ends the target's entry of that life or an earlier one, whatever its origin and started state, as TERMINATED (the instance
        /// is gone). The recorded life only grows and no end replaces it. An entry of a later life is not this fact's and stays. A later life is never
        /// blocked by this fact, so nothing lifts it.
        record Gone(NodeId target, long incarnation) implements Input {
            public static Gone gone(NodeId target, long incarnation) {
                return new Gone(target, incarnation);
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
        /// An E5 statement about an entry of `target` that is no longer the open one (P14c, v3898 F3): the entry it names ended and another opened (another
        /// attempt or another process). Nothing is ended, so the statement is never answered as success.
        record EntryReplaced(NodeId target, String message) implements Refusal {
            static final Fn1<EntryReplaced, NodeId> FACTORY = Causes.forOneValue("Node %s: the drain entry the statement named is no longer the open one",
                                                                                 EntryReplaced::new);
        }

        /// `target` already has an open entry the request may not take: another attempt's (an unequal AcceptId), or one whose token is unknown, or a
        /// started entry of another process. A replay (an equal AcceptId, a known equal token) is not refused.
        record DuplicateOpenEntry(NodeId target, String message) implements Refusal {
            static final Fn1<DuplicateOpenEntry, NodeId> FACTORY = Causes.forOneValue("Node %s already has an open drain entry",
                                                                                      DuplicateOpenEntry::new);
        }

        /// The ledger already records an ended attempt of `target` that names the request's AcceptId (G39.2a, G40, G44): that attempt was ended, so a late ACCEPT
        /// of it (a final ApplyTimeout answered before it committed) must not open an entry no attempt can end.
        record AttemptEnded(NodeId target, String message) implements Refusal {
            static final Fn1<AttemptEnded, NodeId> FACTORY = Causes.forOneValue("Node %s: the drain attempt was already ended",
                                                                                AttemptEnded::new);
        }

        /// The ledger records a dead life of `target` (G41, G44: its DEAD edge, with or without an open entry) at or above the request's
        /// ([Input.Accept#incarnation]): no entry opens for a life that is gone, which no one could end. A request for a later life is judged as if
        /// no terminal fact existed (G41.1).
        record TargetGone(NodeId target, String message) implements Refusal {
            static final Fn1<TargetGone, NodeId> FACTORY = Causes.forOneValue("Node %s is gone: its drain entry ended at its terminal fact; the request is refused",
                                                                              TargetGone::new);
        }

        /// Accepting a drain of core node `target` would leave fewer counted voters than a majority.
        record BudgetNotHeld(NodeId target, String message) implements Refusal {
            /// The route answers this as a 409 whose problem `type` is derived from this record's name and its root's; `aether cluster
            /// destroy` knows the refusal by that type (`DisruptionBudgetRefusal#PROBLEM_TYPE`), so a rename changes the contract.
            static final Fn1<BudgetNotHeld, NodeId> FACTORY = target -> new BudgetNotHeld(target,
                                                                                          "Disruption budget exceeded: draining " + target.id()
                                                                                         + " would leave less than a voter majority of cores (role=core; worker drains bypass this guard)");
        }

        /// Accepting a drain of `target` together with the ledger's open entries would take a slice it hosts below its floor.
        record FloorNotHeld(NodeId target, List<Breach> breaches, String message) implements Refusal {
            public FloorNotHeld {
                breaches = List.copyOf(breaches);
            }

            public static FloorNotHeld floorNotHeld(NodeId target, List<Breach> breaches) {
                return new FloorNotHeld(target,
                                        breaches,
                                        "Draining node " + target.id()
                                       + " would breach the slice floor: " + breaches.stream()
                                                                                     .map(Breach::describe)
                                                                                     .collect(Collectors.joining("; ")));
            }
        }
    }

    /// The one transition function of the ledger. Reads only its arguments and builds a ledger only by removing entries, appending an
    /// unstarted one, replacing an end, adding an ended attempt, dropping the ended attempts a raised dead life subsumes, and raising a dead life (G44, G44.1), so INV-L2 holds for every result. `expected` absent is the empty ledger.
    static Result<Transition> apply(Option<DrainLedger> expected, Input input) {
        return switch (input) {
            case Input.Accept accept -> acceptEntry(ledgerOf(expected), accept);
            case Input.Settled settled -> success(settle(ledgerOf(expected), settled));
            case Input.Attested attested -> attest(ledgerOf(expected), attested);
            case Input.End end -> success(endUnstarted(ledgerOf(expected), end));
            case Input.Gone gone -> success(terminalFact(ledgerOf(expected), gone));
            case Input.Authorize authorize -> success(authorizeHead(ledgerOf(expected), authorize));
            case Input.TokenRetired retired -> success(retire(ledgerOf(expected), retired));
            case Input.NewProcess newProcess -> success(replaceProcess(ledgerOf(expected), newProcess));
            case Input.IdentityRemoved removed -> success(removeIdentity(ledgerOf(expected), removed));
            case Input.Terminated terminated -> success(terminate(ledgerOf(expected), terminated));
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
        return endAt(entry, cause, authorized, entry.incarnation());
    }

    /// The end of `entry` that names the life `incarnation` (the entry's own for every end but a terminal fact, which may name a later one).
    private static DrainEnd endAt(OpenDrain entry, EndCause cause, boolean authorized, long incarnation) {
        return DrainEnd.drainEnd(entry.target(), entry.acceptId(), entry.processToken(), cause, authorized, incarnation);
    }

    private static Transition dequeue(DrainLedger ledger, DrainEnd end) {
        return Transition.Next.next(DrainLedger.drainLedger(queueWithout(ledger, end.target()),
                                                            endsWith(ledger, end),
                                                            ledger.endedAttempts(),
                                                            ledger.deadLives()),
                                    List.of());
    }

    private static Transition completed(DrainLedger ledger, OpenDrain entry, SettleOutcome outcome) {
        return dequeue(ledger,
                       endOf(entry, outcome.cause(), entry.started()));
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

    /// E1: at any position, `COMPLETED` (or `COMPLETED_WITH_DATA_AT_RISK` for an at-risk outcome) marked with whether the entry was started;
    /// a KNOWN_DIFFERENT incarnation is another process's report.
    private static Transition settle(DrainLedger ledger, Input.Settled settled) {
        return settleable(ledger, settled).fold(DrainLedgerTransitions::stay,
                                                entry -> completed(ledger, entry, settled.outcome()));
    }

    private static Option<OpenDrain> settleable(DrainLedger ledger, Input.Settled settled) {
        return entryOf(ledger, settled.target()).filter(entry -> sameProcess(entry, settled.incarnation()));
    }

    /// E5: at any position, `ATTESTED` marked with whether the entry was started, and only the entry the statement names (P14c): another entry of the
    /// target is refused, never ended.
    private static Result<Transition> attest(DrainLedger ledger, Input.Attested attested) {
        return entryOf(ledger, attested.target()).fold(() -> success(stay()),
                                                       entry -> attestNamed(ledger, entry, attested));
    }

    private static Result<Transition> attestNamed(DrainLedger ledger, OpenDrain entry, Input.Attested attested) {
        return attested.names(entry)
               ? success(attested(ledger, entry))
               : Refusal.EntryReplaced.FACTORY.apply(attested.target()).result();
    }

    /// AUTHORIZE (E4 section 0.3): the head, not started, whose pong reports a non-zero incarnation that is not KNOWN_DIFFERENT from its token
    /// and a lifecycle that is not draining, becomes started.
    private static Transition authorizeHead(DrainLedger ledger, Input.Authorize authorize) {
        return authorizable(ledger, authorize).fold(DrainLedgerTransitions::stay,
                                                    head -> authorizedHead(ledger, head, authorize));
    }

    private static Option<OpenDrain> authorizable(DrainLedger ledger, Input.Authorize authorize) {
        return Option.from(ledger.queue().stream().findFirst()).filter(head -> canAuthorize(head, authorize));
    }

    private static boolean canAuthorize(OpenDrain head, Input.Authorize authorize) {
        return isFor(authorize.target(), head)
               && isUnstarted(head)
               && authorize.incarnation() != 0
               && sameProcess(head, authorize.incarnation())
               && !authorize.draining();
    }

    /// The one place an entry becomes started. An UNKNOWN token adopts the incarnation; a known one equals it (the precondition), so
    /// `started` implies `processToken != 0` in every value this function builds.
    private static Transition authorizedHead(DrainLedger ledger, OpenDrain head, Input.Authorize authorize) {
        var started = OpenDrain.openDrain(head.target(),
                                          head.acceptId(),
                                          adoptedToken(head, authorize.incarnation()),
                                          head.origin(),
                                          true,
                                          authorize.reported(),
                                          head.incarnation());
        var queue = Stream.concat(Stream.of(started),
                                  ledger.queue().stream().skip(1)).toList();

        return Transition.Next.next(DrainLedger.drainLedger(queue,
                                                            ledger.ends(),
                                                            ledger.endedAttempts(),
                                                            ledger.deadLives()),
                                    List.of());
    }

    private static long adoptedToken(OpenDrain head, long incarnation) {
        return head.processToken() == 0
               ? incarnation
               : head.processToken();
    }

    private static Transition superseded(DrainLedger ledger, OpenDrain entry) {
        return dequeue(ledger, endOf(entry, EndCause.SUPERSEDED, false));
    }

    /// E2a: the leader retired the target's token; an unstarted entry ends on that fact alone, a started one only through E1, E4 or E5.
    private static Transition retire(DrainLedger ledger, Input.TokenRetired retired) {
        return unstartedEntryOf(ledger, retired.target()).fold(DrainLedgerTransitions::stay,
                                                               entry -> superseded(ledger, entry));
    }

    /// E2b: a committed admission named another known process for the target; only an unstarted entry ends.
    private static Transition replaceProcess(DrainLedger ledger, Input.NewProcess newProcess) {
        return replaceable(ledger, newProcess).fold(DrainLedgerTransitions::stay, entry -> superseded(ledger, entry));
    }

    private static Option<OpenDrain> replaceable(DrainLedger ledger, Input.NewProcess newProcess) {
        return unstartedEntryOf(ledger, newProcess.target()).filter(entry -> isAnotherProcess(entry, newProcess.token()));
    }

    private static boolean isAnotherProcess(OpenDrain entry, long token) {
        return TokenCompare.compare(entry.processToken(), token) == TokenCompare.KNOWN_DIFFERENT;
    }

    /// E3: only a started worker; `authorized = true` is the one stated exception (r5 section 1).
    private static Transition removeIdentity(DrainLedger ledger, Input.IdentityRemoved removed) {
        return removed.role() == TargetRole.WORKER
               ? startedEntryOf(ledger, removed.target()).fold(DrainLedgerTransitions::stay,
                                                               entry -> dequeue(ledger,
                                                                                endOf(entry, EndCause.CANCELLED, true)))
               : stay();
    }

    private static Option<OpenDrain> startedEntryOf(DrainLedger ledger, NodeId target) {
        return entryOf(ledger, target).filter(OpenDrain::started);
    }

    /// E4: a started entry whose token and reported instance are the input's; `token != 0` is a defence, the entry's token is never 0 once
    /// started.
    private static Transition terminate(DrainLedger ledger, Input.Terminated terminated) {
        return startedEntryOf(ledger,
                              terminated.target()).filter(entry -> isTerminated(entry, terminated))
                             .fold(DrainLedgerTransitions::stay,
                                   entry -> dequeue(ledger,
                                                    endOf(entry,
                                                          EndCause.TERMINATED,
                                                          entry.started())));
    }

    private static boolean isTerminated(OpenDrain entry, Input.Terminated terminated) {
        return terminated.token() != 0
               && terminated.token() == entry.processToken()
               && reports(entry, terminated.reported());
    }

    private static boolean reports(OpenDrain entry, ReportedInstance reported) {
        return entry.reported()
                    .filter(reported::equals)
                    .isPresent();
    }

    /// END: only an unstarted entry; a started one leaves only through E1, E4 or E5. A withdrawal kind ends only its issuer's entry (G27) that the named attempt opened (G35 E1).
    private static Transition endUnstarted(DrainLedger ledger, Input.End end) {
        return unstartedEntryOf(ledger,
                                end.target()).filter(end::concerns)
                               .fold(() -> endNamed(ledger, end),
                                     entry -> cancelled(ledger, entry));
    }

    /// G41.1 E6, G44: the terminal fact of life L RECORDS the node's dead life L, whether or not an entry is open (the ledger's `deadLives`, a value
    /// that only grows and that no end replaces), and ends the target's entry of life L or earlier, any origin, started or not. `authorized` is the
    /// entry's own `started`, so the end is the (started, TERMINATED, authorized) or (unstarted, TERMINATED, unauthorized) row of [DrainEndTable],
    /// and it names L. An entry of a later life stays. The step is unchanged only when the fact was already recorded and no entry is left to end.
    private static Transition terminalFact(DrainLedger ledger, Input.Gone gone) {
        return terminalFactOver(ledger, deadLifeRaised(ledger, gone), gone);
    }

    private static Transition terminalFactOver(DrainLedger before, DrainLedger recorded, Input.Gone gone) {
        return entryOf(recorded,
                       gone.target()).filter(entry -> entry.incarnation() <= gone.incarnation())
                      .fold(() -> changed(before, recorded),
                            entry -> dequeue(recorded,
                                             endAt(entry,
                                                   EndCause.TERMINATED,
                                                   entry.started(),
                                                   gone.incarnation())));
    }

    /// The highest dead life of the target only grows: a fact at or below the recorded one leaves the ledger as it is.
    private static DrainLedger deadLifeRaised(DrainLedger ledger, Input.Gone gone) {
        return ledger.deadAt(gone.target(), gone.incarnation())
               ? ledger
               : DrainLedger.drainLedger(ledger.queue(),
                                         ledger.ends(),
                                         unsubsumedMarkers(ledger, gone),
                                         deadLivesWith(ledger,
                                                       DeadLife.deadLife(gone.target(), gone.incarnation())));
    }

    /// G44.1: the raised dead life of the target refuses every ACCEPT of its life or an earlier one, so the markers of that target at or below it
    /// leave in the same step; the markers of another target, and of a later life of this one, stay.
    private static List<EndedAttempt> unsubsumedMarkers(DrainLedger ledger, Input.Gone gone) {
        return ledger.endedAttempts()
                     .stream()
                     .filter(marker -> !(marker.target()
                                               .equals(gone.target()) && marker.life() <= gone.incarnation()))
                     .toList();
    }

    /// A target is named at most once in `deadLives` (INV-L2): the raised dead life of `dead.target()` replaces the lower one it raises.
    private static List<DeadLife> deadLivesWith(DrainLedger ledger, DeadLife dead) {
        return Stream.concat(ledger.deadLives().stream().filter(earlier -> !earlier.target()
                                                                                   .equals(dead.target())),
                             Stream.of(dead))
                     .toList();
    }

    private static Transition changed(DrainLedger before, DrainLedger after) {
        return after.equals(before)
               ? stay()
               : Transition.Next.next(after, List.of());
    }

    /// An END that found no entry to end (G39.2a, G40): when it names an attempt that no open entry carries and the target's marker does not
    /// already name, the ledger COMMITS the marker `endedAttempts` of the target naming that AcceptId, so a later ACCEPT of the same attempt is
    /// refused inside the step ([#acceptEntry]) instead of opening an entry no attempt can end. The marker is not an end: no entry left, so
    /// `ends` (and with it the planned-gone fact of a COMPLETED end) is untouched. The ledger holds every attempt ended for the target (G44):
    /// a second attempt's marker, concurrent with the first, is added beside it, and no step removes one.
    private static Transition endNamed(DrainLedger ledger, Input.End end) {
        return end.attempt()
                  .filter(attempt -> unnamed(ledger,
                                             end.target(),
                                             attempt))
                  .fold(DrainLedgerTransitions::stay,
                        attempt -> endMarker(ledger,
                                             EndedAttempt.endedAttempt(end.target(),
                                                                       attempt,
                                                                       end.life())));
    }

    private static boolean unnamed(DrainLedger ledger, NodeId target, AcceptId attempt) {
        return entryOf(ledger, target).filter(entry -> entry.acceptId()
                                                            .equals(attempt))
                      .isEmpty() && !ledger.endedAttempt(target, attempt);
    }

    /// A marker whose life the target's dead life already reaches records nothing (G44.1: that dead life refuses every ACCEPT the marker would).
    private static Transition endMarker(DrainLedger ledger, EndedAttempt marker) {
        return ledger.deadAt(marker.target(), marker.life())
               ? stay()
               : Transition.Next.next(DrainLedger.drainLedger(ledger.queue(),
                                                              ledger.ends(),
                                                              markersWith(ledger, marker),
                                                              ledger.deadLives()),
                                      List.of());
    }

    /// The new marker joins the earlier ones, and none is replaced (G44); a marker leaves only with the dead life that subsumes it ([#deadLifeRaised]).
    private static List<EndedAttempt> markersWith(DrainLedger ledger, EndedAttempt marker) {
        return Stream.concat(ledger.endedAttempts().stream(),
                             Stream.of(marker))
                     .toList();
    }

    private static Option<OpenDrain> unstartedEntryOf(DrainLedger ledger, NodeId target) {
        return entryOf(ledger, target).filter(DrainLedgerTransitions::isUnstarted);
    }

    /// G44: the refusals read the ledger's refusal facts through the two predicates [DrainLedger#admits] judges every entry by
    /// ([DrainLedger#endedAttempt], [DrainLedger#deadAt]), so the ACCEPT's answer and the step's admission cannot disagree.
    private static Result<Transition> acceptEntry(DrainLedger ledger, Input.Accept accept) {
        return ledger.endedAttempt(accept.target(), accept.acceptId())
               ? Refusal.AttemptEnded.FACTORY.apply(accept.target()).result()
               : afterMarker(ledger, accept);
    }

    /// G41.1, G44: no entry opens for a life at or below the highest dead life recorded for the target, whether or not an entry was open at the death; a
    /// request for a later life is judged as if none existed.
    private static Result<Transition> afterMarker(DrainLedger ledger, Input.Accept accept) {
        return ledger.deadAt(accept.target(), accept.incarnation())
               ? Refusal.TargetGone.FACTORY.apply(accept.target()).result()
               : entryOf(ledger, accept.target()).fold(() -> admit(ledger, accept, none()),
                                                       existing -> againstExisting(ledger, accept, existing));
    }

    /// The admission over an open entry of the target (G37, decided here, inside the committed step, so it is linearised with any END): the
    /// REQUEST'S ATTEMPT is the identity. An entry with an EQUAL AcceptId, a KNOWN_EQUAL token (the authorization), the same origin and the same life (G44) is the
    /// same attempt asking again: a replay, committed as the ledger unchanged, so its answer rests on a compare-and-set over the entry it
    /// found (an END that commits in between makes the commit lose and the step re-run over the ledger without the entry). Any other open
    /// entry is another attempt's and is refused, never answered success: the one exception is the token fence, a KNOWN_DIFFERENT token
    /// against an unstarted entry, which is another process of the target and supersedes it.
    private static Result<Transition> againstExisting(DrainLedger ledger, Input.Accept accept, OpenDrain existing) {
        return switch (TokenCompare.compare(existing.processToken(), accept.processToken())) {
            case KNOWN_EQUAL -> sameAttempt(existing, accept)
                                ? success(replayed(ledger))
                                : duplicate(accept);
            case UNKNOWN -> duplicate(accept);
            case KNOWN_DIFFERENT -> existing.started()
                                    ? duplicate(accept)
                                    : admit(ledger, accept, some(existing));
        };
    }

    private static Result<Transition> duplicate(Input.Accept accept) {
        return Refusal.DuplicateOpenEntry.FACTORY.apply(accept.target()).result();
    }

    private static boolean sameAttempt(OpenDrain existing, Input.Accept accept) {
        return existing.acceptId()
                       .equals(accept.acceptId())
               && existing.origin() == accept.origin()
               && existing.incarnation() == accept.incarnation();
    }

    /// The replay's step: the ledger as it is, committed over the entry it was decided on.
    private static Transition replayed(DrainLedger ledger) {
        return Transition.Next.next(ledger, List.of());
    }

    private static Result<Transition> admit(DrainLedger ledger, Input.Accept accept, Option<OpenDrain> superseded) {
        return budgetHolds(ledger, accept)
               ? admitUnderFloor(ledger, accept, superseded)
               : Refusal.BudgetNotHeld.FACTORY.apply(accept.target()).result();
    }

    /// The floor is judged against the ledger's open entries in the same step as the budget: the one place an admission is serialised.
    private static Result<Transition> admitUnderFloor(DrainLedger ledger,
                                                      Input.Accept accept,
                                                      Option<OpenDrain> superseded) {
        return floorRefusal(ledger, accept).fold(() -> success(appended(ledger, accept, superseded)),
                                                 refusal -> refusal.result());
    }

    private static Option<Refusal.FloorNotHeld> floorRefusal(DrainLedger ledger, Input.Accept accept) {
        return Option.option(accept.floor().breaches(queuedTargets(ledger),
                                                     accept.target()))
                     .filter(not(List::isEmpty))
                     .map(breaches -> Refusal.FloorNotHeld.floorNotHeld(accept.target(),
                                                                        breaches));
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
                                   none(),
                                   accept.incarnation());
    }

    private static Transition appended(DrainLedger ledger, Input.Accept accept, Option<OpenDrain> superseded) {
        var queue = Stream.concat(queueWithout(ledger,
                                               accept.target()).stream(),
                                  Stream.of(unstartedEntry(accept)))
                          .toList();

        return Transition.Next.next(DrainLedger.drainLedger(queue,
                                                            endsAfterSupersede(ledger, superseded),
                                                            ledger.endedAttempts(),
                                                            ledger.deadLives()),
                                    List.of());
    }

    private static List<DrainEnd> endsAfterSupersede(DrainLedger ledger, Option<OpenDrain> superseded) {
        return superseded.fold(ledger::ends, old -> endsWith(ledger, endOf(old, EndCause.SUPERSEDED, false)));
    }
}
