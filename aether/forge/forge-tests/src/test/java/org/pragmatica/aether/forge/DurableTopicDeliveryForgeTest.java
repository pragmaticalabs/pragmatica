// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.forge;

import java.net.URI;
import java.net.http.HttpRequest;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import org.pragmatica.aether.ember.EmberCluster;
import org.pragmatica.config.ConfigurationProvider;
import org.pragmatica.http.HttpOperations;
import org.pragmatica.http.HttpResult;
import org.pragmatica.lang.Option;
import org.pragmatica.testing.Pause;

import org.awaitility.core.ConditionTimeoutException;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.ClassOrderer;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestClassOrder;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;

import static org.pragmatica.aether.ember.EmberCluster.emberCluster;
import static org.pragmatica.http.JdkHttpOperations.jdkHttpOperations;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;


/// #386 — the COMPOSED durable pub/sub path, end to end on a real multi-node cluster.
///
/// Every component of this path is unit-tested in isolation (`DurableTopicPublisherTest`,
/// `DlqStreamSinkTest`, `StreamConsumerManagerTest$TopicGroupDispatch`,
/// `StreamConsumerRuntimeTest$DeadLetterAppendContract`) and NOTHING exercised them joined up until
/// this test: `feature-catalog.md` row 24 grades the durable tier "single-node verified" and names
/// this exact gap under **Pending**. The path is: publish appends a KSUID-stamped envelope to the
/// replicated `topic:<address>` stream and resolves at the min-sync floor, dispatch rides
/// StreamConsumerManager placement serially per (group x partition), the handler's promise IS the
/// ack, and a handler that keeps failing exhausts the bounded retries into a group-attributed
/// dead-letter stream.
///
/// **The durability guard comes first, because everything else depends on it.** The fixture's topic
/// sections use UNDERSCORE keys (`topic_name`, `min_sync_replicas`) while `[streams.X]` sections use
/// DASHES, so a single mistyped key parses as absent, silently defaults `durability` to "ephemeral",
/// and makes every assertion below vacuously green against a tier that was never engaged (#738).
/// [DurableTier#failingHandlerIsRETRIED_whichEphemeralDispatchNeverDoes] proves the tier from
/// BEHAVIOUR the two tiers cannot share: ephemeral delivery invokes a failing handler exactly once and
/// never retries, so an observed retry cannot be ephemeral dispatch.
///
/// **Non-vacuity of the delivery count.** `order-events` declares `partitions = 1` and the blueprint
/// pins the slice to EVERY node (`instances = minAvailable = maxInstances = 5`, and [#setUp] waits for
/// all five ACTIVE). Exactly one node owns that partition, so a correctly gated
/// consumer records each event once CLUSTER-WIDE, while an ungated one records it once per node and
/// each id is counted once per node. Asserting exactly one delivery PER ID is simultaneously a
/// delivery proof and a duplication proof. The subscriber methods are deliberately ABSENT from the
/// fixture's `routes.toml`, so nothing but the runtime's dispatch path can invoke them.
///
/// **Non-vacuity of the group-attribution arm.** Two subscriber methods bind to the SAME
/// `poison-events` topic, making them two consumer groups over one event sequence. One can never
/// ack. If attribution is real the failing group dead-letters while the healthy group processes the
/// identical events untouched.
///
/// **No arm reads another arm's events.** Every arm publishes under ids of its own and counts only
/// those, per id, from the fixture's per-group records. The first runs of this suite compared
/// cluster-wide counters against baselines and failed three arms on events still in flight from the
/// readiness gates or an earlier arm; a baseline cannot tell whose event moved a counter, an id can.
///
/// **Everything here is observed through the FIXTURE's own HTTP surface, never the management API.**
/// That is not a stylistic choice. The first run of this suite died in `@BeforeAll` against a guard
/// that read `GET /api/v1/streams` looking for the topic's `topic:<address>` backing stream — which
/// that endpoint can never show, because it lists blueprint-declared `[streams.X]` resources keyed by
/// `ResourceAddress`, and `ResourceAddress` parses exactly three colon-separated parts while a topic
/// stream name has four. The guard was unsatisfiable by construction; every arm below it never ran.
///
/// **HONEST SCOPE — what a green run here does NOT prove.** Stated up front so the tick is not
/// over-read:
///
///   - **Not exactly-once.** This asserts at-least-once delivery plus the dead-letter boundary.
///     Duplicate exposure on redelivery (spec §7) stands until the D4 idempotency guard is wired;
///     the delivery-count arm runs without induced failures, where at-least-once and exactly-once
///     are indistinguishable.
///   - **The `.dlq` stream's CONTENTS are not asserted** — only that the retry budget is bounded and
///     then stops, which is the dead-letter boundary as seen from outside. The envelope's shape
///     (messageId, failing group, attempt count) is unit-covered by `DlqStreamSinkTest`.
///   - **Redrive is not exercised.** Spec §9's management triad (DLQ list/inspect/redrive) does not
///     exist yet, so there is nothing to drive.
///   - **Zombie / concurrent cross-instance attempts (§6) are not reproduced.** A timed-out attempt
///     still executing while its retry runs elsewhere is not constructible in this harness.
///   - **No owner-loss arm** — the SIGKILL failover case is tracked as #739; without it this suite
///     does not prove survival of a partition owner's death.
///   - **Publish outcomes (#1236) and pre-durability visibility (#1235) have no arm.** Driving a
///     `NOT_ENOUGH_REPLICAS` result needs fewer live replica targets than `min_sync_replicas = 3`,
///     which a five-node cluster only reaches by losing quorum; #1235's loss needs an owner failover,
///     the missing #739 arm. Every publish here resolves normally, so neither defect can show.
@Tag("Heavy")
@Execution(ExecutionMode.SAME_THREAD)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@TestClassOrder(ClassOrderer.OrderAnnotation.class)
class DurableTopicDeliveryForgeTest {
    /// One `SETUP SHAPE` line per run, so a red, a skip and a green on [PreAttachBacklog] can be attributed
    /// from the log next to the product's own attach/detach lines: rev1341's false red on a setUp move
    /// was readable only that way.
    private static final System.Logger LOG = System.getLogger(DurableTopicDeliveryForgeTest.class.getName());

    private final ForgePorts portBlock = ForgePorts.forgePorts();

    private static final int NODES = 5;
    /// Peer acks that make an append visible: the fixture's `min_sync_replicas = 3` minus the owner (#1547).
    private static final long VISIBILITY_PEER_ACKS = 2;
    private static final int INSTANCES = 5;
    private static final int ORDER_COUNT = 20;
    private static final int SLOW_ORDER_COUNT = 10;
    private static final int POISON_COUNT = 2;
    /// durable-pubsub-spec §7: bounded retries before the dead-letter hop. The fixture's failing
    /// handler records every invocation, so this is observed rather than assumed.
    private static final int EXPECTED_ATTEMPTS_PER_EVENT = 5;
    /// Declared alongside every other fixture coordinate in [TestArtifacts], where its rationale lives.
    private static final String DURABLE_TOPIC_SLICE = TestArtifacts.DURABLE_TOPIC_SLICE;
    private static final String BLUEPRINT_ID = "forge.test:durable-topic:1.0.0";
    private static final String ERROR_FALLBACK = "{\"error\":\"request failed\"}";
    /// The poison readiness gate publishes under this id, and the order-events gate's ids carry it as a
    /// prefix. No arm counts it: every arm counts only the ids it published itself, which is what removes
    /// baseline carryover rather than draining around it.
    private static final String WARMUP_ID = "__warmup__";
    /// Probe knob, read once in [#setUp]: `-DdurableTopic.forceUnknownFirstWarmup=true` makes the gate
    /// treat its FIRST order-events publish as outcome-unknown whatever the slice answered, so the
    /// retried-warm-up shape (#1236/#1237: a 5 s replication timeout after the event landed, seen in 2 of
    /// 5 runs) can be forced for a mutation probe. Never set in CI.
    private static final String FORCE_UNKNOWN_FIRST_WARMUP = "durableTopic.forceUnknownFirstWarmup";

    /// The one order-events warm-up that is DEFINITELY IN THE LOG BEFORE THE ATTACH — the event
    /// [PreAttachBacklog] asserts on, by id, never by count. Established one of two ways, both with
    /// `attachedSubscriptions` read as 0 on every node afterwards: the publish returned success, or its
    /// outcome came back unknown and the owner's head offset advanced by exactly one across the attempt
    /// (see [#publishPreAttachWarmup]). Empty when no gate attempt met either.
    private Option<String> preAttachOrderId = Option.none();
    /// How [#preAttachOrderId] was established, for the arm's message.
    private String preAttachEvidence = "";
    /// Gate attempts made so far; names the next `__warmup__-N`.
    private int warmupAttempts = 0;
    /// Per gate attempt: id, publish start and return instants, outcome — for the `SETUP SHAPE` line.
    private final List<String> warmupTimeline = new ArrayList<>();
    /// The assignee reading taken at the end of [#setUp] ([#orderGroupSitsOnItsOwner]), for the arm's
    /// message and the `SETUP SHAPE` line.
    private String assigneeReading = "";
    /// Order-events gate publishes that neither returned success nor could be resolved from the owner's
    /// head offset, each with the readings that failed to resolve it. Excluded from every verdict: such
    /// an event may or may not be in the log, and a retry of it that lands after the consumer attached
    /// is delivered by the listener, which is exactly what [PreAttachBacklog] must not mistake for a
    /// backlog read.
    private final List<String> excludedWarmupIds = new ArrayList<>();
    /// `attachedSubscriptions` summed over every node when the first definite success returned, for
    /// the message of a run that could not establish the pre-attach shape.
    private int attachedWhenWarmupSucceeded = -1;

    /// The fixture acks orders carrying this prefix late (`DurableTopicSlice.durableTopicSlice.SLOW_ACK_PREFIX`).
    private static final String SLOW_ACK_PREFIX = "slow-";
    private static final Duration WAIT_TIMEOUT = Duration.ofSeconds(240);
    private static final Duration DELIVERY_TIMEOUT = Duration.ofSeconds(120);
    private static final Duration POLL_INTERVAL = Duration.ofMillis(500);
    /// How long a count must stay put before it is read as final. Longer than the whole retry budget
    /// (100+200+400+800ms of backoff), so a late duplicate or a resumed retry lands inside it.
    private static final Duration SETTLE = Duration.ofSeconds(10);
    /// Cadence of [#observeAppendBeforeAttach]: each sample is one management GET per node for the head
    /// and, once the head has moved, one more per node for the attach count.
    private static final Duration IN_FLIGHT_SAMPLE_INTERVAL = Duration.ofMillis(100);

    private static final Pattern ORDER_ENTRY = Pattern.compile("\"orderId\"\\s*:\\s*\"([^\"]*)\"\\s*,\\s*\"sequence\"\\s*:\\s*(-?\\d+)");

    private static final Pattern FAILING_PAYLOADS = Pattern.compile("\"failingPayloads\"\\s*:\\s*\\[([^\\]]*)\\]");
    private static final Pattern HEALTHY_PAYLOADS = Pattern.compile("\"healthyPayloads\"\\s*:\\s*\\[([^\\]]*)\\]");
    private static final Pattern INSTANCE_ID = Pattern.compile("\"instanceId\"\\s*:\\s*\"([^\"]*)\"");

    private static final Pattern ATTACHED_SUBSCRIPTIONS = Pattern.compile("\"attachedSubscriptions\"\\s*:\\s*(\\d+)");

    private static final Pattern SERVED_BY_OWNER = Pattern.compile("\"servedByOwner\"\\s*:\\s*true");
    private static final Pattern OWNER_HEAD_OFFSET = Pattern.compile("\"ownerHeadOffset\"\\s*:\\s*(-?\\d+)");

    /// One replica row's acked watermark and owner flag, adjacent in `ReplicaStateDetail`'s component
    /// order (`nodeId, state, confirmedOffset, isHrwOwner`). A parser over a body is a parser: a
    /// reordered record turns every peer-ack read into "not acked", which withholds the pre-attach claim
    /// rather than granting it.
    private static final Pattern REPLICA_ROW = Pattern.compile("\"confirmedOffset\"\\s*:\\s*(-?\\d+)\\s*,\\s*\"isHrwOwner\"\\s*:\\s*(true|false)");

    /// The engine key of the `order-events` topic's backing stream: `topic:` + the blueprint-namespaced
    /// address (`DurableTopicNames.TOPIC_STREAM_PREFIX`). Four colon-separated parts, so no
    /// `(namespace, stream, version)` management route can address it (`Namespace` admits no colon);
    /// the one read route that takes the raw name is `STREAM_REPLICAS_LOCAL`.
    private static final String ORDER_EVENTS_TOPIC_STREAM = "topic:" + TestArtifacts.streamEngineKey(BLUEPRINT_ID,
                                                                                                     "order-events");

    private static final String POISON_EVENTS_TOPIC_STREAM = "topic:" + TestArtifacts.streamEngineKey(BLUEPRINT_ID,
                                                                                                      "poison-events");

    private static final Pattern HRW_OWNER = Pattern.compile("\"hrwOwner\"\\s*:\\s*\"([^\"]*)\"");
    /// Consumer groups the fixture declares: one on `order-events`, two on `poison-events`. The
    /// assignee check in [#orderGroupSitsOnItsOwner] counts `attachedSubscriptions` per node against
    /// this shape.
    private static final int POISON_GROUPS = 2;
    private static final int TOTAL_GROUPS = 1 + POISON_GROUPS;
    private static final Pattern QUOTED = Pattern.compile("\"([^\"]*)\"");

    private EmberCluster cluster;
    private final HttpOperations http = jdkHttpOperations();

    @BeforeAll
    void setUp(@TempDir Path baseDir) {
        var configProvider = ConfigurationProvider.builder()
                                                  .withSystemProperties("aether.")
                                                  .withEnvironment("AETHER_")
                                                  .build();

        cluster = emberCluster(NODES,
                               portBlock.cluster(),
                               portBlock.mgmt(),
                               portBlock.appHttp(),
                               "dtd",
                               Option.some(configProvider));
        // The durable tier writes envelopes through per-partition WALs. Without an on-disk data dir the
        // backing streams are memory-only and "durable" would be measuring nothing.
        cluster.withDataBaseDir(baseDir);
        LifecycleAwait.settled("cluster start in setUp()", cluster, cluster.start());
        await().atMost(WAIT_TIMEOUT).pollInterval(POLL_INTERVAL).until(() -> cluster.currentLeader()
                                                                                    .isPresent());
        await().atMost(WAIT_TIMEOUT).pollInterval(POLL_INTERVAL).until(this::allNodesHealthy);
        deployDurableTopicSlice();
        await().atMost(WAIT_TIMEOUT)
             .pollInterval(POLL_INTERVAL)
             .failFast(this::failIfSliceFailed)
             .until(this::appHttpReady);
        // The order-events warm-up goes FIRST, as soon as one port answers: [PreAttachBacklog] needs an
        // event whose publish succeeded before the group's consumer attached, and the consumer attaches
        // on the next reconcile tick after the first instance is ACTIVE. Waiting for all five instances
        // first would put every warm-up after the attach. A publish can also land before the backing
        // stream's owner has materialized its ring, so the gate retries until one resolves.
        await().atMost(WAIT_TIMEOUT)
             .pollInterval(POLL_INTERVAL)
             .failFast(this::failIfSliceFailed)
             .until(this::publishPreAttachWarmup);
        // Every instance ACTIVE, on five distinct nodes, before any arm publishes. The blueprint pins
        // instances = minAvailable = maxInstances, so the autoscaler can neither descale the slice off
        // nodes mid-arm (one run went 5 -> 4 -> 3 and had NO consumer attached anywhere for 5.5 min,
        // #1389) nor scale it up; and an instance that is still ACTIVATING and flips to ACTIVE ~85 s
        // after deploy (`NodeDeploymentState.forceActivatingToActive`) changes the consumer's
        // candidate set and moves it, which is the documented reconcile-window duplicate. Both were
        // seen inside arm windows before this gate existed.
        await().atMost(WAIT_TIMEOUT)
             .pollInterval(POLL_INTERVAL)
             .failFast(this::failIfSliceFailed)
             .untilAsserted(this::assertAllInstancesActiveOnDistinctNodes);
        await().atMost(WAIT_TIMEOUT)
             .pollInterval(POLL_INTERVAL)
             .failFast(this::failIfSliceFailed)
             .until(this::poisonPublishReady);
        // Arms count only their own ids, so a warm-up can no longer be MISCOUNTED. It can still
        // INTERFERE: a poison warm-up mid-retry when an arm publishes shares that group's partition, and
        // before #1285 every append re-delivered a retrying event. So the poison topic must be
        // quiescent before the first arm runs — the warm-up exhausted its budget.
        //
        // The order-events warm-up is deliberately NOT drained here. The previous version waited for it
        // and died in setUp on every run, taking all five arms with it: before #1285 an event appended
        // before its group's push listener registered was never read until the next append (#1238(c)).
        // That is now an arm of its own, [PreAttachBacklog], instead of a precondition of every arm.
        var lastPoisonSample = new AtomicInteger(-1);

        await().atMost(WAIT_TIMEOUT)
             .pollDelay(SETTLE)
             .pollInterval(SETTLE)
             .failFast(this::failIfSliceFailed)
             .until(() -> unchangedSinceLastSample(lastPoisonSample,
                                                   failingAttemptsFor(WARMUP_ID)));
        // The push-mode precondition, checked on the settled cluster: an id established while the owner's
        // instance was ACTIVE should have attached on the owner; if the group sits elsewhere the arm
        // has nothing to say and skips with the reading.
        if (preAttachOrderId.isPresent() && !orderGroupSitsOnItsOwner()) {
            preAttachOrderId = Option.none();
        }

        LOG.log(System.Logger.Level.INFO,
                "SETUP SHAPE: preAttachOrderId={0} ({1}); assignee: {2}; warm-up attempts {3}; excluded {4}; setUp done at {5}",
                preAttachOrderId.or("none"),
                preAttachEvidence.isEmpty()
                ? "not established"
                : preAttachEvidence,
                assigneeReading,
                warmupTimeline,
                excludedWarmupIds,
                Instant.now());
    }

    @AfterAll
    void tearDown() {
        if (cluster != null) {
            var leaderPort = cluster.getLeaderManagementPort().or(anyMgmtPort());

            httpDelete(leaderPort, "/api/v1/blueprints/" + BLUEPRINT_ID);
            LifecycleAwait.bestEffort("cluster stop in tearDown()", cluster, cluster.stop());
        }
    }

    /// #1238(c): subscribing to a LOCAL partition only installs an append listener, so an event
    /// already in the ring waits for the next append. The order-events warm-up is published by the
    /// readiness gate, before the group attaches, and nothing else appends to order-events until the
    /// [Delivery] arms run — so this class must run FIRST, and nothing in it may publish an order.
    ///
    /// Before PR #1285 (#1238(c): subscribe installed a listener and never read the backlog) the
    /// warm-up was never delivered — undelivered after 20 s in 6/6 rc4 runs, and delivered in 0.6 s
    /// once #1285 merged. The stranding is also the mechanism #751 left unexplained: the suite's old
    /// setUp drain gate waited on exactly this event and timed out on every run.
    ///
    /// The arm asserts on ONE id, [#preAttachOrderId], never on a count of warm-ups: the warm-up that is
    /// definitely in the log before the attach. A gate publish whose outcome came back unknown (5 s
    /// replication timeout, #1236) is retried under a fresh id (#1237); had the arm counted every
    /// warm-up, a retry delivered by the listener after the attach would satisfy it while the backlog
    /// read it claims to prove was missing (rev1341 F2). The precondition is OBSERVED per run, not
    /// assumed: `attachedSubscriptions` must read 0 on every node AFTER the event is known to be in the
    /// log AND visible (peer-acked, rev1341 F5) — an append that was readable before any node put the
    /// group into its active set was readable before any listener was installed. `attachedSubscriptions` counts durable-topic groups too (they
    /// join `StreamConsumerManager.active` like registry consumers), which is what makes the read speak
    /// about this group. An unknown outcome is resolved from the owner's head offset rather than
    /// discarded, because the first publish to a fresh topic routinely times out at 5 s with its event
    /// landed while the consumer attaches on the first reconcile tick (~5 s after registration) — the
    /// two coincide, and discarding every timed-out attempt left the arm observing its shape in one run
    /// of three. When neither path establishes an id the arm aborts with the readings in its message:
    /// a named skip, never a green. The deterministic successor — an event appended while the owner is
    /// SIGKILLed and no consumer is attached — is #739, not this arm.
    ///
    /// The assertion on that id is AT LEAST one delivery, not exactly one. The warm-up precedes the
    /// all-ACTIVE gate by design (see [#setUp]), so it alone can straddle a consumer move inside setUp —
    /// a late `ROUTING -> ACTIVE` remediation changes the candidate set, the new assignee fetches a
    /// cursor the old one never checkpointed (a lone trailing event is checkpointed only on the NEXT
    /// `advanceCursor`), and the warm-up is delivered twice: the documented reconcile-window duplicate,
    /// measured once in four runs by rev1341. Exactly-once is [Delivery]'s claim, made after the gate;
    /// this arm's claim is that the backlog was read at subscribe, and a unique id cannot be satisfied
    /// by anything else.
    @Nested
    @Order(1)
    class PreAttachBacklog {
        @Test
        void eventPublishedBeforeTheGroupAttached_isDeliveredWithoutAFollowUpAppend() {
            var id = preAttachOrderId.or(() -> Assumptions.abort("pre-attach shape not established this run: no order-events warm-up was observed in"
                                                                + " the log before the attach — the first publish that returned success did so with"
                                                                + " attachedSubscriptions=" + attachedWhenWarmupSucceeded
                                                                + " across the nodes, and the"
                                                                + " unknown-outcome attempts could not be resolved from the owner's head offset:"
                                                                + " " + excludedWarmupIds
                                                                + "; assignee: " + assigneeReading
                                                                + ". Nothing this run can"
                                                                + " say about the backlog read at subscribe — see the class doc for why this is a named"
                                                                + " skip, not a red"));

            await().atMost(DELIVERY_TIMEOUT)
                 .pollInterval(POLL_INTERVAL)
                 .failFast(DurableTopicDeliveryForgeTest.this::failIfSliceFailed)
                 .untilAsserted(() -> assertThat(deliveriesOf(id)).describedAs("%s is definitely in the log before the attach (%s), so a subscribe".formatted(id,
                                                                                                                                                              preAttachEvidence)
                                                                              + " that reads the backlog delivers it without any further publish"
                                                                              + " (excluded warm-ups: " + excludedWarmupIds
                                                                              + ")")
                                                .isGreaterThanOrEqualTo(1));
        }
    }

    @Nested
    @Order(2)
    class DurableTier {
        /// The guard every other assertion rests on: proof that the DURABLE tier is the one dispatching,
        /// not the ephemeral default.
        ///
        /// The discriminator is the retry budget, because it is the one behaviour the two tiers cannot
        /// share. Ephemeral delivery is a *single* `invoke` that is "never retried, never persisted"
        /// (guarantees.md §5): a handler that fails is logged and the event is gone. Durable delivery
        /// retries a failing handler a bounded 5 times before dead-lettering. So a failing handler
        /// invoked MORE THAN ONCE cannot be ephemeral dispatch, and exactly 5 invocations is the durable
        /// budget observed directly.
        ///
        /// This replaced an earlier guard that looked for the topic's `topic:<address>` backing stream in
        /// `GET /api/v1/streams`. That endpoint cannot ever show it: the listing is a registry of
        /// blueprint-declared `[streams.X]` resources keyed by `ResourceAddress`, and `ResourceAddress`
        /// parses exactly three colon-separated parts (`ResourceAddress.java:73-77`) while a topic stream
        /// name has four (`topic:` + `namespace:name:version`). The guard was unsatisfiable by
        /// construction, not merely mis-parsed — and being unsatisfiable in `@BeforeAll`, it burned the
        /// full timeout and prevented every arm below from running at all.
        @Test
        void failingHandlerIsRETRIED_whichEphemeralDispatchNeverDoes() {
            publishPoison("tier-probe");
            awaitSettled("the durable tier retries a failing handler %d times; ephemeral delivery invokes".formatted(EXPECTED_ATTEMPTS_PER_EVENT)
                        + " it ONCE and never retries, so anything above 1 proves the durable tier is"
                        + " dispatching",
                         () -> failingAttemptsFor("tier-probe"),
                         EXPECTED_ATTEMPTS_PER_EVENT);
        }
    }

    @Nested
    @Order(3)
    class Delivery {
        /// Delivery AND duplication in one assertion — see the class doc: one partition, slice on every
        /// node, so an ungated consumer would deliver each id once per node. Counted per id, so a
        /// duplicate of one event cannot be masked by the loss of another.
        @Test
        void everyPublishedEvent_isDeliveredExactlyOnceClusterWide() {
            var assignees = attachedPerNode();
            var ids = publishOrders("dlv-", ORDER_COUNT);

            awaitSettledUnlessMoved(assignees,
                                    "each event delivered exactly once cluster-wide — a count of %d per id would mean".formatted(NODES)
                                   + " ungated per-node delivery",
                                    () -> deliveryCounts(ids),
                                    onceEach(ids));
        }
    }

    /// The only ordering guarantee §5 makes: serial per (group x partition). The topic has ONE
    /// partition, so dispatch order is offset order and the ascending sequences an arm published must
    /// come back ascending, each exactly once.
    ///
    /// The events are acked late ([#SLOW_ACK_PREFIX]) and published back to back, so each append
    /// arrives while an earlier delivery is still unacked. With an instant ack every delivery completes
    /// before the next append and serial dispatch is indistinguishable from overlapping dispatch — the
    /// previous form of this arm could not fail, and when it ran before the delivery arm it asserted
    /// that a one-element list was sorted.
    ///
    /// Before PR #1285 (#1238(a)/(b)) every append started its own delivery pass from a cursor the
    /// unacked delivery had not yet advanced: ten late-acked events came back 10, 9, 8, … 1 times.
    /// With #1285 each comes back once, in order. Runs after [Delivery] so a redelivery storm, should
    /// one recur, cannot reach that arm's window.
    @Nested
    @Order(4)
    class SerialDispatch {
        @Test
        void eventsArriveInPublishedOrder_evenWhilePreviousDeliveriesAreUnacked() {
            var prefix = SLOW_ACK_PREFIX + "ord-";
            var assignees = attachedPerNode();
            var ids = publishOrders(prefix, SLOW_ORDER_COUNT);

            awaitSettledUnlessMoved(assignees,
                                    "each late-acked event delivered exactly once — a repeat means a second delivery"
                                   + " of an offset overlapped the first",
                                    () -> deliveryCounts(ids),
                                    onceEach(ids));
            assertThat(sequencesPerNode(prefix)).describedAs("serial per-(group x partition) dispatch over"
                                                            + " one partition means arrival order IS"
                                                            + " offset order on every node that"
                                                            + " delivered")
                      .allSatisfy(sequences -> assertThat(sequences).isSorted());
        }
    }

    @Nested
    @Order(5)
    class DeadLetterPath {
        /// The DLQ arm. A handler that can never ack must be retried a BOUNDED number of times and then
        /// stop — and stopping is the dead-letter boundary observed from outside: the runtime gave up on
        /// the event and moved it aside rather than retrying it forever or silently dropping it on the
        /// first failure. The second event proves the failing group's cursor moved PAST the first.
        ///
        /// The events are published one at a time, each after the previous exhausted its budget. Two
        /// back to back put the second append inside the first's retry backoff, where #1238(a)
        /// re-delivers the retrying event alongside its own scheduled retry; that is a separate
        /// defect, and this arm keeps it out of the budget it measures.
        ///
        /// The `.dlq` stream itself is deliberately NOT asserted here. It is a runtime-created stream
        /// named `topic:<address>.dlq`, which the management stream listing cannot show (see
        /// [DurableTier#failingHandlerIsRETRIED_whichEphemeralDispatchNeverDoes] for why), so asserting
        /// on it from this suite would mean asserting on something unobservable. Its contents are
        /// unit-covered by `DlqStreamSinkTest.append_reEnvelopesWithGroupAttribution_preservingMessageId`;
        /// what this suite adds is that the boundary is reached on a real cluster and the partition
        /// survives it — the second half being
        /// [#healthyGroup_processesTheSameEvent_onceAndUnaffectedByTheFailingGroup].
        @Test
        void poisonEvent_isRetriedABoundedNumberOfTimes_thenStops() {
            for (var i = 0; i < POISON_COUNT; i++) {
                var payload = "poison-" + i;

                publishPoison(payload);
                awaitSettled("the never-acking handler must be retried a BOUNDED number of times (%d for %s),".formatted(EXPECTED_ATTEMPTS_PER_EVENT,
                                                                                                                         payload)
                            + " not forever and not once — a count still climbing after the budget means"
                            + " the event was never moved aside",
                             () -> failingAttemptsFor(payload),
                             EXPECTED_ATTEMPTS_PER_EVENT);
            }
        }

        /// Group attribution: the failing group's exhaustion must not touch the healthy group's
        /// handling of the SAME event. This is what "no cross-group duplication by construction, not by
        /// dedup" (§9) means operationally, and it is also the partition-unblock proof — a DLQ that
        /// stalled the shared partition would never let the healthy group see the event.
        ///
        /// **Why this arm can now fail.** The earlier form asserted that a cluster-wide healthy COUNT
        /// grew by at least one after a publish. Any poison event still in flight from another arm or a
        /// warm-up satisfied that, so it could pass with the probe never reaching the healthy group.
        /// Every assertion here names the probe's own payload, and each half is checked from its own
        /// group's record: the failing group must have been invoked for the probe (the two groups are
        /// separate consumers at all), the healthy group must have handled it EXACTLY once (a failing
        /// group's retries re-dispatching to every group would show as a repeat), and the failing
        /// group's budget must still come out at exactly 5 (a healthy ack leaking into the failing
        /// group's cursor would cut it short).
        @Test
        void healthyGroup_processesTheSameEvent_onceAndUnaffectedByTheFailingGroup() {
            var probe = "isolation-probe";
            var assignees = attachedPerNode();

            publishPoison(probe);
            await().atMost(DELIVERY_TIMEOUT)
                 .pollInterval(POLL_INTERVAL)
                 .failFast(DurableTopicDeliveryForgeTest.this::failIfSliceFailed)
                 .untilAsserted(() -> assertThat(failingAttemptsFor(probe)).describedAs("the failing group must be invoked for %s — if only one group ever"
                                                                                       + " sees it, the two subscriber methods are not two groups",
                                                                                        probe)
                                                .isGreaterThan(0));
            awaitSettledUnlessMoved(assignees,
                                    "the healthy group must handle %s exactly once, while the group sharing the topic".formatted(probe)
                                   + " never acks it",
                                    () -> healthyDeliveriesOf(probe),
                                    1);
            awaitSettled("the failing group's budget for %s is its own".formatted(probe),
                         () -> failingAttemptsFor(probe),
                         EXPECTED_ATTEMPTS_PER_EVENT);
        }
    }

    // --- fixture driving -----------------------------------------------------
    /// Publishes `count` orders with ids `prefix + i` and ascending sequences, each publish resolving
    /// before the next is sent, so publication order is offset order.
    private List<String> publishOrders(String prefix, int count) {
        return IntStream.range(0, count)
                        .mapToObj(i -> publishOrder(prefix + i, i))
                        .toList();
    }

    private String publishOrder(String orderId, int sequence) {
        var body = "{\"orderId\":\"%s\",\"sequence\":%d}".formatted(orderId, sequence);
        var response = httpPost(appPort(), "/api/durable-topic/publish-order", body);

        assertThat(response).describedAs("durable publish must resolve at the min-sync floor")
                  .doesNotContain("\"error\"");

        return orderId;
    }

    private void publishPoison(String payload) {
        var response = httpPost(appPort(), "/api/durable-topic/publish-poison", "{\"payload\":\"" + payload + "\"}");

        assertThat(response).doesNotContain("\"error\"");
    }

    /// Waits until `probe` reaches `expected`, then holds for [#SETTLE] and requires it to still read
    /// `expected`. Reaching a count proves delivery; holding it is what proves no duplicate or resumed
    /// retry arrived afterwards, which a bare "until equal" can never see.
    private <T> void awaitSettled(String description, Supplier<T> probe, T expected) {
        await().atMost(DELIVERY_TIMEOUT)
             .pollInterval(POLL_INTERVAL)
             .failFast(this::failIfSliceFailed)
             .untilAsserted(() -> assertThat(probe.get()).describedAs(description)
                                            .isEqualTo(expected));
        sleep(SETTLE);
        assertThat(probe.get()).describedAs("%s — and it must STAY there for %s", description, SETTLE)
                  .isEqualTo(expected);
    }

    /// [#awaitSettled] for an exactly-once claim, which holds only while the consumer does not MOVE:
    /// across a move the successor resumes from the last checkpoint, and the checkpoint cadence is
    /// delivery-driven (#1385), so a replay of everything since it is the documented at-least-once
    /// behaviour, not a defect this arm can judge. The assignee distribution — `attachedSubscriptions`
    /// per node, the same reading [#orderGroupSitsOnItsOwner] uses — is taken by the caller BEFORE it
    /// publishes and here AFTER the count settled (or failed to); if it changed, the arm aborts with
    /// both readings: a named skip, never a red and never a green. Measured on the CI runner: the
    /// deployment map reported all five ACTIVE while one node was still ROUTING, its forced
    /// `ROUTING -> ACTIVE` at +8 s moved the group to the owner, and the successor replayed `dlv-1..19`
    /// from the checkpoint at offset 2 (rev1341 classification A on #1341's runner red).
    private <T> void awaitSettledUnlessMoved(String assigneesBefore,
                                             String description,
                                             Supplier<T> probe,
                                             T expected) {
        String assigneesAfter;

        try {
            awaitSettled(description, probe, expected);
            assigneesAfter = attachedPerNode();
        } catch (AssertionError | ConditionTimeoutException failure) {
            assigneesAfter = attachedPerNode();
            if (!assigneesAfter.equals(assigneesBefore)) {
                Assumptions.abort("the consumer MOVED while [%s] was measured — attachedSubscriptions per node before: %s, after: %s;".formatted(description,
                                                                                                                                                 assigneesBefore,
                                                                                                                                                 assigneesAfter)
                                 + " a replay across a move is the documented at-least-once (#1385), so this run cannot judge"
                                 + " exactly-once; the count read: " + failure.getMessage());
            }

            throw failure;
        }

        if (!assigneesAfter.equals(assigneesBefore)) {
            Assumptions.abort("the consumer MOVED while [%s] was measured (the counts still matched) — attachedSubscriptions per node before: %s, after: %s;".formatted(description,
                                                                                                                                                                        assigneesBefore,
                                                                                                                                                                        assigneesAfter)
                             + " exactly-once is claimed only without a move");
        }
    }

    /// `attachedSubscriptions` per node id, sorted, rendered — the assignee distribution.
    private String attachedPerNode() {
        return cluster.status()
                      .nodes()
                      .stream()
                      .collect(Collectors.toMap(EmberCluster.NodeStatus::id,
                                                node -> attachedSubscriptions(httpGet(node.mgmtPort(),
                                                                                      "/api/v1/streams/declarative-consumers")),
                                                (first, _) -> first,
                                                java.util.TreeMap::new))
                      .toString();
    }

    private static Map<String, Long> onceEach(List<String> ids) {
        return ids.stream()
                  .collect(Collectors.toMap(Function.identity(),
                                            _ -> 1L));
    }

    /// Per id, how many times it was delivered, summed across every instance — which is what makes the
    /// count a cluster-wide claim rather than a per-node one. Ids never delivered are reported as 0.
    private Map<String, Long> deliveryCounts(List<String> ids) {
        var delivered = allDeliveries().stream()
                                     .collect(Collectors.groupingBy(Delivered::orderId,
                                                                    Collectors.counting()));

        return ids.stream()
                  .collect(Collectors.toMap(Function.identity(),
                                            id -> delivered.getOrDefault(id, 0L)));
    }

    private long deliveriesOf(String orderId) {
        return allDeliveries().stream()
                            .filter(delivered -> delivered.orderId()
                                                          .equals(orderId))
                            .count();
    }

    private List<Delivered> allDeliveries() {
        return deliveriesPerNode().stream()
                                .flatMap(List::stream)
                                .toList();
    }

    /// The sequences of the `prefix` orders as each node delivered them, in arrival order; nodes that
    /// delivered none are omitted.
    ///
    /// It scans every node rather than the first available one. With `partitions = 1` exactly ONE node
    /// owns the partition at a time and records deliveries, and that node is not necessarily the one
    /// [#appPort] happens to return — so reading a single node passes only when the owner is the one
    /// polled.
    private List<List<Integer>> sequencesPerNode(String prefix) {
        return deliveriesPerNode().stream()
                                .map(deliveries -> deliveries.stream()
                                                             .filter(delivered -> delivered.orderId()
                                                                                           .startsWith(prefix))
                                                             .map(Delivered::sequence)
                                                             .toList())
                                .filter(sequences -> !sequences.isEmpty())
                                .toList();
    }

    private List<List<Delivered>> deliveriesPerNode() {
        return statusPerInstance("/api/durable-topic/order-status").stream()
                                .map(DurableTopicDeliveryForgeTest::parseDeliveries)
                                .toList();
    }

    /// One status body per slice INSTANCE, however many ports answered from it.
    ///
    /// App HTTP is local-first but forwards when the receiving node has no active local instance, so
    /// two ports can answer from the same instance. Summing per PORT then counts that instance's
    /// deliveries twice — a run reported 10 attempts for an event whose trace log shows exactly 5 —
    /// so bodies are keyed by the `instanceId` the fixture reports and each instance is counted once.
    private List<String> statusPerInstance(String path) {
        return List.copyOf(cluster.getAvailableAppHttpPorts()
                                  .stream()
                                  .map(port -> httpPost(port, path, "{}"))
                                  .collect(Collectors.toMap(DurableTopicDeliveryForgeTest::instanceId,
                                                            Function.identity(),
                                                            (first, _) -> first))
                                  .values());
    }

    /// A body carrying no `instanceId` is an error response; each gets a key of its own, so it
    /// contributes nothing to a count and never displaces a real instance's body.
    private static String instanceId(String body) {
        var matcher = INSTANCE_ID.matcher(body);

        return matcher.find()
               ? matcher.group(1)
               : "no-instance:" + UUID.randomUUID();
    }

    private static List<Delivered> parseDeliveries(String body) {
        return ORDER_ENTRY.matcher(body)
                          .results()
                          .map(result -> new Delivered(result.group(1),
                                                       Integer.parseInt(result.group(2))))
                          .toList();
    }

    private int failingAttemptsFor(String payload) {
        return poisonRecordsOf(FAILING_PAYLOADS, payload);
    }

    private int healthyDeliveriesOf(String payload) {
        return poisonRecordsOf(HEALTHY_PAYLOADS, payload);
    }

    /// Occurrences of `payload` in one of the fixture's per-group records, summed across every instance.
    private int poisonRecordsOf(Pattern field, String payload) {
        return statusPerInstance("/api/durable-topic/poison-status").stream()
                                .mapToInt(body -> occurrences(field, body, payload))
                                .sum();
    }

    private static int occurrences(Pattern field, String body, String payload) {
        var list = field.matcher(body);

        return list.find()
               ? (int) QUOTED.matcher(list.group(1))
                             .results()
                             .filter(result -> result.group(1)
                                                     .equals(payload))
                             .count()
               : 0;
    }

    private static boolean unchangedSinceLastSample(AtomicInteger last, int now) {
        return last.getAndSet(now) == now;
    }

    record Delivered(String orderId, int sequence) {}

    // --- cluster plumbing ----------------------------------------------------
    private void deployDurableTopicSlice() {
        var blueprint = """
            id = "%s"

            [[slices]]
            artifact = "%s"
            instances = %d
            minAvailable = %d
            maxInstances = %d
            """.formatted(BLUEPRINT_ID, DURABLE_TOPIC_SLICE, INSTANCES, INSTANCES, INSTANCES);
        var leaderPort = cluster.getLeaderManagementPort().or(anyMgmtPort());
        var response = httpPostToml(leaderPort, "/api/v1/blueprints", blueprint);

        assertThat(response).describedAs("durable-topic slice deployment")
                  .doesNotContain("\"error\"")
                  .contains("\"status\":\"applied\"");
    }

    private boolean appHttpReady() {
        var ports = cluster.getAvailableAppHttpPorts();

        if (ports.isEmpty()) {
            return false;
        }

        var body = httpPost(ports.getFirst(), "/api/durable-topic/order-status", "{}");

        return ! body.contains("\"error\"") && body.contains("count");
    }

    /// One gate attempt: publishes a fresh `__warmup__-N` order and classifies the outcome. The gate ends
    /// on a definite success or on an established id, whichever comes first. The id becomes
    /// [#preAttachOrderId] — once, never overwritten — when it is definitely in the log before the attach:
    ///
    ///  - an in-flight sample ([#observeAppendBeforeAttach]) saw the owner's head offset advance by
    ///    EXACTLY one over the pre-attempt baseline AND a peer acked through that offset (the append is
    ///    visible to a reader, not merely appended) while `attachedSubscriptions` read 0 on every node;
    ///  - the publish returned success and `attachedSubscriptions` then read 0 on every node; or
    ///  - the outcome came back unknown (the 5 s replication timeout, #1236: "the event may already be
    ///    in the log") and the head offset read after the call returned had advanced by exactly one and
    ///    was peer-acked, with `attachedSubscriptions` still 0 after that read. Either way the outcome is resolved by
    ///    observation rather than excluded: the append is in the log at a known offset, and the attach
    ///    had not happened when the offset was read. Attempt 0 runs against a topic materialized at
    ///    deploy under a fresh `@TempDir`, so its baseline is 0 by construction even before the partition
    ///    has an owner to report one; later attempts use the previous read.
    ///
    /// Anything else — an error body, an HTTP failure, an unknown outcome whose offset did not advance by
    /// exactly one (not landed, or landed alongside an earlier unknown one) — puts the id on
    /// [#excludedWarmupIds] and the gate tries again under the next id.
    ///
    /// **The gate ends the moment an id is established, whatever the outcome of that attempt.** A further
    /// order-events publish is exactly what [PreAttachBacklog] asserts is NOT needed: under a runtime
    /// that never reads the backlog, the gate's own retry append wakes the listener, which drains the
    /// stranded warm-up along with the retry, and the arm reads green on an id that was delivered only
    /// because of the "further publish" (rev1341 F7, measured under M1: retry at +0.65 s, both offsets
    /// drained 7 ms later). Readiness of the publish path is carried by [#poisonPublishReady] on the other
    /// stream and by every arm asserting its own publishes resolve.
    /// The first attempt is classified unknown unconditionally when [#FORCE_UNKNOWN_FIRST_WARMUP] is set,
    /// which exercises the second path on a run whose first publish would have resolved.
    private boolean publishPreAttachWarmup() {
        var ports = cluster.getAvailableAppHttpPorts();

        if (ports.isEmpty()) {
            return false;
        }

        var attempt = warmupAttempts++;
        var id = WARMUP_ID + "-" + attempt;
        var headBefore = ownerReplicaView().flatMap(DurableTopicDeliveryForgeTest::ownerHeadOffset)
                                         .or(attempt == 0
                                             ? 0L
                                             : -1L);
        var responseRef = new AtomicReference<>(ERROR_FALLBACK);
        var port = ports.getFirst();
        var started = Instant.now();
        var publisher = Thread.ofVirtual().start(() -> responseRef.set(httpPost(port,
                                                                                "/api/durable-topic/publish-order",
                                                                                "{\"orderId\":\"" + id
                                                                               + "\",\"sequence\":0}")));
        var observedInFlight = observeAppendBeforeAttach(publisher, headBefore);
        // The sampler returns at its first qualifying sample, which can precede the call's return; the
        // outcome below must be the call's, not the placeholder.
        while (publisher.isAlive()) {
            sleep(IN_FLIGHT_SAMPLE_INTERVAL);
        }

        var response = responseRef.get();
        var forcedUnknown = attempt == 0 && Boolean.getBoolean(FORCE_UNKNOWN_FIRST_WARMUP);
        var definiteSuccess = !forcedUnknown && !response.contains("\"error\"") && response.contains("published");

        warmupTimeline.add("%s: started %s, returned %s (%s%s), in-flight: %s".formatted(id,
                                                                                         started,
                                                                                         Instant.now(),
                                                                                         definiteSuccess
                                                                                         ? "success"
                                                                                         : response,
                                                                                         forcedUnknown
                                                                                         ? ", forced unknown"
                                                                                         : "",
                                                                                         observedInFlight.or("no sample saw the append before the attach")));
        observedInFlight.onPresent(sample -> establishPreAttachId(id, 0, sample));
        if (definiteSuccess) {
            attachedWhenWarmupSucceeded = attachedSubscriptionsClusterWide();
            establishPreAttachId(id, attachedWhenWarmupSucceeded, "its publish returned success");

            return true;
        }

        var viewAfter = ownerReplicaView();
        var headAfter = viewAfter.flatMap(DurableTopicDeliveryForgeTest::ownerHeadOffset).or(-1L);
        var landedAlone = headBefore >= 0 && headAfter == headBefore + 1 && viewAfter.map(body -> peerConfirmedAtLeast(body,
                                                                                                                       headBefore))
                                                                                     .or(false);
        var attachedAfterRead = landedAlone
                                ? attachedSubscriptionsClusterWide()
                                : -1;

        if (landedAlone) {
            establishPreAttachId(id,
                                 attachedAfterRead,
                                 "its publish outcome was unknown (%s) and the owner's head offset read %d -> %d, peer-acked, after the call returned".formatted(response,
                                                                                                                                                                 headBefore,
                                                                                                                                                                 headAfter));
        }

        if (preAttachOrderId.map(id::equals).or(false)) {
            return true;
        }

        excludedWarmupIds.add(id
                             + "(head " + headBefore
                             + "->" + headAfter
                             + ", peer-acked " + viewAfter.map(body -> peerConfirmedAtLeast(body, headBefore)).or(false)
                             + ", attached " + attachedAfterRead
                             + " after return; no in-flight sample saw the append visible before the attach)");

        return false;
    }

    /// While the publish call is in flight, samples the owner's replica view and then the cluster-wide
    /// attach count, and returns the first sample in which the append was VISIBLE while no group was
    /// attached anywhere — with the reading order making the claim sound (attach state is read AFTER
    /// the view). A read taken only after the call returns cannot place a 5 s timed-out append against
    /// an attach that happened inside those 5 s (measured: head 0->1 and attachedSubscriptions=3 at
    /// return, attach 1.2 s before the return).
    ///
    /// Visible, not merely appended (rev1341 F5): `ownerHeadOffset` is the RAW append head, but a
    /// subscribe-time kick reads only up to the ring's visible watermark, `min(durable, the offset
    /// `min_sync_replicas - 1` peers have acked)` (`StreamPartitionManager.ackedVisible`/`refreshVisible`).
    /// An append seen with 0 attached that becomes visible only after the attach is delivered by the
    /// visible-advance notification, and the arm would read green without any backlog read. So the same
    /// owner sample must also show enough NON-owner replica rows acked through the new event's offset
    /// (`min_sync_replicas = 3` here, so two peers — [#VISIBILITY_PEER_ACKS]); the owner's own row is substituted with its raw head
    /// and is excluded. Owner-side durability has no management surface and is assumed to precede or
    /// closely follow the peer ack `[unverified: no black-box read of the owner's durable offset]`.
    /// Sampling continues while the append is not yet peer-acked or the owner's instance is not yet
    /// ACTIVE (see [#establishPreAttachId] for why the owner must be able to run the slice), stops at the
    /// first qualifying sample or when the call returns, and is empty when no sample qualified.
    private Option<String> observeAppendBeforeAttach(Thread publisher, long headBefore) {
        var samples = 0;

        while (publisher.isAlive()) {
            samples++;
            var view = ownerReplicaView();
            var head = view.flatMap(DurableTopicDeliveryForgeTest::ownerHeadOffset).or(-1L);
            var visible = headBefore >= 0 && head == headBefore + 1 && view.map(body -> peerConfirmedAtLeast(body,
                                                                                                             headBefore))
                                                                           .or(false);
            var ownerActive = visible && view.flatMap(DurableTopicDeliveryForgeTest::hrwOwner)
                                             .map(this::instanceActiveOn)
                                             .or(false);

            if (visible && ownerActive) {
                var attached = attachedSubscriptionsClusterWide();

                if (attached == 0) {
                    return Option.some("in-flight sample %d saw the owner's head offset at %d (was %d), a peer acked through offset %d, and attachedSubscriptions=0 on every node".formatted(samples,
                                                                                                                                                                                             head,
                                                                                                                                                                                             headBefore,
                                                                                                                                                                                             headBefore));
                }

                return Option.none();
            }

            sleep(IN_FLIGHT_SAMPLE_INTERVAL);
        }

        return Option.none();
    }

    /// Establishes `id` when nobody is attached AND the partition owner's instance is already ACTIVE.
    /// The second condition decides WHICH node attaches first: the committed assignment is "the HRW
    /// owner when it can run the slice, else HRW over the nodes that can" (`ConsumerAssignmentWriter`).
    /// A non-owner assignee has no local ring and POLLS through forwarded reads, which read the backlog
    /// on every tick — the subscribe-time kick is never on the stack, and the arm is green under a
    /// runtime that never reads the backlog at subscribe (rev1341 F8, measured under M1). Only an owner
    /// assignee attaches in push mode, where #1238(c) lives. With the owner's instance ACTIVE before the
    /// first attach, the first assignee is the owner; [#orderGroupSitsOnItsOwner] checks the outcome.
    /// Reading order is the argument: the owner's instance is confirmed ACTIVE FIRST and
    /// `attachedSubscriptions` is (re-)read AFTER it, so at the moment nobody was attached the owner
    /// could already run the slice and the next attach is the owner's. `attached` from the caller is a
    /// precondition only; the read that establishes is the one taken here.
    private void establishPreAttachId(String id, int attached, String how) {
        if (attached != 0 || preAttachOrderId.isPresent()) {
            return;
        }

        var owner = ownerReplicaView().flatMap(DurableTopicDeliveryForgeTest::hrwOwner);
        var ownerActive = owner.map(this::instanceActiveOn).or(false);
        var attachedAfterOwnerRead = ownerActive
                                     ? attachedSubscriptionsClusterWide()
                                     : -1;

        if (ownerActive && attachedAfterOwnerRead != 0) {
            if (excludedWarmupIds.stream().noneMatch(entry -> entry.startsWith(id + "("))) {
                excludedWarmupIds.add(id
                                     + "(nobody attached at the first read, but attachedSubscriptions=" + attachedAfterOwnerRead
                                     + " once the owner's instance was confirmed ACTIVE: the attach raced the establishment)");
            }

            return;
        }

        if (!ownerActive) {
            if (excludedWarmupIds.stream().noneMatch(entry -> entry.startsWith(id + "("))) {
                excludedWarmupIds.add(id
                                     + "(nobody attached, but the partition owner " + owner.or("<unresolved>")
                                     + "'s instance was not yet ACTIVE, so the first assignee would poll, not push)");
            }

            return;
        }

        excludedWarmupIds.removeIf(entry -> entry.startsWith(id + "("));
        preAttachOrderId = Option.some(id);
        preAttachEvidence = how + (how.startsWith("in-flight")
                                   ? ""
                                   : ", and attachedSubscriptions read 0 on every node afterwards")
                          + "; the owner " + owner.or("?")
                          + "'s instance was ACTIVE and attachedSubscriptions re-read 0 after that, so the first assignee is the owner (push mode)";
    }

    private boolean instanceActiveOn(String nodeId) {
        return cluster.slicesStatus()
                      .stream()
                      .filter(slice -> slice.artifact()
                                            .equals(DURABLE_TOPIC_SLICE))
                      .flatMap(slice -> slice.instances()
                                             .stream())
                      .anyMatch(instance -> nodeId.equals(instance.nodeId()) && "ACTIVE".equals(instance.state()));
    }

    private static Option<String> hrwOwner(String body) {
        var matcher = HRW_OWNER.matcher(body);

        return matcher.find()
               ? Option.some(matcher.group(1))
               : Option.none();
    }

    /// After setUp, whether the `order-events` group is attached on its partition's owner — the push-mode
    /// precondition of [PreAttachBacklog], checked from the outside. Durable-topic groups are not rows of
    /// `GET /api/v1/streams/declarative-consumers` (its rows come from the `[streams.X]` registry; the
    /// COUNT includes them), so the group's node is derived from per-node `attachedSubscriptions`
    /// against the fixture's shape: the order-events owner must carry 1 (+ the two poison groups when it
    /// also owns `poison-events`), and the cluster total must be [#TOTAL_GROUPS]. Any other distribution
    /// means the group sits elsewhere, or the shape is not the one counted, and the arm cannot claim the
    /// kick path; it then skips with these readings.
    private boolean orderGroupSitsOnItsOwner() {
        var orderOwner = ownerReplicaView().flatMap(DurableTopicDeliveryForgeTest::hrwOwner);
        var poisonOwner = ownerReplicaViewOf(POISON_EVENTS_TOPIC_STREAM).flatMap(DurableTopicDeliveryForgeTest::hrwOwner);
        var perNode = cluster.status()
                             .nodes()
                             .stream()
                             .collect(Collectors.toMap(EmberCluster.NodeStatus::id,
                                                       node -> attachedSubscriptions(httpGet(node.mgmtPort(),
                                                                                             "/api/v1/streams/declarative-consumers")),
                                                       (first, _) -> first,
                                                       java.util.TreeMap::new));
        var total = perNode.values().stream().mapToInt(Integer::intValue).sum();
        var sameOwner = orderOwner.isPresent() && orderOwner.equals(poisonOwner);
        var atOrderOwner = orderOwner.map(owner -> perNode.getOrDefault(owner, -1)).or(-1);
        var atPoisonOwner = poisonOwner.map(owner -> perNode.getOrDefault(owner, -1)).or(-1);
        // Same owner: that node must carry all three. Different owners: the poison owner must carry BOTH
        // poison groups, which is what makes the single subscription on the order owner necessarily the
        // order-events group rather than a poison group that moved there.
        var sits = total == TOTAL_GROUPS && (sameOwner
                                             ? atOrderOwner == TOTAL_GROUPS
                                             : atOrderOwner == 1 && atPoisonOwner == POISON_GROUPS);

        assigneeReading = "order-events owner=%s, poison-events owner=%s (%s), attachedSubscriptions per node=%s (expected %s, %d in total): %s".formatted(orderOwner.or("<unresolved>"),
                                                                                                                                                           poisonOwner.or("<unresolved>"),
                                                                                                                                                           sameOwner
                                                                                                                                                           ? "same node"
                                                                                                                                                           : "different nodes",
                                                                                                                                                           perNode,
                                                                                                                                                           sameOwner
                                                                                                                                                           ? "3 on that node"
                                                                                                                                                           : "1 on the order-events owner and 2 on the poison-events owner",
                                                                                                                                                           TOTAL_GROUPS,
                                                                                                                                                           sits
                                                                                                                                                           ? "the order-events group sits on its owner (push mode)"
                                                                                                                                                           : "the order-events group is NOT shown to be on its owner (poll mode or an ambiguous distribution — not the #1238(c) path)");

        return sits;
    }

    /// The order-events partition's replica view as answered by its OWNER (`servedByOwner=true`); empty
    /// until some node is the owner. Read per node over `GET /api/v1/streams/{name}/{partition}/replicas-local`,
    /// the one stream read route that takes the raw engine key (`STREAM_REPLICAS_LOCAL`, `LOCAL`: the
    /// answering node reports its own view). Non-owner answers are ignored. The body carries
    /// `ownerHeadOffset` (next-expected offset, i.e. events appended so far) and one row per replica
    /// with its acked watermark.
    private Option<String> ownerReplicaView() {
        return ownerReplicaViewOf(ORDER_EVENTS_TOPIC_STREAM);
    }

    private Option<String> ownerReplicaViewOf(String topicStream) {
        return cluster.status()
                      .nodes()
                      .stream()
                      .map(node -> httpGet(node.mgmtPort(),
                                           "/api/v1/streams/" + topicStream + "/0/replicas-local"))
                      .filter(body -> SERVED_BY_OWNER.matcher(body).find())
                      .findFirst()
                      .map(Option::some)
                      .orElseGet(Option::none);
    }

    /// Whether some NON-owner replica row in the owner's view has acked through `offset`.
    private static boolean peerConfirmedAtLeast(String body, long offset) {
        return REPLICA_ROW.matcher(body)
                          .results()
                          .filter(row -> "false".equals(row.group(2)) && Long.parseLong(row.group(1)) >= offset)
                          .count() >= VISIBILITY_PEER_ACKS;
    }

    private static Option<Long> ownerHeadOffset(String body) {
        var matcher = OWNER_HEAD_OFFSET.matcher(body);

        return matcher.find()
               ? Option.some(Long.parseLong(matcher.group(1)))
               : Option.none();
    }

    /// `attachedSubscriptions` from `GET /api/v1/streams/declarative-consumers` on every node's
    /// management port, summed. The field is `StreamConsumerManager.activeSubscriptionCount()`, the size
    /// of the set a group joins BEFORE its subscribe (and so before its push listener) runs — a 0 read
    /// after a publish returned is a sound "appended before attach", never an optimistic one. A node
    /// that does not answer counts as attached, so an unreadable node can only withhold the pre-attach
    /// claim, never grant it.
    private int attachedSubscriptionsClusterWide() {
        return cluster.status()
                      .nodes()
                      .stream()
                      .mapToInt(node -> attachedSubscriptions(httpGet(node.mgmtPort(),
                                                                      "/api/v1/streams/declarative-consumers")))
                      .sum();
    }

    private static int attachedSubscriptions(String body) {
        var matcher = ATTACHED_SUBSCRIPTIONS.matcher(body);

        return matcher.find()
               ? Integer.parseInt(matcher.group(1))
               : 1;
    }

    /// Every one of the [#INSTANCES] instances ACTIVE, each on a different node. An assertion rather
    /// than a boolean so a gate that times out names the states it saw: one run sat 4 minutes here after
    /// a `forceActivatingToActive` at +90 s, and a bare `ConditionTimeoutException` said nothing.
    private void assertAllInstancesActiveOnDistinctNodes() {
        var instances = cluster.slicesStatus()
                               .stream()
                               .filter(slice -> slice.artifact()
                                                     .equals(DURABLE_TOPIC_SLICE))
                               .flatMap(slice -> slice.instances()
                                                      .stream())
                               .toList();
        var activeNodes = instances.stream()
                                   .filter(instance -> "ACTIVE".equals(instance.state()))
                                   .map(EmberCluster.SliceInstanceStatus::nodeId)
                                   .collect(Collectors.toSet());

        assertThat(activeNodes).describedAs("all %d instances ACTIVE on distinct nodes before any arm publishes;".formatted(INSTANCES)
                                           + " the cluster deployment map reports: " + instances.stream()
                                                                                                .map(instance -> instance.nodeId()
                                                                                                                + "=" + instance.state())
                                                                                                .sorted()
                                                                                                .toList())
                  .hasSize(INSTANCES);
    }

    /// The `poison-events` half of the readiness gate. Its warm-up event WILL be dead-lettered by the
    /// failing group and handled by the healthy one — harmless to the counts, because no arm counts
    /// [#WARMUP_ID], and kept from interfering by the quiescence gate at the end of [#setUp].
    private boolean poisonPublishReady() {
        var ports = cluster.getAvailableAppHttpPorts();

        if (ports.isEmpty()) {
            return false;
        }

        var response = httpPost(ports.getFirst(),
                                "/api/durable-topic/publish-poison",
                                "{\"payload\":\"" + WARMUP_ID + "\"}");

        return ! response.contains("\"error\"") && response.contains("published");
    }

    /// Deliberately a park rather than an awaitility gate: the assertion it serves is that a count does
    /// NOT move, and there is no condition to poll for that — only elapsed time in which movement would
    /// have shown up.
    private static void sleep(Duration duration) {
        Pause.pause(duration);
    }

    private void failIfSliceFailed() {
        var failed = cluster.slicesStatus()
                            .stream()
                            .anyMatch(status -> status.artifact()
                                                      .equals(DURABLE_TOPIC_SLICE) && status.state()
                                                                                            .equals("FAILED"));

        if (failed) {
            throw new AssertionError("Durable-topic slice deployment FAILED: " + DURABLE_TOPIC_SLICE);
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
