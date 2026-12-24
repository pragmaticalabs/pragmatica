// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.stream.storage;

import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicReference;

import org.pragmatica.lang.Option;
import org.pragmatica.lang.io.CoreError;
import org.pragmatica.lang.io.TimeSpan;
import org.pragmatica.lang.Result;
import org.pragmatica.storage.MemoryTier;
import org.pragmatica.storage.TierLevel;

import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import static org.pragmatica.aether.stream.storage.BlockFixtures.PARTITION;
import static org.pragmatica.aether.stream.storage.BlockFixtures.UID;
import static org.pragmatica.aether.stream.storage.BlockFixtures.epoch;
import static org.pragmatica.aether.stream.storage.BlockFixtures.failureOf;
import static org.pragmatica.aether.stream.storage.BlockFixtures.payloadOf;
import static org.pragmatica.aether.stream.storage.MemoryStorageFixtures.ONE_RECORD_CHUNK;
import static org.pragmatica.aether.stream.storage.MemoryStorageFixtures.PAYLOAD_BYTES;
import static org.pragmatica.aether.stream.storage.MemoryStorageFixtures.ROOMY;
import static org.pragmatica.aether.stream.storage.MemoryStorageFixtures.appendRecords;
import static org.pragmatica.aether.stream.storage.MemoryStorageFixtures.await;
import static org.pragmatica.aether.stream.storage.MemoryStorageFixtures.awaitParked;
import static org.pragmatica.aether.stream.storage.MemoryStorageFixtures.beforeCall;
import static org.pragmatica.aether.stream.storage.MemoryStorageFixtures.failingDeleteRef;
import static org.pragmatica.aether.stream.storage.MemoryStorageFixtures.instanceOf;
import static org.pragmatica.aether.stream.storage.MemoryStorageFixtures.memoryInstance;
import static org.pragmatica.aether.stream.storage.MemoryStorageFixtures.neverSettling;
import static org.pragmatica.aether.stream.storage.MemoryStorageFixtures.oneRecordBlockBytes;
import static org.pragmatica.aether.stream.storage.MemoryStorageFixtures.storage;
import static org.pragmatica.aether.stream.storage.MemoryStorageFixtures.storageOver;
import static org.assertj.core.api.Assertions.assertThat;

@Timeout(60)
class MemoryPartitionStorageTest {
    @Nested
    class Durability {
        @Test
        void refuses_instanceWhoseTierIsNotMemoryLevel() {
            var disk = instanceOf(MemoryTier.memoryTier(ROOMY, TierLevel.LOCAL_DISK));
            var created = MemoryPartitionStorage.memoryPartitionStorage(disk, UID, PARTITION, ROOMY);

            assertThat(failureOf(created)).isInstanceOf(PartitionStorageError.DurableInstanceRefused.class);
        }

        @Test
        void refuses_instanceWithADiskLevelTierBesideMemory() {
            var mixed = instanceOf(MemoryTier.memoryTier(ROOMY), MemoryTier.memoryTier(ROOMY, TierLevel.LOCAL_DISK));
            var created = MemoryPartitionStorage.memoryPartitionStorage(mixed, UID, PARTITION, ROOMY);

            assertThat(failureOf(created)).isInstanceOf(PartitionStorageError.DurableInstanceRefused.class);
        }

        @Test
        void accepts_memoryOnlyInstance() {
            var created = MemoryPartitionStorage.memoryPartitionStorage(memoryInstance(), UID, PARTITION, ROOMY);

            assertThat(created.isSuccess()).isTrue();
        }

        @Test
        void refuses_nonPositiveCapAndNegativePartition() {
            assertThat(failureOf(MemoryPartitionStorage.memoryPartitionStorage(memoryInstance(), UID, PARTITION, 0)))
                .isEqualTo(PartitionStorageError.MemoryConfig.BYTE_CAP_NOT_POSITIVE);
            assertThat(failureOf(MemoryPartitionStorage.memoryPartitionStorage(memoryInstance(), UID, -1, ROOMY)))
                .isEqualTo(PartitionStorageError.General.PARTITION_BELOW_ZERO);
        }
    }

    @Nested
    class Closing {
        @Test
        void appendRacingClose_getsClosedAndWritesNothing() throws InterruptedException {
            var inside = new CountDownLatch(1);
            var release = new CountDownLatch(1);
            var blocking = beforeCall(memoryInstance(),
                                      "deleteRef",
                                      () -> {
                                          inside.countDown();
                                          await(release);
                                      });
            var storage = storageOver(blocking, ROOMY, ONE_RECORD_CHUNK);

            appendRecords(storage, 2);

            var closer = new Thread(storage::close);

            closer.start();
            await(inside);

            var appended = new AtomicReference<Result<AppendResult>>();
            var appender = new Thread(() -> appended.set(storage.append(epoch(1, 1), 5L, payloadOf(2, PAYLOAD_BYTES))));

            appender.start();
            awaitParked(appender);
            release.countDown();
            closer.join();
            appender.join();

            assertThat(failureOf(appended.get())).isInstanceOf(PartitionStorageError.Closed.class);
            assertThat(storage.bounds().highOffset()).isEqualTo(2L);
        }

        @Test
        void readCaughtByClose_getsClosed_notCursorExpired() throws InterruptedException {
            var inside = new CountDownLatch(1);
            var release = new CountDownLatch(1);
            var blocking = beforeCall(memoryInstance(),
                                      "get",
                                      () -> {
                                          inside.countDown();
                                          await(release);
                                      });
            var storage = storageOver(blocking, ROOMY, ONE_RECORD_CHUNK);

            appendRecords(storage, 3);

            var read = new AtomicReference<Result<ReadSlice>>();
            var reader = new Thread(() -> read.set(storage.read(0, 10, 1_000).await()));

            reader.start();
            await(inside);
            storage.close();
            release.countDown();
            reader.join();

            assertThat(failureOf(read.get())).isInstanceOf(PartitionStorageError.Closed.class);
        }

        @Test
        void everyMemberAnswersClosed_afterClose() {
            var storage = storage(ROOMY, ONE_RECORD_CHUNK);

            storage.close();
            storage.close();

            assertThat(failureOf(storage.append(epoch(1, 1), 1L, payloadOf(0, PAYLOAD_BYTES))))
                .isInstanceOf(PartitionStorageError.Closed.class);
            assertThat(failureOf(storage.appendBatch(epoch(1, 1), List.of(RawRecord.rawRecord(1L, new byte[1])))))
                .isInstanceOf(PartitionStorageError.Closed.class);
            assertThat(failureOf(storage.read(0, 1, 1).await())).isInstanceOf(PartitionStorageError.Closed.class);
            assertThat(failureOf(storage.truncateFrom(0).await())).isInstanceOf(PartitionStorageError.Closed.class);
            assertThat(failureOf(storage.reclaimBefore(0).await())).isInstanceOf(PartitionStorageError.Closed.class);
            assertThat(failureOf(storage.sync(0).await())).isInstanceOf(PartitionStorageError.Closed.class);
        }

        @Test
        void close_releasesTheSealedBlocks() {
            var instance = memoryInstance();
            var storage = storageOver(instance, ROOMY, ONE_RECORD_CHUNK);

            appendRecords(storage, 3);
            assertThat(instance.tierInfo().getFirst().usedBytes()).isPositive();

            storage.close();

            assertThat(instance.tierInfo().getFirst().usedBytes()).isZero();
        }

        @Test
        void close_whoseReleaseFails_stillClosesTheStorage() {
            var storage = storageOver(failingDeleteRef(memoryInstance()), ROOMY, ONE_RECORD_CHUNK);

            appendRecords(storage, 3);
            storage.close();

            assertThat(failureOf(storage.append(epoch(1, 1), 1L, payloadOf(3, PAYLOAD_BYTES))))
                .isInstanceOf(PartitionStorageError.Closed.class);
        }
    }

    @Nested
    class Settling {
        @Test
        void putRefThatNeverSettles_failsWithTimeoutOnceTheBoundPasses() {
            var bound = TimeSpan.timeSpan(200).millis();
            var storage = MemoryPartitionStorage.memoryPartitionStorage(neverSettling(memoryInstance(), "putRef"),
                                                                        UID,
                                                                        PARTITION,
                                                                        ROOMY,
                                                                        ONE_RECORD_CHUNK,
                                                                        bound)
                                                .unwrap();

            storage.append(epoch(1, 1), 1L, payloadOf(0, PAYLOAD_BYTES)).unwrap();

            assertThat(failureOf(storage.append(epoch(1, 1), 2L, payloadOf(1, PAYLOAD_BYTES))))
                .isInstanceOf(CoreError.Timeout.class);
        }
    }

    @Nested
    class Restart {
        @Test
        void newStorageOverAFreshInstance_isEmptyWithNoPhantomOffsets() {
            var first = storage(ROOMY, ONE_RECORD_CHUNK);

            appendRecords(first, 3);
            first.close();

            var restarted = storage(ROOMY, ONE_RECORD_CHUNK);
            var empty = LogBounds.logBounds(0, 0, 0, 0, Option.none(), 0).unwrap();
            var slice = restarted.read(0, 10, 1_000).await().unwrap();

            assertThat(restarted.bounds()).isEqualTo(empty);
            assertThat(slice.records()).isEmpty();
            assertThat(slice.nextOffset()).isZero();
        }
    }

    @Nested
    class Retention {
        @Test
        void cap_dropsTheOldestBlocks_andAReadBelowLowIsCursorExpired() {
            var storage = storage(2 * oneRecordBlockBytes(), ONE_RECORD_CHUNK);

            appendRecords(storage, 5);

            var bounds = storage.bounds();

            assertThat(bounds.lowOffset()).isEqualTo(2L);
            assertThat(bounds.sealedOffset()).isEqualTo(4L);
            assertThat(failureOf(storage.read(1, 10, 1_000).await()))
                .isEqualTo(PartitionStorageError.CursorExpired.cursorExpired(1, 2));
            assertThat(storage.read(2, 10, 1_000).await().unwrap().records()).extracting(StoredRecord::offset)
                                                                              .containsExactly(2L, 3L, 4L);
        }

        @Test
        void cap_whoseReleaseFails_stillExpiresTheDroppedBlocks() {
            var storage = storageOver(failingDeleteRef(memoryInstance()), 2 * oneRecordBlockBytes(), ONE_RECORD_CHUNK);

            appendRecords(storage, 5);

            assertThat(storage.bounds().lowOffset()).isEqualTo(2L);
            assertThat(failureOf(storage.read(0, 10, 1_000).await()))
                .isInstanceOf(PartitionStorageError.CursorExpired.class);
        }

        @Test
        void read_whoseBlockARestartReleased_isRefusedAndAnswersNoRecordOfEitherLog() {
            var restarting = new AtomicReference<MemoryPartitionStorage>();
            var storage = storageOver(beforeCall(memoryInstance(), "get", () -> restartOnce(restarting)), ROOMY, ONE_RECORD_CHUNK);

            appendRecords(storage, 5);
            restarting.set(storage);

            assertThat(failureOf(storage.read(2, 10, 1_000).await()))
                .isEqualTo(PartitionStorageError.ReadOvertakenByRestart.readOvertakenByRestart(2L));
            assertThat(storage.bounds().highOffset()).isEqualTo(1L);
        }

        private static void restartOnce(AtomicReference<MemoryPartitionStorage> restarting) {
            Option.option(restarting.getAndSet(null))
                  .onPresent(storage -> storage.restartAt(1L, Option.none(), epoch(9, 3)).await().unwrap());
        }

        @Test
        void reclaimBefore_dropsWholeBlocksBelowTheFloor_andAnswersTheNewLow() {
            var storage = storage(ROOMY, ONE_RECORD_CHUNK);

            appendRecords(storage, 5);

            assertThat(storage.reclaimBefore(2).await().unwrap()).isEqualTo(2L);
            assertThat(failureOf(storage.read(1, 10, 1_000).await()))
                .isInstanceOf(PartitionStorageError.CursorExpired.class);
        }
    }

    @Nested
    class Appending {
        @Test
        void read_returnsSealedAndBufferedRecordsInOrder() {
            var storage = storage(ROOMY, ONE_RECORD_CHUNK);

            appendRecords(storage, 5);

            var slice = storage.read(0, 100, 1_000).await().unwrap();

            assertThat(slice.records()).extracting(StoredRecord::offset).containsExactly(0L, 1L, 2L, 3L, 4L);
            assertThat(slice.records().get(3).payload()).isEqualTo(payloadOf(3, PAYLOAD_BYTES));
            assertThat(slice.nextOffset()).isEqualTo(5L);
        }

        @Test
        void read_honoursMaxRecords() {
            var storage = storage(ROOMY, ONE_RECORD_CHUNK);

            appendRecords(storage, 5);

            var slice = storage.read(1, 2, 1_000).await().unwrap();

            assertThat(slice.records()).extracting(StoredRecord::offset).containsExactly(1L, 2L);
            assertThat(slice.nextOffset()).isEqualTo(3L);
        }

        @Test
        void bounds_areOneOrderedSnapshot_withDurableAtHigh() {
            var storage = storage(ROOMY, ONE_RECORD_CHUNK);

            appendRecords(storage, 5);

            var bounds = storage.bounds();

            assertThat(bounds.lowOffset()).isZero();
            assertThat(bounds.sealedOffset()).isEqualTo(4L);
            assertThat(bounds.durableOffset()).isEqualTo(5L);
            assertThat(bounds.highOffset()).isEqualTo(5L);
            assertThat(bounds.lastEpoch()).isEqualTo(Option.some(epoch(1, 1)));
            assertThat(bounds.cutGeneration()).isZero();
        }

        @Test
        void appendBatch_assignsConsecutiveOffsetsAndRisingWriteSeq() {
            var storage = storage(ROOMY, ONE_RECORD_CHUNK);
            var batch = List.of(RawRecord.rawRecord(1L, payloadOf(0, PAYLOAD_BYTES)),
                                RawRecord.rawRecord(2L, payloadOf(1, PAYLOAD_BYTES)),
                                RawRecord.rawRecord(3L, payloadOf(2, PAYLOAD_BYTES)));
            var results = storage.appendBatch(epoch(1, 1), batch).unwrap();

            assertThat(results).extracting(AppendResult::offset).containsExactly(0L, 1L, 2L);
            assertThat(results.get(2).writeSeq()).isGreaterThan(results.get(0).writeSeq());
            assertThat(storage.sync(results.get(2).writeSeq()).await().unwrap()).isEqualTo(results.get(2).writeSeq());
        }
    }

    @Nested
    class Truncation {
        @Test
        void truncateFrom_cutsTheBufferedTail_andCountsTheCut() {
            var storage = storage(ROOMY, ONE_RECORD_CHUNK);

            appendRecords(storage, 5);

            assertThat(storage.truncateFrom(4).await().unwrap()).isEqualTo(4L);
            assertThat(storage.bounds().highOffset()).isEqualTo(4L);
            assertThat(storage.bounds().cutGeneration()).isEqualTo(1L);
            assertThat(storage.append(epoch(1, 1), 9L, payloadOf(9, PAYLOAD_BYTES)).unwrap().offset()).isEqualTo(4L);
        }

        @Test
        void truncateFrom_belowTheSealedOffset_isRefused() {
            var storage = storage(ROOMY, ONE_RECORD_CHUNK);

            appendRecords(storage, 5);

            assertThat(failureOf(storage.truncateFrom(2).await()))
                .isEqualTo(PartitionStorageError.TruncateBelowSealed.truncateBelowSealed(2, 4));
        }

        @Test
        void truncateFrom_pastTheHigh_cutsNothing() {
            var storage = storage(ROOMY, ONE_RECORD_CHUNK);

            appendRecords(storage, 3);

            assertThat(storage.truncateFrom(10).await().unwrap()).isEqualTo(3L);
            assertThat(storage.bounds().cutGeneration()).isZero();
        }

        @Test
        void sync_ofARecordACutRemoved_isSyncOvertakenByCut_andALaterWriteIsConfirmed() {
            var storage = storage(ROOMY, 1 << 20);
            var kept = storage.append(epoch(1, 1), 1L, payloadOf(1, PAYLOAD_BYTES)).unwrap();
            var removed = storage.append(epoch(1, 1), 2L, payloadOf(2, PAYLOAD_BYTES)).unwrap();

            storage.truncateFrom(5).await().unwrap();
            assertThat(storage.sync(removed.writeSeq()).await().unwrap()).as("a cut that removes nothing").isEqualTo(removed.writeSeq());

            assertThat(storage.truncateFrom(kept.offset() + 1).await().unwrap()).isEqualTo(removed.offset());
            var later = storage.append(epoch(1, 1), 3L, payloadOf(3, PAYLOAD_BYTES)).unwrap();

            assertThat(failureOf(storage.sync(removed.writeSeq()).await()))
                .isEqualTo(PartitionStorageError.SyncOvertakenByCut.syncOvertakenByCut(removed.writeSeq(), removed.writeSeq()));
            assertThat(storage.sync(later.writeSeq()).await().unwrap()).isEqualTo(later.writeSeq());
        }
    }
}
