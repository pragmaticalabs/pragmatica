/*
 *  Copyright (c) 2020-2025 Sergiy Yevtushenko.
 *
 *  Licensed under the Apache License, Version 2.0 (the "License");
 *  you may not use this file except in compliance with the License.
 *  You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 *  Unless required by applicable law or agreed to in writing, software
 *  distributed under the License is distributed on an "AS IS" BASIS,
 *  WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *  See the License for the specific language governing permissions and
 *  limitations under the License.
 */

package org.pragmatica.dht.storage;

import static org.pragmatica.dht.TestVersions.writeVersionAt;
import org.junit.jupiter.api.RepeatedTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.dht.ConsistentHashRing;
import org.pragmatica.dht.DHTError;
import org.pragmatica.dht.DHTMessage;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;

import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.pragmatica.dht.storage.MemoryStorageEngine.memoryStorageEngine;

/// #3256: a storage engine closed to writes stores nothing more, and holds every write it admitted before.
class MemoryStorageEngineCloseTest {
    private static final byte[] HELD = bytes("held");
    private static final byte[] NEW = bytes("new");
    private static final long STAMP = 5L;
    private static final long LATER = 9L;
    private static final int WRITERS = 4;
    /// Kinds of [#write] that run the epoch step inside the write, where [HoldingEpochGate] holds them.
    private static final int CLIENT_PUT = 1;
    private static final int CLIENT_REMOVE = 2;
    private static final int REPLICA_COPY = 3;

    /// Every method of the interface that changes an entry and that the close refuses, by signature.
    private static final Map<String, Function<StorageEngine, Promise<?>>> REFUSED = refused();
    /// The methods that stay open: the undo of a writer's own accept, and the end of the engine.
    private static final Set<String> OPEN = Set.of("removeIfExactly/5", "restoreIfExactly/6", "clear/0", "shutdown/0");
    private static final Set<String> READS = Set.of("get/1", "getEntry/1", "exists/1", "keys/0", "entries/0", "entriesForPartition/2",
                                                    "stampsForPartition/2", "stamps/0", "tombstoneCount/0", "belowHighWater/4",
                                                    "usedBytes/1", "tombstoneBytes/1", "maxBytes/1", "accountedPrefixes/0",
                                                    "capacityListener/1", "refusedPuts/0", "size/0", "closeToWrites/0",
                                                    "closedToWrites/0");

    @Test
    void closeToWrites_refusesEveryMutation_andChangesNothing() {
        REFUSED.forEach((name, write) -> {
            var engine = holding();
            engine.closeToWrites();
            var before = stamps(engine);

            write.apply(engine).await()
                 .onSuccess(answer -> assertThat(answer).as("%s must be refused", name).isNull())
                 .onFailure(cause -> assertThat(cause).as(name).isInstanceOf(DHTError.StorageClosedToWrites.class));
            assertThat(stamps(engine)).as(name).isEqualTo(before);
        });
    }

    @Test
    void mutations_areAcceptedBeforeTheClose() {
        REFUSED.forEach((name, write) -> assertThat(write.apply(holding()).await().isSuccess()).as(name).isTrue());
    }

    /// A new method of the interface must be named here, so that nobody adds a write the close does not refuse.
    @Test
    void everyMethodOfTheInterface_isClassified() {
        var declared = Arrays.stream(StorageEngine.class.getDeclaredMethods())
                             .filter(method -> !method.isSynthetic())
                             .map(MemoryStorageEngineCloseTest::signature)
                             .collect(Collectors.toSet());
        var classified = new HashSet<>(READS);
        classified.addAll(OPEN);
        classified.addAll(REFUSED.keySet());

        assertThat(classified).isEqualTo(declared);
    }

    @Test
    void closeToWrites_leavesTheUndoOfAnOwnAcceptOpen() {
        var engine = holding();
        engine.closeToWrites();

        assertThat(engine.removeIfExactly(HELD, writeVersionAt(STAMP), 0L, 0L, 0L).await().or(false)).isTrue();
        assertThat(engine.getEntry(HELD).await().or(Option.none()).isPresent()).isFalse();
    }

    /// Writers of every kind race the close: the inventory read after it holds each write that was answered as stored, and nothing is
    /// stored later.
    @RepeatedTest(50)
    @Timeout(30)
    void closeToWrites_racingWriters_everyAnsweredWriteIsInTheFirstInventory() throws InterruptedException {
        var engine = memoryStorageEngine();
        Set<String> stored = ConcurrentHashMap.newKeySet();
        var underWay = new CountDownLatch(WRITERS * 20);
        var executor = Executors.newFixedThreadPool(WRITERS);

        IntStream.range(0, WRITERS).forEach(id -> executor.execute(() -> writeUntilRefused(engine, id, stored, underWay)));
        underWay.await();
        engine.closeToWrites();
        var inventory = keys(engine);
        executor.shutdown();

        assertThat(executor.awaitTermination(20, TimeUnit.SECONDS)).isTrue();
        // A set difference, not containsAll: AssertJ compares the two sets pairwise, and a close that starts late leaves thousands of names.
        assertThat(stored.stream().filter(name -> !inventory.contains(name)).sorted()).as("answered as stored, absent from the inventory read after the close")
                  .isEmpty();
        assertThat(keys(engine)).isEqualTo(inventory);
    }

    /// A write admitted before the close and still running is waited for: the inventory read right after the close holds it.
    @Test
    @Timeout(30)
    void closeToWrites_writeHeldInTheMiddle_isWaitedForAndIsInTheInventory() throws InterruptedException {
        assertHeldWriteIsInTheInventory(CLIENT_PUT);
        assertHeldWriteIsInTheInventory(CLIENT_REMOVE);
        assertHeldWriteIsInTheInventory(REPLICA_COPY);
    }

    private static void assertHeldWriteIsInTheInventory(int kind) throws InterruptedException {
        var gate = HoldingEpochGate.holdingEpochGate();
        var engine = memoryStorageEngine(gate);
        var inventory = new AtomicReference<Set<String>>();
        var stored = new AtomicBoolean();
        var writer = Thread.ofPlatform().start(() -> stored.set(write(engine, kind, NEW).await().isSuccess()));
        gate.awaitWriteInside();
        var closer = Thread.ofPlatform().start(() -> {
            engine.closeToWrites();
            inventory.set(keys(engine));
        });

        HoldingEpochGate.awaitParkedOrEnded(closer);
        gate.release();
        writer.join();
        closer.join();

        assertThat(stored).as("held write of kind %d answered as stored", kind).isTrue();
        assertThat(inventory.get()).as("inventory after the close, held write of kind %d", kind).containsExactly("new");
    }

    private static void writeUntilRefused(StorageEngine engine, int id, Set<String> stored, CountDownLatch underWay) {
        var accepted = true;

        for (int i = 0; accepted; i++) {
            var name = id + "-" + i;
            accepted = write(engine, i, bytes(name)).await().isSuccess();
            if (accepted) {
                stored.add(name);
            }
            underWay.countDown();
        }
    }

    private static Promise<?> write(StorageEngine engine, int kind, byte[] key) {
        return switch (kind % 4) {
            case 0 -> engine.put(key, key);
            case CLIENT_PUT -> engine.putVersioned(key, key, writeVersionAt(STAMP), 0L, 0L, 0L);
            case CLIENT_REMOVE -> engine.removeVersioned(key, writeVersionAt(STAMP), 0L, 0L, 0L);
            default -> engine.putReplica(entry(key), true);
        };
    }

    private static Map<String, Function<StorageEngine, Promise<?>>> refused() {
        var ring = ConsistentHashRing.<NodeId>consistentHashRing();
        ring.addNode(new NodeId("node-0"));
        var partition = ring.partitionFor(HELD);
        var writes = new TreeMap<String, Function<StorageEngine, Promise<?>>>();

        writes.put("put/2", engine -> engine.put(NEW, NEW));
        writes.put("remove/1", engine -> engine.remove(HELD));
        writes.put("putVersioned/3", engine -> engine.putVersioned(NEW, NEW, writeVersionAt(LATER)));
        writes.put("putVersioned/6", engine -> engine.putVersioned(HELD, NEW, writeVersionAt(LATER), 0L, 0L, 0L));
        writes.put("putVersioned/7", engine -> engine.putVersioned(NEW, NEW, writeVersionAt(LATER), 0L, 0L, 0L, true));
        writes.put("putVersionedDisplacing/6", engine -> engine.putVersionedDisplacing(HELD, NEW, writeVersionAt(LATER), 0L, 0L, 0L));
        writes.put("putVersionedDisplacing/7", engine -> engine.putVersionedDisplacing(NEW, NEW, writeVersionAt(LATER), 0L, 0L, 0L, true));
        writes.put("removeVersioned/5", engine -> engine.removeVersioned(HELD, writeVersionAt(LATER), 0L, 0L, 0L));
        writes.put("removeVersionedDisplacing/5", engine -> engine.removeVersionedDisplacing(HELD, writeVersionAt(LATER), 0L, 0L, 0L));
        writes.put("putReplica/6", engine -> engine.putReplica(NEW, NEW, writeVersionAt(LATER), 0L, 0L, 0L));
        writes.put("putReplica/2", engine -> engine.putReplica(entry(NEW), true));
        writes.put("dropPartition/2", engine -> engine.dropPartition(ring, partition));
        writes.put("collectTombstones/3", engine -> engine.collectTombstones(ring, partition, Long.MAX_VALUE));

        return writes;
    }

    private static StorageEngine holding() {
        var engine = memoryStorageEngine();
        engine.putVersioned(HELD, HELD, writeVersionAt(STAMP), 0L, 0L, 0L).await();

        return engine;
    }

    private static DHTMessage.KeyValue entry(byte[] key) {
        return new DHTMessage.KeyValue(key, key, writeVersionAt(LATER), 0L, 0L, 0L);
    }

    private static Set<String> stamps(StorageEngine engine) {
        return described(engine, stamp -> new String(stamp.key(), StandardCharsets.UTF_8) + "@" + stamp.version());
    }

    private static Set<String> keys(StorageEngine engine) {
        return described(engine, stamp -> new String(stamp.key(), StandardCharsets.UTF_8));
    }

    private static Set<String> described(StorageEngine engine, Function<KeyStamp, String> description) {
        return engine.stamps().await().or(List.of()).stream().map(description).collect(Collectors.toSet());
    }

    private static String signature(Method method) {
        return method.getName() + "/" + method.getParameterCount();
    }

    private static byte[] bytes(String text) {
        return text.getBytes(StandardCharsets.UTF_8);
    }
}
