// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.membership.committed;

import org.pragmatica.consensus.NodeId;


/// A ring's push-lease fence (the model's `ringFenceHolder[r]` record): the deposed drain head whose push lease must
/// expire before the next head is commanded. The drain actions (lane L3b) arm and clear it; [RingDrainQueue] reads it.
public record FenceRecord(NodeId node, long boot, long drainSeq) {
    public static FenceRecord fenceRecord(NodeId node, long boot, long drainSeq) {
        return new FenceRecord(node, boot, drainSeq);
    }
}
