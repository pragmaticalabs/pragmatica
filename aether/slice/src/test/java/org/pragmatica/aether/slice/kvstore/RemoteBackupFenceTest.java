// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.slice.kvstore;

import java.util.List;
import java.util.Set;

import io.netty.buffer.ByteBuf;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.pragmatica.aether.slice.kvstore.AetherKey.BackupRemoteKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.Streams.LandingMarkKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.Streams.PartitionMetaKey;
import org.pragmatica.aether.slice.kvstore.AetherValue.BackupRemoteState;
import org.pragmatica.aether.slice.kvstore.AetherValue.BackupRemoteValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.Streams.LandingMarkValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.Streams.PartitionEpochStart;
import org.pragmatica.aether.slice.kvstore.AetherValue.Streams.PartitionMetaValue;
import org.pragmatica.aether.slice.stream.OwnerEpoch;
import org.pragmatica.aether.slice.stream.StreamUid;
import org.pragmatica.cluster.state.kvstore.IncarnationTag;
import org.pragmatica.cluster.state.kvstore.KVCommand;
import org.pragmatica.cluster.state.kvstore.KVCommand.Refusal;
import org.pragmatica.cluster.state.kvstore.KVCommand.RefusalKind;
import org.pragmatica.cluster.state.kvstore.KVStore;
import org.pragmatica.cluster.state.kvstore.LeaderKey;
import org.pragmatica.cluster.state.kvstore.LeaderValue;
import org.pragmatica.cluster.state.kvstore.ReplicaEntry;
import org.pragmatica.cluster.state.kvstore.StructuredKey;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.lang.Option;
import org.pragmatica.messaging.MessageRouter;
import org.pragmatica.serialization.Deserializer;
import org.pragmatica.serialization.Serializer;

import static org.assertj.core.api.Assertions.assertThat;

/// The applier fences of the two backup keys (#2981) through a real `KVStore` with the real keys and values. Every write is a leader transaction
/// whose expected value is the committed one, so a refusal comes from the fence and not from a stale witness.
///
/// Invariant 1, "the committed fact that a remote backup is configured is never lost by a plain write or a removal". Enforcer: `TransitionFenced` on
/// `BackupRemoteValue`.
///
/// Invariant 2, "a landing mark never lowers in the order (term, revision)". Enforcer: `ScopedMonotonic` on `LandingMarkValue`.
///
/// It also needs "no landing mark is removed while the metadata of its partition is committed". Enforcer: `PresenceGuarded` on `LandingMarkKey`.
///
/// Invariant 3, "a landing mark is written only beside the committed metadata of its own partition". Enforcer: `PresenceGuarded` on `LandingMarkKey`.
///
/// Invariant 4, "each of the two keys holds only a value of its own type", which 1 and 2 need: their fences compare values of one type.
/// Enforcer: `ValueTypedKey` on both keys.
class RemoteBackupFenceTest {
    private record PlainValue(String text) {}

    private static final LeaderValue LEADER = new LeaderValue(NodeId.nodeId("core-7").unwrap(), 5L);
    private static final StreamUid UID = StreamUid.streamUid(11L, 22L);
    private static final StreamUid OTHER_UID = StreamUid.streamUid(11L, 23L);
    private static final BackupRemoteKey REMOTE_KEY = BackupRemoteKey.INSTANCE;
    private static final BackupRemoteValue REMOTE = BackupRemoteValue.backupRemoteValue(BackupRemoteState.REMOTE);
    private static final BackupRemoteValue NO_REMOTE = BackupRemoteValue.backupRemoteValue(BackupRemoteState.NO_REMOTE);
    private static final BackupRemoteValue UNKNOWN = BackupRemoteValue.backupRemoteValue(BackupRemoteState.UNKNOWN);
    private static final LandingMarkKey MARK_KEY = LandingMarkKey.landingMarkKey(UID, 2).unwrap();
    private static final LandingMarkValue MARK = LandingMarkValue.landingMarkValue(3L, 40L);

    private KVStore<StructuredKey, Object> store;
    private int sequence;

    @BeforeEach
    void setUp() {
        store = new KVStore<>(MessageRouter.mutable(),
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
        store.process(store.createBatch(List.of(new KVCommand.Put<StructuredKey, Object>(LeaderKey.INSTANCE, LEADER))));
    }

    /// The refusal of a leader transaction that replaces the committed value of `key`, none when it was applied.
    private Option<Refusal> replace(StructuredKey key, Option<Object> replacement) {
        return submit(List.of(new KVCommand.Mutation<>(key, store.get(key), replacement)));
    }

    /// The refusal of one leader transaction that removes both keys, in this order.
    private Option<Refusal> removeTogether(StructuredKey first, StructuredKey second) {
        return submit(List.of(new KVCommand.Mutation<>(first, store.get(first), Option.none()),
                              new KVCommand.Mutation<>(second, store.get(second), Option.none())));
    }

    private Option<Refusal> submit(List<KVCommand.Mutation<StructuredKey, Object>> mutations) {
        var command = new KVCommand.LeaderTransaction<StructuredKey, Object>(mutations.getFirst().key(), "tx-" + sequence++, LEADER, List.of(), mutations);

        return ((KVCommand.TransactionResult) store.process(store.createBatch(List.of(command))).getFirst()).refusal();
    }

    private Option<Refusal> write(StructuredKey key, Object value) {
        return replace(key, Option.some(value));
    }

    private Option<Refusal> remove(StructuredKey key) {
        return replace(key, Option.none());
    }

    private void committed(StructuredKey key, Object value) {
        assertThat(write(key, value)).as("precondition: %s commits", value).isEqualTo(Option.none());
        assertThat(store.get(key)).isEqualTo(Option.some(value));
    }

    /// Applies one replicated effect, which no applier rule judges.
    private void replicated(StructuredKey key, Object value) {
        var entry = new ReplicaEntry(IncarnationTag.NONE, 100L, 100L, "effects-1", List.of(new KVCommand.Put<StructuredKey, Object>(key, value)));

        assertThat(store.applyEffects(entry).isSuccess()).as("precondition: the effect applies").isTrue();
        assertThat(store.get(key)).isEqualTo(Option.some(value));
    }

    /// Two steps: the first write carries no start, and the first start of the term follows.
    private void committedPartition(StreamUid uid, int partition) {
        var epoch = OwnerEpoch.ownerEpoch(1, 2).unwrap();
        var key = PartitionMetaKey.partitionMetaKey(uid, partition).unwrap();

        committed(key, partitionMeta(epoch, List.of(), 6L));
        committed(key, partitionMeta(epoch, List.of(PartitionEpochStart.partitionEpochStart(epoch, 0L)), 7L));
    }

    private static PartitionMetaValue partitionMeta(OwnerEpoch epoch, List<PartitionEpochStart> starts, long revision) {
        var node = StorageId.storageId("00000000-0000-0000-0000-000000000001").unwrap();

        return PartitionMetaValue.partitionMetaValue(node,
                                                     node,
                                                     epoch,
                                                     Set.of(node),
                                                     Set.of(node),
                                                     starts,
                                                     Option.none(),
                                                     1,
                                                     revision);
    }

    private void assertRefusedByTheArm(Option<Refusal> refusal, StructuredKey key) {
        assertThat(refusal).isEqualTo(Option.some(Refusal.refusal(RefusalKind.ARM, Option.some(key))));
    }

    @Test
    void remote_isWritten_overAnAbsentKey() {
        committed(REMOTE_KEY, REMOTE);
    }

    @Test
    void remote_isWritten_overNoRemote_andOverItself() {
        committed(REMOTE_KEY, NO_REMOTE);
        committed(REMOTE_KEY, NO_REMOTE);
        committed(REMOTE_KEY, REMOTE);
        committed(REMOTE_KEY, REMOTE);
    }

    @Test
    void noRemote_overACommittedRemote_isRefused() {
        committed(REMOTE_KEY, REMOTE);

        assertRefusedByTheArm(write(REMOTE_KEY, NO_REMOTE), REMOTE_KEY);
        assertThat(store.get(REMOTE_KEY)).as("the remote stays configured").isEqualTo(Option.some(REMOTE));
    }

    @Test
    void removal_ofACommittedRemote_isRefused() {
        committed(REMOTE_KEY, REMOTE);

        assertThat(remove(REMOTE_KEY).isPresent()).as("a removal and a first write of no remote are the refused step in two").isTrue();
        assertThat(store.get(REMOTE_KEY)).as("the remote stays configured").isEqualTo(Option.some(REMOTE));
    }

    @Test
    void unknown_isNeverWritten() {
        assertRefusedByTheArm(write(REMOTE_KEY, UNKNOWN), REMOTE_KEY);
        assertThat(store.get(REMOTE_KEY)).isEqualTo(Option.none());

        committed(REMOTE_KEY, REMOTE);
        assertRefusedByTheArm(write(REMOTE_KEY, UNKNOWN), REMOTE_KEY);
        assertThat(store.get(REMOTE_KEY)).isEqualTo(Option.some(REMOTE));
    }

    /// A value this build cannot read may stand for a remote, so only REMOTE replaces it. No leader transaction commits such a value, so it is
    /// seeded as a replica gets it: as an effect that is applied without a rule.
    @Test
    void noRemote_overACommittedValueThatIsNotReadable_isRefused_andRemoteIsAdmitted() {
        var unreadable = new PlainValue("written by another build");

        replicated(REMOTE_KEY, unreadable);

        assertRefusedByTheArm(write(REMOTE_KEY, NO_REMOTE), REMOTE_KEY);
        assertThat(store.get(REMOTE_KEY)).isEqualTo(Option.some(unreadable));
        committed(REMOTE_KEY, REMOTE);
    }

    /// Of the three states, only the codec sentinel is refused.
    @Test
    void restoreRefusal_namesOnlyTheUnknownState() {
        assertThat(UNKNOWN.restoreRefusal().isPresent()).isTrue();
        assertThat(REMOTE.restoreRefusal()).isEqualTo(Option.none());
        assertThat(NO_REMOTE.restoreRefusal()).isEqualTo(Option.none());
    }

    @Test
    void mark_advances_inTheOrderOfTermAndRevision() {
        committedPartition(UID, 2);
        committed(MARK_KEY, MARK);
        committed(MARK_KEY, MARK);
        committed(MARK_KEY, LandingMarkValue.landingMarkValue(3L, 41L));
        committed(MARK_KEY, LandingMarkValue.landingMarkValue(4L, 5L));
    }

    @Test
    void mark_ofTheSameTerm_atALowerRevision_isRefused() {
        committedPartition(UID, 2);
        committed(MARK_KEY, MARK);

        assertRefusedByTheArm(write(MARK_KEY, LandingMarkValue.landingMarkValue(3L, 39L)), MARK_KEY);
        assertThat(store.get(MARK_KEY)).isEqualTo(Option.some(MARK));
    }

    @Test
    void mark_ofAnOlderTerm_isRefused_evenAtAHigherRevision() {
        committedPartition(UID, 2);
        committed(MARK_KEY, MARK);

        assertRefusedByTheArm(write(MARK_KEY, LandingMarkValue.landingMarkValue(2L, 90L)), MARK_KEY);
        assertThat(store.get(MARK_KEY)).isEqualTo(Option.some(MARK));
    }

    /// Partition 0 of the same stream and partition 2 of another one are committed, so a guard on any key but the mark's own partition admits it.
    @Test
    void mark_ofAPartitionWithoutCommittedMetadata_isRefused() {
        committedPartition(UID, 0);
        committedPartition(OTHER_UID, 2);

        assertRefusedByTheArm(write(MARK_KEY, MARK), MARK_KEY);
        assertThat(store.get(MARK_KEY)).isEqualTo(Option.none());

        committedPartition(UID, 2);
        committed(MARK_KEY, MARK);
    }

    /// A removal and then a first write would lower the mark in two steps, so the first of them is refused while the partition exists.
    @Test
    void mark_isNotRemoved_whileTheMetadataOfItsPartitionIsCommitted() {
        committedPartition(UID, 2);
        committed(MARK_KEY, MARK);

        assertRefusedByTheArm(remove(MARK_KEY), MARK_KEY);
        assertRefusedByTheArm(write(MARK_KEY, LandingMarkValue.landingMarkValue(3L, 39L)), MARK_KEY);
        assertThat(store.get(MARK_KEY)).isEqualTo(Option.some(MARK));
    }

    @Test
    void mark_isRemoved_onceTheMetadataOfItsPartitionIsGone() {
        committedPartition(UID, 2);
        committed(MARK_KEY, MARK);
        assertThat(remove(PartitionMetaKey.partitionMetaKey(UID, 2).unwrap())).as("precondition: the metadata is removed").isEqualTo(Option.none());

        assertThat(remove(MARK_KEY)).isEqualTo(Option.none());
        assertThat(store.get(MARK_KEY)).isEqualTo(Option.none());
    }

    /// The delete of a partition: one leader transaction ends its metadata and its mark, in either order, and no later mark brings one back.
    @Test
    void deleteOfAPartitionWithAMark_leavesNeither_andAMarkWrittenAfterwardsIsRefused() {
        var metaKey = PartitionMetaKey.partitionMetaKey(UID, 2).unwrap();

        for (var order : List.of(List.<StructuredKey>of(metaKey, MARK_KEY), List.<StructuredKey>of(MARK_KEY, metaKey))) {
            committedPartition(UID, 2);
            committed(MARK_KEY, MARK);

            assertThat(removeTogether(order.getFirst(), order.getLast())).as("delete in the order %s", order).isEqualTo(Option.none());
            assertThat(store.get(metaKey)).isEqualTo(Option.none());
            assertThat(store.get(MARK_KEY)).isEqualTo(Option.none());

            assertRefusedByTheArm(write(MARK_KEY, MARK), MARK_KEY);
            assertThat(store.get(MARK_KEY)).isEqualTo(Option.none());
        }
    }

    /// The metadata is committed before the transaction and gone after it.
    @Test
    void mark_besideTheRemovalOfItsMetadata_isRefused_inEitherOrder() {
        var metaKey = PartitionMetaKey.partitionMetaKey(UID, 2).unwrap();

        committedPartition(UID, 2);
        var metadata = store.get(metaKey);
        var removal = new KVCommand.Mutation<StructuredKey, Object>(metaKey, metadata, Option.none());
        var mark = new KVCommand.Mutation<StructuredKey, Object>(MARK_KEY, Option.none(), Option.some(MARK));

        assertRefusedByTheArm(submit(List.of(removal, mark)), MARK_KEY);
        assertRefusedByTheArm(submit(List.of(mark, removal)), MARK_KEY);
        assertThat(store.get(metaKey)).as("the metadata stays").isEqualTo(metadata);
        assertThat(store.get(MARK_KEY)).isEqualTo(Option.none());
    }

    /// [LandingMarkValue] is leader-authorized as the setting is, so only the type of the value tells them apart.
    @Test
    void aValueOfAnotherType_overACommittedRemote_isRefused() {
        committed(REMOTE_KEY, REMOTE);

        assertRefusedByTheArm(write(REMOTE_KEY, MARK), REMOTE_KEY);
        assertThat(store.get(REMOTE_KEY)).as("the remote stays configured").isEqualTo(Option.some(REMOTE));
    }

    @Test
    void aValueOfAnotherType_overACommittedMark_isRefused() {
        committedPartition(UID, 2);
        committed(MARK_KEY, MARK);

        assertRefusedByTheArm(write(MARK_KEY, REMOTE), MARK_KEY);
        assertThat(store.get(MARK_KEY)).as("the mark stays").isEqualTo(Option.some(MARK));
    }

    @Test
    void aValueOfAnotherType_overAnAbsentKey_isRefused() {
        committedPartition(UID, 2);

        assertRefusedByTheArm(write(REMOTE_KEY, MARK), REMOTE_KEY);
        assertRefusedByTheArm(write(MARK_KEY, REMOTE), MARK_KEY);
        assertThat(store.get(REMOTE_KEY)).isEqualTo(Option.none());
        assertThat(store.get(MARK_KEY)).isEqualTo(Option.none());
    }
}
