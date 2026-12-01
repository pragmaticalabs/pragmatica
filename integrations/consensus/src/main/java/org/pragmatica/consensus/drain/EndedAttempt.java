// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.consensus.drain;

import org.pragmatica.consensus.NodeId;
import org.pragmatica.serialization.Codec;


/// The ended-attempt marker of a target (#3413 G40, which replaced the G39.2a end-shaped marker): an END that named attempt `acceptId` found
/// no open entry carrying it, so a later ACCEPT of that attempt is refused. It is not a [DrainEnd]: no entry left, so it records no cause
/// and never touches the target's end record. The ledger holds every attempt ended for a target, never one slot (#3413 G44): a second attempt's
/// marker does not replace the first's, and no step drops one.
@Codec
public record EndedAttempt(NodeId target, AcceptId acceptId) {
    public static EndedAttempt endedAttempt(NodeId target, AcceptId acceptId) {
        return new EndedAttempt(target, acceptId);
    }
}
