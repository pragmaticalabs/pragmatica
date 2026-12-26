// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.api;

import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import org.apache.logging.log4j.Level;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.pragmatica.aether.http.security.SecurityError;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.testlogging.LogCapture;

import static org.assertj.core.api.Assertions.assertThat;

class ForwardedKeyRefusalsTest {
    private static final NodeId SENDER = NodeId.nodeId("node-sender").unwrap();
    private static final NodeId OTHER_SENDER = NodeId.nodeId("node-other").unwrap();

    private final AtomicLong nanos = new AtomicLong(1);
    private final ForwardedKeyRefusals refusals = ForwardedKeyRefusals.forwardedKeyRefusals(nanos::get);
    private LogCapture capture;

    @BeforeEach
    void setUp() {
        capture = LogCapture.capture(ForwardedKeyRefusals.class, Level.WARN, false);
    }

    @AfterEach
    void tearDown() {
        capture.close();
    }

    @Test
    void report_withinOneMinute_writesOneLinePerSender_andTheNextLineCountsTheRest() {
        refuse(SENDER, "req-1");
        refuse(SENDER, "req-2");
        advanceSeconds(59);
        refuse(SENDER, "req-3");
        assertThat(capture.messages()).hasSize(1);

        advanceSeconds(1);
        refuse(SENDER, "req-4");

        assertThat(capture.messages()).hasSize(2);
        assertThat(capture.messages().getFirst()).contains("req-1", "node-sender", " 0 more refused");
        assertThat(capture.messages().getLast()).contains("req-4", "node-sender", " 2 more refused");
    }

    @Test
    void report_ofOneSender_doesNotSilenceAnother() {
        refuse(SENDER, "req-1");
        refuse(OTHER_SENDER, "req-2");

        assertThat(capture.messages()).hasSize(2);
    }

    @Test
    void forget_dropsTheStateOfADepartedNode() {
        refuse(SENDER, "req-1");
        refusals.forget(SENDER);

        assertThat(refusals.senders()).isEmpty();
    }

    private void refuse(NodeId sender, String requestId) {
        refusals.report(SecurityError.INVALID_API_KEY, sender, requestId);
    }

    private void advanceSeconds(long seconds) {
        nanos.addAndGet(TimeUnit.SECONDS.toNanos(seconds));
    }
}
