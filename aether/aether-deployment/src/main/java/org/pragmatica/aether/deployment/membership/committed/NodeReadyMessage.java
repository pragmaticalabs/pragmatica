// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.membership.committed;

import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.ProtocolMessage;
import org.pragmatica.messaging.StreamType;
import org.pragmatica.serialization.Codec;


/// Lane L7c (C-L5A-1): a node's `NodeReady` on the wire, wire tag 3152 of the membership-w1 reservation. It carries the
/// core message verbatim: the life (`sender`, `boot`) and the record epoch `ep` the node applied. The reporting node is
/// the `sender`, which the transport authenticates (a message must name its connection peer), so a node reports only its
/// own life. The leader hands [#nodeReady()] to the membership step, whose `isCurrentAdmittedLife` refuses a stale or
/// duplicate one.
@Codec
public record NodeReadyMessage(NodeId sender, long boot, long ep) implements ProtocolMessage {
    public static NodeReadyMessage nodeReadyMessage(Input.NodeReady ready) {
        return new NodeReadyMessage(ready.from(), ready.boot(), ready.ep());
    }

    /// The core message this carries, as the leader's step reads it.
    public Input.NodeReady nodeReady() {
        return Input.NodeReady.nodeReady(sender, boot, ep);
    }

    @Override
    public StreamType streamType() {
        return StreamType.KV;
    }
}
