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
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;
import java.util.stream.IntStream;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.pragmatica.aether.node.AetherNode;
import org.pragmatica.aether.stream.replication.ReplicationMessage;
import org.pragmatica.cluster.node.rabia.RabiaNode;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.net.WriteOutcome;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.io.TimeSpan;
import org.pragmatica.testing.Pause;
import org.pragmatica.aether.slice.generation.Epoch;

import static org.assertj.core.api.Assertions.assertThat;
import static org.pragmatica.aether.ember.StreamTripwireSupport.sleepQuietly;

/// Streams overhaul tripwire, step 2 (#2201), transport lanes: C-05 - replication, forwards and catch-up share one FORWARD
/// lane that refuses sends while it is unwritable.
///
/// What is deterministic and what is not. Whether a lane drops under real load depends on the peer's drain rate and the
/// transport's flow control, which a loopback test cannot pin. What IS deterministic is the consequence of the shared
/// lane once it is unwritable: this test puts it there itself. Node 1 sends node 2 one 16 MiB `CatchupResponse` (the
/// catch-up traffic class, 4 payloads of 4 MiB, for a stream that does not exist so the receiver ignores it) and, on the
/// same thread and straight after, 100 small `ReplicateEvents` (the replication class), 200 microseconds apart. (Writability
/// is a property of the channel's outbound buffer, which the event loop updates when it processes the big write, so sends
/// made in the same instant as the big one would still see a writable lane; the spacing lets the loop get there while the
/// peer is still draining.) The big write leaves the stream unwritable, so the small sends find
/// the lane unwritable, and `QuicClusterNetwork` answers
/// every non-CONSENSUS, non-DHT lane with `BackpressureRefused` (the replication transport is `void` and discards it).
///
/// - Tripwire: the sender's `quic_backpressure_drops_total` rises, and node 2 receives fewer than all 100 replication
///   messages. The big message itself is delivered, which shows the lane works and the loss is the unwritable lane's.
///   Every replication message the sender was told is `Sent` arrives too.
/// - `@Disabled` acceptance: all 100 replication messages arrive - replication does not share a droppable lane with
///   catch-up/forward traffic. (How the overhaul achieves it - a separate lane or the async retry
///   CONSENSUS/DHT use - is its choice.)
///
/// The tripwire repeats the burst up to five times and passes if ANY round dropped, because a round in which the big write
/// drained before the small sends would show nothing; the report records how many rounds dropped.
///
/// A round ends when what it sent has arrived, not after a fixed time: the lane is one ordered stream, so a catch-up write
/// that is slow to drain (a loaded host) holds back everything behind it, and a fixed wait then finds nothing delivered.
/// A round starts when the lane accepts its catch-up: the catch-up is sent until it is `Sent`, so no round, the first
/// included, starts on a lane that is unwritable or not yet up. If the lane never accepts it within the bound, the round is
/// still recorded, and the control on the catch-up fails with every round's counts.
///
/// **Attribution (v-2205 F-C05).** The drops are NOT shown to come from Netty's 64 KiB watermark. Evidence: raising the FORWARD
/// stream's write-buffer watermark to 32/64 MiB left the tripwire GREEN (`drops=48, smallReceived=52`, 90 "lane FORWARD
/// (isWritable=false)" lines), so the lane is unwritable for another reason `[unverified: likely QUIC stream or connection flow
/// control; not isolated]`. What the evidence supports: the lane refuses while unwritable, and a mutation that gives the FORWARD
/// lane the CONSENSUS/DHT async retry, or a separate lane for replication, flips the tripwire. A watermark fix will not satisfy
/// the real assertion.
///
/// Not reached: real catch-up chunking against the lane (the messages are synthetic, on one thread, for a ghost stream).
@PortBudget
class EmberForwardLaneTripwireTest {
    private static final TimeSpan START_BOUND = TimeSpan.timeSpan(120).seconds();
    private static final TimeSpan STOP_BOUND = TimeSpan.timeSpan(60).seconds();
    private static final TimeSpan SEND_BOUND = TimeSpan.timeSpan(10).seconds();
    private static final int SMALL_MESSAGES = 100;
    private static final int ROUNDS = 5;
    private static final int BIG_PAYLOADS = 4;
    private static final int BIG_PAYLOAD_BYTES = 4 * 1024 * 1024;
    private static final long SPACING_NANOS = 200_000L;
    private static final long DELIVERY_BOUND_MS = 60_000L;
    private static final String GHOST_STREAM = "ember:c05ghost:1.0.0";
    private static final String DROPS = "quic_backpressure_drops_total";

    private EmberCluster cluster;
    private Path dataDir;

    @AfterEach
    void tearDown() {
        if (cluster != null) {
            assertThat(cluster.stop().await(STOP_BOUND).fold(Cause::message, _ -> "stopped")).isEqualTo("stopped");
        }
        StreamTripwireSupport.deleteTree(dataDir);
    }

    private record Round(long drops, boolean bigAccepted, long smallAccepted, long smallReceived, long bigReceived, long deliveryMillis,
                         double scrapedRefusals) {}

    @Test
    @Timeout(600)
    void replicationBehindCatchupTraffic_tripwire_isDroppedOnTheSharedForwardLane() {
        var rounds = bootAndRun(ROUNDS);
        var dropped = rounds.stream().filter(round -> round.drops() > 0).toList();

        assertThat(rounds).as("control: the big catch-up message was delivered in every round, so the lane works")
                  .allSatisfy(round -> assertThat(round.bigReceived()).isEqualTo(1L));
        assertThat(rounds).as("control: every replication message the sender accepted was delivered")
                  .allSatisfy(round -> assertThat(round.smallReceived()).isEqualTo(round.smallAccepted()));
        assertThat(dropped).as("C-05 fixed? Replication sent behind catch-up traffic is no longer dropped by the shared lane (rounds: %s). "
                              + "Delete this tripwire and enable replicationBehindCatchupTraffic_isNotDropped (#2201)",
                               rounds)
                  .isNotEmpty();
        assertThat(dropped).as("in a round that dropped, the receiver got fewer than all %d replication messages",
                               SMALL_MESSAGES)
                  .allSatisfy(round -> assertThat(round.smallReceived()).isLessThan((long) SMALL_MESSAGES));
        assertThat(dropped).as("#3154: the node's Prometheus endpoint reports the refusals of a round that dropped, on the FORWARD lane")
                           .allSatisfy(round -> assertThat(round.scrapedRefusals()).isPositive());
    }

    @Test
    @Disabled("C-05 (#2201): enable when replication no longer shares a droppable lane with catch-up/forward traffic; RED today: the small sends behind a big catch-up write are refused")
    @Timeout(600)
    void replicationBehindCatchupTraffic_isNotDropped() {
        var rounds = bootAndRun(ROUNDS);

        assertThat(rounds).allSatisfy(round -> assertThat(round.smallReceived()).as("replication messages that arrived behind a 16 MiB catch-up write (drops=%d)",
                                                                                    round.drops())
                                                         .isEqualTo((long) SMALL_MESSAGES));
    }

    private List<Round> bootAndRun(int rounds) {
        cluster = EmberTestPorts.startedCluster(StreamTripwireSupport.PORTS, this::threeNodes, START_BOUND);
        StreamTripwireSupport.awaitLeader(cluster);
        var sender = cluster.allNodes().get(0);
        var receiver = cluster.allNodes().get(1);
        var smallReceived = new AtomicLong();
        var bigReceived = new AtomicLong();

        receiver.setInboundFaultFilter((_, message) -> counted(message, smallReceived, bigReceived));

        return IntStream.range(0, rounds)
                        .mapToObj(_ -> round(sender, receiver, smallReceived, bigReceived))
                        .toList();
    }

    private Round round(AetherNode sender, AetherNode receiver, AtomicLong smallReceived, AtomicLong bigReceived) {
        var network = StreamTripwireSupport.component(sender, "clusterNode", RabiaNode.class).network();
        var target = receiver.self();

        smallReceived.set(0);
        bigReceived.set(0);
        var catchup = bigCatchup(sender.self());
        var refusalsBefore = scrapedForwardRefusals(sender);
        var startedNanos = System.nanoTime();
        var smallAccepted = 0L;

        var bigAccepted = acceptedWithinBound(() -> network.send(target, catchup));
        var dropsBefore = sender.transportMetrics().get(DROPS).longValue();

        for (var i = 0; i < SMALL_MESSAGES; i++) {
            smallAccepted += accepted(network.send(target, small(sender.self(), i)))
                             ? 1
                             : 0;
            Pause.pause(Duration.ofNanos(SPACING_NANOS));
        }

        var drops = sender.transportMetrics().get(DROPS).longValue() - dropsBefore;
        var expected = smallAccepted;

        awaitDelivery(() -> (!bigAccepted || bigReceived.get() >= 1) && smallReceived.get() >= expected);
        var deliveryMillis = (System.nanoTime() - startedNanos) / 1_000_000L;

        return new Round(drops, bigAccepted, smallAccepted, smallReceived.get(), bigReceived.get(), deliveryMillis,
                         scrapedForwardRefusals(sender) - refusalsBefore);
    }

    @SuppressWarnings("JBCT-EX-01")
    private static double scrapedForwardRefusals(AetherNode node) {
        var request = HttpRequest.newBuilder().uri(URI.create("http://127.0.0.1:" + node.managementPort() + "/api/v1/metrics/prometheus")).GET().build();

        try (var client = HttpClient.newHttpClient()) {
            return client.send(request, HttpResponse.BodyHandlers.ofString()).body().lines()
                         .filter(line -> line.startsWith("quic_refused{lane=\"FORWARD\"} "))
                         .mapToDouble(line -> Double.parseDouble(line.substring(line.lastIndexOf(' ') + 1)))
                         .findFirst()
                         .orElseThrow(() -> new AssertionError("the scrape has no quic_refused series for the FORWARD lane"));
        } catch (IOException | InterruptedException e) {
            throw new AssertionError("metrics scrape failed: " + e, e);
        }
    }

    /// Each attempt is sent once and judged once. Bounded, and `false` on expiry rather than a failure here, so the round is
    /// still recorded and the controls report it.
    private static boolean acceptedWithinBound(Supplier<Promise<WriteOutcome>> send) {
        var deadline = System.currentTimeMillis() + DELIVERY_BOUND_MS;
        var sent = accepted(send.get());

        while (!sent && System.currentTimeMillis() < deadline) {
            sleepQuietly(200L);
            sent = accepted(send.get());
        }

        return sent;
    }

    private static boolean accepted(Promise<WriteOutcome> send) {
        return send.await(SEND_BOUND)
                   .fold(_ -> false, outcome -> outcome instanceof WriteOutcome.Sent);
    }

    /// Bounded, and silent on expiry: the round's counts then fail the controls, which report all of them.
    private static void awaitDelivery(BooleanSupplier delivered) {
        var deadline = System.currentTimeMillis() + DELIVERY_BOUND_MS;

        while (!delivered.getAsBoolean() && System.currentTimeMillis() < deadline) {
            sleepQuietly(20L);
        }
    }

    private static boolean counted(Object message, AtomicLong smallReceived, AtomicLong bigReceived) {
        if (message instanceof ReplicationMessage.ReplicateEvents replicate && GHOST_STREAM.equals(replicate.streamName())) {
            smallReceived.incrementAndGet();
        } else if (message instanceof ReplicationMessage.CatchupResponse catchup && GHOST_STREAM.equals(catchup.streamName())) {
            bigReceived.incrementAndGet();
        }

        return true;
    }

    private static ReplicationMessage.CatchupResponse bigCatchup(NodeId from) {
        var payloads = IntStream.range(0, BIG_PAYLOADS).mapToObj(_ -> new byte[BIG_PAYLOAD_BYTES]).toList();
        var timestamps = IntStream.range(0, BIG_PAYLOADS).mapToObj(_ -> 0L).toList();

        return ReplicationMessage.CatchupResponse.catchupResponse(from, GHOST_STREAM, 0, 0, BIG_PAYLOADS - 1, payloads, timestamps);
    }

    private static ReplicationMessage.ReplicateEvents small(NodeId from, int offset) {
        return ReplicationMessage.ReplicateEvents.replicateEvents(from,
                                                                  GHOST_STREAM,
                                                                  0,
                                                                  offset,
                                                                  List.of(new byte[16]),
                                                                  List.of(0L),
                                                                  Epoch.ZERO);
    }

    private EmberCluster threeNodes(int basePort) {
        dataDir = StreamTripwireSupport.newDataDir("c05-tripwire");

        return StreamTripwireSupport.threeNodes(basePort, "c05", dataDir);
    }
}
