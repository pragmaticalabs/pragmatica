// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.stream.storage;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.pragmatica.lang.Result;

import static org.assertj.core.api.Assertions.assertThat;
import static org.pragmatica.aether.stream.storage.StreamsFixture.appendDurable;

/// Sealed reads over an evicting memory tier that holds one of the partition's two blocks (#4381).
@Timeout(60)
class AhsePartitionStorageEvictingReadTest {
    private static final int ALL = 1000;
    private static final int BYTES = 1 << 20;
    /// A block of 5 records of 4 bytes is 269 bytes: one fits, two do not.
    private static final long ONE_BLOCK = 400;

    @TempDir
    Path root;

    private StreamsFixture fixture;
    private AhsePartitionStorage storage;

    @BeforeEach
    void open() {
        fixture = StreamsFixture.evicting(root, ONE_BLOCK);
        storage = fixture.open();
        appendDurable(storage, 5);
        storage.seal(4, 4).await().unwrap();
        appendDurable(storage, 5);
        storage.seal(9, 9).await().unwrap();
    }

    @AfterEach
    void close() {
        storage.close();
    }

    @Test
    void sealedRead_servesEveryBlock_whenTheTierHoldsOnlyOne() {
        for (var round = 0; round < 3; round++) {
            assertThat(offsets(storage.read(2, ALL, BYTES).await())).containsExactly(2L, 3L, 4L);
            assertThat(offsets(storage.read(5, 2, BYTES).await())).containsExactly(5L, 6L);
        }

        assertThat(fixture.views).hasValue(6);
        assertThat(fixture.gets).as("a read takes a view, never a copy of the block").hasValue(0);
    }

    @Test
    void sealedRead_isServedFromMemory_andTheEvictedBlockIsNot() {
        assertThat(offsets(storage.read(2, ALL, BYTES).await())).containsExactly(2L, 3L, 4L);
        assertThat(offsets(storage.read(5, ALL, BYTES).await())).hasSize(5);
        deleteTheBlockFiles();

        assertThat(offsets(storage.read(7, ALL, BYTES).await())).containsExactly(7L, 8L, 9L);
        assertThat(storage.read(2, ALL, BYTES).await().isFailure()).as("control: the other block was evicted and its file is gone").isTrue();
    }

    private void deleteTheBlockFiles() {
        try (var files = Files.walk(root.resolve("blocks"))) {
            var blocks = files.filter(Files::isRegularFile).toList();

            assertThat(blocks).as("control: both blocks are on disk").hasSizeGreaterThanOrEqualTo(2);
            blocks.forEach(file -> Result.lift(() -> Files.delete(file)).unwrap());
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static List<Long> offsets(Result<ReadSlice> read) {
        return read.unwrap().records().stream().map(StoredRecord::offset).toList();
    }
}
