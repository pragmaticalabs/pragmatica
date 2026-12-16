// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.consensus.drain;

import org.junit.jupiter.api.Test;
import org.pragmatica.lang.Option;

import static org.assertj.core.api.Assertions.assertThat;
import static org.pragmatica.consensus.drain.DrainFixtures.A;
import static org.pragmatica.consensus.drain.DrainFixtures.end;
import static org.pragmatica.consensus.drain.DrainFixtures.open;

/// Shapes the later packages build on: the enums end in the wire sentinel, `OpenDrain` carries `reported`, `DrainEnd`
/// carries `authorized`, `ReportedInstance` refuses a blank part.
class DrainTypesShapeTest {
    @Test
    void endCause_carriesTheSixCausesThenTheSentinelLast() {
        assertThat(EndCause.values()).containsExactly(EndCause.COMPLETED, EndCause.CANCELLED, EndCause.SUPERSEDED,
                                                      EndCause.TERMINATED, EndCause.ATTESTED, EndCause.COMPLETED_WITH_DATA_AT_RISK,
                                                      EndCause.UNKNOWN);
    }

    @Test
    void origin_carriesTheFourOriginsThenTheSentinelLast() {
        assertThat(Origin.values()).containsExactly(Origin.OPERATOR, Origin.SHUTDOWN, Origin.REPLACEMENT, Origin.MANAGER, Origin.UNKNOWN);
    }

    @Test
    void openDrain_carriesReported() {
        var instance = ReportedInstance.reportedInstance("aws", "i-1").unwrap();

        assertThat(open(A, 7, true).reported()).isEqualTo(Option.none());
        assertThat(OpenDrain.openDrain(A, open(A, 7, true).acceptId(), 7, Origin.MANAGER, true, Option.some(instance), 0L).reported())
            .isEqualTo(Option.some(instance));
    }

    @Test
    void drainEnd_carriesAuthorized() {
        assertThat(end(A, 7, EndCause.COMPLETED, true).authorized()).isTrue();
        assertThat(end(A, 7, EndCause.COMPLETED, false).authorized()).isFalse();
    }

    @Test
    void reportedInstance_blankKindOrIdIsRefused() {
        assertThat(ReportedInstance.reportedInstance("aws", "i-1").isSuccess()).isTrue();
        assertThat(ReportedInstance.reportedInstance(" ", "i-1").isFailure()).isTrue();
        assertThat(ReportedInstance.reportedInstance("aws", "").isFailure()).isTrue();
    }
}
