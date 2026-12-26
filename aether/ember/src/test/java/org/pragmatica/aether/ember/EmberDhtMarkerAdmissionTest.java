// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.ember;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.stream.Stream;
import org.pragmatica.aether.config.BackupConfig.RestoreMode;
import org.pragmatica.aether.node.AetherNode;
import org.pragmatica.aether.node.NodeCodecs;
import org.pragmatica.aether.node.StorageFactory;
import org.pragmatica.aether.node.backup.GitBackupRepository;
import org.pragmatica.aether.node.lifecycle.NodeState;
import org.pragmatica.aether.slice.kvstore.AetherKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.ClusterIncarnationKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.EncryptionMarkerKey;
import org.pragmatica.aether.slice.kvstore.AetherValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.ClusterIncarnationValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.EncryptionMarkerValue;
import org.pragmatica.aether.slice.kvstore.BackupEntryCodec;
import org.pragmatica.aether.slice.kvstore.BackupEntryCodec.BackupHeader;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Contract;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.io.TimeSpan;
import org.pragmatica.serialization.FrameworkCodecs;
import org.pragmatica.storage.BlockId;
import org.pragmatica.storage.StorageError;
import org.pragmatica.storage.StorageInstance;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import static org.assertj.core.api.Assertions.assertThat;
import static org.pragmatica.aether.ember.EmberCluster.emberCluster;
import static org.pragmatica.testing.PollUntil.pollUntil;

/// #4216, C-D6-1.am2 and C-D6-1.am4 on a real three-voter in-JVM cluster (real Rabia, real leader election, real git),
/// `[backup]` on with a remote that does not exist yet, so the restore decision is held on every node and the D6
/// marker check cannot pass.
///
/// - **am2, voter.** `start()` settles although the check cannot pass; a DHT-tier get and put on the `artifacts`
///   instance are refused with `TierNotAdmitted`, and the node is not ready. Before am2 `start()` waited on the check,
///   so the cluster start never settled (bounded here by [#START_BOUND]: red is a failure, not a job timeout).
/// - **am2 + am3/am5, observer (o3).** Once the decision is FRESH, a fourth core added after formation joins as an
///   observer; its `start()` settles, and its check takes the observer branch: restore decided, then the frontier
///   (`isPendingCatchUp()` false), then a read only. The cluster is plaintext and Ember nodes have no keyring: under
///   O-1219-ENC-A the voters, opening first, committed the namespace's plaintext marker, so the observer reads `false`,
///   its own mode, and opens: a DHT-tier put and get succeed and the node becomes ready. (An observer reading an ABSENT
///   marker stays gated, C-D6-1.am3 (a); that row is pinned by `StorageFactoryKvMarkerGateTest`.) Before am3 the
///   observer's check retried `NodeInactive` forever (the CI shape of `EmberInstanceTagRoundTripTest` tag-5). The fourth
///   core is surplus to the three configured cores, so the leader drains it once the drain-safety grace (twice the
///   membership split timeout) has passed; the case raises the split timeout ([EmberCluster#withRaisedSwimTimeouts]:
///   grace 120 s) so that drain cannot end the node before the operations run.
/// - **am4.** A terminal refusal (`EncryptedTierRequiresKeyring`: the restored backup carries a `true` marker and Ember
///   nodes have no keyring) reaches Ember's `abortStart`, which records the refusal text as the start failure. A
///   not-ready-only node would leave no start failure, and this test goes red.
@PortBudget
class EmberDhtMarkerAdmissionTest {
    private static final int CLUSTER_SIZE = 3;
    private static final int SLOTS = 2 * CLUSTER_SIZE;
    private static final int MGMT_OFFSET = 40;
    private static final int APP_HTTP_OFFSET = 80;
    private static final EmberTestPorts.Block PORTS = new EmberTestPorts.Block(EmberTestPorts.POOL_FIRST,
                                                                                EmberTestPorts.POOL_LAST,
                                                                                EmberTestPorts.POOL_STEP,
                                                                                SLOTS,
                                                                                MGMT_OFFSET,
                                                                                APP_HTTP_OFFSET);
    private static final TimeSpan START_BOUND = TimeSpan.timeSpan(120).seconds();
    private static final TimeSpan STOP_BOUND = TimeSpan.timeSpan(60).seconds();
    /// Above `DhtStorageTier`'s 30 s admission bound: a gated operation must come back refused inside it.
    private static final TimeSpan GATED_OP_BOUND = TimeSpan.timeSpan(60).seconds();
    private static final long DECISION_BUDGET_MS = 150_000L;
    private static final Duration AWAIT_INTERVAL = Duration.ofMillis(250);
    private static final String PREFIX = "dma";
    private static final String OBSERVER_ID = "dma-9";
    private static final String ARTIFACTS = "artifacts";
    /// `StorageFactory.sharedTier`: a DHT shared tier's key prefix is `<instance>-blocks`.
    private static final String ARTIFACTS_DHT_PREFIX = "artifacts-blocks";
    private static final String BACKUP_BRANCH = "kv-backup";
    private static final String LINEAGE = "01K4ZT9Q6W3X8Y2B7C5D1E0F9G";
    private static final String INCARNATION_ID = "01K4ZT9Q6W3X8Y2B7C5D1INST0";

    @TempDir
    Path temp;

    private EmberCluster cluster;

    @AfterEach
    void tearDown() {
        if (cluster != null) {
            assertThat(cluster.stop()
                              .await(STOP_BOUND)
                              .fold(Cause::message, _ -> "stopped")).isEqualTo("stopped");
        }
    }

    @Test
    @Timeout(420)
    void am2_voter_startSettles_gatedDhtOpsRefused_andNotReady_whileTheCheckCannotPass() {
        startCluster(temp.resolve("remote.git"));

        var voters = List.copyOf(cluster.allNodes());

        voters.forEach(node -> assertAdmissionPending(node, "voter"));
        // Every gated operation waits out the admission bound (30 s) on its own, so all of them start before the first is awaited.
        var operations = voters.stream()
                               .flatMap(node -> startGatedOperations(node, "voter"))
                               .toList();

        operations.forEach(GatedOperation::assertRefused);
        voters.forEach(node -> assertNotReady(node, "voter"));
    }

    @Test
    @Timeout(600)
    void o3_observer_withoutKeyring_opensOnThePlaintextMarkerTheVotersCommitted_afterTheFrontier_putGetSucceed_andBecomesReady() {
        var remote = temp.resolve("remote.git");

        // C-D6-1.am2: the grace raised past the observer's operations, so the surplus drain cannot end it (see the class doc).
        startCluster(remote, EmberCluster::withRaisedSwimTimeouts);
        git(temp, "init", "--quiet", "--bare", remote.toString());
        awaitTrue("every voter admits its DHT tier once the FRESH decision commits",
                  () -> cluster.allNodes()
                               .stream()
                               .allMatch(node -> StorageFactory.pendingDhtAdmissions(node.storageSetups())
                                                               .isEmpty()));

        assertThat(cluster.addCoreNode(OBSERVER_ID)
                          .await(START_BOUND)
                          .fold(Cause::message, _ -> "started")).as("C-D6-1.am2: an observer's start() settles without "
                                                                    + "waiting on its marker check")
                                                                .isEqualTo("started");
        var observer = cluster.getNode(OBSERVER_ID)
                              .unwrap();

        // Restated (#4228): C-D6-1.am3 as amended for O-1219-ENC-A replaces am5's open on an absent marker; the voters
        // committed plaintext before this observer joined, so it opens on its own mode, never on absence.
        awaitTrue("O-1219-ENC-A: the no-keyring observer's check opens on the voters' committed plaintext marker after the frontier",
                  () -> StorageFactory.pendingDhtAdmissions(observer.storageSetups())
                                      .isEmpty());
        var content = randomContent();

        assertThat(outcome(artifacts(observer).put(content)
                                              .mapToUnit())).as("o3: a DHT-tier put on the admitted observer succeeds")
                                                            .isNull();
        assertThat(outcome(artifacts(observer).get(BlockId.blockId(content)
                                                          .unwrap())
                                              .mapToUnit())).as("o3: a DHT-tier get on the admitted observer succeeds")
                                                            .isNull();
        awaitTrue("o3: the admitted observer becomes ready",
                  () -> observer.nodeLifecycle()
                                .currentState() == NodeState.ACTIVE);
    }

    /// ENC-A.am1 worker row: a keyless worker writes its plaintext marker FORWARDED to a core (CTO 12-22, never the passive
    /// engine's own `apply`, which answers NodeInactive on every attempt), re-reads, and opens on the committed `false`.
    @Test
    @Timeout(600)
    void w1_worker_withoutKeyring_writesThroughItsForwardingNode_opensItsDhtTier_andBecomesReady() {
        var remote = temp.resolve("remote.git");

        startCluster(remote);
        git(temp, "init", "--quiet", "--bare", remote.toString());
        awaitTrue("every voter admits its DHT tier once the FRESH decision commits",
                  () -> cluster.allNodes()
                               .stream()
                               .allMatch(node -> StorageFactory.pendingDhtAdmissions(node.storageSetups())
                                                               .isEmpty()));

        var added = cluster.addWorkerNode()
                           .await(START_BOUND);

        assertThat(added.isSuccess()).as("the worker process starts: " + added)
                                     .isTrue();
        var worker = cluster.getNode(added.unwrap()
                                          .id())
                            .unwrap();

        awaitTrue("ENC-A.am1: the keyless worker's marker check opens its DHT tier",
                  () -> StorageFactory.pendingDhtAdmissions(worker.storageSetups())
                                      .isEmpty());
        awaitTrue("the admitted worker becomes ready", worker::isReady);
        assertThat(worker.kvStore()
                         .getTyped(EncryptionMarkerKey.forNamespace(ARTIFACTS_DHT_PREFIX)
                                                     .unwrap(),
                                   EncryptionMarkerValue.class)).as("the namespace marker is committed plaintext")
                                                                .isEqualTo(Option.some(EncryptionMarkerValue.encryptionMarkerValue(false)));
    }


    @Test
    @Timeout(420)
    void am4_terminalRefusal_reachesAbortStart_withTheRefusalText() {
        var remote = temp.resolve("remote.git");

        startCluster(remote);
        seedBackupRemote(remote);

        awaitTrue("C-D6-1.am4: the terminal refusal reaches abortStart (a recorded start failure)",
                  () -> cluster.lastStartFailure()
                               .isPresent());
        assertThat(cluster.lastStartFailure()
                          .unwrap()
                          .nodeFailures()
                          .values()).as("C-D6-1.am4: the start failure carries the refusal text")
                                    .anyMatch(text -> text.contains(ARTIFACTS));
    }
    // --- helpers ---
    private void startCluster(Path remote) {
        startCluster(remote, _ -> {});
    }

    private void startCluster(Path remote, Consumer<EmberCluster> harness) {
        cluster = EmberTestPorts.startedCluster(PORTS, basePort -> {
                                                    var attempt = emberCluster(CLUSTER_SIZE,
                                                                               basePort,
                                                                               basePort + MGMT_OFFSET,
                                                                               basePort + APP_HTTP_OFFSET,
                                                                               PREFIX);

                                                    attempt.withKvBackup(temp.resolve("nodes"), remote.toString(), RestoreMode.AUTO);
                                                    harness.accept(attempt);
                                                    return attempt;
                                                },
                                                attempt -> attempt.start(Set.of()),
                                                EmberCluster::stop,
                                                START_BOUND);
    }

    /// One operation started against a gated tier, named for the failure message. Its bound runs from its own start, so an operation
    /// that hangs is not excused by the time the ones asserted before it took.
    private record GatedOperation(String name, Promise<Unit> operation) {
        static GatedOperation gatedOperation(String name, Promise<Unit> started) {
            return new GatedOperation(name, started.timeout(GATED_OP_BOUND));
        }

        @Contract
        void assertRefused() {
            assertThat(outcome(operation)).as("C-D6-1.am2: %s", name)
                                          .isInstanceOf(StorageError.TierNotAdmitted.class);
        }
    }

    @Contract
    private static void assertAdmissionPending(AetherNode node, String role) {
        assertThat(StorageFactory.pendingDhtAdmissions(node.storageSetups())).as("PRECONDITION (%s %s): the marker check has not passed",
                                                                                 role,
                                                                                 node.self())
                                                                             .anySatisfy(entry -> assertThat(entry).startsWith(ARTIFACTS));
    }

    private static Stream<GatedOperation> startGatedOperations(AetherNode node, String role) {
        var instance = artifacts(node);
        var content = randomContent();

        return Stream.of(GatedOperation.gatedOperation("a DHT-tier get before the check passes, on %s %s".formatted(role, node.self()),
                                                       instance.get(BlockId.blockId(content)
                                                                           .unwrap())
                                                               .mapToUnit()),
                         GatedOperation.gatedOperation("a DHT-tier put before the check passes, on %s %s".formatted(role, node.self()),
                                                       instance.put(content)
                                                               .mapToUnit()));
    }

    @Contract
    private static void assertNotReady(AetherNode node, String role) {
        assertThat(node.nodeLifecycle()
                       .currentState()).as("C-D6-1.am2: %s %s is not ready while its DHT tier is not admitted",
                                           role,
                                           node.self())
                                       .isNotEqualTo(NodeState.ACTIVE);
    }

    private static StorageInstance artifacts(AetherNode node) {
        return node.storageSetups()
                   .get(ARTIFACTS)
                   .instance();
    }

    private static byte[] randomContent() {
        var content = new byte[64];

        ThreadLocalRandom.current()
                         .nextBytes(content);

        return content;
    }

    /// The failure an operation ends with inside [#GATED_OP_BOUND], or `null` when it succeeds.
    private static Cause outcome(Promise<Unit> operation) {
        return operation.await(GATED_OP_BOUND)
                        .fold(cause -> cause, _ -> null);
    }

    /// A backup whose state carries a `true` marker for the `artifacts` DHT namespace; Ember nodes have no keyring.
    private void seedBackupRemote(Path remote) {
        var header = BackupHeader.backupHeader(LINEAGE, 3, INCARNATION_ID, 40);
        var entries = Map.<AetherKey, AetherValue>of(EncryptionMarkerKey.forNamespace(ARTIFACTS_DHT_PREFIX)
                                                                        .unwrap(),
                                                     EncryptionMarkerValue.encryptionMarkerValue(true),
                                                     ClusterIncarnationKey.clusterIncarnationKey(),
                                                     ClusterIncarnationValue.clusterIncarnationValue(LINEAGE,
                                                                                                     header.incarnation(),
                                                                                                     INCARNATION_ID));
        var seeder = temp.resolve("seeder");
        var staging = temp.resolve("remote-seed.git");
        var document = BackupEntryCodec.backupEntryCodec(NodeCodecs.nodeCodecs(FrameworkCodecs.frameworkCodecs()))
                                       .encode(header.revision(), entries)
                                       .unwrap();

        git(temp, "init", "--quiet", "--bare", staging.toString());
        git(temp, "clone", "--quiet", staging.toString(), seeder.toString());
        git(seeder, "checkout", "--quiet", "-B", BACKUP_BRANCH);
        try {
            Files.writeString(seeder.resolve(GitBackupRepository.FILE), document);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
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

    private static void awaitTrue(String what, BooleanSupplier condition) {
        pollUntil(condition::getAsBoolean,
                  Boolean::booleanValue,
                  Duration.ofMillis(DECISION_BUDGET_MS),
                  AWAIT_INTERVAL).assertMet(what);
    }

    private static String git(Path dir, String... args) {
        var command = new ArrayList<>(List.of("git", "-C", dir.toString()));

        command.addAll(List.of(args));
        try {
            var process = new ProcessBuilder(command).redirectErrorStream(true)
                                                     .start();
            var output = new String(process.getInputStream()
                                           .readAllBytes(),
                                    StandardCharsets.UTF_8);

            if (process.waitFor() != 0) {
                throw new AssertionError(String.join(" ", command) + " failed: " + output);
            }

            return output;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        } catch (InterruptedException e) {
            Thread.currentThread()
                  .interrupt();

            throw new AssertionError(e);
        }
    }
}
