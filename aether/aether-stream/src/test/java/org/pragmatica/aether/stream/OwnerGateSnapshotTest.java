// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.

package org.pragmatica.aether.stream;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.pragmatica.aether.slice.ConsistencyMode;
import org.pragmatica.aether.slice.RetentionPolicy;
import org.pragmatica.aether.slice.StreamCompression;
import org.pragmatica.aether.slice.StreamConfig;
import org.pragmatica.aether.slice.generation.Epoch;
import org.pragmatica.aether.slice.kvstore.AetherValue.StreamPartitionOwnershipValue;
import org.pragmatica.aether.stream.replication.ReplicaRegistry;
import org.pragmatica.aether.stream.replication.ReplicaSetController;
import org.pragmatica.aether.stream.replication.ReplicationManager;
import org.pragmatica.aether.stream.replication.ReplicationMessage;
import org.pragmatica.aether.stream.replication.ReplicationMessage.CommitAdvance;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.net.WriteOutcome;
import org.pragmatica.hlc.HlcTimestamp;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.fail;
import static org.pragmatica.aether.stream.StreamPartitionManager.streamPartitionManager;
import static org.pragmatica.aether.stream.replication.ReplicaRegistry.replicaRegistry;
import static org.pragmatica.aether.stream.replication.ReplicationManager.replicationManager;
import static org.pragmatica.aether.stream.replication.ReplicationMessage.ReplicateAck.replicateAck;

/// C-4110-1 (#4110): every action taken under an ownership gate uses the record the gate read. The gate check and the epoch an
/// announced mark carries come from ONE snapshot of the owner record; nothing re-reads the epoch after the gate. Each test
/// replaces the owner record (and the committed epoch) with the next epoch's AFTER the gate passed under the old record and
/// BEFORE the mark is sent, then asserts no [CommitAdvance] carries the new epoch for a mark gated under the old one (#3325).
/// The replacement runs from a seam the production path itself calls (the partition log's `committed` event, or the gate's
/// last read), so the interleaving is the same on every run: no timing, no sleeps. One test per distinct announcing path:
/// the ring's serial notifier (a visible advance), the owner tick with a visible position, the owner tick with an empty log.
class OwnerGateSnapshotTest {
    private static final String STREAM = "orders";
    private static final int PARTITION = 0;
    private static final NodeId SELF = NodeId.randomNodeId();
    private static final NodeId PEER = NodeId.randomNodeId();
    private static final Epoch OLD_EPOCH = Epoch.epoch(1L, 1L, 1L);
    private static final Epoch NEW_EPOCH = Epoch.epoch(2L, 1L, 1L);
    private static final StreamPartitionOwnershipValue OLD_RECORD = ownership(OLD_EPOCH, 1L);
    private static final StreamPartitionOwnershipValue NEW_RECORD = ownership(NEW_EPOCH, 2L);
    private static final long AWAIT_NANOS = 10_000_000_000L;

    private final AtomicReference<Option<StreamPartitionOwnershipValue>> record = new AtomicReference<>(Option.some(OLD_RECORD));
    private final AtomicReference<Epoch> committedEpoch = new AtomicReference<>(OLD_EPOCH);
    private final AtomicBoolean replaceArmed = new AtomicBoolean(false);
    private final AtomicBoolean replaced = new AtomicBoolean(false);
    private final List<CommitAdvance> announced = new CopyOnWriteArrayList<>();
    private StreamPartitionManager manager;
    private ReplicationManager replication;

    @AfterEach
    void closeManager() {
        Option.option(manager).onPresent(StreamPartitionManager::close);
    }

    /// The ring's serial notifier: a visible advance runs `announceVisible` there, passes the gate under the old record, and the
    /// record is replaced by the next epoch's before `sendMark` reads the epoch.
    @Test
    void notifierMark_gatedUnderTheOldRecord_isNotAnnouncedUnderTheNewEpoch() {
        ownerWithOneRecord();
        replaceAfterTheGateOnTheNextCommittedEvent();
        replication.handleAck(replicateAck(PEER, STREAM, PARTITION, 0L));
        awaitReplaced();
        awaitNotifierIdle();

        assertThat(replaced.get()).as("control: the record was replaced between the gate and the send").isTrue();
        assertThat(announced).as("control: the mark was announced").isNotEmpty();
        assertNoMarkUnderTheNewEpoch();
    }

    /// The owner tick (`repeatVisible`) repeating a visible position: the same gate and send, on the tick's thread.
    @Test
    void tickMark_gatedUnderTheOldRecord_isNotAnnouncedUnderTheNewEpoch() {
        ownerWithOneRecord();
        replication.handleAck(replicateAck(PEER, STREAM, PARTITION, 0L));
        awaitNotifierIdle();
        announced.clear();
        replaceAfterTheGateOnTheNextCommittedEvent();
        manager.repeatVisible();

        assertThat(replaced.get()).as("control: the record was replaced between the gate and the send").isTrue();
        assertThat(announced).as("control: the mark was announced").isNotEmpty();
        assertNoMarkUnderTheNewEpoch();
    }

    /// The owner tick announcing the empty log's `-1` (`announceEmptyLog`): no partition-log event precedes the send, so the
    /// record is replaced by the gate's last read (the activation check) returning, which is the last step before the send.
    @Test
    void emptyLogMark_gatedUnderTheOldRecord_isNotAnnouncedUnderTheNewEpoch() {
        wire();
        manager.ownerActivated((_, _, _) -> activatedThenReplaceOnce());
        manager.placementRoleSupplier((_, _) -> ReplicaSetController.Role.OWNER);
        createStream();
        assertThat(manager.partitionBuffer(STREAM, PARTITION).map(OffHeapRingBuffer::durableOffset)
                          .or(Long.MIN_VALUE)).as("control: the owner's ring exists and is empty")
                                              .isEqualTo(-1L);
        replaceArmed.set(true);
        manager.repeatVisible();

        assertThat(replaced.get()).as("control: the record was replaced after the gate passed").isTrue();
        assertThat(announced).as("control: the empty log was announced")
                             .extracting(CommitAdvance::committedThrough)
                             .containsOnly(-1L)
                             .isNotEmpty();
        assertNoMarkUnderTheNewEpoch();
    }

    private void assertNoMarkUnderTheNewEpoch() {
        assertThat(announced).as("a mark gated under epoch %s must not be announced under epoch %s (#3325)", OLD_EPOCH, NEW_EPOCH)
                             .extracting(CommitAdvance::ownerEpoch)
                             .doesNotContain(NEW_EPOCH);
    }

    /// An owner (CF 2, lease valid, record naming it, activated) holding one record, visible at -1 until the peer acks.
    private void ownerWithOneRecord() {
        wire();
        manager.placementRoleSupplier((_, _) -> ReplicaSetController.Role.OWNER);
        createStream();
        manager.publishLocal(STREAM, PARTITION, "e0".getBytes(UTF_8), 1L)
               .onFailure(cause -> fail("publish failed: " + cause.message()));
    }

    private void wire() {
        ReplicaRegistry registry = replicaRegistry();

        registry.registerReplica(STREAM, PARTITION, SELF);
        registry.registerReplica(STREAM, PARTITION, PEER);
        replication = replicationManager(SELF, registry, this::recordAnnouncement);
        manager = streamPartitionManager(Long.MAX_VALUE, EvictionListener.NOOP, replication);
        manager.ownerLease(() -> true);
        manager.ownershipRecords((_, _) -> record.get());
        manager.ownerWriteAdmission((_, _) -> Option.none());
        manager.ownerActivated((_, _, _) -> true);
        manager.ownerEpochSource((_, _) -> committedEpoch.get());
    }

    private void createStream() {
        manager.createStream(streamConfig())
               .onFailure(cause -> fail(cause.message()));
    }

    private void replaceAfterTheGateOnTheNextCommittedEvent() {
        replaceArmed.set(true);
        manager.partitionLogEvents(new PartitionLogEvents() {
            @Override
            public void committed(String streamName, int partition, long through) {
                replaceOnce();
            }

            @Override
            public void truncated(String streamName, int partition, long keepThrough) {}
        });
    }

    private boolean activatedThenReplaceOnce() {
        replaceOnce();
        return true;
    }

    private void replaceOnce() {
        if (replaceArmed.compareAndSet(true, false)) {
            record.set(Option.some(NEW_RECORD));
            committedEpoch.set(NEW_EPOCH);
            replaced.set(true);
        }
    }

    private void awaitReplaced() {
        spinUntil(replaced::get, "the notifier never reached the send");
    }

    private void awaitNotifierIdle() {
        spinUntil(() -> manager.partitionBuffer(STREAM, PARTITION).map(OffHeapRingBuffer::notifierIdle)
                               .or(false),
                  "the ring's notifier never went idle");
    }

    private static void spinUntil(BooleanSupplier condition, String failure) {
        var deadline = System.nanoTime() + AWAIT_NANOS;

        while (!condition.getAsBoolean() && System.nanoTime() < deadline) {
            Thread.onSpinWait();
        }
        assertThat(condition.getAsBoolean()).as(failure).isTrue();
    }

    private Promise<WriteOutcome> recordAnnouncement(NodeId target, ReplicationMessage message) {
        if (message instanceof CommitAdvance advance) {
            announced.add(advance);
        }
        return Promise.success(new WriteOutcome.Sent(target));
    }

    private static StreamPartitionOwnershipValue ownership(Epoch epoch, long term) {
        return StreamPartitionOwnershipValue.streamPartitionOwnershipValue(SELF, epoch, term, HlcTimestamp.ZERO);
    }

    private static StreamConfig streamConfig() {
        return StreamConfig.streamConfig(STREAM,
                                         1,
                                         RetentionPolicy.retentionPolicy(),
                                         "earliest",
                                         1_048_576L,
                                         ConsistencyMode.EVENTUAL,
                                         3,
                                         2,
                                         StreamCompression.NONE,
                                         Option.none());
    }
}
