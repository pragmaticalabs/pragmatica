// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.cluster.node;

import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;
import java.util.stream.Stream;

import org.pragmatica.cluster.state.kvstore.IncarnationTag;
import org.pragmatica.consensus.rabia.CorrelationId;
import org.pragmatica.consensus.rabia.SubmissionIds;
import org.pragmatica.lang.Unit;
import org.pragmatica.utility.ULID;


/// Under which cluster incarnation each submission of this node was minted (#4334).
///
/// A retry carries the tag of its first attempt, also after this node installed another cluster's content. Nothing is kept per submission:
/// every change of the content's tag is kept with a stamp minted when the change was observed, and a submission's own stamp tells which tag
/// was in force. The change is observed before a mint ([ForwardingClusterNode#submissionIds()]), so an id minted after it is above that stamp.
/// An id minted between the change and its observation gets the older tag: it is refused once, never admitted wrongly.
final class MintedTags {
    private final Supplier<IncarnationTag> contentTag;

    /// Newest first; one entry per incarnation this process has seen.
    private final AtomicReference<List<Era>> eras = new AtomicReference<>(List.of(Era.era(ULID.NIL, IncarnationTag.NONE)));

    private record Era(ULID since, IncarnationTag tag) {
        static Era era(ULID since, IncarnationTag tag) {
            return new Era(since, tag);
        }

        boolean covers(ULID stamp) {
            return stamp.compareTo(since) >= 0;
        }
    }

    private MintedTags(Supplier<IncarnationTag> contentTag) {
        this.contentTag = contentTag;
    }

    static MintedTags mintedTags(Supplier<IncarnationTag> contentTag) {
        return new MintedTags(contentTag);
    }

    /// Notes the content's tag if it changed. The known tags are read before the content's, so a slower observer never records an older tag
    /// over a newer one.
    Unit observe(SubmissionIds ids) {
        eras.updateAndGet(known -> withCurrent(known, ids));

        return Unit.unit();
    }

    /// An id without a stamp cannot be placed and gets the oldest tag, so no later incarnation admits it.
    IncarnationTag tagOf(CorrelationId submissionId) {
        var stamp = submissionId.stamp().or(ULID.NIL);

        return eras.get()
                   .stream()
                   .filter(era -> era.covers(stamp))
                   .findFirst()
                   .map(Era::tag)
                   .orElse(IncarnationTag.NONE);
    }

    private List<Era> withCurrent(List<Era> known, SubmissionIds ids) {
        var current = contentTag.get();

        return known.getFirst()
                    .tag()
                    .equals(current)
               ? known
               : preceded(Era.era(boundary(ids), current), known);
    }

    /// Above every id minted so far, by `ids` or by [CorrelationId#randomCorrelationId()]: the two sources are not ordered against each other,
    /// so the higher of their next stamps is taken, and `ids` continues above it.
    private static ULID boundary(SubmissionIds ids) {
        var processWide = ULID.monotonicUlid();
        var since = ids.next().stamp().filter(own -> own.compareTo(processWide) > 0).or(processWide);

        ids.raiseTo(since);

        return since;
    }

    private static List<Era> preceded(Era newest, List<Era> known) {
        return Stream.concat(Stream.of(newest),
                             known.stream())
                     .toList();
    }
}
