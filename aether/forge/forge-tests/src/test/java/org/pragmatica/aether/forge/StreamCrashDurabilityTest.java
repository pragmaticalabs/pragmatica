// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.forge;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpRequest;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.locks.LockSupport;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.pragmatica.http.HttpOperations;
import org.pragmatica.http.HttpResult;
import org.pragmatica.config.ConfigurationProvider;
import org.pragmatica.lang.Option;
import org.pragmatica.aether.ember.EmberCluster;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.TestMethodOrder;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;

import static org.pragmatica.aether.ember.EmberCluster.emberCluster;
import static org.pragmatica.http.JdkHttpOperations.jdkHttpOperations;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;


/// Streaming-persistence A6 — full-cluster restart crash-durability proof for the per-partition WAL.
///
/// This is the end-to-end gate that the Phase A-WAL write-ahead log actually survives a restart with
/// ZERO loss of acked events. It complements `StreamFanoutConsumerTest` (which locks the in-memory
/// fan-out semantics with the WAL OFF) by turning the WAL ON: the cluster is built with a writable,
/// restart-stable per-node data dir (`EmberCluster.withDataBaseDir(@TempDir)`), so each node's disk
/// tier and per-partition WAL (`<baseDir>/<nodeId>/stream-segments/<nodeId>/wal/<engine key>/0.wal`,
/// the engine key being [#STREAM_NAME]) are live.
///
/// The proof hinges on a deliberately small batch: N=50 events with the `test-events` resource's
/// count retention (100000) keeps every event in the volatile hot ring — nothing is ever sealed or
/// evicted to a segment. So after a full-cluster `stop()`→`start()` the in-memory ring is gone and
/// the ONLY place those 50 events can come back from is the WAL. A plain graceful `stop()`/`start()`
/// already exercises "restart without losing acked events" because publish fsyncs each event into
/// the WAL BEFORE its ack resolves (durability contract); recovering them post-restart therefore
/// proves WAL append + replay, not segment sealing.
///
/// Forge's Rabia persistence is in-memory, so a full-cluster restart wipes the KV (blueprint +
/// stream config). The test re-deploys the same `test-stream` blueprint after restart: that re-puts
/// the deterministic `test-events` stream config, the owner re-materializes partition 0, and
/// partition build opens-or-recovers its WAL and replays the un-sealed tail into a fresh ring before
/// any read is served. Re-deploy carries NO events — it only restores the stream config; the events
/// themselves are recovered from the WAL.
///
/// `test-stream` keeps NO server-side consumer cursor (the slice exposes only `publish`/`read`; every
/// consumer tracks its own offset client-side), so cursor durability is not exercised here — the
/// events-survive assertion is the required A6 proof.
///
/// #431 — WHAT THIS PROVES, AND WHY IT IS THE FULL IN-JVM SCOPE. This is a graceful full-cluster
/// restart, and that is sufficient: stream durability is purely FSYNC-BEFORE-ACK. An owner append
/// resolves its publish ack only after `AppendLog.append`'s `force()` (verified in source), so an
/// acked event is on disk — surviving a `kill -9` — before the caller is told "published". Node
/// shutdown adds NO durability: `AetherNode.stop()` runs `streamPartitionManager.close()`, which only
/// fsyncs bytes ALREADY appended and closes the FD; it never drains un-appended ring events into the
/// WAL. A restart therefore proves fsync-before-ack whether graceful or hard — the hot ring is lost
/// either way, so the WAL is the only recovery source.
///
/// Consequently the ticket's "hard owner kill (SIGKILL, no graceful hooks)" is NOT reproducible — and
/// adds nothing — in the in-JVM Ember harness: every stop routes through `AetherNode.stop()` (close()
/// runs before the stop sequence, once the sealer's bounded stop seal lands), and
/// `EmberCluster.killNode(graceful=false)` only shortens
/// the timeout on the async cluster/network teardown, leaving zombie consensus state that destabilises
/// the fresh cluster's blueprint commit. The residual crash-mid-fsync boundary (killed in the
/// ring-append→fsync window, where the caller is never acked), the "acks concurrent with a restart"
/// stress, and multi-partition coverage (mgmt-API publish hardwires partition 0; the slice's
/// `test-events` is baked `partitions=1`, not overridable by a posted blueprint) are reachable only at
/// the CLOUD level (docker kill) or with a dedicated `partitions>=2` fixture — both out of scope for this
/// in-JVM proof (a SECOND in-JVM restart arm was found unreliable: the cumulatively-slowed 3rd full-cluster
/// formation trips the leader reconciler's deficit-fill, provisioning empty replacement nodes that split
/// HRW ownership — see the #431 handover for the 9-run investigation).
@Tag("Heavy")
@Execution(ExecutionMode.SAME_THREAD)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class StreamCrashDurabilityTest {
    private static final System.Logger LOG = System.getLogger(StreamCrashDurabilityTest.class.getName());

    private final ForgePorts portBlock = ForgePorts.forgePorts();

    private static final int NODES = 5;
    private static final int INSTANCES = 5;
    private static final int EVENT_COUNT = 50;
    private static final Duration WAIT_TIMEOUT = Duration.ofSeconds(240);
    private static final Duration POLL_INTERVAL = Duration.ofMillis(500);
    private static final Duration DRAIN_TIMEOUT = Duration.ofSeconds(90);
    /// How long the tripwire waits for a recovery that is expected not to come.
    private static final Duration TRIPWIRE_RECOVERY_WINDOW = Duration.ofSeconds(60);
    private static final Duration RECOVERY_TIMEOUT = Duration.ofSeconds(240);
    private static final long POLL_GAP_NANOS = Duration.ofMillis(20).toNanos();
    private static final String STREAM_SLICE = TestArtifacts.STREAM_SLICE;
    private static final int PARTITION = 0;
    private static final String BLUEPRINT_ID = "forge.test:stream-crash-durability:1.0.0";
    /// The engine key of the blueprint's `[streams.test-events]` ring ([TestArtifacts#streamEngineKey]):
    /// what `replicaSnapshot` keys by AND the name of the partition's WAL directory
    /// (`StreamPartitionManager` opens `<walBaseDir>/<config.name()>/<partition>.wal`).
    private static final String STREAM_NAME = TestArtifacts.streamEngineKey(BLUEPRINT_ID, "test-events");
    /// The unqualified alias the removal-path redeploy would mint a second ring under (#1040 / #1104).
    private static final String BARE_ALIAS = "test-events";
    private static final Duration OBSERVE_AFTER_REMOVAL = Duration.ofSeconds(20);
    private static final String ERROR_FALLBACK = "{\"error\":\"request failed\"}";
    private static final Pattern EVENT_OBJECT = Pattern.compile("\\{[^{}]*\"offset\"[^{}]*}");
    private static final Pattern OFFSET_FIELD = Pattern.compile("\"offset\"\\s*:\\s*(\\d+)");
    private static final Pattern PAYLOAD_FIELD = Pattern.compile("\"payload\"\\s*:\\s*\"([^\"]*)\"");
    private static final Pattern NODE_COUNT_FIELD = Pattern.compile("\"nodeCount\"\\s*:\\s*(\\d+)");

    Path baseDir;
    private EmberCluster cluster;
    private final HttpOperations http = jdkHttpOperations();

    /// One stream event as observed by a consumer over HTTP.
    private record Event(long offset, String payload) {}

    /// Starts this test's five-node cluster over `dir` (restart-stable per-node data dirs). With `withBackup` the KV is backed up to a
    /// git remote under `dir` and restored on a restart (the supported configuration, #1532/#1533); without it a restart starts from an
    /// empty KV, as Forge's in-memory consensus always did.
    private void startCluster(Path dir, boolean withBackup) {
        this.baseDir = dir;
        // A ConfigurationProvider must be present for the node to enable resource provisioning
        // (StreamPublisher / StreamAccess); without it AetherNode installs a no-op facade that fails
        // every resource-backed slice (mirrors StreamFanoutConsumerTest / ForgeServer).
        var configProvider = ConfigurationProvider.builder()
                                                  .withSystemProperties("aether.")
                                                  .withEnvironment("AETHER_")
                                                  .build();

        cluster = emberCluster(NODES,
                               portBlock.cluster(),
                               portBlock.mgmt(),
                               portBlock.appHttp(),
                               "scd",
                               Option.some(configProvider));
        // Opt in to a writable, restart-stable per-node data dir -> disk tier + per-partition WAL ON.
        cluster.withDataBaseDir(baseDir);
        if (withBackup) {
            var remote = baseDir.resolve("kv-backup-remote.git");

            runGit(baseDir, "init", "--quiet", "--bare", remote.toString());
            cluster.withKvBackup(baseDir.resolve("kv-backup-nodes"),
                                 remote.toString(),
                                 org.pragmatica.aether.config.BackupConfig.RestoreMode.AUTO);
        }

        startAndAwaitReady();
    }

    @AfterEach
    void tearDown() {
        if (cluster != null) {
            var leaderPort = cluster.getLeaderManagementPort().or(anyMgmtPort());

            httpDelete(leaderPort, "/api/v1/blueprints/" + BLUEPRINT_ID);
            LifecycleAwait.bestEffort("cluster stop in tearDown()", cluster, cluster.stop());
            cluster = null;
        }
    }

    private static void runGit(Path cwd, String... args) {
        var command = new ArrayList<String>();

        command.add("git");
        command.addAll(List.of(args));
        try {
            var process = new ProcessBuilder(command).directory(cwd.toFile()).redirectErrorStream(true).start();

            process.getInputStream().readAllBytes();
            if (process.waitFor() != 0) {
                throw new IllegalStateException("git " + String.join(" ", args) + " failed");
            }
        } catch (IOException e) {
            throw new IllegalStateException(e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /// THE A6 gate: publish N acked events that live only in the hot ring + WAL, fully restart the
    /// cluster preserving the per-node data dirs, then prove all N are recovered via WAL replay.
    ///
    /// The supported configuration: `[backup]` is on and restored, so the stream comes back with the SAME incarnation and its WAL
    /// directory (`<engine key>@<incarnation>`, #1567) on the same node id is found again. Measured 50 of 50. Without the backup
    /// the restart creates the stream afresh under a new incarnation and the old log is never looked up; see
    /// [#fullClusterRestart_withoutBackup_recoversNothing_andLeavesTheOldWalUnread].
    @Test
    @Order(1)
    void fullClusterRestart_withBackupRestored_recoversAllAckedEvents_viaWalReplay(@TempDir Path dir) throws IOException {
        startCluster(dir, true);
        var port = appPort();
        var base = head(port);

        assertThat(base).describedAs("fresh dedicated cluster: 'test-events' starts empty (offset 0)").isZero();
        publishBatch(port, "crash", EVENT_COUNT);
        var published = drain(port, base, EVENT_COUNT, deadlineNanos());

        assertContiguousBatch(published, base, "crash");
        // Guard against a false-green where the dir was writable but the WAL silently stayed OFF (or
        // events were never appended): a NON-EMPTY 'test-events' WAL must exist on disk, proving the
        // owner appended + fsync'd the acked events before ack. WAL OFF would leave none.
        assertWalActiveForTestEvents();
        // Full-cluster graceful restart preserving per-node data dirs (same stable node ids -> same
        // dirs). The in-memory ring is lost; only the WAL can bring the 50 events back. Recovery is
        // reconcile-driven: after restart the deterministic HRW owner re-materializes its partition,
        // replays its WAL tail into a fresh ring and — finding no live peer source on a cold start —
        // self-promotes to CAUGHT_UP after a bounded wait, then serves owner-routed reads. So the read
        // is drained with a generous deadline until all N reappear (returns as soon as they do).
        restartCluster();
        var recoveredPort = appPort();
        var recovered = drain(recoveredPort, 0L, EVENT_COUNT, recoveryDeadlineNanos());

        dumpIfShort(recovered, EVENT_COUNT);
        assertThat(recovered).describedAs("WAL replay must recover ALL %d acked events after full-cluster restart "
                                         + "(ring was in-memory and lost; nothing was sealed)",
                                          EVENT_COUNT)
                  .hasSize(EVENT_COUNT);
        assertContiguousBatch(recovered, 0L, "crash");
    }

    /// #1104: a blueprint removal must not reload the slice. About 40 ms after the removal the owning `SliceTargetKey` is gone, and
    /// the node's KV-convergence redeploy (`redeployClaimedActiveSlice`) used to see ACTIVE claimed in the KV with the slice not
    /// loaded, and load it again; with no owning blueprint the stream address fell back to the bare alias `test-events`, which
    /// opened a SECOND ring and a second WAL directory beside the qualified one. The redeploy is now gated on a committed target
    /// (#1083), so nothing is reloaded, nothing activates again, and no WAL for the bare alias ever appears.
    ///
    /// The watcher: after the DELETE the base directory is scanned every 20 ms for [#OBSERVE_AFTER_REMOVAL] and every directory
    /// that holds a WAL is collected, so a ring that is opened and gone again is still seen. The race fires on roughly half of the
    /// runs at the commit the ticket observed it on (n=2), so the deterministic pin is `NodeDeploymentStateRollbackOrphanTest`.
    @Test
    @Order(2)
    void blueprintRemoval_doesNotReloadTheSlice_noSecondStreamRingOpensItsWal(@TempDir Path dir) throws IOException {
        startCluster(dir, false);
        publishBatch(appPort(), "removal", 5);
        var leaderPort = cluster.getLeaderManagementPort().or(anyMgmtPort());

        assertThat(walDirectoryNames()).as("control: the qualified ring's WAL directory exists before the removal")
                  .anyMatch(name -> isRingDirectoryOf(name, STREAM_NAME));
        assertThat(walDirectoryNames()).as("control: no bare-alias ring exists before the removal")
                  .noneMatch(name -> isRingDirectoryOf(name, BARE_ALIAS));
        var removal = httpDelete(leaderPort, "/api/v1/blueprints/" + BLUEPRINT_ID);
        var seen = new java.util.TreeSet<String>();
        var deadline = System.nanoTime() + OBSERVE_AFTER_REMOVAL.toNanos();

        while (System.nanoTime() < deadline) {
            seen.addAll(walDirectoryNames());
            LockSupport.parkNanos(POLL_GAP_NANOS);
        }

        LOG.log(System.Logger.Level.INFO,
                "BLUEPRINT-REMOVAL removal={0} walDirectoriesSeenAfterRemoval={1}",
                removal,
                seen);
        assertThat(seen).as("WAL directories seen for %s after the blueprint removal (removal answered %s): a bare-alias ring is a second activation",
                            OBSERVE_AFTER_REMOVAL,
                            removal)
                  .noneMatch(name -> isRingDirectoryOf(name, BARE_ALIAS));
    }

    private java.util.Set<String> walDirectoryNames() throws IOException {
        var names = new java.util.HashSet<String>();

        for (var wal : walFiles(baseDir)) {
            names.add(wal.getParent().getFileName().toString());
        }

        return names;
    }

    /// TRIPWIRE for the documented rc4 gap (#1569, storage-identity adoption): a whole-cluster restart WITHOUT `[backup]` recovers none
    /// of the acked events, and their WAL stays on disk, unread. The restarted cluster has no KV, so the stream is created again as a
    /// new life with a new incarnation, and its WAL directory is a different one (`<engine key>@<incarnation>`, #1278 ruling C: a
    /// re-created stream never reopens the old life's log). Same node ids and volumes as the supported test above; the only
    /// difference is the backup.
    ///
    /// ENABLED on purpose, asserting today's behaviour (a `@Disabled` test is silence): it reddens the day the old log is adopted,
    /// with the instruction in its message.
    @Test
    @Order(3)
    void fullClusterRestart_withoutBackup_recoversNothing_andLeavesTheOldWalUnread(@TempDir Path dir) throws IOException {
        startCluster(dir, false);
        var port = appPort();
        var base = head(port);

        publishBatch(port, "gap", EVENT_COUNT);
        assertContiguousBatch(drain(port, base, EVENT_COUNT, deadlineNanos()), base, "gap");
        assertWalActiveForTestEvents();
        var incarnationBefore = committedIncarnation();
        var oldWals = testEventsWalSizes();

        restartCluster();
        var recovered = drain(appPort(),
                              0L,
                              EVENT_COUNT,
                              System.nanoTime() + TRIPWIRE_RECOVERY_WINDOW.toNanos());

        assertThat(recovered).as("#1569 landed? An old WAL is adopted after a whole-cluster restart without [backup] (recovered %d of %d): delete this "
                                + "tripwire and assert full recovery",
                                 recovered.size(),
                                 EVENT_COUNT)
                  .isEmpty();
        assertThat(committedIncarnation()).as("the restarted cluster created the stream as a new life")
                  .isNotEqualTo(incarnationBefore);
        assertThat(testEventsWalSizes()).as("the old WAL files are still on disk, byte for byte, never opened")
                  .containsAllEntriesOf(oldWals);
    }

    /// The incarnation of the stream's committed config, as every node sees it (they agree).
    private long committedIncarnation() {
        var seen = new java.util.HashSet<Long>();

        for (var node : cluster.allNodes()) {
            node.kvStore()
                .getTyped(org.pragmatica.aether.slice.kvstore.AetherKey.StreamConfigKey.streamConfigKey(STREAM_NAME),
                          org.pragmatica.aether.slice.kvstore.AetherValue.StreamConfigValue.class)
                .onPresent(value -> seen.add(value.config().incarnation()));
        }

        assertThat(seen).as("every node holds the stream's committed config, with one incarnation").hasSize(1);

        return seen.iterator()
                   .next();
    }

    /// Every `test-events` WAL file under the data dir (any incarnation), by path relative to it, with its size.
    private java.util.Map<String, Long> testEventsWalSizes() throws IOException {
        var sizes = new java.util.TreeMap<String, Long>();

        for (var wal : walFiles(baseDir)) {
            if (isTestEventsWal(wal)) {
                sizes.put(baseDir.relativize(wal).toString(),
                          Files.size(wal));
            }
        }

        return sizes;
    }

    // --- restart ------------------------------------------------------------
    private void restartCluster() {
        LifecycleAwait.settled("cluster stop in restartCluster()", cluster, cluster.stop());
        startAndAwaitReady();
    }

    private void startAndAwaitReady() {
        LifecycleAwait.settled("cluster start in startAndAwaitReady()", cluster, cluster.start());
        await().atMost(WAIT_TIMEOUT).pollInterval(POLL_INTERVAL).until(() -> cluster.currentLeader()
                                                                                    .isPresent());
        await().atMost(WAIT_TIMEOUT).pollInterval(POLL_INTERVAL).until(this::allNodesHealthy);
        // A6: gate on FULL membership. allNodesHealthy() only checks each node's LOCAL quorum flag, which
        // turns true at quorum (3/5). After a full-cluster restart the cold-boot convergence window must
        // let ALL NODES nodes re-form before we publish (pre-restart) or read (post-restart): with RF=1
        // the deterministic HRW owner of test-events[0] must be a rejoined node holding the WAL, not an
        // empty-WAL survivor picked because a straggler was prematurely evicted.
        await().atMost(WAIT_TIMEOUT).pollInterval(POLL_INTERVAL).until(() -> allNodesAreMembers(NODES));
        // Re-deploy: Forge KV is in-memory, so a full-cluster restart wiped the stream config. This
        // re-puts the deterministic `test-events` config -> owner re-materializes partition 0 ->
        // partition build opens-or-recovers the WAL and replays the un-sealed tail. Idempotent if KV
        // survived. Carries NO events (only the stream config); events come from the WAL.
        deployStreamSlice();
        await().atMost(WAIT_TIMEOUT)
             .pollInterval(POLL_INTERVAL)
             .failFast(this::failIfSliceFailed)
             .until(this::appHttpReady);
    }

    // --- WAL on-disk assertion ---------------------------------------------
    private void assertWalActiveForTestEvents() throws IOException {
        var testEventsWals = walFiles(baseDir).stream().filter(StreamCrashDurabilityTest::isTestEventsWal).toList();

        assertThat(testEventsWals).describedAs("stream WAL must be ACTIVE: a 'test-events' WAL file must exist under %s "
                                              + "(WAL OFF -> none; acked events would not survive restart)",
                                               baseDir)
                  .isNotEmpty();
        // Stronger than mere existence (every node opens an empty WAL on materialization): the owner
        // must have actually APPENDED + fsync'd the acked events, so the total on-disk WAL bytes for
        // 'test-events' must be positive.
        long totalBytes = 0;

        for (var wal : testEventsWals) {
            totalBytes += Files.size(wal);
        }

        assertThat(totalBytes).describedAs("the owner's 'test-events' WAL must hold the acked events (non-empty) — proof they "
                                          + "were appended + fsync'd before ack, not just that the WAL dir was writable")
                  .isPositive();
    }

    private static boolean isTestEventsWal(Path walFile) {
        var parent = walFile.getParent();

        return parent != null && isRingDirectoryOf(parent.getFileName().toString(),
                                                   STREAM_NAME);
    }

    /// The WAL directory of a ring is `<engine key>[@<stream incarnation>]` (#1567): a stream with a committed incarnation keeps its
    /// log under the suffixed name, so a stream re-created after a KV wipe never reopens the old life's WAL.
    private static boolean isRingDirectoryOf(String directoryName, String engineKey) {
        return directoryName.equals(engineKey) || directoryName.startsWith(engineKey + "@");
    }

    /// The node is live while this runs: an entry vanishing mid-walk is skipped (#4073), see [LiveDirectoryInspection].
    private static List<Path> walFiles(Path base) throws IOException {
        return LiveDirectoryInspection.regularFiles(base,
                                                    path -> path.getFileName()
                                                                .toString()
                                                                .endsWith(".wal"));
    }

    // --- assertions ---------------------------------------------------------
    private void assertContiguousBatch(List<Event> events, long base, String tag) {
        assertThat(events).describedAs("consumer must receive exactly %d events (no dups, no gaps)",
                                       EVENT_COUNT)
                  .hasSize(EVENT_COUNT);
        for (int i = 0; i < EVENT_COUNT; i++) {
            assertThat(events.get(i).offset()).describedAs("event %d offset (contiguous from base %d)",
                                                           i,
                                                           base)
                      .isEqualTo(base + i);
            assertThat(events.get(i).payload()).describedAs("event %d payload (in publish order)",
                                                            i)
                      .isEqualTo(tag + "-" + i);
        }
    }

    // --- failure-path observability ----------------------------------------
    private void dumpIfShort(List<Event> recovered, int expected) {
        if (recovered.size() < expected) {
            dumpAllNodeStreamState();
        }
    }

    /// On a recovery shortfall, dump EVERY live node's in-JVM replica snapshot (mirrors
    /// `AbstractStreamOwnerFailover.dumpAllReplicaViews`): one WARNING line per node tagged with its own
    /// id, so a non-recovered partition view is diagnosable from the shared forge console instead of the
    /// assertion dying blind. Reads the SAME `StreamReadRouter.replicaSnapshot` the `/api/v1/streams/replicas`
    /// sensor serves, but per-node in-JVM (the HTTP sensor is delegate-routed, #490).
    private void dumpAllNodeStreamState() {
        for (var node : cluster.allNodes()) {
            LOG.log(System.Logger.Level.WARNING,
                    "crash-durability FAIL view self={0}: {1}",
                    node.self(),
                    node.streamReadRouter().replicaSnapshot(STREAM_NAME, PARTITION));
        }
    }

    // --- consumers ----------------------------------------------------------
    private List<Event> drain(int port, long base, int count, long deadlineNanos) {
        var collected = new ArrayList<Event>();
        var offset = base;

        while (collected.size() < count && System.nanoTime() < deadlineNanos) {
            var events = readEvents(port, offset, count);

            if (events.isEmpty()) {
                LockSupport.parkNanos(POLL_GAP_NANOS);
                continue;
            }

            collected.addAll(events);
            offset = events.getLast().offset() + 1;
        }

        return List.copyOf(collected);
    }

    private List<Event> drainAll(int port) {
        var all = new ArrayList<Event>();
        var offset = 0L;

        while (true) {
            var events = readEvents(port, offset, 200);

            if (events.isEmpty()) {
                return List.copyOf(all);
            }

            all.addAll(events);
            offset = events.getLast().offset() + 1;
        }
    }

    private long head(int port) {
        return drainAll(port).size();
    }

    // --- publishing ---------------------------------------------------------
    private void publishBatch(int port, String tag, int count) {
        for (int i = 0; i < count; i++) {
            publish(port, tag + "-" + i);
        }
    }

    private void publish(int port, String payload) {
        var body = "{\"payload\":\"" + payload + "\"}";
        var response = httpPost(port, "/api/stream/publish", body);

        assertThat(response).describedAs("publish '%s' must succeed (and thus be WAL-fsync'd before ack)",
                                         payload)
                  .doesNotContain("\"error\"")
                  .contains("published");
    }

    private List<Event> readEvents(int port, long fromOffset, int maxEvents) {
        var body = "{\"fromOffset\":" + fromOffset + ",\"maxEvents\":" + maxEvents + "}";

        return parseEvents(httpPost(port, "/api/stream/read", body));
    }

    private static List<Event> parseEvents(String body) {
        var events = new ArrayList<Event>();
        Matcher objects = EVENT_OBJECT.matcher(body);

        while (objects.find()) {
            var object = objects.group();
            Matcher offset = OFFSET_FIELD.matcher(object);
            Matcher payload = PAYLOAD_FIELD.matcher(object);

            if (offset.find() && payload.find()) {
                events.add(new Event(Long.parseLong(offset.group(1)),
                                     payload.group(1)));
            }
        }

        return List.copyOf(events);
    }

    // --- deployment + readiness --------------------------------------------
    private void deployStreamSlice() {
        var blueprint = """
            id = "%s"

            [[slices]]
            artifact = "%s"
            instances = %d
            """.formatted(BLUEPRINT_ID, STREAM_SLICE, INSTANCES);
        var leaderPort = cluster.getLeaderManagementPort().or(anyMgmtPort());
        var response = postBlueprintWithRetry(leaderPort, blueprint);

        assertThat(response).describedAs("stream-slice deployment")
                  .doesNotContain("\"error\"")
                  .contains("\"status\":\"applied\"");
    }

    private boolean appHttpReady() {
        var ports = cluster.getAvailableAppHttpPorts();

        if (ports.isEmpty()) {
            return false;
        }

        var body = httpPost(ports.getFirst(), "/api/stream/read", "{\"fromOffset\":0,\"maxEvents\":1}");

        return ! body.contains("\"error\"") && body.contains("events");
    }

    private void failIfSliceFailed() {
        var failed = cluster.slicesStatus()
                            .stream()
                            .anyMatch(s -> s.artifact()
                                            .equals(STREAM_SLICE) && s.state()
                                                                      .equals("FAILED"));

        if (failed) {
            throw new AssertionError("Stream slice deployment FAILED: " + STREAM_SLICE);
        }
    }

    private int appPort() {
        return cluster.getAvailableAppHttpPorts()
                      .stream()
                      .findFirst()
                      .orElseThrow(() -> new AssertionError("No app-http route is ready"));
    }

    private int anyMgmtPort() {
        return cluster.status()
                      .nodes()
                      .getFirst()
                      .mgmtPort();
    }

    private long deadlineNanos() {
        return System.nanoTime() + DRAIN_TIMEOUT.toNanos();
    }

    private long recoveryDeadlineNanos() {
        return System.nanoTime() + RECOVERY_TIMEOUT.toNanos();
    }

    private boolean allNodesHealthy() {
        return cluster.status()
                      .nodes()
                      .stream()
                      .allMatch(node -> checkNodeHealth(node.mgmtPort()));
    }

    private boolean checkNodeHealth(int port) {
        var request = HttpRequest.newBuilder()
                                 .uri(URI.create("http://localhost:" + port + "/api/v1/health"))
                                 .GET()
                                 .timeout(Duration.ofSeconds(5))
                                 .build();

        return http.sendString(request)
                   .await()
                   .map(r -> r.statusCode() == 200 && r.body()
                                                       .contains("\"quorum\":true"))
                   .or(false);
    }

    /// A6 full-membership gate: poll the LEADER's `/api/v1/health` and require quorum AND a member count
    /// that has reached the full expected set. `nodeCount` is the cluster-wide membership count the
    /// bootstrap formation phase also gates on (see `BootstrapPhaseFormation.healthMeetsFloor`).
    private boolean allNodesAreMembers(int expected) {
        var leaderPort = cluster.getLeaderManagementPort().or(anyMgmtPort());
        var request = HttpRequest.newBuilder()
                                 .uri(URI.create("http://localhost:" + leaderPort + "/api/v1/health"))
                                 .GET()
                                 .timeout(Duration.ofSeconds(5))
                                 .build();

        return http.sendString(request)
                   .await()
                   .map(r -> r.statusCode() == 200 && healthHasFullMembership(r.body(),
                                                                              expected))
                   .or(false);
    }

    private static boolean healthHasFullMembership(String body, int expected) {
        if (!body.contains("\"quorum\":true")) {
            return false;
        }

        var matcher = NODE_COUNT_FIELD.matcher(body);

        return matcher.find() && Integer.parseInt(matcher.group(1)) >= expected;
    }

    // --- HTTP ---------------------------------------------------------------
    private String postBlueprintWithRetry(int port, String body) {
        var lastResponse = ERROR_FALLBACK;

        for (int attempt = 1; attempt <= 3; attempt++) {
            lastResponse = httpPostToml(port, "/api/v1/blueprints", body);
            if (!lastResponse.contains("\"error\"")) {
                return lastResponse;
            }

            if (attempt < 3) {
                LockSupport.parkNanos(Duration.ofSeconds(2).toNanos());
            }
        }

        return lastResponse;
    }

    private String httpPostToml(int port, String path, String body) {
        var request = HttpRequest.newBuilder()
                                 .uri(URI.create("http://localhost:" + port + path))
                                 .header("Content-Type", "application/toml")
                                 .POST(HttpRequest.BodyPublishers.ofString(body))
                                 .timeout(Duration.ofSeconds(10))
                                 .build();

        return http.sendString(request)
                   .await()
                   .map(HttpResult::body)
                   .or(ERROR_FALLBACK);
    }

    private String httpPost(int port, String path, String body) {
        var request = HttpRequest.newBuilder()
                                 .uri(URI.create("http://localhost:" + port + path))
                                 .header("Content-Type", "application/json")
                                 .POST(HttpRequest.BodyPublishers.ofString(body))
                                 .timeout(Duration.ofSeconds(15))
                                 .build();

        return http.sendString(request)
                   .await()
                   .map(HttpResult::body)
                   .or(ERROR_FALLBACK);
    }

    private String httpDelete(int port, String path) {
        var request = HttpRequest.newBuilder()
                                 .uri(URI.create("http://localhost:" + port + path))
                                 .DELETE()
                                 .timeout(Duration.ofSeconds(10))
                                 .build();

        return http.sendString(request)
                   .await()
                   .map(HttpResult::body)
                   .or(ERROR_FALLBACK);
    }
}
