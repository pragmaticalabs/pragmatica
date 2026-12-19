// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.stream;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.pragmatica.aether.slice.ReplicationFactors;
import org.pragmatica.aether.slice.StreamConfig;
import org.pragmatica.aether.slice.generation.Epoch;
import org.pragmatica.aether.stream.StreamPartitionManager.OwnerServeGate;
import org.pragmatica.aether.stream.replication.ReplicaRegistry;
import org.pragmatica.aether.stream.replication.ReplicationManager;
import org.pragmatica.aether.stream.replication.ReplicationMessage;
import org.pragmatica.lang.Contract;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.fail;
import static org.pragmatica.aether.stream.StreamPartitionManager.streamPartitionManager;

/// C-4110-1.am1 (#4110 PR 2): an owner append stamps ONLY the epoch its owner gate returned from its one committed read. The gate
/// admits for epoch `E` while the epoch source already answers `E + 1` (ownership moved between the two reads); the epoch the
/// append carries to its replicas must be `E`, for the single append, the batch and the control-log run. Mutation M2: one append
/// reads the epoch source instead of the gate's value.
class OwnerAppendGateEpochTest implements ReplicationManager {
    private static final String STREAM = "orders";
    private static final int PARTITION = 0;
    private static final Epoch GATE_EPOCH = Epoch.epoch(0, 4, 0);
    private static final Epoch SOURCE_EPOCH = Epoch.epoch(0, 5, 0);

    private final ReplicaRegistry registry = ReplicaRegistry.replicaRegistry();
    private final List<Epoch> stamped = new CopyOnWriteArrayList<>();
    private StreamPartitionManager manager;

    @BeforeEach
    void setUp() {
        manager = streamPartitionManager(Long.MAX_VALUE, EvictionListener.NOOP, this);
        manager.ensureStreamMaterialized(singleCopy()).onFailure(cause -> fail(cause.message()));
        manager.ownerEpochSource((_, _) -> SOURCE_EPOCH);
        manager.ownerServeGate(gateAdmitting(GATE_EPOCH));
    }

    @Test
    void singleAppend_stampsTheGatesEpoch_notASecondSourceRead() {
        manager.publishLocal(STREAM, PARTITION, bytes("single"), 1L).onFailure(cause -> fail(cause.message()));

        assertStampedWithTheGatesEpoch();
    }

    @Test
    void batchAppend_stampsTheGatesEpoch_notASecondSourceRead() {
        manager.publishLocalBatchAtFloor(STREAM, PARTITION, List.of(bytes("b1"), bytes("b2")), 1L, 0, false)
               .onFailure(cause -> fail(cause.message()));

        assertStampedWithTheGatesEpoch();
    }

    @Test
    void controlRun_stampsTheGatesEpoch_notASecondSourceRead() {
        manager.appendControlRun(STREAM, PARTITION, List.of(bytes("c1"), bytes("c2")), 1L)
               .onFailure(cause -> fail(cause.message()));

        assertStampedWithTheGatesEpoch();
    }

    /// C-4110-1.am3: a WIRED gate that admits with no committed record (`none`) is not an admission of an append. Each append is
    /// refused with the transient [StreamError.OwnerNotActivated] and nothing is stamped, never [Epoch#ZERO]; only the unwired
    /// default admits, with its one epoch-source read.
    @Test
    void wiredGateAnsweringNone_refusesEveryAppend_andStampsNothing() {
        manager.ownerServeGate((_, _) -> Result.success(Option.none()));

        assertRefusedUnactivated(manager.publishLocal(STREAM, PARTITION, bytes("single"), 1L));
        assertRefusedUnactivated(manager.publishLocalBatchAtFloor(STREAM, PARTITION, List.of(bytes("b1")), 1L, 0, false));
        assertRefusedUnactivated(manager.appendControlRun(STREAM, PARTITION, List.of(bytes("c1")), 1L));
        assertThat(stamped).as("nothing was appended or replicated").isEmpty();
    }

    /// C-4110-1.am5: a presented epoch that is not stale but differs from the gate's is refused with
    /// [StreamError.PresentedEpochNotAdmitted] and nothing is appended. Mutation: the claim check removed (the append stamps the
    /// gate's epoch under a claim of another) -> RED.
    @Test
    void presentedEpochOtherThanTheGates_isRefused_andStampsNothing() {
        manager.publishLocal(STREAM, PARTITION, bytes("claimed"), 1L, SOURCE_EPOCH)
               .onSuccess(offset -> fail("a claim of another epoch than the gate's must be refused, but appended at " + offset))
               .onFailure(cause -> assertThat(cause).isEqualTo(new StreamError.PresentedEpochNotAdmitted(STREAM,
                                                                                                         PARTITION,
                                                                                                         SOURCE_EPOCH,
                                                                                                         GATE_EPOCH)));
        assertThat(stamped).as("nothing was appended or replicated").isEmpty();
    }

    /// C-4110-1.am5: a presented epoch equal to the gate's is appended, stamped with that one epoch.
    @Test
    void presentedEpochEqualToTheGates_isStampedWithIt() {
        manager.publishLocal(STREAM, PARTITION, bytes("claimed"), 1L, GATE_EPOCH).onFailure(cause -> fail(cause.message()));

        assertStampedWithTheGatesEpoch();
    }

    private static void assertRefusedUnactivated(Result<?> outcome) {
        outcome.onSuccess(value -> fail("a wired gate's none must refuse the append, but it was admitted: " + value))
               .onFailure(cause -> assertThat(cause).isInstanceOf(StreamError.OwnerNotActivated.class));
    }

    private void assertStampedWithTheGatesEpoch() {
        assertThat(stamped).as("the append replicated what it stamped").isNotEmpty();
        assertThat(stamped).as("every stamped epoch is the one the gate admitted, never the source's later read")
                           .containsOnly(GATE_EPOCH);
    }

    /// The owner gate under test: admits, its one committed read having seen `epoch`.
    private static OwnerServeGate gateAdmitting(Epoch epoch) {
        return (_, _) -> Result.success(Option.some(epoch));
    }

    private static StreamConfig singleCopy() {
        return StreamConfig.streamConfig(STREAM).withReplication(ReplicationFactors.replicationFactors(1, 1).unwrap());
    }

    private static byte[] bytes(String text) {
        return text.getBytes(UTF_8);
    }

    @Contract
    @Override
    public void replicateEvent(String streamName, int partition, long offset, byte[] payload, long timestamp, Epoch ownerEpoch) {
        stamped.add(ownerEpoch);
    }

    @Override
    public void handleAck(ReplicationMessage.ReplicateAck ack) {}

    @Override
    public ReplicaRegistry registry() {
        return registry;
    }

    @Override
    public Promise<Unit> awaitReplication(String streamName, int partition, long offset, int minAcks) {
        return Promise.unitPromise();
    }

    @Override
    public long replicatedThrough(String streamName, int partition, int minAcks) {
        return Long.MAX_VALUE;
    }

    @Override
    public long replicatedThrough(ReplicationMessage.ReplicateAck pending, int minAcks) {
        return Long.MAX_VALUE;
    }

    @Contract
    @Override
    public void observeAcks(AckObserver observer) {}
}
