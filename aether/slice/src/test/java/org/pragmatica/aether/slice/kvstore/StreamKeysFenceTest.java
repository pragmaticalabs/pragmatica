// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.slice.kvstore;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;

import io.netty.buffer.ByteBuf;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.pragmatica.aether.artifact.Artifact;
import org.pragmatica.aether.slice.kvstore.AetherKey.NodeRecordKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.Streams.ConsumerGroupKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.Streams.CursorKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.Streams.DeclaredLossKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.Streams.PartitionMetaKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.Streams.StreamDefKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.Streams.StreamHolderKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.Streams.StreamNameIndexKey;
import org.pragmatica.aether.slice.kvstore.AetherValue.Streams.ConsumerGroupValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.Streams.CursorValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.Streams.GroupKind;
import org.pragmatica.aether.slice.kvstore.AetherValue.Streams.PartitionMetaValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.Streams.StreamHolderValue;
import org.pragmatica.aether.slice.resource.ResourceAddress;
import org.pragmatica.aether.slice.stream.ConsumerGroupId;
import org.pragmatica.aether.slice.stream.OwnerEpoch;
import org.pragmatica.aether.slice.stream.StreamAddress;
import org.pragmatica.aether.slice.stream.StreamUid;
import org.pragmatica.cluster.state.kvstore.TransitionFenced;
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

import static org.mockito.Mockito.when;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.assertj.core.api.Assertions.assertThat;

/// Streams Wave 1 lane K, the applier fences of `AetherKey.Streams` through a real `KVStore` with the real keys and values.
///
/// Invariant 3, "a cursor is written only by the committed assignee" (A-STR-1 Q6). Enforcer: `AssignmentGuarded` on `CursorKey`, whose `guardKey`
/// is `Streams.ConsumerGroupKey(uid, group)` of the cursor's own uid and group. Failing inputs: a cursor whose `groupGeneration` is not the
/// committed generation, a cursor with no committed group, a cursor beside another group's or another stream's committed group; control: the
/// matching generation is admitted.
///
/// Invariant 4, "the control plane is written by the leader". The V values of the four control-plane keys are `LeaderAuthorized` and the store takes no
/// other type under these keys, so the failing input is a bare `Put` of the declared value; plus a bare `Remove`, refused. No put here isolates the
/// `LeaderAuthorizedKey` marker from the value's; `KVStoreLeaderAuthorizedKeyTest` pins the key marker.
///
/// Holder (C-K-HOLDER). Enforcer: `HolderGuarded` on `StreamHolderKey` (holder key `NodeRecordKey(node)`) with `StreamHolderValue` as `HolderBound`.
/// Failing input: a `FencedWrite` put bound to a superseded boot token while the committed node record names the new one; controls: the live
/// token is admitted, a value bound to none passes. No bare `Put` of the holder key is submitted: it is `FencedWriteOnly`.
class StreamKeysFenceTest {
    /// Outside the `AetherKey` family, so the write rule table states no value type for it.
    private record PlainKey() implements StructuredKey {}

    private static final NodeId NODE = NodeId.nodeId("core-7").unwrap();
    private static final LeaderValue LEADER = new LeaderValue(NODE, 5L);
    private static final StreamUid UID = StreamUid.streamUid(11L, 22L);
    private static final StreamUid OTHER_UID = StreamUid.streamUid(11L, 23L);
    private static final ConsumerGroupId GROUP = ConsumerGroupId.consumerGroupId("orders", "fold");
    private static final ConsumerGroupId OTHER_GROUP = ConsumerGroupId.consumerGroupId("orders", "audit");
    private static final OwnerEpoch EPOCH = OwnerEpoch.ownerEpoch(1, 2).unwrap();
    private static final Artifact ARTIFACT = Artifact.artifact("org.example:orders:1.0.0").unwrap();
    private static final StreamAddress ADDRESS = StreamAddress.streamAddress("orders:events:1.0.0").unwrap();

    private final List<Object> published = new ArrayList<>();
    private KVStore<StructuredKey, Object> store;
    private int sequence;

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

    private boolean leaderWrite(StructuredKey key, Object value) {
        var mutation = new KVCommand.Mutation<StructuredKey, Object>(key, Option.none(), Option.option(value));
        var command = new KVCommand.LeaderTransaction<StructuredKey, Object>(key, "tx-" + sequence++, LEADER, List.of(), List.of(mutation));

        return ((KVCommand.TransactionResult) store.process(store.createBatch(List.of(command))).getFirst()).accepted();
    }

    private void fencedPut(StructuredKey key, Object value) {
        apply(new KVCommand.FencedWrite<StructuredKey, Object>("fw-" + sequence++, List.of(new KVCommand.Put<StructuredKey, Object>(key, value))));
    }

    private boolean stored(StructuredKey key) {
        return store.get(key).isPresent();
    }

    private static ConsumerGroupValue group(long generation) {
        return ConsumerGroupValue.consumerGroupValue(generation, Map.of(), GroupKind.DECLARATIVE);
    }

    private static CursorValue cursor(long groupGeneration) {
        return CursorValue.cursorValue(5L, EPOCH, 0L, 1_000L, groupGeneration);
    }

    private static CursorKey cursorKey(StreamUid uid, ConsumerGroupId group) {
        return CursorKey.cursorKey(uid, group, 0).unwrap();
    }

    @Test
    void cursorPut_withTheCommittedGeneration_isAdmitted() {
        var key = cursorKey(UID, GROUP);

        assertThat(leaderWrite(ConsumerGroupKey.consumerGroupKey(UID, GROUP), group(1))).as("precondition: the group commits").isTrue();

        apply(new KVCommand.Put<>(key, cursor(1)));

        assertThat(stored(key)).as("control: the matching generation is admitted").isTrue();
    }

    @Test
    void cursorPut_withAGenerationThatIsNotTheCommittedOne_isRefused() {
        var key = cursorKey(UID, GROUP);

        leaderWrite(ConsumerGroupKey.consumerGroupKey(UID, GROUP), group(1));
        apply(new KVCommand.Put<>(key, cursor(2)));

        assertThat(stored(key)).as("a cursor stamped with generation 2 beside a committed generation 1").isFalse();
    }

    @Test
    void cursorPut_withNoCommittedGroup_isRefused() {
        var key = cursorKey(UID, GROUP);

        apply(new KVCommand.Put<>(key, cursor(1)));

        assertThat(stored(key)).as("no group is committed, so there is no assignment for the cursor to belong to").isFalse();
    }

    @Test
    void cursorPut_besideAnotherGroupsOrAnotherStreamsAuthority_isRefused() {
        var key = cursorKey(UID, GROUP);

        leaderWrite(ConsumerGroupKey.consumerGroupKey(UID, OTHER_GROUP), group(1));
        leaderWrite(ConsumerGroupKey.consumerGroupKey(OTHER_UID, GROUP), group(1));
        apply(new KVCommand.Put<>(key, cursor(1)));

        assertThat(stored(key)).as("the guard names the group of THIS uid and group, never a neighbour's").isFalse();
    }

    @Test
    void cursorGuardKey_isTheStreamsGroupKeyOfTheSameUidAndGroup() {
        var key = cursorKey(UID, GROUP);

        assertThat(key.guardKey()).isEqualTo(ConsumerGroupKey.consumerGroupKey(UID, GROUP));
        assertThat(key.guardKey()).as("not the legacy consumer-group key").isNotInstanceOf(AetherKey.ConsumerGroupKey.class);
    }

    @Test
    void barePutOfTheDeclaredValue_underAControlPlaneKey_isDropped_withNoNotification() {
        var plain = new PlainKey();

        apply(new KVCommand.Put<>(plain, "control"));
        assertThat(published).as("control: a plain key publishes").hasSize(1);
        published.clear();

        var keys = List.<StructuredKey>of(PartitionMetaKey.partitionMetaKey(UID, 0).unwrap(),
                                          StreamDefKey.streamDefKey(UID),
                                          StreamNameIndexKey.streamNameIndexKey(ADDRESS),
                                          ConsumerGroupKey.consumerGroupKey(UID, GROUP),
                                          lossKey());

        keys.forEach(key -> apply(new KVCommand.Put<>(key, declaredValue(key))));

        assertThat(keys).as("a bare put under a leader-authorized key").noneMatch(this::stored);
        assertThat(published).as("and publishes nothing").isEmpty();
    }

    @Test
    void leaderTransaction_writesTheControlPlaneKeys_andABareRemoveIsRefused() {
        var keys = List.<StructuredKey>of(PartitionMetaKey.partitionMetaKey(UID, 0).unwrap(),
                                          StreamDefKey.streamDefKey(UID),
                                          StreamNameIndexKey.streamNameIndexKey(ADDRESS),
                                          ConsumerGroupKey.consumerGroupKey(UID, GROUP),
                                          lossKey());

        keys.forEach(key -> assertThat(leaderWrite(key, declaredValue(key))).as(key.toString()).isTrue());
        keys.forEach(key -> apply(new KVCommand.Remove<StructuredKey>(key, Option.none())));

        assertThat(keys).as("a bare Remove of a leader-authorized key").allMatch(this::stored);
    }

    /// `ValueTypedKey` on `PartitionMetaKey`: without it a value of another type passes the table of legal steps unjudged, because the table is
    /// asked through the value.
    @Test
    void leaderTransaction_ofAnotherValueType_underAPartitionMetaKey_isRefused() {
        var key = PartitionMetaKey.partitionMetaKey(UID, 0).unwrap();

        assertThat(leaderWrite(key, "leader")).as("over an absent key").isFalse();
        assertThat(stored(key)).isFalse();
        assertThat(leaderWrite(key, firstRow())).as("control: its own type").isTrue();
    }

    private static PartitionMetaValue firstRow() {
        var node = StorageId.storageId("00000000-0000-0000-0000-000000000001").unwrap();

        return PartitionMetaValue.partitionMetaValue(node, node, EPOCH, Set.of(node), Set.of(node), List.of(), Option.none(), 1, 1L);
    }

    private static DeclaredLossKey lossKey() {
        return DeclaredLossKey.declaredLossKey(UID, 0, EPOCH).unwrap();
    }

    /// A value of the type the write rule table names for the key, so that a drop is not decided by the type.
    private static Object declaredValue(StructuredKey key) {
        var value = mock(((AetherKey) key).valueType());

        if (value instanceof TransitionFenced transition) {
            when(transition.admitsFrom(any())).thenReturn(true);
        }

        return value;
    }

    private void commitNodeRecordHolding(long bootToken) {
        var value = AetherValue.NodeRecordValue.nodeRecordValue(1L,
                                                               NodePhase.ACTIVE,
                                                               NodeRecordRole.CORE,
                                                               Option.none(),
                                                               Option.none(),
                                                               Option.none(),
                                                               Option.some(BootToken.bootToken(bootToken)),
                                                               Option.none(),
                                                               Option.none(),
                                                               Option.none(),
                                                               0L,
                                                               0,
                                                               Option.none());

        assertThat(leaderWrite(NodeRecordKey.nodeRecordKey(NODE), value)).as("precondition: the node record commits").isTrue();
    }

    private static String token(long bootToken) {
        return BootToken.bootToken(bootToken).asHolderToken();
    }

    private static StreamHolderKey holderKey() {
        return StreamHolderKey.streamHolderKey(UID, NODE, ARTIFACT, 1L).unwrap();
    }

    @Test
    void holderPut_boundToASupersededBootToken_isRefused() {
        commitNodeRecordHolding(8L);

        fencedPut(holderKey(), StreamHolderValue.streamHolderValue(1_000L, 1L, Option.some(token(7L))));

        assertThat(stored(holderKey())).as("the node record names token 8; a put bound to 7 is a removed incarnation's late write").isFalse();
    }

    @Test
    void holderPut_boundToTheLiveBootToken_isAdmitted() {
        commitNodeRecordHolding(8L);

        fencedPut(holderKey(), StreamHolderValue.streamHolderValue(1_000L, 1L, Option.some(token(8L))));

        assertThat(stored(holderKey())).as("control: the live token is admitted").isTrue();
    }

    @Test
    void holderPut_boundToNone_passes() {
        commitNodeRecordHolding(8L);

        fencedPut(holderKey(), StreamHolderValue.streamHolderValue(1_000L, 1L, Option.none()));

        assertThat(stored(holderKey())).as("a value bound to no holder is not gated (the HolderGuarded contract)").isTrue();
    }

    @Test
    void holderKey_namesTheNodeRecordOfItsNode() {
        assertThat(holderKey().holderKey()).isEqualTo(Option.some(NodeRecordKey.nodeRecordKey(NODE)));
    }
}
