// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.node;

import java.security.SecureRandom;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.function.BooleanSupplier;
import java.util.function.IntSupplier;
import java.util.function.UnaryOperator;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import org.pragmatica.aether.slice.kvstore.AetherKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.BackupRestoreKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.EncryptionMarkerCoveredKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.EncryptionMarkerKey;
import org.pragmatica.aether.slice.kvstore.AetherValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.BackupRestoreOutcome;
import org.pragmatica.aether.slice.kvstore.AetherValue.BackupRestoreValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.EncryptionMarkerCoveredValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.EncryptionMarkerValue;
import org.pragmatica.cluster.node.ForwardingError;
import org.pragmatica.cluster.state.kvstore.KVCommand;
import org.pragmatica.cluster.state.kvstore.KVStore;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.io.CoreError;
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
import org.pragmatica.utility.warning.OperatorWarning;
import org.pragmatica.utility.warning.OperatorWarningCode;
import org.pragmatica.utility.warning.OperatorWarningSink;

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
    private static final NodeId CORE = new NodeId("core-1");
    private static final String INSTANCE = "vault";
    private static final String PREFIX = "vault-blocks";
    private static final EncryptionMarkerKey MARKER_KEY = EncryptionMarkerKey.forNamespace(PREFIX)
                                                                             .unwrap();
    private static final String SIBLING_INSTANCE = "archive";
    private static final EncryptionMarkerKey SIBLING_KEY = EncryptionMarkerKey.forNamespace("archive-blocks")
                                                                              .unwrap();
    private static final EncryptionMarkerCoveredKey COVERED_KEY = EncryptionMarkerCoveredKey.forNamespace(PREFIX)
                                                                                            .unwrap();
    private static final EncryptionMarkerCoveredKey SIBLING_COVERED_KEY = EncryptionMarkerCoveredKey.forNamespace("archive-blocks")
                                                                                                    .unwrap();
    /// Attempts a gated check must have retried before its gate is asserted still unresolved.
    private static final int GATED_ATTEMPTS = 3;
    private static final TimeSpan ATTEMPT_TIMEOUT = timeSpan(150).millis();
    private static final BackoffStrategy FAST_BACKOFF = BackoffStrategy.fixed()
                                                                       .interval(timeSpan(20).millis());
    private static final TimeSpan SETTLE_BOUND = timeSpan(10).seconds();

    private final List<KVCommand<AetherKey>> submitted = new CopyOnWriteArrayList<>();
    private final AtomicBoolean stopped = new AtomicBoolean();
    private final AtomicBoolean observing = new AtomicBoolean();
    private final AtomicBoolean pendingCatchUp = new AtomicBoolean();
    private final AtomicLong slot = new AtomicLong();
    private final AtomicInteger attempts = new AtomicInteger();
    private volatile Map<AetherKey, AetherValue> appliedByBarrier = Map.of();
    private final AtomicReference<List<KVCommand<AetherKey>>> racer = new AtomicReference<>(List.of());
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
        assertThat(kvStore.getTyped(MARKER_KEY, EncryptionMarkerValue.class)).as("O-1219-ENC-A (restated): the keyless first opener "
                                                                                 + "commits plaintext")
                                                                             .isEqualTo(Option.some(EncryptionMarkerValue.encryptionMarkerValue(false)));
    }

    @Test
    @Timeout(value = 60, unit = SECONDS)
    void verifyKvMarker_writesEncryptedMarker_whenNodeHasKeyring() {
        var check = new StorageFactory.EncryptionMarkerCheck(INSTANCE,
                                                      PREFIX,
                                                      Option.some(keyring()),
                                                      Promise.promise(),
                                                      DegradeReporter.degradeReporter("test"));
        commitCovered(); // restated (O-1219-ENC-B): a remote backup attests; G1/G2 drive the order where it arrives later

        verify(core(false), check).await(SETTLE_BOUND)
                                  .onFailure(cause -> fail("a keyring node must write its marker: " + cause.message()));

        // Restated (#4228, C-D6MODE-1 Q3): the marker's one write path is a fenced write, no longer a bare Put.
        assertThat(submitted).as("a keyring node commits EncryptionMarkerValue(true) under its namespace's key as a fenced write")
                             .anyMatch(command -> writesMode(command, true));
        assertThat(kvStore.getTyped(MARKER_KEY, EncryptionMarkerValue.class)).isEqualTo(Option.some(EncryptionMarkerValue.encryptionMarkerValue(true)));
    }

    /// Restated from `observer_withoutKeyring_opensOnAbsentMarker_afterTheFrontier_andSubmitsNothing` (#4216, C-D6-1.am5):
    /// C-D6-1.am3 as amended for O-1219-ENC-A replaces am5's "a keyless observer opens on an absent marker". An observer never
    /// writes, so on an absent marker the namespace's mode is not yet decided: retryable, tier gated, node not ready (am3 (a)).
    @Test
    @Timeout(value = 60, unit = SECONDS)
    void observer_withoutKeyring_staysGated_onAbsentMarker_afterTheFrontier_andSubmitsNothing() {
        var check = keylessCheck();

        verify(observer(), check);

        awaitFirstFailedAttempt(check);
        assertThat(check.readGate()
                        .isResolved()).as("C-D6-1.am3 (a), O-1219-ENC-A: a keyless observer on an absent marker stays gated")
                                      .isFalse();
        assertThat(submitted).as("C-D6-1.am3: an observer submits nothing (no barrier, no marker write)")
                             .isEmpty();
    }

    @Test
    @Timeout(value = 60, unit = SECONDS)
    void attemptKvMarker_observerOnAbsentMarker_failsRetryably_withTheUndecidedModeText() {
        var outcome = StorageFactory.attemptKvMarker(observer(), keylessCheck(), ATTEMPT_TIMEOUT)
                                    .await(SETTLE_BOUND);

        outcome.onSuccess(_ -> fail("C-D6-1.am3 (a): an observer never opens on an absent marker"))
               .onFailure(cause -> assertThat(cause.isTerminal()).as("am3 (a): retryable, not terminal: %s", cause.message())
                                                                 .isFalse())
               .onFailure(cause -> assertThat(cause.message()).as("C-D6MODE-1 Q5: one cause with the am3 text")
                                                              .contains("namespace mode not yet decided by a voter"));
        StorageFactory.attemptKvMarker(observer(), keyringCheck(), ATTEMPT_TIMEOUT)
                      .await(SETTLE_BOUND)
                      .onSuccess(_ -> fail("C-D6-1.am3: a keyring observer never opens on an absent marker"))
                      .onFailure(cause -> assertThat(cause.message()).as("C-D6MODE-1 Q5: the keyring observer uses the same cause")
                                                                     .contains("namespace mode not yet decided by a voter"));
    }

    @Test
    @Timeout(value = 60, unit = SECONDS)
    void voter_withKeyring_overCommittedPlaintext_refusesTerminally_andTheGateFails() {
        install(Map.of(MARKER_KEY, EncryptionMarkerValue.encryptionMarkerValue(false)));
        var check = keyringCheck();
        var outcome = verify(core(false), check).await(SETTLE_BOUND);

        outcome.onSuccess(_ -> fail("I2, O-1219-ENC-A: a keyring voter over a committed plaintext namespace must not open"))
               .onFailure(cause -> assertModeRefusal(cause, check, "plaintext"));
        check.readGate()
             .await(SETTLE_BOUND)
             .onSuccess(_ -> fail("I2: a refused check must resolve the gate to failure"))
             .onFailure(cause -> assertThat(cause).isInstanceOf(EncryptionMarkerKv.ModeMismatch.class));
        assertThat(kvStore.getTyped(MARKER_KEY, EncryptionMarkerValue.class)).as("I1: the committed mode is unchanged")
                                                                             .isEqualTo(Option.some(EncryptionMarkerValue.encryptionMarkerValue(false)));
    }

    @Test
    @Timeout(value = 60, unit = SECONDS)
    void voter_withoutKeyring_onAbsentMarker_commitsPlaintext_andOpens() {
        var check = keylessCheck();

        verify(core(false), check).await(SETTLE_BOUND)
                                  .onFailure(cause -> fail("I2: the first keyless opener decides plaintext and opens: "
                                                           + cause.message()));
        assertAdmitted(check);
        assertThat(kvStore.getTyped(MARKER_KEY, EncryptionMarkerValue.class)).as("O-1219-ENC-A: the first opener commits its own mode")
                                                                             .isEqualTo(Option.some(EncryptionMarkerValue.encryptionMarkerValue(false)));
    }

    @Test
    @Timeout(value = 60, unit = SECONDS)
    void voter_withoutKeyring_overCommittedEncrypted_refusesWithTheMigrateText() {
        install(Map.of(MARKER_KEY, EncryptionMarkerValue.encryptionMarkerValue(true)));
        var check = keylessCheck();

        verify(core(false), check).await(SETTLE_BOUND)
                                  .onSuccess(_ -> fail("I2: a keyless voter over an encrypted namespace must not open"))
                                  .onFailure(cause -> assertThat(cause).isInstanceOf(EncryptionError.EncryptedTierRequiresKeyring.class))
                                  .onFailure(cause -> assertModeRefusal(cause, check, "encrypted"));
    }

    @Test
    @Timeout(value = 60, unit = SECONDS)
    void worker_withoutKeyring_onAbsentMarker_commitsPlaintext_andOpens() {
        var check = keylessCheck();

        verify(EncryptionMarkerKv.workerMarkerKv(kvStore, this::apply, () -> true, false), check).await(SETTLE_BOUND)
                                                                                         .onFailure(cause -> fail("I2: a keyless worker first opener opens: "
                                                                                                                  + cause.message()));
        assertAdmitted(check);
        assertThat(kvStore.getTyped(MARKER_KEY, EncryptionMarkerValue.class)).isEqualTo(Option.some(EncryptionMarkerValue.encryptionMarkerValue(false)));
    }

    @Test
    @Timeout(value = 60, unit = SECONDS)
    void worker_withKeyring_onAbsentMarker_commitsEncrypted_andOpens() {
        var check = keyringCheck();
        commitCovered(); // restated (O-1219-ENC-B): a remote backup attests; G4 drives the uncovered worker

        verify(EncryptionMarkerKv.workerMarkerKv(kvStore, this::apply, () -> true, false), check).await(SETTLE_BOUND)
                                                                                         .onFailure(cause -> fail("I2: a keyring worker first opener opens: "
                                                                                                                  + cause.message()));
        assertAdmitted(check);
        assertThat(kvStore.getTyped(MARKER_KEY, EncryptionMarkerValue.class)).isEqualTo(Option.some(EncryptionMarkerValue.encryptionMarkerValue(true)));
    }

    @Test
    @Timeout(value = 60, unit = SECONDS)
    void worker_withKeyring_overCommittedPlaintext_refusesTerminally() {
        install(Map.of(MARKER_KEY, EncryptionMarkerValue.encryptionMarkerValue(false)));
        var check = keyringCheck();

        verify(EncryptionMarkerKv.workerMarkerKv(kvStore, this::apply, () -> true, false), check).await(SETTLE_BOUND)
                                                                                         .onSuccess(_ -> fail("I2: a keyring worker over plaintext must not open"))
                                                                                         .onFailure(cause -> assertModeRefusal(cause, check, "plaintext"));
        assertThat(kvStore.getTyped(MARKER_KEY, EncryptionMarkerValue.class)).isEqualTo(Option.some(EncryptionMarkerValue.encryptionMarkerValue(false)));
    }

    @Test
    @Timeout(value = 60, unit = SECONDS)
    void worker_withoutKeyring_overCommittedPlaintext_opens() {
        install(Map.of(MARKER_KEY, EncryptionMarkerValue.encryptionMarkerValue(false)));
        var check = keylessCheck();

        verify(EncryptionMarkerKv.workerMarkerKv(kvStore, this::apply, () -> true, false), check).await(SETTLE_BOUND)
                                                                                         .onFailure(cause -> fail("I2: a keyless worker over plaintext opens: "
                                                                                                                  + cause.message()));
        assertAdmitted(check);
    }

    /// C-D6MODE-1 Q6: the worker's forwarded write has not reached its replica, so it re-reads absent after replica-ready:
    /// retryable, gated, not ready.
    @Test
    @Timeout(value = 60, unit = SECONDS)
    void worker_reReadingAbsent_afterItsForwardedWrite_staysGated() {
        var check = keylessCheck();

        verify(EncryptionMarkerKv.workerMarkerKv(kvStore, this::forwardOnly, () -> true, false), check);

        awaitFirstFailedAttempt(check);
        assertThat(check.readGate()
                        .isResolved()).as("C-D6MODE-1 Q6: absent after the worker's write is retryable, never an open")
                                      .isFalse();
        assertThat(submitted).as("O-1219-ENC-A: the worker submitted its own mode as a fenced write")
                             .anyMatch(KVCommand.FencedWrite.class::isInstance);
    }

    /// C-RHA2-L2 am3, #1052: the worker's first forward committed the marker and its answer never came. The boot decides by the
    /// marker it re-reads and writes nothing more. Red when: the unknown outcome ends the check, or the repeat skips the re-read.
    @Test
    @Timeout(value = 60, unit = SECONDS)
    void worker_firstForwardCommittedButUnanswered_opensOnTheReRead_withoutASecondWrite() {
        var check = keylessCheck();

        verify(workerLosingFirstAnswer(this::commit, () -> true), check).await(SETTLE_BOUND)
                                                                        .onFailure(cause -> fail("am3: an unknown outcome must not end the boot: "
                                                                                                 + cause.message()));
        assertAdmitted(check);
        assertThat(fencedWrites()).as("am3: the re-read decides, so nothing is written again").isEqualTo(1);
    }

    /// As above, but the attempt right after the unknown outcome cannot re-read yet (replica not ready). The duty to re-read
    /// first outlives that attempt. Red when: only the cause of the latest attempt is remembered.
    @Test
    @Timeout(value = 60, unit = SECONDS)
    void worker_replicaNotReadyAfterAnUnknownOutcome_stillReReadsBeforeWriting() {
        var check = keylessCheck();
        var polledAfterWrite = new AtomicInteger();

        verify(workerLosingFirstAnswer(this::commit, () -> fencedWrites() == 0 || polledAfterWrite.incrementAndGet() > 2), check)
            .await(SETTLE_BOUND)
            .onFailure(cause -> fail("am3: the boot opens once the replica is ready: " + cause.message()));
        assertAdmitted(check);
        assertThat(polledAfterWrite.get()).as("the replica was not ready for at least one attempt after the write").isGreaterThan(2);
        assertThat(fencedWrites()).as("am3: re-read before any repeat").isEqualTo(1);
    }

    /// C-RHA2-L2 am3: the worker's first forward committed the marker and nothing ever answers it, so only the attempt bound
    /// ends the attempt. That outcome is unknown too. Red when: the next attempt writes before it re-reads.
    @Test
    @Timeout(value = 60, unit = SECONDS)
    void worker_firstForwardCommittedAndNeverAnswered_opensOnTheReReadAfterTheAttemptBound_withoutASecondWrite() {
        var check = keylessCheck();

        verify(workerNeverAnsweredFirst(), check).await(SETTLE_BOUND)
                                                 .onFailure(cause -> fail("am3: a bounded-out attempt must not end the boot: "
                                                                          + cause.message()));
        assertAdmitted(check);
        assertThat(fencedWrites()).as("am3: the re-read decides after the bound, so nothing is written again").isEqualTo(1);
    }

    /// A0b, C-RHA2-L2 am3: the attempt that completes after an unknown outcome still closes the unverified-marker warning the
    /// failed attempt raised. Red when: only an attempt of the initial pass reports the recovery.
    @Test
    @Timeout(value = 60, unit = SECONDS)
    void worker_admittedAfterAnUnknownOutcome_clearsTheUnverifiedMarkerWarning() {
        var check = keylessCheck();
        var raised = new CopyOnWriteArrayList<OperatorWarning>();

        check.degrade().bind(OperatorWarningSink.handingOffTo(raised::add));
        verify(workerLosingFirstAnswer(this::commit, () -> true), check).await(SETTLE_BOUND)
                                                                        .onFailure(cause -> fail("am3: an unknown outcome must not end the boot: "
                                                                                                 + cause.message()));
        PollUntil.pollUntil(() -> raised.size() >= 2, both -> both, Duration.ofSeconds(5))
                 .assertMet("the unverified-marker warning and its recovery handed to the sink");
        assertThat(raised).extracting(OperatorWarning::code)
                          .containsExactly(OperatorWarningCode.STORAGE_DHT_MARKER_UNVERIFIED,
                                           OperatorWarningCode.STORAGE_DHT_MARKER_VERIFIED);
        assertThat(check.degrade()
                        .isDegraded(OperatorWarningCode.STORAGE_DHT_MARKER_UNVERIFIED)).isFalse();
    }

    /// C-RHA2-L2 am3: the first forward was lost before any core applied it. The re-read finds nothing, so the second write
    /// decides the mode. Red when: the unknown outcome ends the check.
    @Test
    @Timeout(value = 60, unit = SECONDS)
    void worker_firstForwardLost_opensOnTheSecondWrite() {
        var check = keylessCheck();

        verify(workerLosingFirstAnswer(UnaryOperator.identity(), () -> true), check).await(SETTLE_BOUND)
                                                                                    .onFailure(cause -> fail("am3: a lost forward is written again: "
                                                                                                             + cause.message()));
        assertAdmitted(check);
        assertThat(fencedWrites()).as("am3: absent on the re-read, so written again").isEqualTo(2);
        assertThat(kvStore.getTyped(MARKER_KEY, EncryptionMarkerValue.class)).isEqualTo(Option.some(EncryptionMarkerValue.encryptionMarkerValue(false)));
    }

    /// C-RHA2-L2 am3: the first forward was lost and a node of the other mode committed the marker meanwhile. The re-read
    /// refuses terminally: retrying an unknown outcome never turns a committed other mode into a wait or an open.
    @Test
    @Timeout(value = 60, unit = SECONDS)
    void worker_firstForwardLost_whileTheOtherModeCommitted_refusesTerminally() {
        var check = keylessCheck();

        verify(workerLosingFirstAnswer(this::commitOtherMode, () -> true), check).await(SETTLE_BOUND)
                                                                                 .onSuccess(_ -> fail("I2: a keyless worker over an encrypted namespace must not open"))
                                                                                 .onFailure(cause -> assertModeRefusal(cause, check, "encrypted"));
        assertThat(fencedWrites()).as("am3: a committed other mode is decided by the re-read").isEqualTo(1);
    }

    /// O-1219-ENC-A concurrency: two first openers of different modes over one total order. Exactly one value commits; the
    /// loser reads the winner, refuses terminally and does not retry (one fenced write of its mode, C-D6-1.am4).
    @Test
    @Timeout(value = 60, unit = SECONDS)
    void twoFirstOpeners_ofDifferentModes_commitExactlyOne_andTheLoserRefusesTerminally() {
        commitCovered(); // restated (O-1219-ENC-B): an encrypted winner opens on coverage; a plaintext one never reads it
        var keyless = keylessCheck();
        var keyring = keyringCheck();
        var keylessOutcome = verify(core(false), keyless);
        var keyringOutcome = verify(core(false), keyring);
        var keylessResult = keylessOutcome.await(SETTLE_BOUND);
        var keyringResult = keyringOutcome.await(SETTLE_BOUND);
        var committed = kvStore.getTyped(MARKER_KEY, EncryptionMarkerValue.class);

        assertThat(committed.isPresent()).as("exactly one mode commits").isTrue();
        var encryptedWon = committed.map(EncryptionMarkerValue::encrypted)
                                    .or(false);

        assertThat(keyringResult.isSuccess()).as("the keyring opener opens iff encrypted won").isEqualTo(encryptedWon);
        assertThat(keylessResult.isSuccess()).as("the keyless opener opens iff plaintext won").isEqualTo(!encryptedWon);
        (encryptedWon ? keylessResult : keyringResult).onFailure(cause -> assertThat(cause.isTerminal()).as("the loser is terminal: %s",
                                                                                                             cause.message())
                                                                                                         .isTrue());
        assertThat(submitted.stream()
                            .filter(command -> writesMode(command, !encryptedWon))
                            .count()).as("C-D6-1.am4: the loser does not retry").isEqualTo(1);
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
        commitCovered(); // restated (O-1219-ENC-B): a remote backup attests; G4 drives the uncovered observer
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

    /// C-ENC-A-PHASES, red first: a boot whose sibling instance is refused commits nothing. A (keyless, absent marker) and
    /// B (keyless over a committed encrypted marker) are checked together; B's refusal is found by the read-only phase 1,
    /// before any write, so A's namespace stays undecided and a retry after the operator's fix is not pinned to A's mode.
    /// Without phase 1, A's check commits its plaintext marker alongside B's refusal (#1170's no-marker-after-refusal).
    @Test
    @Timeout(value = 60, unit = SECONDS)
    void verifyKvMarkers_siblingRefusedInPhaseOne_reportsTheRefusal_andCommitsNoMarker() {
        install(Map.of(MARKER_KEY, EncryptionMarkerValue.encryptionMarkerValue(true)));
        var sibling = siblingKeylessCheck();
        var refused = keylessCheck();

        StorageFactory.verifyKvMarkers(core(false), List.of(sibling, refused), stopped::get)
                      .await(SETTLE_BOUND)
                      .onSuccess(_ -> fail("C-ENC-A-PHASES: a boot with a refused instance must not open"))
                      .onFailure(cause -> assertThat(cause).isInstanceOf(EncryptionError.EncryptedTierRequiresKeyring.class))
                      .onFailure(cause -> assertModeRefusal(cause, refused, "encrypted"));
        assertThat(kvStore.getTyped(SIBLING_KEY, EncryptionMarkerValue.class)
                          .isEmpty()).as("C-ENC-A-PHASES: a phase-1 refusal commits nothing; the sibling's namespace stays undecided")
                                     .isTrue();
        assertThat(submitted.stream()
                            .filter(KVCommand.FencedWrite.class::isInstance)
                            .toList()).as("C-ENC-A-PHASES: no marker write is submitted before every read-only check passed")
                                      .isEmpty();
        sibling.readGate()
               .await(SETTLE_BOUND)
               .onSuccess(_ -> fail("C-ENC-A-PHASES: the sibling's gate settles with the refusal, it never opens"));
    }

    /// C-ENC-A-PHASES, the BOUND: a concurrent first opener of the other mode commits between this boot's phase-1 read
    /// (absent) and its phase-2 write. The boot's write is then refused (write-once, I1) and it refuses with the committed
    /// mode. The guarantee is that the refusal is reported; markers committed in that window (the racer's, and any this
    /// boot's siblings wrote in phase 2) are not taken back, so this test asserts no absence.
    @Test
    @Timeout(value = 60, unit = SECONDS)
    void verifyKvMarkers_otherModeCommitsBetweenThePhases_reportsTheRefusal() {
        racer.set(List.of(KVCommand.FencedWrite.fencedWrite(List.of(new KVCommand.Put<AetherKey, AetherValue>(MARKER_KEY,
                                                                                                         EncryptionMarkerValue.encryptionMarkerValue(false))))));
        var sibling = siblingKeylessCheck();
        var raced = keyringCheck();

        StorageFactory.verifyKvMarkers(core(false), List.of(sibling, raced), stopped::get)
                      .await(SETTLE_BOUND)
                      .onSuccess(_ -> fail("C-ENC-A-PHASES: a boot that lost the race between its phases must not open"))
                      .onFailure(cause -> assertThat(cause).isInstanceOf(EncryptionMarkerKv.ModeMismatch.class))
                      .onFailure(cause -> assertModeRefusal(cause, raced, "plaintext"));
        raced.readGate()
             .await(SETTLE_BOUND)
             .onSuccess(_ -> fail("C-ENC-A-PHASES: the raced check's gate reports the refusal"))
             .onFailure(cause -> assertThat(cause).isInstanceOf(EncryptionMarkerKv.ModeMismatch.class));
        assertThat(kvStore.getTyped(MARKER_KEY, EncryptionMarkerValue.class)).as("the racer's mode is the committed one")
                                                                             .isEqualTo(Option.some(EncryptionMarkerValue.encryptionMarkerValue(false)));
    }

    /// O-1219-ENC-B G1 + G2, red first: a keyring first opener commits its encrypted marker, but no remote backup has yet
    /// attested the marker (`EncryptionMarkerCoveredKey` absent), so the gate stays unresolved across retries, with the
    /// retryable not-backed-up cause and, inside the INFO window (C-ENC-B-CENSUS Q3), no degrade. G2: once the attestation
    /// commits, the next attempt opens.
    @Test
    @Timeout(value = 60, unit = SECONDS)
    void encryptedOwnMode_withoutCoverage_staysGated_thenOpensOnceCovered() {
        var check = keyringCheck();
        var kv = countedCore(false);
        var outcome = verify(kv, check);

        awaitAttemptsOrOpen(attempts::get, check);
        assertThat(check.readGate()
                        .isResolved()).as("G1: an encrypted namespace whose marker no remote backup holds yet must stay gated")
                                      .isFalse();
        assertThat(kvStore.getTyped(MARKER_KEY, EncryptionMarkerValue.class)).as("G1: the gate holds on coverage, not on the marker")
                                                                             .isEqualTo(Option.some(EncryptionMarkerValue.encryptionMarkerValue(true)));
        assertNotBackedUp(kv, check);
        PollUntil.pollUntil(() -> StorageFactory.pendingReason(check)
                                                .or(""),
                            reason -> reason.contains("not yet in a remote backup"),
                            Duration.ofSeconds(10))
                 .assertMet("Q3: from the first failed attempt the dht-admission detail says the namespace waits for a remote backup");
        assertThat(check.degrade()
                        .isDegraded(OperatorWarningCode.STORAGE_DHT_MARKER_UNVERIFIED)).as("Q3: inside the INFO window a not-yet-backed-up namespace raises no degrade")
                                                                                     .isFalse();

        commitCovered();

        outcome.await(SETTLE_BOUND)
               .onFailure(cause -> fail("G2: the attempt after the attestation commits must open: " + cause.message()));
        assertAdmitted(check);
    }

    /// O-1219-ENC-B: coverage is read for the namespace of the instance's own marker. An attestation of a sibling namespace
    /// alone leaves this one gated, and it opens once its own attestation commits.
    @Test
    @Timeout(value = 60, unit = SECONDS)
    void encryptedOwnMode_withOnlyASiblingNamespaceCovered_staysGated_thenOpensOnItsOwnAttestation() {
        var check = keyringCheck();
        var kv = countedCore(false);

        commitCovered(SIBLING_COVERED_KEY);

        var outcome = verify(kv, check);

        awaitAttemptsOrOpen(attempts::get, check);
        assertThat(check.readGate()
                        .isResolved()).as("a sibling namespace's attestation must not open this one")
                                      .isFalse();
        assertNotBackedUp(kv, check);

        commitCovered();

        outcome.await(SETTLE_BOUND)
               .onFailure(cause -> fail("the attempt after its own attestation commits must open: " + cause.message()));
        assertAdmitted(check);
    }

    /// C-ENC-B-CENSUS Q3: past the INFO window (zero here) a not-yet-backed-up namespace warns and raises the
    /// `STORAGE_DHT_MARKER_UNVERIFIED` degrade while it stays gated; the attestation then opens it and closes the degrade.
    @Test
    @Timeout(value = 60, unit = SECONDS)
    void encryptedOwnMode_withoutCoverage_pastTheInfoWindow_degrades_thenRecoversOnceCovered() {
        var check = keyringCheck();
        var outcome = StorageFactory.verifyKvMarker(core(false),
                                                    check,
                                                    ATTEMPT_TIMEOUT,
                                                    FAST_BACKOFF,
                                                    stopped::get,
                                                    timeSpan(0).millis());

        awaitFirstFailedAttempt(check);
        assertThat(check.readGate()
                        .isResolved()).as("Q3: past the window the namespace is still gated")
                                      .isFalse();

        commitCovered();

        outcome.await(SETTLE_BOUND)
               .onFailure(cause -> fail("Q3: the attempt after the attestation commits must open: " + cause.message()));
        assertAdmitted(check);
        assertThat(check.degrade()
                        .isDegraded(OperatorWarningCode.STORAGE_DHT_MARKER_UNVERIFIED)).as("Q3: the attempt that opens closes the degrade")
                                                                                     .isFalse();
    }

    /// O-1219-ENC-B G3: a plaintext own mode (keyless, marker committed false) never waits for coverage.
    @Test
    @Timeout(value = 60, unit = SECONDS)
    void plaintextOwnMode_withoutCoverage_opens() {
        install(Map.of(MARKER_KEY, EncryptionMarkerValue.encryptionMarkerValue(false)));
        var check = keylessCheck();

        verify(core(false), check).await(SETTLE_BOUND)
                                  .onFailure(cause -> fail("G3: a plaintext namespace must not wait for coverage: "
                                                           + cause.message()));
        assertAdmitted(check);
        assertThat(kvStore.getTyped(COVERED_KEY, EncryptionMarkerCoveredValue.class)
                          .isEmpty()).as("G3: it opened with no attestation present")
                                     .isTrue();
    }

    /// O-1219-ENC-B G4, worker: a keyring worker over a committed encrypted marker whose replica holds no attestation stays
    /// gated, then opens once the attestation reaches its replica.
    @Test
    @Timeout(value = 60, unit = SECONDS)
    void worker_withKeyring_overEncryptedMarker_withoutCoverage_staysGated_thenOpensOnceCovered() {
        install(Map.of(MARKER_KEY, EncryptionMarkerValue.encryptionMarkerValue(true)));
        var check = keyringCheck();
        var kv = EncryptionMarkerKv.workerMarkerKv(kvStore, this::apply, () -> true, false);
        var outcome = verify(kv, check);

        awaitAttemptsOrOpen(this::fencedWrites, check);
        assertThat(check.readGate()
                        .isResolved()).as("G4: a worker must wait for the attestation on its replica, as a voter does")
                                      .isFalse();
        assertNotBackedUp(kv, check);

        commitCovered();

        outcome.await(SETTLE_BOUND)
               .onFailure(cause -> fail("G4: the worker opens once covered: " + cause.message()));
        assertAdmitted(check);
    }

    /// O-1219-ENC-B G4, observer: a keyring observer over a committed encrypted marker with no attestation stays gated and
    /// submits nothing, then opens once the attestation is applied.
    @Test
    @Timeout(value = 60, unit = SECONDS)
    void observer_withKeyring_overEncryptedMarker_withoutCoverage_staysGated_thenOpensOnceCovered() {
        install(Map.of(MARKER_KEY, EncryptionMarkerValue.encryptionMarkerValue(true)));
        observing.set(true);
        var check = keyringCheck();
        var kv = countedCore(false);
        var outcome = verify(kv, check);

        awaitAttemptsOrOpen(attempts::get, check);
        assertThat(check.readGate()
                        .isResolved()).as("G4: an observer must wait for the attestation, as a voter does")
                                      .isFalse();
        assertNotBackedUp(kv, check);

        commitCovered();

        outcome.await(SETTLE_BOUND)
               .onFailure(cause -> fail("G4: the observer opens once covered: " + cause.message()));
        assertAdmitted(check);
        assertThat(submitted).as("C-D6-1.am3: an observer submits nothing (no barrier, no marker write)")
                             .isEmpty();
    }

    /// O-1219-ENC-B G5: a restored head carries the marker but not the attestation (the restore gate is open). The gate
    /// stays unresolved until a remote push after the restore attests the marker again.
    @Test
    @Timeout(value = 60, unit = SECONDS)
    void restoredHead_withMarkerWithoutCoverage_staysGated_thenOpensOnceCovered() {
        install(Map.of(BackupRestoreKey.backupRestoreKey(),
                       BackupRestoreValue.decided(BackupRestoreOutcome.RESTORED),
                       MARKER_KEY,
                       EncryptionMarkerValue.encryptionMarkerValue(true)));
        var check = keyringCheck();
        var kv = countedCore(true);
        var outcome = verify(kv, check);

        awaitAttemptsOrOpen(attempts::get, check);
        assertThat(check.readGate()
                        .isResolved()).as("G5: a restored marker without its attestation must stay gated")
                                      .isFalse();
        assertNotBackedUp(kv, check);

        commitCovered();

        outcome.await(SETTLE_BOUND)
               .onFailure(cause -> fail("G5: the restored namespace opens once covered: " + cause.message()));
        assertAdmitted(check);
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

    /// C-D6MODE-1 Q4: a mode refusal is terminal, names the instance and carries the operator remedy.
    private static void assertModeRefusal(Cause cause, StorageFactory.EncryptionMarkerCheck check, String committedMode) {
        assertThat(cause.isTerminal()).as("C-D6-1.am4: a mode refusal fail-stops: %s", cause.message())
                                      .isTrue();
        assertThat(cause.message()).as("C-D6MODE-1 Q4: the refusal text")
                                   .contains(check.instanceName())
                                   .contains("the namespace is " + committedMode + "; migrate to a fresh namespace");
    }

    /// Whether `command` is a fenced write of this namespace's marker in `encrypted` mode (its transaction id aside).
    private static boolean writesMode(KVCommand<AetherKey> command, boolean encrypted) {
        return command instanceof KVCommand.FencedWrite<AetherKey, ?> write
               && write.puts()
                       .equals(List.of(new KVCommand.Put<AetherKey, Object>(MARKER_KEY,
                                                                            EncryptionMarkerValue.encryptionMarkerValue(encrypted))));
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
    /// committed before the round, applied locally before it, as Rabia's total order applies them. A [KVCommand.FencedWrite]
    /// is committed through the store's real applier before the answer, as a voter's `apply` completes only after this node
    /// applied it (RabiaEngine `commitChanges`), so a read after it sees the committed winner (O-1219-ENC-A).
    private Promise<List<Object>> apply(List<KVCommand<AetherKey>> commands) {
        submitted.addAll(commands);
        if (commands.stream()
                    .anyMatch(KVCommand.Noop.class::isInstance) && !appliedByBarrier.isEmpty()) {
            install(appliedByBarrier);
        }

        return Promise.success(commitFencedWrites(commands));
    }

    private synchronized List<Object> commitFencedWrites(List<KVCommand<AetherKey>> commands) {
        return commands.stream()
                       .anyMatch(KVCommand.FencedWrite.class::isInstance)
               ? commitAfterRacer(commands)
               : List.of();
    }

    /// The other mode's first opener ([#racer]), ordered by consensus after this boot's phase-1 read and before its first
    /// fenced write: committed once, just ahead of that write.
    private List<Object> commitAfterRacer(List<KVCommand<AetherKey>> commands) {
        var raced = racer.getAndSet(List.of());

        if (!raced.isEmpty()) {
            kvStore.processCommitted(kvStore.createBatch(raced), slot.incrementAndGet());
        }

        return kvStore.<Object> processCommitted(kvStore.createBatch(commands), slot.incrementAndGet());
    }

    /// A worker's forwarded `apply` that this node's replica has not applied yet: recorded, answered, never committed here.
    private Promise<List<Object>> forwardOnly(List<KVCommand<AetherKey>> commands) {
        submitted.addAll(commands);

        return Promise.success(List.of());
    }

    /// A worker whose first forwarded marker write gets no answer: `fate` decides what became of the write, and the caller sees
    /// the forwarder's own terminal cause. Every later write is answered by [#apply].
    private EncryptionMarkerKv workerLosingFirstAnswer(UnaryOperator<List<KVCommand<AetherKey>>> fate, BooleanSupplier replicaReady) {
        var lost = new AtomicBoolean();

        return EncryptionMarkerKv.workerMarkerKv(kvStore,
                                                 commands -> lost.compareAndSet(false, true)
                                                             ? unanswered(fate.apply(commands))
                                                             : apply(commands),
                                                 replicaReady,
                                                 false);
    }

    private Promise<List<Object>> unanswered(List<KVCommand<AetherKey>> commands) {
        submitted.addAll(commands);

        return new ForwardingError.OutcomeUnknown(CORE, new CoreError.Timeout("no answer from the core"), "outcome unknown").promise();
    }

    /// A worker whose first marker write commits and is never answered, so only the attempt bound ends that attempt. Every
    /// later write is answered by [#apply].
    private EncryptionMarkerKv workerNeverAnsweredFirst() {
        var lost = new AtomicBoolean();

        return EncryptionMarkerKv.workerMarkerKv(kvStore,
                                                 commands -> lost.compareAndSet(false, true)
                                                             ? silent(commit(commands))
                                                             : apply(commands),
                                                 () -> true,
                                                 false);
    }

    private Promise<List<Object>> silent(List<KVCommand<AetherKey>> commands) {
        submitted.addAll(commands);

        return Promise.promise();
    }

    private List<KVCommand<AetherKey>> commit(List<KVCommand<AetherKey>> commands) {
        commitFencedWrites(commands);

        return commands;
    }

    private List<KVCommand<AetherKey>> commitOtherMode(List<KVCommand<AetherKey>> commands) {
        commit(List.of(KVCommand.FencedWrite.fencedWrite(List.of(new KVCommand.Put<AetherKey, AetherValue>(MARKER_KEY,
                                                                                                            EncryptionMarkerValue.encryptionMarkerValue(true))))));

        return commands;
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

    private static StorageFactory.EncryptionMarkerCheck siblingKeylessCheck() {
        return new StorageFactory.EncryptionMarkerCheck(SIBLING_INSTANCE,
                                                 "archive-blocks",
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

    /// One OPEN attempt over `kv` (the single-attempt seam) fails with the retryable not-backed-up cause (O-1219-ENC-B).
    private static void assertNotBackedUp(EncryptionMarkerKv kv, StorageFactory.EncryptionMarkerCheck check) {
        var attempt = StorageFactory.attemptKvMarker(kv, check, ATTEMPT_TIMEOUT)
                                    .await(SETTLE_BOUND);

        assertThat(attempt.isFailure()).as("an attempt with the marker uncovered must fail")
                                       .isTrue();
        attempt.onFailure(cause -> assertThat(cause).isInstanceOf(EncryptionMarkerKv.MarkerReadPending.EncryptionMarkerNotBackedUp.class))
               .onFailure(cause -> assertThat(cause.message()).as("the operator-readable cause names the missing backup")
                                                              .contains("not yet in a remote backup"))
               .onFailure(cause -> assertThat(cause.isTerminal()).as("not backed up yet is retryable, never a refusal")
                                                                 .isFalse());
    }

    /// Waits until the retry loop has run [#GATED_ATTEMPTS] attempts, or the gate resolved (so a gate that opens fails the
    /// caller's assertion, not this wait).
    private static void awaitAttemptsOrOpen(IntSupplier attemptCount, StorageFactory.EncryptionMarkerCheck check) {
        PollUntil.pollUntil(() -> attemptCount.getAsInt() >= GATED_ATTEMPTS || check.readGate()
                                                                                    .isResolved(),
                            reached -> reached,
                            Duration.ofSeconds(10))
                 .assertMet("the marker check retried or settled");
    }

    /// A core node whose per-attempt branch poll ([EncryptionMarkerKv#isObserving]) counts the attempts.
    private EncryptionMarkerKv countedCore(boolean backupEnabled) {
        return EncryptionMarkerKv.coreMarkerKv(kvStore, this::apply, backupEnabled, this::countAttempt, pendingCatchUp::get);
    }

    private boolean countAttempt() {
        attempts.incrementAndGet();

        return observing.get();
    }

    /// A worker's attempts: each OPEN attempt submits one fenced marker write.
    private int fencedWrites() {
        return (int) submitted.stream()
                              .filter(KVCommand.FencedWrite.class::isInstance)
                              .count();
    }

    /// O-1219-ENC-B: the backup worker's attestation as production submits it, a plain `Put` of the unit value
    /// (ClusterBootstrapAssembly `submitCoverage`; the key is not `FencedWriteOnly`), committed through the store's real
    /// applier, then read back so a dropped seed fails here and not as a hang.
    private void commitCovered() {
        commitCovered(COVERED_KEY);
    }

    private synchronized void commitCovered(EncryptionMarkerCoveredKey key) {
        kvStore.processCommitted(kvStore.createBatch(List.of(new KVCommand.Put<AetherKey, AetherValue>(key,
                                                                                                         EncryptionMarkerCoveredValue.encryptionMarkerCoveredValue()))),
                                 slot.incrementAndGet());
        assertThat(kvStore.getTyped(key, EncryptionMarkerCoveredValue.class)
                          .isPresent()).as("the attestation Put must be applied, not dropped")
                                       .isTrue();
    }
}
