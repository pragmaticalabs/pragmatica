// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.slice.kvstore;

import java.util.List;
import java.util.Set;

import org.pragmatica.aether.slice.kvstore.AetherValue.DrainLedger;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.drain.DrainEnd;
import org.pragmatica.consensus.drain.EndCause;
import org.pragmatica.consensus.drain.OpenDrain;

import static java.util.stream.Collectors.toSet;


/// #3413 P5c, ruling G32: the ONE table of how an entry may leave a drain ledger's `queue`, restated from the r5 section 2.1 table. Every
/// entry that leaves `queue` must appear in `ends` with a [DrainEnd] whose (started, cause, authorized) is a row of [#ADMISSIBLE]. The table
/// carries `authorized == started` (r5:189) in its rows: a started entry is ended authorized, an unstarted one unauthorized. A started entry
/// ends COMPLETED (E1), TERMINATED (E4), ATTESTED (E5) or CANCELLED (E3); an unstarted one COMPLETED, TERMINATED, ATTESTED, SUPERSEDED (E2) or
/// CANCELLED. [EndCause#UNKNOWN] is in no row. Limits (G32): the table cannot check an end's evidence, nor that a started CANCELLED entry is a
/// worker, because the entry does not carry it.
public interface DrainEndTable {
    /// One admissible way to leave the queue: the entry's `started` flag at the dequeue, the end's cause, and the end's `authorized` flag.
    record Step(boolean started, EndCause cause, boolean authorized) {
        public static Step step(boolean started, EndCause cause, boolean authorized) {
            return new Step(started, cause, authorized);
        }
    }

    Set<Step> ADMISSIBLE = Set.of(Step.step(true, EndCause.COMPLETED, true),
                                  Step.step(true, EndCause.TERMINATED, true),
                                  Step.step(true, EndCause.ATTESTED, true),
                                  Step.step(true, EndCause.CANCELLED, true),
                                  Step.step(false, EndCause.COMPLETED, false),
                                  Step.step(false, EndCause.TERMINATED, false),
                                  Step.step(false, EndCause.ATTESTED, false),
                                  Step.step(false, EndCause.SUPERSEDED, false),
                                  Step.step(false, EndCause.CANCELLED, false));

    /// True iff every entry of `previous.queue` that is no longer in `next.queue` has an end in `next.ends` that is a row of [#ADMISSIBLE].
    static boolean admitsStep(DrainLedger previous, DrainLedger next) {
        var staying = next.queue().stream().map(OpenDrain::target).collect(toSet());

        return previous.queue()
                       .stream()
                       .filter(entry -> hasLeft(entry, staying))
                       .allMatch(entry -> endedLegally(entry,
                                                       next.ends()));
    }

    private static boolean hasLeft(OpenDrain entry, Set<NodeId> staying) {
        return ! staying.contains(entry.target());
    }

    private static boolean endedLegally(OpenDrain entry, List<DrainEnd> ends) {
        return ends.stream()
                   .anyMatch(end -> closes(end, entry));
    }

    private static boolean closes(DrainEnd end, OpenDrain entry) {
        return end.target()
                  .equals(entry.target())
               && end.acceptId()
                     .equals(entry.acceptId())
               && ADMISSIBLE.contains(Step.step(entry.started(), end.cause(), end.authorized()));
    }
}
