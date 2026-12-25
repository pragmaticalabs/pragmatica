// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.dht.holder;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;
import java.util.zip.CRC32;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.dht.api.DelSeq;
import org.pragmatica.dht.api.GcStamp;
import org.pragmatica.dht.api.RingVersion;
import org.pragmatica.dht.api.RingView;
import org.pragmatica.dht.holder.BlockStore.InMemoryBlockStore;
import org.pragmatica.dht.holder.Digest.LiveBlock;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Result;
import org.pragmatica.storage.BlockId;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.fail;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.pragmatica.dht.api.DelSeq.delSeq;
import static org.pragmatica.dht.api.GcStamp.gcStamp;
import static org.pragmatica.dht.api.RingId.Global.global;
import static org.pragmatica.dht.api.RingVersion.ringVersion;
import static org.pragmatica.dht.api.RingView.ringView;
import static org.pragmatica.dht.holder.Digest.LiveBlock.liveBlock;
import static org.pragmatica.dht.holder.StorageMutation.Delete.delete;
import static org.pragmatica.dht.holder.StorageMutation.Put.put;
import static org.pragmatica.dht.holder.StorageMutation.Repair.repair;
import static org.pragmatica.lang.io.TimeSpan.timeSpan;

/// Shared fixtures of the holder tests: nodes, global ring views under authority incarnation 1, blocks named by their
/// content, and one holder over its own in-memory store.
final class HolderFixtures {
    static final NodeId A = node("a");
    static final NodeId B = node("b");
    static final NodeId C = node("c");
    static final NodeId D = node("d");

    private HolderFixtures() {}

    static NodeId node(String id) {
        return NodeId.nodeId(id)
                     .unwrap();
    }

    /// A global view under authority incarnation 1: ring epoch `ringEpoch`, sweep `gcEpoch`, write view `writeView`.
    static RingView view(long ringEpoch, long gcEpoch, Set<NodeId> writeView) {
        return ringView(global(), 1, ringEpoch, gcEpoch, 3, 2, writeView, writeView);
    }

    static RingVersion rv(long ringEpoch) {
        return ringVersion(1, ringEpoch);
    }

    static GcStamp gs(long gcEpoch) {
        return gcStamp(1, gcEpoch);
    }

    static DelSeq ds(long delIdx) {
        return delSeq(1, delIdx);
    }

    static byte[] bytes(String content) {
        return content.getBytes(StandardCharsets.UTF_8);
    }

    static BlockId block(String content) {
        return BlockId.blockId(bytes(content))
                      .unwrap();
    }

    static StorageMutation.Put putOf(String content, long ringEpoch, long gcEpoch) {
        return put(rv(ringEpoch), gs(gcEpoch), block(content), bytes(content));
    }

    static StorageMutation.Delete deleteOf(long delIdx, String content, long gcEpoch) {
        return delete(ds(delIdx), block(content), gs(gcEpoch));
    }

    /// A digest from `from` at ring version `(1, ringEpoch)` with applied prefix `(1, delIdx)` and the given live blocks.
    static StorageMutation.Repair digestFrom(NodeId from, long ringEpoch, long delIdx, Map<BlockId, LiveBlock> live) {
        return repair(Digest.digest(from, rv(ringEpoch), ds(delIdx), live));
    }

    static Map<BlockId, LiveBlock> liveOf(String content, long gcEpoch) {
        return Map.of(block(content), liveBlock(gs(gcEpoch), bytes(content)));
    }

    /// A holder and the in-memory store it writes through.
    record Node(GlobalHolder holder, InMemoryBlockStore store) {
        static Node node(NodeId self, RingView genesis) {
            var store = BlockStore.inMemoryBlockStore();

            return new Node(GlobalHolder.globalHolder(self, genesis, store)
                                        .unwrap(),
                            store);
        }

        Result<StorageOutcome> apply(StorageMutation mutation) {
            return holder.applyStorageMutation(mutation);
        }

        HolderState state() {
            return holder.state();
        }

        boolean holdsLive(String content) {
            return state().liveStamp(block(content))
                          .isPresent() || store.stored(block(content))
                                               .isPresent();
        }
    }

    static <T> T succeeded(Result<T> result) {
        return result.fold(cause -> fail("Expected success, got " + cause.message()), value -> value);
    }

    static <T> void assertRefused(Result<T> result, Class<?> causeType) {
        assertThat(refusal(result)).isInstanceOf(causeType);
    }

    static <T> void assertRefused(Result<T> result, HolderError.General expected) {
        assertThat(refusal(result)).isEqualTo(expected);
    }

    static <T> Cause refusal(Result<T> result) {
        return result.fold(cause -> cause, value -> fail("Expected a refusal, got " + value));
    }

    /// Runs `call` on one of `Promise`'s virtual threads (the tier executor) and returns its result; fails the test rather than hang.
    static <T> Result<T> onVirtualThread(Supplier<Result<T>> call) {
        return assertTimeoutPreemptively(Duration.ofSeconds(5),
                                         () -> Promise.promise(call)
                                                      .await());
    }

    /// Runs `call` on one of the promise timeout scheduler's platform threads and returns its result; fails the test rather than hang.
    static <T> Result<T> onSchedulerThread(Supplier<Result<T>> call) {
        return assertTimeoutPreemptively(Duration.ofSeconds(5),
                                         () -> Promise.promise(timeSpan(10).millis(), call)
                                                      .await());
    }

    /// The sound header of a journal frame whose body is `length` bytes: the length and its CRC32.
    static byte[] frameHeader(int length) {
        var header = ByteBuffer.allocate(8).putInt(length);
        var crc = new CRC32();

        crc.update(header.array(), 0, 4);

        return header.putInt((int) crc.getValue())
                     .array();
    }
}
