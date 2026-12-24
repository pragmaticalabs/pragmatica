// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.ember;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.function.Predicate;

import org.pragmatica.aether.api.ClusterEvent;
import org.pragmatica.aether.artifact.Artifact;
import org.pragmatica.aether.node.AetherNode;
import org.pragmatica.aether.slice.delegation.TaskGroup;
import org.pragmatica.aether.slice.kvstore.AetherKey;
import org.pragmatica.aether.slice.kvstore.AetherValue.StreamPartitionOwnershipValue;
import org.pragmatica.aether.slice.stream.SystemStreams;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.io.TimeSpan;
import org.pragmatica.testing.Pause;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import static org.pragmatica.aether.ember.EmberCluster.emberCluster;
import static org.assertj.core.api.Assertions.assertThat;


/// #2503: a config or blueprint request served by a node that does not own the event partition reaches the cluster event log, once.
///
/// Five cores; the requests go through the management API to the core that serves them, the owner of the DEPLOYMENT task group. The
/// event owner is found by an owner-gated event emitted on every core, of which only the owner's lands. If the two are one node, it is
/// killed until they differ, so the test never passes on the owner path.
@PortBudget
class EmberNonOwnerServedEventsTest {
    private static final int CORES = 5;
    private static final int SLOTS = 10;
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
    private static final long BUDGET_MS = 120_000L;
    private static final Duration SETTLE = Duration.ofSeconds(5);
    private static final Artifact SLICE = Artifact.artifact("org.example:w2503-events-slice:1.0.0").unwrap();

    @TempDir
    Path stagedRoot;

    private EmberCluster cluster;

    @AfterEach
    void tearDown() {
        if (cluster != null) {
            assertThat(cluster.stop().await(STOP_BOUND).fold(Cause::message, _ -> "stopped")).isEqualTo("stopped");
        }
    }

    @Test
    @Timeout(900)
    void configAndBlueprintRequestsServedOnANonOwner_reachTheEventLogOnce_onEveryCore() throws IOException {
        var slice = WorkerConsumerSlice.stagedAt(stagedRoot, SLICE);
        cluster = EmberTestPorts.startedCluster(PORTS,
                                                basePort -> slice.install(emberCluster(CORES,
                                                                                       basePort,
                                                                                       basePort + MGMT_OFFSET,
                                                                                       basePort + APP_HTTP_OFFSET,
                                                                                       "nonown")),
                                                START_BOUND);
        awaitServing();
        var owner = eventOwner("a0");
        var serving = serving();

        for (int round = 1; round <= 2 && serving.equals(owner); round++) {
            assertThat(cluster.killNode(serving).await(STOP_BOUND).isSuccess()).isTrue();
            var gone = serving;
            StreamTripwireSupport.awaitUntil(() -> servingAgreed() && !serving().equals(gone), BUDGET_MS, "a new DEPLOYMENT owner replaces " + gone);
            // The killed node also owned the event partition, and the owner finder emits its control once: with no owner it is dropped.
            StreamTripwireSupport.awaitUntil(this::eventPartitionOwnedByALiveCore, BUDGET_MS, "a live core owns the event partition after " + gone);
            owner = eventOwner("a" + round);
            serving = serving();
        }

        assertThat(serving).as("the serving node does not own the event partition").isNotEqualTo(owner);

        var port = port(serving);
        var id = SLICE.asString();
        var blueprint = "id = \"%s\"%n[[slices]]%nartifact = \"%s\"%ninstances = 3%n".formatted(id, id);

        assertAcked("config set", send(port, "POST", "/api/v1/config", "application/json", "{\"key\":\"w2503.key\",\"value\":\"1\"}"));
        assertAcked("config remove", send(port, "DELETE", "/api/v1/config/w2503.key", "application/json", ""));
        assertAcked("blueprint deploy", send(port, "POST", "/api/v1/blueprints", "application/toml", blueprint));
        assertAcked("blueprint delete", send(port, "DELETE", "/api/v1/blueprints/" + id, "application/json", ""));

        Predicate<ClusterEvent> configSet = e -> e instanceof ClusterEvent.ConfigChanged && has(e, "key", "w2503.key") && has(e, "action", "set");
        Predicate<ClusterEvent> configRemoved = e -> e instanceof ClusterEvent.ConfigChanged && has(e, "key", "w2503.key") && has(e, "action", "remove");
        Predicate<ClusterEvent> blueprintDeployed = e -> e instanceof ClusterEvent.BlueprintDeployed && has(e, "artifactCoords", id);
        Predicate<ClusterEvent> blueprintDeleted = e -> e instanceof ClusterEvent.BlueprintDeleted && has(e, "artifactId", id);

        awaitOnEveryReader(List.of(configSet, configRemoved, blueprintDeployed, blueprintDeleted));
        // A duplicate is looked for below, after the owner finder has let its own settle time pass.

        assertThat(eventOwner("z")).as("control: the event owner did not move during the requests").isEqualTo(owner);
        assertThat(serving()).as("control: the serving node did not move during the requests").isEqualTo(serving);

        for (var reader : cluster.allNodes()) {
            var name = reader.self().id();
            var set = matching(reader, configSet);
            var removed = matching(reader, configRemoved);
            var deployed = matching(reader, blueprintDeployed);
            var deleted = matching(reader, blueprintDeleted);

            assertThat(set).as("config set, read on %s", name).hasSize(1);
            assertThat(removed).as("config remove, read on %s", name).hasSize(1);
            assertThat(deployed).as("blueprint deploy, read on %s", name).hasSize(1);
            assertThat(deleted).as("blueprint delete, read on %s", name).hasSize(1);
        }
    }

    /// Control and owner finder: an owner-gated event emitted on EVERY core. Exactly one lands, the owner's.
    private String eventOwner(String mark) {
        var nodes = cluster.allNodes();
        var at = nodes.getFirst().eventAggregator().events().await().unwrap().getFirst().at();

        nodes.forEach(node -> node.eventAggregator()
                                  .emit(new ClusterEvent.ConnectionEstablished(at,
                                                                              ClusterEvent.Severity.INFO,
                                                                              "control",
                                                                              Map.of("mark", mark, "emittedOn", node.self().id()))));
        StreamTripwireSupport.awaitUntil(() -> !marks(mark).isEmpty(), BUDGET_MS, "the gated control event " + mark + " lands");
        Pause.pause(SETTLE);
        var landed = marks(mark);

        assertThat(landed).as("control: the owner gate lets exactly one core publish").hasSize(1);

        return landed.getFirst();
    }

    private List<String> marks(String mark) {
        return cluster.allNodes()
                      .getFirst()
                      .eventAggregator()
                      .events()
                      .await()
                      .or(List.of())
                      .stream()
                      .filter(event -> has(event, "mark", mark))
                      .map(event -> event.details().get("emittedOn"))
                      .toList();
    }

    private void awaitOnEveryReader(List<Predicate<ClusterEvent>> expected) {
        StreamTripwireSupport.awaitUntil(() -> cluster.allNodes().stream().allMatch(reader -> readsAll(reader, expected)),
                                         BUDGET_MS,
                                         "every core reads all the request events");
    }

    private static boolean readsAll(AetherNode reader, List<Predicate<ClusterEvent>> expected) {
        return expected.stream().noneMatch(filter -> matching(reader, filter).isEmpty());
    }

    private boolean eventPartitionOwnedByALiveCore() {
        var key = AetherKey.StreamPartitionOwnershipKey.streamPartitionOwnershipKey(SystemStreams.CLUSTER_EVENTS.asString(), 0);

        return cluster.allNodes()
                      .stream()
                      .allMatch(node -> node.kvStore()
                                            .getTyped(key, StreamPartitionOwnershipValue.class)
                                            .map(record -> cluster.getNode(record.owner().id()).isPresent())
                                            .or(false));
    }

    private void awaitServing() {
        StreamTripwireSupport.awaitUntil(() -> cluster.getLeaderManagementPort().isPresent() && servingAgreed()
                                               && cluster.allNodes().stream().allMatch(AetherNode::isReady)
                                               && !cluster.allNodes().getFirst().eventAggregator().events().await().or(List.of()).isEmpty(),
                                         BUDGET_MS,
                                         "every core is ready, agrees on the DEPLOYMENT owner, and the event log has an event");
    }

    private boolean servingAgreed() {
        var owners = cluster.allNodes()
                            .stream()
                            .map(node -> node.taskGroupOwnerResolver().apply(TaskGroup.DEPLOYMENT).fold(Cause::message, owner -> owner.id()))
                            .distinct()
                            .toList();

        return owners.size() == 1 && cluster.getNode(owners.getFirst()).isPresent();
    }

    private String serving() {
        return cluster.allNodes().getFirst().taskGroupOwnerResolver().apply(TaskGroup.DEPLOYMENT).unwrap().id();
    }

    private int port(String nodeId) {
        return cluster.status().nodes().stream().filter(node -> node.id().equals(nodeId)).findFirst().orElseThrow().mgmtPort();
    }

    private static List<String> matching(AetherNode reader, Predicate<ClusterEvent> filter) {
        return reader.eventAggregator()
                     .events()
                     .await()
                     .or(List.of())
                     .stream()
                     .filter(filter)
                     .map(event -> String.valueOf(event.details().get("eventId")))
                     .toList();
    }

    private static boolean has(ClusterEvent event, String key, String value) {
        return value.equals(event.details().get(key));
    }

    private static void assertAcked(String what, String response) {
        assertThat(response).as(what).startsWith("2");
    }

    private static String send(int port, String method, String path, String contentType, String body) {
        var request = HttpRequest.newBuilder()
                                 .uri(URI.create("http://127.0.0.1:" + port + path))
                                 .timeout(Duration.ofSeconds(60))
                                 .header("Content-Type", contentType)
                                 .method(method, body.isEmpty() ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body))
                                 .build();

        try (var client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(30)).build()) {
            var response = client.send(request, HttpResponse.BodyHandlers.ofString());

            return response.statusCode() + " " + response.body();
        } catch (Exception e) {
            return "-1 " + e;
        }
    }
}
