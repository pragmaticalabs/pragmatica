// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.node;

import java.util.List;
import java.util.function.BooleanSupplier;
import java.util.function.Function;

import org.pragmatica.aether.node.backup.RestoreGate;
import org.pragmatica.aether.slice.kvstore.AetherKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.EncryptionMarkerKey;
import org.pragmatica.aether.slice.kvstore.AetherValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.EncryptionMarkerValue;
import org.pragmatica.cluster.state.kvstore.KVCommand;
import org.pragmatica.cluster.state.kvstore.KVStore;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;


/// DHT Wave 1 D6 (U5): the node's Core KV as the encryption-marker check sees it. The marker of a DHT namespace is
/// [EncryptionMarkerKey] -> [EncryptionMarkerValue] in Core KV, so it is backed up with the rest of cluster state.
///
/// A read is trusted only after [#readable] succeeds; that is the one retryable precondition (`kvReadable()`) of the check:
/// - core node (C-D6-1): with `[backup]` on, the restore decision is terminal ([RestoreGate#isOpen]), so a cold restore
///   that has not yet re-installed the marker cannot read as "never encrypted"; then a [KVCommand.Noop] round applies on
///   THIS node (the `LinearizableBarrier` precedent), so every marker committed before the check has applied here too.
/// - worker (C-D6-1.am1): the replica reports ready ([#replicaReady], re-polled on every call, never cached), then, with
///   `[backup]` on, the restore decision is terminal in that replica. A worker issues no barrier: its readiness already
///   requires the replica to have applied up to the source's frontier, and a worker's `apply` is a forwarded submission
///   whose round-trip would not order the worker's own replica.
///
/// Either precondition that is not met answers a non-terminal cause, so the check's retry loop polls it while the tier
/// stays gated and the node stays not-ready.
public record EncryptionMarkerKv(KVStore<AetherKey, AetherValue> kvStore,
                                 Function<List<KVCommand<AetherKey>>, Promise<List<Object>>> applier,
                                 boolean backupEnabled,
                                 Option<BooleanSupplier> replicaReady,
                                 BooleanSupplier observing,
                                 BooleanSupplier pendingCatchUp) {
    /// A core node. `observing` and `pendingCatchUp` are the engine's `isObserving()` and `isPendingCatchUp()`, re-polled
    /// on every attempt, never cached: the branch (voter or observer, C-D6-1.am3) is chosen per attempt.
    public static EncryptionMarkerKv coreMarkerKv(KVStore<AetherKey, AetherValue> kvStore,
                                                  Function<List<KVCommand<AetherKey>>, Promise<List<Object>>> applier,
                                                  boolean backupEnabled,
                                                  BooleanSupplier observing,
                                                  BooleanSupplier pendingCatchUp) {
        return new EncryptionMarkerKv(kvStore, applier, backupEnabled, Option.none(), observing, pendingCatchUp);
    }

    /// A worker (passive client): replica readiness, re-polled through `replicaReady`, then the restore decision.
    public static EncryptionMarkerKv workerMarkerKv(KVStore<AetherKey, AetherValue> kvStore,
                                                    Function<List<KVCommand<AetherKey>>, Promise<List<Object>>> applier,
                                                    BooleanSupplier replicaReady,
                                                    boolean backupEnabled) {
        return new EncryptionMarkerKv(kvStore, applier, backupEnabled, Option.some(replicaReady), () -> false, () -> false);
    }

    /// The retryable precondition: succeeds once a read of `key` on this node sees every marker committed before the call.
    public Promise<Unit> readable(EncryptionMarkerKey key) {
        return replicaReady.fold(() -> restoreDecided().async()
                                                     .flatMap(_ -> barrier(key)),
                                 ready -> replicaReadyNow(ready).flatMap(_ -> restoreDecided())
                                                         .async());
    }

    /// The marker as this node's KV holds it now; meaningful only after [#readable] succeeded.
    public Option<EncryptionMarkerValue> marker(EncryptionMarkerKey key) {
        return kvStore.getTyped(key, EncryptionMarkerValue.class);
    }

    /// Commits `value` under `key` through consensus. On a backup-enabled cluster a write before the restore decision is
    /// refused [RestoreGate.RestorePending], which is retryable.
    public Promise<Unit> mark(EncryptionMarkerKey key, EncryptionMarkerValue value) {
        return applier.apply(List.of(new KVCommand.Put<AetherKey, AetherValue>(key, value)))
                      .mapToUnit();
    }

    private Result<Unit> restoreDecided() {
        return backupEnabled && !RestoreGate.isOpen(kvStore)
               ? new MarkerReadPending.RestoreDecisionPending().result()
               : Result.unitResult();
    }

    private static Result<Unit> replicaReadyNow(BooleanSupplier ready) {
        return ready.getAsBoolean()
               ? Result.unitResult()
               : new MarkerReadPending.ReplicaNotReady().result();
    }

    private Promise<Unit> barrier(EncryptionMarkerKey key) {
        return applier.apply(List.of(new KVCommand.Noop<AetherKey>(key)))
                      .mapToUnit();
    }

    /// Why a marker read is not yet trusted. Never terminal: the check retries until the precondition holds.
    public sealed interface MarkerReadPending extends Cause {
        /// `[backup]` is on and this node holds no terminal restore decision yet (C-D6-1 (1)).
        record RestoreDecisionPending() implements MarkerReadPending {
            @Override
            public String message() {
                return "encryption-marker read deferred: the cluster's backup restore decision has not committed yet";
            }
        }

        /// A worker's replica is not ready (C-D6-1.am1): it may not hold the marker yet.
        record ReplicaNotReady() implements MarkerReadPending {
            @Override
            public String message() {
                return "encryption-marker read deferred: this worker's replica is not ready";
            }
        }
    }
}
