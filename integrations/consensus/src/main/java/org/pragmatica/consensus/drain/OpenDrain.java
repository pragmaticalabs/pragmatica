// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.consensus.drain;

import org.pragmatica.consensus.NodeId;
import org.pragmatica.lang.Option;
import org.pragmatica.serialization.Codec;


/// An open entry of the drain ledger: a drain of `target`, accepted as `acceptId`.
///
/// - `processToken` — the target process the entry is bound to; 0 means unknown (compare through [TokenCompare]).
/// - `origin` — the route the entry entered by.
/// - `started` — the head's drain was authorized to run.
/// - `reported` — the instance pair the authorizing pong carried; none until then, or when the process reported none.
/// - `incarnation` — the life of `target` (the membership view's incarnation) the entry was opened against, fixed at ACCEPT; 0 means unknown.
///   A terminal fact of life L ends only an entry of life L or earlier.
@Codec
public record OpenDrain(NodeId target,
                        AcceptId acceptId,
                        long processToken,
                        Origin origin,
                        boolean started,
                        Option<ReportedInstance> reported,
                        long incarnation) {
    public static OpenDrain openDrain(NodeId target,
                                      AcceptId acceptId,
                                      long processToken,
                                      Origin origin,
                                      boolean started,
                                      Option<ReportedInstance> reported,
                                      long incarnation) {
        return new OpenDrain(target, acceptId, processToken, origin, started, reported, incarnation);
    }
}
