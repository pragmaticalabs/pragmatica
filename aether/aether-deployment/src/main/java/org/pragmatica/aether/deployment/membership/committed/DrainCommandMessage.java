// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.membership.committed;

import org.pragmatica.aether.deployment.membership.committed.NodeDrainGate.DrainInput;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.ProtocolMessage;
import org.pragmatica.messaging.StreamType;
import org.pragmatica.serialization.Codec;


/// Lane L6b (C-L6B-1): the leader's `DrainCommand` on the wire, a direct message from `sender` (the leader) to `to` (the
/// commanded node), wire tag 3150 of the membership-w1 reservation. It carries the core command verbatim: the life
/// (`to`, `boot`), the record epoch `ep`, the drain sequence `drainSeq` and the GLOBAL ring epoch `ringEp` the leader read
/// at issue (C-L5B-3 am.2). The node hands [#command()] to its `NodeDrainRunner`, whose gate drops a stale or duplicate
/// one. Unarmed until lane L7: no production code sends or routes it.
@Codec
public record DrainCommandMessage(NodeId sender, NodeId to, long boot, long ep, long drainSeq, long ringEp) implements ProtocolMessage {
    public static DrainCommandMessage drainCommandMessage(NodeId sender, DrainInput.DrainCommand command) {
        return new DrainCommandMessage(sender,
                                       command.to(),
                                       command.boot(),
                                       command.ep(),
                                       command.drainSeq(),
                                       command.ringEp());
    }

    /// The core command this message carries, as the node's gate reads it.
    public DrainInput.DrainCommand command() {
        return DrainInput.DrainCommand.drainCommand(to, boot, ep, drainSeq, ringEp);
    }

    @Override
    public StreamType streamType() {
        return StreamType.KV;
    }
}
