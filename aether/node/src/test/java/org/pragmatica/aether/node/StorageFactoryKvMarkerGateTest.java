// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.node;

import java.security.SecureRandom;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;

import org.pragmatica.aether.slice.kvstore.AetherKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.BackupRestoreKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.EncryptionMarkerKey;
import org.pragmatica.aether.slice.kvstore.AetherValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.BackupRestoreOutcome;
import org.pragmatica.aether.slice.kvstore.AetherValue.BackupRestoreValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.EncryptionMarkerValue;
import org.pragmatica.cluster.state.kvstore.KVCommand;
import org.pragmatica.cluster.state.kvstore.KVStore;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.io.TimeSpan;
import org.pragmatica.lang.utils.Retry.BackoffStrategy;
import org.pragmatica.messaging.MessageRouter;
import org.pragmatica.serialization.FrameworkCodecs;
import org.pragmatica.serialization.SliceCodec;
import org.pragmatica.storage.BlockEncryptor;
import org.pragmatica.storage.DegradeReporter;
import org.pragmatica.storage.EncryptionError;
import org.pragmatica.storage.EncryptionKeyring;
import org.pragmatica.testing.PollUntil;
import org.pragmatica.utility.warning.OperatorWarningCode;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.fail;
import static org.pragmatica.lang.io.TimeSpan.timeSpan;

/// DHT Wave 1 D6 (C-D6-1, C-D6-1.am1): the U5 encryption marker lives in Core KV, and its ONE enforcer is the KV marker
/// gate. Invariant pinned here: an encrypted namespace never opens without its keyring, including after a whole-cluster
/// restart with backup. Each test drives [StorageFactory#verifyKvMarker] over a real [KVStore] whose state is installed
/// the way a sync adoption or a restore installs it (a snapshot), and a scripted consensus `apply`.
class StorageFactoryKvMarkerGateTest {
    private static final SliceCodec NODE_CODEC = NodeCodecs.nodeCodecs(FrameworkCodecs.frameworkCodecs());
    private static final String INSTANCE = "vault";
    private static final String PREFIX = "vault-blocks";
    private static final EncryptionMarkerKey MARKER_KEY = EncryptionMarkerKey.forNamespace(PREFIX)
                                                                             .unwrap();
    private static final TimeSpan ATTEMPT_TIMEOUT = timeSpan(150).millis();
    private static final BackoffStrategy FAST_BACKOFF = BackoffStrategy.fixed()
                                                                       .interval(timeSpan(20).millis());
    private static final TimeSpan SETTLE_BOUND = timeSpan(10).seconds();

    private final List<KVCommand<AetherKey>> submitted = new CopyOnWriteArrayList<>();
    private final AtomicBoolean stopped = new AtomicBoolean();
    private final AtomicBoolean observing = new AtomicBoolean();
    private final AtomicBoolean pendingCatchUp = new AtomicBoolean();
    private volatile Map<AetherKey, AetherValue> appliedByBarrier = Map.of();
    private KVStore<AetherKey, AetherValue> kvStore;

    @BeforeEach
    void setUp() {
        kvStore = new KVStore<>(MessageRouter.mutable(), NODE_CODEC, NODE_CODEC);
    }

    @AfterEach
    void stopRetries() {
        stopped.set(true);
    }

    @Test
    @Timeout(value = 60, unit = SECONDS)
    void verifyKvMarker_refusesKeylessNode_whenMarkerPresentInKv() {
        install(Map.of(MARKER_KEY, EncryptionMarkerValue.encryptionMarkerValue(true)));
        var check = keylessCheck();

        assertRefused(verify(core(false), check), check);
    }

    @Test
    @Timeout(value = 60, unit = SECONDS)
    void verifyKvMarker_refusesKeylessNode_whenKvRestoredFromBackupWithMarker() {
        install(Map.of(BackupRestoreKey.backupRestoreKey(),
                       BackupRestoreValue.decided(BackupRestoreOutcome.RESTORED),
                       MARKER_KEY,
                       EncryptionMarkerValue.encryptionMarkerValue(true)));
        var check = keylessCheck();

        assertRefused(verify(core(true), check), check);
    }

    @Test
    @Timeout(value = 60, unit = SECONDS)
    void verifyKvMarker_keepsKeylessNodeNotReady_untilRestoreGateOpens_thenRefuses() {
        var check = keylessCheck();
        var outcome = verify(core(true), check);

        awaitFirstFailedAttempt(check);
        assertThat(check.readGate()
                        .isResolved()).as("C-D6-1 (1): before the restore decision is terminal a keyless node must stay not ready -- "
                                          + "the KV does not yet hold the restored marker, so a read now would admit it")
                                      .isFalse();

        install(Map.of(BackupRestoreKey.backupRestoreKey(),
                       BackupRestoreValue.decided(BackupRestoreOutcome.RESTORED),
                       MARKER_KEY,
                       EncryptionMarkerValue.encryptionMarkerValue(true)));

        assertRefused(outcome, check);
    }

    @Test
    @Timeout(value = 60, unit = SECONDS)
    void verifyKvMarker_seesMarkerCommittedJustBeforeJoinersCheck() {
        appliedByBarrier = Map.of(MARKER_KEY, EncryptionMarkerValue.encryptionMarkerValue(true));
        var check = keylessCheck();

        assertRefused(verify(core(false), check), check);
        assertThat(submitted).as("C-D6-1 (2): the read must follow a Noop barrier round")
                             .anyMatch(KVCommand.Noop.class::isInstance);
    }

    @Test
    @Timeout(value = 60, unit = SECONDS)
    void verifyKvMarker_keepsWorkerWithEmptyReplicaNotReady_andDoesNotAdmitIt() {
        var replicaReady = new AtomicBoolean(false);
        var check = keylessCheck();
        var outcome = verify(EncryptionMarkerKv.workerMarkerKv(kvStore, this::apply, replicaReady::get, false), check);

        awaitFirstFailedAttempt(check);
        assertThat(check.readGate()
                        .isResolved()).as("C-D6-1.am1: a worker whose replica is empty must stay not ready, never be let in")
                                      .isFalse();

        install(Map.of(MARKER_KEY, EncryptionMarkerValue.encryptionMarkerValue(true)));
        replicaReady.set(true);

        assertRefused(outcome, check);
        assertThat(submitted).as("C-D6-1.am1: a worker issues no Noop barrier")
                             .noneMatch(KVCommand.Noop.class::isInstance);
    }

    @Test
    @Timeout(value = 60, unit = SECONDS)
    void verifyKvMarker_admitsKeylessNode_onFreshDecisionWithNoMarker() {
        install(Map.of(BackupRestoreKey.backupRestoreKey(), BackupRestoreValue.decided(BackupRestoreOutcome.FRESH)));
        var check = keylessCheck();

        verify(core(true), check).await(SETTLE_BOUND)
                                 .onFailure(cause -> fail("FRESH with no marker must open: " + cause.message()));
        check.readGate()
             .await(SETTLE_BOUND)
             .onFailure(cause -> fail("FRESH with no marker must admit the tier: " + cause.message()));
    }

    @Test
    @Timeout(value = 60, unit = SECONDS)
    void verifyKvMarker_writesEncryptedMarker_whenNodeHasKeyring() {
        var check = new StorageFactory.EncryptionMarkerCheck(INSTANCE,
                                                      PREFIX,
                                                      Option.some(keyring()),
                                                      Promise.promise(),
                                                      DegradeReporter.degradeReporter("test"));

        verify(core(false), check).await(SETTLE_BOUND)
                                  .onFailure(cause -> fail("a keyring node must write its marker: " + cause.message()));

        assertThat(submitted).as("a keyring node commits EncryptionMarkerValue(true) under its namespace's key")
                             .contains(new KVCommand.Put<AetherKey, AetherValue>(MARKER_KEY,
                                                                                 EncryptionMarkerValue.encryptionMarkerValue(true)));
    }

    @Test
    @Timeout(value = 60, unit = SECONDS)
    void observer_withoutKeyring_opensOnAbsentMarker_afterTheFrontier_andSubmitsNothing() {
        var check = keylessCheck();

        verify(observer(), check).await(SETTLE_BOUND)
                                 .onFailure(cause -> fail("C-D6-1.am5: a no-keyring observer opens on an absent marker: "
                                                          + cause.message()));
        assertAdmitted(check);
        assertThat(submitted).as("C-D6-1.am3: an observer submits nothing (no barrier, no marker write)")
                             .isEmpty();
    }

    @Test
    @Timeout(value = 60, unit = SECONDS)
    void observer_withoutKeyring_refusesTerminally_onEncryptedMarker_andSubmitsNothing() {
        install(Map.of(MARKER_KEY, EncryptionMarkerValue.encryptionMarkerValue(true)));
        var check = keylessCheck();

        assertRefused(verify(observer(), check), check);
        assertThat(submitted).as("C-D6-1.am3: an observer submits nothing (no barrier, no marker write)")
                             .isEmpty();
    }

    @Test
    @Timeout(value = 60, unit = SECONDS)
    void observer_withKeyring_opensOnEncryptedMarker_andSubmitsNothing() {
        install(Map.of(MARKER_KEY, EncryptionMarkerValue.encryptionMarkerValue(true)));
        var check = keyringCheck();

        verify(observer(), check).await(SETTLE_BOUND)
                                 .onFailure(cause -> fail("a keyring observer opens on a committed encrypted marker: "
                                                          + cause.message()));
        assertAdmitted(check);
        assertThat(submitted).as("C-D6-1.am3: an observer submits nothing (no barrier, no marker write)")
                             .isEmpty();
    }

    @Test
    @Timeout(value = 60, unit = SECONDS)
    void observer_withKeyring_staysGated_onAbsentMarker_andWritesNothing() {
        var check = keyringCheck();

        verify(observer(), check);

        awaitFirstFailedAttempt(check);
        assertThat(check.readGate()
                        .isResolved()).as("C-D6-1.am3: an observer cannot write the marker; absent keeps it gated (retryable)")
                                      .isFalse();
        assertThat(submitted).as("C-D6-1.am3: an observer never writes the marker")
                             .isEmpty();
    }

    @Test
    @Timeout(value = 60, unit = SECONDS)
    void observer_withKeyring_refusesTerminally_onPlaintextMarker_andSubmitsNothing() {
        install(Map.of(MARKER_KEY, EncryptionMarkerValue.encryptionMarkerValue(false)));
        var check = keyringCheck();
        var outcome = verify(observer(), check).await(SETTLE_BOUND);

        outcome.onSuccess(_ -> fail("C-D6-1.am7: a keyring observer reading an explicit plaintext marker is a mode mismatch, "
                                    + "not an open"))
               .onFailure(cause -> assertMismatchRefusal(cause, check));
        check.readGate()
             .await(SETTLE_BOUND)
             .onSuccess(_ -> fail("C-D6-1.am7: a refused check must resolve the gate to failure"))
             .onFailure(cause -> assertMismatchRefusal(cause, check));
        assertThat(submitted).as("C-D6-1.am3: an observer submits nothing (no barrier, no marker write)")
                             .isEmpty();
    }

    @Test
    @Timeout(value = 60, unit = SECONDS)
    void observer_restoreDecisionPending_staysGated_readsNothing_andSubmitsNothing() {
        install(Map.of(MARKER_KEY, EncryptionMarkerValue.encryptionMarkerValue(true)));
        var check = keylessCheck();
        var outcome = verify(observerWithBackup(), check);

        awaitFirstFailedAttempt(check);
        assertThat(check.readGate()
                        .isResolved()).as("C-D6-1.am2 (unit level): an observer whose restore decision is pending stays gated and "
                                          + "reads nothing; a read would refuse the encrypted marker")
                                      .isFalse();
        assertThat(submitted).as("C-D6-1.am3: an observer submits nothing (no barrier, no marker write)")
                             .isEmpty();

        install(Map.of(BackupRestoreKey.backupRestoreKey(),
                       BackupRestoreValue.decided(BackupRestoreOutcome.RESTORED),
                       MARKER_KEY,
                       EncryptionMarkerValue.encryptionMarkerValue(true)));

        assertRefused(outcome, check);
    }

    @Test
    @Timeout(value = 60, unit = SECONDS)
    void observer_pendingCatchUp_staysGated_readsNothing_untilTheFrontierIsReached() {
        install(Map.of(MARKER_KEY, EncryptionMarkerValue.encryptionMarkerValue(true)));
        pendingCatchUp.set(true);
        var check = keylessCheck();
        var outcome = verify(observer(), check);

        awaitFirstFailedAttempt(check);
        assertThat(check.readGate()
                        .isResolved()).as("F1: applied < observed frontier keeps the observer gated; a read would refuse")
                                      .isFalse();

        pendingCatchUp.set(false);

        assertRefused(outcome, check);
        assertThat(submitted).as("C-D6-1.am3: an observer submits nothing (no barrier, no marker write)")
                             .isEmpty();
    }

    @Test
    @Timeout(value = 60, unit = SECONDS)
    void observer_frontierResetByEngineStopDuringTheAttempt_neverOpensOnThePostResetCaughtUp() {
        var check = keylessCheck();
        var outcome = verify(observerStoppedDuringFrontierRead(), check).await(SETTLE_BOUND);

        assertThat(outcome.isSuccess()).as("F2: a frontier reset by the engine stop must not open the check on the "
                                           + "post-reset 'caught up'")
                                       .isFalse();
        outcome.onFailure(cause -> assertThat(cause).as("F2: the stopping node abandons its check")
                                                    .isInstanceOf(EncryptionError.DhtMarkerCheckAbandoned.class));
        assertThat(submitted).as("C-D6-1.am3: an observer submits nothing (no barrier, no marker write)")
                             .isEmpty();
    }

    private static void assertMismatchRefusal(Cause cause, StorageFactory.EncryptionMarkerCheck check) {
        assertThat(cause.isTerminal()).as("C-D6-1.am7: the mode mismatch is terminal (am4 fail-stop), not retried: %s",
                                          cause.message())
                                      .isTrue();
        assertThat(cause.message()).as("C-D6-1.am7: the refusal names the instance and both modes")
                                   .contains(check.instanceName())
                                   .containsIgnoringCase("keyring")
                                   .containsIgnoringCase("plaintext");
    }

    private static void assertAdmitted(StorageFactory.EncryptionMarkerCheck check) {
        check.readGate()
             .await(SETTLE_BOUND)
             .onFailure(cause -> fail("the completed check must admit the tier: " + cause.message()));
    }

    private static StorageFactory.EncryptionMarkerCheck keyringCheck() {
        return new StorageFactory.EncryptionMarkerCheck(INSTANCE,
                                                 PREFIX,
                                                 Option.some(keyring()),
                                                 Promise.promise(),
                                                 DegradeReporter.degradeReporter("test"));
    }

    /// The gate has been evaluated and withheld readiness at least once: the first failed attempt degrades the instance
    /// (`STORAGE_DHT_MARKER_UNVERIFIED`), so a still-unresolved gate after it is held by the gate, not merely not yet run.
    private static void awaitFirstFailedAttempt(StorageFactory.EncryptionMarkerCheck check) {
        PollUntil.pollUntil(() -> check.degrade()
                                       .isDegraded(OperatorWarningCode.STORAGE_DHT_MARKER_UNVERIFIED),
                            degraded -> degraded,
                            Duration.ofSeconds(10))
                 .assertMet("the first failed marker attempt degrades the instance");
    }

    private Promise<Unit> verify(EncryptionMarkerKv kv, StorageFactory.EncryptionMarkerCheck check) {
        return StorageFactory.verifyKvMarker(kv, check, ATTEMPT_TIMEOUT, FAST_BACKOFF, stopped::get);
    }

    private EncryptionMarkerKv core(boolean backupEnabled) {
        return EncryptionMarkerKv.coreMarkerKv(kvStore, this::apply, backupEnabled, observing::get, pendingCatchUp::get);
    }

    /// An observer core node (`isObserving()` true) whose engine frontier is `pendingCatchUp`.
    private EncryptionMarkerKv observer() {
        observing.set(true);

        return core(false);
    }

    /// An observer core node on a `[backup]` cluster: its restore decision is pending until the test installs it.
    private EncryptionMarkerKv observerWithBackup() {
        observing.set(true);

        return core(true);
    }

    /// The production order of `AetherNode.stop()` racing an observer's attempt: the check's stop signal is cancelled
    /// first (`periodicTasks.cancel()`), then the engine leaves Observing (`performStop` sets Stopped) and only then resets
    /// its frontier to ZERO (`shutdownAndReset`), so the attempt's frontier read sees the post-reset "caught up".
    private EncryptionMarkerKv observerStoppedDuringFrontierRead() {
        observing.set(true);

        return EncryptionMarkerKv.coreMarkerKv(kvStore, this::apply, false, observing::get, this::stopThenResetFrontier);
    }

    private boolean stopThenResetFrontier() {
        stopped.set(true);
        observing.set(false);

        return false;
    }

    /// The scripted consensus `apply`: records each batch; a Noop round first installs [#appliedByBarrier] -- decisions
    /// committed before the round, applied locally before it, as Rabia's total order applies them.
    private Promise<List<Object>> apply(List<KVCommand<AetherKey>> commands) {
        submitted.addAll(commands);
        if (commands.stream()
                    .anyMatch(KVCommand.Noop.class::isInstance) && !appliedByBarrier.isEmpty()) {
            install(appliedByBarrier);
        }

        return Promise.success(List.of());
    }

    private void install(Map<AetherKey, AetherValue> state) {
        assertThat(kvStore.restoreSnapshot(NODE_CODEC.canonical()
                                                     .encode(state))
                          .isSuccess()).isTrue();
    }

    private static StorageFactory.EncryptionMarkerCheck keylessCheck() {
        return new StorageFactory.EncryptionMarkerCheck(INSTANCE,
                                                 PREFIX,
                                                 Option.none(),
                                                 Promise.promise(),
                                                 DegradeReporter.degradeReporter("test"));
    }

    private static void assertRefused(Promise<Unit> outcome, StorageFactory.EncryptionMarkerCheck check) {
        outcome.await(SETTLE_BOUND)
               .onSuccess(_ -> fail("a marker present in Core KV with no keyring must refuse the node"))
               .onFailure(cause -> assertThat(cause).isInstanceOf(EncryptionError.EncryptedTierRequiresKeyring.class));
        check.readGate()
             .await(SETTLE_BOUND)
             .onSuccess(_ -> fail("#875: a refused check must resolve the gate to failure"))
             .onFailure(cause -> assertThat(cause).isInstanceOf(EncryptionError.EncryptedTierRequiresKeyring.class));
    }

    private static EncryptionKeyring keyring() {
        var key = new byte[32];

        new SecureRandom().nextBytes(key);

        return EncryptionKeyring.encryptionKeyring(Map.of("key-1", BlockEncryptor.aesGcm(key, "key-1").unwrap()), "key-1")
                                .unwrap();
    }
}
