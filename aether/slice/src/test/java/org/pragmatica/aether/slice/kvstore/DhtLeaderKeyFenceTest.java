// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.slice.kvstore;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

import io.netty.buffer.ByteBuf;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.pragmatica.aether.artifact.ArtifactBase;
import org.pragmatica.aether.slice.kvstore.AetherKey.ArtifactPointerKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.EncryptionMarkerKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.GlobalDeleteLogKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.GlobalGcSweepKey;
import org.pragmatica.aether.slice.kvstore.AetherValue.ArtifactPointerValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.EncryptionMarkerValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.GlobalDeleteLogValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.GlobalGcSweepValue;
import org.pragmatica.cluster.state.kvstore.KVCommand;
import org.pragmatica.cluster.state.kvstore.KVStore;
import org.pragmatica.cluster.state.kvstore.KVStoreNotification.ValuePut;
import org.pragmatica.cluster.state.kvstore.LeaderKey;
import org.pragmatica.cluster.state.kvstore.LeaderValue;
import org.pragmatica.cluster.state.kvstore.StructuredKey;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.dht.api.GcStamp;
import org.pragmatica.lang.Option;
import org.pragmatica.messaging.MessageRouter;
import org.pragmatica.serialization.Deserializer;
import org.pragmatica.serialization.Serializer;

import static org.assertj.core.api.Assertions.assertThat;

/// DHT Wave 1 D3, through the real `KVStore` applier.
///
/// Invariant "only the leader writes the sweep stamp and the delete log" (single authority, OD-13(a)). Enforcer: the `LeaderAuthorizedKey`
/// marker on both keys, read by `KVStore.specialKey` ("a plain `Put` of such a key is dropped"), plus `leaderRefusal` for a transaction that names
/// a leader the store has not committed. Failing inputs: a bare `Put` of `GlobalGcSweepKey` or `GlobalDeleteLogKey(7)` is dropped; a
/// `LeaderTransaction` naming another leader is refused `RefusalKind.LEADER`. The in-run control puts under a plain key and sees the
/// notification, so the silence is the marker's.
///
/// Restore shape: `BackupRestoreCoordinator` applies the restored entries in `LeaderTransaction`s, so a restored leader-authorized key must still
/// be written by the committed leader. No precedent had a BACKED-UP leader-authorized key; the leader transaction below pins that the marker does
/// not close that door.
///
/// The encryption marker and the artifact pointer keep today's writers: a bare `Put` of either is applied.
class DhtLeaderKeyFenceTest {
    private static final NodeId LEADER_NODE = NodeId.nodeId("core-1").unwrap();
    private static final NodeId OTHER_NODE = NodeId.nodeId("core-2").unwrap();
    private static final LeaderValue LEADER = new LeaderValue(LEADER_NODE, 5L);
    private static final LeaderValue OTHER_LEADER = new LeaderValue(OTHER_NODE, 5L);
    private static final ArtifactBase BASE = ArtifactBase.artifactBase("org.example:orders-slice").unwrap();
    private static final GlobalGcSweepValue SWEEP = GlobalGcSweepValue.globalGcSweepValue(GcStamp.gcStamp(1, 1));
    private static final GlobalDeleteLogValue LOG = GlobalDeleteLogValue.globalDeleteLogValue(7, List.of());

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

    private static KVCommand<StructuredKey> fencedPut(StructuredKey key, Object value) {
        return KVCommand.FencedWrite.fencedWrite(List.of(new KVCommand.Put<StructuredKey, Object>(key, value)));
    }

    private KVCommand.TransactionResult leaderTransactionPut(LeaderValue leader, StructuredKey key, Object value) {
        var mutation = new KVCommand.Mutation<StructuredKey, Object>(key, Option.none(), Option.option(value));
        var command = new KVCommand.LeaderTransaction<StructuredKey, Object>(key, "tx", leader, List.of(), List.of(mutation));

        return (KVCommand.TransactionResult) store.process(store.createBatch(List.of(command))).getFirst();
    }

    private boolean stored(StructuredKey key) {
        return store.get(key).isPresent();
    }

    private void assertControlPublishes() {
        var plain = EncryptionMarkerKey.forNamespace("control").unwrap();

        // C-D6MODE-1 Q3: the marker key is FencedWriteOnly, so the control writes it through its one write path.
        apply(fencedPut(plain, EncryptionMarkerValue.encryptionMarkerValue(false)));
        assertThat(published).as("control: a fenced write under a plain key is published").hasSize(1);
        published.clear();
    }

    @Test
    void bareSweepStampPut_isDropped_withNoNotification() {
        assertControlPublishes();

        var key = GlobalGcSweepKey.globalGcSweepKey();

        apply(new KVCommand.Put<>(key, SWEEP));

        assertThat(stored(key)).as("a bare put of the sweep stamp is dropped").isFalse();
        assertThat(published).as("and publishes nothing").isEmpty();
    }

    @Test
    void bareDeleteLogPut_isDropped_withNoNotification() {
        assertControlPublishes();

        var key = GlobalDeleteLogKey.globalDeleteLogKey(7).unwrap();

        apply(new KVCommand.Put<>(key, LOG));

        assertThat(stored(key)).as("a bare put of a delete log is dropped").isFalse();
        assertThat(published).as("and publishes nothing").isEmpty();
    }

    @Test
    void restoreShapedLeaderTransaction_fromTheCommittedLeader_writesTheDeleteLogAndTheSweepStamp() {
        var log = GlobalDeleteLogKey.globalDeleteLogKey(7).unwrap();
        var sweep = GlobalGcSweepKey.globalGcSweepKey();

        assertThat(leaderTransactionPut(LEADER, log, LOG).accepted()).as("the committed leader writes the restored log").isTrue();
        assertThat(leaderTransactionPut(LEADER, sweep, SWEEP).accepted()).as("and the restored stamp").isTrue();
        assertThat(stored(log)).isTrue();
        assertThat(stored(sweep)).isTrue();
    }

    @Test
    void leaderTransaction_namingAnotherLeader_isRefusedLeader_andWritesNothing() {
        var log = GlobalDeleteLogKey.globalDeleteLogKey(7).unwrap();

        var result = leaderTransactionPut(OTHER_LEADER, log, LOG);

        assertThat(result.accepted()).isFalse();
        assertThat(result.refusal()).isEqualTo(Option.some(KVCommand.Refusal.refusal(KVCommand.RefusalKind.LEADER, Option.none())));
        assertThat(stored(log)).isFalse();
    }

    /// Restated from `bareEncryptionMarkerAndArtifactPointerPuts_areApplied_theyKeepTodaysWriters` (#4228, C-D6MODE-1 Q3): the marker's
    /// writer is now a fenced write (EncryptionMarkerKey is FencedWriteOnly), which a leader-free key still admits; the pointer keeps its bare put.
    @Test
    void encryptionMarkerFencedWriteAndBareArtifactPointerPut_areApplied_theyKeepTodaysWriters() {
        var marker = EncryptionMarkerKey.forNamespace("orders-ns").unwrap();
        var pointer = ArtifactPointerKey.artifactPointerKey(BASE, "1.0.0", "slice.jar").unwrap();

        apply(fencedPut(marker, EncryptionMarkerValue.encryptionMarkerValue(true)));
        apply(new KVCommand.Put<>(pointer, ArtifactPointerValue.artifactPointerValue(new byte[32], Option.none())));

        assertThat(stored(marker)).as("no leader authorization: a fenced write of the encryption marker is applied").isTrue();
        assertThat(stored(pointer)).as("no marker: a bare put of the pointer is applied").isTrue();
    }
}
