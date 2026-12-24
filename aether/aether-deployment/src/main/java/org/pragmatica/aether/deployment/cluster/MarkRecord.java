// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.cluster;

import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.pragmatica.aether.environment.InstanceInfo;
import org.pragmatica.aether.environment.InstanceStatus;
import org.pragmatica.aether.slice.kvstore.AetherValue;


/// What the topology manager knows of the reap of one retired node (#4363), immutable: [MarkRecords] replaces it as a whole.
///
/// - `attempt`: the attempt that wrote the record; an answer applies only while it is still the one its asker read ([MarkRecords#answered]).
/// - `opened`: the number of the attempt that opened the record. A join removes the record, so an attempt older than this belongs to an earlier incarnation.
/// - `closed`: the number of the last attempt ended by anything but an operator clear. An attempt after it that is no longer held was ended by a clear, and
///   the work it left is asked for again ([#clearedSince]).
/// - `marked`: the operator warning is open and its mark stands. `deletes`: the deletes of that mark by operator clears which are in flight, each by a number
///   of its own; the record is not `marked` while there is one. It is again when the last of them is answered and none committed: a commit ends them all,
///   and so does whatever closes or replaces the mark, so a later answer of one finds itself gone ([MarkRecords#clearAnswered]).
/// - `adopted`: the mark came from the store at the activation. `stored`: the mark is known committed.
/// - `seen`: a listing has shown an instance. `absent`: a listing succeeded and showed none. `instances`: the ids last listed.
/// - `attested`: an operator cleared the mark, so an empty listing is the end of the instance and not a doubt. A listing that shows one ends it, and so does
///   a create dispatched under the node's id ([#redispatched]).
/// - `confirmed`: the instances listed are confirmed gone.
/// - `retryDue`, `refusalPending`: a retry of a failed or of a refused reap is scheduled. A clear keeps both: they are owed work, not the mark.
/// - `parked`: a reap stopped or held, which the next SWIM FAULTY of the node starts again. It ends with a join (the record goes) and with the activation.
record MarkRecord(Attempt attempt,
                  long opened,
                  long closed,
                  boolean marked,
                  Set<Long> deletes,
                  boolean adopted,
                  boolean stored,
                  boolean seen,
                  boolean absent,
                  boolean attested,
                  boolean confirmed,
                  boolean retryDue,
                  boolean refusalPending,
                  boolean parked,
                  Set<String> instances) {
    /// The activation and a number the manager never reuses. No attempt is ever issued with number 0.
    record Attempt(long tenure, long number) {
        static Attempt attempt(long tenure, long number) {
            return new Attempt(tenure, number);
        }
    }

    /// How a node without a record reads.
    static final MarkRecord NONE = new MarkRecord(Attempt.attempt(0, 0),
                                                  0,
                                                  0,
                                                  false,
                                                  Set.of(),
                                                  false,
                                                  false,
                                                  false,
                                                  false,
                                                  false,
                                                  false,
                                                  false,
                                                  false,
                                                  false,
                                                  Set.of());

    static MarkRecord markRecord(Attempt attempt) {
        return new MarkRecord(attempt,
                              attempt.number(),
                              attempt.number() - 1,
                              false,
                              Set.of(),
                              false,
                              false,
                              false,
                              false,
                              false,
                              false,
                              false,
                              false,
                              false,
                              Set.of());
    }

    /// Whether `carried` was ended by an operator clear, and by nothing else since.
    boolean clearedSince(Attempt carried) {
        return carried.tenure() == attempt.tenure()
               && carried.number() > closed
               && carried.number() < attempt.number();
    }

    /// Whether the node joined after `carried` was issued: its record is gone, or was opened later.
    boolean joinedSince(Attempt carried) {
        return opened == 0 || carried.number() < opened;
    }

    /// An operator warning is open: it stays so until the delete a clear asked for is known to have committed. Only a new raise asks for `marked` alone.
    boolean warningOpen() {
        return marked || !deletes.isEmpty();
    }

    /// `delete` is in flight for the mark held.
    boolean deleteInFlight(long delete) {
        return deletes.contains(delete);
    }

    /// An open warning whose instance no listing has ever shown, although one succeeded: only the operator can close it.
    boolean needsOperator() {
        return warningOpen()
               && !seen
               && absent;
    }

    boolean showsNewInstance(List<InstanceInfo> listed) {
        return listed.stream()
                     .filter(instance -> !(instance.status() instanceof InstanceStatus.Terminated))
                     .anyMatch(instance -> !instances.contains(instance.id().value()));
    }

    MarkRecord raised() {
        return marked
               ? this
               : flags(true, Set.of(), false, false, seen, absent);
    }

    MarkRecord asStored() {
        return warningOpen()
               ? flags(marked, deletes, adopted, true, seen, absent)
               : this;
    }

    /// The delete an operator clear asked for is issued. `adopted` and `stored` stay as they are, for a delete that fails.
    MarkRecord withDeleteInFlight(long delete) {
        return flags(false,
                     Stream.concat(deletes.stream(), Stream.of(delete)).collect(Collectors.toUnmodifiableSet()),
                     adopted,
                     stored,
                     seen,
                     absent);
    }

    /// The delete was refused, failed, or its answer was lost: the warning stays open. The mark stands again only if no other delete is in flight, because
    /// that one may have committed.
    MarkRecord withDeleteFailed(long delete) {
        var left = deletes.stream().filter(other -> other != delete).collect(Collectors.toUnmodifiableSet());

        return flags(left.isEmpty(), left, adopted, stored, seen, absent);
    }

    /// The delete committed after the attempt that asked for it was renewed: only the mark goes, the rest belongs to the attempt held now.
    MarkRecord withDeleteCommitted() {
        return flags(false, Set.of(), false, false, seen, absent);
    }

    MarkRecord withoutAbsent() {
        return flags(marked, deletes, adopted, stored, seen, false);
    }

    MarkRecord asSeen() {
        return flags(marked, deletes, adopted, stored, true, absent);
    }

    MarkRecord withRetryDue(boolean due) {
        return copy(attempt, closed, attested, confirmed, due, refusalPending, instances);
    }

    MarkRecord withRefusalPending(boolean pending) {
        return copy(attempt, closed, attested, confirmed, retryDue, pending, instances);
    }

    MarkRecord withParked(boolean parked) {
        return new MarkRecord(attempt,
                              opened,
                              closed,
                              marked,
                              deletes,
                              adopted,
                              stored,
                              seen,
                              absent,
                              attested,
                              confirmed,
                              retryDue,
                              refusalPending,
                              parked,
                              instances);
    }

    /// A listing answered. `seenBefore` is what its caller knew of the instance.
    MarkRecord listed(List<InstanceInfo> listing, boolean seenBefore) {
        return listing.isEmpty()
               ? flags(marked, deletes, adopted, stored, seen, absent || !(seen || seenBefore || attested))
               : flags(marked, deletes, adopted, stored, true, false).copy(attempt,
                                                                           closed,
                                                                           false,
                                                                           confirmed,
                                                                           retryDue,
                                                                           refusalPending,
                                                                           instanceIds(listing));
    }

    /// The reap is confirmed: the warning is closed.
    MarkRecord confirmedBy(Attempt next) {
        return flags(false, Set.of(), false, false, seen, false).copy(next,
                                                                      attempt.number(),
                                                                      false,
                                                                      true,
                                                                      false,
                                                                      false,
                                                                      instances);
    }

    /// A listing showed an instance the confirmation did not cover, or the node was decommissioned: an open warning stays open.
    MarkRecord renewedBy(Attempt next, boolean stillConfirmed) {
        return withoutAbsent().copy(next, attempt.number(), false, stillConfirmed, false, false, instances);
    }

    /// The operator cleared the mark. What a chain still owes stays, under the new attempt.
    MarkRecord clearedBy(Attempt next) {
        return flags(false, Set.of(), false, false, seen, false).copy(next,
                                                                      closed,
                                                                      true,
                                                                      confirmed,
                                                                      retryDue,
                                                                      refusalPending,
                                                                      instances);
    }

    /// A create under the node's id is going out: what an operator attested was about the instance before it. Nothing else changes, so the attempt is kept.
    MarkRecord redispatched() {
        return copy(attempt, closed, false, confirmed, retryDue, refusalPending, instances);
    }

    /// `delete`, which the clear asked for, committed. A warning raised while it was in flight has a mark of its own and stays, with the attempt that raised it
    /// and the deletes later clears asked for.
    MarkRecord clearedUnlessRaised(Attempt next, long delete) {
        return warningOpen() && !deleteInFlight(delete)
               ? this
               : clearedBy(next);
    }

    /// The delete of an adopted mark was delivered: a clear another node may have committed.
    MarkRecord deletedBy(Attempt next) {
        return clearedBy(next).flags(false, Set.of(), false, false, false, false);
    }

    /// The activation read the store and found no mark of the node.
    MarkRecord inheritedBy(Attempt next) {
        return flags(false,
                     Set.of(),
                     false,
                     false,
                     seen,
                     false).copy(next,
                                 attempt.number(),
                                 false,
                                 confirmed,
                                 false,
                                 false,
                                 instances)
                    .withParked(false);
    }

    /// The activation read `mark` from the store.
    MarkRecord adopting(AetherValue.UnconfirmedTerminationValue mark) {
        return flags(true, Set.of(), true, true, seen || mark.seen(), mark.absent());
    }

    static Set<String> instanceIds(List<InstanceInfo> listed) {
        return listed.stream()
                     .map(info -> info.id()
                                      .value())
                     .collect(Collectors.toUnmodifiableSet());
    }

    private MarkRecord flags(boolean marked,
                             Set<Long> deletes,
                             boolean adopted,
                             boolean stored,
                             boolean seen,
                             boolean absent) {
        return new MarkRecord(attempt,
                              opened,
                              closed,
                              marked,
                              deletes,
                              adopted,
                              stored,
                              seen,
                              absent,
                              attested,
                              confirmed,
                              retryDue,
                              refusalPending,
                              parked,
                              instances);
    }

    private MarkRecord copy(Attempt attempt,
                            long closed,
                            boolean attested,
                            boolean confirmed,
                            boolean retryDue,
                            boolean refusalPending,
                            Set<String> instances) {
        return new MarkRecord(attempt,
                              opened,
                              closed,
                              marked,
                              deletes,
                              adopted,
                              stored,
                              seen,
                              absent,
                              attested,
                              confirmed,
                              retryDue,
                              refusalPending,
                              parked,
                              instances);
    }
}
