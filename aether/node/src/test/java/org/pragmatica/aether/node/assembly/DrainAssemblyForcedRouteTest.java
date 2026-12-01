// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.node.assembly;

import java.util.List;

import org.pragmatica.aether.artifact.Artifact;
import org.pragmatica.aether.slice.kvstore.AetherKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.SliceObservedKey;
import org.pragmatica.aether.slice.kvstore.AetherValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.Generation;
import org.pragmatica.aether.slice.kvstore.AetherValue.ProcessIncarnation;
import org.pragmatica.aether.slice.kvstore.AetherValue.SliceObservedState;
import org.pragmatica.aether.slice.kvstore.AetherValue.SliceObservedValue;
import org.pragmatica.aether.slice.kvstore.SliceRowSource;
import org.pragmatica.cluster.state.kvstore.KVCommand;
import org.pragmatica.cluster.state.kvstore.KVStore;
import org.pragmatica.cluster.state.kvstore.StructuredKey;
import org.pragmatica.lang.Option;

import org.junit.jupiter.api.Test;

import static org.pragmatica.aether.node.assembly.LedgerIssuerHarness.A;
import static org.pragmatica.aether.node.assembly.LedgerIssuerHarness.BOUND;
import static org.pragmatica.aether.node.assembly.LedgerIssuerHarness.queueTargets;
import static org.assertj.core.api.Assertions.assertThat;

/// #3413 P11a G37 (lane-2 survivor da02): [DrainAssembly#drainPort] builds TWO sinks over the one writer, the operator's plain request judging
/// the slice floor and the forced request (#1720) taking the floor as held. Over a real writer, a roster with a slice row and a target that is
/// the only ACTIVE host of its slice: the plain request is refused and commits nothing, the forced request is admitted. Red when the forced
/// route is wired to the plain sink (the floor is judged for the forced request too), or the plain route to the forced one.
class DrainAssemblyForcedRouteTest {
    private static final Artifact ARTIFACT = Artifact.artifact("org.example:orders:1.0.0").unwrap();

    @Test
    void forcedRequest_pastAFloorBreach_isAdmitted_theOperatorsPlainRequestIsRefused() {
        var h = new LedgerIssuerHarness();

        h.admitted(A, 7L);
        h.topologyDrains();
        soleActiveHost(h);
        var port = DrainAssembly.drainPort(h.writer(), h.fsm, rosterWithSliceRows(h));

        var plain = port.request(A).await(BOUND);

        assertThat(plain.isFailure()).as("da02: the plain request is judged against the slice floor, was " + plain).isTrue();
        assertThat(queueTargets(h.ledger())).as("a refused request commits nothing").isEmpty();
        var forced = port.requestForced(A).await(BOUND);
        assertThat(forced.isSuccess()).as("da02: the forced request takes the floor as held, was " + forced).isTrue();
        assertThat(queueTargets(h.ledger())).as("the forced request's entry is in the ledger").containsExactly(A);
    }

    @SuppressWarnings("unchecked")
    private static DrainRoster rosterWithSliceRows(LedgerIssuerHarness h) {
        return DrainRoster.drainRoster(() -> h.voters,
                                       () -> Option.some(h.fsm),
                                       (KVStore<AetherKey, AetherValue>)(KVStore<?, ?>) h.store,
                                       () -> Option.some(SliceRowSource.observed(_ -> 0L)));
    }

    private static void soleActiveHost(LedgerIssuerHarness h) {
        var row = new SliceObservedValue(SliceObservedState.ACTIVE,
                                         1L,
                                         new Generation(1L, 1L),
                                         new ProcessIncarnation(1L, 0L),
                                         Option.none(),
                                         false,
                                         0,
                                         List.of(),
                                         0L);
        KVCommand<StructuredKey> put = new KVCommand.Put<StructuredKey, Object>(SliceObservedKey.sliceObservedKey(A, ARTIFACT), row);

        h.store.process(h.store.createBatch(List.of(put)));
    }
}
