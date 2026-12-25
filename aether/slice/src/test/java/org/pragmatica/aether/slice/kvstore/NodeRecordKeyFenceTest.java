// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.slice.kvstore;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

import org.pragmatica.aether.artifact.Artifact;
import org.pragmatica.aether.slice.kvstore.AetherKey.NodeLeaseKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.NodeRecordKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.SliceObservedKey;
import org.pragmatica.aether.slice.kvstore.AetherValue.NodeLeaseValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.NodeRecordValue;
import org.pragmatica.cluster.state.kvstore.HolderBound;
import org.pragmatica.cluster.state.kvstore.KVCommand;
import org.pragmatica.cluster.state.kvstore.KVStore;
import org.pragmatica.cluster.state.kvstore.KVStoreNotification.ValuePut;
import org.pragmatica.cluster.state.kvstore.LeaderKey;
import org.pragmatica.cluster.state.kvstore.LeaderValue;
import org.pragmatica.cluster.state.kvstore.StructuredKey;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.lang.Option;
import org.pragmatica.messaging.MessageRouter;
import org.pragmatica.serialization.Deserializer;
import org.pragmatica.serialization.Serializer;

import io.netty.buffer.ByteBuf;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.mockito.Mockito.mock;
import static org.assertj.core.api.Assertions.assertThat;


/// Membership Wave 1, lane L2, through the real `KVStore` applier.
///
/// Invariant "only a leader transaction writes a node record". Enforcer: the existing putRefusal row 1 on `LeaderAuthorizedKey`
/// (`NodeRecordValue` is `HolderFenced`, not `LeaderAuthorized`, so the KEY marker is the only one that drops the bare put). Failing input:
/// a bare `Put(NodeRecordKey, NodeRecordValue)`, which must be dropped with no notification, beside a leader-transaction write of the same
/// value, which is applied. The in-run control puts under a plain key and sees the notification, so the silence is the marker's.
///
/// Inertness of the two holder fences: `NodeLeaseValue` and `SliceObservedValue` are not `HolderBound`, so with no node record committed
/// their puts are applied. The live-arm control puts a `HolderBound` test value under the same keys and sees it refused, which pins both that
/// the arm is live and that `holderKey()` names the node's record.
class NodeRecordKeyFenceTest {
    private static final NodeId NODE = NodeId.nodeId("core-7").unwrap();
    private static final NodeId OTHER = NodeId.nodeId("core-8").unwrap();
    private static final Artifact ARTIFACT = Artifact.artifact("org.example:orders:1.0.0").unwrap();
    private static final LeaderValue LEADER = new LeaderValue(NODE, 5L);

    private record BoundValue(String holder) implements HolderBound {
        @Override
        public Option<String> boundHolder() {
            return Option.some(holder);
        }
    }

    private final List<Object> published = new ArrayList<>();
    private KVStore<StructuredKey, Object> store;

    @BeforeEach
    void setUp() {
        var router = MessageRouter.mutable();

        router.addRoute(ValuePut.class, (Consumer<ValuePut>) published::add);
        store = new KVStore<>(router,
                              new Serializer() {
                                  @Override
                                  public <T> void write(ByteBuf buffer, T value) {}
                              },
                              new Deserializer() {
                                  @Override
                                  public <T> T read(ByteBuf buffer) {
                                      return null;
                                  }
                              });
        apply(new KVCommand.Put<>(LeaderKey.INSTANCE, LEADER));
        published.clear();
    }

    private void apply(KVCommand<StructuredKey> command) {
        store.process(store.createBatch(List.of(command)));
    }

    private static NodeRecordValue record(NodePhase phase) {
        return NodeRecordValue.nodeRecordValue(1L,
                                               phase,
                                               NodeRecordRole.CORE,
                                               Option.none(),
                                               Option.none(),
                                               Option.none(),
                                               Option.none(),
                                               Option.none(),
                                               Option.none(),
                                               Option.none(),
                                               0L,
                                               0,
                                               Option.none());
    }

    private boolean leaderTransactionPut(NodeRecordKey key, NodeRecordValue value) {
        var mutation = new KVCommand.Mutation<StructuredKey, Object>(key, Option.none(), Option.option(value));
        var command = new KVCommand.LeaderTransaction<StructuredKey, Object>(key,
                                                                             "tx",
                                                                             LEADER,
                                                                             List.of(),
                                                                             List.of(mutation));

        return ((KVCommand.TransactionResult) store.process(store.createBatch(List.of(command)))
                                                   .getFirst()).accepted();
    }

    private boolean stored(StructuredKey key) {
        return store.get(key)
                    .isPresent();
    }

    @Test
    void bareNodeRecordPut_isDropped_withNoNotification_whileTheSamePutUnderAPlainKeyIsPublished() {
        var plain = NodeLeaseKey.nodeLeaseKey(NODE);

        apply(new KVCommand.Put<>(plain, NodeLeaseValue.nodeLeaseValue(1)));
        assertThat(published).as("control: a put under a plain key is published").hasSize(1);
        published.clear();
        var key = NodeRecordKey.nodeRecordKey(NODE);

        apply(new KVCommand.Put<>(key, record(NodePhase.RESERVED)));
        assertThat(stored(key)).as("a bare put of a node record is dropped").isFalse();
        assertThat(published).as("and publishes nothing").isEmpty();
    }

    @Test
    void leaderTransactionNodeRecordWrite_isApplied() {
        var key = NodeRecordKey.nodeRecordKey(NODE);

        assertThat(leaderTransactionPut(key,
                                        record(NodePhase.RESERVED))).as("the leader transaction commits the record")
                  .isTrue();
        assertThat(stored(key)).isTrue();
    }

    @Test
    void leaseAndObservedPuts_areApplied_withNoNodeRecordCommitted() {
        var lease = NodeLeaseKey.nodeLeaseKey(NODE);
        var observed = SliceObservedKey.sliceObservedKey(NODE, ARTIFACT);

        apply(new KVCommand.Put<>(lease, NodeLeaseValue.nodeLeaseValue(1)));
        apply(new KVCommand.Put<>(observed, mock(AetherValue.SliceObservedValue.class)));
        assertThat(stored(NodeRecordKey.nodeRecordKey(NODE))).as("precondition: no node record is committed").isFalse();
        assertThat(stored(lease)).as("INERT: the lease put is applied").isTrue();
        assertThat(stored(observed)).as("INERT: the observed put is applied").isTrue();
    }

    @Test
    void holderBoundPuts_underTheGuardedKeys_areRefused_whileNoRecordHoldsTheToken() {
        var lease = NodeLeaseKey.nodeLeaseKey(NODE);
        var observed = SliceObservedKey.sliceObservedKey(OTHER, ARTIFACT);

        apply(new KVCommand.Put<>(lease, new BoundValue("42")));
        apply(new KVCommand.Put<>(observed, new BoundValue("42")));
        assertThat(stored(lease)).as("live arm: a holder-bound lease write is refused with no record").isFalse();
        assertThat(stored(observed)).as("live arm: a holder-bound observed write is refused with no record").isFalse();
    }
}
