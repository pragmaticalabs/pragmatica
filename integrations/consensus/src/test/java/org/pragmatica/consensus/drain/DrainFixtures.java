// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.consensus.drain;

import java.util.List;
import java.util.UUID;

import org.pragmatica.consensus.NodeId;
import org.pragmatica.lang.Option;

/// Builders shared by the drain type tests.
final class DrainFixtures {
    static final NodeId A = NodeId.nodeId("a").unwrap();
    static final NodeId B = NodeId.nodeId("b").unwrap();

    private DrainFixtures() {}

    static AcceptId acceptIdOf(NodeId target) {
        return AcceptId.acceptId(UUID.nameUUIDFromBytes(target.id().getBytes()));
    }

    static OpenDrain open(NodeId target, long token, boolean started) {
        return OpenDrain.openDrain(target, acceptIdOf(target), token, Origin.OPERATOR, started, Option.none(), 0L);
    }

    static DrainEnd end(NodeId target, long token, EndCause cause, boolean authorized) {
        return DrainEnd.drainEnd(target, acceptIdOf(target), token, cause, authorized, 0L);
    }

    static DrainView view(long revision, List<OpenDrain> queue, List<DrainEnd> ends) {
        return DrainView.drainView(revision, queue, ends);
    }
}
