// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.consensus.drain;

import org.pragmatica.consensus.NodeId;
import org.pragmatica.serialization.Codec;


/// The highest dead life of a node (#3413 G44): the node's life `incarnation` ended (a terminal fact, DEAD), so an ACCEPT for that life or an
/// earlier one is refused. The ledger holds at most one per target and the value only grows; it is independent of any entry, so a death
/// recorded while no entry of the node was open still refuses the ACCEPT that was admitted before it and committed after it. It is not a
/// [DrainEnd]: no entry left, so it records no cause and never touches the target's end record.
@Codec
public record DeadLife(NodeId target, long incarnation) {
    public static DeadLife deadLife(NodeId target, long incarnation) {
        return new DeadLife(target, incarnation);
    }
}
