// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.stream;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;
import java.util.stream.LongStream;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.io.FileOps;
import org.pragmatica.storage.AppendLog;
import org.pragmatica.storage.WriterGate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.fail;

/// The files beside a stream log are not written through the log, so each write or removal of one takes a permit of its own: once
/// the gate is closed it is refused with the typed cause and the directory keeps every file with its content.
@Timeout(60)
class StreamSideFilePermitTest {
    private static final String STREAM = "orders";
    private static final StreamPartitionManager.TailCut CUT = new StreamPartitionManager.TailCut(1L, 2L, 2L, 3L, Option.none());
    private static final StreamPartitionManager.TailCut LATER_CUT = new StreamPartitionManager.TailCut(0L, 1L, 1L, 1L, Option.none());

    @TempDir
    Path dir;

    private final AtomicBoolean released = new AtomicBoolean();
    private WriterGate gate;
    private AppendLog wal;

    /// One row per operation. A row whose operation takes no permit succeeds here and changes the directory.
    enum Operation {
        WITNESS_WRITE(wal -> StreamPartitionManager.writeWitness(STREAM, 0, wal, LATER_CUT)),
        PENDING_CUT_DELETE(StreamPartitionManager::deletePendingCut),
        RECOVERY_SEGMENT_WRITE(wal -> RecoverySegment.write(wal, STREAM, 0, List.of(), StreamSideFilePermitTest::page, 2L, 3L, 42L));

        private final Function<AppendLog, Result<?>> call;

        Operation(Function<AppendLog, Result<?>> call) {
            this.call = call;
        }
    }

    /// The log is closed before the gate, so closing the gate touches no file and a difference is the operation's own.
    @BeforeEach
    void closedLogWithAPendingCut() {
        gate = WriterGate.writerGate(this::markReleased);
        wal = GatedTestStorage.gatedStorage(dir, gate).openLog(STREAM + "/0").unwrap();
        wal.append(0L, "kept".getBytes(StandardCharsets.UTF_8), 1L).await().unwrap();
        StreamPartitionManager.writeWitness(STREAM, 0, wal, CUT).unwrap();
        wal.close();
    }

    @ParameterizedTest
    @EnumSource(Operation.class)
    void operation_afterTheGateClosed_isRefusedAndChangesNothing(Operation operation) {
        gate.close();
        var before = files();

        operation.call.apply(wal)
                      .onSuccess(_ -> fail(operation + " ran on a volume that was given up"))
                      .onFailure(cause -> assertThat(cause).isInstanceOf(WriterGate.Closed.class));
        assertThat(files()).isEqualTo(before);
    }

    @ParameterizedTest
    @EnumSource(Operation.class)
    void operation_whileTheGateIsOpen_changesTheDirectory_andGivesItsPermitBack(Operation operation) {
        var before = files();

        operation.call.apply(wal).onFailure(cause -> fail(operation + " failed: " + cause.message()));
        assertThat(files()).isNotEqualTo(before);
        gate.close();
        assertThat(released).isTrue();
    }

    private static Result<List<OffHeapRingBuffer.RawEvent>> page(long fromOffset, int maxEvents) {
        return Result.success(LongStream.rangeClosed(fromOffset, 3L)
                                                         .limit(maxEvents)
                                                         .mapToObj(StreamSideFilePermitTest::event)
                                                         .toList());
    }

    private static OffHeapRingBuffer.RawEvent event(long offset) {
        return OffHeapRingBuffer.RawEvent.rawEvent(offset, ("removed-" + offset).getBytes(StandardCharsets.UTF_8), 1000L + offset);
    }

    private Unit markReleased() {
        released.set(true);

        return Unit.unit();
    }

    private Map<Path, String> files() {
        var content = new TreeMap<Path, String>();

        FileOps.walk(dir, FileOps::isRegularFile)
               .unwrap()
               .forEach(path -> content.put(path, contentOf(path)));

        return content;
    }

    private static String contentOf(Path path) {
        try {
            return Arrays.toString(Files.readAllBytes(path));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
