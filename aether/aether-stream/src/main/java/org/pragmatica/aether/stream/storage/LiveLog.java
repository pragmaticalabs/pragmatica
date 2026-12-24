// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.stream.storage;

import org.pragmatica.storage.AppendLog;


/// The open log of a partition and its sealed side, as ONE immutable value: a restart replaces both, so a reader that takes it once never
/// pairs the log of one incarnation with the extent of another.
///
/// A restart opens the log anew, and a new [AppendLog] counts its writes and its cuts from the start. `seqBase` and
/// `generationBase` are what the logs before it reached, so the write sequences and the cut generation of the partition never go
/// back. `restarting` is set from before a restart's first durable write until the restart is complete; the mark of the
/// extent is set with it and outlives it.
record LiveLog(AppendLog log, SealedExtent extent, long seqBase, long generationBase, boolean restarting) {
    private static final long CUT = 2;

    static LiveLog liveLog(AppendLog log, SealedExtent extent) {
        return new LiveLog(log, extent, 0L, 0L, false);
    }

    LiveLog withExtent(SealedExtent next) {
        return new LiveLog(log, next, seqBase, generationBase, restarting);
    }

    LiveLog restartBegun(LogMark mark) {
        return new LiveLog(log, extent.marked(mark), seqBase, generationBase, true);
    }

    /// The partition after a restart: `next` is its log, `lastWriteSeq` the last write sequence given out before. The generation
    /// goes up by a whole cut, 2, also where the discard cut nothing.
    LiveLog restarted(AppendLog next, SealedExtent emptied, long lastWriteSeq) {
        return new LiveLog(next, emptied, lastWriteSeq, generation() + CUT, false);
    }

    long generation() {
        return generationBase + log.cutGeneration();
    }

    long nextOffset() {
        return Math.max(log.lastOffset(), extent.sealedEnd()) + 1;
    }

    /// Whether this says something else about the data than `seen` did.
    boolean movedOnFrom(LiveLog seen) {
        return log != seen.log || restarting != seen.restarting || extent.movedOnFrom(seen.extent);
    }
}
