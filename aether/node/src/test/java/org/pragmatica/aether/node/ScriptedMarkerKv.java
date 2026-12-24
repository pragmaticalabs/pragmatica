// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.node;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;

import org.pragmatica.aether.slice.kvstore.AetherKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.EncryptionMarkerCoveredKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.EncryptionMarkerKey;
import org.pragmatica.aether.slice.kvstore.AetherValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.EncryptionMarkerCoveredValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.EncryptionMarkerValue;
import org.pragmatica.cluster.state.kvstore.KVCommand;
import org.pragmatica.cluster.state.kvstore.KVStore;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Contract;
import org.pragmatica.lang.Promise;
import org.pragmatica.messaging.MessageRouter;
import org.pragmatica.serialization.FrameworkCodecs;
import org.pragmatica.serialization.SliceCodec;

import static org.assertj.core.api.Assertions.assertThat;

/// D6 test double: the Core KV an [EncryptionMarkerKv] reads and writes, for the tests that drove the encryption-marker
/// check through a DHT client before the marker moved to Core KV. A real [KVStore] holds the committed state; the scripted
/// consensus `apply` commits each `Put` into it at once (a single-node cluster), and counts and scripts the
/// [KVCommand.Noop] barrier round every core-node marker read issues first -- the KV counterpart of the old marker-key
/// get: it can be made to hang (only the attempt timeout ends it), to fail with a retryable cause, or to keep failing
/// until released. [#late] answers every round from another thread after a short delay, as a real consensus round does.
/// Shared by every restated test in this package (a top-level package-private class, unlike the private nested DHT
/// stubs it replaces).
final class ScriptedMarkerKv {
    private static final SliceCodec NODE_CODEC = NodeCodecs.nodeCodecs(FrameworkCodecs.frameworkCodecs());

    private final KVStore<AetherKey, AetherValue> kvStore = new KVStore<>(MessageRouter.mutable(), NODE_CODEC, NODE_CODEC);
    private final Map<AetherKey, AetherValue> committed = new HashMap<>();
    private final List<KVCommand<AetherKey>> submitted = new CopyOnWriteArrayList<>();
    private final AtomicInteger hangingBarriers = new AtomicInteger();
    private final AtomicInteger failingBarriers = new AtomicInteger();
    private final AtomicBoolean quorumUnavailable = new AtomicBoolean();
    private final AtomicInteger barriers = new AtomicInteger();
    private final AtomicBoolean attestsCoverage = new AtomicBoolean();

    private ScriptedMarkerKv() {}

    static ScriptedMarkerKv scriptedMarkerKv() {
        return new ScriptedMarkerKv();
    }

    /// A core node without `[backup]`: its restore decision is final at once, so the barrier is the only precondition.
    EncryptionMarkerKv core() {
        return EncryptionMarkerKv.coreMarkerKv(kvStore, this::apply, false, () -> false, () -> false);
    }

    /// As [#core], with every consensus round answered from another thread (a thread hop, no sleep): the answer is
    /// asynchronous to the submitter.
    EncryptionMarkerKv late() {
        return EncryptionMarkerKv.coreMarkerKv(kvStore, this::applyLater, false, () -> false, () -> false);
    }

    /// O-1219-ENC-B: from now on every committed encrypted marker is followed at once by its coverage attestation
    /// (`EncryptionMarkerCoveredKey(ns)`), as the backup worker submits it after a remote push holding the marker; returns
    /// this double. For the restated keyring success cases; the gate's must-fail cases (coverage absent) live in
    /// `StorageFactoryKvMarkerGateTest`, over a real store.
    ScriptedMarkerKv attestingCoverage() {
        attestsCoverage.set(true);

        return this;
    }

    /// Commits `EncryptionMarkerValue(true)` for `dhtKeyPrefix`'s namespace, as a keyring node's earlier boot did.
    @Contract
    void seedMarker(String dhtKeyPrefix) {
        commit(List.of(new KVCommand.Put<AetherKey, AetherValue>(keyOf(dhtKeyPrefix),
                                                                  EncryptionMarkerValue.encryptionMarkerValue(true))));
    }

    /// Whether `dhtKeyPrefix`'s namespace is committed ENCRYPTED. O-1219-ENC-A: a keyless first opener now commits plaintext,
    /// so "stamped" in the restated tests means stamped encrypted (renamed from `marked`).
    boolean markedEncrypted(String dhtKeyPrefix) {
        return kvStore.getTyped(keyOf(dhtKeyPrefix), EncryptionMarkerValue.class)
                      .filter(EncryptionMarkerValue::encrypted)
                      .isPresent();
    }

    /// Marker reads attempted so far: one barrier round per core-node read.
    int barriers() {
        return barriers.get();
    }

    @Contract
    void hangNextBarriers(int count) {
        hangingBarriers.set(count);
    }

    @Contract
    void failNextBarriers(int count) {
        failingBarriers.set(count);
    }

    @Contract
    void quorumUnavailable(boolean unavailable) {
        quorumUnavailable.set(unavailable);
    }

    private Promise<List<Object>> apply(List<KVCommand<AetherKey>> commands) {
        submitted.addAll(commands);

        return isBarrier(commands)
               ? barrier()
               : commitAndAnswer(commands);
    }

    private Promise<List<Object>> barrier() {
        barriers.incrementAndGet();

        if (takeOne(hangingBarriers)) {
            return Promise.promise(); // never resolves -- only the attempt timeout ends it
        }

        return takeOne(failingBarriers) || quorumUnavailable.get()
               ? new QuorumUnavailable().promise()
               : Promise.success(List.of());
    }

    private Promise<List<Object>> commitAndAnswer(List<KVCommand<AetherKey>> commands) {
        commit(commands);

        return Promise.success(List.of());
    }

    private synchronized void commit(List<KVCommand<AetherKey>> commands) {
        commands.stream()
                .flatMap(ScriptedMarkerKv::puts)
                .forEach(put -> committed.putIfAbsent((AetherKey) put.key(), (AetherValue) put.value()));
        if (attestsCoverage.get()) {
            Map.copyOf(committed)
               .forEach(this::attestIfEncrypted);
        }
        assertThat(kvStore.restoreSnapshot(NODE_CODEC.canonical()
                                                     .encode(Map.copyOf(committed)))
                          .isSuccess()).as("the scripted KV must install its committed state")
                                       .isTrue();
    }

    private void attestIfEncrypted(AetherKey key, AetherValue value) {
        if (key instanceof EncryptionMarkerKey marker && value instanceof EncryptionMarkerValue mode && mode.encrypted()) {
            committed.putIfAbsent(EncryptionMarkerCoveredKey.forNamespace(marker.namespace())
                                                            .unwrap(),
                                  EncryptionMarkerCoveredValue.encryptionMarkerCoveredValue());
        }
    }

    private Promise<List<Object>> applyLater(List<KVCommand<AetherKey>> commands) {
        var promise = Promise.<List<Object>> promise();

        Thread.ofVirtual()
              .start(() -> answerLater(promise, commands));

        return promise;
    }

    private void answerLater(Promise<List<Object>> promise, List<KVCommand<AetherKey>> commands) {
        apply(commands).onResult(promise::resolve);
    }

    /// The puts a command commits: a bare `Put`, or every put of a fenced write (the marker's one write path, C-D6MODE-1 Q3).
    /// Committed with `putIfAbsent`: the marker key is write-once (O-1219-ENC-A), so the first committed mode wins.
    private static Stream<KVCommand.Put<?, ?>> puts(KVCommand<AetherKey> command) {
        return switch (command) {
            case KVCommand.Put<?, ?> put -> Stream.of(put);
            case KVCommand.FencedWrite<?, ?> write -> write.puts()
                                                          .stream()
                                                          .map(put -> (KVCommand.Put<?, ?>) put);
            default -> Stream.empty();
        };
    }

    private static boolean isBarrier(List<KVCommand<AetherKey>> commands) {
        return commands.stream()
                       .anyMatch(KVCommand.Noop.class::isInstance);
    }

    private static EncryptionMarkerKey keyOf(String dhtKeyPrefix) {
        return EncryptionMarkerKey.forNamespace(dhtKeyPrefix)
                                  .unwrap();
    }

    private static boolean takeOne(AtomicInteger remaining) {
        return remaining.getAndUpdate(n -> Math.max(0, n - 1)) > 0;
    }

    /// A consensus round that did not complete: retryable, as a lost quorum is.
    record QuorumUnavailable() implements Cause {
        @Override
        public String message() {
            return "scripted consensus round: quorum unavailable";
        }
    }
}
