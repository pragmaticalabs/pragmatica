// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// See LICENSE in the repository root for full terms.
package org.pragmatica.cluster.state.kvstore;

import org.junit.jupiter.api.Test;
import org.pragmatica.consensus.StateMachine.Batch;
import org.pragmatica.consensus.rabia.CorrelationId;
import org.pragmatica.messaging.MessageRouter;
import org.pragmatica.serialization.SliceCodec;
import java.util.ArrayList;
import java.util.List;
import static org.assertj.core.api.Assertions.assertThat;
import static org.pragmatica.serialization.FrameworkCodecs.frameworkCodecs;

class KVStoreCanonicalSnapshotTest {
    record Key(String name) implements StructuredKey {
        @Override public int hashCode() { return 7; }
    }

    private static SliceCodec codec() {
        var codecs = new ArrayList<SliceCodec.TypeCodec<?>>(KvstoreCodecs.CODECS);
        codecs.add(new SliceCodec.TypeCodec<>(Key.class, SliceCodec.deterministicTag(Key.class.getName()),
            (codec, buffer, key) -> codec.write(buffer, key.name()),
            (codec, buffer) -> new Key((String) codec.read(buffer))));
        return SliceCodec.sliceCodec(frameworkCodecs(), codecs);
    }

    /// Both stores apply ONE submission (#4334): the snapshot carries its stamp, so two submissions would differ by more than the order.
    @Test
    void snapshotsIgnoreInsertionOrderEvenWhenKeysCollide() {
        var codec = codec();
        var first = new KVStore<Key, String>(MessageRouter.mutable(), codec, codec);
        var second = new KVStore<Key, String>(MessageRouter.mutable(), codec, codec);
        var a = new KVCommand.Put<>(new Key("a"), "one");
        var b = new KVCommand.Put<>(new Key("b"), "two");
        var submission = CorrelationId.randomCorrelationId();
        first.process(Batch.create(codec, submission, List.of(a, b)));
        second.process(Batch.create(codec, submission, List.of(b, a)));
        assertThat(first.makeSnapshot().unwrap()).isEqualTo(second.makeSnapshot().unwrap());
    }

    /// The replica snapshot is encoded canonically too (spec section 2.5), so two stores at one state give one image whatever the insertion
    /// order. Mutation: encode it with the plain serializer, and the colliding keys keep their insertion order in the bytes.
    @Test
    void replicaSnapshotsIgnoreInsertionOrderEvenWhenKeysCollide() {
        var codec = codec();
        var first = new KVStore<Key, String>(MessageRouter.mutable(), codec, codec);
        var second = new KVStore<Key, String>(MessageRouter.mutable(), codec, codec);
        var a = new KVCommand.Put<>(new Key("a"), "one");
        var b = new KVCommand.Put<>(new Key("b"), "two");
        first.process(first.createBatch(List.of(a, b)));
        second.process(second.createBatch(List.of(b, a)));
        assertThat(first.captureReplicaSnapshot(ReplicaKeyFilter.includeAll()).unwrap().bytes())
            .isEqualTo(second.captureReplicaSnapshot(ReplicaKeyFilter.includeAll()).unwrap().bytes());
    }
}
