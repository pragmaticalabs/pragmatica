// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.ember;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import org.pragmatica.aether.artifact.Artifact;
import org.pragmatica.aether.config.RepositoryType;
import org.pragmatica.aether.deployment.membership.ntt.QuorumLossSnapshot;
import org.pragmatica.aether.ember.MinorityWorkFactory.Run;
import org.pragmatica.aether.ember.MinorityWorkFactory.Work;
import org.pragmatica.aether.invoke.ScheduledTaskManager;
import org.pragmatica.aether.invoke.ScheduledTaskManager.SchedulerPhase;
import org.pragmatica.aether.node.AetherNode;
import org.pragmatica.aether.slice.ExecutionMode;
import org.pragmatica.aether.slice.SliceState;
import org.pragmatica.aether.slice.kvstore.AetherKey;
import org.pragmatica.aether.slice.kvstore.AetherValue;
import org.pragmatica.aether.slice.resource.ResourceAddress;
import org.pragmatica.aether.stream.StreamWriteRouter;
import org.pragmatica.config.source.MapConfigSource;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.io.TimeSpan;
import org.pragmatica.lang.type.TypeToken;

import org.assertj.core.api.SoftAssertions;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import static org.pragmatica.aether.ember.StreamTripwireSupport.awaitUntil;
import static org.pragmatica.aether.ember.StreamTripwireSupport.engineKey;
import static org.assertj.core.api.Assertions.assertThat;


/// #3857: five cores split 2|3, with the leader on the side of two. No later than the moment its serving gate closes, a node of that side has
/// stopped starting slice work of every kind: stream events, topic messages, the scheduled task every node runs, and calls made on the node
/// itself. The gate closes one quorum timeout (15 s) after the last majority heartbeat; nothing here promises a stop at once. The task only the
/// leader starts is held to less: it ends with the loss, because each start needs a claim the side of two cannot commit.
///
/// **The window.** Per node it opens [#GATE_BOUND_MS] (for the leader's task [#LEADER_BOUND_MS]) after the node itself counts fewer cores than
/// a majority ([AetherNode#quorumLossSnapshot]), and it closes [#WATCH_MS] after that count or when the node leaves the cluster, whichever is
/// first. The fixed end comes before the replacements the side of three asks for can join, since one that joins would give the side of two its
/// majority back; the count is asserted to stay below the majority throughout. A node that has left runs nothing, so a build whose nodes exit
/// within the bound passes too, with an empty window.
///
/// **Why nothing seen means nothing ran.** Every kind keeps being offered work inside the window. Calls and publishes are made on each node every
/// [#OFFER_MS] and the ones made inside the window are counted, the task timers are due every second, and the partitions the side owns still
/// hold events when the window opens. The same probes see every kind run on that side before the cut, and on the side of three after it.
///
/// **Layers.** Several mechanisms stop the same work, so counting starts alone cannot tell that one of them is gone. Two are therefore read
/// directly inside the window as well: the scheduler is dormant, and no stream consumer is attached.
///
/// **Not covered.** Events may be delivered twice while the sides overlap: stream consumers are at-least-once. A run of the leader's task that is
/// executing on a node of the smaller side while the leader is on the larger one is not exercised here.
///
/// **How the cut is made.** As in [EmberFailureDepartureTest]: [AetherNode#partitionFrom] on both ends of each of the six links drops the
/// traffic, and each end is given the verdict (SWIM faulty and liveness gone) it would reach by itself, because the QUIC connections stay up.
/// The verdict is the injected part. The link between the two stays, so each still sees one peer.
@PortBudget
class EmberMinorityRunsNoSliceWorkTest {
    private static final int CORES = 5;
    /// Auto-heal may start replacements beside the original cores.
    private static final int SLOTS = 2 * CORES;
    private static final int MGMT_OFFSET = 40;
    private static final int APP_OFFSET = 80;

    private static final EmberTestPorts.Block PORTS = new EmberTestPorts.Block(EmberTestPorts.POOL_FIRST,
                                                                               EmberTestPorts.POOL_LAST,
                                                                               EmberTestPorts.POOL_STEP,
                                                                               SLOTS,
                                                                               MGMT_OFFSET,
                                                                               APP_OFFSET);

    private static final TimeSpan START_BOUND = TimeSpan.timeSpan(180).seconds();
    private static final TimeSpan STOP_BOUND = TimeSpan.timeSpan(60).seconds();
    private static final TimeSpan CALL_BOUND = TimeSpan.timeSpan(10).seconds();
    private static final TimeSpan BACKLOG_BOUND = TimeSpan.timeSpan(60).seconds();
    private static final long STATE_BOUND_MS = 120_000L;
    /// Past `AetherNode.COLD_BOOT_CONVERGENCE_WINDOW_MS` (75 s), measured from cluster start: quorum loss is deferred until then.
    private static final long COLD_BOOT_CLEARANCE_MS = 85_000L;
    /// From the cut to the end of both windows: the loss is counted within seconds, and the watch follows it.
    private static final long CUT_BOUND_MS = 120_000L;
    /// The quorum timeout, 15 ticks of 1 s after the last majority heartbeat, plus 2 s for the tick in progress and a loaded host.
    private static final long GATE_BOUND_MS = 17_000L;
    /// The leader's task may start for a moment longer than the count takes to change.
    private static final long LEADER_BOUND_MS = 1_000L;
    /// Replacements were seen to be requested 28 s after the loss.
    private static final long WATCH_MS = 24_000L;
    private static final long MIN_WINDOW_MS = 5_000L;
    private static final long OFFER_MS = 100L;
    private static final long POLL_MS = 10L;
    /// At one event per [MinorityWorkFactory#EVENT_HOLD], the backlog of one partition lasts 100 s.
    private static final int EVENTS_PER_PARTITION = 200;
    private static final int PARTITIONS = 10;
    /// The incarnation of the injected verdict: no refutation exceeds it.
    private static final long UNREFUTABLE = Long.MAX_VALUE;
    private static final Artifact SLICE = Artifact.artifact("org.example:minority-work-slice:1.0.0").unwrap();
    private static final String STREAM = "minority-work";
    private static final String GROUP = "minority-work-group";
    private static final String TOPIC = "ember:minority-topic:1.0.0";

    private static final TypeToken<Unit> UNIT = new TypeToken<>() {};

    @TempDir
    Path repository;

    private final Queue<Offer> offers = new ConcurrentLinkedQueue<>();
    private final Queue<Sample> samples = new ConcurrentLinkedQueue<>();
    private final ScheduledExecutorService offering = Executors.newSingleThreadScheduledExecutor();
    private EmberCluster cluster;

    /// One piece of work a test thread asked a node to do.
    private record Offer(Work work, NodeId node, long atNs, Promise<Unit> answer) {
        static Offer offer(Work work, NodeId node, long atNs, Promise<Unit> answer) {
            return new Offer(work, node, atNs, answer);
        }

        String outcome() {
            return answer.isResolved()
                   ? answer.await()
                           .fold(cause -> cause.getClass()
                                               .getSimpleName(),
                                 _ -> "accepted")
                   : "unanswered";
        }
    }

    /// What a node of the side of two reported about itself at one moment of the cut.
    private record Sample(NodeId node, long atNs, boolean noMajority, SchedulerPhase scheduler, int consumers) {
        static Sample sample(AetherNode node) {
            return new Sample(node.self(),
                              System.nanoTime(),
                              countsNoMajority(node),
                              StreamTripwireSupport.component(node, "scheduledTaskManager", ScheduledTaskManager.class).schedulerPhase(),
                              node.streamConsumerManager().activeSubscriptionCount());
        }
    }

    /// When a node of the side of two lost quorum, and when it left or the watch of it ended.
    private record Window(long lostAtNs, long endsAtNs, boolean exited) {
        static Window window(long lostAtNs, Option<Long> leftAtNs) {
            var watchEndNs = after(lostAtNs, WATCH_MS);
            var exitedFirst = leftAtNs.filter(at -> at < watchEndNs);

            return new Window(lostAtNs, exitedFirst.or(watchEndNs), exitedFirst.isPresent());
        }

        boolean holds(long atNs) {
            return atNs > opensAtNs() && atNs < endsAtNs;
        }

        boolean holds(Run run) {
            return run.work() == Work.LEADER_TASK
                   ? run.atNs() > after(lostAtNs, LEADER_BOUND_MS) && run.atNs() < endsAtNs
                   : holds(run.atNs());
        }

        boolean cut(long atNs) {
            return atNs > lostAtNs && atNs < endsAtNs;
        }

        long opensAtNs() {
            return after(lostAtNs, GATE_BOUND_MS);
        }

        long lengthMs() {
            return Math.max(0L, TimeUnit.NANOSECONDS.toMillis(endsAtNs - opensAtNs()));
        }

        private static long after(long atNs, long ms) {
            return atNs + TimeUnit.MILLISECONDS.toNanos(ms);
        }
    }

    @BeforeEach
    void forgetEarlierRuns() {
        MinorityWorkFactory.reset();
    }

    @AfterEach
    void tearDown() {
        offering.shutdownNow();
        if (cluster != null) {
            cluster.allNodes().forEach(node -> node.partitionFrom(Set.of()));
            assertThat(cluster.stop().await(STOP_BOUND).fold(Cause::message, _ -> "stopped")).isEqualTo("stopped");
        }
    }

    @Test
    @Timeout(900)
    void sideOfTwo_startsNoSliceWork_onceItsServingGateHasClosed() throws IOException {
        var startedAtNs = startWithTheSlice();
        var cores = List.copyOf(cluster.allNodes());
        var instances = instances(cores);

        declareWork(cores);
        offerWork(cores, instances);
        cores.forEach(node -> awaitRuns(instances.get(node.self()),
                                        Set.of(Work.TOPIC_MESSAGE, Work.EVERY_NODE_TASK, Work.LOCAL_CALL)));
        StreamTripwireSupport.sleepQuietly(Math.max(0L,
                                                    COLD_BOOT_CLEARANCE_MS - StreamTripwireSupport.elapsedMs(startedAtNs)));
        publishBacklog();
        var two = sideOfTwo(cores, instances);
        var three = cores.stream().filter(node -> !two.contains(node)).toList();
        var instancesOfTwo = instancesOf(two, instances);
        var instancesOfThree = instancesOf(three, instances);

        awaitUntil(() -> kinds(instancesOfTwo, 0L).containsAll(List.of(Work.values())),
                   STATE_BOUND_MS,
                   "control: every kind of work runs on the side of two before the cut");
        var ownedByTwo = partitionsOwnedBy(two);
        var windows = cutUntilWatched(two, three);
        var lastOpenNs = windows.values().stream().mapToLong(Window::opensAtNs).max().orElseThrow();

        awaitUntil(() -> everyKindRunsWhileCut(two, three, instancesOfThree, lastOpenNs),
                   STATE_BOUND_MS,
                   "control: every kind of work runs on the side of three once the side of two has stopped");
        two.forEach(node -> System.out.println(described(node,
                                                         instances.get(node.self()),
                                                         windows.get(node.self()))));
        assertOfferedInside(two, windows, instances, ownedByTwo);
        assertNothingStarted(two, windows, instances);
    }

    private static boolean everyKindRunsWhileCut(List<AetherNode> two,
                                                 List<AetherNode> three,
                                                 List<String> instancesOfThree,
                                                 long sinceNs) {
        holdCut(two, three);

        return kinds(instancesOfThree, sinceNs).containsAll(List.of(Work.values()));
    }

    private void assertOfferedInside(List<AetherNode> two,
                                     Map<NodeId, Window> windows,
                                     Map<NodeId, String> instances,
                                     Set<Integer> ownedByTwo) {
        two.stream()
           .map(AetherNode::self)
           .filter(node -> !windows.get(node)
                                   .exited())
           .forEach(node -> assertOfferedInside(node,
                                                windows.get(node)));
        var firstLossNs = windows.values().stream().mapToLong(Window::lostAtNs).min().orElseThrow();
        var lastOpenNs = windows.values().stream().mapToLong(Window::opensAtNs).max().orElseThrow();

        assertThat(ownedByTwo.stream()
                             .filter(partition -> pendingAt(partition,
                                                            instancesOf(two, instances),
                                                            firstLossNs,
                                                            lastOpenNs))
                             .toList()).as("partitions the side of two owned and consumed at its loss, with events left for it when the window opened (owned: %s)",
                                           ownedByTwo)
                  .isNotEmpty();
    }

    private void assertOfferedInside(NodeId node, Window window) {
        assertThat(window.lengthMs()).as("%s: the window in ms", node).isGreaterThan(MIN_WINDOW_MS);
        for (var work : List.of(Work.LOCAL_CALL, Work.TOPIC_MESSAGE)) {
            assertThat(offers.stream()
                             .filter(offer -> offer.work() == work
                                              && offer.node()
                                                      .equals(node)
                                              && window.holds(offer.atNs()))
                             .count()).as("%s: offers of %s inside the window", node, work)
                      .isGreaterThan(MIN_WINDOW_MS / OFFER_MS / 2);
        }
    }

    private void assertNothingStarted(List<AetherNode> two,
                                      Map<NodeId, Window> windows,
                                      Map<NodeId, String> instances) {
        var softly = new SoftAssertions();

        for (var node : two) {
            var window = windows.get(node.self());

            for (var work : Work.values()) {
                var started = runsOf(instances.get(node.self())).stream()
                                    .filter(run -> run.work() == work && window.holds(run))
                                    .toList();

                softly.assertThat(started.size())
                      .as("%s: %s started on the side of two inside its window",
                          node.self(),
                          work)
                      .isZero();
            }

            softly.assertThat(samplesOf(node).filter(sample -> window.cut(sample.atNs()) && !sample.noMajority())
                                       .count())
                  .as("%s: moments of the cut at which it counted a majority",
                      node.self())
                  .isZero();
            softly.assertThat(samplesOf(node).filter(sample -> window.holds(sample.atNs()))
                                       .map(Sample::scheduler)
                                       .filter(phase -> phase != SchedulerPhase.DORMANT)
                                       .distinct())
                  .as("%s: phases of its scheduler inside the window other than dormant",
                      node.self())
                  .isEmpty();
            softly.assertThat(samplesOf(node).filter(sample -> window.holds(sample.atNs()))
                                       .mapToInt(Sample::consumers)
                                       .max()
                                       .orElse(0))
                  .as("%s: stream consumers attached inside the window",
                      node.self())
                  .isZero();
        }

        softly.assertAll();
    }

    private Stream<Sample> samplesOf(AetherNode node) {
        return samples.stream()
                      .filter(sample -> sample.node()
                                              .equals(node.self()));
    }

    /// What a node did and refused around its loss, printed with the result.
    private String described(AetherNode node, String instance, Window window) {
        var last = runsOf(instance).stream()
                         .collect(Collectors.toMap(Run::work,
                                                   run -> TimeUnit.NANOSECONDS.toMillis(run.atNs() - window.lostAtNs()),
                                                   Math::max,
                                                   TreeMap::new));
        var inside = runsOf(instance).stream()
                           .filter(window::holds)
                           .collect(Collectors.groupingBy(Run::work,
                                                          Collectors.counting()));
        var outcomes = offers.stream()
                             .filter(offer -> offer.node()
                                                   .equals(node.self()) && window.holds(offer.atNs()))
                             .collect(Collectors.groupingBy(offer -> offer.work() + " " + offer.outcome(),
                                                            Collectors.counting()));

        return "minority-work " + node.self()
             + ": window " + window.lengthMs()
             + " ms, exited " + window.exited()
             + "; last start per kind, ms after the loss: " + last
             + "; starts inside the window: " + inside
             + "; offers inside the window: " + outcomes;
    }

    /// Cuts the six links and samples the side of two until the window of both nodes has ended.
    private Map<NodeId, Window> cutUntilWatched(List<AetherNode> two, List<AetherNode> three) {
        var lostAt = new LinkedHashMap<NodeId, Long>();
        var leftAt = new LinkedHashMap<NodeId, Long>();
        var deadline = System.currentTimeMillis() + CUT_BOUND_MS;

        two.forEach(node -> node.partitionFrom(ids(three)));
        three.forEach(node -> node.partitionFrom(ids(two)));
        while (!ids(two).stream().allMatch(node -> ended(node, lostAt, leftAt)) && System.currentTimeMillis() < deadline) {
            holdCut(two, three);
            for (var node : two) {
                if (countsNoMajority(node)) {
                    lostAt.putIfAbsent(node.self(), System.nanoTime());
                }

                if (cluster.getNode(node.self().id()).isEmpty()) {
                    leftAt.putIfAbsent(node.self(), System.nanoTime());
                } else {
                    samples.add(Sample.sample(node));
                }
            }

            StreamTripwireSupport.sleepQuietly(POLL_MS);
        }

        assertThat(lostAt.keySet()).as("nodes of the side of two that lost quorum").isEqualTo(ids(two));

        return two.stream()
                  .collect(Collectors.toMap(AetherNode::self,
                                            node -> Window.window(lostAt.get(node.self()),
                                                                  Option.option(leftAt.get(node.self())))));
    }

    private static boolean ended(NodeId node, Map<NodeId, Long> lostAt, Map<NodeId, Long> leftAt) {
        return Option.option(lostAt.get(node))
                     .map(lost -> Window.window(lost,
                                                Option.option(leftAt.get(node))))
                     .filter(window -> System.nanoTime() >= window.endsAtNs())
                     .isPresent();
    }

    private static void holdCut(List<AetherNode> two, List<AetherNode> three) {
        for (var node : two) {
            for (var peer : three) {
                holdFailed(node, peer.self());
                holdFailed(peer, node.self());
            }
        }
    }

    private static void holdFailed(AetherNode observer, NodeId peer) {
        if (!"Dead".equals(observer.membershipFsm().memberStates().get(peer))) {
            observer.membershipFsm().onSwimFaulty(peer, UNREFUTABLE);
            observer.membershipFsm().onLivenessGone(peer);
        }
    }

    /// The leader, and the other core that consumed the most stream events.
    private List<AetherNode> sideOfTwo(List<AetherNode> cores, Map<NodeId, String> instances) {
        awaitUntil(() -> MinorityWorkFactory.runs()
                                            .stream()
                                            .filter(run -> run.work() == Work.STREAM_EVENT)
                                            .count() > PARTITIONS,
                   STATE_BOUND_MS,
                   "the stream is consumed");
        var leader = leader();
        var companion = cores.stream()
                             .filter(node -> !node.self()
                                                  .equals(leader.self()))
                             .max(Comparator.comparingLong(node -> runsOf(instances.get(node.self())).stream()
                                                                         .filter(run -> run.work() == Work.STREAM_EVENT)
                                                                         .count()))
                             .orElseThrow();

        return List.of(leader, companion);
    }

    private Set<Integer> partitionsOwnedBy(List<AetherNode> nodes) {
        return IntStream.range(0, PARTITIONS)
                        .filter(partition -> StreamTripwireSupport.committedRecord(cluster,
                                                                                   engineKey(STREAM),
                                                                                   partition)
                                                                  .filter(record -> ids(nodes).contains(record.owner()))
                                                                  .isPresent())
                        .boxed()
                        .collect(Collectors.toSet());
    }

    /// Whether the latest event of `partition` handled before `lostAtNs` ran on one of `instances`, which had not been given every event of it
    /// by `opensAtNs`. What the side of three handles meanwhile does not count: the side of two cannot see it.
    private static boolean pendingAt(int partition, Collection<String> instances, long lostAtNs, long opensAtNs) {
        var handled = MinorityWorkFactory.runs()
                                         .stream()
                                         .filter(run -> run.work() == Work.STREAM_EVENT && run.input()
                                                                                              .startsWith(partition
                                                                                                         + ":"))
                                         .toList();

        return handled.stream()
                      .filter(run -> run.atNs() < lostAtNs)
                      .max(Comparator.comparingLong(Run::atNs))
                      .filter(run -> instances.contains(run.instance()))
                      .isPresent()
               && handled.stream()
                         .filter(run -> run.atNs() < opensAtNs && instances.contains(run.instance()))
                         .map(Run::input)
                         .distinct()
                         .count() < EVENTS_PER_PARTITION;
    }

    /// Calls and publishes on every core, for as long as the test runs.
    private void offerWork(List<AetherNode> cores, Map<NodeId, String> instances) {
        offering.scheduleAtFixedRate(() -> cores.forEach(node -> offerTo(node,
                                                                         instances.get(node.self()))),
                                     0L,
                                     OFFER_MS,
                                     TimeUnit.MILLISECONDS);
    }

    private void offerTo(AetherNode node, String instance) {
        offers.add(Offer.offer(Work.LOCAL_CALL,
                               node.self(),
                               System.nanoTime(),
                               node.sliceInvoker().invokeLocal(SLICE, Work.LOCAL_CALL.method(), "call", UNIT)));
        offers.add(Offer.offer(Work.TOPIC_MESSAGE,
                               node.self(),
                               System.nanoTime(),
                               MinorityWorkFactory.publisherOf(instance).publish("message")));
    }

    /// The rows production writes from a slice's manifest when a node activates it, which a jar without a manifest does not carry.
    private void declareWork(List<AetherNode> cores) {
        var leader = leader();
        var topic = ResourceAddress.resourceAddress(TOPIC).unwrap();

        StreamTripwireSupport.createStream(leader,
                                           StreamTripwireSupport.smallRingStream(STREAM, PARTITIONS, 10_000L, 3_600_000L));
        WorkerConsumerSlice.commit(leader,
                                   AetherKey.StreamRegistrationKey.streamRegistrationKey(engineKey(STREAM),
                                                                                         "minoritystream",
                                                                                         SLICE,
                                                                                         Work.STREAM_EVENT.method()),
                                   AetherValue.StreamRegistrationValue.streamRegistrationValue(leader.self(),
                                                                                               GROUP,
                                                                                               false,
                                                                                               "java.lang.String"));
        cores.forEach(node -> WorkerConsumerSlice.commit(leader,
                                                         AetherKey.TopicSubscriptionKey.topicSubscriptionKey(topic,
                                                                                                             SLICE,
                                                                                                             Work.TOPIC_MESSAGE.method(),
                                                                                                             node.self()),
                                                         AetherValue.TopicSubscriptionValue.topicSubscriptionValue(node.self())));
        declareTask(leader, Work.EVERY_NODE_TASK, ExecutionMode.ALL);
        declareTask(leader, Work.LEADER_TASK, ExecutionMode.SINGLE);
    }

    private static void declareTask(AetherNode leader, Work work, ExecutionMode mode) {
        WorkerConsumerSlice.commit(leader,
                                   AetherKey.ScheduledTaskKey.scheduledTaskKey("minority" + work.method()
                                                                                                .name()
                                                                                                .toLowerCase(),
                                                                               SLICE,
                                                                               work.method()),
                                   AetherValue.ScheduledTaskValue.intervalTask(leader.self(), "1s", mode));
    }

    private void publishBacklog() {
        var leader = leader();
        var bridge = leader.invocationHandler().localSlice(SLICE).unwrap();
        var router = StreamTripwireSupport.component(leader, "streamWriteRouter", StreamWriteRouter.class);

        for (var partition = 0; partition < PARTITIONS; partition++) {
            var target = partition;
            var payloads = IntStream.range(0, EVENTS_PER_PARTITION)
                                    .mapToObj(event -> bridge.encode(target + ":" + event)
                                                             .await(CALL_BOUND)
                                                             .unwrap())
                                    .toList();

            StreamTripwireSupport.publishOnceActivated(() -> router.publish(engineKey(STREAM),
                                                                            target,
                                                                            payloads.getFirst(),
                                                                            System.currentTimeMillis())).unwrap();
            var rest = new ArrayList<Promise<Long>>();

            payloads.stream()
                    .skip(1)
                    .forEach(payload -> rest.add(router.publish(engineKey(STREAM),
                                                                target,
                                                                payload,
                                                                System.currentTimeMillis())));
            var published = Promise.allOf(rest).await(BACKLOG_BOUND).unwrap();

            assertThat(published).as("the backlog of partition %d is written", target).allMatch(Result::isSuccess);
        }
    }

    private long startWithTheSlice() throws IOException {
        WorkerConsumerSlice.stageJar(repository, SLICE, MinorityWorkFactory.class.getName());
        cluster = EmberTestPorts.startedCluster(PORTS, this::stagedCluster, START_BOUND);
        var startedAtNs = System.nanoTime();

        awaitUntil(() -> cluster.currentLeader()
                                .isPresent(),
                   STATE_BOUND_MS,
                   "a leader");
        var applied = StreamTripwireSupport.post(cluster.getLeaderManagementPort().unwrap(),
                                                 "/api/v1/blueprints",
                                                 "application/toml",
                                                 """
            id = "org.example:minority-work-app:1.0.0"
            [[slices]]
            artifact = "%s"
            instances = %d
            """.formatted(SLICE.asString(), CORES));

        assertThat(applied.acked()).as("the blueprint is applied: %s", applied).isTrue();
        awaitUntil(() -> activeRows() == CORES, STATE_BOUND_MS, "the slice is ACTIVE on every node");

        return startedAtNs;
    }

    private EmberCluster stagedCluster(int basePort) {
        var created = EmberCluster.emberCluster(CORES, basePort, basePort + MGMT_OFFSET, basePort + APP_OFFSET, "t3857m");

        assertThat(created.withSliceRepositories(List.of(RepositoryType.Staged.staged(repository,
                                                                                      Set.of(SLICE))))
                          .isSuccess()).isTrue();
        assertThat(created.withConfigSource(new MapConfigSource("minority-work",
                                                                Map.of(MinorityWorkFactory.TOPIC_SECTION + ".topic_name",
                                                                       TOPIC),
                                                                10))
                          .isSuccess()).isTrue();

        return created;
    }

    /// The instance each node serves, asked on the node itself.
    private static Map<NodeId, String> instances(List<AetherNode> nodes) {
        return nodes.stream()
                    .collect(Collectors.toMap(AetherNode::self, EmberMinorityRunsNoSliceWorkTest::instance));
    }

    private static String instance(AetherNode node) {
        var answer = node.sliceInvoker()
                         .invokeLocal(SLICE, MinorityWorkFactory.WHO, "who", MinorityWorkFactory.TEXT)
                         .await(CALL_BOUND);

        assertThat(answer.isSuccess()).as("%s serves the slice: %s", node.self(), answer).isTrue();

        return answer.unwrap();
    }

    private static void awaitRuns(String instance, Set<Work> kinds) {
        awaitUntil(() -> kinds(List.of(instance), 0L).containsAll(kinds),
                   STATE_BOUND_MS,
                   "control: " + kinds + " run on instance " + instance + " before the cut");
    }

    private static Set<Work> kinds(Collection<String> instances, long sinceNs) {
        return MinorityWorkFactory.runs()
                                  .stream()
                                  .filter(run -> instances.contains(run.instance()) && (sinceNs == 0L || run.atNs() > sinceNs))
                                  .map(Run::work)
                                  .collect(Collectors.toSet());
    }

    private static List<Run> runsOf(String instance) {
        return MinorityWorkFactory.runs()
                                  .stream()
                                  .filter(run -> run.instance()
                                                    .equals(instance))
                                  .toList();
    }

    private static List<String> instancesOf(List<AetherNode> nodes, Map<NodeId, String> instances) {
        return nodes.stream()
                    .map(node -> instances.get(node.self()))
                    .toList();
    }

    private static Set<NodeId> ids(List<AetherNode> nodes) {
        return nodes.stream()
                    .map(AetherNode::self)
                    .collect(Collectors.toSet());
    }

    private static boolean countsNoMajority(AetherNode node) {
        return node.quorumLossSnapshot()
                   .filter(QuorumLossSnapshot::belowThreshold)
                   .isPresent();
    }

    private long activeRows() {
        return cluster.currentLeader()
                      .isPresent()
               ? leader().deploymentMap()
                       .byArtifact(SLICE)
                       .values()
                       .stream()
                       .filter(state -> state == SliceState.ACTIVE)
                       .count()
               : 0L;
    }

    private AetherNode leader() {
        return cluster.currentLeader()
                      .flatMap(cluster::getNode)
                      .unwrap();
    }
}
