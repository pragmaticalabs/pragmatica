// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.stream.storage;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.List;
import java.util.concurrent.CountDownLatch;

import org.pragmatica.lang.Promise;
import org.pragmatica.lang.utils.Causes;
import org.pragmatica.storage.MemoryTier;
import org.pragmatica.storage.StorageInstance;
import org.pragmatica.storage.StorageTier;

import static org.pragmatica.aether.stream.storage.BlockFixtures.PARTITION;
import static org.pragmatica.aether.stream.storage.BlockFixtures.UID;
import static org.pragmatica.aether.stream.storage.BlockFixtures.epoch;
import static org.pragmatica.aether.stream.storage.BlockFixtures.payloadOf;

/// Builders for the memory partition storage tests: instances, storages, appends and the two instance doubles.
final class MemoryStorageFixtures {
    static final int PAYLOAD_BYTES = 8;
    /// One record per sealed chunk: the second record no longer fits the first chunk.
    static final int ONE_RECORD_CHUNK = PAYLOAD_BYTES;
    static final long ROOMY = 1L << 24;

    private MemoryStorageFixtures() {}

    static StorageInstance memoryInstance() {
        return StorageInstance.storageInstance("memory", List.<StorageTier>of(MemoryTier.memoryTier(ROOMY)));
    }

    static StorageInstance instanceOf(StorageTier... tiers) {
        return StorageInstance.storageInstance("mixed", List.of(tiers));
    }

    static MemoryPartitionStorage storageOver(StorageInstance instance, long maxBytes, int chunkBytes) {
        return MemoryPartitionStorage.memoryPartitionStorage(instance, UID, PARTITION, maxBytes, chunkBytes)
                                     .unwrap();
    }

    static MemoryPartitionStorage storage(long maxBytes, int chunkBytes) {
        return storageOver(memoryInstance(), maxBytes, chunkBytes);
    }

    /// Appends `count` records of [#PAYLOAD_BYTES] under epoch 1:1, offsets continuing the log.
    static void appendRecords(PartitionStorage storage, int count) {
        for (var i = 0; i < count; i++) {
            storage.append(epoch(1, 1),
                           1_000L + i,
                           payloadOf(i, PAYLOAD_BYTES))
                   .unwrap();
        }
    }

    /// The encoded size of a block holding one [#PAYLOAD_BYTES] record, measured from a probe instance.
    static long oneRecordBlockBytes() {
        var instance = memoryInstance();
        var probe = storageOver(instance, ROOMY, ONE_RECORD_CHUNK);

        appendRecords(probe, 2);

        return instance.tierInfo()
                       .getFirst()
                       .usedBytes();
    }

    /// An instance whose `method` runs `hook` before delegating to `real`.
    static StorageInstance beforeCall(StorageInstance real, String method, Runnable hook) {
        return proxyOf(real,
                       method,
                       (called, args) -> {
                           hook.run();
                           return delegate(real, called, args);
                       });
    }

    /// An instance whose `method` answers a promise that never settles and everything else delegates to `real`.
    static StorageInstance neverSettling(StorageInstance real, String method) {
        return proxyOf(real, method, (_, _) -> Promise.promise());
    }

    /// An instance whose `deleteRef` fails and everything else delegates to `real`.
    static StorageInstance failingDeleteRef(StorageInstance real) {
        return proxyOf(real,
                       "deleteRef",
                       (_, _) -> Causes.cause("release refused")
                                       .promise());
    }

    static void await(CountDownLatch latch) {
        try {
            latch.await();
        } catch (InterruptedException e) {
            Thread.currentThread()
                  .interrupt();
        }
    }

    static void awaitParked(Thread thread) {
        while (thread.getState() != Thread.State.WAITING) {
            Thread.onSpinWait();
        }
    }

    private interface Interception {
        Object apply(Method called, Object[] args) throws Throwable;
    }

    private static StorageInstance proxyOf(StorageInstance real, String method, Interception override) {
        return (StorageInstance) Proxy.newProxyInstance(StorageInstance.class.getClassLoader(),
                                                        new Class<?>[]{StorageInstance.class},
                                                        (_, called, args) -> called.getName()
                                                                                   .equals(method)
                                                                             ? override.apply(called, args)
                                                                             : delegate(real, called, args));
    }

    private static Object delegate(StorageInstance real, Method called, Object[] args) throws Throwable {
        try {
            return called.invoke(real, args);
        } catch (InvocationTargetException e) {
            throw e.getCause();
        }
    }
}
