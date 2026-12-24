// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.node;

import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import org.pragmatica.aether.slice.kvstore.AetherKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.EncryptionMarkerKey;
import org.pragmatica.aether.slice.kvstore.AetherValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.EncryptionMarkerValue;
import org.pragmatica.cluster.state.kvstore.KVCommand;
import org.pragmatica.cluster.state.kvstore.KVStore;
import org.pragmatica.consensus.StateMachine.Batch;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.io.TimeSpan;
import org.pragmatica.lang.utils.Retry.BackoffStrategy;
import org.pragmatica.messaging.MessageRouter;
import org.pragmatica.serialization.FrameworkCodecs;
import org.pragmatica.serialization.SliceCodec;
import org.pragmatica.storage.DegradeReporter;
import org.pragmatica.storage.EncryptionError;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.fail;
import static org.pragmatica.lang.io.TimeSpan.timeSpan;

/// #4334: every voter writes the same encryption marker at boot, so two nodes can mint their submissions at once and consensus
/// can order the newer one first. The applier then refuses the older one by its stamp, although it carries the same value.
/// Invariant pinned here: the refused node reads the committed marker and completes its boot check when the marker is its own
/// mode, without a second write; the other mode still refuses it. Driven through [StorageFactory#verifyKvMarker] over a real
/// [KVStore], whose own applier judges both batches.
class StorageFactoryKvMarkerConcurrentWriteTest {
    private static final SliceCodec NODE_CODEC = NodeCodecs.nodeCodecs(FrameworkCodecs.frameworkCodecs());
    private static final String PREFIX = "vault-blocks";
    private static final EncryptionMarkerKey MARKER_KEY = EncryptionMarkerKey.forNamespace(PREFIX)
                                                                             .unwrap();
    private static final EncryptionMarkerValue PLAINTEXT = EncryptionMarkerValue.encryptionMarkerValue(false);
    private static final EncryptionMarkerValue ENCRYPTED = EncryptionMarkerValue.encryptionMarkerValue(true);
    private static final TimeSpan ATTEMPT_TIMEOUT = timeSpan(5).seconds();
    private static final BackoffStrategy FAST_BACKOFF = BackoffStrategy.fixed()
                                                                       .interval(timeSpan(20).millis());
    private static final TimeSpan SETTLE_BOUND = timeSpan(10).seconds();

    private final AtomicBoolean stopped = new AtomicBoolean();
    private final AtomicBoolean raced = new AtomicBoolean();
    private final AtomicInteger ownWrites = new AtomicInteger();
    private final AtomicInteger refusals = new AtomicInteger();
    private final AtomicLong slot = new AtomicLong();
    private KVStore<AetherKey, AetherValue> kvStore;

    @BeforeEach
    void setUp() {
        kvStore = new KVStore<>(MessageRouter.mutable(), NODE_CODEC, NODE_CODEC);
    }

    @AfterEach
    void stopRetries() {
        stopped.set(true);
        kvStore.close();
    }

    @Test
    @Timeout(value = 60, unit = SECONDS)
    void verifyKvMarker_completes_whenTheOtherNodesNewerIdenticalWriteCommittedFirst() {
        var check = keylessCheck();

        assertCompleted(verify(this::otherNodeFirst, check), check);
        assertThat(refusals.get()).as("the older write must have been refused, or this test proves nothing")
                                  .isEqualTo(1);
        assertThat(ownWrites.get()).as("the refused node reads the committed marker; another write could refuse a third node")
                                   .isEqualTo(1);
        assertThat(committedMarker()).isEqualTo(Option.some(PLAINTEXT));
    }

    /// The control: in mint order nothing is refused.
    @Test
    @Timeout(value = 60, unit = SECONDS)
    void verifyKvMarker_completes_whenItsOwnOlderWriteCommittedFirst() {
        var check = keylessCheck();

        assertCompleted(verify(this::ownNodeFirst, check), check);
        assertThat(refusals.get()).isZero();
        assertThat(ownWrites.get()).isEqualTo(1);
        assertThat(committedMarker()).isEqualTo(Option.some(PLAINTEXT));
    }

    @Test
    @Timeout(value = 60, unit = SECONDS)
    void verifyKvMarker_refusesTheNode_whenTheNewerWriteCommittedTheOtherMode() {
        var check = keylessCheck();

        verify(commands -> otherNodeFirst(commands, ENCRYPTED), check).await(SETTLE_BOUND)
              .onSuccess(_ -> fail("a keyless node must not open a namespace committed encrypted"))
              .onFailure(cause -> assertThat(cause).isInstanceOf(EncryptionError.EncryptedTierRequiresKeyring.class));
        check.readGate()
             .await(SETTLE_BOUND)
             .onSuccess(_ -> fail("the refused check must refuse the tier"));
        assertThat(refusals.get()).isEqualTo(1);
        assertThat(committedMarker()).isEqualTo(Option.some(ENCRYPTED));
    }

    /// A worker's mirror that does not show the newer write yet is not another mode: the committed marker is read through a core.
    @Test
    @Timeout(value = 60, unit = SECONDS)
    void verifyKvMarker_completesOnAWorker_whoseMirrorDoesNotShowTheNewerWriteYet() {
        var check = keylessCheck();
        var mirror = new KVStore<AetherKey, AetherValue>(MessageRouter.mutable(), NODE_CODEC, NODE_CODEC);
        var kv = EncryptionMarkerKv.workerMarkerKv(mirror, commands -> route(commands, this::otherNodeFirst), () -> true, false);

        assertCompleted(StorageFactory.verifyKvMarker(kv, check, ATTEMPT_TIMEOUT, FAST_BACKOFF, stopped::get), check);
        assertThat(refusals.get()).isEqualTo(1);
        assertThat(ownWrites.get()).isEqualTo(1);
        assertThat(mirror.getTyped(MARKER_KEY, EncryptionMarkerValue.class)).isEqualTo(Option.none());
        mirror.close();
    }

    private Promise<List<Object>> otherNodeFirst(List<KVCommand<AetherKey>> own) {
        return otherNodeFirst(own, PLAINTEXT);
    }

    /// Both nodes mint before either write is decided; this node's id is the older one, and consensus orders it last.
    private Promise<List<Object>> otherNodeFirst(List<KVCommand<AetherKey>> own, EncryptionMarkerValue otherMode) {
        var older = kvStore.createBatch(own);

        if (raced.compareAndSet(false, true)) {
            commitOther(kvStore.createBatch(markerWrite(otherMode)));
        }

        return commitOwn(older);
    }

    private Promise<List<Object>> ownNodeFirst(List<KVCommand<AetherKey>> own) {
        var older = kvStore.createBatch(own);
        var newer = kvStore.createBatch(markerWrite(PLAINTEXT));
        var outcome = commitOwn(older);

        commitOther(newer);

        return outcome;
    }

    /// The answer a voter's `apply` gives once this node applied the slot: the results, or the refusal itself.
    private Promise<List<Object>> commitOwn(Batch<KVCommand<AetherKey>> batch) {
        ownWrites.incrementAndGet();

        return kvStore.<Object> applyCommitted(batch, slot.incrementAndGet())
                      .onFailure(_ -> refusals.incrementAndGet())
                      .async();
    }

    private void commitOther(Batch<KVCommand<AetherKey>> batch) {
        kvStore.<Object> applyCommitted(batch, slot.incrementAndGet())
               .onFailure(cause -> fail("the other node's write must be applied: " + cause.message()));
    }

    private static List<KVCommand<AetherKey>> markerWrite(EncryptionMarkerValue mode) {
        return List.of(KVCommand.FencedWrite.fencedWrite(List.of(new KVCommand.Put<AetherKey, AetherValue>(MARKER_KEY, mode))));
    }

    private Option<EncryptionMarkerValue> committedMarker() {
        return kvStore.getTyped(MARKER_KEY, EncryptionMarkerValue.class);
    }

    /// Barrier rounds and committed reads are applied at once, in their own slots; `writes` orders the marker writes.
    private Promise<Unit> verify(MarkerWrites writes, StorageFactory.EncryptionMarkerCheck check) {
        var kv = EncryptionMarkerKv.coreMarkerKv(kvStore,
                                                 commands -> route(commands, writes),
                                                 false,
                                                 () -> false,
                                                 () -> false);

        return StorageFactory.verifyKvMarker(kv, check, ATTEMPT_TIMEOUT, FAST_BACKOFF, stopped::get);
    }

    private Promise<List<Object>> route(List<KVCommand<AetherKey>> commands, MarkerWrites writes) {
        return commands.getFirst() instanceof KVCommand.FencedWrite<?, ?>
               ? writes.apply(commands)
               : kvStore.<Object> applyCommitted(kvStore.createBatch(commands), slot.incrementAndGet())
                        .async();
    }

    private static void assertCompleted(Promise<Unit> outcome, StorageFactory.EncryptionMarkerCheck check) {
        outcome.await(SETTLE_BOUND)
               .onFailure(cause -> fail("the boot check must complete: " + cause.message()));
        check.readGate()
             .await(SETTLE_BOUND)
             .onFailure(cause -> fail("the completed check must admit the tier: " + cause.message()));
    }

    private static StorageFactory.EncryptionMarkerCheck keylessCheck() {
        return new StorageFactory.EncryptionMarkerCheck("vault",
                                                        PREFIX,
                                                        Option.none(),
                                                        Promise.promise(),
                                                        DegradeReporter.degradeReporter("test"));
    }

    @FunctionalInterface
    private interface MarkerWrites {
        Promise<List<Object>> apply(List<KVCommand<AetherKey>> commands);
    }
}
