// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.ember;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

import org.pragmatica.aether.api.ClusterEvent;
import org.pragmatica.aether.node.AetherNode;
import org.pragmatica.aether.node.journal.TransitionJournal;
import org.pragmatica.consensus.topology.TransportObservation;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.io.TimeSpan;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import static org.assertj.core.api.Assertions.assertThat;
import static org.pragmatica.aether.ember.EmberCluster.emberCluster;

/// #2014 — a PLANNED departure must not page, an UNPLANNED one must.
///
/// Five in-process nodes, so a follower drain is admitted by the disruption budget. Observers are read
/// in-process (`alertManager()`, `eventAggregator()`), the same two surfaces the operator sees. Each test
/// reports the observers that RAN the departure edge (positive control): a "no CRITICAL" result from a
/// node that never saw the departure would pass vacuously.
///
/// [unverified: the leader-change test stops the leader right after every observer holds the mark; whether
/// the drainee's DEAD edge lands before or after the leader stops depends on timing, so the test pins
/// "no CRITICAL for the drainee whichever side of the leader change it lands", not a fixed order.]
@PortBudget
class EmberPlannedDepartureAlertsTest {
    private static final int CLUSTER_SIZE = 5;
    private static final int SLOTS = 2 * CLUSTER_SIZE;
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
    private static final long DEPARTURE_BUDGET_MS = 120_000L;
    private static final long SETTLE_MS = 20_000L;
    private static final long ADMISSION_BUDGET_MS = 90_000L;
    private static final long EVENT_REPLICATION_BUDGET_MS = 120_000L;
    private static final long REFUTING_INCARNATION = 1_000_000L;
    private static final long REFUTER_POLL_NANOS = 1_000_000L;

    private EmberCluster cluster;

    @AfterEach
    void tearDown() {
        if (cluster != null) {
            assertThat(cluster.stop().await(STOP_BOUND).fold(Cause::message, _ -> "stopped")).isEqualTo("stopped");
        }
    }

    @Test
    @Timeout(600)
    void followerDrain_raisesNoCriticalAlertOrEvent_andNoQuorumLost_onAnyNode() {
        followerDrainScenario(false);
    }

    /// Run 2's exact shape, forced: a SWIM incarnation refutation moves the leader's FSM DEPARTING to MEMBER while
    /// the drain is still commanded. The leader must still report a planned departure.
    @Test
    @Timeout(600)
    void followerDrain_withAnIncarnationRefutationMidDrain_stillRaisesNothing() {
        followerDrainScenario(true);
    }

    private void followerDrainScenario(boolean refuteMidDrain) {
        start();
        var leaderId = cluster.currentLeader().unwrap();
        var drainee = followerOf(leaderId);
        var nodes = List.copyOf(cluster.allNodes());
        var survivorIds = survivors(nodes, drainee).stream().map(n -> n.self().id()).collect(java.util.stream.Collectors.toSet());

        if (refuteMidDrain) {
            refuteMidDrain(cluster.getNode(leaderId).unwrap(), drainee);
        } else {
            assertThat(drain(drainee)).as("drain admitted").startsWith("2");
        }

        awaitCondition("the drained node left the cluster", DEPARTURE_BUDGET_MS, () -> cluster.getNode(drainee).isEmpty());
        // Positive control: EVERY survivor processed the departure and reported it as announced. An absence below
        // from a survivor that never saw the edge would pass vacuously.
        awaitCondition(() -> "every survivor holds the announced departure record; observers that do: " + departureObservers(nodes, drainee) + " of " + survivorIds,
                       EVENT_REPLICATION_BUDGET_MS,
                       () -> departureObservers(nodes, drainee).containsAll(survivorIds));
        sleepQuietly(SETTLE_MS);

        assertThat(criticalSurfaces(nodes)).as("CRITICAL alerts/events anywhere after a planned follower drain").isEmpty();
        assertThat(quorumLostAnywhere(nodes)).as("QuorumLost on any node, the drained one included").isEmpty();
    }

    @Test
    @Timeout(600)
    void blackholedFollower_stillRaisesCriticalNodeFailedAndAlert() {
        start();
        var leaderId = cluster.currentLeader().unwrap();
        var victim = followerOf(leaderId);
        var nodes = List.copyOf(cluster.allNodes());

        assertThat(cluster.blackhole(victim).await(STOP_BOUND).isSuccess()).isTrue();
        var observers = nodes.stream().filter(n -> !n.self().id().equals(victim)).toList();

        awaitCondition("an observer raised the CRITICAL node-health alert for the unplanned death",
                       DEPARTURE_BUDGET_MS,
                       () -> observers.stream().anyMatch(n -> hasCriticalAlert(n, victim)));
        // The operator surface: the cluster-events stream. Bounded long enough for replication; on failure the
        // message carries what every observer actually holds, so a replication LOSS is visible, not smoothed over.
        awaitCondition(() -> "an observer's cluster-events stream carries CRITICAL NodeFailed for the unplanned death; held: " + eventDump(observers, victim),
                       EVENT_REPLICATION_BUDGET_MS,
                       () -> observers.stream().anyMatch(n -> criticalNodeFailed(n, victim)));
        // #1338: the event is per-observer ("one NodeFailed per member confirming the death", `details.observedBy`), and only
        // the cluster-events OWNER emits locally; every other observer write-forwards its event to the owner. The check above is
        // satisfied by the owner's own event alone, so it cannot tell a working forward from a refused one (a forward refused at the
        // owner, e.g. one that loses its system-writer mark, drops the non-owners' events with a WARN and leaves it green). Every
        // observer that raised the alert must therefore have ITS OWN NodeFailed in the stream.
        awaitCondition("every observer raised the CRITICAL node-health alert", DEPARTURE_BUDGET_MS, () -> observers.stream().allMatch(n -> hasCriticalAlert(n, victim)));
        // #2061: the CI red, replayed deterministically. The leader's DEAD edge dropped the victim's link; the blackholed victim
        // (its QUIC Hello still passes, only app lanes and SWIM are dropped) re-dialled, and the inbound handshake routed a
        // PeerJoined that RESOLVED the leader's alert 130 ms after raising it, while the leader's membership FSM still held the
        // victim DEAD. Route that same observation into every observer: a handshake the FSM has not re-admitted is not a rejoin.
        var view = nodes.stream().map(AetherNode::self).toList();

        observers.forEach(n -> n.route(TransportObservation.peerJoined(nodeId(victim), view, TransportObservation.ObservationSource.QUIC)));
        assertThat(observers.stream().filter(n -> !hasCriticalAlert(n, victim)).map(n -> n.self().id()).toList())
            .as("observers whose CRITICAL alert a transport handshake from the still-dead victim resolved")
            .isEmpty();
        var alerted = observers.stream().map(n -> n.self().id()).collect(java.util.stream.Collectors.toSet());

        awaitCondition(() -> "every observer's own NodeFailed for the unplanned death landed in the stream (forwarded events included); landed from: " + failedObservers(observers, victim) + " of " + alerted,
                       EVENT_REPLICATION_BUDGET_MS,
                       () -> failedObservers(observers, victim).containsAll(alerted));
        assertThat(announcedNodeLeft(nodes.getFirst(), victim)).as("an unplanned death is never recorded as an announced departure").isFalse();
    }

    @Test
    @Timeout(600)
    void leaderChangeAfterTheDrainCommand_stillSuppressesTheDrainee_butNotTheLeaderKill() {
        start();
        var leaderId = cluster.currentLeader().unwrap();
        var drainee = followerOf(leaderId);
        var nodes = List.copyOf(cluster.allNodes());

        assertThat(drain(drainee)).as("drain admitted").startsWith("2");
        // Every observer holds the mark (or the drainee is already gone) BEFORE the leader goes.
        awaitCondition("observers hold the mark",
                       DEPARTURE_BUDGET_MS,
                       () -> cluster.getNode(drainee).isEmpty()
                             || nodes.stream()
                                     .filter(n -> !n.self().id().equals(drainee) && !n.self().id().equals(leaderId))
                                     .allMatch(n -> n.alertManager().hasAnnouncedDeparture(nodeId(drainee))));
        assertThat(cluster.killNode(leaderId).await(STOP_BOUND).isSuccess()).isTrue();
        awaitCondition("a survivor raised the CRITICAL alert for the leader kill (unplanned stays loud)",
                       DEPARTURE_BUDGET_MS,
                       () -> survivors(nodes, leaderId, drainee).stream().anyMatch(n -> hasCriticalAlert(n, leaderId)));
        awaitCondition(() -> "a survivor's cluster-events stream carries CRITICAL NodeFailed for the leader kill; held: " + eventDump(survivors(nodes, leaderId, drainee), leaderId),
                       EVENT_REPLICATION_BUDGET_MS,
                       () -> survivors(nodes, leaderId, drainee).stream().anyMatch(n -> criticalNodeFailed(n, leaderId)));
        awaitCondition("the drainee is gone", DEPARTURE_BUDGET_MS, () -> cluster.getNode(drainee).isEmpty());
        var survivors = survivors(nodes, leaderId, drainee);
        var survivorIds = survivors.stream().map(n -> n.self().id()).collect(java.util.stream.Collectors.toSet());

        // Positive control: every surviving observer reported the drainee's departure as announced. Under a
        // notifier that never announces (mutation m1) they report a CRITICAL NodeFailed instead and this goes red.
        awaitCondition(() -> "every surviving observer holds the announced departure record; observers that do: " + departureObservers(survivors, drainee) + " of " + survivorIds,
                       EVENT_REPLICATION_BUDGET_MS,
                       () -> departureObservers(survivors, drainee).containsAll(survivorIds));
        sleepQuietly(SETTLE_MS);

        assertThat(survivors).isNotEmpty();
        assertThat(survivors).noneMatch(n -> criticalNodeFailed(n, drainee))
                             .noneMatch(n -> n.alertManager().getActiveNodeHealthAlerts().stream().anyMatch(a -> a.nodeId().id().equals(drainee)));
    }

    private void start() {
        cluster = EmberTestPorts.startedCluster(PORTS,
                                                basePort -> emberCluster(CLUSTER_SIZE,
                                                                         basePort,
                                                                         basePort + MGMT_OFFSET,
                                                                         basePort + APP_HTTP_OFFSET,
                                                                         "pdep"),
                                                START_BOUND);
        var deadline = System.currentTimeMillis() + LEADER_BUDGET_MS;

        while (System.currentTimeMillis() < deadline && cluster.getLeaderManagementPort().isEmpty()) {
            sleepQuietly(500L);
        }

        assertThat(cluster.getLeaderManagementPort().isPresent()).as("a leader is elected").isTrue();
    }

    private String followerOf(String leaderId) {
        return cluster.allNodes()
                      .stream()
                      .map(n -> n.self().id())
                      .filter(id -> !id.equals(leaderId))
                      .findFirst()
                      .orElseThrow();
    }

    private static org.pragmatica.consensus.NodeId nodeId(String id) {
        return org.pragmatica.consensus.NodeId.nodeId(id).unwrap();
    }

    private static List<AetherNode> survivors(List<AetherNode> all, String... gone) {
        var goneIds = List.of(gone);

        return all.stream().filter(n -> !goneIds.contains(n.self().id())).toList();
    }

    private static List<ClusterEvent> events(AetherNode node) {
        return node.eventAggregator().events().await().or(List.of());
    }

    /// Ids of the observers whose announced `NodeLeft` for `subject` is readable from any of `readers`.
    private static java.util.Set<String> departureObservers(List<AetherNode> readers, String subject) {
        return readers.stream()
                      .flatMap(n -> events(n).stream())
                      .filter(e -> e instanceof ClusterEvent.NodeLeft && subject.equals(e.details().get("nodeId")) && "DrainRequested".equals(e.details().get("cause")))
                      .map(e -> e.details().get("observedBy"))
                      .collect(java.util.stream.Collectors.toSet());
    }

    /// Ids of the observers whose CRITICAL `NodeFailed` for `subject` is readable from any of `readers`.
    private static java.util.Set<String> failedObservers(List<AetherNode> readers, String subject) {
        return readers.stream()
                      .flatMap(n -> events(n).stream())
                      .filter(e -> e instanceof ClusterEvent.NodeFailed && subject.equals(e.details().get("nodeId")) && e.severity() == ClusterEvent.Severity.CRITICAL)
                      .map(e -> e.details().get("observedBy"))
                      .collect(java.util.stream.Collectors.toSet());
    }

    private static boolean announcedNodeLeft(AetherNode observer, String departed) {
        return events(observer).stream()
                               .anyMatch(e -> e instanceof ClusterEvent.NodeLeft && departed.equals(e.details().get("nodeId"))
                                              && "DrainRequested".equals(e.details().get("cause")));
    }

    /// The node-health alert is local state on the observer, so unlike the cluster-events stream (whose read
    /// can lag or gap on a replica) it is a reliable positive control that an unplanned death is loud.
    private static boolean hasCriticalAlert(AetherNode observer, String failed) {
        return observer.alertManager()
                       .getActiveNodeHealthAlerts()
                       .stream()
                       .anyMatch(a -> a.nodeId().id().equals(failed));
    }

    /// Per observer: how many events it can read and how many NodeFailed/NodeLeft name `subject`.
    private static String eventDump(List<AetherNode> observers, String subject) {
        return observers.stream()
                        .map(n -> {
                            var all = events(n);

                            return n.self().id() + "[events=" + all.size()
                                   + " failed=" + all.stream().filter(e -> e instanceof ClusterEvent.NodeFailed && subject.equals(e.details().get("nodeId"))).count()
                                   + " left=" + all.stream().filter(e -> e instanceof ClusterEvent.NodeLeft && subject.equals(e.details().get("nodeId"))).count() + "]";
                        })
                        .toList()
                        .toString();
    }

    private static boolean criticalNodeFailed(AetherNode observer, String failed) {
        return events(observer).stream()
                               .anyMatch(e -> e instanceof ClusterEvent.NodeFailed && failed.equals(e.details().get("nodeId"))
                                              && e.severity() == ClusterEvent.Severity.CRITICAL);
    }

    private static List<String> criticalSurfaces(List<AetherNode> nodes) {
        return nodes.stream()
                    .flatMap(n -> java.util.stream.Stream.concat(events(n).stream()
                                                                          .filter(e -> e instanceof ClusterEvent.NodeFailed)
                                                                          .map(e -> n.self().id() + " event " + e.summary()),
                                                                 n.alertManager().getActiveNodeHealthAlerts()
                                                                  .stream()
                                                                  .map(a -> n.self().id() + " alert " + a.nodeId().id())))
                    .toList();
    }

    private static List<String> quorumLostAnywhere(List<AetherNode> nodes) {
        return nodes.stream()
                    .flatMap(n -> events(n).stream()
                                           .filter(e -> e instanceof ClusterEvent.QuorumLost)
                                           .map(e -> n.self().id() + " " + e.summary()))
                    .toList();
    }

    /// Waits for the signal the drain route itself reads: the LEADER's readiness view (`reportedStates`, filled
    /// from pongs) reporting the target READY. Right after formation that view is empty and the drain POST
    /// answers 404 "Node lifecycle not found" (run 1, 2026-10-08, every arm) although the node is a live
    /// member: the GET route answers 503 for that condition (#1868) but the drain POST path still says 404 [see
    /// f-2014-report.md]. One POST after the signal, no retry: a refusal must fail the test, not be smoothed over.
    private String drain(String nodeId) {
        awaitDrainable(nodeId);

        return drainOnce(nodeId);
    }

    private void awaitDrainable(String nodeId) {
        var leader = cluster.getNode(cluster.currentLeader().unwrap()).unwrap();

        awaitCondition("the leader's readiness view reports " + nodeId + " READY",
                       ADMISSION_BUDGET_MS,
                       () -> leader.metricsCollector().reportedStates().get(nodeId(nodeId)) == org.pragmatica.aether.metrics.NodeReportedState.READY);
    }

    /// #4303: the refutation must land while the leader still ADMITS it. The leader enters DEPARTING inside the drain
    /// POST; the drainee, on receiving the DRAIN at the leader's next ping, reports quorum loss, and from then on the
    /// leader holds a refutation out by design (#2936, `MembershipState.recoverFromDepartingIfNewer`). Refuting once
    /// after the POST returned raced that report under load (CI run 50986650852: the leader stayed DEPARTING and died
    /// with the refutation never taken). So a refuter polls the leader's FSM from just before the POST and refutes at
    /// the FIRST DEPARTING sample (positive precondition), and the leader's transition journal must hold the
    /// DEPARTING to MEMBER edge itself, not a state sampled between two polls.
    private void refuteMidDrain(AetherNode leader, String drainee) {
        awaitDrainable(drainee);

        var refuter = CompletableFuture.supplyAsync(() -> refuteAtFirstDeparting(leader, drainee),
                                                    task -> Thread.ofPlatform().name("refuter-" + drainee).start(task));

        assertThat(drainOnce(drainee)).as("drain admitted").startsWith("2");
        assertThat(refuter.completeOnTimeout("refuter timed out", ADMISSION_BUDGET_MS + 5_000L, TimeUnit.MILLISECONDS).join())
            .as("the refuter saw the leader's FSM in DEPARTING before refuting")
            .isEqualTo("Departing");
        awaitCondition(() -> "the leader's journal holds the refutation edge Departing->Member for " + drainee + "; its FSM edges: " + fsmEdges(leader, drainee),
                       ADMISSION_BUDGET_MS,
                       () -> fsmEdges(leader, drainee).contains("Departing->Member(SwimHealthy)"));
    }

    /// Returns the state the refutation was injected at, or the last state seen when DEPARTING never appeared.
    private static String refuteAtFirstDeparting(AetherNode leader, String drainee) {
        var deadline = System.currentTimeMillis() + ADMISSION_BUDGET_MS;
        var id = nodeId(drainee);
        var state = leader.membershipFsm().memberStates().get(id);

        while (!"Departing".equals(state) && System.currentTimeMillis() < deadline) {
            LockSupport.parkNanos(REFUTER_POLL_NANOS);
            state = leader.membershipFsm().memberStates().get(id);
        }

        if ("Departing".equals(state)) {
            leader.membershipFsm().onSwimHealthy(id, REFUTING_INCARNATION);
        }

        return String.valueOf(state);
    }

    private static List<String> fsmEdges(AetherNode node, String nodeId) {
        return node.transitionJournal()
                   .snapshot(TransitionJournal.Layer.FSM, Integer.MAX_VALUE)
                   .stream()
                   .filter(entry -> nodeId.equals(entry.nodeId()))
                   .map(entry -> entry.from() + "->" + entry.to() + "(" + entry.cause() + ")")
                   .toList();
    }

    private String drainOnce(String nodeId) {
        var port = cluster.getLeaderManagementPort().or(-1);
        var request = HttpRequest.newBuilder()
                                 .uri(URI.create("http://127.0.0.1:" + port + "/api/v1/nodes/drain/" + nodeId))
                                 .timeout(Duration.ofSeconds(30))
                                 .header("Content-Type", "application/json")
                                 .POST(HttpRequest.BodyPublishers.noBody())
                                 .build();

        try (var client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(30)).build()) {
            var response = client.send(request, HttpResponse.BodyHandlers.ofString());

            return response.statusCode() + " " + response.body();
        } catch (Exception e) {
            return "-1 " + e;
        }
    }

    private static void awaitCondition(String what, long budgetMs, BooleanSupplier condition) {
        awaitCondition(() -> what, budgetMs, condition);
    }

    private static void awaitCondition(Supplier<String> what, long budgetMs, BooleanSupplier condition) {
        var deadline = System.currentTimeMillis() + budgetMs;

        while (System.currentTimeMillis() < deadline) {
            if (condition.getAsBoolean()) {
                return;
            }

            sleepQuietly(500L);
        }

        assertThat(condition.getAsBoolean()).as(what.get()).isTrue();
    }

    private static void sleepQuietly(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
