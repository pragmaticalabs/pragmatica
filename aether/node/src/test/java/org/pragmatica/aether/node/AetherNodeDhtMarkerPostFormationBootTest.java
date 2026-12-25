// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.node;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.pragmatica.aether.api.ManagementApiResponses.ComponentHealth;
import org.pragmatica.aether.api.routes.StatusRoutes;
import org.pragmatica.aether.config.AppHttpConfig;
import org.pragmatica.aether.config.BackupConfig;
import org.pragmatica.aether.config.HttpProtocol;
import org.pragmatica.aether.config.SliceConfig;
import org.pragmatica.aether.config.StorageConfig;
import org.pragmatica.aether.config.StorageEncryptionConfig;
import org.pragmatica.aether.environment.EnvironmentIntegration;
import org.pragmatica.aether.environment.SecretsProvider;
import org.pragmatica.aether.node.backup.GitBackupRepository;
import org.pragmatica.aether.node.backup.RestoreGate;
import org.pragmatica.aether.node.lifecycle.NodeState;
import org.pragmatica.aether.resource.ResourceProvider;
import org.pragmatica.aether.slice.kvstore.AetherKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.ClusterIncarnationKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.EncryptionMarkerKey;
import org.pragmatica.aether.slice.kvstore.AetherValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.BackupRestoreOutcome;
import org.pragmatica.aether.slice.kvstore.AetherValue.ClusterIncarnationValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.EncryptionMarkerValue;
import org.pragmatica.aether.slice.kvstore.BackupEntryCodec;
import org.pragmatica.aether.slice.kvstore.BackupEntryCodec.BackupHeader;
import org.pragmatica.config.ConfigService;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.net.NodeInfo;
import org.pragmatica.dht.DHTConfig;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.io.TimeSpan;
import org.pragmatica.lang.utils.Causes;
import org.pragmatica.net.tcp.TlsConfig;
import org.pragmatica.serialization.FrameworkCodecs;
import org.pragmatica.serialization.SliceCodec;
import org.pragmatica.storage.EncryptingStorageTier;
import org.pragmatica.storage.EncryptionError;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.fail;
import static org.pragmatica.lang.io.TimeSpan.timeSpan;
import static org.pragmatica.net.tcp.NodeAddress.nodeAddress;

/// #858: exercises the post-formation DHT marker check on a REAL, self-forming single-node cluster
/// through `AetherNode.start()` -- the boundary the #858 fix moved the check across (previously
/// `createAll`, called from the constructor, awaited the marker check for up to
/// [StorageFactory#DHT_MARKER_TIMEOUT] before the `DHTClient` could route).
///
/// Four claims, each with its own test:
///
///   1. Construction stays fast even when the 'artifacts' instance carries a DHT tier with no
///      keyring -- the branch that used to block. "start() succeeds" is not evidence of this by
///      itself (a slow-but-eventually-successful construction would pass such an assertion); the
///      timing bound is the actual claim, and its discriminating power is demonstrated in the PR by
///      a mutation probe: reverting `StorageFactory.java`, `AetherNode.java` and `DhtStorageTier.java`
///      to their pre-#858 shapes (`e01e32dad`) and re-running this test alone shows it fail at ~30 s.
///   2. With a keyring configured on the DHT-backed 'artifacts' instance, `start()` performs the
///      deferred write for real: the marker is read back directly off the node's own `DHTClient`
///      (`ManageableNode.dhtClient()` -- a pre-existing public accessor, not a new test seam; see the
///      class-level note on why no new production surface was needed) and is absent before formation,
///      present with the active key id as its value after `start()` resolves.
///   3. #1052: a definite refusal stays fatal. A marker seeded into the node's own DHT before formation,
///      with no keyring configured, fails the marker check with `EncryptedTierRequiresKeyring`. C-D6-1.am2:
///      `start()` launches the check and does not await it, so the refusal is read from
///      `AetherNode#dhtMarkerCheck`, the promise `Main#exitWithError` fail-stops on (C-D6-1.am4). The same test
///      pins that periodic work arms without waiting on the check.
///   4. #1052: readiness waits on admission. A node whose DHT tier is not admitted never reaches
///      lifecycle `ACTIVE`, even though `start()` resolved. A control node in the same test, admitted
///      normally, does reach it.
///   5. #1052 fix round 2 (SF-1): `/health/ready`'s `dht-admission` component reads THIS node's
///      `storageSetups()`. Pinned on a real node because `StatusRoutesDhtAdmissionTest` stubs
///      `storageSetups -> Map.of()`, and a stub that hands the builder the empty case cannot see the
///      builder ignoring its input (a `List.of()` at the wiring stayed green under round 1's mutation
///      matrix). Before `start()` the 'artifacts' gate is unresolved -- the same state the builder sees
///      while the check retries after formation -- so the component reads DOWN naming `artifacts`; once
///      `start()` has admitted the tier it reads UP. The retrying state itself is not inducible on a
///      single-node boot (below), so "before start()" is its real-node stand-in.
///   6. #849 (adopted from rev1413's probe, 2026-09-22): the built-in `streams` instance's
///      `stream-segments` DHT namespace is reached by the SAME post-formation loop as `artifacts`, in
///      both directions, and readiness waits on it -- the streams siblings of claims 2, 3 and 4.
///      `StorageFactoryEncryptionTest`'s streams cases drive `StorageFactory`'s two admission steps
///      over a test-built check list and cannot see `AetherNode`'s own loop diverge (a hard-coded
///      instance list, a filter); these three can. At the base `d444d22c6` the first two are red:
///      `start()` succeeds over the marked namespace, and no streams marker is written.
///
/// A genuine cross-boot scenario ("marker written by a PRIOR boot, no keyring THIS boot -> refusal")
/// stays infeasible as a real-boot test here: no seam exists across any of the four
/// `AetherNode.aetherNode(...)` factory overloads to share one node's in-memory DHT store with a
/// second, separately-constructed node. Claim 3 reaches the same refusal branch by seeding the marker
/// into this node's own Core KV before `start()` (D6: the marker moved from the DHT to Core KV), through the
/// pre-existing `kvStore()` accessor. The
/// cross-boot shape stays covered at the `StorageFactory` unit level by
/// `StorageFactoryEncryptionTest#verifyKvMarker_fails_whenDhtCarriesEncryptionMarker_andDiskUnavailable_andNoKeyringSupplied`.
/// The transient (retry) path cannot be induced on a real single-node boot, whose DHT always answers. It
/// is pinned at the `StorageFactory` level by `StorageFactoryKvMarkerRetryTest`.
class AetherNodeDhtMarkerPostFormationBootTest {
    private static final String SECRET_PATH = "path/to/k1";
    private static final String ACTIVE_KEY_ID = "k1";
    private static final String VALID_AES256_KEY = Base64.getEncoder().encodeToString(new byte[32]);
    /// #849: the streams DHT namespace (D6: its marker is the Core KV `EncryptionMarkerKey` for this prefix).
    private static final String STREAMS_PREFIX = "stream-segments";
    private static final SliceCodec NODE_CODEC = NodeCodecs.nodeCodecs(FrameworkCodecs.frameworkCodecs());
    private static final TimeSpan START_BOUND = timeSpan(15).seconds();
    /// O-1219-ENC-B: an encrypted namespace opens only once the leader committed the restore decision, its backup worker pushed
    /// the marker to the remote and attested it (debounce up to `KvBackupService.Timing` max delay, then the push) and the
    /// check's next retry read that, so its check gets this bound. Those tests use [#startElectingAndCheck].
    private static final TimeSpan COVERED_OPEN_BOUND = timeSpan(60).seconds();
    private static final long CONSTRUCTION_BOUND_MS = 5_000;
    private static final long ACTIVE_BOUND_MS = 30_000;
    private static final long MIN_NOT_ACTIVE_WINDOW_MS = 5_000;
    /// C-D6-2 (2): a restore needs leader election, a git fetch and the chunked restore commits before the check may read.
    private static final TimeSpan RESTORE_START_BOUND = timeSpan(90).seconds();
    /// How long start() is watched for resolving while the restore gate is closed (the backup remote does not exist, so
    /// no restore decision can land). Without the restore-decision wait, start() resolves right after the leader is elected
    /// (the Noop barrier: milliseconds on a quiet host, but measured above 5 s on a loaded one, mutate run pjeja3i9cehn); the await
    /// returns the moment start() resolves, so 30 s costs time only on the passing path, where nothing resolves it until the
    /// remote is seeded.
    private static final TimeSpan HOLD_WHILE_BLOCKED = timeSpan(30).seconds();
    private static final String BACKUP_BRANCH = "kv-backup";
    private static final String LINEAGE = "01K4ZT9Q6W3X8Y2B7C5D1E0F9G";
    private static final String INCARNATION_ID = "01K4ZT9Q6W3X8Y2B7C5D1INST0";
    private static final Cause NOT_ADMITTED = Causes.cause("test: DHT tier not admitted");

    @TempDir
    Path tempDir;

    private AetherNode node;
    private AetherNode controlNode;

    @AfterEach
    void tearDown() {
        if (controlNode != null) {
            controlNode.stop().await(timeSpan(10).seconds()).onFailure(cause -> {});
        }
        if (node != null) {
            node.stop().await(timeSpan(10).seconds()).onFailure(cause -> {});
        }
        ConfigService.clear();
        ResourceProvider.clear();
    }

    @Test
    @Timeout(value = 60, unit = SECONDS)
    void construction_staysUnderFiveSeconds_whenArtifactsInstanceHasDhtTierButNoKeyring() {
        var constructStarted = System.nanoTime();

        node = AetherNode.aetherNode(minimalConfig(Option.none(), Option.none(), tempDir), () -> {})
                          .onFailure(cause -> fail("construction must not touch the DHT any more (#858) - " + cause.message()))
                          .unwrap();

        assertThat(elapsedMs(constructStarted)).as("construction must not block on the DHT marker check (#858); "
                                                    + "the pre-#858 code awaited the full 30 s marker timeout here "
                                                    + "-- see the PR's mutation-probe evidence for a run against "
                                                    + "the reverted hunk")
                                                .isLessThan(CONSTRUCTION_BOUND_MS);
    }

    @Test
    @Timeout(value = 120, unit = SECONDS)
    void start_writesDhtMarkerPostFormation_absentBeforePresentAfter_readThroughNodesOwnDhtClient() {
        var provider = (SecretsProvider) path -> Promise.success(Map.of(SECRET_PATH, VALID_AES256_KEY).get(path));
        var environment = Option.some(EnvironmentIntegration.environmentIntegration(Option.none(), Option.some(provider), Option.none()));
        var encryption = Option.some(StorageEncryptionConfig.storageEncryptionConfig(Map.of(ACTIVE_KEY_ID, "${secrets:" + SECRET_PATH + "}"),
                                                                                      ACTIVE_KEY_ID,
                                                                                      false));
        var artifactsConfig = new StorageConfig(8L * 1024 * 1024, 64L * 1024 * 1024,
                                                tempDir.resolve("artifacts-disk").toString(),
                                                tempDir.resolve("snapshots").toString(),
                                                1000, "60s", 5, "", true);

        node = AetherNode.aetherNode(minimalConfig(environment, encryption, artifactsConfig, remoteBackup()), () -> {})
                          .onFailure(cause -> fail("construction must not touch the DHT any more (#858), even with "
                                                  + "a keyring configured - " + cause.message()))
                          .unwrap();

        var check = node.storageSetups()
                        .get("artifacts")
                        .dhtMarkerCheck()
                        .unwrap();
        assertThat(kvMarked(node, check.dhtKeyPrefix())).as("the marker must not exist before cluster formation -- "
                                                + "verifyKvMarker runs post-formation, from start(), never during "
                                                + "construction")
                                             .isFalse();

        startElectingAndCheck(node).await(COVERED_OPEN_BOUND)
            .onFailure(cause -> fail("start() must succeed, write the DHT marker post-formation, and open the encrypted "
                                     + "namespace once the leader's backup push to the remote attested it - " + cause.message()));
        assertThat(check.readGate()
                        .isResolved()).as("O-1219-ENC-B end to end: the real leader pushed, attested, and the gate opened")
                                      .isTrue();

        assertThat(kvMarked(node, check.dhtKeyPrefix())).as("start() must have written the DHT marker for the encrypted "
                                              + "'artifacts' instance once cluster formation resolved")
                                            .isTrue();
    }

    @Test
    @Timeout(value = 60, unit = SECONDS)
    void start_failsWithEncryptedTierRequiresKeyring_whenDhtMarkerPresentAndNoKeyring() {
        node = AetherNode.aetherNode(minimalConfig(Option.none(), Option.none(), tempDir), () -> {})
                          .onFailure(cause -> fail("construction must succeed - " + cause.message()))
                          .unwrap();

        var check = node.storageSetups()
                        .get("artifacts")
                        .dhtMarkerCheck()
                        .unwrap();
        seedKvMarker(node, check.dhtKeyPrefix());

        startAndCheck(node)
            .await(START_BOUND)
            .onSuccess(_ -> fail("a DHT marker present with no keyring must still fail the marker check -- #858's safety "
                                 + "property, which #1052 keeps; C-D6-1.am4: Main#exitWithError fail-stops on it (exit 1)"))
            .onFailure(cause -> assertThat(cause).as("the refusal must end start() with its own cause; a CoreError.Timeout "
                                                     + "here means the definite mismatch was being retried")
                                                 .isInstanceOf(EncryptionError.EncryptedTierRequiresKeyring.class));

        assertThat(node.nodeLifecycle().currentState()).as("a node whose DHT tier was refused must never report ACTIVE")
                                                      .isNotEqualTo(NodeState.ACTIVE);
        assertThat(node.periodicTasks().armedCount()).as("#1052: periodic work arms once formation resolves and must not "
                                                         + "wait on the marker check -- a replacement still retrying can "
                                                         + "already be leader, and its leader ticks must run")
                                                     .isPositive();
    }

    /// C-D6-2 (2), pinning C-D6-1 (1) through the real boot with `[backup]` ON: the encrypted marker exists ONLY in the
    /// backup (this node's Core KV is empty before `start()`), and the keyless node must still refuse, so the read waits
    /// for the cluster's restore decision and then sees the restored marker. Without that wait the first read finds no
    /// marker and admits the namespace (`start()` succeeds), which this test fails on. Also proves the decision was a
    /// real RESTORED one: a FRESH decision would leave the marker out and make the refusal impossible.
    @Test
    @Timeout(value = 180, unit = SECONDS)
    void start_refusesKeylessNode_whenTheMarkerIsOnlyInTheRestoredBackup() {
        var backups = tempDir.resolve("backups");
        var remote = tempDir.resolve("remote.git");
        var backup = BackupConfig.backupConfig(true, backups.toString(), remote.toString(), BackupConfig.RestoreMode.AUTO);

        node = AetherNode.aetherNode(minimalConfig(Option.none(),
                                                   Option.none(),
                                                   HermeticStorage.storageConfigAt(HermeticStorage.uncreatableRootIn(tempDir), false),
                                                   Option.some(backup)),
                                     () -> {})
                          .onFailure(cause -> fail("construction must succeed - " + cause.message()))
                          .unwrap();

        var check = node.storageSetups()
                        .get("artifacts")
                        .dhtMarkerCheck()
                        .unwrap();
        assertThat(kvMarked(node, check.dhtKeyPrefix())).as("PRECONDITION: the marker is NOT in this node's Core KV before the restore")
                                                        .isFalse();
        // The remote path does not exist yet: the restore cannot read its source, so it goes BLOCKED (never FRESH) until it is seeded.
        var started = node.start();

        // A lone node elects no leader of its own (LoneNodeGenesis): the leader the restore coordinator waits for is committed
        // here, with no genesis, so the cluster state the node ends with is the restore's.
        LoneNodeGenesis.electAsTheLeader(node);
        // Deterministic hold: the gate is closed and no decision is committed while the remote is absent, so a check that
        // ends in that state has not waited for the restore decision. C-D6-1.am2: start() itself resolves, it does not
        // await the check.
        assertThat(started.await(HOLD_WHILE_BLOCKED)
                          .fold(Cause::message, _ -> "started")).as("C-D6-1.am2: start() settles while the restore decision is held")
                                                                .isEqualTo("started");
        node.dhtMarkerCheck()
            .await(HOLD_WHILE_BLOCKED);
        assertThat(RestoreGate.isOpen(node.kvStore())).as("the restore gate stays closed while the backup remote is absent")
                                                      .isFalse();
        assertThat(RestoreGate.decision(node.kvStore())).as("no restore decision is committed while the remote is absent")
                                                        .isEqualTo(Option.none());
        assertThat(node.dhtMarkerCheck()
                       .isResolved()).as("C-D6-1 (1): the marker check ended before the restore decision; "
                                         + "the read did not wait for the restore decision")
                                     .isFalse();
        assertThat(StorageFactory.pendingDhtAdmissions(node.storageSetups())).as("C-D6-1.am2: the read gate stays pending while "
                                                                                 + "the check waits")
                                                                             .anySatisfy(entry -> assertThat(entry).startsWith("artifacts"));
        assertThat(node.nodeLifecycle()
                       .currentState()).as("C-D6-1.am2: not ready while the check waits")
                                       .isNotEqualTo(NodeState.ACTIVE);
        seedBackupRemote(remote, check.dhtKeyPrefix());
        node.dhtMarkerCheck()
            .await(RESTORE_START_BOUND)
            .onSuccess(_ -> fail("C-D6-1 (1): a marker present only in the restored backup must still refuse a keyless "
                                 + "node; the check admitted the namespace, so the read did not wait for the restore decision"))
            .onFailure(cause -> assertThat(cause).as("the refusal must come from the restored marker, not from a retry bound")
                                                 .isInstanceOf(EncryptionError.EncryptedTierRequiresKeyring.class));

        assertThat(RestoreGate.decision(node.kvStore())
                              .map(decision -> decision.outcome())).as("the refusal must follow a RESTORED decision")
                                                                   .isEqualTo(Option.some(BackupRestoreOutcome.RESTORED));
        assertThat(kvMarked(node, check.dhtKeyPrefix())).as("the marker the refusal read arrived with the restore")
                                                        .isTrue();
    }

    /// #849, claim 6, reverse direction: a `stream-segments` marker seeded into the node's own DHT,
    /// `streams_encrypted` off (no `[storage.encryption]` at all) -> `start()` fails with
    /// `EncryptedTierRequiresKeyring` NAMING `streams`, the node never reports ACTIVE, and the
    /// refused gate is resolved rather than left pending. The streams sibling of the test above.
    @Test
    @Timeout(value = 60, unit = SECONDS)
    void start_failsNamingStreams_whenStreamSegmentsMarkerPresentAndNoKeyring() {
        node = AetherNode.aetherNode(minimalConfig(Option.none(), Option.none(), tempDir), () -> {})
                          .onFailure(cause -> fail("construction must succeed - " + cause.message()))
                          .unwrap();

        var pendingBeforeStart = StorageFactory.pendingDhtAdmissions(node.storageSetups());

        seedKvMarker(node, STREAMS_PREFIX);

        startAndCheck(node)
            .await(START_BOUND)
            .onSuccess(_ -> fail("a stream-segments marker present with no keyring must fail start() -- if this "
                                 + "passes, the streams check is constructed but never reached by start()"))
            .onFailure(cause -> {
                assertThat(cause).isInstanceOf(EncryptionError.EncryptedTierRequiresKeyring.class);
                assertThat(((EncryptionError.EncryptedTierRequiresKeyring) cause).instanceName()).isEqualTo("streams");
                assertThat(((EncryptionError.EncryptedTierRequiresKeyring) cause).keyId()).isEqualTo(StorageFactory.KEY_ID_NOT_RECORDED);
            });

        assertThat(node.nodeLifecycle().currentState()).as("a node whose streams DHT tier was refused must never report ACTIVE")
                                                      .isNotEqualTo(NodeState.ACTIVE);
        assertThat(node.storageSetups().get("streams").dhtAdmissionPending()).as("the gate is resolved (with the refusal), "
                                                                                 + "not left pending")
                                                                             .isFalse();
        assertThat(pendingBeforeStart).as("before start(), the streams gate must be among the pending admissions -- the "
                                          + "readiness component reads this list")
                                      .contains("streams");
    }

    /// #1170: `artifacts` has a real, encrypted disk tier, so `createAll` stamps its
    /// `.encryption-enabled` BEFORE `start()` runs the post-formation DHT check. A stream-segments
    /// marker seeded into the DHT with `streams_encrypted` off makes that check refuse, and the
    /// refused boot must not leave the stamp: backing `artifacts` out to `encrypted = false` would
    /// otherwise trip its reverse guard on a marker no ciphertext justified.
    @Test
    @Timeout(value = 120, unit = SECONDS)
    void start_leavesNoDiskMarker_whenThePostFormationDhtCheckRefusesTheBoot() {
        var provider = (SecretsProvider) path -> Promise.success(Map.of(SECRET_PATH, VALID_AES256_KEY).get(path));
        var environment = Option.some(EnvironmentIntegration.environmentIntegration(Option.none(), Option.some(provider), Option.none()));
        var encryption = Option.some(StorageEncryptionConfig.storageEncryptionConfig(Map.of(ACTIVE_KEY_ID, "${secrets:" + SECRET_PATH + "}"),
                                                                                      ACTIVE_KEY_ID,
                                                                                      false));
        var realRoot = tempDir.resolve("real-artifacts-root");
        var artifacts = HermeticStorage.storageConfigAt(realRoot, true);
        var marker = Path.of(artifacts.diskPath()).resolve(EncryptingStorageTier.MARKER_FILE_NAME);

        node = AetherNode.aetherNode(minimalConfig(environment, encryption, artifacts, remoteBackup()), () -> {})
                          .onFailure(cause -> fail("construction must succeed - " + cause.message()))
                          .unwrap();

        assertThat(Files.exists(marker)).as("PRECONDITION: createAll stamped the encrypted disk tier before start()")
                                        .isTrue();

        seedKvMarker(node, STREAMS_PREFIX);

        startElectingAndCheck(node)
            .await(COVERED_OPEN_BOUND)
            .onSuccess(_ -> fail("a stream-segments marker present with streams_encrypted off must fail start()"))
            .onFailure(cause -> assertThat(cause).isInstanceOf(EncryptionError.EncryptedTierRequiresKeyring.class));

        assertThat(Files.exists(marker)).as("a boot refused after formation must take back the disk marker it stamped")
                                        .isFalse();
    }

    /// #849, claim 6, forward direction: `streams_encrypted = true` -> `start()` writes
    /// `stream-segments/.encryption-enabled` = active key id, absent before, present after, and the
    /// admitted node reaches ACTIVE.
    @Test
    @Timeout(value = 120, unit = SECONDS)
    void start_writesStreamSegmentsMarker_whenStreamsEncrypted() throws InterruptedException {
        var provider = (SecretsProvider) path -> Promise.success(Map.of(SECRET_PATH, VALID_AES256_KEY).get(path));
        var environment = Option.some(EnvironmentIntegration.environmentIntegration(Option.none(), Option.some(provider), Option.none()));
        var encryption = Option.some(StorageEncryptionConfig.storageEncryptionConfig(Map.of(ACTIVE_KEY_ID, "${secrets:" + SECRET_PATH + "}"),
                                                                                      ACTIVE_KEY_ID,
                                                                                      true));

        node = AetherNode.aetherNode(minimalConfig(environment,
                                                   encryption,
                                                   HermeticStorage.storageConfigAt(HermeticStorage.uncreatableRootIn(tempDir), true),
                                                   remoteBackup()),
                                     () -> {})
                          .onFailure(cause -> fail("construction must succeed with streams_encrypted=true - " + cause.message()))
                          .unwrap();

        assertThat(kvMarked(node, STREAMS_PREFIX)).as("no streams marker before start()")
                                                                                                 .isFalse();

        startElectingAndCheck(node).await(COVERED_OPEN_BOUND)
            .onFailure(cause -> fail("start() must succeed, write the streams DHT marker, and open both encrypted namespaces "
                                     + "once the leader's backup push to the remote attested them - " + cause.message()));

        assertThat(kvMarked(node, STREAMS_PREFIX)).as("start() must have stamped stream-segments once formation resolved").isTrue();
        awaitActive(node);
    }

    /// #849, claim 6, control: unmarked namespace, plain boot -> admitted, reaches ACTIVE, stamps
    /// nothing. Guards against the opposite failure: a streams gate that is constructed but never
    /// resolved would hold readiness forever.
    @Test
    @Timeout(value = 60, unit = SECONDS)
    void start_reachesActiveAndWritesNoStreamsMarker_whenNamespaceUnmarkedAndStreamsNotEncrypted() throws InterruptedException {
        node = AetherNode.aetherNode(minimalConfig(Option.none(), Option.none(), tempDir), () -> {})
                          .onFailure(cause -> fail("construction must succeed - " + cause.message()))
                          .unwrap();

        startAndCheck(node).await(START_BOUND).onFailure(cause -> fail("plain start() must succeed - " + cause.message()));

        awaitActive(node);
        assertThat(kvMarked(node, STREAMS_PREFIX)).as("a plain boot stamps nothing")
                                                                                                                    .isFalse();
        assertThat(StorageFactory.pendingDhtAdmissions(node.storageSetups())).isEmpty();
    }

    @Test
    @Timeout(value = 150, unit = SECONDS)
    void start_neverReportsActive_whileADhtTierIsNotAdmitted_whileAdmittedControlDoes() throws InterruptedException {
        controlNode = AetherNode.aetherNode(minimalConfig(Option.none(), Option.none(), tempDir), () -> {})
                                 .onFailure(cause -> fail("control construction must succeed - " + cause.message()))
                                 .unwrap();
        startAndCheck(controlNode)
                   .await(START_BOUND)
                   .onFailure(cause -> fail("control start() must succeed - " + cause.message()));

        var controlActiveMs = awaitActive(controlNode);

        controlNode.stop().await(timeSpan(10).seconds()).onFailure(cause -> {});
        controlNode = null;

        node = AetherNode.aetherNode(minimalConfig(Option.none(), Option.none(), tempDir), () -> {})
                          .onFailure(cause -> fail("construction must succeed - " + cause.message()))
                          .unwrap();
        // Stands in for a marker check that has not admitted the tier: the gate is first-writer-wins, so
        // start()'s own (successful) check can no longer admit it. Pending and refused are the same case
        // for readiness -- neither is success.
        node.storageSetups()
            .get("artifacts")
            .dhtMarkerCheck()
            .unwrap()
            .readGate()
            .resolve(NOT_ADMITTED.result());

        startAndCheck(node)
            .await(START_BOUND)
            .onFailure(cause -> fail("start() itself must succeed: this node's DHT holds no marker - " + cause.message()));
        // The control's genesis, here too: only the unadmitted tier may keep this node from ACTIVE.
        LoneNodeGenesis.mintAsTheLeader(node);

        var window = Math.max(MIN_NOT_ACTIVE_WINDOW_MS, 3 * controlActiveMs);
        var deadline = System.currentTimeMillis() + window;

        while (System.currentTimeMillis() < deadline) {
            assertThat(node.nodeLifecycle().currentState()).as("a node whose DHT tier is not admitted must not report ACTIVE "
                                                              + "(the admitted control reached it in %d ms; watched %d ms)",
                                                              controlActiveMs,
                                                              window)
                                                          .isNotEqualTo(NodeState.ACTIVE);
            Thread.sleep(50);
        }
    }

    @Test
    @Timeout(value = 60, unit = SECONDS)
    void readiness_reportsDhtAdmissionDownNamingArtifacts_beforeStart_andUpOnceAdmitted() {
        node = AetherNode.aetherNode(minimalConfig(Option.none(), Option.none(), tempDir), () -> {})
                          .onFailure(cause -> fail("construction must succeed - " + cause.message()))
                          .unwrap();
        var routes = StatusRoutes.statusRoutes(() -> node, node::appHttpServer);

        assertThat(node.storageSetups().get("artifacts").dhtAdmissionPending()).as("PRECONDITION: the real node's 'artifacts' "
                                                                                    + "marker check is pending before start()")
                                                                                .isTrue();

        var before = dhtAdmissionComponent(routes);
        assertThat(before.status()).as("/health/ready must read the REAL node's pending check as DOWN -- an empty or "
                                       + "stubbed setups map at the wiring would read UP here")
                                   .isEqualTo("DOWN");
        assertThat(before.detail()).as("the component must name the instance holding the node not-ready")
                                   .contains("artifacts");

        startAndCheck(node)
            .await(START_BOUND)
            .onFailure(cause -> fail("start() must succeed: this node's DHT holds no marker - " + cause.message()));

        var after = dhtAdmissionComponent(routes);
        assertThat(after.status()).as("once start() admitted the tier the same wiring must read UP (detail: %s)",
                                      after.detail())
                                  .isEqualTo("UP");
    }

    private static ComponentHealth dhtAdmissionComponent(StatusRoutes routes) {
        return routes.buildReadinessResponse()
                     .components()
                     .stream()
                     .filter(component -> component.name().equals("dht-admission"))
                     .findFirst()
                     .orElseGet(() -> fail("/health/ready must carry the dht-admission component"));
    }

    /// D6: whether the node's own Core KV holds the encrypted marker for `dhtKeyPrefix`'s namespace.
    private static boolean kvMarked(AetherNode candidate, String dhtKeyPrefix) {
        return candidate.kvStore()
                        .getTyped(markerKey(dhtKeyPrefix), EncryptionMarkerValue.class)
                        .filter(EncryptionMarkerValue::encrypted)
                        .isPresent();
    }

    /// C-D6-1.am2: `start()` no longer awaits the marker check, so a test that asserts the check's outcome (a written
    /// marker, a refusal, an admitted tier) waits for `start()` and then for [AetherNode#dhtMarkerCheck].
    private static Promise<Unit> startAndCheck(AetherNode candidate) {
        return candidate.start()
                        .flatMap(_ -> candidate.dhtMarkerCheck());
    }

    /// [#startAndCheck] for a node with a backup remote: the check waits for the restore decision only a leader commits, and a
    /// lone node elects none ([LoneNodeGenesis]), so the leader is committed here between `start()` and the wait.
    private static Promise<Unit> startElectingAndCheck(AetherNode candidate) {
        var started = candidate.start();

        LoneNodeGenesis.electAsTheLeader(candidate);
        return started.flatMap(_ -> candidate.dhtMarkerCheck());
    }

    /// D6: installs the encrypted marker for `dhtKeyPrefix`'s namespace into the node's own Core KV before `start()`, beside
    /// whatever the KV already holds -- the state a keyring node's earlier boot (or a restored backup) leaves behind.
    private static void seedKvMarker(AetherNode candidate, String dhtKeyPrefix) {
        var state = new HashMap<AetherKey, AetherValue>(candidate.kvStore()
                                                                 .snapshotWithRevision(_ -> true)
                                                                 .entries());

        state.put(markerKey(dhtKeyPrefix), EncryptionMarkerValue.encryptionMarkerValue(true));
        assertThat(candidate.kvStore()
                            .restoreSnapshot(NODE_CODEC.canonical()
                                                       .encode(state))
                            .isSuccess()).as("PRECONDITION: seeding the marker into the node's own Core KV")
                                         .isTrue();
    }

    private static EncryptionMarkerKey markerKey(String dhtKeyPrefix) {
        return EncryptionMarkerKey.forNamespace(dhtKeyPrefix)
                                  .unwrap();
    }

    private static long awaitActive(AetherNode candidate) throws InterruptedException {
        var started = System.nanoTime();

        LoneNodeGenesis.mintAsTheLeader(candidate);
        var deadline = System.currentTimeMillis() + ACTIVE_BOUND_MS;

        while (candidate.nodeLifecycle().currentState() != NodeState.ACTIVE && System.currentTimeMillis() < deadline) {
            Thread.sleep(50);
        }

        assertThat(candidate.nodeLifecycle().currentState()).as("CONTROL: an admitted single-node boot must reach ACTIVE "
                                                               + "within %d ms, or the not-ACTIVE assertion proves nothing",
                                                               ACTIVE_BOUND_MS)
                                                           .isEqualTo(NodeState.ACTIVE);

        return elapsedMs(started);
    }

    private static long elapsedMs(long startedAtNanos) {
        return (System.nanoTime() - startedAtNanos) / 1_000_000;
    }

    /// O-1219-ENC-B.am1/am2: an encrypted DHT namespace boots only with `[backup]` and a remote. An empty bare repository is
    /// that remote: a cold start with nothing in it starts fresh, and the leader's backup worker pushes to it and attests.
    private Option<BackupConfig> remoteBackup() {
        var remote = tempDir.resolve("gate-remote.git");

        git(tempDir, "init", "--quiet", "--bare", remote.toString());

        return Option.some(BackupConfig.backupConfig(true,
                                                     tempDir.resolve("gate-backups").toString(),
                                                     remote.toString(),
                                                     BackupConfig.RestoreMode.AUTO));
    }

    /// C-D6-2 (2): a bare git remote whose `kv-backup` branch (the one `ClusterBootstrapAssembly` restores from) holds a KV backup carrying the encrypted marker of the
    /// `artifacts` instance's DHT namespace, beside the cluster incarnation a backup always carries.
    private void seedBackupRemote(Path remote, String prefix) {
        var header = BackupHeader.backupHeader(LINEAGE, 3, INCARNATION_ID, 40);
        var entries = Map.<AetherKey, AetherValue>of(markerKey(prefix),
                                                     EncryptionMarkerValue.encryptionMarkerValue(true),
                                                     ClusterIncarnationKey.clusterIncarnationKey(),
                                                     ClusterIncarnationValue.clusterIncarnationValue(LINEAGE,
                                                                                                     header.incarnation(),
                                                                                                     INCARNATION_ID));
        var seeder = tempDir.resolve("seeder");
        var staging = tempDir.resolve("remote-seed.git");
        var document = BackupEntryCodec.backupEntryCodec(NODE_CODEC)
                                       .encode(header.revision(), entries)
                                       .unwrap();

        git(tempDir, "init", "--quiet", "--bare", staging.toString());
        git(tempDir, "clone", "--quiet", staging.toString(), seeder.toString());
        git(seeder, "checkout", "--quiet", "-B", BACKUP_BRANCH);
        writeFile(seeder.resolve(GitBackupRepository.FILE), document);
        git(seeder, "add", GitBackupRepository.FILE);
        git(seeder, "-c", "user.email=s@x", "-c", "user.name=seed", "commit", "--quiet", "-m", "kv backup (seed)");
        git(seeder, "push", "--quiet", "origin", BACKUP_BRANCH);
        publish(staging, remote);
    }

    /// A node that is already running reads `remote` whenever it retries the restore, and reads an empty repository as "nothing to
    /// restore": the seeded repository appears there in one step.
    private static void publish(Path staging, Path remote) {
        try {
            Files.move(staging, remote, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static void writeFile(Path file, String content) {
        try {
            Files.writeString(file, content);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static void git(Path dir, String... args) {
        var command = new ArrayList<String>(List.of("git", "-C", dir.toString()));

        command.addAll(List.of(args));
        try {
            var process = new ProcessBuilder(command).redirectErrorStream(true).start();
            var output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);

            assertThat(process.waitFor()).as(String.join(" ", command) + ": " + output).isZero();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError(e);
        }
    }

    /// #1276: the synthesized-artifacts shape, rooted in the test's `@TempDir` instead of the machine-global
    /// `/data/aether/...` default. The explicit `artifacts` instance is encrypted exactly when a node-wide
    /// keyring is configured, which is what the synthesized one would have been.
    private static AetherNodeConfig minimalConfig(Option<EnvironmentIntegration> environment,
                                                  Option<StorageEncryptionConfig> storageEncryption,
                                                  Path storageRoot) {
        return minimalConfig(environment,
                             storageEncryption,
                             HermeticStorage.storageConfigAt(HermeticStorage.uncreatableRootIn(storageRoot),
                                                             storageEncryption.isPresent()));
    }

    private static AetherNodeConfig minimalConfig(Option<EnvironmentIntegration> environment,
                                                  Option<StorageEncryptionConfig> storageEncryption,
                                                  StorageConfig artifactsConfig) {
        return minimalConfig(environment, storageEncryption, artifactsConfig, Option.none());
    }

    private static AetherNodeConfig minimalConfig(Option<EnvironmentIntegration> environment,
                                                  Option<StorageEncryptionConfig> storageEncryption,
                                                  StorageConfig artifactsConfig,
                                                  Option<BackupConfig> backup) {
        var self = NodeId.nodeId("dht-marker-post-formation-" + UUID.randomUUID()).unwrap();
        var selfInfo = NodeInfo.nodeInfo(self, nodeAddress("localhost", ClusterTestPorts.freeClusterPort()).unwrap());

        return AetherNodeConfig.builder()
                                .self(self).coreNodes(List.of(selfInfo)).managementPort(AetherNodeConfig.MANAGEMENT_DISABLED)
                                .sliceConfig(SliceConfig.sliceConfig()).artifactRepo(DHTConfig.FULL).coreMax(1)
                                .appHttp(AppHttpConfig.appHttpConfig()).tls(Option.none()).quicTls(TlsConfig.selfSignedMutual())
                                .certificateProvider(Option.none()).configProvider(Option.none()).environment(environment)
                                .managementHttpProtocol(HttpProtocol.H1)
                                .storageConfig(Map.of("artifacts", artifactsConfig))
                                .backupConfig(backup).build().withStorageEncryption(storageEncryption);
    }
}
