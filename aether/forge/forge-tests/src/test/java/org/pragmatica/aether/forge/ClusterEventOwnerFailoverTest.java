// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.forge;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import java.util.stream.Collectors;

import org.pragmatica.aether.api.ClusterEvent;
import org.pragmatica.aether.ember.EmberCluster;
import org.pragmatica.aether.node.AetherNode;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.hlc.HlcClock;
import org.pragmatica.lang.Option;
import org.pragmatica.swim.SwimHealth;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;


/// #1640 live path: cluster events raised while the cluster-events partition's owner dies are not lost.
///
/// Two surviving non-owner nodes raise uniquely tagged events every 50 ms. Mid-stream the partition-0 owner is
/// killed (phase 1), and then the leader (phase 2, the ticket's scenario, whether or not it owns the partition).
/// Afterwards every tag must be in the event log exactly once, or be counted as dropped by the node that raised
/// it: sent = landed + counted drops, and nothing landed twice.
///
/// It also measures the two things the #1640 design could not settle by reading: which failure a publish to a
/// dead owner surfaces as, and whether an unknown outcome that landed anyway is ever re-sent into a duplicate.
/// Both are logged as numbers (`FAILOVER-PROBE`).
///
/// Five cores, so two kills keep a quorum of three.
@Execution(ExecutionMode.SAME_THREAD)
class ClusterEventOwnerFailoverTest {
    private static final Logger log = LoggerFactory.getLogger(ClusterEventOwnerFailoverTest.class);
    private static final String TAG = "failover-probe-";
    private static final Duration SETTLE = Duration.ofSeconds(120);
    private static final Duration LANDING = Duration.ofSeconds(90);
    private static final int NODES = 5;
    private static final Duration POLL = Duration.ofMillis(500);
    private static final Duration LOAD_BEFORE_KILL = Duration.ofSeconds(1);
    private static final Duration LOAD_AFTER_TAKEOVER = Duration.ofSeconds(2);

    private final ForgePorts portBlock = ForgePorts.forgePorts();

    private final EmberCluster cluster = EmberCluster.emberCluster(NODES,
                                                                   portBlock.cluster(),
                                                                   portBlock.mgmt(),
                                                                   portBlock.appHttp(),
                                                                   "cevent");

    private final AtomicInteger sequence = new AtomicInteger();

    @AfterEach
    void stop() {
        LifecycleAwait.bestEffort("stop cluster-event failover cluster", cluster, cluster.stop());
    }

    /// Publishes after the owner's death are held for redelivery instead of dropped, nothing is given up on inside the
    /// horizon, and no event is read twice. Since #1555 a dead owner is re-placed, so held events then land; the
    /// end-to-end delivery property is [#eventsRaisedAcrossOwnerAndLeaderDeaths_eachLandOnceOrAreCountedDropped].
    /// (The two assertions that described a release WITHOUT #1555, "no new owner" and "held > 0", were a tripwire and
    /// are deleted now that #1555 has landed.) Its retry count pins that held events are re-sent, by the 1 s tick OR
    /// the new owner's drain; it does not isolate the tick, which is pinned in the assembly by
    /// `ClusterEventRedeliveryWiringTest` and behaviourally by the Ember NO-TICK mutation arm on a head without #1555.
    /// The ownership-change drain is not observed here: with #1555 the dead owner is replaced before any event
    /// waits, so there is nothing for a drain to re-send. [unverified: ownership-change drain in a with-#1555 cluster]
    /// The aggregator's handling of the put is pinned by the unit tests
    /// `ClusterEventAggregatorTest.onStreamPartitionOwnershipPut_clusterEventsPartition0_drainsAtOnce_otherPutsDoNot`
    /// and `ClusterEventRedeliveryTest.redeliverAll_ownerChanged_resendsBeforeTheBackoff`, which call it directly, so
    /// they cannot see AetherNode's route to it (removing the route left all 1,965 aether/node testcases green). The
    /// route's presence in the assembly is pinned by `ClusterEventRedeliveryWiringTest`, which reads the assembly
    /// source, and its behaviour by the Ember NO-DRAIN-ROUTE mutation arm on a head without #1555.
    @Test
    void eventsRaisedAcrossOwnerDeath_areLandedHeldOrCounted_neverSilentlyLost() {
        startSettledCluster();
        var ownerId = owner().unwrap();
        var phase = raiseWhileKilling(ownerId, "held");
        var producers = Set.copyOf(phase.producers());

        awaitOutcomes(producers);
        var landed = landedTags();
        var accepted = sum(producers, "accepted");
        // held BEFORE delivered: an event settling between the two reads then counts in both (an overcount, safe for
        // an upper bound), never in neither (an undercount that could go falsely red).
        var held = sum(producers, "held");
        var delivered = sum(producers, "delivered");
        var dropped = producers.stream().mapToLong(id -> droppedOn(id)).sum();

        report(ownerId, "-", producers, phase.sent(), landed, dropped);
        log.info("FAILOVER-PROBE accepted={} delivered={} held={} deliveredButNotInLog={}",
                 accepted,
                 delivered,
                 held,
                 delivered - landed.size());
        // The producers also raise their own events (for example on the owner's death), so accepted >= sent.
        assertThat(accepted).as("every raised event reached redelivery").isGreaterThanOrEqualTo(phase.sent().size());
        assertThat(dropped).as("nothing was given up on inside the horizon").isZero();
        assertThat(landed.values()).as("no tag landed twice as read").allMatch(count -> count == 1L);
        // At this single read the log may hold fewer than were delivered (a settle still in flight, or the reader
        // lagging: it is EVENTUAL, min-sync 1) and, because a held event's outcome is UNKNOWN and it may already have
        // landed, up to `delivered + held`, never more (#1824: CI reds reconciled exactly to delivered + held =
        // accepted, with every tag landed once). That every sent tag is in the log is asserted below, after the held
        // events settle, not here.
        assertThat((long) landed.size()).as("the log holds no more than delivered + held")
                  .isLessThanOrEqualTo(delivered + held);
        // The relaxed bound above must not hide a redelivery stall: held events are re-sent and SETTLE, and then every
        // tag sent is in the log exactly once (#1824).
        await().atMost(LANDING).pollInterval(POLL).until(() -> sum(producers, "held") == 0L);
        // #1653, the retry drivers, read once nothing is held any more: an event held a moment ago waits 1 s for its
        // first retry. Since #1555 re-places the dead owner, a retry count above zero pins "held events
        // are re-sent, by AetherNode's 1 s tick OR the new owner's ownership-put drain", not the tick alone. The tick
        // and the drain are pinned separately in the assembly by ClusterEventRedeliveryWiringTest, and behaviourally
        // by the Ember mutation arms (NO-TICK, NO-DRAIN-ROUTE) on a head without #1555.
        assertThat(sum(producers, "retried")).as("held events were re-sent, by the 1 s tick or the new owner's drain")
                  .isPositive();
        // The reader is EVENTUAL (min-sync 1): wait for the log to catch up, and assert on the read that did.
        var settled = await().alias("every sent tag is in the log")
                           .atMost(LANDING)
                           .pollInterval(POLL)
                           .until(this::landedTags,
                                  landedNow -> landedNow.keySet()
                                                        .containsAll(phase.sent()));

        assertThat(settled.values()).as("after the held events settled, no tag landed twice as read")
                  .allMatch(count -> count == 1L);
        assertThat(settled.keySet()).as("after the held events settled, every sent tag landed")
                  .containsAll(phase.sent());
    }

    /// The full #1640 property, now that #1555 re-places a dead owner: events raised across the owner's death and then
    /// the leader's each land exactly once or are counted as dropped.
    @Test
    void eventsRaisedAcrossOwnerAndLeaderDeaths_eachLandOnceOrAreCountedDropped() {
        startSettledCluster();
        var ownerId = owner().unwrap();
        var phase1 = raiseWhileKilling(ownerId, "phase1");

        await().atMost(SETTLE)
             .until(() -> owner().isPresent() && cluster.currentLeader()
                                                        .filter(id -> !id.equals(ownerId))
                                                        .isPresent());
        var leaderId = cluster.currentLeader().unwrap();
        var phase2 = raiseWhileKilling(leaderId, "phase2");
        var sent = concat(phase1.sent(), phase2.sent());
        var producers = Set.copyOf(concat(phase1.producers(), phase2.producers()));

        await().alias("every accepted event is delivered or dropped, none is held")
             .atMost(LANDING)
             .pollInterval(POLL)
             .until(() -> producers.stream()
                                   .allMatch(this::nothingPending));
        var dropped = producers.stream().mapToLong(id -> droppedOn(id)).sum();

        report(ownerId, leaderId, producers, sent, landedTags(), dropped);
        // The reader is EVENTUAL (min-sync 1): wait for the log to catch up, and assert on the read that did.
        var landed = await().alias("sent = landed + counted drops")
                          .atMost(LANDING)
                          .pollInterval(POLL)
                          .until(this::landedTags,
                                 landedNow -> landedNow.size() + dropped >= sent.size());

        assertThat(landed.values()).as("no tag landed twice as read").allMatch(count -> count == 1L);
        assertThat(landed.keySet()).as("every landed tag was sent").isSubsetOf(Set.copyOf(sent));
        assertThat((long) landed.size() + dropped).as("sent = landed + counted drops (sent %d, landed %d, dropped %d)",
                                                      sent.size(),
                                                      landed.size(),
                                                      dropped)
                  .isEqualTo(sent.size());
    }

    private void startSettledCluster() {
        LifecycleAwait.settled("start cluster-event failover cluster", cluster, cluster.start());
        await().atMost(SETTLE).until(() -> owner().isPresent() && cluster.currentLeader()
                                                                         .isPresent());
        await().atMost(SETTLE).until(this::clusterEventsReadable);
        // Past SWIM's cold-boot rule, under which a never-HEALTHY peer's death is reported as UNKNOWN, not FAULTY. It ends
        // per observer and peer, when that observer first sees that peer HEALTHY (`SwimProtocol.recordHealthyAndEmit`).
        var waitedFrom = System.nanoTime();

        await().alias("every node has seen every peer SWIM-HEALTHY (cold-boot rule over)")
             .atMost(SETTLE)
             .until(this::everyNodeSeesEveryPeerHealthy);
        log.info("FAILOVER-PROBE every node sees every peer healthy after {} ms", millisSince(waitedFrom));
    }

    private boolean everyNodeSeesEveryPeerHealthy() {
        var nodes = cluster.allNodes();

        return nodes.size() == NODES && nodes.stream()
                                             .allMatch(node -> seesHealthy(node, nodes));
    }

    private static boolean seesHealthy(AetherNode observer, List<AetherNode> nodes) {
        return nodes.stream()
                    .map(AetherNode::self)
                    .filter(peer -> !peer.equals(observer.self()))
                    .allMatch(peer -> swimHealthy(observer, peer));
    }

    private static boolean swimHealthy(AetherNode observer, NodeId peer) {
        return observer.membershipView()
                       .get(peer)
                       .map(view -> view.swimHealth() == SwimHealth.HEALTHY)
                       .or(false);
    }

    /// Waits until every event the producers accepted has an outcome (delivered, dropped or held): a first publish still
    /// in flight may already be in the log while no counter names it.
    private void awaitOutcomes(Set<String> producers) {
        await().alias("every accepted event is delivered, dropped or held")
             .atMost(LANDING)
             .until(() -> producers.stream()
                                   .allMatch(this::everyOutcomeKnown));
    }

    /// Reads `accepted` last: an event accepted or settled between the reads then makes the sum too small, and the wait goes on.
    private boolean everyOutcomeKnown(String id) {
        var idle = counterOn(id, "inFlight") == 0L;
        var known = droppedOn(id) + counterOn(id, "delivered") + counterOn(id, "held");

        return idle && known == counterOn(id, "accepted");
    }

    private long counterOn(String id, String counter) {
        return cluster.getNode(id)
                      .map(node -> node.eventAggregator()
                                       .redeliveryCounters()
                                       .get(counter))
                      .or(0L);
    }

    private long sum(Set<String> producers, String counter) {
        return producers.stream()
                        .mapToLong(id -> counterOn(id, counter))
                        .sum();
    }

    private record Phase(List<String> sent, List<String> producers) {}

    /// Two nodes that are neither the victim nor the leader raise tagged events every 50 ms: before the kill, from the
    /// kill until the survivors have an owner and a leader other than the victim, and for a while after that takeover.
    /// The takeover, not a fixed time, ends the middle part, so it always lies inside the load.
    private Phase raiseWhileKilling(String victim, String phase) {
        var leader = cluster.currentLeader().or("");
        var producers = cluster.allNodes()
                               .stream()
                               .map(node -> node.self()
                                                .id())
                               .filter(id -> !id.equals(victim) && !id.equals(leader))
                               .limit(2)
                               .toList();
        var clocks = producers.stream()
                              .collect(Collectors.toMap(Function.identity(),
                                                        id -> HlcClock.hlcClock(new NodeId("probe-" + phase + "-" + id))));
        var sent = new ArrayList<String>();

        log.info("FAILOVER-PROBE {}: victim={} leader={} owner={} producers={}",
                 phase,
                 victim,
                 leader,
                 owner().or("?"),
                 producers);
        var start = System.nanoTime();

        raiseUntil(clocks, phase, sent, () -> hasPassed(LOAD_BEFORE_KILL, start));
        var killedAt = millisSince(start);
        var sentBeforeKill = sent.size();

        LifecycleAwait.nodeSettled("kill " + victim, cluster, cluster.killNode(victim));
        var stoppedAt = millisSince(start);
        var stopped = System.nanoTime();

        raiseUntil(clocks, phase, sent, () -> takenOverFrom(victim) || hasPassed(SETTLE, stopped));
        assertThat(takenOverFrom(victim)).as("the survivors have an owner and a leader other than %s", victim).isTrue();
        var takenOverAt = millisSince(start);
        var sentBeforeTakeover = sent.size();
        var takenOver = System.nanoTime();

        raiseUntil(clocks, phase, sent, () -> hasPassed(LOAD_AFTER_TAKEOVER, takenOver));
        log.info("FAILOVER-PROBE {} ORDER: kill at {} ms, victim stopped at {} ms, takeover seen at {} ms, load ended at {} ms; "
                + "raised before the kill={}, until the takeover={}, after it={}",
                 phase,
                 killedAt,
                 stoppedAt,
                 takenOverAt,
                 millisSince(start),
                 sentBeforeKill,
                 sentBeforeTakeover - sentBeforeKill,
                 sent.size() - sentBeforeTakeover);

        return new Phase(sent, producers);
    }

    /// Raises one tagged event per producer every 50 ms, at least once, until `done`.
    private void raiseUntil(Map<String, HlcClock> clocks, String phase, List<String> sent, BooleanSupplier done) {
        do {
            clocks.forEach((producer, clock) -> sent.add(raise(producer, clock, phase)));
            sleep(50);
        } while (!done.getAsBoolean());
    }

    private String raise(String producer, HlcClock clock, String phase) {
        var tag = TAG + phase + "-" + sequence.incrementAndGet();

        cluster.getNode(producer)
               .onPresent(node -> node.eventAggregator()
                                      .emitLocal(new ClusterEvent.AlertInjected(clock.now(),
                                                                                ClusterEvent.Severity.INFO,
                                                                                tag,
                                                                                Map.of("probe", tag))));

        return tag;
    }

    private boolean takenOverFrom(String victim) {
        return owner().filter(id -> !id.equals(victim))
                    .isPresent() && cluster.currentLeader()
                                           .filter(id -> !id.equals(victim))
                                           .isPresent();
    }

    private static boolean hasPassed(Duration duration, long sinceNanos) {
        return System.nanoTime() - sinceNanos >= duration.toNanos();
    }

    private static long millisSince(long sinceNanos) {
        return Duration.ofNanos(System.nanoTime() - sinceNanos).toMillis();
    }

    private Option<String> owner() {
        return Option.from(cluster.allNodes()
                                  .stream()
                                  .filter(node -> node.eventAggregator()
                                                      .isClusterEventsOwner())
                                  .map(node -> node.self()
                                                   .id())
                                  .findFirst());
    }

    private boolean clusterEventsReadable() {
        return cluster.allNodes()
                      .stream()
                      .findFirst()
                      .map(node -> node.eventAggregator()
                                       .events()
                                       .await()
                                       .isSuccess())
                      .orElse(false);
    }

    private boolean nothingPending(String id) {
        return everyOutcomeKnown(id) && counterOn(id, "held") == 0L;
    }

    private long droppedOn(String id) {
        return cluster.getNode(id)
                      .map(node -> node.eventAggregator()
                                       .redeliveryDropped()
                                       .values()
                                       .stream()
                                       .mapToLong(Long::longValue)
                                       .sum())
                      .or(0L);
    }

    /// Tag → times it appears in the log as read (after `events()` removes duplicates by `at`). A failed read counts as
    /// empty and is logged, so a caller that needs the tags waits for them instead of reading once.
    private Map<String, Long> landedTags() {
        return cluster.allNodes()
                      .getFirst()
                      .eventAggregator()
                      .events()
                      .await()
                      .onFailure(cause -> log.warn("FAILOVER-PROBE reading the event log failed: {}",
                                                   cause.message()))
                      .map(events -> events.stream()
                                           .filter(event -> event.summary()
                                                                 .startsWith(TAG))
                                           .collect(Collectors.groupingBy(ClusterEvent::summary,
                                                                          Collectors.counting())))
                      .or(Map.of());
    }

    private void report(String ownerId,
                        String leaderId,
                        Set<String> producers,
                        List<String> sent,
                        Map<String, Long> landed,
                        long dropped) {
        var reader = cluster.allNodes().getFirst().eventAggregator();

        log.info("FAILOVER-PROBE RESULT: killedOwner={} killedLeader={} sent={} landed={} dropped={} "
                + "duplicatesRemovedOnRead={}",
                 ownerId,
                 leaderId,
                 sent.size(),
                 landed.size(),
                 dropped,
                 reader.lastReadDuplicates());
        producers.forEach(id -> cluster.getNode(id)
                                       .map(AetherNode::eventAggregator)
                                       .onPresent(aggregator -> log.info("FAILOVER-PROBE producer {}: counters={} failuresByCause={} dropped={}",
                                                                         id,
                                                                         aggregator.redeliveryCounters(),
                                                                         aggregator.redeliveryFailuresByCause(),
                                                                         aggregator.redeliveryDropped())));
    }

    private static List<String> concat(List<String> first, List<String> second) {
        var all = new ArrayList<>(first);

        all.addAll(second);

        return all;
    }

    private static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
