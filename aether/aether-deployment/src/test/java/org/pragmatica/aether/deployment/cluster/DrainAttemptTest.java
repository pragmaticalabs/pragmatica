// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.cluster;

import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.pragmatica.consensus.drain.AcceptId;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Unit;

import static org.assertj.core.api.Assertions.assertThat;

/// G37: the attempt's AcceptId is minted once where the attempt is put and carried by every record derived from it. The raise of an eviction to a
/// drain (`ClusterTopologyManagerRecord#raiseToDrain`) is `withKind(..).withReason(..)`; the raised entry's id has no reader today (a DRAIN entry
/// is never handed over), so it is pinned here, on the derivation itself, where the invariant lives.
class DrainAttemptTest {
    private final AcceptId id = AcceptId.acceptId(UUID.randomUUID());
    private final Promise<Unit> outcome = Promise.promise();
    private final DrainAttempt eviction = DrainAttempt.drainAttempt(DrainAttempt.Kind.EVICTION, Option.none(), 4L, 9L, id, outcome);

    @Test
    void withReason_changesOnlyTheReason() {
        var derived = eviction.withReason(DrainReason.OPERATOR_COMMAND);

        assertThat(derived.reason()).isEqualTo(Option.some(DrainReason.OPERATOR_COMMAND));
        assertThat(derived.acceptId()).as("the attempt keeps its one id").isEqualTo(id);
        assertThat(derived.kind()).isEqualTo(DrainAttempt.Kind.EVICTION);
        assertThat(derived.epoch()).isEqualTo(4L);
        assertThat(derived.seq()).isEqualTo(9L);
        assertThat(derived.outcome()).isSameAs(outcome);
    }

    @Test
    void withKind_changesOnlyTheKind() {
        var derived = eviction.withKind(DrainAttempt.Kind.DRAIN);

        assertThat(derived.kind()).isEqualTo(DrainAttempt.Kind.DRAIN);
        assertThat(derived.acceptId()).as("the attempt keeps its one id").isEqualTo(id);
        assertThat(derived.reason()).isEqualTo(Option.none());
        assertThat(derived.epoch()).isEqualTo(4L);
        assertThat(derived.seq()).isEqualTo(9L);
        assertThat(derived.outcome()).isSameAs(outcome);
    }
}
