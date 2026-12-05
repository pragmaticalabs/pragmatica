// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.consensus.drain;

import java.util.List;

import org.pragmatica.consensus.NodeId;
import org.pragmatica.lang.Option;
import org.pragmatica.serialization.Codec;


/// The drain ledger as the leader stamped it at `revision`: the open entries in queue order, and the ends.
/// Lists are copied on construction, so a held view is safe to share between threads.
@Codec
public record DrainView(long revision, List<OpenDrain> queue, List<DrainEnd> ends) {
    public DrainView {
        queue = List.copyOf(queue);
        ends = List.copyOf(ends);
    }

    public static DrainView drainView(long revision, List<OpenDrain> queue, List<DrainEnd> ends) {
        return new DrainView(revision, queue, ends);
    }

    /// True iff `other` carries the same `queue` and `ends`, whatever its revision.
    public boolean sameContent(DrainView other) {
        return queue.equals(other.queue) && ends.equals(other.ends);
    }

    /// The target of the delivered drain, `queue.get(0)` (r2:50): absent when the queue is empty. Started or not: the delivered
    /// head counts (CTO ruling (b), r2:157).
    public Option<NodeId> head() {
        return queue.isEmpty()
               ? Option.none()
               : Option.some(queue.getFirst().target());
    }

    /// `node` left by a planned drain: `ends` holds a COMPLETED end of it whose token is not KNOWN_DIFFERENT from
    /// `currentToken`, the token the caller reads from `BootTokens.tokenOf(node)`.
    public boolean plannedGone(NodeId node, long currentToken) {
        return ends.stream()
                   .anyMatch(end -> end.plannedGoneFor(node, currentToken));
    }
}
