// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.stream.storage;

import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicLong;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.utils.Causes;

import static org.assertj.core.api.Assertions.assertThat;
import static org.pragmatica.aether.stream.storage.StreamsFixture.appendDurable;

/// Pins the burn ordering (#4184): a putAnchor that fails ASYNCHRONOUSLY (as a real remote tier does) must have burned its version
/// before the caller's own continuation of the seal promise runs; an independent `onFailure` burn races that continuation.
class AhsePartitionStorageBurnTest {
    private static final int ROUNDS = 200;

    @TempDir
    Path root;

    @Test
    @Timeout(60)
    void aFailedAnchorWrite_isBurnedBeforeTheCallersContinuationRuns() {
        var fixture = StreamsFixture.over(root);
        var storage = fixture.open();
        try {
            for (var round = 0; round < ROUNDS; round++) {
                var last = appendDurable(storage, 1);
                var called = Promise.<Unit>promise();
                var pending = Promise.<Unit>promise();
                var seen = new AtomicLong(-1L);
                var before = storage.anchorVersion();

                fixture.anchorOverride = () -> {
                    called.succeed(Unit.unit());
                    return pending;
                };

                var sealed = storage.seal(last, last)
                                    .fold(result -> {
                                        seen.set(storage.anchorVersion());
                                        return Promise.resolved(result);
                                    });

                called.await().unwrap();
                pending.fail(Causes.cause("anchor tier down"));

                assertThat(sealed.await().isFailure()).isTrue();
                assertThat(seen.get()).as("round %d: burned version seen by the caller's continuation", round)
                                      .isEqualTo(before + 1);

                fixture.anchorOverride = null;
                storage.seal(last, last).await().unwrap();
            }
        } finally {
            storage.close();
        }

        assertThat(fixture.anchorVersions).doesNotHaveDuplicates().isSorted();
    }
}
