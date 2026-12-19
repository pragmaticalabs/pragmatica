// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.dht.holder;

import org.pragmatica.dht.api.DelSeq;
import org.pragmatica.dht.api.GcStamp;
import org.pragmatica.dht.api.RingView;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Result;


/// The commit point of one partition's journal generation (dht.md section 5; C-D9B-2 G2, G6, G8, G9): anchor
/// `"dht/global/p<NNN>.ckpt"` (G2 names `dht/global/p<NNN>/ckpt`, which the frozen `AnchorName` refuses), version = `generation`. It holds the holder's scalars and view, and how long the snapshot
/// at the head of generation file `p<NNN>.<generation>.stamps` is: exactly `snapshotRecords` records ending at byte
/// `snapshotEnd`. The snapshot holds the live blocks with their stamps, the active tombstones, the uncollected delete
/// stamps and the retained peer prefixes; the records after `snapshotEnd` are the generation's tail. `collectedGcStamp`
/// is the full stamp (G8): the stale-put check compares `(authInc, gcEpoch)`. `pendingStampBumps` does not exist: BUMP
/// records and the snapshot's PUT stamps replace it.
///
/// **Only the newest version is ever read (G9).** An undecodable newest version is damage, with no fallback: after a
/// compaction switches appends to the new generation, acknowledged records live only there, so an older version would
/// silently drop them. The 7 older retained versions (8 in all) are forensic copies only, never read at boot.
///
/// Encoded with [JournalCodec]'s primitives ([JournalCodec#anchorValue]); its size depends on the view and is measured,
/// not assumed (`PartitionCheckpointAnchorTest`).
record PartitionCheckpointAnchor(long generation,
                                 long snapshotRecords,
                                 long snapshotEnd,
                                 RingView view,
                                 DelSeq appliedDelPrefix,
                                 DelSeq gcFloor,
                                 Option<GcStamp> collectedGcStamp) {
    static PartitionCheckpointAnchor partitionCheckpointAnchor(long generation,
                                                               long snapshotRecords,
                                                               long snapshotEnd,
                                                               RingView view,
                                                               DelSeq appliedDelPrefix,
                                                               DelSeq gcFloor,
                                                               Option<GcStamp> collectedGcStamp) {
        return new PartitionCheckpointAnchor(generation,
                                             snapshotRecords,
                                             snapshotEnd,
                                             view,
                                             appliedDelPrefix,
                                             gcFloor,
                                             collectedGcStamp);
    }

    /// The anchor of generation `generation` over `state`, whose snapshot is `snapshotRecords` records ending at
    /// `snapshotEnd`.
    static PartitionCheckpointAnchor partitionCheckpointAnchor(long generation,
                                                               long snapshotRecords,
                                                               long snapshotEnd,
                                                               HolderState state) {
        return partitionCheckpointAnchor(generation,
                                         snapshotRecords,
                                         snapshotEnd,
                                         state.view(),
                                         state.appliedDelPrefix(),
                                         state.gcFloor(),
                                         state.collectedGcStamp());
    }

    /// The anchor's value as the tier stores it.
    Result<byte[]> encoded() {
        return JournalCodec.anchorValue(this);
    }

    /// The anchor stored as version `version` with value `value`; refused when the value does not decode or names another
    /// generation than its version (a value copied onto another version's key). The decode failure's client text is
    /// embedded, never its message (#2108), which may carry a stack trace.
    static Result<PartitionCheckpointAnchor> decoded(long version, byte[] value) {
        return JournalCodec.anchor(value)
                           .mapError(cause -> HolderError.CheckpointDamaged.checkpointDamaged("anchor version " + version,
                                                                                              "undecodable: " + cause.clientMessage()))
                           .filter(HolderError.CheckpointDamaged.checkpointDamaged("anchor version " + version,
                                                                                   "the value names another generation"),
                                   anchor -> anchor.generation() == version);
    }
}
