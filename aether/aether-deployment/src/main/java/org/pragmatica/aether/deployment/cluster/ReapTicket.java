// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.cluster;

import java.util.function.Supplier;

import org.pragmatica.consensus.NodeId;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Unit;


/// The right to ask the provider to terminate `node` once (#4284, design-4226 2.1, C-4226-R2). A ticket is minted only by
/// [IncarnationGate#decide] or [IncarnationGate#baseline], which read `tenure` and `incarnation` under the gate's monitor; there is no
/// ungated ticket, so every terminate passes the gate's comparison in [#issue]. Java access cannot confine the record's constructor to the
/// gate; the mint-site count (design 2.2, P1c) is what pins the minting sites.
///
/// `decided` is the decided incarnation pair every later read of the chain compares against (I-ID). P1 passes none; `Unit` is a placeholder
/// that `IncarnationPair` (P2, aether/slice) replaces when it lands on this branch.
public record ReapTicket(NodeId node, long tenure, long incarnation, Option<Unit> decided, IncarnationGate gate) {
    static ReapTicket reapTicket(NodeId node,
                                 long tenure,
                                 long incarnation,
                                 Option<Unit> decided,
                                 IncarnationGate gate) {
        return new ReapTicket(node, tenure, incarnation, decided, gate);
    }

    /// Runs `call` inside the gate's monitor only if this ticket's tenure and incarnation are still the gate's; otherwise answers the
    /// gate's typed refusal without calling. `call` is the provider terminate of an instance resolved before this point.
    public Promise<Unit> issue(Supplier<Promise<Unit>> call) {
        return gate.issue(this, call);
    }
}
