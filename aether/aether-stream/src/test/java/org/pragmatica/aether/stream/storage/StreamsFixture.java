// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.stream.storage;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import java.util.function.UnaryOperator;

import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.utils.Causes;
import org.pragmatica.storage.AhseDiskGuard;
import org.pragmatica.storage.AppendLog;
import org.pragmatica.storage.BlockId;
import org.pragmatica.storage.LocalDiskTier;
import org.pragmatica.storage.MetadataStore;
import org.pragmatica.storage.StorageInstance;
import org.pragmatica.storage.StorageTier;
import org.pragmatica.storage.WritePolicy;

import static org.pragmatica.aether.stream.storage.BlockFixtures.UID;
import static org.pragmatica.aether.stream.storage.BlockFixtures.epoch;


/// A real `streams` storage instance over a temp directory (one `LocalDiskTier`, the logs beside it), seen through a recording
/// proxy: the proxy logs `putReclaimAnchor`, `seal` and `deleteRef` calls in order and lets a test replace each with a
/// Promise it holds (failed, or resolved by hand). Everything else is the real instance.
final class StreamsFixture {
    static final int PARTITION = 0;
    static final int MAX_BYTES = 1 << 20;

    /// What `putReclaimAnchor`, `seal` and `deleteRef` were called with, in call order: `putReclaimAnchor`, `seal`, `deleteRef:<name>`.
    /// Copy-on-write: the storage records on its own threads while a test reads.
    final List<String> events = new CopyOnWriteArrayList<>();
    /// The version of every `putReclaimAnchor` call, in call order.
    final List<Long> anchorVersions = Collections.synchronizedList(new ArrayList<>());
    volatile Supplier<Promise<Unit>> anchorOverride;
    volatile Supplier<Promise<BlockId>> sealOverride;
    /// Answers `deleteRef` instead of the instance.
    volatile Supplier<Promise<Unit>> deleteOverride;
    /// Answers a block `get` instead of the instance; it is handed the real `get` to call when it wants the real answer.
    volatile UnaryOperator<Supplier<Promise<Option<byte[]>>>> getOverride = UnaryOperator.identity();
    /// Run before a `seal`, and before a `putReclaimAnchor`, reaches the instance or its override: the window in which a test calls a second operation.
    volatile Runnable beforeSeal = () -> {};
    volatile Runnable beforeAnchor = () -> {};
    /// Run once a `deleteRef` is recorded, before it reaches the instance or its override.
    volatile Runnable beforeDelete = () -> {};
    /// The instance writes the anchor and the storage is told that it did not: a failed write a restart still finds.
    volatile boolean anchorAnswerLost;
    /// How many block `get` calls the storage made.
    final AtomicInteger gets = new AtomicInteger();
    private volatile AppendLog openedLog;

    private final StorageInstance instance;

    private StreamsFixture(StorageInstance real) {
        this.instance = instrumented(real);
    }

    /// A fixture over `root`; a second fixture over the same root is a restart (a fresh instance over the surviving volumes).
    static StreamsFixture over(Path root) {
        return over(root, MAX_BYTES);
    }

    /// [#over(Path)] with a disk tier of `tierBytes`, for blocks that do not fit the default one.
    static StreamsFixture over(Path root, long tierBytes) {
        var disk = LocalDiskTier.localDiskTier(root.resolve("blocks"), tierBytes).unwrap().open().unwrap();
        var streams = StreamsInstance.streamsInstance("streams",
                                                      List.<StorageTier>of(disk),
                                                      MetadataStore.inMemoryMetadataStore("streams"),
                                                      root.resolve("logs"))
                                     .unwrap();

        return new StreamsFixture(streams.storage());
    }

    /// [#over(Path)] with the disk tier's writes admitted by `guard`; the logs are unguarded.
    static StreamsFixture over(Path root, AhseDiskGuard guard) {
        var disk = LocalDiskTier.localDiskTier(root.resolve("blocks"), MAX_BYTES, guard).unwrap().open().unwrap();

        return new StreamsFixture(StreamsInstance.streamsInstance("streams",
                                                                  List.<StorageTier>of(disk),
                                                                  MetadataStore.inMemoryMetadataStore("streams"),
                                                                  root.resolve("logs"))
                                                 .unwrap()
                                                 .storage());
    }

    /// [#over(Path)] with an instance that accepts blocks of at most `maxBlockBytes`.
    static StreamsFixture withBlockLimit(Path root, int maxBlockBytes) {
        var disk = LocalDiskTier.localDiskTier(root.resolve("blocks"), MAX_BYTES).unwrap().open().unwrap();

        return new StreamsFixture(StorageInstance.storageInstance("streams",
                                                                  List.<StorageTier>of(disk),
                                                                  MetadataStore.inMemoryMetadataStore("streams"),
                                                                  WritePolicy.WRITE_THROUGH,
                                                                  Option.some(root.resolve("logs")),
                                                                  AppendLog.TornTailSink.logOnly(),
                                                                  _ -> {},
                                                                  maxBlockBytes));
    }

    /// The log `name` as the storage's `openLog` opens it.
    Result<AppendLog> openLogUnder(String name) {
        return instance.openLog(name);
    }

    AhsePartitionStorage open() {
        return tryOpen().unwrap();
    }

    /// [#open], for a test that expects the open to fail.
    Result<AhsePartitionStorage> tryOpen() {
        return AhsePartitionStorage.open(instance, UID, PARTITION).await();
    }

    StorageInstance instance() {
        return instance;
    }

    /// Appends `count` records under epoch (1, 1), makes them durable, and returns the offset of the last one.
    static long appendDurable(AhsePartitionStorage storage, int count) {
        var last = 0L;
        var writeSeq = 0L;

        for (var index = 0; index < count; index++) {
            var result = storage.append(epoch(1, 1), BlockFixtures.timestampOf(index), BlockFixtures.payloadOf(index, 4)).unwrap();

            last = result.offset();
            writeSeq = result.writeSeq();
        }

        storage.sync(writeSeq).await().unwrap();
        return last;
    }

    static String refOf(long base, long end) {
        return "deleteRef:" + StreamNames.blockRefName(UID, PARTITION, base, end);
    }

    private StorageInstance instrumented(StorageInstance real) {
        return (StorageInstance) Proxy.newProxyInstance(StorageInstance.class.getClassLoader(),
                                                        new Class<?>[]{StorageInstance.class},
                                                        (_, method, args) -> handle(real, method, args));
    }

    /// The log the storage under test opened last: its `stats().truncatedUpto()` is the one observable of a truncate, because the
    /// log truncates lazily (a read still sees a truncated record until a compaction rewrite).
    AppendLog log() {
        return openedLog;
    }

    private Object handle(StorageInstance real, Method method, Object[] args) throws Throwable {
        if (method.getName().equals("get")) {
            gets.incrementAndGet();
            return getOverride.apply(() -> real.get((BlockId) args[0])).get();
        }

        var overridden = record(method, args);
        var result = overridden != null
                     ? overridden
                     : delegate(real, method, args);

        return switch (method.getName()) {
            case "openLog" -> remembered(result);
            case "putReclaimAnchor" -> answered((Promise<?>) result);
            default -> result;
        };
    }

    private Promise<?> answered(Promise<?> written) {
        return anchorAnswerLost
               ? written.flatMap(_ -> Causes.cause("anchor answer lost").promise())
               : written;
    }

    private Object remembered(Object opened) {
        ((Result<?>) opened).onSuccess(log -> openedLog = (AppendLog) log);
        return opened;
    }

    private Object record(Method method, Object[] args) {
        return switch (method.getName()) {
            case "putReclaimAnchor" -> recordedAnchor(args);
            case "seal" -> recordedSeal();
            case "deleteRef" -> recordedDelete(args);
            default -> null;
        };
    }

    private Object recordedAnchor(Object[] args) {
        events.add("putReclaimAnchor");
        anchorVersions.add((Long) args[1]);
        beforeAnchor.run();
        return anchorOverride == null ? null : anchorOverride.get();
    }

    private Object recordedSeal() {
        events.add("seal");
        beforeSeal.run();
        return sealOverride == null ? null : sealOverride.get();
    }

    private Object recordedDelete(Object[] args) {
        events.add("deleteRef:" + args[0]);
        beforeDelete.run();
        return deleteOverride == null ? null : deleteOverride.get();
    }

    private static Object delegate(StorageInstance real, Method method, Object[] args) throws Throwable {
        try {
            return method.invoke(real, args);
        } catch (InvocationTargetException e) {
            throw e.getCause();
        }
    }
}
