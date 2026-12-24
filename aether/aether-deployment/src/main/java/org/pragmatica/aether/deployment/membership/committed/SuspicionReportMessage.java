// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.membership.committed;

import java.util.Set;

import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.ProtocolMessage;
import org.pragmatica.consensus.net.NoOfflineBuffering;
import org.pragmatica.messaging.StreamType;
import org.pragmatica.serialization.Codec;


/// One voter's suspicion report on the wire, wire tag 3153 of the membership-w1 reservation: the whole set of cores `sender`
/// holds failed, empty when it holds none or may not name any. The reporting node is the `sender`, which the transport
/// authenticates (a message must name its connection peer), so a node reports only for itself. `seq` orders the reports of one
/// sender, also across its restarts: the leader drops a report whose `seq` is not above the one it holds ([SuspicionTally]).
///
/// Never buffered for a peer without a live connection: delivered after a reconnect it would count from its arrival, and name a
/// node on a verdict that is no longer held. The next report replaces a lost one.
@Codec
public record SuspicionReportMessage(NodeId sender, long seq, Set<NodeId> suspected) implements ProtocolMessage, NoOfflineBuffering {
    public SuspicionReportMessage {
        suspected = Set.copyOf(suspected);
    }

    public static SuspicionReportMessage suspicionReportMessage(NodeId sender, long seq, Set<NodeId> suspected) {
        return new SuspicionReportMessage(sender, seq, suspected);
    }

    @Override
    public StreamType streamType() {
        return StreamType.KV;
    }
}
