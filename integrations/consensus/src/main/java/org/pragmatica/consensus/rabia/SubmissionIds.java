// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.consensus.rabia;

import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.LongSupplier;

import org.pragmatica.consensus.SubmissionRefusal;
import org.pragmatica.lang.Unit;
import org.pragmatica.utility.ULID;


/// The source of one node's submission ids (#4334). Every id is above every id minted here before and above every stamp given to
/// [#raiseTo], whatever the clock says: a node whose clock is behind, once told the stamp that refused it, mints above that stamp.
///
/// One instance per node, shared by everything on it that submits. The clock is given, so a test runs nodes with different clocks in one
/// process. Thread-safe.
public final class SubmissionIds {
    private static final SubmissionIds PROCESS_WIDE = submissionIds();

    private final LongSupplier clock;
    private final AtomicReference<ULID> highest = new AtomicReference<>(ULID.NIL);

    private SubmissionIds(LongSupplier clock) {
        this.clock = clock;
    }

    /// The source of a process that has no node of its own to ask.
    public static SubmissionIds processWide() {
        return PROCESS_WIDE;
    }

    public static SubmissionIds submissionIds() {
        return submissionIds(System::currentTimeMillis);
    }

    /// `clock` gives milliseconds since the epoch.
    public static SubmissionIds submissionIds(LongSupplier clock) {
        return new SubmissionIds(clock);
    }

    /// The id of a new submission. A retry of the same submission keeps its id and does not come here.
    public CorrelationId next() {
        return CorrelationId.stamped(highest.updateAndGet(floor -> ULID.ulidAbove(floor, clock.getAsLong())));
    }

    /// No later id is at or below `stamp`. A lower stamp than one already known changes nothing.
    public Unit raiseTo(ULID stamp) {
        highest.accumulateAndGet(stamp, SubmissionIds::higher);

        return Unit.unit();
    }

    /// A submission's outcome reached this node: a refused one raises the floor to the stamp that refused it.
    public Unit raiseTo(SubmissionOutcome outcome) {
        outcome.refusal().flatMap(SubmissionRefusal::stampToPass).onPresent(this::raiseTo);

        return Unit.unit();
    }

    /// The stamps of `submissions`, whoever minted them, are below every later id.
    Unit raiseTo(List<CorrelationId> submissions) {
        submissions.forEach(submission -> submission.stamp()
                                                    .onPresent(this::raiseTo));

        return Unit.unit();
    }

    private static ULID higher(ULID known, ULID stamp) {
        return stamp.compareTo(known) > 0
               ? stamp
               : known;
    }
}
