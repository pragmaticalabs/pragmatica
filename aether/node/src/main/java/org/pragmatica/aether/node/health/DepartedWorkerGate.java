// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.node.health;

import java.util.function.Predicate;

import org.pragmatica.aether.slice.kvstore.AetherValue.DepartureCause;
import org.pragmatica.aether.slice.kvstore.AetherValue.DepartureState;
import org.pragmatica.aether.slice.kvstore.AetherValue.NodeDepartureValue;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.lang.Functions.Fn1;
import org.pragmatica.lang.Option;


/// The workers a core neither pings nor answers (#4678): those whose departure record, as this core has applied it, reads DEPARTED. Such a
/// worker's instances are already being replaced, and it stops its own only once no core has contacted it for `core_absence`.
///
/// The rule is for workers only: a core is never gated, because its peers need its pings and pongs whatever its departure record says.
/// A node whose role is unknown counts as a worker, so a worker missing from this core's membership view is gated while its record stands.
/// The leader removes the record, or admits the worker over it, only once `workerStopBound` has passed since it saw the record committed, unless
/// the same process counts again. So the gate stays shut long enough for the worker's fence, on every core that applies the record in time.
///
/// `SELF_SHUTDOWN` is not gated: that worker acknowledged its drain and ends by its own drain timer, and a fence in between would cut the
/// drain short. A record without a cause is gated.
public record DepartedWorkerGate(Fn1<Option<NodeDepartureValue>, NodeId> departure, Predicate<NodeId> isCore) implements Predicate<NodeId> {
    public static DepartedWorkerGate departedWorkerGate(Fn1<Option<NodeDepartureValue>, NodeId> departure,
                                                        Predicate<NodeId> isCore) {
        return new DepartedWorkerGate(departure, isCore);
    }

    @Override
    public boolean test(NodeId node) {
        return departure.apply(node)
                        .filter(DepartedWorkerGate::isGated)
                        .isPresent() && !isCore.test(node);
    }

    private static boolean isGated(NodeDepartureValue departure) {
        return departure.state() == DepartureState.DEPARTED && !endsByItsOwnDrain(departure);
    }

    private static boolean endsByItsOwnDrain(NodeDepartureValue departure) {
        return departure.cause()
                        .filter(cause -> cause == DepartureCause.SELF_SHUTDOWN)
                        .isPresent();
    }
}
