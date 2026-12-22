// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.cluster.fsm2;

import org.pragmatica.aether.slice.kvstore.AetherValue.IncarnationPair;
import org.pragmatica.aether.slice.kvstore.AetherValue.NodeDepartureValue;
import org.pragmatica.lang.Option;

/// #4226 I-ID: the one comparison of incarnations. Every comparison site of the reap chain, TR/RU, CPR and NRW asks [#sameIncarnation] of the
/// pair decided once and carried, never a raw epoch or a raw pair `equals` (`IncarnationPredicateTest` pins its callers).
public sealed interface Incarnations {
    /// C-4226-R5a: the same incarnation is an equal admission epoch AND no positive evidence of a different process (`Admission`, R-2.11 / C8:
    /// both tokens known and unequal). A late token (the decided pair's token unknown, the token now known) is the same incarnation.
    static boolean sameIncarnation(IncarnationPair decided, IncarnationPair now) {
        return decided.epoch() == now.epoch() && !Admission.admission(decided.process())
                                                           .isDifferentProcessFrom(now.process());
    }

    /// The pair a record names: its epoch and process; an absent record is epoch 0 with the unknown process, as `Departures.epochOf` counts it.
    static IncarnationPair pairOf(Option<NodeDepartureValue> record) {
        return IncarnationPair.incarnationPair(Departures.epochOf(record),
                                               record.map(NodeDepartureValue::process)
                                                     .or(Admission.UNKNOWN.process()));
    }

    record unused() implements Incarnations {}
}
