// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.forge;

import java.net.URI;
import java.net.http.HttpRequest;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.stream.Collectors;

import org.pragmatica.aether.artifact.Artifact;
import org.pragmatica.aether.deployment.cluster.fsm2.ClusterModel;
import org.pragmatica.aether.deployment.cluster.fsm2.ClusterState;
import org.pragmatica.aether.deployment.cluster.fsm2.Timing;
import org.pragmatica.aether.ember.EmberCluster;
import org.pragmatica.aether.node.AetherNode;
import org.pragmatica.aether.node.deployment.Fsm2System;
import org.pragmatica.aether.slice.blueprint.BlueprintId;
import org.pragmatica.aether.slice.kvstore.AetherKey;
import org.pragmatica.aether.slice.kvstore.AetherValue.DeploymentOutcomeStatus;
import org.pragmatica.aether.slice.kvstore.AetherValue.DeploymentEngine;
import org.pragmatica.aether.slice.kvstore.AetherValue.SliceDesiredValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.SliceGoal;
import org.pragmatica.aether.slice.kvstore.AetherValue.SliceObservedState;
import org.pragmatica.aether.slice.kvstore.AetherValue.SliceObservedValue;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.http.HttpOperations;
import org.pragmatica.http.HttpResult;
import org.pragmatica.lang.Option;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;

import static org.pragmatica.aether.ember.EmberCluster.emberCluster;
import static org.pragmatica.http.JdkHttpOperations.jdkHttpOperations;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;


/// E-01 (phase-3 design 9.3): deploy one slice with three instances on three cores under FSM2, and read the result **from the KV**, not from a
/// status route: the blueprint's outcome is SUCCEEDED and stays so, the apply record has been completed, the leader holds three ACTIVE goals, and
/// each core holds one current ACTIVE row of its own.
///
/// **Leader rounds are applies** (P3-G ruling Q1): spec 7 counts a round as one `apply(List)`, so the leader is read from
/// `applies_total{fsm=cluster}`, one per apply the interpreter sent (O4 proxy: the design's O4 counts committed batches, and one apply stands for
/// one only while NT-90 stays unverified). Its transactions (`submissions_total{fsm=cluster,outcome=submitted}`) are read beside it. **Node rounds
/// are counted at submission** (`submissions_total{fsm=node,outcome=submitted}`, one per write, and each write is one apply), never at settlement:
/// a clean deploy's row echo clears a node's write before its settlement is stepped, so an `accepted` count omits most node rounds by construction
/// (v-2204 F1). The leader's budget is 7.1 as restated by P3-G (ruling Q2, Q3): **4 applies plus drain splits**. The floor of 4 is causal (target,
/// LOAD, ACTIVATE, SUCCEEDED each derive from the previous stage's committed rows); a split is a goal stage whose rows land in more than one
/// drain. Splits are timing-dependent: they are measured (O4, P3-H), not bounded. The transactions are exactly `2 + 2·S·I`. Measured at the flip:
/// 4 applies in 4 of 11 runs, 5 in 7 (a later run read 7); 8 transactions in every run. The nodes' measured count meets 7.1 (4 per instance), so 7.1 is their enabled bound.
/// The leader's committed quorum heartbeat (kind `MEMBERSHIP`, one `HeartbeatTick` per `heartbeatInterval`) runs on its own clock, so the
/// transaction budget excludes it and `leaderHeartbeat_atMostOnePerPeriod` bounds it separately (#4319).
/// The design's O4 instrument (distinct notification revisions over the union key families, 9.5 criterion 4) is a phase-4 entry criterion and is not
/// built here.
///
/// One run per invocation: the evidence is the first N runs at a SHA, all reported.
@Tag("Heavy")
@Execution(ExecutionMode.SAME_THREAD)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class Fsm2DeployE01Test {
    private static final int BASE_PORT = 28000;
    private static final int BASE_MGMT_PORT = 28100;
    private static final int BASE_APP_HTTP_PORT = 28200;
    private static final int NODES = 3;
    private static final Duration WAIT_TIMEOUT = Duration.ofSeconds(240);
    private static final Duration DEPLOY_TIMEOUT = Duration.ofSeconds(90);
    private static final String BLUEPRINT_ID = "forge.test:e01-deploy:1.0.0";
    private static final int SLICES = 1;
    /// Design 7.1 as restated by P3-G: the leader's clean deploy takes 4 applies plus drain splits, each node 4 rounds per instance.
    private static final double SPEC_LEADER_FLOOR = 4;
    /// Design 7.1's own count: one TARGETS, one GOALS per instance twice over, one SUCCEEDED.
    private static final double SPEC_CORE_TRANSACTIONS = 2 + 2 * SLICES * NODES;
    /// 7.1 amended for #3389/#3836: each blueprint whose slices declare routes adds the declared-route pair, one ROUTES transaction that
    /// DECLAREs the rows and one that PUBLISHes them once a node reports them, two however many routes are declared. The echo slice declares
    /// routes (`routes.toml`: health, echo), so this blueprint carries them. A third ROUTES transaction on a clean deploy is a regression.
    private static final int BLUEPRINTS_WITH_DECLARED_ROUTES = 1;
    private static final double SPEC_ROUTE_TRANSACTIONS = 2 * BLUEPRINTS_WITH_DECLARED_ROUTES;
    private static final double SPEC_LEADER_TRANSACTIONS = SPEC_CORE_TRANSACTIONS + SPEC_ROUTE_TRANSACTIONS;
    private static final double SPEC_NODE_ROUNDS = NODES * 4;
    /// The submission kinds design 7.1 counts for a clean deploy (ClusterModel.SubmitKind names), and ROUTES as amended (#3836).
    private static final Set<String> CORE_KINDS = Set.of("TARGETS", "GOALS", "SUCCEEDED");
    private static final Set<String> SPEC_KINDS = Set.of("TARGETS", "GOALS", "SUCCEEDED", "ROUTES");
    private static final String HEARTBEAT_KIND = ClusterModel.SubmitKind.MEMBERSHIP.name();
    /// The period of the leader's HEARTBEAT timer; `[timeouts.deployment]` does not override it.
    private static final long HEARTBEAT_PERIOD_MS = Timing.DEFAULT.heartbeatInterval();
    private static final String EXPECTED_WARNS = "/fsm2/expected-warns-e01.txt";

    private final HttpOperations http = jdkHttpOperations();
    private EmberCluster cluster;
    private Fsm2Sensors sensors;
    private Fsm2TxLedger ledger;

    @BeforeAll
    void setUp() {
        sensors = Fsm2Sensors.capture();
        cluster = emberCluster(NODES, BASE_PORT, BASE_MGMT_PORT, BASE_APP_HTTP_PORT, "e01");
        cluster.withDeploymentEngine(DeploymentEngine.FSM2);
        LifecycleAwait.settled("cluster start in setUp()", cluster, cluster.start());
        ledger = Fsm2TxLedger.start(cluster::allNodes);
        await().atMost(WAIT_TIMEOUT)
             .pollInterval(Duration.ofMillis(500))
             .until(() -> cluster.currentLeader()
                                 .isPresent());
        await().atMost(WAIT_TIMEOUT).pollInterval(Duration.ofMillis(500)).until(this::allNodesHealthy);
        ledger.mark("cluster up, leader present, nodes healthy");
    }

    @AfterAll
    void tearDown() {
        sensors.close();
        if (cluster != null) {
            LifecycleAwait.bestEffort("cluster stop in tearDown()", cluster, cluster.stop());
        }

        if (ledger != null) {
            ledger.close();
        }
    }

    @Test
    void deployOneSliceByThree_succeedsOnce_threeGoals_threeCurrentActiveRows() {
        var artifact = Artifact.artifact(TestArtifacts.ECHO_SLICE).unwrap();
        var id = BlueprintId.blueprintId(BLUEPRINT_ID).unwrap();
        var version = deployOnce(artifact, id);
        var kv = leader().kvStore();

        assertThat(kv.get(AetherKey.DeploymentApplyKey.deploymentApplyKey(id)).isEmpty()).as("SUCCEEDED completes the apply record (R-4.1.5)")
                  .isTrue();
        assertThat(activeGoals(artifact)).as("goals ACTIVE x 3").isEqualTo(NODES);
        assertThat(activeRows(artifact)).as("3 ACTIVE rows").isEqualTo(NODES);
        cluster.allNodes()
               .forEach(node -> assertThat(currentRow(node, artifact)).as("a current row of " + node.self().id())
                                          .isTrue());
        var leaderApplies = leaderApplies();
        var leaderTransactions = deployTransactions();
        var nodeRounds = submitted("node");

        System.out.printf("E01 outcomeVersion=%d leaderApplies=%.0f (spec %.0f + drain splits, measured) leaderTransactions=%.0f (spec %.0f) nodeRounds=%.0f (spec %.0f)%n",
                          version,
                          leaderApplies,
                          SPEC_LEADER_FLOOR,
                          leaderTransactions,
                          SPEC_LEADER_TRANSACTIONS,
                          nodeRounds,
                          SPEC_NODE_ROUNDS);
        assertThat(nodeRounds).as("design 7.1: 4 rounds per instance, counted at submission")
                  .isLessThanOrEqualTo(SPEC_NODE_ROUNDS);
        assertThat(sensorViolations()).as("E-01 against fsm2/expected-warns-e01.txt and the O6 metrics (no fault: silent)")
                  .isEmpty();
    }

    /// 7.1 as restated by P3-G and amended for the declared-route pair (#3836): exactly `2 + 2·S·I + 2` transactions (a duplicate target batch makes it one more), and
    /// at least the 4 causal applies. Drain splits are timing-dependent and measured (O4, P3-H), not bounded here. Enabled at P3-G on 11 of 11 runs.
    @Test
    void leaderRounds_withinTheSpecBudget() {
        deployOnce(Artifact.artifact(TestArtifacts.ECHO_SLICE).unwrap(),
                   BlueprintId.blueprintId(BLUEPRINT_ID).unwrap());
        assertThat(deployTransactions()).as("design 7.1 (+2 declared routes, #3836): leader, clean deploy, 2 + 2*S*I + 2 transactions besides the heartbeat, by kind: " + submittedByKind() + ledger.render())
                  .isEqualTo(SPEC_LEADER_TRANSACTIONS);
        // Heartbeat applies are counted here too (#4319), and one apply may carry a heartbeat beside deploy transactions, so subtracting them
        // would not give the deploy's applies: this floor alone no longer proves the four causal stages.
        assertThat(leaderApplies()).as("design 7.1: leader, clean deploy, at least the 4 causal stages" + ledger.render())
                  .isGreaterThanOrEqualTo(SPEC_LEADER_FLOOR);
    }

    /// #3870 control: the three kinds 7.1 counts (one TARGETS, one GOALS per instance twice over, one SUCCEEDED) still total `2 + 2*S*I`.
    /// Green at 7b1b881082 and at 9b25af3f33: the red of [#leaderRounds_withinTheSpecBudget] is not a change in the counted kinds.
    @Test
    void leaderTransactions_ofTheCoreKinds_areTheCoreBudget() {
        deployOnce(Artifact.artifact(TestArtifacts.ECHO_SLICE).unwrap(),
                   BlueprintId.blueprintId(BLUEPRINT_ID).unwrap());
        var byKind = submittedByKind();
        var counted = CORE_KINDS.stream().mapToDouble(kind -> byKind.getOrDefault(kind, 0.0)).sum();

        assertThat(counted).as("design 7.1: TARGETS + GOALS + SUCCEEDED transactions of a clean deploy, by kind: " + byKind + ledger.render())
                  .isEqualTo(SPEC_CORE_TRANSACTIONS);
    }

    /// #3870 ruling 1, the declared-route pair: a clean deploy of a blueprint whose slices declare routes submits exactly two ROUTES
    /// transactions, DECLARE and PUBLISH (#3836, def6eef995). Red on a third (a re-declare or a repeated publish on a clean deploy), and on
    /// none (the routes were never declared).
    @Test
    void leaderTransactions_ofDeclaredRoutes_areTheDeclarePublishPair() {
        deployOnce(Artifact.artifact(TestArtifacts.ECHO_SLICE).unwrap(),
                   BlueprintId.blueprintId(BLUEPRINT_ID).unwrap());
        var byKind = submittedByKind();

        assertThat(byKind.getOrDefault("ROUTES", 0.0)).as("ROUTES transactions of a clean deploy, by kind: " + byKind + ledger.render())
                  .isEqualTo(SPEC_ROUTE_TRANSACTIONS);
    }

    /// #3870: a clean deploy's leader submits no transaction of a kind outside the amended 7.1 budget. WARNINGS in particular: a clean
    /// deploy after readiness (gated on a seam sample delivered to the leader's cluster FSM giving a non-empty placement audience,
    /// [#awaitLeaderAudience]) raises no operator warning. A deploy before readiness raises the true `placement-audience-empty` and its
    /// `placement-audience-available` close (#4053, ruling C-E01-AUD: correct behaviour, not a defect), pinned by
    /// `EarlyDeployAudienceWarningTest` in aether/node.
    @Test
    void leaderTransactions_noKindOutsideTheSpec() {
        deployOnce(Artifact.artifact(TestArtifacts.ECHO_SLICE).unwrap(),
                   BlueprintId.blueprintId(BLUEPRINT_ID).unwrap());
        var outside = new TreeMap<>(submittedByKind());

        outside.keySet().removeAll(SPEC_KINDS);
        outside.remove(HEARTBEAT_KIND);
        assertThat(outside).as("design 7.1: leader transactions of a kind outside TARGETS/GOALS/SUCCEEDED/ROUTES, clean deploy; warning keys raised or closed: " + ledger.warningKeys() + ledger.render())
                  .isEmpty();
    }

    /// #4319: from "deploy sent" to the end of the stable window the leader submits at most one heartbeat per period, +1 for the window's
    /// edge: red on a storm and on a second membership writer. The counter is cumulative since boot, so the window starts at a baseline that
    /// already holds the boot-time `MEMBERSHIP` commits (genesis, #4272). At least one, over at least two periods: a dead counter is red.
    @Test
    void leaderHeartbeat_atMostOnePerPeriod() {
        deployOnce(Artifact.artifact(TestArtifacts.ECHO_SLICE).unwrap(),
                   BlueprintId.blueprintId(BLUEPRINT_ID).unwrap());
        var periods = heartbeatWindowMs / HEARTBEAT_PERIOD_MS;
        var allowed = periods + 1.0;

        System.out.printf("E01 heartbeat: MEMBERSHIP=%.0f windowMs=%d periodMs=%d allowed=%.0f%n",
                          heartbeatsInWindow,
                          heartbeatWindowMs,
                          HEARTBEAT_PERIOD_MS,
                          allowed);
        assertThat(periods).as("heartbeat window, in periods").isGreaterThanOrEqualTo(2);
        assertThat(heartbeatsInWindow).as("MEMBERSHIP transactions in a " + heartbeatWindowMs
                                         + " ms window, at most one per " + HEARTBEAT_PERIOD_MS
                                         + " ms + 1" + ledger.render())
                  .isBetween(1.0, allowed);
    }

    /// The leader's transactions design 7.1 budgets: every submitted one but the heartbeat.
    private double deployTransactions() {
        var byKind = submittedByKind();

        byKind.remove(HEARTBEAT_KIND);

        return byKind.values()
                     .stream()
                     .mapToDouble(Double::doubleValue)
                     .sum();
    }

    private double heartbeats() {
        return submittedByKind().getOrDefault(HEARTBEAT_KIND, 0.0);
    }

    /// The leader's `submissions_total{fsm=cluster,outcome=submitted}` by its `kind` tag, summed over the nodes.
    private Map<String, Double> submittedByKind() {
        var byKind = new TreeMap<String, Double>();

        cluster.allNodes()
               .forEach(node -> node.deploymentWiring()
                                    .meters()
                                    .find("aether_deployment_fsm_submissions_total")
                                    .tags("fsm", "cluster", "outcome", "submitted")
                                    .counters()
                                    .forEach(counter -> byKind.merge(counter.getId().getTag("kind"),
                                                                     counter.count(),
                                                                     Double::sum)));

        return byKind;
    }

    private long deployedVersion = -1;
    private double heartbeatsInWindow;
    private long heartbeatWindowMs;

    /// Deploys once per class and waits for the stable SUCCEEDED; returns the outcome version.
    private long deployOnce(Artifact artifact, BlueprintId id) {
        if (deployedVersion < 0) {
            awaitLeaderAudience();
            ledger.mark("deploy sent");
            // The clock starts before the baseline read and stops after the last read, so the window is never shorter than the counted span.
            var windowStartNanos = System.nanoTime();
            var heartbeatBaseline = heartbeats();

            deployBlueprint();
            await().atMost(DEPLOY_TIMEOUT).pollInterval(Duration.ofMillis(250)).until(() -> succeeded(id));
            ledger.mark("SUCCEEDED seen");
            await().atMost(DEPLOY_TIMEOUT)
                 .pollInterval(Duration.ofMillis(250))
                 .until(() -> activeRows(artifact) == NODES);
            var version = outcomeVersion(id);

            await().during(Duration.ofSeconds(8))
                 .atMost(Duration.ofSeconds(12))
                 .until(() -> succeeded(id) && outcomeVersion(id) == version);
            ledger.mark("stable window over (8 s of SUCCEEDED at outcomeVersion " + version + ")");
            heartbeatsInWindow = heartbeats() - heartbeatBaseline;
            heartbeatWindowMs = Duration.ofNanos(System.nanoTime() - windowStartNanos).toMillis();
            deployedVersion = version;
        }

        return deployedVersion;
    }

    /// Design 9.5 O6: every WARN of the deployment FSM loggers is on the checked-in list, each entry's occurrences are in its range (summed over the
    /// nodes), and no submission is lost or settled unknown and no input is discarded as closed while the cluster runs.
    private List<String> sensorViolations() {
        var violations = new ArrayList<String>();
        var expectations = Fsm2Sensors.expectations(EXPECTED_WARNS);
        var warnLines = sensors.warnLines();

        warnLines.forEach(line -> System.out.println("E01 warn: " + line));
        warnLines.stream()
                 .filter(line -> expectations.stream()
                                             .filter(e -> e.kind()
                                                           .equals("warn"))
                                             .noneMatch(e -> e.matches(line)))
                 .forEach(line -> violations.add("WARN not on the expected list: " + line));
        for (var entry : expectations) {
            var count = switch (entry.kind()) {
                case "warn" -> warnLines.stream().filter(entry::matches).count();
                case "line" -> cluster.allNodes().stream().mapToLong(node -> sensors.sensorLines(node.self().id(),
                                                                                                 entry.name())
                                                                                    .size()).sum();
                default -> (long) cluster.allNodes().stream().mapToDouble(node -> Fsm2Sensors.armCount(node,
                                                                                                       entry.name())).sum();
            };

            if (!entry.admits(count)) {
                violations.add("%s %s: %d, expected %d..%d".formatted(entry.kind(),
                                                                      entry.name(),
                                                                      count,
                                                                      entry.min(),
                                                                      entry.max()));
            }
        }

        for (var arm : List.of("lost", "settled_unknown")) {
            var count = cluster.allNodes().stream().mapToDouble(node -> Fsm2Sensors.armCount(node, arm)).sum();

            if (count != 0.0) {
                violations.add("submissions_total{outcome=%s}: %.0f, expected 0".formatted(arm, count));
            }
        }

        var closed = cluster.allNodes().stream().mapToDouble(this::closedInputs).sum();

        if (closed != 0.0) {
            violations.add("inputs_total{result=closed}: %.0f, expected 0 outside stop".formatted(closed));
        }

        return violations;
    }

    private double closedInputs(AetherNode node) {
        return node.deploymentWiring()
                   .meters()
                   .find("aether_deployment_fsm_inputs_total")
                   .tags("result", "closed")
                   .counters()
                   .stream()
                   .mapToDouble(counter -> counter.count())
                   .sum();
    }

    private boolean succeeded(BlueprintId id) {
        return leader().blueprintService()
                     .outcome(id)
                     .map(outcome -> outcome.status() == DeploymentOutcomeStatus.SUCCEEDED)
                     .or(false);
    }

    private long outcomeVersion(BlueprintId id) {
        return leader().blueprintService()
                     .outcome(id)
                     .map(outcome -> outcome.outcomeVersion())
                     .or(-1L);
    }

    private long activeRows(Artifact artifact) {
        return cluster.allNodes()
                      .stream()
                      .filter(node -> row(node, artifact).map(row -> row.state() == SliceObservedState.ACTIVE)
                                         .or(false))
                      .count();
    }

    private long activeGoals(Artifact artifact) {
        return cluster.allNodes()
                      .stream()
                      .filter(node -> leader().kvStore()
                                            .getTyped(AetherKey.SliceDesiredKey.sliceDesiredKey(node.self(),
                                                                                                artifact),
                                                      SliceDesiredValue.class)
                                            .map(goal -> goal.goal() == SliceGoal.ACTIVE)
                                            .or(false))
                      .count();
    }

    private Option<SliceObservedValue> row(AetherNode node, Artifact artifact) {
        return leader().kvStore()
                     .getTyped(AetherKey.SliceObservedKey.sliceObservedKey(node.self(),
                                                                           artifact),
                               SliceObservedValue.class);
    }

    /// A row is current when it names a known process: the boot token of the node's own process is non-zero (C8).
    private boolean currentRow(AetherNode node, Artifact artifact) {
        return row(node, artifact).map(row -> row.incarnation()
                                                 .bootToken() != 0L)
                  .or(false);
    }

    private double submitted(String fsm) {
        return cluster.allNodes()
                      .stream()
                      .mapToDouble(node -> Fsm2Sensors.armCount(node, fsm, "submitted"))
                      .sum();
    }

    /// The leader's `apply(List)` calls, summed over the nodes (only the leader's cluster FSM submits).
    private double leaderApplies() {
        return cluster.allNodes()
                      .stream()
                      .mapToDouble(node -> node.deploymentWiring()
                                               .meters()
                                               .find("aether_deployment_fsm_applies_total")
                                               .tags("fsm", "cluster")
                                               .counters()
                                               .stream()
                                               .mapToDouble(counter -> counter.count())
                                               .sum())
                      .sum();
    }

    private AetherNode leader() {
        return cluster.currentLeader()
                      .flatMap(cluster::getNode)
                      .or(() -> cluster.allNodes()
                                       .getFirst());
    }

    /// #4053, ruling C-E01-AUD: the deploy waits until a seam sample DELIVERED to the current leader's cluster FSM has a non-empty placement
    /// audience ([#leaderAudience]). The gate reads the source the deploy's placement pass reads, the leader model's `seams`, which SeamPoller
    /// replaces only by delivering a sample (SeamPoller.java:150-155), so no sampling interval (`INTERVAL_MS`, SeamPoller.java:45) separates
    /// what the gate saw from what the pass reads, and the self term is the node's reported READY as `readyView` builds it, not `isReady()`
    /// (a Rabia-active leader is `isReady()` before DHT admission sets its READY latch). Quorum ([#allNodesHealthy]) implies none of this: a
    /// deploy whose pass meets an empty audience raises the true `placement-audience-empty` warning. The leader's `isReady()` and its delivered
    /// audience at the first poll, and the audience when the gate holds, are marked on the ledger and printed as `E01 gate:` lines.
    private void awaitLeaderAudience() {
        gateMark("first poll: leader " + leader().self().id()
                + " isReady()=" + leader().isReady()
                + ", delivered audience " + leaderAudience());
        var audience = await().atMost(WAIT_TIMEOUT)
                            .pollInterval(Duration.ofMillis(100))
                            .until(this::leaderAudience,
                                   cores -> !cores.isEmpty());

        gateMark("held: leader " + leader().self().id() + " delivered audience " + audience);
    }

    private void gateMark(String observation) {
        ledger.mark("gate " + observation);
        System.out.println("E01 gate: " + observation);
    }

    /// The placement audience of the current leader's cluster FSM, from the seams last delivered to it: empty while its cluster FSM is not
    /// active or no Fsm2 system is wired.
    private Set<NodeId> leaderAudience() {
        return leader().deploymentWiring()
                     .system()
                     .map(Fsm2DeployE01Test::audience)
                     .or(Set.of());
    }

    private static Set<NodeId> audience(Fsm2System system) {
        return system.clusterInterpreter()
                     .state() instanceof ClusterState.Active active
               ? placementAudience(active.model())
               : Set.of();
    }

    /// `Placement.cores` (Placement.java:334-343) over the counted cores: counted, in the delivered readiness view, not draining, and counting
    /// (for a counted core `Rows.counts` is "not departed, not departing", Rows.java:205-212). The worker branch of `Rows.counts` is out of scope:
    /// E01 runs three cores and no workers.
    private static Set<NodeId> placementAudience(ClusterModel model) {
        var seams = model.seams();
        var ready = seams.ready().or(Set.of());

        return seams.countedCores()
                    .stream()
                    .filter(ready::contains)
                    .filter(node -> !seams.draining()
                                          .contains(node))
                    .filter(node -> !model.isDeparted(node) && !model.isDeparting(node))
                    .collect(Collectors.toCollection(TreeSet::new));
    }

    private boolean allNodesHealthy() {
        return cluster.status()
                      .nodes()
                      .stream()
                      .allMatch(node -> httpGet(node.mgmtPort(),
                                                "/api/v1/health").contains("\"quorum\":true"));
    }

    private void deployBlueprint() {
        var blueprint = """
            id = "%s"

            [[slices]]
            artifact = "%s"
            instances = %d
            """.formatted(BLUEPRINT_ID, TestArtifacts.ECHO_SLICE, NODES);
        var leaderPort = cluster.getLeaderManagementPort().or(cluster.status().nodes().getFirst().mgmtPort());
        var response = send(HttpRequest.newBuilder()
                                       .uri(URI.create("http://localhost:" + leaderPort + "/api/v1/blueprints"))
                                       .header("Content-Type", "application/toml")
                                       .POST(HttpRequest.BodyPublishers.ofString(blueprint))
                                       .timeout(Duration.ofSeconds(10))
                                       .build());

        assertThat(response).describedAs("SETUP: blueprint deployment")
                  .doesNotContain("\"error\"")
                  .contains("\"status\":\"applied\"");
    }

    private String httpGet(int port, String path) {
        return send(HttpRequest.newBuilder()
                               .uri(URI.create("http://localhost:" + port + path))
                               .GET()
                               .timeout(Duration.ofSeconds(10))
                               .build());
    }

    private String send(HttpRequest request) {
        return http.sendString(request)
                   .await()
                   .map(HttpResult::body)
                   .or("{\"error\":\"request failed\"}");
    }
}
