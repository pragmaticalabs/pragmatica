// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.cluster.fsm2;

import java.util.List;
import java.util.function.Function;
import java.util.stream.Stream;

import org.pragmatica.aether.slice.kvstore.AetherKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.ActivationDirectiveKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.DirectiveReceiptKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.NodeDepartureKey;
import org.pragmatica.aether.slice.kvstore.AetherValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.ActivationDirectiveValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.DepartureCause;
import org.pragmatica.aether.slice.kvstore.AetherValue.DepartureState;
import org.pragmatica.aether.slice.kvstore.AetherValue.DirectiveReceiptValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.IncarnationPair;
import org.pragmatica.aether.slice.kvstore.AetherValue.NodeDepartureValue;
import org.pragmatica.cluster.state.kvstore.KVCommand;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.lang.Option;


/// #3828 (design 3.4): the retirement unit of one node id, its record, its directive and its receipt, read ONCE as one value. A retirement
/// removes the unit's members each at the exact value read, or removes nothing: in the *retiring* form [#removals] holds a removal for each
/// member the lookup held and [#witnesses] a read witness "absent" for each member it did not, so the store refuses the transaction if any
/// member moved. The *guarding* form of the same read is for a retirer that may not retire: it removes nothing and guards on the record as
/// read. The members are kept as read and asked of nobody; a caller asks only the questions below, and never chooses members.
///
/// The unit read first answers `decide` about the unit read at an attempt (design 3.4, TR's one rule): the eight rows, 0 to 7, are one
/// `Incarnations.sameIncarnation(reference, now)` comparison and the directive clause, and no other condition exists. Its caller is `TerminationRetirement`.
///
/// **Bound (ABA at an equal value, #3837).** "If any member moved" is a comparison by VALUE, never by instance: the removal expects the exact
/// value read and an "absent" witness expects absence. A member removed and re-issued at an EQUAL value between the read and the commit passes
/// both checks, and the retirement removes the re-issue; a re-issue at any other value refuses the whole transaction. The unit cannot tell an
/// equal re-issue from the member it read, and does not try. Pinned by `TerminationRetirementTest#v3860d_characterisation_anEqualReissueBetweenTheReadAndTheCommit_ofAUnitWithNoRecord_isRemoved`.
///
/// **Owner of the receipt (#3860).** This unit is the only production code that mutates a `DirectiveReceiptKey`, and only as a removal: the
/// applier admits a receipt mutation only as a removal in a transaction that also removes or witnesses absent the receipt's unit mates (the
/// departure record and the directive of the same node, see `RetiredWithUnit`), which is the shape [#removals] and [#witnesses] build.
///
/// @param node      the retiring id
/// @param record    the DEPARTED record as read
/// @param directive the activation directive as read
/// @param receipt   the directive receipt as read
/// @param retiring  the form: the retiring form removes the members, the guarding form only guards on the record
public record RetirementUnit(NodeId node,
                             Option<AetherValue> record,
                             Option<AetherValue> directive,
                             Option<AetherValue> receipt,
                             boolean retiring) {
    /// Reads the three keys once, in the fixed order record, directive, receipt: a transaction's notifications follow its mutation order,
    /// so the record leaves `departed` before the directive's removal reaches `Directory#onDirectiveRemove`. The lookup is the mirror
    /// in the FSM (`key -> Outbox.mirrored(m, key)`); returns the retiring form.
    ///
    /// ```tla DirectiveReceipt:Retire
    /// \* W8, W9 (read: mirror): the retirement unit, read once over the acting leader's mirror: each member the read holds is
    /// \* removed at its exact value, each member it does not hold is witnessed absent (`removals`, `witnesses`). W8: the sweep, a
    /// \* WORKER beside a DEPARTED record with a directive or a receipt (DepartureFlow; fair). W9: a DEPARTED record and no directive,
    /// \* either role (R-4.3.3, Directory; not fair: an observed event). The same method over a store read is W10 and W15 (RetireP,
    /// \* AttemptRemove in the skeleton).
    /// Retire(L) ==
    ///   /\ On("retire")
    ///   /\ M(L).rec.st = "D"
    ///   /\ ((role = "WORKER" /\ (M(L).dir \/ M(L).rcpt # 0)) \/ ~M(L).dir)
    ///   /\ Submit(UnitTx(<<"retire", L>>, M(L)))
    ///   /\ UNCHANGED <<role, history, term, mirror, pending, view, token, runs, live, directed, retirements, sticky, ranSince, mark>>
    /// ```
    public static RetirementUnit retirementUnit(Function<AetherKey, Option<AetherValue>> lookup, NodeId node) {
        return new RetirementUnit(node,
                                  lookup.apply(new NodeDepartureKey(node)),
                                  lookup.apply(new ActivationDirectiveKey(node)),
                                  lookup.apply(new DirectiveReceiptKey(node)),
                                  true);
    }

    /// What a retirement does at an attempt (design 3.4, the table of TR's one rule): DONE, the unit is empty, so nothing is left to retire;
    /// END, the unit is no longer the reference incarnation (the decided pair `d`, or else the first read's pair), so what is present stays; REMOVE, the unit read now is retired; WAIT, the record is
    /// ADMITTED of the reference incarnation, so the departure is still to commit.
    public enum Decision {
        DONE,
        END,
        REMOVE,
        WAIT
    }

    /// Whether no member was held.
    public boolean isEmpty() {
        return record.isEmpty()
               && directive.isEmpty()
               && receipt.isEmpty();
    }

    /// The answer of the eight-row table (design 3.4), asked of the unit first read about `now`, the unit read at this attempt, with the first
    /// read's pair as the reference ([#decide(IncarnationPair, RetirementUnit)]). The directive clause (a directive now that is absent or equal
    /// to the one first read) is asked at every REMOVE (rows 2, 3, 5, 6): a DEPARTED or an absent record REMOVEs when it holds and ENDs when it
    /// fails, an ADMITTED record WAITs (row 4), any other state ENDs (row 7). The fragment below is the TLA+ module's text at the pin; its
    /// `SameInc` form (design 3.5) lands with the `DirectiveReceipt` lane.
    ///
    /// ```tla DirectiveReceipt:Decide
    /// \* TR's one rule (3.4 of the memo), rows 0 to 7 from the top, as this method with `decideOnTheSameIncarnation` and `decideOn`
    /// \* answers it; row 7 (any other record state) has no instance in the model's record domain. `first` is the unit first read
    /// \* (its epoch, token and directive), `now` the unit read at this attempt. #4226 (C-4226-R5a): the pair compares by
    /// \* SameInc, the same admission epoch and no positive evidence of a different process (Admission.java:34-39).
    /// SameInc(f, rec) == f.e = rec.e /\ ~(f.p # 0 /\ rec.p # 0 /\ f.p # rec.p)
    /// Decide(first, now) ==
    ///   LET clause == ~now.dir \/ first.dir IN
    ///   IF now.rec.st = "none" /\ ~now.dir /\ now.rcpt = 0 THEN "DONE"
    ///   ELSE IF ~SameInc(first, now.rec) THEN "END"
    ///   ELSE IF now.rec.st = "A" THEN "WAIT"
    ///   ELSE IF clause THEN "REMOVE" ELSE "END"
    /// ```
    public Decision decide(RetirementUnit now) {
        return decide(pair(), now);
    }

    /// The eight-row table against `reference`, the pair this retirement decided (#4226 3.5, I-ID): the carried `d` when `TR.retire(N, d)` was
    /// called, else the first read's pair, and the same reference at EVERY read, never the previous read. An empty `now` is DONE (row 0).
    /// Otherwise one comparison, `Incarnations.sameIncarnation(reference, now)`, an absent record counting as epoch 0 with the unknown process
    /// (rows 1, 5, 6): a different incarnation ENDs, and the same one goes by the record now.
    public Decision decide(IncarnationPair reference, RetirementUnit now) {
        return now.isEmpty()
               ? Decision.DONE
               : Incarnations.sameIncarnation(reference, now.pair())
                 ? decideOnTheSameIncarnation(now)
                 : Decision.END;
    }

    /// The incarnation pair this read's record names (epoch 0 and the unknown process when it holds none).
    public IncarnationPair pair() {
        return Incarnations.pairOf(record.filter(NodeDepartureValue.class::isInstance)
                                         .map(NodeDepartureValue.class::cast));
    }

    private Decision decideOnTheSameIncarnation(RetirementUnit now) {
        return now.record.filter(NodeDepartureValue.class::isInstance)
                         .map(NodeDepartureValue.class::cast)
                         .fold(() -> removeWhenTheDirectiveHolds(now),
                               current -> decideOn(current.state(),
                                                   now));
    }

    private Decision decideOn(DepartureState state, RetirementUnit now) {
        return switch (state) {
            case DEPARTED -> removeWhenTheDirectiveHolds(now);
            case ADMITTED -> Decision.WAIT;
            case UNKNOWN -> Decision.END;
        };
    }

    private Decision removeWhenTheDirectiveHolds(RetirementUnit now) {
        return now.directive.isEmpty() || now.directive.equals(directive)
               ? Decision.REMOVE
               : Decision.END;
    }

    /// Whether this is the unit of a departed WORKER (#3374): the record is DEPARTED, and the id is a worker's by its directive's role, else by
    /// its receipt's role, else by the cause only a worker's departure is recorded with. Such a unit has one remover, C17b
    /// (`DepartureFlow.cleanup`), which takes the observed rows with it once the worker's stop bound has passed.
    public boolean isDepartedWorker() {
        return record.filter(NodeDepartureValue.class::isInstance)
                     .map(NodeDepartureValue.class::cast)
                     .filter(value -> value.state() == DepartureState.DEPARTED)
                     .map(this::isWorkers)
                     .or(false);
    }

    private boolean isWorkers(NodeDepartureValue record) {
        return role().map(ActivationDirectiveValue.WORKER::equals)
                   .or(() -> isWorkerCause(record));
    }

    private Option<String> role() {
        return directive.filter(ActivationDirectiveValue.class::isInstance)
                        .map(ActivationDirectiveValue.class::cast)
                        .map(ActivationDirectiveValue::role)
                        .orElse(() -> receipt.filter(DirectiveReceiptValue.class::isInstance)
                                             .map(DirectiveReceiptValue.class::cast)
                                             .map(DirectiveReceiptValue::role));
    }

    private static boolean isWorkerCause(NodeDepartureValue record) {
        return record.cause()
                     .filter(cause -> cause == DepartureCause.WORKER_LEAVE || cause == DepartureCause.SELF_SHUTDOWN)
                     .isPresent();
    }

    /// The same read in the guarding form.
    public RetirementUnit guarding() {
        return new RetirementUnit(node, record, directive, receipt, false);
    }

    /// Whether this is the retiring form.
    public boolean retires() {
        return retiring;
    }

    /// The retiring form: a removal at the exact value read for each member that was held, the record first. The guarding form: none.
    public List<KVCommand.Mutation<AetherKey, AetherValue>> removals() {
        return retiring
               ? Stream.of(removal(new NodeDepartureKey(node),
                                   record),
                           removal(new ActivationDirectiveKey(node),
                                   directive),
                           removal(new DirectiveReceiptKey(node),
                                   receipt))
                       .flatMap(Option::stream)
                       .toList()
               : List.of();
    }

    /// The retiring form: "absent" for each member the lookup did not hold. The guarding form: the record as read, one witness.
    public List<KVCommand.ReadWitness<AetherKey>> witnesses() {
        return retiring
               ? Stream.of(absence(new NodeDepartureKey(node),
                                   record),
                           absence(new ActivationDirectiveKey(node),
                                   directive),
                           absence(new DirectiveReceiptKey(node),
                                   receipt))
                       .flatMap(Option::stream)
                       .toList()
               : List.of(new KVCommand.ReadWitness<AetherKey>(new NodeDepartureKey(node),
                                                              record.map(value -> (Object) value)));
    }

    /// The record now held by `lookup` is exactly the record member as read (absent equals absent). Reads no other member and no witness.
    public boolean recordUnchanged(Function<AetherKey, Option<AetherValue>> lookup) {
        return lookup.apply(new NodeDepartureKey(node))
                     .equals(record);
    }

    private static Option<KVCommand.Mutation<AetherKey, AetherValue>> removal(AetherKey key,
                                                                              Option<AetherValue> member) {
        return member.map(value -> DepartureFlow.removal(key, value));
    }

    private static Option<KVCommand.ReadWitness<AetherKey>> absence(AetherKey key, Option<AetherValue> member) {
        return member.isEmpty()
               ? Option.some(new KVCommand.ReadWitness<AetherKey>(key, Option.none()))
               : Option.none();
    }
}
