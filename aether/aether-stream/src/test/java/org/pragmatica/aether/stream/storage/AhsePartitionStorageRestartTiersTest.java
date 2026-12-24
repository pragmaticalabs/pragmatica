// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.stream.storage;

import java.io.IOException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiFunction;

import org.pragmatica.aether.slice.stream.OwnerEpoch;
import org.pragmatica.aether.stream.storage.LogMark.CatchUpUnfinished;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.utils.Causes;
import org.pragmatica.storage.AppendLog;
import org.pragmatica.storage.LocalDiskTier;
import org.pragmatica.storage.MetadataStore;
import org.pragmatica.storage.StorageInstance;
import org.pragmatica.storage.StorageTier;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import static org.pragmatica.aether.stream.storage.BlockFixtures.UID;
import static org.pragmatica.aether.stream.storage.BlockFixtures.epoch;
import static org.pragmatica.aether.stream.storage.StreamsFixture.PARTITION;
import static org.pragmatica.lang.Option.none;
import static org.pragmatica.lang.Option.some;
import static org.assertj.core.api.Assertions.assertThat;

/// [AhsePartitionStorage#restartAt] over two durable tiers, one of which is lost after records were acknowledged on the restarted log.
@Timeout(60)
class AhsePartitionStorageRestartTiersTest {
    private static final long START = 10L;
    private static final OwnerEpoch OLD = epoch(5, 1);
    private static final OwnerEpoch NEW = epoch(6, 1);
    /// The epoch of the committed start that orders the restarts here.
    private static final OwnerEpoch ORDERED_BY = epoch(9, 3);
    private static final LogMark MARK = CatchUpUnfinished.catchUpUnfinished(ORDERED_BY);
    private static final Cause DOWN = Causes.cause("instance down");

    @TempDir
    Path root;

    /// The control: the restart's last anchor is on both tiers.
    @Test
    void aTierLostAfterARestartOnBoth_keepsTheAcknowledgedRecord() throws IOException {
        restarted();
        acknowledged();
        delete("a");
        assertAcknowledgedKept();
    }

    /// The stop came between the two tiers' writes of the restart's last anchor, so `behind` still says the log is being emptied.
    @ParameterizedTest
    @CsvSource({"b, a", "a, b"})
    void aTierLostAfterARestartSettledOnItAlone_keepsTheAcknowledgedRecord(String behind, String lost) throws IOException {
        restarted();
        deleteNewestAnchor(behind);
        assertThat(anchorOn(behind)).as("control: tier %s holds the first anchor", behind).isInstanceOf(PartitionAnchor.Restarting.class);
        acknowledged();
        delete(lost);
        assertAcknowledgedKept();
    }

    /// The restart stops before it touches the log: the order and the mark are on both tiers, and the log still holds everything.
    @Test
    void theMarkIsOnEveryTier_beforeTheFirstRecordGoes() {
        var opens = new AtomicInteger();
        var instance = intercepted((method, _) -> method.getName().equals("openLog") && opens.incrementAndGet() == 2
                                                  ? some(DOWN.result())
                                                  : none());

        try (var storage = AhsePartitionStorage.open(instance, UID, PARTITION).await().unwrap()) {
            storage.sync(append(storage, OLD, 5)).await().unwrap();
            assertThat(storage.restartAt(START, some(OLD), ORDERED_BY).await().isFailure()).isTrue();
        }

        for (var tier : List.of("a", "b")) {
            assertThat(anchorOn(tier)).as("tier %s", tier)
                                      .isInstanceOfSatisfying(PartitionAnchor.Restarting.class,
                                                              order -> assertThat(order.mark()).isEqualTo(MARK));
        }
        assertThat(recordsInTheLog()).isEqualTo(5);
    }

    /// A crash left the order on tier a alone. The open that finishes the restart stops after it has emptied the log, and tier a is
    /// lost: the emptied log is still known as a restarted one, by the order that open wrote to tier b first.
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aFinishingOpenThatStops_andTheLossOfTheOrderedTier_leaveTheRestartKnown(boolean sealed) throws IOException {
        orderedOnA(sealed);
        var instance = intercepted((method, args) -> method.getName().equals("putReclaimAnchor") && isSettled((byte[]) args[2])
                                                     ? some(DOWN.promise())
                                                     : none());

        assertThat(AhsePartitionStorage.open(instance, UID, PARTITION).await().isFailure()).as("the finishing open stops").isTrue();
        assertThat(recordsInTheLog()).as("records left by the stopped open").isZero();
        delete("a");

        try (var storage = open()) {
            assertThat(storage.bounds().highOffset()).isEqualTo(START);
            assertThat(storage.mark()).isEqualTo(some(MARK));
        }
    }

    /// The mark removed by [AhsePartitionStorage#catchUpFinished] is off both tiers: the loss of either does not bring it back.
    @ParameterizedTest
    @ValueSource(strings = {"a", "b"})
    void aTierLostAfterTheCatchUpFinished_leavesTheLogUnmarked(String lost) throws IOException {
        restarted();
        try (var storage = open()) {
            assertThat(storage.mark()).isEqualTo(some(MARK));
            storage.catchUpFinished().await().unwrap();
        }
        delete(lost);

        try (var storage = open()) {
            assertThat(storage.mark()).isEqualTo(none());
        }
    }

    /// Writes the order of a restart as a crash between the two tiers' writes leaves it: on tier a, and not on tier b.
    private void orderedOnA(boolean sealed) {
        try (var storage = open()) {
            storage.sync(append(storage, OLD, 5)).await().unwrap();
            if (sealed) {
                storage.seal(2L, 2L).await().unwrap();
            }
        }

        var name = StreamNames.anchorName(UID, PARTITION).unwrap();
        var found = tier("a").latestAnchor(name).await().unwrap();
        var index = found.map(stored -> PartitionAnchorCodec.decode(stored.value()).unwrap().index()).or(AnchorBlockIndex.empty());
        var version = found.map(stored -> stored.version()).or(0L) + 1;
        var order = PartitionAnchor.Restarting.restarting(index, LogStart.logStart(START, some(OLD)).unwrap(), MARK);

        tier("a").putAnchor(name, version, PartitionAnchorCodec.encode(order).unwrap()).await().unwrap();
    }

    private static boolean isSettled(byte[] anchor) {
        return PartitionAnchorCodec.decode(anchor).unwrap() instanceof PartitionAnchor.Settled;
    }

    private int recordsInTheLog() {
        try (var log = StreamNames.logName(UID, PARTITION).flatMap(twoTiers()::openLog).unwrap()) {
            return log.readRange(0L, 100, 0L, AppendLog.NO_HELD_BOUND).unwrap().records().size();
        }
    }

    /// The two tiers behind an instance that answers a call itself where `answer` holds a value.
    private StorageInstance intercepted(BiFunction<Method, Object[], Option<Object>> answer) {
        var real = twoTiers();

        return (StorageInstance) Proxy.newProxyInstance(StorageInstance.class.getClassLoader(),
                                                        new Class<?>[]{StorageInstance.class},
                                                        (_, method, args) -> {
            var own = answer.apply(method, args);

            return own.isPresent()
                   ? own.unwrap()
                   : method.invoke(real, args);
        });
    }

    private StorageInstance twoTiers() {
        return StreamsInstance.streamsInstance("streams",
                                               List.<StorageTier>of(tier("a"), tier("b")),
                                               MetadataStore.inMemoryMetadataStore("streams"),
                                               root.resolve("logs"))
                              .unwrap()
                              .storage();
    }

    private StorageTier tier(String name) {
        return LocalDiskTier.localDiskTier(root.resolve(name), StreamsFixture.MAX_BYTES).unwrap().open().unwrap();
    }

    private PartitionAnchor anchorOn(String tier) {
        var stored = tier(tier).latestAnchor(StreamNames.anchorName(UID, PARTITION).unwrap()).await().unwrap().unwrap();

        return PartitionAnchorCodec.decode(stored.value()).unwrap();
    }

    private AhsePartitionStorage open() {
        return AhsePartitionStorage.open(twoTiers(), UID, PARTITION).await().unwrap();
    }

    private void restarted() {
        try (var storage = open()) {
            storage.sync(append(storage, OLD, 5)).await().unwrap();
            storage.seal(2L, 2L).await().unwrap();
            storage.restartAt(START, some(OLD), ORDERED_BY).await().unwrap();
        }
    }

    private void acknowledged() {
        try (var storage = open()) {
            assertThat(storage.bounds().highOffset()).isEqualTo(START);
            storage.sync(append(storage, NEW, 1)).await().unwrap();
        }
    }

    private void assertAcknowledgedKept() {
        try (var storage = open()) {
            assertThat(storage.bounds().highOffset()).as("high offset after the reopen").isEqualTo(START + 1);
            assertThat(storage.read(START, 10, 1_000).await().unwrap().records()).extracting(StoredRecord::epoch).containsExactly(NEW);
        }
    }

    /// Anchor files are named by the inverted version, so the newest one is first by name.
    private void deleteNewestAnchor(String tier) throws IOException {
        try (var files = Files.walk(root.resolve(tier).resolve("anchors"))) {
            Files.delete(files.filter(Files::isRegularFile).min(Comparator.comparing(path -> path.getFileName().toString())).orElseThrow());
        }
    }

    private void delete(String tier) throws IOException {
        try (var files = Files.walk(root.resolve(tier))) {
            for (var path : files.sorted(Comparator.reverseOrder()).toList()) {
                Files.delete(path);
            }
        }
    }

    private static long append(PartitionStorage storage, OwnerEpoch epoch, int count) {
        var writeSeq = 0L;

        for (var index = 0; index < count; index++) {
            writeSeq = storage.append(epoch, 9_000L, new byte[]{42, 43}).unwrap().writeSeq();
        }

        return writeSeq;
    }
}
