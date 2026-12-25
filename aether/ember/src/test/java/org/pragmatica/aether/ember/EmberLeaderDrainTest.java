// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.ember;

import java.lang.reflect.Modifier;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.function.BooleanSupplier;

import org.pragmatica.aether.deployment.membership.ntt.DrainProcedure;
import org.pragmatica.aether.metrics.NodeReportedState;
import org.pragmatica.aether.node.AetherNode;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.io.TimeSpan;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import static org.pragmatica.aether.ember.EmberCluster.emberCluster;
import static org.assertj.core.api.Assertions.assertThat;


/// #3348 — an operator drain of the CURRENT LEADER, through the same management route an operator uses.
///
/// The issue claims (read from code, not run) that the leader marks ITSELF DEPARTING while its own
/// `DrainProcedure` never leaves INACTIVE (the ping that carries the drain command skips the sender). The leader drain is
/// therefore REFUSED at the route: the typed `409` leader-cannot-be-drained refusal, and nothing is half-applied.
///
/// Why the refusal is pinned and not only the samples: the readiness view never carries the leader's own row (the view is
/// built from pongs and the leader never pings itself), so before the typed refusal the route answered `404 Node lifecycle
/// not found` for the leader. The latent half-apply is REAL: with a
/// route that treats self as READY (verifier mutant, v3356) the leader goes DEPARTING with an INACTIVE drain at 149 of 150
/// samples and returns to Member at the departure timeout. The leader check in front of the readiness lookup is the ONLY guard; a future fix that adds the leader's own
/// row to the view must ship together with a drain that runs on the leader, and must keep this test.
///
/// The refusal is decided by the route from state the handling node holds, so its variants (drain and shutdown, leader,
/// handling node, leader changed, follower admitted) are pinned in `NodeLifecycleRoutesDrainBudgetTest.LeaderDrain`. The one
/// cluster run here shows what only a cluster can: the request posted to a follower reaches the leader and is refused there,
/// and an admitted drain travels to its target and ends the node.
///
/// The `DrainProcedure` is not reachable through the `AetherNode` interface (it is a local of the node
/// assembly), so the test finds it by walking the node's object graph (instrumentation only, no production change).
@PortBudget
class EmberLeaderDrainTest {
    private static final int CLUSTER_SIZE = Integer.getInteger("t3348.size", 3);
    private static final int SLOTS = 2 * 5;
    private static final int MGMT_OFFSET = 40;
    private static final int APP_HTTP_OFFSET = 80;

    private static final EmberTestPorts.Block PORTS = new EmberTestPorts.Block(EmberTestPorts.POOL_FIRST,
                                                                               EmberTestPorts.POOL_LAST,
                                                                               EmberTestPorts.POOL_STEP,
                                                                               SLOTS,
                                                                               MGMT_OFFSET,
                                                                               APP_HTTP_OFFSET);

    private static final TimeSpan START_BOUND = TimeSpan.timeSpan(180).seconds();
    private static final TimeSpan STOP_BOUND = TimeSpan.timeSpan(60).seconds();
    private static final long LEADER_BUDGET_MS = 90_000L;
    private static final long READY_BUDGET_MS = 90_000L;

    private static final String REFUSAL_BODY_FORMAT = "Cannot drain node %s: it is the current leader or the node handling this request, and such a node is not drained. Move leadership first: stop this node's process from outside the cluster (the service manager or the container runtime) so the cluster elects another leader, then drain this node once it is no longer the leader. `aether nodes shutdown` is refused for the leader too.";

    private static final String SHUTDOWN_REFUSAL_PREFIX_FORMAT = "Cannot shut down node %s: it is the current leader or the node handling this request, and such a node is not shut down through the API. Move leadership first: stop this node's process from outside the cluster (the service manager or the container runtime) so the cluster elects another leader;";

    private static final long DRAIN_BUDGET_MS = 60_000L;
    private static final long SAMPLE_MS = 100L;

    private EmberCluster cluster;

    @AfterEach
    void tearDown() {
        if (cluster != null) {
            assertThat(cluster.stop().await(STOP_BOUND).fold(Cause::message, _ -> "stopped")).isEqualTo("stopped");
        }
    }

    /// Both the drain and the shutdown of the leader, posted to a follower's management port, are refused. The drain of the
    /// other follower posted to the same port then runs to the node's exit: it is the control, and it arms the negative
    /// assertions, because the leader is sampled for as long as that drain takes to travel the cluster.
    @Test
    @Timeout(600)
    void leaderRefusedThroughAFollowersRoute_followerDrainRunsAndNodeExits() {
        start(CLUSTER_SIZE);
        var leaderId = cluster.currentLeader().unwrap();
        var followers = followersOf(leaderId);
        var viaNode = followers.getFirst();
        var drainee = followers.getLast();
        var draineeId = drainee.self().id();
        var port = managementPortOf(viaNode);
        var leader = cluster.getNode(leaderId).unwrap();

        awaitFollowersReady(leader, idsOf(followers));
        awaitFollowersReady(viaNode, List.of(draineeId));
        var leaderProcedure = drainProcedureOf(leader);
        var draineeProcedure = drainProcedureOf(drainee);
        var draineeAsMember = memberState(leader, draineeId);

        assertRefused(post("drain", leaderId, port), REFUSAL_BODY_FORMAT.formatted(leaderId));
        assertRefused(post("shutdown", leaderId, port), SHUTDOWN_REFUSAL_PREFIX_FORMAT.formatted(leaderId));
        var admitted = post("drain", draineeId, port);

        assertThat(admitted.status()).as("control: the follower drain is admitted by the route (200), answered: " + admitted)
                  .isEqualTo(200);
        var halfApplied = sampleLeaderUntilExited(leader, leaderProcedure, draineeId);

        assertThat(cluster.getNode(draineeId).isEmpty()).as("control: the drained follower exited").isTrue();
        // DRAINING lasts milliseconds on an idle node; the state is single-shot (nothing leads back to INACTIVE), so the
        // final state proves it left INACTIVE.
        assertThat(draineeProcedure.state()).as("control: the follower's DrainProcedure left INACTIVE")
                  .isNotEqualTo(DrainProcedure.DrainState.INACTIVE);
        awaitMemberStateChange(leader, draineeId, draineeAsMember);
        assertThat(halfApplied).as("#3348: the leader was DEPARTING on itself while its own DrainProcedure was INACTIVE")
                  .isEmpty();
        assertThat(leaderProcedure.state()).as("the refused leader never drained")
                  .isEqualTo(DrainProcedure.DrainState.INACTIVE);
        assertThat(cluster.getNode(leaderId).isPresent()).as("the refused leader is still running").isTrue();
    }

    private List<AetherNode> followersOf(String leaderId) {
        return cluster.allNodes()
                      .stream()
                      .filter(n -> !n.self()
                                     .id()
                                     .equals(leaderId))
                      .toList();
    }

    private static List<String> idsOf(List<AetherNode> nodes) {
        return nodes.stream()
                    .map(n -> n.self()
                               .id())
                    .toList();
    }

    private int managementPortOf(AetherNode node) {
        return cluster.status()
                      .nodes()
                      .stream()
                      .filter(n -> n.id()
                                    .equals(node.self().id()))
                      .findFirst()
                      .orElseThrow()
                      .mgmtPort();
    }

    private static void assertRefused(Answer answer, String refusal) {
        assertThat(answer.status()).as("the route answered with an HTTP status (a connection failure is -1): " + answer)
                  .isEqualTo(409);
        assertThat(answer.body()).as("the refusal is the typed leader refusal: " + answer).contains(refusal);
    }

    private static String memberState(AetherNode viewer, String id) {
        return viewer.membershipFsm()
                     .memberStates()
                     .getOrDefault(nodeId(id),
                                   "<untracked>");
    }

    /// The samples at which the leader was DEPARTING on itself while its own drain procedure was INACTIVE.
    private List<String> sampleLeaderUntilExited(AetherNode leader, DrainProcedure procedure, String draineeId) {
        var halfApplied = new ArrayList<String>();
        var start = System.currentTimeMillis();
        var deadline = start + DRAIN_BUDGET_MS;

        do {
            var selfState = memberState(leader,
                                        leader.self().id());

            if (selfState.toUpperCase().contains("DEPART") && procedure.state() == DrainProcedure.DrainState.INACTIVE) {
                halfApplied.add("t+" + (System.currentTimeMillis() - start) + "ms selfState=" + selfState);
            }

            sleepQuietly(SAMPLE_MS);
        } while (System.currentTimeMillis() < deadline && cluster.getNode(draineeId).isPresent());

        return halfApplied;
    }

    /// The control of the membership read the samples use: the leader's own view does move for the node that left.
    private static void awaitMemberStateChange(AetherNode viewer, String id, String before) {
        var deadline = System.currentTimeMillis() + DRAIN_BUDGET_MS;

        while (System.currentTimeMillis() < deadline && memberState(viewer, id).equals(before)) {
            sleepQuietly(SAMPLE_MS);
        }

        assertThat(memberState(viewer, id)).as("control: the leader's view of " + id + " moved from " + before)
                  .isNotEqualTo(before);
    }

    private void start(int size) {
        cluster = EmberTestPorts.startedCluster(PORTS,
                                                basePort -> emberCluster(size,
                                                                         basePort,
                                                                         basePort + MGMT_OFFSET,
                                                                         basePort + APP_HTTP_OFFSET,
                                                                         "ldrain"),
                                                START_BOUND);
        var deadline = System.currentTimeMillis() + LEADER_BUDGET_MS;

        while (System.currentTimeMillis() < deadline && cluster.getLeaderManagementPort().isEmpty()) {
            sleepQuietly(500L);
        }

        assertThat(cluster.getLeaderManagementPort().isPresent()).as("a leader is elected").isTrue();
    }

    /// A follower target is answered 404 "Node lifecycle not found" until the receiving node's readiness view reports the target READY.
    /// Wait (bounded; failing with a message) for what the drain needs: every given node READY in the viewer's own view.
    /// The leader's own row is NOT waited for: it never appears (the view is built from pongs and the leader never pongs itself).
    private static void awaitFollowersReady(AetherNode viewer, List<String> nodeIds) {
        BooleanSupplier ready = () -> nodeIds.stream()
                                             .allMatch(id -> viewer.metricsCollector()
                                                                   .reportedStates()
                                                                   .get(nodeId(id)) == NodeReportedState.READY);
        var deadline = System.currentTimeMillis() + READY_BUDGET_MS;

        while (System.currentTimeMillis() < deadline && !ready.getAsBoolean()) {
            sleepQuietly(500L);
        }

        System.out.println("T3348 readiness view of " + viewer.self().id()
                          + ": " + viewer.metricsCollector().reportedStates());
        assertThat(ready.getAsBoolean()).as(nodeIds
                                           + " are READY in the view of " + viewer.self().id()
                                           + " within " + READY_BUDGET_MS
                                           + " ms")
                  .isTrue();
    }

    /// The HTTP answer of a drain POST; status -1 means no answer was received (connection failure).
    private record Answer(int status, String body) {
        static Answer answer(int status, String body) {
            return new Answer(status, body);
        }

        @Override
        public String toString() {
            return status + " " + body;
        }
    }

    private Answer post(String operation, String nodeId, int port) {
        var request = HttpRequest.newBuilder()
                                 .uri(URI.create("http://127.0.0.1:" + port
                                                + "/api/v1/nodes/" + operation
                                                + "/" + nodeId))
                                 .timeout(Duration.ofSeconds(30))
                                 .header("Content-Type", "application/json")
                                 .POST(HttpRequest.BodyPublishers.noBody())
                                 .build();

        try (var client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(30)).build()) {
            var response = client.send(request, HttpResponse.BodyHandlers.ofString());

            return Answer.answer(response.statusCode(), response.body());
        } catch (Exception e) {
            return Answer.answer(-1, e.toString());
        }
    }

    /// Breadth-first walk over the node's object graph (project classes only) for its one DrainProcedure.
    private static DrainProcedure drainProcedureOf(AetherNode node) {
        var seen = new IdentityHashMap<Object, Boolean>();
        var queue = new ArrayDeque<Object>();
        var depths = new IdentityHashMap<Object, Integer>();

        queue.add(node);
        depths.put(node, 0);
        while (!queue.isEmpty()) {
            var current = queue.poll();

            if (current instanceof DrainProcedure found) {
                return found;
            }

            var depth = depths.get(current);

            if (depth >= 6) {
                continue;
            }

            for (var type = current.getClass(); type != null && type.getName().startsWith("org.pragmatica"); type = type.getSuperclass()) {
                for (var field : type.getDeclaredFields()) {
                    if (Modifier.isStatic(field.getModifiers()) || field.getType().isPrimitive()) {
                        continue;
                    }

                    try {
                        field.setAccessible(true);
                        var value = field.get(current);

                        if (value != null && value.getClass().getName().startsWith("org.pragmatica") && seen.put(value,
                                                                                                                 true) == null) {
                            depths.put(value, depth + 1);
                            queue.add(value);
                        }
                    } catch (ReflectiveOperationException | RuntimeException _) {
                    // not readable: skip this edge
                    }
                }
            }
        }

        throw new AssertionError("no DrainProcedure reachable from node " + node.self().id());
    }

    private static NodeId nodeId(String id) {
        return NodeId.nodeId(id).unwrap();
    }

    private static void sleepQuietly(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
