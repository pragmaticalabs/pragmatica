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
import java.util.function.Supplier;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import org.pragmatica.aether.ember.EmberCluster;
import org.pragmatica.config.ConfigurationProvider;
import org.pragmatica.http.HttpOperations;
import org.pragmatica.http.HttpResult;
import org.pragmatica.lang.Option;
import org.pragmatica.testing.Pause;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;

import static org.pragmatica.aether.ember.EmberCluster.emberCluster;
import static org.pragmatica.http.JdkHttpOperations.jdkHttpOperations;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;


/// #488 — the declarative `[streams.X]` consumer actually receives published events.
///
/// Before this wiring, `NodeDeploymentState` wrote a `StreamRegistrationKey` on every deployment and
/// NOTHING read it back: a slice could declare `@ResourceQualifier(type = StreamSubscriber.class)`
/// and silently receive nothing forever. This test is the end-to-end proof that it now receives.
///
/// **Non-vacuity.** The fixture slice records deliveries into an in-memory queue reported by
/// `POST /api/stream-consumer/received`, and `onConsumerEvent` is deliberately ABSENT from the
/// fixture's `routes.toml` — nothing but the framework's delivery path can invoke it. Against the
/// pre-fix runtime this suite fails on the first assertion with `received == 0`, because there is no
/// delivery loop at all. If it ever passes without a delivery loop, the fixture is broken, not the
/// runtime.
///
/// **The gating discriminator.** `test-stream-consumer` declares `partitions = 1`, and the blueprint
/// deploys the slice to every node. Exactly ONE node is the HRW owner of that single partition, so a
/// correctly gated consumer delivers each event exactly once CLUSTER-WIDE. An ungated implementation —
/// one that consumed wherever the ring happens to be materialized — would deliver each event once per
/// replica, and the total would be a multiple of the published count. Asserting the exact total is
/// therefore simultaneously a delivery proof and a duplication proof.
///
/// **Honest scope.** Forge is a single-JVM Ember cluster: this proves dispatch, ownership gating,
/// registration-driven attach, and the observability surface. It does NOT prove cross-node owner
/// failover or cursor resume across a real node death — that needs the cluster harness.
///
/// **Two streams, two mechanisms.** `streams.consumer-events` is `String`-typed and carries the #488
/// proof. `streams.order-events` is `OrderPlaced`-typed — an application-defined record — and carries
/// the #526 proof: until stream resources were provisioned with the deployed SLICE's codec instead of
/// the node-wide one, publishing it threw "No codec registered for class" before routing was even
/// reached. The two are deliberately independent so a regression in either cannot mask the other.
///
/// **A third stream, deployed here at full coverage.** The fixture also carries the five-partition
/// `streams.spread-events` added for #535. This suite runs it with the slice on EVERY node, so each
/// partition's owner is itself a candidate and owner-preference keeps every read local — that is the
/// control. [DeclarativeConsumerPlacementTest] deploys the SAME stream at `instances = 3` (the #1495 floor) on
/// seven nodes, where some owners cannot run the consumer and their reads must be forwarded. Having both means a change that fixes
/// the uncovered case by breaking the co-located one cannot pass. `setUp` therefore waits until every
/// node reports every partition consumed by its owner: instances reach ACTIVE seconds apart, and until
/// the last one does the manager legitimately hands its partitions to a node that IS active.
@Tag("Heavy")
@Execution(ExecutionMode.SAME_THREAD)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class DeclarativeStreamConsumerTest {
    private final ForgePorts portBlock = ForgePorts.forgePorts();

    private static final int NODES = 5;
    private static final int INSTANCES = 5;
    private static final int EVENT_COUNT = 30;
    private static final int ORDER_COUNT = 10;
    /// Attachments expected cluster-wide once settled: one partition each for consumer-events and
    /// order-events, plus the five of spread-events. With the slice on EVERY node each partition's own
    /// owner is a candidate, so owner-preference assigns every partition to its owner and the total is
    /// the stream's partition count summed — never more, which is what a duplicate attach looks like.
    private static final int EXPECTED_ATTACHMENTS = 7;
    private static final Duration WAIT_TIMEOUT = Duration.ofSeconds(240);
    private static final Duration DELIVERY_TIMEOUT = Duration.ofSeconds(90);
    private static final Duration POLL_INTERVAL = Duration.ofMillis(500);
    private static final String CONSUMER_SLICE = TestArtifacts.STREAM_CONSUMER_SLICE;
    private static final String BLUEPRINT_ID = "forge.test:declarative-consumer:1.0.0";
    private static final String ERROR_FALLBACK = "{\"error\":\"request failed\"}";

    /// The engine keys the declarative consumers register and attach under — and so the `stream` field
    /// `/api/v1/streams/declarative-consumers` reports ([TestArtifacts#streamEngineKey]): the
    /// blueprint-qualified key, not the bare `[streams.X]` alias, which matches nothing since #1041.
    private static final String CONSUMER_EVENTS_STREAM = TestArtifacts.streamEngineKey(BLUEPRINT_ID, "consumer-events");

    private static final String ORDER_EVENTS_STREAM = TestArtifacts.streamEngineKey(BLUEPRINT_ID, "order-events");
    private static final String SPREAD_EVENTS_STREAM = TestArtifacts.streamEngineKey(BLUEPRINT_ID, "spread-events");
    private static final Pattern COUNT_FIELD = Pattern.compile("\"count\"\\s*:\\s*(\\d+)");
    private static final Pattern ATTACHED_FIELD = Pattern.compile("\"attachedSubscriptions\"\\s*:\\s*(\\d+)");

    /// One `partitionAssignments` row. Field order follows the record's component order, as
    /// [DeclarativeConsumerPlacementTest] relies on too; a partition nobody consumes has no
    /// `consumerNode` field and is deliberately not matched.
    private static final Pattern ASSIGNMENT_ROW = Pattern.compile("\\{\"partition\":(\\d+),\"consumerNode\":\"([^\"]*)\",\"ownerNode\":\"([^\"]*)\"\\}");

    private static final Pattern CONFIG_SECTION = Pattern.compile("\"configSection\":\"streams\\.([a-z-]+)\"");

    private EmberCluster cluster;
    private final HttpOperations http = jdkHttpOperations();

    @BeforeAll
    void setUp() {
        // Resource provisioning (StreamPublisher / the [streams.X] declaration) is gated on a
        // ConfigurationProvider being present; without it the node installs a no-op facade and every
        // resource-backed slice fails to load. Mirrors ForgeServer.buildConfigurationProvider.
        var configProvider = ConfigurationProvider.builder()
                                                  .withSystemProperties("aether.")
                                                  .withEnvironment("AETHER_")
                                                  .build();

        cluster = emberCluster(NODES,
                               portBlock.cluster(),
                               portBlock.mgmt(),
                               portBlock.appHttp(),
                               "dsc",
                               Option.some(configProvider));
        LifecycleAwait.settled("cluster start in setUp()", cluster, cluster.start());
        await().atMost(WAIT_TIMEOUT).pollInterval(POLL_INTERVAL).until(() -> cluster.currentLeader()
                                                                                    .isPresent());
        await().atMost(WAIT_TIMEOUT).pollInterval(POLL_INTERVAL).until(this::allNodesHealthy);
        deployConsumerSlice();
        await().atMost(WAIT_TIMEOUT)
             .pollInterval(POLL_INTERVAL)
             .failFast(this::failIfSliceFailed)
             .until(this::appHttpReady);
        // A publish can land before the partition owner has materialized its ring, so gate on a real
        // publish succeeding before any test runs.
        await().atMost(WAIT_TIMEOUT)
             .pollInterval(POLL_INTERVAL)
             .failFast(this::failIfSliceFailed)
             .until(this::publishReady);
        // The consumer attaches on the manager's ownership tick, which is independent of publish
        // readiness — gate on the registration actually having produced a subscription somewhere.
        await().atMost(WAIT_TIMEOUT)
             .pollInterval(POLL_INTERVAL)
             .failFast(this::failIfSliceFailed)
             .until(() -> totalAttachedSubscriptions() > 0);
        // Gate on EACH stream separately. A subscription attaches at the stream TAIL, so an event
        // published before its consumer attached is skipped, not queued — and with two streams the
        // aggregate gate above is satisfied by whichever attaches first. Waiting per stream is what
        // makes the delivery assertions measure delivery rather than attach timing.
        await().atMost(WAIT_TIMEOUT)
             .pollInterval(POLL_INTERVAL)
             .failFast(this::failIfSliceFailed)
             .until(() -> consumerAttachedFor(CONSUMER_EVENTS_STREAM)
                          && consumerAttachedFor(ORDER_EVENTS_STREAM)
                          && consumerAttachedFor(SPREAD_EVENTS_STREAM));
        // Gate on the configuration this suite claims to test: every partition consumed BY ITS OWNER,
        // on every node's view. The manager assigns a partition to a non-owner whenever its owner is not
        // yet ACTIVE (rule 2, the #535 forwarded path), and instances reach ACTIVE seconds apart — so the
        // per-stream gate above is satisfied by a temporary assignee. Measured 2026-09-14: in 4 of 7 local
        // runs one or two nodes were still ACTIVATING/ROUTING when the first test ran, and the Heavy run
        // at 683b9dd7a delivered every order TWICE because the late owner attached while the temporary
        // assignee never let go. The co-located case cannot be asserted before it exists; the forwarded
        // case is [DeclarativeConsumerPlacementTest]'s to assert, not this suite's to stumble into.
        await().atMost(WAIT_TIMEOUT)
             .pollInterval(POLL_INTERVAL)
             .failFast(this::failIfSliceFailed)
             .untilAsserted(() -> assertThat(everyPartitionConsumedByItsOwner()).describedAs("every partition must be consumed by its own owner on every node's view before the "
                                                                                            + "co-located suite starts; per-node assignments: %s",
                                                                                             assignmentReport())
                                            .isTrue());
    }

    @AfterAll
    void tearDown() {
        if (cluster != null) {
            var leaderPort = cluster.getLeaderManagementPort().or(anyMgmtPort());

            httpDelete(leaderPort, "/api/v1/blueprints/" + BLUEPRINT_ID);
            LifecycleAwait.bestEffort("cluster stop in tearDown()", cluster, cluster.stop());
        }
    }

    @Nested
    class Delivery {
        /// The headline #488 assertion, stated as the guarantee actually promises it: every published
        /// payload arrives AT LEAST once.
        ///
        /// Coverage over DISTINCT payloads is the property that matters and the previous
        /// count-delta assertion did not even check it — 30 arrivals could have been 29 distinct plus
        /// one duplicate, i.e. a silent loss. Counted by this test's own payload prefix, so a
        /// `__warmup__` publish or a sibling test's events cannot be miscounted as this test's.
        @Test
        void declaredConsumer_receivesPublishedEvents_withoutAnyExplicitSubscribe() {
            publishBatch("first-batch", EVENT_COUNT);
            await().atMost(DELIVERY_TIMEOUT)
                 .pollInterval(POLL_INTERVAL)
                 .untilAsserted(() -> assertThat(distinctReceivedMatching("first-batch")).describedAs("every published event must arrive at least once — before #488 this stayed at 0 forever")
                                                .isEqualTo(EVENT_COUNT));
        }

        /// The duplication sensor, and the reason the count assertion stays EXACT.
        ///
        /// At-least-once permits duplicates under handler retry, an assignment move, or checkpoint
        /// resume — none of which occur in a clean forge run, so the observed count here is exactly the
        /// published count and a change that makes duplication routine fails this test. A bare
        /// `>= EVENT_COUNT` would pass on 5x delivery, which is precisely the regression worth
        /// catching. If this ever fails HIGH, read the delta as the duplicate count, not as a bug in
        /// the assertion.
        @Test
        void declaredConsumer_deliversEachEventExactlyOnceClusterWide() {
            publishBatch("once-batch", EVENT_COUNT);
            await().atMost(DELIVERY_TIMEOUT)
                 .pollInterval(POLL_INTERVAL)
                 .untilAsserted(() -> assertThat(distinctReceivedMatching("once-batch")).isEqualTo(EVENT_COUNT));
            // Hold past several reconcile ticks: a second node attaching late would push the total above
            // EVENT_COUNT, which a single sampled assertion would miss.
            sleep(Duration.ofSeconds(12));
            assertThat(receivedMatching("once-batch")).describedAs("no duplicate observed — exactly one node is assigned, and it stays the only one; "
                                                                  + "per-node assignments: %s",
                                                                   assignmentReport())
                      .isEqualTo(EVENT_COUNT);
        }
    }

    @Nested
    class Observability {
        /// The operator surface must agree with reality: one attached subscription per PARTITION of
        /// each declared consumer's stream. With the slice on every node, owner-preference puts each
        /// partition on its own owner — never more, which is what a duplicate attach would look like.
        @Test
        void declarativeConsumersEndpoint_reportsOneAttachedSubscriptionPerPartition() {
            assertThat(totalAttachedSubscriptions()).describedAs("one partition each for consumer-events and order-events, five for spread-events; "
                                                                + "per-node assignments: %s",
                                                                 assignmentReport())
                      .isEqualTo(EXPECTED_ATTACHMENTS);
        }

        /// Every node knows the declaration (it is cluster-wide KV), and the endpoint answers on all of
        /// them — the non-owning nodes truthfully report zero assigned partitions rather than nothing.
        @Test
        void declarativeConsumersEndpoint_answersOnEveryNode_namingStreamAndMethod() {
            var bodies = mgmtPorts().stream()
                                  .map(port -> httpGet(port, "/api/v1/streams/declarative-consumers"))
                                  .toList();

            assertThat(bodies).allSatisfy(body -> {
                assertThat(body).doesNotContain("\"error\"");
                assertThat(body).contains("consumer-events");
                assertThat(body).contains("onConsumerEvent");
            });
        }

        /// #526 surface: the event type here IS publishable (String is in the node codec), so the
        /// endpoint must say so rather than warning spuriously.
        @Test
        void declarativeConsumersEndpoint_reportsEventTypePublishable_forStringEvents() {
            var body = httpGet(ownerMgmtPort(), "/api/v1/streams/declarative-consumers");

            assertThat(body).contains("\"eventTypePublishable\":true");
            assertThat(body).contains("java.lang.String");
        }
    }

    /// #526 — an APPLICATION-DEFINED record survives the full stream round trip.
    ///
    /// Every other stream fixture in the corpus is `String`-typed, a type the node-wide codec already
    /// knows, which is exactly why nothing caught the defect. `OrderPlaced` is known only to the
    /// slice's own codec, so these assertions fail against the pre-fix runtime at the PUBLISH call
    /// with "No codec registered for class" — before delivery is ever reached.
    @Nested
    class ApplicationTypedDelivery {
        /// The headline #526 assertion: publishing an app-defined record succeeds at all.
        @Test
        void publishOrder_succeeds_forApplicationDefinedEventType() {
            var response = httpPost(appPort(),
                                    "/api/stream-consumer/publish-order",
                                    "{\"orderId\":\"order-probe\",\"customer\":\"acme\",\"amount\":7}");

            assertThat(response).describedAs("app-typed publish must succeed — before #526 this threw "
                                            + "'No codec registered for class' because the publisher held the node codec")
                      .doesNotContain("\"error\"")
                      .contains("published");
        }

        /// Both ends of the stream must resolve the slice codec: the publisher to ENCODE the record
        /// and the consumer's reader to DECODE it. Delivery proves both halves at once.
        @Test
        void declaredConsumer_receivesApplicationTypedEvents_endToEnd() {
            var prefix = "round-trip-";
            var expected = java.util.stream.IntStream.range(0, ORDER_COUNT).mapToObj(index -> prefix + index).toList();

            publishOrderBatch(prefix, ORDER_COUNT);
            await().atMost(DELIVERY_TIMEOUT)
                 .pollInterval(POLL_INTERVAL)
                 .untilAsserted(() -> assertThat(receivedOrderIds(prefix)).describedAs("every app-typed event must round-trip through the slice codec; "
                                                                                      + "per-node assignments: %s",
                                                                                       assignmentReport())
                                                .containsExactlyInAnyOrderElementsOf(expected));
        }

        /// The record's fields must survive encode/decode intact — delivery of a corrupted or
        /// default-constructed value would still satisfy a bare count assertion.
        @Test
        void declaredConsumer_preservesEveryRecordComponent_throughTheStream() {
            publishOrderBatch(ORDER_COUNT);
            await().atMost(DELIVERY_TIMEOUT)
                 .pollInterval(POLL_INTERVAL)
                 .untilAsserted(() -> assertThat(receivedOrdersBody()).describedAs("the decoded record must carry the published field values, not defaults")
                                                .contains("\"orderId\":\"order-0\"")
                                                .contains("\"customer\":\"customer-0\"")
                                                .contains("\"amount\":100"));
        }

        /// The operator surface must stop warning about app types now that they genuinely publish.
        @Test
        void declarativeConsumersEndpoint_reportsEventTypePublishable_forApplicationType() {
            var fragments = mgmtPorts().stream()
                                     .map(port -> consumerFragment(httpGet(port, "/api/v1/streams/declarative-consumers"),
                                                                   ORDER_EVENTS_STREAM))
                                     .filter(fragment -> !fragment.isEmpty())
                                     .toList();

            assertThat(fragments).describedAs("every node knows the app-typed declaration — it is cluster-wide KV")
                      .isNotEmpty();
            assertThat(fragments).allSatisfy(fragment -> {
                assertThat(fragment).describedAs("the slice's own codec registers OrderPlaced, so it IS publishable")
                          .contains("\"eventTypePublishable\":true");
                assertThat(fragment).doesNotContain("cannot be PUBLISHED");
            });
        }
    }

    // --- publish / receive ---------------------------------------------------
    private void publishBatch(String prefix, int count) {
        for (var i = 0; i < count; i++) {
            var response = httpPost(appPort(),
                                    "/api/stream-consumer/publish",
                                    "{\"payload\":\"" + prefix + "-" + i + "\"}");

            assertThat(response).describedAs("publish must succeed").contains("published");
        }
    }

    /// How many events carrying `prefix` the slice instances received in total, cluster-wide —
    /// DUPLICATES INCLUDED. Compared against the distinct count, this is what bounds duplication.
    private int receivedMatching(String prefix) {
        return cluster.getAvailableAppHttpPorts()
                      .stream()
                      .map(port -> httpPost(port, "/api/stream-consumer/received", "{}"))
                      .mapToInt(body -> countOccurrences(body, "\"" + prefix + "-"))
                      .sum();
    }

    /// How many DISTINCT payloads carrying `prefix` arrived. This is the at-least-once guarantee
    /// itself: a duplicate cannot inflate it, so it cannot mask a lost event the way a raw arrival
    /// count can.
    private int distinctReceivedMatching(String prefix) {
        var pattern = Pattern.compile("\"(" + Pattern.quote(prefix) + "-\\d+)\"");

        return (int) cluster.getAvailableAppHttpPorts()
                            .stream()
                            .map(port -> httpPost(port, "/api/stream-consumer/received", "{}"))
                            .flatMap(body -> pattern.matcher(body)
                                                    .results())
                            .map(match -> match.group(1))
                            .distinct()
                            .count();
    }

    private static int countOccurrences(String body, String needle) {
        var count = 0;
        var index = body.indexOf(needle);

        while (index >= 0) {
            count++;
            index = body.indexOf(needle, index + needle.length());
        }

        return count;
    }

    private void publishOrderBatch(int count) {
        publishOrderBatch("order-", count);
    }

    private void publishOrderBatch(String prefix, int count) {
        for (var i = 0; i < count; i++) {
            var body = "{\"orderId\":\"" + prefix + i
                     + "\",\"customer\":\"customer-" + i
                     + "\",\"amount\":" + (100 + i)
                     + "}";
            var response = httpPost(appPort(), "/api/stream-consumer/publish-order", body);

            assertThat(response).describedAs("app-typed publish must succeed").contains("published");
        }
    }

    /// Match this test's exact identifiers across all nodes, retaining duplicates. A preceding
    /// test's delayed probe cannot change this result, and duplication cannot hide a missing id.
    private List<String> receivedOrderIds(String prefix) {
        var pattern = Pattern.compile("\"orderId\"\\s*:\\s*\"(" + Pattern.quote(prefix) + "\\d+)\"");

        return cluster.getAvailableAppHttpPorts()
                      .stream()
                      .map(port -> httpPost(port, "/api/stream-consumer/received-orders", "{}"))
                      .flatMap(body -> pattern.matcher(body)
                                              .results())
                      .map(match -> match.group(1))
                      .toList();
    }

    /// The one node that actually received app-typed events, so field assertions read real deliveries.
    private String receivedOrdersBody() {
        return cluster.getAvailableAppHttpPorts()
                      .stream()
                      .map(port -> httpPost(port, "/api/stream-consumer/received-orders", "{}"))
                      .filter(body -> firstInt(COUNT_FIELD, body) > 0)
                      .findFirst()
                      .orElse("{\"count\":0,\"orders\":[]}");
    }

    /// Every node's own view of who consumes and who owns each partition, plus its attached count —
    /// rendered only when an assertion fails (the description formats it lazily). The 2026-09-14 Heavy
    /// run failed this class with `8 attached` and `21 of 10 orders` and nothing said WHICH node held
    /// the second `order-events[0]` subscription: the manager's attach/detach log lines carry no node
    /// id, so the failure could be read as a double ring, a stale literal or a divergent assignment
    /// view with equal ease. This names the nodes.
    private Object assignmentReport() {
        return new LazyReport(() -> mgmtPorts().stream()
                                             .map(port -> port
                                                         + ": " + assignmentSummary(httpGet(port,
                                                                                            "/api/v1/streams/declarative-consumers")))
                                             .collect(Collectors.joining("; ")));
    }

    /// `attached=N alias[p]=consumer/owner …`, one consumer object at a time (the response carries one
    /// per declared stream, and the alias is that object's `configSection`).
    private static String assignmentSummary(String body) {
        var rows = Arrays.stream(body.split("\\{\"stream\":\""))
                         .skip(1)
                         .map(DeclarativeStreamConsumerTest::assignmentRows)
                         .collect(Collectors.joining(" "));

        return "attached=" + firstInt(ATTACHED_FIELD, body) + " " + rows;
    }

    private static String assignmentRows(String consumerFragment) {
        var section = CONFIG_SECTION.matcher(consumerFragment);
        var alias = section.find()
                    ? section.group(1)
                    : "?";

        return ASSIGNMENT_ROW.matcher(consumerFragment)
                             .results()
                             .map(match -> alias + "[" + match.group(1) + "]=" + match.group(2) + "/" + match.group(3))
                             .collect(Collectors.joining(" "));
    }

    /// `String.format("%s", …)` calls `toString()` only when the message is built, so an assertion
    /// that passes never issues the report's HTTP round trips.
    private record LazyReport(Supplier<String> report) {
        @Override
        public String toString() {
            return report.get();
        }
    }

    /// True once EVERY node reports all [#EXPECTED_ATTACHMENTS] partitions assigned to their own owners
    /// and the attached subscriptions sum to that count — the "slice on every node, every read local"
    /// configuration. A node still reporting a forwarded row (consumer ≠ owner), a missing row, or a
    /// surplus attachment (the temporary assignee not yet detached) keeps this false.
    private boolean everyPartitionConsumedByItsOwner() {
        var bodies = mgmtPorts().stream().map(port -> httpGet(port, "/api/v1/streams/declarative-consumers")).toList();
        var attached = bodies.stream().mapToInt(body -> firstInt(ATTACHED_FIELD, body)).sum();

        return attached == EXPECTED_ATTACHMENTS && bodies.stream()
                                                         .allMatch(DeclarativeStreamConsumerTest::allRowsOwnerConsumed);
    }

    private static boolean allRowsOwnerConsumed(String body) {
        var rows = ASSIGNMENT_ROW.matcher(body).results().toList();

        return rows.size() == EXPECTED_ATTACHMENTS && rows.stream()
                                                          .allMatch(row -> row.group(2)
                                                                              .equals(row.group(3)));
    }

    private int totalAttachedSubscriptions() {
        return mgmtPorts().stream()
                        .map(port -> httpGet(port, "/api/v1/streams/declarative-consumers"))
                        .mapToInt(body -> firstInt(ATTACHED_FIELD, body))
                        .sum();
    }

    /// True once SOME node reports a live subscription for `stream`. Per-stream, because the
    /// aggregate count cannot distinguish "both consumers attached" from "one attached twice".
    private boolean consumerAttachedFor(String stream) {
        return mgmtPorts().stream()
                        .map(port -> consumerFragment(httpGet(port, "/api/v1/streams/declarative-consumers"),
                                                      stream))
                        .anyMatch(fragment -> fragment.contains("\"assignedPartitions\""));
    }

    /// The slice of the declarative-consumers JSON describing one stream. Substring-scoped rather than
    /// parsed: the response carries one object per declared consumer and a whole-body `contains` would
    /// happily match a field belonging to the OTHER stream.
    private static String consumerFragment(String body, String stream) {
        return Arrays.stream(body.split("\\{\"stream\":\""))
                     .filter(fragment -> fragment.startsWith(stream + "\""))
                     .findFirst()
                     .orElse("");
    }

    private int ownerMgmtPort() {
        return mgmtPorts().stream()
                        .filter(port -> firstInt(ATTACHED_FIELD,
                                                 httpGet(port, "/api/v1/streams/declarative-consumers")) > 0)
                        .findFirst()
                        .orElseThrow(() -> new AssertionError("No node reports an attached declarative consumer"));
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

        assertThat(response).describedAs("declarative-consumer slice deployment")
                  .doesNotContain("\"error\"")
                  .contains("\"status\":\"applied\"");
    }

    private boolean appHttpReady() {
        var ports = cluster.getAvailableAppHttpPorts();

        if (ports.isEmpty()) {
            return false;
        }

        var body = httpPost(ports.getFirst(), "/api/stream-consumer/received", "{}");

        return ! body.contains("\"error\"") && body.contains("count");
    }

    private boolean publishReady() {
        var ports = cluster.getAvailableAppHttpPorts();

        if (ports.isEmpty()) {
            return false;
        }

        var response = httpPost(ports.getFirst(), "/api/stream-consumer/publish", "{\"payload\":\"__warmup__\"}");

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
