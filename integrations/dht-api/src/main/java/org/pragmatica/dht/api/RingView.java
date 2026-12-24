// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.dht.api;

import java.util.Set;

import org.pragmatica.consensus.NodeId;
import org.pragmatica.serialization.Codec;


/// One published view of a ring (DHT spec D-I9): who publishes it (`authInc`), its membership version (`ringEpoch`), the
/// sweep it belongs to (`gcEpoch`), the replication factor `rf`, the write quorum `cf`, and the nodes a write and a read
/// address. A sweep start republishes the same ring version at a higher `gcEpoch`.
///
/// The view sets are the members of the view, one set per ring (the model's view, DhtDataPlane.tla); the per-partition
/// placement over them is not part of this type. Whether a view may replace the current one is decided by
/// [RingViewStore#applyView], never here. The view sets are copied immutably by the canonical constructor, so a view never
/// changes after construction, whatever the caller does to the sets it passed in and whichever path built it.
@Codec
public record RingView(RingId ringId,
                       long authInc,
                       long ringEpoch,
                       long gcEpoch,
                       int rf,
                       int cf,
                       Set<NodeId> writeView,
                       Set<NodeId> readView) {
    public RingView {
        writeView = Set.copyOf(writeView);
        readView = Set.copyOf(readView);
    }

    public static RingView ringView(RingId ringId,
                                    long authInc,
                                    long ringEpoch,
                                    long gcEpoch,
                                    int rf,
                                    int cf,
                                    Set<NodeId> writeView,
                                    Set<NodeId> readView) {
        return new RingView(ringId, authInc, ringEpoch, gcEpoch, rf, cf, writeView, readView);
    }

    /// The membership version this view publishes.
    public RingVersion version() {
        return RingVersion.ringVersion(authInc, ringEpoch);
    }

    /// The sweep this view belongs to.
    public GcStamp gcStamp() {
        return GcStamp.gcStamp(authInc, gcEpoch);
    }
}
