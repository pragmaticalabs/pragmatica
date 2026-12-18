// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.stream;

import java.nio.file.Path;
import java.util.stream.Stream;

import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;
import org.pragmatica.aether.stream.replication.FailoverRecoveryError;
import org.pragmatica.aether.stream.topic.DlqStreamSink;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Option;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.DynamicTest.stream;
import static org.junit.jupiter.api.Named.named;

/// #4080 (C-2108-2): each stream cause type that holds a cause, a throwable's text or a stored detail declares a client
/// text that never derives from it. A held cause (form a) hides the sentinel in its `message()` and gives its own
/// `clientMessage()`; a stored detail (form b) carries the sentinel. `message()` keeps the sentinel for logs (the control).
class FixedClientTextStreamTest {
    private static final String SENTINEL = "SECRET-/etc/x";
    private static final String HELD_CLIENT_TEXT = "held client text";
    private static final Cause HELD = new Cause() {
        @Override
        public String message() {
            return SENTINEL;
        }

        @Override
        public String clientMessage() {
            return HELD_CLIENT_TEXT;
        }
    };

    @TestFactory
    Stream<DynamicTest> heldCause_clientTextDerivesFromTheHeldClientText() {
        return stream(Stream.of(named("StreamError.ReplicationRefused", new StreamError.ReplicationRefused("s", HELD)),
                                named("StreamError.PartitionFailStopped", new StreamError.PartitionFailStopped("s", 0, HELD)),
                                named("FailoverRecoveryError.CatchupFailed", new FailoverRecoveryError.CatchupFailed("s", 0, HELD))),
                      FixedClientTextStreamTest::assertDerivesFromHeldClientText);
    }

    @TestFactory
    Stream<DynamicTest> storedDetail_neverReachesClientText() {
        return stream(Stream.of(named("StreamError.RepairPreserveFailed", new StreamError.RepairPreserveFailed("s", 0, SENTINEL)),
                                named("StreamError.RepairWitnessFailed", new StreamError.RepairWitnessFailed("s", 0, SENTINEL)),
                                named("StreamError.RingIndexCorrupted", new StreamError.RingIndexCorrupted("s", 0, SENTINEL)),
                                named("DlqStreamSink.UndecodableDeadLetter",
                                      new DlqStreamSink.UndecodableDeadLetter(1L, SENTINEL, "DLQ record at offset 1 does not decode as a DlqEnvelope: " + SENTINEL)),
                                named("DirectorySyncFailed", DirectorySyncFailed.directorySyncFailed(SENTINEL))),
                      FixedClientTextStreamTest::assertHidesSentinel);
    }

    /// The site behind `StreamPartitionManager.syncDirectory`: the JDK's text names the missing path, which carries the sentinel.
    @Test
    void syncDirectory_failureClientTextNeverCarriesThePath() {
        var failure = StreamPartitionManager.syncDirectory(Path.of("/missing-" + SENTINEL))
                                            .fold(Option::some, _ -> Option.<Cause>none());

        assertThat(failure.isPresent()).isTrue();
        failure.onPresent(FixedClientTextStreamTest::assertHidesSentinel);
    }

    private static void assertDerivesFromHeldClientText(Cause cause) {
        assertThat(cause.message()).contains(SENTINEL);
        assertThat(cause.clientMessage()).doesNotContain(SENTINEL).contains(HELD_CLIENT_TEXT);
    }

    private static void assertHidesSentinel(Cause cause) {
        assertThat(cause.message()).contains(SENTINEL);
        assertThat(cause.clientMessage()).doesNotContain(SENTINEL);
    }
}
