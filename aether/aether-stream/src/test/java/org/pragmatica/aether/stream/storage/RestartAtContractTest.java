// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.stream.storage;

import java.nio.file.Path;
import java.util.List;

import org.pragmatica.aether.slice.stream.OwnerEpoch;
import org.pragmatica.aether.stream.storage.LogMark.CatchUpUnfinished;
import org.pragmatica.lang.Option;

import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import static org.pragmatica.aether.stream.storage.BlockFixtures.epoch;
import static org.pragmatica.aether.stream.storage.BlockFixtures.failureOf;
import static org.pragmatica.aether.stream.storage.MemoryStorageFixtures.ONE_RECORD_CHUNK;
import static org.pragmatica.aether.stream.storage.MemoryStorageFixtures.ROOMY;
import static org.pragmatica.lang.Option.none;
import static org.pragmatica.lang.Option.some;
import static org.assertj.core.api.Assertions.assertThat;

/// What [PartitionStorage#restartAt] promises, the same on every implementation. Each test starts from a log of [#RECORDS] records
/// under epoch (5, 1), the first ones sealed and the last ones not.
@Timeout(60)
class RestartAtContractTest {
    private static final int RECORDS = 5;
    private static final OwnerEpoch OLD = epoch(5, 1);
    private static final OwnerEpoch NEW = epoch(7, 2);
    /// The epoch of the committed start that orders the restarts here.
    private static final OwnerEpoch ORDERED_BY = epoch(9, 3);
    private static final byte[] FRESH = {42, 43};

    enum Kind {
        MEMORY {
            @Override
            PartitionStorage filled(Path root) {
                return written(MemoryStorageFixtures.storage(ROOMY, ONE_RECORD_CHUNK));
            }
        },
        AHSE {
            @Override
            PartitionStorage filled(Path root) {
                var storage = StreamsFixture.over(root).open();

                written(storage);
                storage.sync(RECORDS).await().unwrap();
                storage.seal(2L, 2L).await().unwrap();
                return storage;
            }
        };

        abstract PartitionStorage filled(Path root);
    }

    @TempDir
    Path root;

    @ParameterizedTest
    @EnumSource
    void theStartingLog_hasSealedAndUnsealedRecords(Kind kind) {
        try (var storage = kind.filled(root)) {
            assertThat(storage.bounds().sealedOffset()).isBetween(1L, RECORDS - 1L);
            assertThat(storage.bounds().highOffset()).isEqualTo(RECORDS);
        }
    }

    @ParameterizedTest
    @EnumSource
    void restartAbove_emptiesTheLog_andTheNextAppendTakesTheLowOffset(Kind kind) {
        try (var storage = kind.filled(root)) {
            var before = storage.bounds();

            assertThat(restart(storage, 10L, some(NEW))).isEqualTo(10L);

            assertEmptyAt(storage, 10L, some(NEW));
            assertThat(storage.bounds().cutGeneration()).isGreaterThan(before.cutGeneration());
            assertThat(append(storage, NEW).offset()).isEqualTo(10L);
            assertThat(append(storage, NEW).offset()).isEqualTo(11L);
            assertThat(offsetsFrom(storage, 10L)).containsExactly(10L, 11L);
            assertThat(read(storage, 10L)).extracting(StoredRecord::epoch).containsOnly(NEW);
        }
    }

    @ParameterizedTest
    @EnumSource
    void restartAbove_leavesNoOldRecordReadable(Kind kind) {
        try (var storage = kind.filled(root)) {
            restart(storage, 10L, some(NEW));
            append(storage, NEW);

            for (var offset = 0L; offset < 10L; offset++) {
                assertThat(failureOf(storage.read(offset, 10, 1_000).await()))
                    .isInstanceOf(PartitionStorageError.CursorExpired.class);
            }
        }
    }

    /// Offsets 1 to 4 meant old records, sealed and unsealed ones: after the restart they are free, then they mean the new ones.
    @ParameterizedTest
    @EnumSource
    void restartInsideTheOldRange_servesNoOldRecordUnderAReusedOffset(Kind kind) {
        try (var storage = kind.filled(root)) {
            restart(storage, 1L, some(NEW));

            assertEmptyAt(storage, 1L, some(NEW));
            append(storage, NEW);
            append(storage, NEW);

            var records = read(storage, 1L);

            assertThat(records).extracting(StoredRecord::offset).containsExactly(1L, 2L);
            assertThat(records).allSatisfy(record -> assertThat(record.payload()).isEqualTo(FRESH));
            assertThat(read(storage, 3L)).isEmpty();
        }
    }

    /// Epoch (1, 1) is below the old log's (5, 1): it is accepted only because no epoch of the old log is left.
    @ParameterizedTest
    @EnumSource
    void restartAtZero_isAFullDiscard_andForgetsEveryEpoch(Kind kind) {
        try (var storage = kind.filled(root)) {
            restart(storage, 0L, none());

            assertEmptyAt(storage, 0L, none());
            assertThat(append(storage, epoch(1, 1)).offset()).isZero();
            assertThat(storage.bounds().lastEpoch()).isEqualTo(some(epoch(1, 1)));
        }
    }

    @ParameterizedTest
    @EnumSource
    void restartUnderALowerEpoch_answersThatEpoch(Kind kind) {
        try (var storage = kind.filled(root)) {
            restart(storage, 3L, some(epoch(2, 1)));

            assertThat(storage.bounds().lastEpoch()).isEqualTo(some(epoch(2, 1)));
            assertThat(append(storage, epoch(2, 1)).offset()).isEqualTo(3L);
            assertThat(read(storage, 3L)).extracting(StoredRecord::epoch).containsExactly(epoch(2, 1));
        }
    }

    @ParameterizedTest
    @EnumSource
    void aWriteBeforeTheRestart_isNotConfirmed_andOneAfterItIs(Kind kind) {
        try (var storage = kind.filled(root)) {
            var old = append(storage, OLD).writeSeq();

            restart(storage, 10L, some(NEW));

            assertThat(failureOf(storage.sync(old).await())).isInstanceOf(PartitionStorageError.SyncOvertakenByCut.class);

            var fresh = append(storage, NEW).writeSeq();

            assertThat(fresh).isGreaterThan(old);
            assertThat(storage.sync(fresh).await().unwrap()).isEqualTo(fresh);
            assertThat(storage.bounds().durableOffset()).isEqualTo(11L);
        }
    }

    @ParameterizedTest
    @EnumSource
    void aSecondRestart_replacesTheFirst(Kind kind) {
        try (var storage = kind.filled(root)) {
            restart(storage, 10L, some(NEW));
            append(storage, NEW);
            var between = storage.bounds();

            restart(storage, 2L, none());

            assertEmptyAt(storage, 2L, none());
            assertThat(storage.bounds().cutGeneration()).isGreaterThan(between.cutGeneration());
            assertThat(append(storage, OLD).offset()).isEqualTo(2L);
        }
    }

    @ParameterizedTest
    @EnumSource
    void aCutAfterTheRestart_keepsTheStartAndItsEpoch(Kind kind) {
        try (var storage = kind.filled(root)) {
            restart(storage, 10L, some(epoch(6, 1)));
            append(storage, NEW);
            append(storage, NEW);

            assertThat(storage.truncateFrom(10L).await().unwrap()).isEqualTo(10L);

            assertEmptyAt(storage, 10L, some(epoch(6, 1)));
        }
    }

    @ParameterizedTest
    @EnumSource
    void aRefusedStart_changesNothing(Kind kind) {
        try (var storage = kind.filled(root)) {
            var before = storage.bounds();

            assertThat(failureOf(storage.restartAt(-1L, none(), ORDERED_BY).await())).isEqualTo(PartitionStorageError.General.OFFSET_BELOW_ZERO);
            assertThat(failureOf(storage.restartAt(0L, some(NEW), ORDERED_BY).await())).isEqualTo(PartitionStorageError.General.EPOCH_BELOW_FIRST_OFFSET);

            assertThat(storage.bounds()).isEqualTo(before);
            assertThat(offsetsFrom(storage, before.sealedOffset())).isNotEmpty();
        }
    }

    @ParameterizedTest
    @EnumSource
    void aClosedStorage_refusesARestart(Kind kind) {
        var storage = kind.filled(root);

        storage.close();

        assertThat(failureOf(storage.restartAt(10L, some(NEW), ORDERED_BY).await())).isInstanceOf(PartitionStorageError.Closed.class);
    }

    @ParameterizedTest
    @EnumSource
    void aRestart_marksTheLog_untilItsCatchUpIsDeclaredFinished(Kind kind) {
        try (var storage = kind.filled(root)) {
            assertThat(storage.mark()).as("a log never restarted").isEqualTo(none());

            restart(storage, 10L, some(NEW));
            assertThat(storage.mark()).isEqualTo(some(CatchUpUnfinished.catchUpUnfinished(ORDERED_BY)));

            append(storage, NEW);
            assertThat(storage.mark()).as("after an append").isEqualTo(some(CatchUpUnfinished.catchUpUnfinished(ORDERED_BY)));

            storage.catchUpFinished().await().unwrap();
            assertThat(storage.mark()).as("after the catch-up").isEqualTo(none());
            assertThat(offsetsFrom(storage, 10L)).containsExactly(10L);
        }
    }

    @ParameterizedTest
    @EnumSource
    void aSecondRestart_replacesTheMark(Kind kind) {
        try (var storage = kind.filled(root)) {
            restart(storage, 10L, some(NEW));
            storage.restartAt(20L, some(NEW), epoch(11, 1)).await().unwrap();

            assertThat(storage.mark()).isEqualTo(some(CatchUpUnfinished.catchUpUnfinished(epoch(11, 1))));
        }
    }

    @ParameterizedTest
    @EnumSource
    void aLogWithoutAMark_acceptsThatItsCatchUpIsFinished_andKeepsItsRecords(Kind kind) {
        try (var storage = kind.filled(root)) {
            var before = storage.bounds();

            storage.catchUpFinished().await().unwrap();

            assertThat(storage.mark()).isEqualTo(none());
            assertThat(storage.bounds()).isEqualTo(before);
        }
    }

    @ParameterizedTest
    @EnumSource
    void aRefusedStart_andAClosedStorage_leaveTheMarkAlone(Kind kind) {
        var storage = kind.filled(root);

        assertThat(storage.restartAt(-1L, none(), ORDERED_BY).await().isFailure()).isTrue();
        assertThat(storage.mark()).isEqualTo(none());

        restart(storage, 10L, some(NEW));
        storage.close();

        assertThat(failureOf(storage.catchUpFinished().await())).isInstanceOf(PartitionStorageError.Closed.class);
        assertThat(storage.mark()).isEqualTo(some(CatchUpUnfinished.catchUpUnfinished(ORDERED_BY)));
    }

    private static PartitionStorage written(PartitionStorage storage) {
        for (var index = 0; index < RECORDS; index++) {
            storage.append(OLD, 1_000L + index, BlockFixtures.payloadOf(index, MemoryStorageFixtures.PAYLOAD_BYTES)).unwrap();
        }

        return storage;
    }

    private static long restart(PartitionStorage storage, long lowOffset, Option<OwnerEpoch> lastEpoch) {
        return storage.restartAt(lowOffset, lastEpoch, ORDERED_BY).await().unwrap();
    }

    private static AppendResult append(PartitionStorage storage, OwnerEpoch epoch) {
        return storage.append(epoch, 9_000L, FRESH).unwrap();
    }

    private static List<StoredRecord> read(PartitionStorage storage, long fromOffset) {
        return storage.read(fromOffset, 10, 1_000).await().unwrap().records();
    }

    private static List<Long> offsetsFrom(PartitionStorage storage, long fromOffset) {
        return read(storage, fromOffset).stream().map(StoredRecord::offset).toList();
    }

    private static void assertEmptyAt(PartitionStorage storage, long lowOffset, Option<OwnerEpoch> lastEpoch) {
        var bounds = storage.bounds();

        assertThat(List.of(bounds.lowOffset(), bounds.sealedOffset(), bounds.durableOffset(), bounds.highOffset()))
            .containsOnly(lowOffset);
        assertThat(bounds.lastEpoch()).isEqualTo(lastEpoch);
        assertThat(read(storage, lowOffset)).isEmpty();
    }
}
