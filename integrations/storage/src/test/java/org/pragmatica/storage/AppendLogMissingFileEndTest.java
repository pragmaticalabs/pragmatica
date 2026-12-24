// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.storage;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.pragmatica.lang.Cause;

import static org.assertj.core.api.Assertions.assertThat;

/// C-A2-5-X2 and X3: a file that is not there ends every answer at `-1`, which is below any published promise, so it is
/// `LogDamaged` under a promise and the log that was never created under none; and a live log's own read promises
/// `max(heldBound, promisedHead())`, so a file that ends below what the log appended is damage, not a short answer.
class AppendLogMissingFileEndTest {
    @TempDir
    Path dir;

    private Path file() {
        return dir.resolve("orders/0.wal");
    }

    /// X2 input (1): a promise of 4 was published, the file is gone.
    @Test
    void inspect_missingFileUnderAPromise_failsLogDamaged() {
        assertThat(failureOf(AppendLog.inspect(file(), 4L))).isInstanceOf(AppendLog.WalError.LogDamaged.class);
    }

    @Test
    void readRange_missingFileUnderAPromise_failsLogDamaged() {
        assertThat(failureOf(AppendLog.readRange(file(), 0, 10, 0, 4L))).isInstanceOf(AppendLog.WalError.LogDamaged.class);
    }

    @Test
    void open_missingFileUnderAPromise_failsLogDamaged_andCreatesNothing() {
        var failure = failureOf(AppendLog.open(file(), AppendLog.TornTailSink.logOnly(), 4L));

        assertThat(failure).isInstanceOf(AppendLog.WalError.LogDamaged.class);
        assertThat(Files.exists(file())).as("a refused open creates no file").isFalse();
    }

    /// X2 control (2): nothing was published, the missing file is a log that was never created.
    @Test
    void missingFileUnderNoPromise_isEmptyOrFresh() {
        assertThat(AppendLog.inspect(file(), AppendLog.NO_HELD_BOUND).unwrap()).isEqualTo(AppendLog.LogExtent.EMPTY);
        assertThat(AppendLog.readRange(file(), 0, 10, 0, AppendLog.NO_HELD_BOUND).unwrap()).isEqualTo(AppendLog.RangePage.EMPTY);

        var fresh = AppendLog.open(file(), AppendLog.TornTailSink.logOnly(), AppendLog.NO_HELD_BOUND).unwrap();

        assertThat(fresh.lastOffset()).isEqualTo(-1L);
        fresh.close();
        assertThat(Files.exists(file())).isTrue();
    }

    /// X3: the live log appended 0..9 (`promisedHead()` is 9) and the caller's own bound is none; the file then ends below 9.
    /// The read answers `LogDamaged`, never the short prefix.
    @Test
    void liveReadRange_fileEndsBelowThePromisedHead_failsLogDamaged() throws IOException {
        var log = AppendLog.open(file()).unwrap();

        for (var offset = 0L; offset < 10; offset++) {
            log.write(offset, new byte[16], 1L).unwrap();
        }
        log.commit(0).await();
        assertThat(log.promisedHead()).isEqualTo(9L);
        truncateTo(file(), Files.size(file()) / 2);

        var page = log.readRange(0, 100, 0, AppendLog.NO_HELD_BOUND);

        log.close();
        assertThat(failureOf(page)).isInstanceOf(AppendLog.WalError.LogDamaged.class);
    }

    private static Cause failureOf(org.pragmatica.lang.Result<?> result) {
        return result.fold(cause -> cause, value -> null);
    }

    private static void truncateTo(Path file, long size) throws IOException {
        try (var channel = FileChannel.open(file, StandardOpenOption.WRITE)) {
            channel.truncate(size);
        }
    }
}
