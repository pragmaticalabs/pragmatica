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
import org.pragmatica.aether.slice.kvstore.AetherKey.EncryptionMarkerCoveredKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.EncryptionMarkerKey;
import org.pragmatica.aether.slice.kvstore.AetherValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.EncryptionMarkerCoveredValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.EncryptionMarkerValue;
import org.pragmatica.cluster.state.kvstore.EnsureWrite;
import org.pragmatica.cluster.state.kvstore.KVCommand;
import org.pragmatica.cluster.state.kvstore.KVStore;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Functions.Fn1;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.utils.Causes;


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
/// An OBSERVER core node (C-D6-1.am3, engine `isObserving()`, re-polled per attempt) is read only, never a writer: it
/// issues no barrier and never calls [#mark]. [#observedMarker] waits for the restore decision, then for the frontier
/// (`!isPendingCatchUp()`: locally applied phase at or past the highest phase any peer has referenced, which is at or past
/// the frontier when the check started, since both only advance while the engine is not stopped), then reads, then
/// re-checks that the engine still observes: the only reset of that frontier (engine stop) leaves Observing first, so a
/// read taken over a reset frontier never counts.
///
/// A voter or worker opens through [#committedModeAfterWriting] (O-1219-ENC-A): the read precondition, then a fenced write of
/// its own mode (write-once: the first committed mode wins, `WriteOnceKey`), then the committed mode, which the check compares
/// with its own. Either precondition that is not met answers a non-terminal cause, so the check's retry loop polls it while
/// the tier stays gated and the node stays not-ready.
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
        return new EncryptionMarkerKv(kvStore,
                                      applier,
                                      backupEnabled,
                                      Option.some(replicaReady),
                                      () -> false,
                                      () -> false);
    }

    /// The retryable precondition: succeeds once a read of `key` on this node sees every marker committed before the call.
    public Promise<Unit> readable(EncryptionMarkerKey key) {
        return replicaReady.fold(() -> restoreDecided().async()
                                                     .flatMap(_ -> barrier(key)),
                                 ready -> replicaReadyNow(ready).flatMap(_ -> restoreDecided())
                                                         .async());
    }

    /// Whether this core node's engine observes now (C-D6-1.am3); a worker never does. Chooses the branch of one attempt.
    public boolean isObserving() {
        return observing.getAsBoolean();
    }

    /// The observer's read (C-D6-1.am3): restore decided, then the frontier, then the marker, then still observing.
    /// Submits nothing. Every unmet precondition is a non-terminal [MarkerReadPending].
    public Result<Option<EncryptionMarkerValue>> observedMarker(EncryptionMarkerKey key) {
        return restoreDecided().flatMap(_ -> frontierReached())
                             .map(_ -> marker(key))
                             .flatMap(this::stillObserving);
    }

    /// The marker as this node's KV holds it now; meaningful only after [#readable] succeeded.
    public Option<EncryptionMarkerValue> marker(EncryptionMarkerKey key) {
        return kvStore.getTyped(key, EncryptionMarkerValue.class);
    }

    /// O-1219-ENC-B: whether this node's KV holds the coverage attestation of `namespace`'s marker
    /// ([EncryptionMarkerCoveredKey]) now; absent is the retryable [MarkerReadPending.EncryptionMarkerNotBackedUp]. A local
    /// read with no barrier: the attestation only ever appears (only a restore removes it), so a stale absent read only
    /// retries. "Covered" means a remote push holding the marker capture completed; it does NOT mean that backup is restorable.
    public Result<Unit> covered(String namespace) {
        return EncryptionMarkerCoveredKey.forNamespace(namespace).flatMap(this::coveredAt);
    }

    private Result<Unit> coveredAt(EncryptionMarkerCoveredKey key) {
        return kvStore.getTyped(key, EncryptionMarkerCoveredValue.class)
                      .toResult(MarkerReadPending.EncryptionMarkerNotBackedUp.encryptionMarkerNotBackedUp(key.namespace()))
                      .mapToUnit();
    }

    /// O-1219-ENC-A, the open sequence of a voter or worker (architect answers :83-94): [#readable], then [#mark] of `own`,
    /// then the committed marker. A core node's `apply` completes only after the command applied on THIS node (RabiaEngine
    /// `commitChanges` applies, then completes the caller), so its read sees the committed winner. A worker's forwarded write
    /// does not order its replica, so it re-runs [#readable] first; a replica still lacking the marker then reads absent, which
    /// the caller treats as retryable (C-D6MODE-1 Q6).
    public Promise<Option<EncryptionMarkerValue>> committedModeAfterWriting(EncryptionMarkerKey key,
                                                                            EncryptionMarkerValue own) {
        return readable(key).flatMap(_ -> writing(key, own));
    }

    private Promise<Option<EncryptionMarkerValue>> writing(EncryptionMarkerKey key, EncryptionMarkerValue own) {
        return mark(key, own).flatMap(outcome -> committedMode(key, outcome));
    }

    /// A write refused as older ([EnsureWrite]) read the committed marker through consensus, so that value needs no read of this
    /// node's store. A write over a committed marker is not refused that way: its own fence answers it in the applied results, so the
    /// marker is read from this node's store, which on a worker may not show it yet (absent, retryable).
    private Promise<Option<EncryptionMarkerValue>> committedMode(EncryptionMarkerKey key,
                                                                 EnsureWrite.Outcome<EncryptionMarkerValue> outcome) {
        return switch (outcome) {
            case EnsureWrite.Outcome.Applied<EncryptionMarkerValue>_ -> ownWriteVisible(key).map(_ -> marker(key));
            case EnsureWrite.Outcome.AlreadyHeld<EncryptionMarkerValue> held -> Promise.success(Option.some(held.value()));
            case EnsureWrite.Outcome.Superseded<EncryptionMarkerValue> other -> Promise.success(Option.some(other.value()));
        };
    }

    /// C-RHA2-L2 am3: the open sequence after a write of `own` whose outcome is unknown. [#readable], then the committed marker
    /// if this node holds one, with no second write; absent, `own` is written as in [#committedModeAfterWriting]. A worker's
    /// replica may lack a marker that did commit; the repeat is then refused or changes nothing, because the key is write-once.
    public Promise<Option<EncryptionMarkerValue>> committedModeOrWriting(EncryptionMarkerKey key,
                                                                         EncryptionMarkerValue own) {
        return readable(key).flatMap(_ -> heldOrWriting(key, own));
    }

    private Promise<Option<EncryptionMarkerValue>> heldOrWriting(EncryptionMarkerKey key, EncryptionMarkerValue own) {
        var held = marker(key);

        return held.isPresent()
               ? Promise.success(held)
               : writing(key, own);
    }

    /// Commits `value` under `key` through consensus as a fenced write: `key` is `FencedWriteOnly` and write-once, so a
    /// different committed value refuses it (ARM) and leaves the committed one, which the caller reads back. Never reached
    /// on an observer, which only reads ([#observedMarker]): an observer cannot decide a marker. On a backup-enabled cluster
    /// a write before the restore decision is refused [RestoreGate.RestorePending], which is retryable.
    ///
    /// #4334: every voter writes the marker at boot, so another node's newer write can commit first. This older one is then still
    /// `Applied`: the same mode changes nothing, another mode is refused (ARM) in its results. Only a write refused as older while no
    /// marker is committed is decided again ([EnsureWrite]).
    public Promise<EnsureWrite.Outcome<EncryptionMarkerValue>> mark(EncryptionMarkerKey key,
                                                                    EncryptionMarkerValue value) {
        return EnsureWrite.<AetherKey, EncryptionMarkerValue> ensureWrite(applier::apply,
                                                                          key,
                                                                          () -> markerWrite(key, value),
                                                                          EncryptionMarkerValue.class,
                                                                          value::equals).submit();
    }

    private static KVCommand<AetherKey> markerWrite(EncryptionMarkerKey key, EncryptionMarkerValue value) {
        return KVCommand.FencedWrite.fencedWrite(List.of(new KVCommand.Put<AetherKey, AetherValue>(key, value)));
    }

    private Promise<Unit> ownWriteVisible(EncryptionMarkerKey key) {
        return replicaReady.fold(() -> Promise.UNIT, _ -> readable(key));
    }

    private Result<Unit> restoreDecided() {
        return backupEnabled && !RestoreGate.isOpen(kvStore)
               ? new MarkerReadPending.RestoreDecisionPending().result()
               : Result.unitResult();
    }

    private Result<Unit> frontierReached() {
        return pendingCatchUp.getAsBoolean()
               ? new MarkerReadPending.FrontierPending().result()
               : Result.unitResult();
    }

    private Result<Option<EncryptionMarkerValue>> stillObserving(Option<EncryptionMarkerValue> marker) {
        return observing.getAsBoolean()
               ? Result.success(marker)
               : new MarkerReadPending.ObservationEnded().result();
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

    /// C-D6-1.am7, O-1219-ENC-A: a keyring node reads a committed plaintext marker -- the namespace's mode was decided
    /// plaintext by its first opener while this node would encrypt it. Not a missing marker: waiting cannot resolve it, so it
    /// is terminal and fail-stops the node (am4) instead of leaving it joining forever. Every keyring branch reaches it: an
    /// observer reading the marker, a voter or worker whose fenced write the committed plaintext marker refused. Enabling
    /// encryption over a plaintext namespace, rolling or not, is this refusal at boot (C-D6MODE-1 Q4).
    public record ModeMismatch(String instanceName) implements Cause.Terminal {
        @Override
        public String message() {
            return "DHT instance '" + instanceName
                 + "': this node has an encryption keyring (encrypted mode), but the cluster's encryption marker records "
                 + "plaintext: the namespace is plaintext; migrate to a fresh namespace, or start the node without a keyring";
        }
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

        /// An observer has not applied up to the cluster frontier yet (C-D6-1.am3): a marker committed earlier may be in flight.
        record FrontierPending() implements MarkerReadPending {
            @Override
            public String message() {
                return "encryption-marker read deferred: this observer has not applied up to the cluster's committed frontier";
            }
        }

        /// The engine left Observing during the observer's read (promotion or stop, C-D6-1.am3): the read is discarded; a
        /// promoted node takes the voter branch on its next attempt, a stopping one abandons the check.
        record ObservationEnded() implements MarkerReadPending {
            @Override
            public String message() {
                return "encryption-marker read discarded: this node stopped observing during the read";
            }
        }

        /// An observer, with or without a keyring, read no marker (C-D6-1.am3, C-D6MODE-1 Q5): it never writes one, so the
        /// namespace's mode is not yet decided and it waits for a voter's. The one cause both observer kinds use.
        record AwaitingVoterMark() implements MarkerReadPending {
            @Override
            public String message() {
                return "encryption-marker check deferred: namespace mode not yet decided by a voter; an observer never writes it";
            }
        }

        /// A voter or worker read no marker after its own fenced write (C-D6MODE-1 Q6): a worker's forwarded write has not
        /// reached its replica yet. A core node cannot reach it, since its write applies here before `apply` completes.
        record OwnWritePending() implements MarkerReadPending {
            @Override
            public String message() {
                return "encryption-marker read deferred: this node's own mode write is not yet visible in its replica";
            }
        }

        /// A worker's forwarded marker write got no answer (C-RHA2-L2 am3): it may have committed. `origin` is the forwarder's
        /// terminal cause; this one is not terminal, whatever the origin says, because the check re-reads the marker before it
        /// writes again and the key is write-once.
        @SuppressWarnings("JBCT-CAUSE-04")
        record WriteOutcomeUnknown(Cause origin, String message) implements MarkerReadPending, Cause.Wrapped {
            /// The origin travels as a component and is not printed.
            static final Fn1<WriteOutcomeUnknown, Cause> FACTORY = Causes.forOneValue("encryption-marker write got no answer and may have committed; the committed marker is read again before another write",
                                                                                      WriteOutcomeUnknown::new);

            static WriteOutcomeUnknown writeOutcomeUnknown(Cause origin) {
                return FACTORY.apply(origin);
            }

            @Override
            public boolean isTerminal() {
                return false;
            }
        }

        /// An encrypted namespace's marker is committed, but no remote backup has attested it yet (O-1219-ENC-B): no
        /// `EncryptionMarkerCoveredKey` for it on this node. The OPEN pass of an encrypted own mode waits for it.
        record EncryptionMarkerNotBackedUp(String namespace) implements MarkerReadPending {
            public static EncryptionMarkerNotBackedUp encryptionMarkerNotBackedUp(String namespace) {
                return new EncryptionMarkerNotBackedUp(namespace);
            }

            @Override
            public String message() {
                return "encryption-marker check deferred: encrypted namespace '" + namespace
                     + "' is not yet in a remote backup; it opens after a backup push to the remote holds its marker";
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
