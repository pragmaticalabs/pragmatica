// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.forge;

import java.net.URI;
import java.net.http.HttpRequest;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.MatchResult;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.IntStream;

import org.pragmatica.aether.ember.EmberCluster;
import org.pragmatica.aether.node.AetherNode;
import org.pragmatica.aether.slice.SliceState;
import org.pragmatica.aether.stream.StreamReadRouter.ReplicaSetView;
import org.pragmatica.aether.stream.replication.ReplicaPlacement;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.config.ConfigurationProvider;
import org.pragmatica.http.HttpOperations;
import org.pragmatica.http.HttpResult;
import org.pragmatica.lang.Option;
import org.pragmatica.testing.Pause;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.ClassOrderer;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestClassOrder;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;

import static org.pragmatica.aether.ember.EmberCluster.emberCluster;
import static org.pragmatica.http.JdkHttpOperations.jdkHttpOperations;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;


/// #535 — a declarative consumer delivers under a DEFAULT placement, where the partition owner does
/// not host the slice.
///
/// [DeclarativeStreamConsumerTest] proved the #488 mechanism with the slice deployed to every node,
/// which makes `partition owner INTERSECT slice-bearing` non-empty by construction. That is precisely
/// the case the defect could not reach: on a real 5-node cluster at default replication the slice ran
/// on 3 of 5 nodes, the partition owner was not one of them, and three successfully-published events
/// were delivered to NOBODY while every node truthfully reported `attachedSubscriptions: 0`.
///
/// **Uncovered by observation, not by counting.** `streams.spread-events` declares 5 partitions and this
/// blueprint deploys `instances = 3` (the #1495 floor) on SEVEN nodes, so four nodes never host the
/// slice. The first version of this test (one instance) argued "one host can own at most one of five,
/// so at least four are forwarded" — a pigeonhole HRW never promised: HRW scores each partition
/// independently, it is not a permutation of the nodes, and one node can own several. So
/// [PlacementShape#placement_leavesMostPartitionOwnersWithoutTheSlice] reads the owner of every
/// partition off the cluster instead — the owner-authoritative in-JVM `replicaSnapshot`, a sensor the
/// consumer-assignment path does not use — and requires the forwarded count to equal the partitions
/// whose owner is not among the hosts. With three hosts on seven nodes a placement can put every one
/// of the five owners on a host (the co-located case #488 already covers); setup then undeploys and
/// redeploys, at most [#MAX_PLACEMENT_ATTEMPTS] times, and asserts at least one forwarded partition
/// AFTER the loop, so an exhausted budget fails loudly instead of passing for free.
///
/// **Non-vacuity.** Two independent arms. Structurally, `onSpreadEvent` is absent from the fixture's
/// `routes.toml`, so nothing but the framework's delivery path can invoke it. Behaviourally,
/// [PlacementShape#placement_leavesMostPartitionOwnersWithoutTheSlice] asserts the configuration under
/// test really is the uncovered one — the endpoint's own diagnostic must say reads are being forwarded
/// — so a run that accidentally co-located everything fails loudly instead of passing for free. The
/// matching unit-level arm lives in `StreamConsumerRuntimeTest.RoutedReads`, where the same
/// subscription against the LOCAL reader is shown to deliver nothing.
///
/// **Honest scope.** Forge is a single-JVM Ember cluster: this proves the assignment rule, the
/// forwarded-read path, and the observability surface. It does NOT prove real-network read forwarding
/// or ownership failover across machines — that needs the live cluster harness.
@Tag("Heavy")
@TestClassOrder(ClassOrderer.OrderAnnotation.class)
@Execution(ExecutionMode.SAME_THREAD)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class DeclarativeConsumerPlacementTest {
    private final ForgePorts portBlock = ForgePorts.forgePorts();

    private static final int NODES = 7;
    /// Three instances (the #1495 floor) against a FIVE-partition stream on seven nodes: every partition
    /// whose owner is not one of the three hosts must be consumed by reading through its owner.
    private static final int INSTANCES = 3;
    private static final int SPREAD_PARTITIONS = 5;
    /// Partitions of the three streams the fixture slice declares: `consumer-events` (1),
    /// `order-events` (1) and `spread-events` (5).
    private static final int DECLARED_PARTITIONS = 1 + 1 + SPREAD_PARTITIONS;
    /// Attachments expected cluster-wide once settled, DERIVED from the assignment rule rather than
    /// observed. `StreamConsumerManager.assignPartition` gives every partition of every declared stream
    /// exactly one consumer — its HRW owner when the owner hosts the slice, else the HRW pick over the
    /// hosts — and a node attaches one subscription per partition assigned to it
    /// (`DeclarativeConsumersResponse.attachedSubscriptions`). Summed over the cluster that is the
    /// declared partition count, independent of how many candidates exist: 7 with one instance, 7 with
    /// three. What changes with three candidates is only WHICH nodes hold the 7, never the total.
    private static final int EXPECTED_ATTACHMENTS = DECLARED_PARTITIONS;
    /// Bound on redeploys while the placement is vacuous (every spread-events owner hosts the slice).
    private static final int MAX_PLACEMENT_ATTEMPTS = 5;
    private static final int EVENT_COUNT = 25;
    private static final int BURST_PUBLISHERS = 8;
    private static final Duration WAIT_TIMEOUT = Duration.ofSeconds(240);
    private static final Duration DELIVERY_TIMEOUT = Duration.ofSeconds(90);
    private static final Duration POLL_INTERVAL = Duration.ofMillis(500);
    private static final String CONSUMER_SLICE = TestArtifacts.STREAM_CONSUMER_SLICE;
    private static final String BLUEPRINT_ID = "forge.test:declarative-consumer-placement:1.0.0";
    private static final String ERROR_FALLBACK = "{\"error\":\"request failed\"}";
    /// The engine key the declarative consumer attaches under, as `/api/v1/streams/declarative-consumers`
    /// reports it ([TestArtifacts#streamEngineKey]): the blueprint-qualified key, not the bare alias,
    /// which matches nothing since #1041.
    private static final String SPREAD_EVENTS_STREAM = TestArtifacts.streamEngineKey(BLUEPRINT_ID, "spread-events");
    private static final String DECLARATIVE_CONSUMERS_PATH = "/api/v1/streams/declarative-consumers";

    /// The three streams the fixture slice declares, as the endpoint keys them.
    private static final List<String> DECLARED_STREAMS = List.of(TestArtifacts.streamEngineKey(BLUEPRINT_ID,
                                                                                               "consumer-events"),
                                                                 TestArtifacts.streamEngineKey(BLUEPRINT_ID,
                                                                                               "order-events"),
                                                                 SPREAD_EVENTS_STREAM);

    private static final Pattern COUNT_FIELD = Pattern.compile("\"count\"\\s*:\\s*(\\d+)");
    private static final Pattern ATTACHED_FIELD = Pattern.compile("\"attachedSubscriptions\"\\s*:\\s*(\\d+)");
    private static final Pattern OWNER_NODE_FIELD = Pattern.compile("\"ownerNode\"");

    /// One `partitionAssignments` row. Field order follows the record's component order, so consumer
    /// and owner can be compared per partition without a JSON parser.
    private static final Pattern ASSIGNMENT_ROW = Pattern.compile("\\{\"partition\":\\d+,\"consumerNode\":\"([^\"]+)\",\"ownerNode\":\"([^\"]+)\"\\}");

    /// Matches `unassignedPartitions` carrying at least one partition. The serializer omits empty
    /// collections, so a healthy response has no such field at all and this must never match.
    private static final Pattern UNASSIGNED_NONEMPTY = Pattern.compile("\"unassignedPartitions\":\\[\\d");

    private EmberCluster cluster;
    private final HttpOperations http = jdkHttpOperations();

    @BeforeAll
    void setUp() {
        var configProvider = ConfigurationProvider.builder()
                                                  .withSystemProperties("aether.")
                                                  .withEnvironment("AETHER_")
                                                  .build();

        cluster = emberCluster(NODES,
                               portBlock.cluster(),
                               portBlock.mgmt(),
                               portBlock.appHttp(),
                               "dcp",
                               Option.some(configProvider));
        LifecycleAwait.settled("cluster start in setUp()", cluster, cluster.start());
        await().atMost(WAIT_TIMEOUT).pollInterval(POLL_INTERVAL).until(() -> cluster.currentLeader()
                                                                                    .isPresent());
        await().atMost(WAIT_TIMEOUT).pollInterval(POLL_INTERVAL).until(this::allNodesHealthy);
        placeNonVacuously();
    }

    @AfterAll
    void tearDown() {
        if (cluster != null) {
            var leaderPort = cluster.getLeaderManagementPort().or(anyMgmtPort());

            httpDelete(leaderPort, "/api/v1/blueprints/" + BLUEPRINT_ID);
            LifecycleAwait.bestEffort("cluster stop in tearDown()", cluster, cluster.stop());
        }
    }

    /// Deploys and settles, then undeploys and redeploys while no spread-events owner lies outside the
    /// hosts — the co-located case that would make every assertion below vacuous. Bounded by
    /// [#MAX_PLACEMENT_ATTEMPTS]; non-vacuity is asserted AFTER the loop so an exhausted budget fails
    /// the whole class loudly rather than letting it pass for free.
    private void placeNonVacuously() {
        var attempt = 1;

        deployAndSettle();
        while (expectedForwarded() == 0 && attempt < MAX_PLACEMENT_ATTEMPTS) {
            undeployAndSettle();
            deployAndSettle();
            attempt++;
        }

        assertThat(expectedForwarded()).describedAs("after %d placement attempt(s) every spread-events owner %s still hosts the slice %s — "
                                                   + "the configuration under test was never reached",
                                                    attempt,
                                                    observedOwners(),
                                                    hostNodes())
                  .isGreaterThanOrEqualTo(1);
    }

    private void deployAndSettle() {
        deployConsumerSlice();
        await().atMost(WAIT_TIMEOUT)
             .pollInterval(POLL_INTERVAL)
             .failFast(this::failIfSliceFailed)
             .until(this::appHttpReady);
        await().atMost(WAIT_TIMEOUT)
             .pollInterval(POLL_INTERVAL)
             .failFast(this::failIfSliceFailed)
             .until(this::publishReady);
        awaitConverged();
    }

    private void undeployAndSettle() {
        var leaderPort = cluster.getLeaderManagementPort().or(anyMgmtPort());

        httpDelete(leaderPort, "/api/v1/blueprints/" + BLUEPRINT_ID);
        await().atMost(WAIT_TIMEOUT)
             .pollInterval(POLL_INTERVAL)
             .until(() -> hostNodes().isEmpty() && totalAttachedSubscriptions() == 0);
    }

    /// Spread-events partitions whose owner does not host the slice — the reads that must be forwarded.
    private long expectedForwarded() {
        var hosts = hostNodes();

        return observedOwners().stream()
                             .filter(owner -> !hosts.contains(owner))
                             .count();
    }

    /// True once EVERY node's deployment map names the same [#INSTANCES] ACTIVE hosts. The consumer
    /// assignment is computed per node from that node's own map (`StreamConsumerManager.candidateNodes`),
    /// and the three instances turn ACTIVE at different moments, so a node still seeing one or two
    /// candidates reports a different — equally valid for ITS inputs — assignment. Gating on one node's
    /// view (as [EmberCluster#slicesStatus] reads) or on the attachment total (7 for ANY candidate count)
    /// lets the shape assertions race that convergence; a run did exactly that, reporting 3 forwarded
    /// partitions against 2 owners outside the hosts.
    private boolean hostsAgreedOnEveryNode() {
        var views = cluster.allNodes()
                           .stream()
                           .map(node -> node.deploymentMap()
                                            .allDeployments()
                                            .stream()
                                            .filter(info -> info.artifact()
                                                                .equals(CONSUMER_SLICE))
                                            .flatMap(info -> info.instances()
                                                                 .stream())
                                            .filter(instance -> instance.state() == SliceState.ACTIVE)
                                            .map(instance -> instance.nodeId())
                                            .collect(Collectors.toSet()))
                           .distinct()
                           .toList();

        return views.size() == 1 && views.getFirst()
                                         .size() == INSTANCES;
    }

    /// Nodes with an ACTIVE instance of the consumer slice.
    private Set<String> hostNodes() {
        return cluster.slicesStatus()
                      .stream()
                      .filter(status -> status.artifact()
                                              .equals(CONSUMER_SLICE))
                      .flatMap(status -> status.instances()
                                               .stream())
                      .filter(instance -> "ACTIVE".equals(instance.state()))
                      .map(EmberCluster.SliceInstanceStatus::nodeId)
                      .collect(Collectors.toSet());
    }

    /// #1879: waits for [#clusterConverged], the one state from which a delivery count means anything.
    private void awaitConverged() {
        await().atMost(WAIT_TIMEOUT)
             .pollInterval(POLL_INTERVAL)
             .failFast(this::failIfSliceFailed)
             .until(this::clusterConverged);
    }

    /// #1879 — the ONE settled-state invariant every measurement here starts from, replacing the
    /// piecemeal gates (deployment-map agreement, attachment total, non-blank owners) that each let one more
    /// run start while the cluster was still moving. A consumer assignment is a function of membership: the
    /// leader's ring decides partition owners, owners decide assignees, and the committed assignment follows
    /// them. While any node's membership is still growing the assignment MOVES, and a move redelivers from
    /// the last committed cursor, which `guarantees.md` §4 allows (at-least-once across a move). So the
    /// state is converged only when ALL hold on EVERY node: (1) its membership view names all [#NODES]
    /// nodes; (2) the deployment map names the same [#INSTANCES] ACTIVE hosts; (3) it reports, for every
    /// spread-events partition, the owner the placement function gives over the FULL membership (an owner
    /// handoff still in flight reports the previous owner and fails this); (4) the endpoint's assignment
    /// rows agree across nodes and respect placement, and the node's attached subscriptions equal the rows
    /// naming it (attachment follows the COMMITTED assignment, the rows are computed, so equality is the
    /// committed state having caught up).
    private boolean clusterConverged() {
        var nodeIds = cluster.allNodes().stream().map(AetherNode::self).toList();

        return membershipConverged(nodeIds)
               && hostsAgreedOnEveryNode()
               && ownersConverged(nodeIds)
               && assignmentsConverged();
    }

    private boolean membershipConverged(List<NodeId> nodeIds) {
        return cluster.allNodes()
                      .stream()
                      .allMatch(node -> node.membershipView()
                                            .presentMembers()
                                            .containsAll(nodeIds));
    }

    private boolean ownersConverged(List<NodeId> nodeIds) {
        return IntStream.range(0, SPREAD_PARTITIONS).allMatch(partition -> ownerAgreedOnEveryNode(nodeIds, partition));
    }

    private boolean ownerAgreedOnEveryNode(List<NodeId> nodeIds, int partition) {
        var expected = ReplicaPlacement.place(SPREAD_EVENTS_STREAM, partition, nodeIds, 1).map(placement -> placement.owner()
                                                                                                                     .id());

        return expected.isPresent() && cluster.allNodes()
                                              .stream()
                                              .allMatch(node -> node.streamReadRouter()
                                                                    .replicaSnapshot(SPREAD_EVENTS_STREAM, partition)
                                                                    .ownerNodeId()
                                                                    .equals(expected));
    }

    private boolean assignmentsConverged() {
        var hosts = hostNodes();
        var bodies = mgmtPorts().stream().map(port -> httpGet(port, DECLARATIVE_CONSUMERS_PATH)).toList();

        return DECLARED_STREAMS.stream().allMatch(stream -> rowsAgreeAndRespectPlacement(bodies, stream, hosts)) && attachmentsFollowRows(bodies.getFirst());
    }

    private boolean rowsAgreeAndRespectPlacement(List<String> bodies, String stream, Set<String> hosts) {
        var views = bodies.stream().map(body -> rowsOf(body, stream)).distinct().toList();

        return views.size() == 1
               && !views.getFirst()
                        .isEmpty()
               && rowsRespectPlacement(views.getFirst(), hosts);
    }

    /// A row is `[consumer, owner]`: the consumer must host the slice, and must be the owner whenever the
    /// owner hosts it (otherwise it is the placement pick over the hosts, which every node computes alike).
    private static boolean rowsRespectPlacement(List<List<String>> rows, Set<String> hosts) {
        return rows.stream()
                   .allMatch(row -> hosts.contains(row.getFirst()) && (!hosts.contains(row.getLast()) || row.getFirst()
                                                                                                            .equals(row.getLast())));
    }

    private boolean attachmentsFollowRows(String referenceBody) {
        return cluster.status()
                      .nodes()
                      .stream()
                      .allMatch(node -> firstInt(ATTACHED_FIELD,
                                                 httpGet(node.mgmtPort(),
                                                         DECLARATIVE_CONSUMERS_PATH)) == rowsNaming(referenceBody,
                                                                                                    node.id()));
    }

    private static long rowsNaming(String body, String node) {
        return DECLARED_STREAMS.stream()
                               .flatMap(stream -> rowsOf(body, stream).stream())
                               .filter(row -> row.getFirst()
                                                 .equals(node))
                               .count();
    }

    private static List<List<String>> rowsOf(String body, String stream) {
        return ASSIGNMENT_ROW.matcher(consumerFragment(body, stream))
                             .results()
                             .map(row -> List.of(row.group(1),
                                                 row.group(2)))
                             .toList();
    }

    /// The configuration under test really is the one that used to deliver nothing. These assertions
    /// are what stop a co-located run from passing for free.
    @Nested
    class PlacementShape {
        @Test
        void placement_leavesMostPartitionOwnersWithoutTheSlice() {
            var hosts = hostNodes();

            assertThat(hosts).describedAs("the placement argument depends on exactly %d hosts on %d nodes",
                                          INSTANCES,
                                          NODES)
                      .hasSize(INSTANCES);
            var owners = observedOwners();
            var expectedForwarded = owners.stream().filter(owner -> !hosts.contains(owner)).count();

            assertThat(consumerNodes()).describedAs("every spread-events assignee must be a node hosting the slice")
                      .isSubsetOf(hosts);
            assertThat(forwardedPartitionCount()).describedAs("the cluster places spread-events owners at %s and the slice on %s, so exactly "
                                                             + "the partitions whose owner is not a host MUST be read through their owners — "
                                                             + "this is the case #488 could not express and the live cluster failed "
                                                             + "(endpoint assignment rows: %s)",
                                                              owners,
                                                              hosts,
                                                              assignmentRows())
                      .isEqualTo(expectedForwarded);
            // Independent of any placement function: the configuration under test is uncovered only if
            // at least one owner is not a host. Zero here would make every Delivery assertion vacuous.
            assertThat(expectedForwarded).describedAs("at least one spread-events owner must lack the slice, "
                                                     + "or this test is exercising the co-located case #488 already covers")
                      .isGreaterThanOrEqualTo(1);
        }

        @Test
        void declarativeConsumersEndpoint_namesConsumerAndOwnerForEveryPartition() {
            var fragment = spreadFragment();

            assertThat(OWNER_NODE_FIELD.matcher(fragment).results().count()).describedAs("an operator must be able to answer 'who consumes partition 3' from any node")
                      .isEqualTo(SPREAD_PARTITIONS);
        }

        /// The endpoint must not claim a gap that does not exist, and must not use its FAULT channel
        /// for routine forwarding — a non-empty `diagnostic` has to keep meaning "act on this".
        /// Asserted semantically rather than on a literal `"unassignedPartitions":[]`, because the
        /// serializer OMITS empty collections: the healthy shape is the field being absent.
        @Test
        void declarativeConsumersEndpoint_reportsNoUnassignedPartitions() {
            var fragment = spreadFragment();

            assertThat(UNASSIGNED_NONEMPTY.matcher(fragment).find()).describedAs("the slice IS active somewhere, so no partition may be reported as consumed by nobody")
                      .isFalse();
            assertThat(fragment).doesNotContain("NOT being consumed by anyone")
                      .doesNotContain("not being consumed YET")
                      .describedAs("forwarding is normal operation and must not occupy the fault channel")
                      .doesNotContain("forwarded to the owner");
        }
    }

    @Nested
    class Delivery {
        /// The headline #535 assertion: a default deployment delivers. Against the pre-fix runtime this
        /// stays at 0 forever for every partition whose owner lacks the slice.
        @Test
        void declaredConsumer_receivesEveryEvent_whenOwnersDoNotHostTheSlice() {
            awaitConverged();
            var baseline = settledSpreadReceived();

            publishSpreadBatch(EVENT_COUNT);
            await().atMost(DELIVERY_TIMEOUT)
                 .pollInterval(POLL_INTERVAL)
                 .untilAsserted(() -> assertThat(spreadReceived() - baseline).describedAs("every published event must arrive even though some owners cannot run the consumer")
                                                .isEqualTo(EVENT_COUNT));
        }

        /// Reading through an owner must not turn one event into several WHILE THE ASSIGNMENT IS STABLE. That
        /// condition is part of the claim: `guarantees.md` §4 is at-least-once across an assignee move, which
        /// redelivers from the last committed cursor, so a count above [#EVENT_COUNT] during a move is the
        /// documented guarantee, not a defect (#1879: the test used to start before membership converged and
        /// measured exactly that). The window therefore starts only from [#clusterConverged] and the
        /// assertion says when the premise itself was lost. The hold past several reconcile ticks is what
        /// catches a late second assignee, which a single sample would miss.
        @Test
        void declaredConsumer_deliversEachEventExactlyOnce_whileTheAssignmentIsStable() {
            awaitConverged();
            var baseline = settledSpreadReceived();

            publishSpreadBatch(EVENT_COUNT);
            await().atMost(DELIVERY_TIMEOUT)
                 .pollInterval(POLL_INTERVAL)
                 .untilAsserted(() -> assertThat(spreadReceived() - baseline).isEqualTo(EVENT_COUNT));
            sleep(Duration.ofSeconds(12));
            assertThat(clusterConverged()).describedAs("the assignment moved during the window; guarantees.md section 4 is at-least-once across a move, "
                                                      + "so exactly-once is only asserted while it is stable")
                      .isTrue();
            assertThat(spreadReceived() - baseline).describedAs("exactly one node is assigned per partition, and it stays the only one")
                      .isEqualTo(EVENT_COUNT);
        }
    }

    /// #1385 / #1879: an assignee that dies right after a burst must not leave the burst uncommitted. The partition's
    /// consumer commits its cursor within one checkpoint cadence of the last ack even when nothing else arrives, so the
    /// successor that reads the committed cursor redelivers only what lies past the last checkpoint. The batch is delivered
    /// and left quiet for several cadences, then the node holding the most partitions is killed (not gracefully); once the
    /// partitions are attached again, no event is delivered a second time. A property pin, not a RED: at rc5 the committed cursors
    /// already reach the partition heads in this topology on most runs (the path that commits the tail there is unverified), so
    /// it can pass before #1385 and fails only if the property is lost. Runs last: it removes a node from the shared cluster.
    @Nested
    @Order(Integer.MAX_VALUE)
    class AssigneeMove {
        private static final Duration QUIET_BEYOND_CADENCE = Duration.ofSeconds(8);
        /// Published in parallel so the whole burst lands inside one checkpoint cadence (1 s by default): only the first
        /// ack of each partition meets a stale clock, and the periodic trigger runs from acks alone.
        private static final int BURST_COUNT = 80;

        @Test
        void declaredConsumer_assigneeMove_redeliversOnlyPastLastCheckpoint() {
            awaitConverged();
            var baseline = settledSpreadReceived();

            sleep(QUIET_BEYOND_CADENCE);
            publishSpreadBurst(BURST_COUNT);
            await().atMost(DELIVERY_TIMEOUT)
                 .pollInterval(POLL_INTERVAL)
                 .untilAsserted(() -> assertThat(spreadReceived() - baseline).isEqualTo(BURST_COUNT));
            sleep(QUIET_BEYOND_CADENCE);
            var victim = busiestNonLeaderAssignee();
            var receivedBefore = receivedByHost();

            assertThat(receivedBefore.get(victim)).describedAs("the victim consumed part of the batch, or the test proves nothing")
                      .isGreaterThanOrEqualTo(2);
            // Cut the victim off first: Ember's in-JVM kill still closes the node, and the close flushes the final cursor, which
            // would commit the tail of the burst on its way out and hide exactly the gap under test. A crashed machine does not.
            LifecycleAwait.nodeBestEffort("blackhole assignee " + victim
                                         + " in declaredConsumer_assigneeMove_redeliversOnlyPastLastCheckpoint()",
                                          cluster,
                                          cluster.blackhole(victim));
            sleep(Duration.ofSeconds(1));
            LifecycleAwait.nodeBestEffort("kill assignee " + victim
                                         + " in declaredConsumer_assigneeMove_redeliversOnlyPastLastCheckpoint()",
                                          cluster,
                                          cluster.killNode(victim, false));
            await().atMost(WAIT_TIMEOUT)
                 .pollInterval(POLL_INTERVAL)
                 .until(() -> !hostNodes().contains(victim) && totalAttachedSubscriptions() == EXPECTED_ATTACHMENTS);
            var survivorsBefore = receivedBefore.entrySet()
                                                .stream()
                                                .filter(entry -> !entry.getKey()
                                                                       .equals(victim))
                                                .mapToInt(Map.Entry::getValue)
                                                .sum();
            // Sampled over a COMPLETE host set only: Ember's slice status is one arbitrary node's view, and the replacement
            // node that heals the cluster after the kill joins with an empty view for a while. A bare hostNodes() then
            // drops every host from the sum, which reads as -N "redelivered" events (#3099).
            var survivors = receivedBefore.keySet()
                                          .stream()
                                          .filter(node -> !node.equals(victim))
                                          .collect(Collectors.toSet());

            await().atMost(WAIT_TIMEOUT)
                 .pollInterval(POLL_INTERVAL)
                 .until(() -> spreadReceivedOnCompleteHostSet(survivors) >= survivorsBefore);
            settledOnCompleteHostSet(survivors);
            sleep(Duration.ofSeconds(12));
            assertThat(completeHostSetCount(survivors) - survivorsBefore).describedAs("events delivered again after the assignee %s died: the cursor committed within one cadence of "
                                                                                     + "the last ack, so nothing lies past the last checkpoint",
                                                                                      victim)
                      .isZero();
        }

        /// The delivered count summed over the complete set of hosting instances, or -1 while that set is not complete:
        /// the status view lacks one of the `required` survivors or shows fewer than `INSTANCES` hosts (the replacement
        /// node has not synced its view yet), or any host's counter read failed (a failed read answers 0, which would
        /// undercount). The host set and every read come from one pass, so a host cannot vanish between them.
        private int spreadReceivedOnCompleteHostSet(Set<String> required) {
            var hosts = hostNodes();

            return hosts.containsAll(required) && hosts.size() == INSTANCES
                   ? sumOfCountsOrIncomplete(hosts)
                   : -1;
        }

        private int sumOfCountsOrIncomplete(Set<String> hosts) {
            var counts = hostAppPorts(hosts).stream()
                                     .map(port -> httpPost(port, "/api/stream-consumer/received-spread", "{}"))
                                     .map(COUNT_FIELD::matcher)
                                     .toList();

            return counts.stream()
                         .allMatch(Matcher::find)
                   ? counts.stream()
                           .mapToInt(matcher -> Integer.parseInt(matcher.group(1)))
                           .sum()
                   : -1;
        }

        /// The first complete-host-set count that can be taken.
        private int completeHostSetCount(Set<String> required) {
            var sample = new AtomicInteger(-1);

            await().atMost(WAIT_TIMEOUT)
                 .pollInterval(POLL_INTERVAL)
                 .until(() -> sample.updateAndGet(previous -> spreadReceivedOnCompleteHostSet(required)) >= 0);

            return sample.get();
        }

        /// The complete-host-set count once two consecutive samples agree.
        private void settledOnCompleteHostSet(Set<String> required) {
            var lastSample = new AtomicInteger(-2);

            await().atMost(DELIVERY_TIMEOUT)
                 .pollInterval(POLL_INTERVAL)
                 .until(() -> isRepeatCompleteSample(lastSample,
                                                     spreadReceivedOnCompleteHostSet(required)));
        }

        private static boolean isRepeatCompleteSample(AtomicInteger lastSample, int current) {
            return current >= 0 && lastSample.getAndSet(current) == current;
        }

        /// The hosting node that is not the leader and is the assignee of the most spread-events partitions.
        private String busiestNonLeaderAssignee() {
            var leader = cluster.currentLeader().or("");

            return ASSIGNMENT_ROW.matcher(spreadFragment())
                                 .results()
                                 .map(match -> match.group(1))
                                 .filter(node -> !node.equals(leader))
                                 .collect(Collectors.groupingBy(node -> node,
                                                                Collectors.counting()))
                                 .entrySet()
                                 .stream()
                                 .max(Map.Entry.comparingByValue())
                                 .map(Map.Entry::getKey)
                                 .orElseThrow(() -> new AssertionError("no non-leader node is assigned a spread-events partition"));
        }

        /// What each hosting node's slice instance has received so far.
        private Map<String, Integer> receivedByHost() {
            var hosts = hostNodes();

            return cluster.status()
                          .nodes()
                          .stream()
                          .filter(node -> hosts.contains(node.id()))
                          .collect(Collectors.toMap(EmberCluster.NodeStatus::id,
                                                    node -> firstInt(COUNT_FIELD,
                                                                     httpPost(portBlock.appHttp() + node.mgmtPort() - portBlock.mgmt(),
                                                                              "/api/stream-consumer/received-spread",
                                                                              "{}"))));
        }
    }

    // --- publish / receive ---------------------------------------------------
    private void publishSpreadBurst(int count) {
        try (var publishers = Executors.newFixedThreadPool(BURST_PUBLISHERS)) {
            var published = IntStream.range(0, count)
                                     .mapToObj(i -> publishers.submit(() -> httpPost(appPort(),
                                                                                     "/api/stream-consumer/publish-spread",
                                                                                     "{\"payload\":\"burst-" + i + "\"}")))
                                     .toList();

            published.forEach(response -> assertThat(bodyOf(response)).describedAs("publish must succeed — it write-forwards to each partition owner")
                                                    .contains("published"));
        }
    }

    private static String bodyOf(Future<String> response) {
        try {
            return response.get();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();

            return ERROR_FALLBACK;
        } catch (ExecutionException e) {
            return ERROR_FALLBACK;
        }
    }

    private void publishSpreadBatch(int count) {
        for (var i = 0; i < count; i++) {
            var response = httpPost(appPort(),
                                    "/api/stream-consumer/publish-spread",
                                    "{\"payload\":\"spread-" + i + "\"}");

            assertThat(response).describedAs("publish must succeed — it write-forwards to each partition owner")
                      .contains("published");
        }
    }

    /// Deliveries recorded by the slice, summed over its three instances. Each instance keeps its own
    /// queue, so the read goes to the app-HTTP port of each HOSTING node, where dispatch is local-first
    /// (`AppHttpServer`) and therefore answers from that node's own instance. Reading every port instead
    /// would count a non-host's forwarded answer on top of the host's own (the one-instance version of
    /// this test hit exactly that — 125 for 25 published); the max over ports, which that version used,
    /// would undercount now that three instances each hold a share.
    private int spreadReceived() {
        return hostAppPorts().stream()
                           .map(port -> httpPost(port, "/api/stream-consumer/received-spread", "{}"))
                           .mapToInt(body -> firstInt(COUNT_FIELD, body))
                           .sum();
    }

    /// App-HTTP port of every hosting node. Ember assigns each node one slot and derives both ports from
    /// it, so the app port is the management port shifted by the base difference.
    private List<Integer> hostAppPorts() {
        return hostAppPorts(hostNodes());
    }

    private List<Integer> hostAppPorts(Set<String> hosts) {
        return cluster.status()
                      .nodes()
                      .stream()
                      .filter(node -> hosts.contains(node.id()))
                      .map(node -> portBlock.appHttp() + node.mgmtPort() - portBlock.mgmt())
                      .toList();
    }

    /// The delivered count once it has stopped moving — two consecutive samples equal. A baseline
    /// captured while a previous test's delivery is still in flight makes the next exact-count
    /// assertion off by one, which reads exactly like a duplicate-delivery bug.
    private int settledSpreadReceived() {
        var lastSample = new AtomicInteger(-1);

        await().atMost(DELIVERY_TIMEOUT)
             .pollInterval(POLL_INTERVAL)
             .until(() -> isRepeatSample(lastSample,
                                         spreadReceived()));

        return lastSample.get();
    }

    private static boolean isRepeatSample(AtomicInteger lastSample, int current) {
        return lastSample.getAndSet(current) == current;
    }

    private int totalAttachedSubscriptions() {
        return mgmtPorts().stream()
                        .map(port -> httpGet(port, "/api/v1/streams/declarative-consumers"))
                        .mapToInt(body -> firstInt(ATTACHED_FIELD, body))
                        .sum();
    }

    /// The owner of every spread-events partition as the CLUSTER reports it: the owner-authoritative
    /// in-JVM `StreamReadRouter.replicaSnapshot` (the node answering `servedByOwner`), scanned across
    /// all nodes as [AbstractMultiPartitionStream#ownerView] does. This is the expectation's source on
    /// purpose — an owner list recomputed with the placement hash, or copied from its output, could
    /// only agree with itself. The assignment rows the endpoint reports come from a different read path
    /// (`StreamConsumerManager`'s `ownership.ownerOf`), so the two can disagree, which is what makes
    /// the equality below a check rather than a restatement.
    private List<String> observedOwners() {
        var owners = IntStream.range(0, SPREAD_PARTITIONS).mapToObj(this::observedOwner).toList();

        assertThat(owners).describedAs("every spread-events partition must have an owner-authoritative view (%s)",
                                       owners)
                  .allSatisfy(owner -> assertThat(owner).isNotBlank());

        return owners;
    }

    /// The owner named by the node that answers `servedByOwner` for the partition, or blank when no
    /// node does (the bootstrap window, or a lookup under a spelling the ring is not keyed by).
    private String observedOwner(int partition) {
        return cluster.allNodes()
                      .stream()
                      .map(node -> node.streamReadRouter()
                                       .replicaSnapshot(SPREAD_EVENTS_STREAM, partition))
                      .filter(ReplicaSetView::servedByOwner)
                      .findFirst()
                      .flatMap(view -> view.ownerNodeId()
                                           .toOptional())
                      .orElse("");
    }

    /// The distinct nodes the spread-events partitions are assigned to, as the endpoint reports them.
    private List<String> consumerNodes() {
        return ASSIGNMENT_ROW.matcher(spreadFragment())
                             .results()
                             .map(match -> match.group(1))
                             .distinct()
                             .toList();
    }

    /// The endpoint's `partitionAssignments` rows, verbatim, so a red run carries its own picture.
    private List<String> assignmentRows() {
        return ASSIGNMENT_ROW.matcher(spreadFragment())
                             .results()
                             .map(MatchResult::group)
                             .toList();
    }

    /// Partitions of spread-events whose assigned consumer is NOT the owner — i.e. whose reads are
    /// forwarded. Counted off the endpoint's own assignment map rather than a log line, so the
    /// placement is asserted structurally.
    private long forwardedPartitionCount() {
        return ASSIGNMENT_ROW.matcher(spreadFragment())
                             .results()
                             .filter(match -> !match.group(1)
                                                    .equals(match.group(2)))
                             .count();
    }

    /// The spread-events consumer as the node HOSTING the slice sees it. Every node computes the same
    /// assignment, but only the host can report `sliceDeployedLocally` and the forwarding diagnostic.
    private String spreadFragment() {
        return mgmtPorts().stream()
                        .map(port -> consumerFragment(httpGet(port, "/api/v1/streams/declarative-consumers"),
                                                      SPREAD_EVENTS_STREAM))
                        .filter(fragment -> fragment.contains("\"sliceDeployedLocally\":true"))
                        .findFirst()
                        .orElseThrow(() -> new AssertionError("No node reports hosting the declarative consumer slice"));
    }

    /// The slice of the declarative-consumers JSON describing one stream. Substring-scoped rather than
    /// parsed: the response carries one object per declared consumer and a whole-body `contains` would
    /// happily match a field belonging to another stream.
    private static String consumerFragment(String body, String stream) {
        return Arrays.stream(body.split("\\{\"stream\":\""))
                     .filter(fragment -> fragment.startsWith(stream + "\""))
                     .findFirst()
                     .orElse("");
    }

    private static int firstInt(Pattern pattern, String body) {
        var matcher = pattern.matcher(body);

        return matcher.find()
               ? Integer.parseInt(matcher.group(1))
               : 0;
    }

    // --- deployment + readiness ---------------------------------------------
    private void deployConsumerSlice() {
        var blueprint = """
            id = "%s"

            [[slices]]
            artifact = "%s"
            instances = %d
            """.formatted(BLUEPRINT_ID, CONSUMER_SLICE, INSTANCES);
        var leaderPort = cluster.getLeaderManagementPort().or(anyMgmtPort());
        var response = httpPostToml(leaderPort, "/api/v1/blueprints", blueprint);

        assertThat(response).describedAs("placement-restricted consumer slice deployment")
                  .doesNotContain("\"error\"")
                  .contains("\"status\":\"applied\"");
    }

    private boolean appHttpReady() {
        var ports = cluster.getAvailableAppHttpPorts();

        if (ports.isEmpty()) {
            return false;
        }

        var body = httpPost(ports.getFirst(), "/api/stream-consumer/received-spread", "{}");

        return ! body.contains("\"error\"") && body.contains("count");
    }

    private boolean publishReady() {
        var ports = cluster.getAvailableAppHttpPorts();

        if (ports.isEmpty()) {
            return false;
        }

        var response = httpPost(ports.getFirst(), "/api/stream-consumer/publish-spread", "{\"payload\":\"__warmup__\"}");

        return ! response.contains("\"error\"") && response.contains("published");
    }

    private void failIfSliceFailed() {
        var failed = cluster.slicesStatus()
                            .stream()
                            .anyMatch(status -> status.artifact()
                                                      .equals(CONSUMER_SLICE) && status.state()
                                                                                       .equals("FAILED"));

        if (failed) {
            throw new AssertionError("Declarative-consumer slice deployment FAILED: " + CONSUMER_SLICE);
        }
    }

    private int appPort() {
        return cluster.getAvailableAppHttpPorts()
                      .stream()
                      .findFirst()
                      .orElseThrow(() -> new AssertionError("No app-http route is ready"));
    }

    private List<Integer> mgmtPorts() {
        return cluster.status()
                      .nodes()
                      .stream()
                      .map(node -> node.mgmtPort())
                      .toList();
    }

    private int anyMgmtPort() {
        return cluster.status()
                      .nodes()
                      .getFirst()
                      .mgmtPort();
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
                   .map(response -> response.statusCode() == 200 && response.body()
                                                                            .contains("\"quorum\":true"))
                   .or(false);
    }

    private static void sleep(Duration duration) {
        Pause.pause(duration);
    }

    // --- HTTP ----------------------------------------------------------------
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

    private String httpGet(int port, String path) {
        var request = HttpRequest.newBuilder()
                                 .uri(URI.create("http://localhost:" + port + path))
                                 .GET()
                                 .timeout(Duration.ofSeconds(10))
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
