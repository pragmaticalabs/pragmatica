// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.ember;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;

import org.apache.logging.log4j.Level;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.pragmatica.aether.config.ApiKeyEntry;
import org.pragmatica.aether.config.BackupConfig.RestoreMode;
import org.pragmatica.aether.config.SecurityMode;
import org.pragmatica.aether.deployment.cluster.NodeReplacementPlanner;
import org.pragmatica.aether.node.BootstrapAdminKeyLeg;
import org.pragmatica.aether.node.backup.RestoreGate;
import org.pragmatica.aether.slice.kvstore.AetherKey.ApiKeyKey;
import org.pragmatica.aether.slice.kvstore.AetherValue.ApiKeyValue;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.io.TimeSpan;
import org.pragmatica.net.tcp.security.ClusterSecretDerivation;
import org.pragmatica.testlogging.LogCapture;

import static org.assertj.core.api.Assertions.assertThat;
import static org.pragmatica.aether.ember.EmberCluster.emberCluster;
import static org.pragmatica.testing.PollUntil.pollUntil;

/// The way back into a cluster that holds no valid stored ADMIN key: a key with role ADMIN in the configuration file of
/// every node, put there by replacing node after node or by restarting the whole cluster. A stored key that was revoked
/// stays revoked throughout, whoever becomes leader.
///
/// Real three-node clusters with management security on, driven through the live management API.
@PortBudget
class EmberConfigAdminKeyRecoveryTest {
    private static final int CLUSTER_SIZE = 3;
    private static final int SLOTS = 2 * CLUSTER_SIZE + 4;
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
    private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(10);
    private static final long AWAIT_BUDGET_MS = 120_000L;
    private static final long REPLACEMENT_BUDGET_MS = 300_000L;
    private static final Duration POLL_INTERVAL = Duration.ofMillis(250);

    private static final String CLUSTER_SECRET = "ember-config-admin-key-recovery-secret";
    private static final String STORED_KEY = ClusterSecretDerivation.bootstrapAdminKey(CLUSTER_SECRET).unwrap();
    private static final String CONFIG_ADMIN_KEY = "ember-config-admin-key";
    private static final String OPERATOR_KEY = "ember-stored-operator-key";
    private static final String NEW_ADMIN_KEY = "ember-new-admin-key";
    private static final String CONFIG_VIEWER_KEY = "ember-config-viewer-key";
    private static final Map<String, ApiKeyEntry> CONFIG_KEYS =
        Map.of(CONFIG_ADMIN_KEY, ApiKeyEntry.apiKeyEntry("way-back-admin", Set.of("service"), "ADMIN"),
               CONFIG_VIEWER_KEY, ApiKeyEntry.apiKeyEntry("way-back-viewer", Set.of("service"), "VIEWER"));
    private static final String KEYS_PATH = "/api/v1/cluster/keys";
    private static final String REPLACE_PATH = "/api/v1/nodes/replace/";
    private static final String BACKUP_LINE_SUFFIX = " api-key/" + BootstrapAdminKeyLeg.KEY_ID;

    @TempDir
    Path temp;

    /// The default budgets with one change: the replacement's canary wait is 3 s instead of 30 s, as in the other classes that
    /// complete replacements. This class is about the keys, not about how long a replacement is watched.
    private static final String TIMINGS_PROPERTY = NodeReplacementPlanner.Timings.OVERRIDE_PROPERTY;
    private static final String SHORT_CANARY_TIMINGS = "120000,600000,180000,120000,3000,600000,300000";

    private EmberCluster cluster;
    private LogCapture capture;
    private String priorTimings;

    private record Response(int status, String body) {}

    @BeforeEach
    void setUp() {
        priorTimings = System.getProperty(TIMINGS_PROPERTY);
        System.setProperty(TIMINGS_PROPERTY, SHORT_CANARY_TIMINGS);
        capture = LogCapture.capture(BootstrapAdminKeyLeg.class.getName(), Level.WARN, false);
        git("init", "--quiet", "--bare", remote().toString());
    }

    @AfterEach
    void tearDown() {
        if (priorTimings == null) {
            System.clearProperty(TIMINGS_PROPERTY);
        } else {
            System.setProperty(TIMINGS_PROPERTY, priorTimings);
        }
        capture.close();
        if (cluster != null) {
            stopCluster();
        }
    }

    /// Node after node is replaced by one whose configuration file declares the key, the leader last. Until the last one is in
    /// place the key is refused wherever a node without the entry owns the request, and that node's log says so; afterwards the
    /// key authorizes through every node and creates a new ADMIN key. Replacing a node takes role OPERATOR, so this way needs a
    /// stored key of that role; without one the whole cluster restarts, as in the test below.
    @Test
    @Timeout(1200)
    void configFileAdminKey_afterARollingReplacementOfEveryNode_authorizesThroughEveryNode() {
        startCluster("cwba", Map.of());
        createStoredKey(leaderId(), STORED_KEY, "stored-operator", OPERATOR_KEY, "OPERATOR");
        revokeStoredKey();
        cluster.withAppHttpSecurity(SecurityMode.API_KEY, CONFIG_KEYS);

        var originals = nodeIds();

        replace(nonLeaderOf(originals));
        assertRefusalNamesTheRequest(nodeIds().stream().filter(nodeId -> !originals.contains(nodeId)).findFirst().orElseThrow());
        replace(nonLeaderOf(remaining(originals)));
        replace(remaining(originals).getFirst());

        assertThat(remaining(originals)).as("every original node is gone").isEmpty();
        assertThat(nodeIds()).as("the cluster is back at its size").hasSize(CLUSTER_SIZE);
        awaitTrue("the bootstrap leg of a new leader names the way back", () -> wayBackWarnings() > 0);
        assertThat(storedKey().filter(ApiKeyValue::isRevoked).isPresent()).as("the revoked record stays revoked").isTrue();
        nodeIds().forEach(nodeId -> assertAdminRouteAuthorized(nodeId, "on-" + nodeId));
        assertANewAdminKeyAuthenticatesEverywhere();
        nodeIds().forEach(this::assertStoredKeyRefused);
    }

    /// The whole cluster restarts and restores its backup, which holds the revoked record.
    @Test
    @Timeout(600)
    void revokedStoredKey_afterAFullRestart_staysRevoked_andTheConfigFileAdminKeyAuthorizes() {
        startCluster("cwbb", Map.of());
        awaitTrue("the stored key reaches the backup", () -> backupLine().isPresent());

        var activeLine = backupLine();

        revokeStoredKey();
        awaitTrue("the revocation reaches the backup", () -> backupLine().isPresent() && !backupLine().equals(activeLine));
        stopCluster();
        startCluster("cwbc", CONFIG_KEYS);
        awaitTrue("every node holds the restore decision",
                  () -> cluster.allNodes().stream().allMatch(node -> RestoreGate.isOpen(node.kvStore())));

        nodeIds().forEach(nodeId -> assertAdminRouteAuthorized(nodeId, "on-" + nodeId));

        awaitTrue("the bootstrap leg has decided", () -> storedKey().filter(ApiKeyValue::isActive).isPresent() || wayBackWarnings() > 0);
        assertThat(storedKey().filter(ApiKeyValue::isRevoked).isPresent()).as("the revoked record stays revoked").isTrue();
        assertThat(wayBackWarnings()).as("the way back is named once").isEqualTo(1L);
        nodeIds().forEach(this::assertStoredKeyRefused);
    }

    /// Replaces one node under a new id, as an operator does; at no moment are fewer nodes in place than the cluster's size.
    private void replace(String original) {
        var victim = NodeId.nodeId(original).unwrap();
        var fewest = new AtomicInteger(Integer.MAX_VALUE);

        awaitTrue("the replacement of " + original + " begins",
                  () -> send(leaderId(), "POST", REPLACE_PATH + original, OPERATOR_KEY, "{}").status() == 200);
        awaitTrue("the replacement of " + original + " is done",
                  REPLACEMENT_BUDGET_MS,
                  () -> {
                      fewest.accumulateAndGet(nodeIds().size(), Math::min);

                      return ReplacementSignal.settledOnLeader(cluster.allNodes(), victim) && !nodeIds().contains(original);
                  });
        assertThat(fewest.get()).as("nodes in place while %s was replaced", original).isGreaterThanOrEqualTo(CLUSTER_SIZE);
    }

    /// The refusing node's line, its audit line and the entry node's audit line name the same request; the last names the key id.
    private void assertRefusalNamesTheRequest(String entry) {
        try (var refusals = LogCapture.capture("org.pragmatica.aether.api.ForwardedKeyRefusals", Level.WARN, false);
             var audit = LogCapture.capture("org.pragmatica.aether.audit", Level.DEBUG, false)) {
            awaitTrue("the owner without the entry refuses the key",
                      () -> send(entry, "POST", KEYS_PATH, CONFIG_ADMIN_KEY, newKey("too-early", "0".repeat(64), "VIEWER")).status() == 401);
            assertThat(refusals.messages()).as("the refusing node names the sending node").hasSize(1).first().asString().contains(entry);

            var requestIds = audit.messages()
                                  .stream()
                                  .filter(line -> line.startsWith("MGMT_ACCESS ") && line.contains("way-back-admin"))
                                  .map(line -> line.replaceAll(".*requestId=(\\S+) .*", "$1"))
                                  .toList();

            assertThat(requestIds).as("the entry node's audit line names the refused request: %s", refusals.messages())
                                  .anyMatch(requestId -> refusals.messages().getFirst().contains(requestId)
                                                         && audit.messages().stream().anyMatch(line -> line.startsWith("AUTH_FAILURE requestId=" + requestId + " ")));
        }
    }

    private void assertANewAdminKeyAuthenticatesEverywhere() {
        createStoredKey(nodeIds().getFirst(), CONFIG_ADMIN_KEY, "new-admin", NEW_ADMIN_KEY, "ADMIN");
        nodeIds().forEach(nodeId -> awaitTrue("the new ADMIN key authenticates on " + nodeId,
                                              () -> send(nodeId, "GET", KEYS_PATH, NEW_ADMIN_KEY, "").status() == 200));
    }

    private void createStoredKey(String nodeId, String adminKey, String keyId, String key, String authorizationRole) {
        awaitTrue("the ADMIN key authenticates", () -> send(nodeId, "GET", KEYS_PATH, adminKey, "").status() == 200);

        var created = send(nodeId, "POST", KEYS_PATH, adminKey, newKey(keyId, BootstrapAdminKeyLeg.hashKey(key), authorizationRole));

        assertThat(created.status()).as("create %s: %s", keyId, created.body()).isEqualTo(200);
    }

    private String leaderId() {
        return cluster.currentLeader().unwrap();
    }

    private void assertStoredKeyRefused(String nodeId) {
        assertThat(send(nodeId, "GET", KEYS_PATH, STORED_KEY, "").status())
            .as("the revoked stored key is refused on %s", nodeId).isEqualTo(401);
    }

    private static String newKey(String keyId, String keyHash, String authorizationRole) {
        return """
            {"keyId":"%s","keyHash":"%s","gracePeriodMs":0,"auditAction":"CREATED","operatorHint":"test","authorizationRole":"%s"}
            """.formatted(keyId, keyHash, authorizationRole);
    }

    private void assertAdminRouteAuthorized(String nodeId, String newKeyId) {
        var body = newKey(newKeyId, "0".repeat(64), "VIEWER");

        awaitTrue("the configuration file's ADMIN key authorizes an admin route on " + nodeId,
                  () -> send(nodeId, "POST", KEYS_PATH, CONFIG_ADMIN_KEY, body).status() == 200);
        assertThat(send(nodeId, "POST", KEYS_PATH, CONFIG_VIEWER_KEY, body).status())
            .as("control: a configuration file key without role ADMIN is refused there").isEqualTo(403);
    }

    private void revokeStoredKey() {
        var leader = leaderId();

        awaitTrue("the stored key authenticates", () -> send(leader, "GET", KEYS_PATH, STORED_KEY, "").status() == 200);

        var response = send(leader,
                            "POST",
                            KEYS_PATH + "/revoke/" + BootstrapAdminKeyLeg.KEY_ID,
                            STORED_KEY,
                            "{\"immediate\":true,\"gracePeriodMs\":0,\"operatorHint\":\"test\"}");

        assertThat(response.status()).as("revoke: %s", response.body()).isEqualTo(200);
        awaitTrue("the stored key is refused", () -> send(leader, "GET", KEYS_PATH, STORED_KEY, "").status() == 401);
    }

    private long wayBackWarnings() {
        return capture.messages().stream().filter(message -> message.contains("role ADMIN")).count();
    }

    private Option<ApiKeyValue> storedKey() {
        return cluster.allNodes()
                      .getFirst()
                      .kvStore()
                      .getTyped(ApiKeyKey.apiKeyKey(BootstrapAdminKeyLeg.KEY_ID), ApiKeyValue.class);
    }

    private void startCluster(String prefix, Map<String, ApiKeyEntry> configKeys) {
        cluster = EmberTestPorts.startedCluster(PORTS, basePort -> configured(prefix, configKeys, basePort), START_BOUND);
        awaitTrue("a leader is elected", () -> cluster.currentLeader().isPresent());
    }

    private EmberCluster configured(String prefix, Map<String, ApiKeyEntry> configKeys, int basePort) {
        var attempt = emberCluster(CLUSTER_SIZE, basePort, basePort + MGMT_OFFSET, basePort + APP_HTTP_OFFSET, prefix);

        attempt.withClusterSecret(CLUSTER_SECRET.getBytes(StandardCharsets.UTF_8));
        attempt.withAppHttpSecurity(SecurityMode.API_KEY, configKeys);
        attempt.withKvBackup(temp.resolve("nodes"), remote().toString(), RestoreMode.AUTO);

        return attempt;
    }

    private void stopCluster() {
        assertThat(cluster.stop().await(STOP_BOUND).fold(Cause::message, _ -> "stopped")).isEqualTo("stopped");
        cluster = null;
    }

    private List<String> nodeIds() {
        return cluster.status().nodes().stream().map(EmberCluster.NodeStatus::id).toList();
    }

    private List<String> remaining(List<String> originals) {
        return nodeIds().stream().filter(originals::contains).toList();
    }

    private String nonLeaderOf(List<String> candidates) {
        var leader = leaderId();

        return candidates.stream().filter(nodeId -> !nodeId.equals(leader)).findFirst().orElseThrow();
    }

    private int mgmtPort(String nodeId) {
        return cluster.status()
                      .nodes()
                      .stream()
                      .filter(node -> node.id().equals(nodeId))
                      .findFirst()
                      .orElseThrow()
                      .mgmtPort();
    }

    @SuppressWarnings("JBCT-EX-01")
    private Response send(String nodeId, String method, String path, String apiKey, String body) {
        var request = HttpRequest.newBuilder()
                                 .uri(URI.create("http://127.0.0.1:" + mgmtPort(nodeId) + path))
                                 .timeout(REQUEST_TIMEOUT)
                                 .header("X-API-Key", apiKey)
                                 .header("Content-Type", "application/json")
                                 .method(method, HttpRequest.BodyPublishers.ofString(body))
                                 .build();

        try (var client = HttpClient.newBuilder().connectTimeout(REQUEST_TIMEOUT).build()) {
            var response = client.send(request, HttpResponse.BodyHandlers.ofString());

            return new Response(response.statusCode(), response.body());
        } catch (Exception e) {
            // -1 equals no expected status, so a transport failure can fake neither an acceptance nor a refusal.
            return new Response(-1, e.toString());
        }
    }

    private Path remote() {
        return temp.resolve("remote.git");
    }

    private Option<String> backupLine() {
        return Option.from(git("-C", remote().toString(), "log", "--all", "--format=%H").isBlank()
                           ? Optional.empty()
                           : git("-C", remote().toString(), "show", "kv-backup:kv-backup.txt").lines()
                                                                                             .filter(line -> line.endsWith(BACKUP_LINE_SUFFIX))
                                                                                             .findFirst());
    }

    private static void awaitTrue(String what, BooleanSupplier condition) {
        awaitTrue(what, AWAIT_BUDGET_MS, condition);
    }

    private static void awaitTrue(String what, long budgetMs, BooleanSupplier condition) {
        var report = pollUntil(condition::getAsBoolean, met -> met, Duration.ofMillis(budgetMs), POLL_INTERVAL);

        assertThat(report.met()).as("%s: %s", what, report).isTrue();
    }

    private static String git(String... args) {
        var command = new ArrayList<>(List.of("git"));

        command.addAll(List.of(args));
        try {
            var process = new ProcessBuilder(command).redirectErrorStream(true).start();
            var output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);

            assertThat(process.waitFor()).as("%s: %s", command, output).isZero();

            return output;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();

            throw new AssertionError(e);
        }
    }
}
