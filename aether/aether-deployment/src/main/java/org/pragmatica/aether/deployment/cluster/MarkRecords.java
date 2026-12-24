// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.cluster;

import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Predicate;
import java.util.function.UnaryOperator;
import java.util.stream.Collectors;

import org.pragmatica.aether.deployment.cluster.MarkRecord.Attempt;
import org.pragmatica.aether.slice.kvstore.AetherValue;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.lang.NullReturn;
import org.pragmatica.lang.Option;


/// The mark records of the topology manager, one per node (#4363).
///
/// Guarantee: an asynchronous answer changes the record of a node only if the record still carries the attempt the asker read before it asked. Mechanism:
/// [#answered] is the one method an answer goes through, and compares and replaces in one atomic step on the node's key. The other methods act on the
/// present (a reap starts, a clear issues its delete, a join, a decommission, an activation, a delivered delete) and are atomic on the same key. The one
/// exception is [#clearAnswered]: the answer of a clear's delete is about the mark, not the attempt.
record MarkRecords(ConcurrentHashMap<NodeId, MarkRecord> records, AtomicLong numbers) {
    /// The attempt an ask got, and the record as it was before the ask changed it.
    record Asked(Attempt attempt, MarkRecord before) {
        static Asked asked(Attempt attempt, MarkRecord before) {
            return new Asked(attempt, before);
        }
    }

    static MarkRecords markRecords() {
        return new MarkRecords(new ConcurrentHashMap<>(), new AtomicLong());
    }

    MarkRecord read(NodeId node) {
        return Option.option(records.get(node)).or(MarkRecord.NONE);
    }

    /// A new attempt of `tenure`; its number is never issued again.
    Attempt next(long tenure) {
        return Attempt.attempt(tenure, numbers.incrementAndGet());
    }

    /// The records with an open warning, one whose clear is in flight included.
    Map<NodeId, MarkRecord> marked() {
        return records.entrySet()
                      .stream()
                      .filter(entry -> entry.getValue()
                                            .warningOpen())
                      .collect(Collectors.toUnmodifiableMap(Map.Entry::getKey, Map.Entry::getValue));
    }

    /// Every ask begins here, so every answer carries an attempt: the one held, or that of a record opened now. `note` is what the asker knows. An ask of a
    /// tenure older than the record's gets an attempt that matches nothing.
    Asked asked(NodeId node, long tenure, UnaryOperator<MarkRecord> note) {
        var fresh = next(tenure);
        var before = changed(node,
                             held -> held.attempt()
                                         .tenure() <= tenure,
                             held -> note.apply(opened(held, fresh)));

        return before.map(held -> Asked.asked(opened(held, fresh).attempt(),
                                              held))
                     .or(() -> Asked.asked(Attempt.attempt(tenure, 0),
                                           MarkRecord.NONE));
    }

    /// The one way an asynchronous answer changes a record. Returns the record as it was when the answer applied, and nothing when it was refused: whatever
    /// else the answer causes (an event, a store write, a retry, a provider call) is for the first case only.
    Option<MarkRecord> answered(NodeId node, Attempt carried, UnaryOperator<MarkRecord> change) {
        return changed(node,
                       held -> held.attempt()
                                   .equals(carried),
                       change);
    }

    /// A clear issues the delete of the mark: the record is not marked from here on, whatever its attempt, so a reap that fails for good warns again. Returns
    /// the number its answer names; a record without an open warning has nothing to delete and does not take it.
    long clearing(NodeId node) {
        var delete = numbers.incrementAndGet();

        changed(node, MarkRecord::warningOpen, held -> held.withDeleteInFlight(delete));

        return delete;
    }

    /// The answer of the delete a clear issued, applied whatever the attempt is now: a renewal of the attempt leaves the warning open, so it leaves this answer
    /// valid too. It applies only while `delete` is in flight for the record held. A join, a confirmation, a raise, an adoption, a delivered delete of an
    /// adopted mark and the commit of another clear's delete end that, so a mark that is gone or was raised since is not touched.
    Option<MarkRecord> clearAnswered(NodeId node, long delete, UnaryOperator<MarkRecord> change) {
        return changed(node, held -> held.deleteInFlight(delete), change);
    }

    /// The ask that goes on with the work of `carried`, an attempt an operator clear ended: "the instance is gone" is what the operator attests, it does not
    /// stop the reap of one that is still listed. Empty if a clear did not end it, or if the work was taken already (`owed`, `taken`).
    Option<Attempt> askedAfterClear(NodeId node,
                                    Attempt carried,
                                    Predicate<MarkRecord> owed,
                                    UnaryOperator<MarkRecord> taken) {
        return changed(node,
                       held -> held.clearedSince(carried) && owed.test(held),
                       taken).map(MarkRecord::attempt);
    }

    /// The step of a chain after a wait: `taken` is applied under the attempt the chain carries, or under the one held now if only an operator clear ended that.
    /// Returns the attempt to go on with; nothing if the attempt was ended otherwise (a join, a decommission, a confirmation) or the work is not `owed`.
    Option<Attempt> continued(NodeId node,
                              Attempt carried,
                              Predicate<MarkRecord> owed,
                              UnaryOperator<MarkRecord> taken) {
        return answered(node, carried, taken).filter(owed)
                       .map(_ -> carried)
                       .orElse(() -> askedAfterClear(node, carried, owed, taken));
    }

    /// Takes the parked reap of the node, if this tenure parked one, with the attempt it goes on under.
    Option<Attempt> takeParked(NodeId node, long tenure) {
        return changed(node,
                       held -> held.parked() && held.attempt()
                                                    .tenure() == tenure,
                       held -> held.withParked(false)).map(MarkRecord::attempt);
    }

    /// A join ends everything known of the earlier incarnation.
    MarkRecord forget(NodeId node) {
        return Option.option(records.remove(node)).or(MarkRecord.NONE);
    }

    Option<MarkRecord> dispatched(NodeId node) {
        return changed(node, MarkRecord::attested, MarkRecord::redispatched);
    }

    Option<MarkRecord> decommissioned(NodeId node, long tenure) {
        var next = next(tenure);

        return changed(node,
                       held -> held.opened() > 0,
                       held -> held.renewedBy(next, held.confirmed()));
    }

    /// The delete of a mark was delivered; it may be about an earlier mark, so the caller has read that the store holds none now.
    Option<MarkRecord> deleted(NodeId node) {
        var number = numbers.incrementAndGet();

        return changed(node,
                       MarkRecord::adopted,
                       held -> held.deletedBy(Attempt.attempt(held.attempt().tenure(),
                                                              number)));
    }

    /// What the store holds of the node at the activation. A record this tenure already opened keeps its attempt, and is left alone without a mark.
    Option<MarkRecord> adopted(NodeId node, long tenure, Option<AetherValue.UnconfirmedTerminationValue> mark) {
        var fresh = next(tenure);

        return changed(node,
                       held -> held.attempt()
                                   .tenure() <= tenure && (held.opened() > 0 || mark.isPresent()),
                       held -> mark.fold(() -> opened(held, fresh), opened(held, fresh)::adopting));
    }

    Set<NodeId> nodes() {
        return new HashSet<>(records.keySet());
    }

    private static MarkRecord opened(MarkRecord held, Attempt fresh) {
        if (held.opened() == 0) {
            return MarkRecord.markRecord(fresh);
        }

        return held.attempt()
                   .tenure() < fresh.tenure()
               ? held.inheritedBy(fresh)
               : held;
    }

    private Option<MarkRecord> changed(NodeId node, Predicate<MarkRecord> applies, UnaryOperator<MarkRecord> change) {
        var before = new AtomicReference<>(Option.<MarkRecord> none());

        records.compute(node, (_, held) -> replaced(held, applies, change, before));

        return before.get();
    }

    @NullReturn
    private static MarkRecord replaced(MarkRecord nullable,
                                       Predicate<MarkRecord> applies,
                                       UnaryOperator<MarkRecord> change,
                                       AtomicReference<Option<MarkRecord>> before) {
        var held = Option.option(nullable).or(MarkRecord.NONE);

        if (!applies.test(held)) {
            return nullable;
        }

        before.set(Option.some(held));

        return change.apply(held);
    }
}
