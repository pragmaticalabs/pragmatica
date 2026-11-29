// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.slice.kvstore;

import java.util.List;
import java.util.Set;

import org.pragmatica.aether.slice.kvstore.AetherValue.DrainLedger;
import org.pragmatica.cluster.state.kvstore.KVCommand.ReadWitness;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.drain.AcceptId;
import org.pragmatica.consensus.drain.Origin;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Functions.Fn1;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.utils.Causes;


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

    /// STUB (reds commit): always `Unchanged`.
    static Result<Transition> apply(Option<DrainLedger> expected, Input input) {
        return Result.success(Transition.Unchanged.unchanged());
    }
}
