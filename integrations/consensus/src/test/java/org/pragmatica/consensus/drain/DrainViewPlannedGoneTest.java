// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.consensus.drain;

import java.util.List;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.pragmatica.consensus.drain.DrainFixtures.A;
import static org.pragmatica.consensus.drain.DrainFixtures.B;
import static org.pragmatica.consensus.drain.DrainFixtures.end;
import static org.pragmatica.consensus.drain.DrainFixtures.open;
import static org.pragmatica.consensus.drain.DrainFixtures.view;

/// `plannedGone(N)` = `ends` holds N with COMPLETED, and its token is not KNOWN_DIFFERENT from `BootTokens.tokenOf(N)`
/// (r3:175); it keys on the cause, never on `authorized` (r5:211).
class DrainViewPlannedGoneTest {
    private static DrainView withEnds(DrainEnd... ends) {
        return view(1, List.of(), List.of(ends));
    }

    @Test
    void plannedGone_completedEndWithEqualToken_holds() {
        assertThat(withEnds(end(A, 7, EndCause.COMPLETED, true)).plannedGone(A, 7)).isTrue();
    }

    @Test
    void plannedGone_completedEndWithKnownDifferentToken_doesNotHold() {
        assertThat(withEnds(end(A, 7, EndCause.COMPLETED, true)).plannedGone(A, 8)).isFalse();
    }

    @Test
    void plannedGone_unknownTokenOnEitherSide_holds() {
        assertThat(withEnds(end(A, 0, EndCause.COMPLETED, true)).plannedGone(A, 8)).isTrue();
        assertThat(withEnds(end(A, 7, EndCause.COMPLETED, true)).plannedGone(A, 0)).isTrue();
    }

    @Test
    void plannedGone_keysOnTheCauseNotOnAuthorized() {
        assertThat(withEnds(end(A, 7, EndCause.COMPLETED, false)).plannedGone(A, 7)).isTrue();
    }

    @Test
    void plannedGone_everyCauseButCompleted_doesNotHold() {
        for (var cause : EndCause.values()) {
            if (cause != EndCause.COMPLETED) {
                assertThat(withEnds(end(A, 7, cause, true)).plannedGone(A, 7)).as(cause.name()).isFalse();
            }
        }
    }

    /// #3980 D2: an end recorded as COMPLETED_WITH_DATA_AT_RISK is not a clean planned departure, whatever its token or `authorized`.
    /// Mutation: `DrainEnd.plannedGoneFor` accepts the at-risk cause.
    @Test
    void plannedGone_dataAtRiskEnd_doesNotHold_forEitherAuthorizedFlag_orAnUnknownToken() {
        assertThat(withEnds(end(A, 7, EndCause.COMPLETED_WITH_DATA_AT_RISK, true)).plannedGone(A, 7)).isFalse();
        assertThat(withEnds(end(A, 7, EndCause.COMPLETED_WITH_DATA_AT_RISK, false)).plannedGone(A, 7)).isFalse();
        assertThat(withEnds(end(A, 0, EndCause.COMPLETED_WITH_DATA_AT_RISK, true)).plannedGone(A, 8)).isFalse();
    }

    @Test
    void plannedGone_anotherNodesEnd_doesNotHold() {
        assertThat(withEnds(end(B, 7, EndCause.COMPLETED, true)).plannedGone(A, 7)).isFalse();
    }

    @Test
    void plannedGone_openEntryOnly_doesNotHold() {
        assertThat(view(1, List.of(open(A, 7, true)), List.of()).plannedGone(A, 7)).isFalse();
    }

    @Test
    void plannedGone_oneMatchAmongSeveralEnds_holds() {
        var ends = withEnds(end(A, 3, EndCause.COMPLETED, true), end(A, 7, EndCause.CANCELLED, true), end(A, 9, EndCause.COMPLETED, true));

        assertThat(ends.plannedGone(A, 9)).isTrue();
    }
}
