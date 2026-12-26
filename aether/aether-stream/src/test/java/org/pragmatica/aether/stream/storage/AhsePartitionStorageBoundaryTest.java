// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.stream.storage;

import java.nio.file.Path;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.assertj.core.api.Assertions.assertThat;
import static org.pragmatica.aether.stream.storage.BlockFixtures.epoch;
import static org.pragmatica.aether.stream.storage.StreamsFixture.appendDurable;

/// Pins the sealed/tail boundary (#4184) in the compaction regime: once the log has truncated the sealed records away, a read at
/// exactly the sealed end must still be served from the block (a `<` there skips the record).
class AhsePartitionStorageBoundaryTest {
    private static final int BYTES = 1 << 20;

    @TempDir
    Path root;

    @Test
    void read_atExactlyTheSealedEnd_isServedFromTheBlock_afterTheLogCompactedTheSealedRecordsAway() {
        var storage = StreamsFixture.over(root).open();

        try {
            appendDurable(storage, 5);
            var writeSeq = 0L;

            for (var index = 0; index < 9; index++) {
                writeSeq = storage.append(epoch(1, 1), BlockFixtures.timestampOf(5 + index), new byte[1 << 20]).unwrap().writeSeq();
            }
            storage.sync(writeSeq).await().unwrap();
            storage.seal(4, 4).await().unwrap();

            assertThat(storage.read(4, 1000, BYTES).await().unwrap().records().getFirst().offset()).isEqualTo(4L);
        } finally {
            storage.close();
        }
    }
}
