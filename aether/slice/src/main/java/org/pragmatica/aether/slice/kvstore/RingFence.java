// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.slice.kvstore;

import org.pragmatica.consensus.NodeId;
import org.pragmatica.serialization.Codec;


/// The push-lease fence of one ring (membership A-6): the drain head whose push lease a head timeout deposed, named by its
/// process life (`nodeId`, `bootToken`) and its place in the ring's drain order (`drainSeq`). Committed in
/// [AetherValue.RingStateValue] from the head timeout until the promotion after the lease wait, so a leader that activates
/// while it is set waits one full push-lease window before promoting the next head.
///
/// No invariant of its own: the fields are copied from the deposed head's committed node record by the one writer,
/// `MembershipSlice`.
@Codec
public record RingFence(NodeId nodeId, BootToken bootToken, long drainSeq) {
    public static RingFence ringFence(NodeId nodeId, BootToken bootToken, long drainSeq) {
        return new RingFence(nodeId, bootToken, drainSeq);
    }
}
