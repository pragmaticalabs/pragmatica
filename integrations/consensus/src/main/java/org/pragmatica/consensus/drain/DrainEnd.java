// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.consensus.drain;

import org.pragmatica.consensus.NodeId;
import org.pragmatica.serialization.Codec;


/// The record that an entry left the queue, and why.
///
/// - `authorized` — the entry was the started head at the dequeue; false for a drain that ran outside the queue's ordering.
/// - `incarnation` — the life of `target` this end is about: the life of the entry it closes, or for a terminal fact (TERMINATED) the life the
///   fact names, never below the entry's. An ACCEPT is refused for a target only when its life is at or below this one. 0 means unknown.
@Codec
public record DrainEnd(NodeId target,
                       AcceptId acceptId,
                       long processToken,
                       EndCause cause,
                       boolean authorized,
                       long incarnation) {
    public static DrainEnd drainEnd(NodeId target,
                                    AcceptId acceptId,
                                    long processToken,
                                    EndCause cause,
                                    boolean authorized,
                                    long incarnation) {
        return new DrainEnd(target, acceptId, processToken, cause, authorized, incarnation);
    }

    /// True iff this end is `node`'s own COMPLETED end and its token is not KNOWN_DIFFERENT from `currentToken`.
    /// Keys on the cause, never on `authorized`.
    boolean plannedGoneFor(NodeId node, long currentToken) {
        return cause == EndCause.COMPLETED
               && target.equals(node)
               && TokenCompare.compare(processToken, currentToken) != TokenCompare.KNOWN_DIFFERENT;
    }
}
