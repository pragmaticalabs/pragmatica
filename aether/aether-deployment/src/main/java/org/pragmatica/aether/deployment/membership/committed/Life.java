// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.membership.committed;

import org.pragmatica.consensus.NodeId;


/// One life of a node: the model's `<<n, b>>`, a NodeId and the boot token its record was admitted with. Under
/// amendment A-2 a NodeId is admitted once, so a NodeId names one life; the boot token still fences the messages of a
/// process that is not the admitted one.
public record Life(NodeId node, long boot) {
    public static Life life(NodeId node, long boot) {
        return new Life(node, boot);
    }
}
