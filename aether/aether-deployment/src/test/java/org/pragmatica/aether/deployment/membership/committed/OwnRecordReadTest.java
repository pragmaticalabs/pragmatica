// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.membership.committed;

import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import org.pragmatica.lang.Promise;

import org.junit.jupiter.api.Test;

import static org.pragmatica.aether.deployment.membership.committed.NodeSideFixture.N;
import static org.pragmatica.lang.io.TimeSpan.timeSpan;
import static org.assertj.core.api.Assertions.assertThat;

/// #4271: the consensus-ordered read of a core's own record.
class OwnRecordReadTest {
    /// A read whose slot is never decided gets no answer from the engine. The read ends by its own bound; otherwise it stays in
    /// flight and the gate, which has one read per closing in flight, never reads again.
    @Test
    void readThatConsensusNeverAnswers_failsAfterItsTimeout() throws InterruptedException {
        var undecided = Promise.<List<Object>>promise();
        var failed = new CountDownLatch(1);

        OwnRecordRead.consensusRead(N, timeSpan(50).millis(), _ -> undecided)
                     .read()
                     .onFailure(_ -> failed.countDown());

        assertThat(failed.await(10, TimeUnit.SECONDS)).as("the read ended without an answer").isTrue();
    }
}
